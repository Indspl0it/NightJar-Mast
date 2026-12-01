//! The hash index of one message database and its cache file.
//!
//! The bridge builds the index once from a verified `.qdb` file and stores it
//! as `<cache dir>/<sha256 hex>.idx`. On the next start it reads that file
//! and is ready without inflating the `.qdb` again. Each of the three
//! sections ([`Section`]) has its own sorted entry array, because the same
//! hash can mean different things in different sections.
//!
//! This crate forbids unsafe code, so the bridge reads the index file into
//! memory instead of mapping it. The file layout keeps a later switch to a
//! memory map possible: every field is little endian at a fixed offset.
//!
//! | Offset | Size | Content |
//! |---|---|---|
//! | 0 | 8 | magic `NJQDBIX` plus format version `1` |
//! | 8 | 32 | SHA-256 of the source `.qdb` file |
//! | 40 | 16 | image GUID from the `.qdb` header |
//! | 56 | 4 | `Content` entry count `c` (`u32`) |
//! | 60 | 4 | `Mtrace` entry count `m` (`u32`) |
//! | 64 | 4 | string-table entry count `s` (`u32`) |
//! | 68 | 4 | text length `t` (`u32`) |
//! | 72 | 4 | CRC32C of every byte after the header (entries, then text) |
//! | 76 | 4 | reserved, zero |
//! | 80 | 8 (`c` + `m` + `s`) | entries: `Content`, then `Mtrace`, then strings; each array sorted by hash, no duplicates: `(hash u32, offset u32)` |
//! | 80 + 8 (`c` + `m` + `s`) | `t` | the inflated text table |
//!
//! An entry offset is the byte offset in the text of the start of the row's
//! line. The file length must be exactly `80 + 8 (c + m + s) + t`.
//!
//! Memory: the text is held once. A build moves the inflated text into the
//! index, a store writes the header and entries and then the text, and a
//! load reads the text straight into its own buffer.

use std::fs::File;
use std::io::{ErrorKind, Read, Write};
use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};

use crate::qdb::container::{MAX_QDB_TEXT_BYTES, QdbGuid, decode_container};
use crate::qdb::error::QdbError;
use crate::qdb::row::{QdbRow, Section, TableSummary, line_at, parse_row, scan_table};

/// The first eight bytes of an index file: `NJQDBIX` and the format version.
pub const INDEX_MAGIC: [u8; 8] = *b"NJQDBIX1";

/// The length of the index file header.
pub const INDEX_HEADER_LEN: usize = 80;

/// The length of one index entry.
pub const INDEX_ENTRY_LEN: usize = 8;

/// The largest number of rows the bridge indexes, all sections together
/// (the device table has 502,957 rows).
pub const MAX_INDEX_ROWS: usize = 4 * 1024 * 1024;

/// File name extension of an index file.
const INDEX_EXTENSION: &str = "idx";

/// One index entry: a hash and the offset of its row in the text.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct IndexEntry {
    /// The message hash.
    pub hash: u32,
    /// Byte offset of the start of the row's line in the text.
    pub offset: u32,
}

/// Counts taken while the index is built from a text table.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct QdbStats {
    /// What the table scan found: rows per section, stripped rows,
    /// malformed and ignored lines, version and GUID.
    pub table: TableSummary,
    /// Rows whose hash was already seen in the same section
    /// (see [`QdbIndex::from_text`]).
    pub duplicate_hashes: usize,
}

/// A message database index: one sorted entry array per section, plus the
/// text the entries point into.
pub struct QdbIndex {
    text: Vec<u8>,
    content: Vec<IndexEntry>,
    mtrace: Vec<IndexEntry>,
    strings: Vec<IndexEntry>,
    sha256: [u8; 32],
    guid: QdbGuid,
    stats: Option<QdbStats>,
}

impl std::fmt::Debug for QdbIndex {
    /// Prints the identity and sizes only, never the 40 MB of text.
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("QdbIndex")
            .field("sha256", &sha256_hex(&self.sha256))
            .field("guid", &self.guid.to_string())
            .field("content", &self.content.len())
            .field("mtrace", &self.mtrace.len())
            .field("strings", &self.strings.len())
            .field("text_bytes", &self.text.len())
            .field("stats", &self.stats)
            .finish()
    }
}

/// Collects the entries of one section while the table is scanned.
#[derive(Default)]
struct Found {
    content: Vec<(IndexEntry, bool)>,
    mtrace: Vec<(IndexEntry, bool)>,
    strings: Vec<(IndexEntry, bool)>,
    total: usize,
}

impl QdbIndex {
    /// Verifies the SHA-256 of a `.qdb` file, inflates it and builds the index.
    ///
    /// The SHA-256 check comes first, so the bridge never inflates a file it
    /// cannot use.
    pub fn build(qdb_bytes: &[u8], expected_sha256: &[u8; 32]) -> Result<Self, QdbError> {
        let actual = sha256(qdb_bytes);
        if actual != *expected_sha256 {
            return Err(QdbError::ShaMismatch {
                what: "message database file",
            });
        }
        Self::build_verified(qdb_bytes, actual)
    }

    /// Builds the index from a `.qdb` file whose SHA-256 the caller has
    /// already computed and checked.
    pub(crate) fn build_verified(qdb_bytes: &[u8], sha256: [u8; 32]) -> Result<Self, QdbError> {
        let container = decode_container(qdb_bytes)?;
        Self::from_text(container.guid, sha256, container.text)
    }

    /// Builds the index from an inflated text table. The text moves into the
    /// index without a copy.
    ///
    /// The table must pass [`TableSummary::validate`]: version `00.10.00`, a
    /// `<GUID>` line equal to `guid`, and the `Content` and `Mtrace` sections.
    ///
    /// When several rows of one section have the same hash, one entry is kept:
    ///
    /// * a row with text (non-stripped) replaces any earlier row;
    /// * a stripped row replaces only an earlier stripped row.
    ///
    /// So the last row with text wins, and a stripped row never hides text.
    /// The reference decoder maps only rows with text, so this gives the
    /// same text for every hash it can decode. The same hash in two different
    /// sections is not a duplicate.
    pub fn from_text(guid: QdbGuid, sha256: [u8; 32], text: Vec<u8>) -> Result<Self, QdbError> {
        Self::from_text_with_limit(guid, sha256, text, MAX_INDEX_ROWS)
    }

    /// [`from_text`](Self::from_text) with a row cap of `max_rows` (all
    /// sections together). A table with more rows is
    /// [`QdbError::TooLarge`]. The bridge always uses [`MAX_INDEX_ROWS`]; a
    /// smaller cap lets the tests reach the limit with a small table.
    pub(crate) fn from_text_with_limit(
        guid: QdbGuid,
        sha256: [u8; 32],
        text: Vec<u8>,
        max_rows: usize,
    ) -> Result<Self, QdbError> {
        if text.len() > MAX_QDB_TEXT_BYTES {
            return Err(QdbError::TooLarge {
                what: "message database text",
                limit: MAX_QDB_TEXT_BYTES,
            });
        }

        let mut found = Found::default();
        let table = scan_table(&text, |offset, row| {
            if found.total >= max_rows {
                return Err(QdbError::TooLarge {
                    what: "message database row count",
                    limit: max_rows,
                });
            }
            found.total = found.total.saturating_add(1);
            let offset = u32::try_from(offset).map_err(|_| QdbError::TooLarge {
                what: "message database text",
                limit: MAX_QDB_TEXT_BYTES,
            })?;
            let entry = (
                IndexEntry {
                    hash: row.hash,
                    offset,
                },
                row.stripped(),
            );
            match row.section {
                Section::Content => found.content.push(entry),
                Section::Mtrace => found.mtrace.push(entry),
                Section::QtraceStr => found.strings.push(entry),
            }
            Ok(())
        })?;
        table.validate(guid)?;

        let mut duplicate_hashes = 0usize;
        let content = dedup(found.content, &mut duplicate_hashes);
        let mtrace = dedup(found.mtrace, &mut duplicate_hashes);
        let strings = dedup(found.strings, &mut duplicate_hashes);

        Ok(Self {
            text,
            content,
            mtrace,
            strings,
            sha256,
            guid,
            stats: Some(QdbStats {
                table,
                duplicate_hashes,
            }),
        })
    }

    /// Parses index file bytes and checks that they belong to the expected
    /// `.qdb` file. See [`load`](Self::load) for the checks.
    pub fn from_index_bytes(bytes: &[u8], expected_sha256: &[u8; 32]) -> Result<Self, QdbError> {
        let length = u64::try_from(bytes.len()).map_err(|_| QdbError::TooLarge {
            what: "index file",
            limit: MAX_QDB_TEXT_BYTES,
        })?;
        read_index(bytes, length, expected_sha256)
    }

    /// The path of the index file for a `.qdb` SHA-256 in a cache directory:
    /// `<dir>/<sha256 hex>.idx`.
    pub fn path_in(dir: &Path, sha256: &[u8; 32]) -> PathBuf {
        dir.join(format!("{}.{INDEX_EXTENSION}", sha256_hex(sha256)))
    }

    /// Reads `<dir>/<sha256 hex>.idx`.
    ///
    /// Checks the magic, the format version, the SHA-256 of the source
    /// `.qdb`, the caps, that the file length equals the length the header
    /// gives, the CRC32C of everything after the header, the reserved bytes,
    /// the entry order and every entry offset. The file length is checked
    /// before any large buffer is allocated. A bad file is an error, never a
    /// panic.
    ///
    /// A missing file gives [`QdbError::Io`] with kind `NotFound`.
    pub fn load(dir: &Path, expected_sha256: &[u8; 32]) -> Result<Self, QdbError> {
        let path = Self::path_in(dir, expected_sha256);
        let file = File::open(&path).map_err(QdbError::io("open index file"))?;
        let metadata = file
            .metadata()
            .map_err(QdbError::io("read index file metadata"))?;
        if !metadata.is_file() {
            return Err(QdbError::CorruptIndex("index path is not a regular file"));
        }
        read_index(file, metadata.len(), expected_sha256)
    }

    /// Writes the index file to a writer: the header and entries, then the
    /// text, so the text is never copied.
    pub fn write_to<W: Write>(&self, writer: &mut W) -> Result<(), QdbError> {
        let head = self.head_bytes()?;
        writer
            .write_all(&head)
            .map_err(QdbError::io("write index file"))?;
        writer
            .write_all(&self.text)
            .map_err(QdbError::io("write index file"))?;
        Ok(())
    }

    /// The whole index file as one buffer. This copies the text, so the
    /// bridge uses [`store`](Self::store) or [`write_to`](Self::write_to).
    pub fn to_index_bytes(&self) -> Result<Vec<u8>, QdbError> {
        let mut out = Vec::new();
        self.write_to(&mut out)?;
        Ok(out)
    }

    /// Writes the index to `<dir>/<sha256 hex>.idx`.
    ///
    /// Creates the directory if it is missing. The bytes go to a temporary
    /// file in the same directory first. After a sync the temporary file
    /// replaces the old file in one rename, and the directory is synced so
    /// the rename survives a power loss. A crash never leaves a partial index
    /// under the final name. On any error the temporary file is removed. The
    /// bridge is the only writer of its cache directory.
    pub fn store(&self, dir: &Path) -> Result<PathBuf, QdbError> {
        std::fs::create_dir_all(dir).map_err(QdbError::io("create cache directory"))?;
        let path = Self::path_in(dir, &self.sha256);
        let temporary = dir.join(format!(
            "{}.{INDEX_EXTENSION}.tmp",
            sha256_hex(&self.sha256)
        ));
        let written = self.write_temporary(&temporary).and_then(|()| {
            std::fs::rename(&temporary, &path).map_err(QdbError::io("rename index file"))
        });
        if let Err(error) = written {
            // Best effort: the error that matters is the one returned.
            let _ = std::fs::remove_file(&temporary);
            return Err(error);
        }
        sync_directory(dir)?;
        Ok(path)
    }

    fn write_temporary(&self, temporary: &Path) -> Result<(), QdbError> {
        let mut file = File::create(temporary).map_err(QdbError::io("create index file"))?;
        self.write_to(&mut file)?;
        file.sync_all().map_err(QdbError::io("sync index file"))
    }

    /// The header and the entries, with the CRC32C over entries and text.
    fn head_bytes(&self) -> Result<Vec<u8>, QdbError> {
        let too_many = || QdbError::TooLarge {
            what: "message database row count",
            limit: MAX_INDEX_ROWS,
        };
        let content = u32::try_from(self.content.len()).map_err(|_| too_many())?;
        let mtrace = u32::try_from(self.mtrace.len()).map_err(|_| too_many())?;
        let strings = u32::try_from(self.strings.len()).map_err(|_| too_many())?;
        let text_len = u32::try_from(self.text.len()).map_err(|_| QdbError::TooLarge {
            what: "message database text",
            limit: MAX_QDB_TEXT_BYTES,
        })?;
        let mut entries_bytes: Vec<u8> = Vec::new();
        entries_bytes
            .try_reserve_exact(self.len().saturating_mul(INDEX_ENTRY_LEN))
            .map_err(|_| too_many())?;
        for entry in self
            .content
            .iter()
            .chain(self.mtrace.iter())
            .chain(self.strings.iter())
        {
            entries_bytes.extend_from_slice(&entry.hash.to_le_bytes());
            entries_bytes.extend_from_slice(&entry.offset.to_le_bytes());
        }
        let crc = crc32c::crc32c_append(crc32c::crc32c(&entries_bytes), &self.text);

        let mut head: Vec<u8> =
            Vec::with_capacity(INDEX_HEADER_LEN.saturating_add(entries_bytes.len()));
        head.extend_from_slice(&INDEX_MAGIC);
        head.extend_from_slice(&self.sha256);
        head.extend_from_slice(&self.guid.0);
        head.extend_from_slice(&content.to_le_bytes());
        head.extend_from_slice(&mtrace.to_le_bytes());
        head.extend_from_slice(&strings.to_le_bytes());
        head.extend_from_slice(&text_len.to_le_bytes());
        head.extend_from_slice(&crc.to_le_bytes());
        head.extend_from_slice(&[0u8; 4]);
        head.extend_from_slice(&entries_bytes);
        Ok(head)
    }

    /// The row for a hash in one section, or `None` if the section has no
    /// row for it.
    ///
    /// The row is parsed again from the text and must carry the same hash,
    /// so a damaged index never returns the text of another message.
    pub fn lookup(&self, section: Section, hash: u32) -> Option<QdbRow<'_>> {
        let entries = self.entries(section);
        let position = entries
            .binary_search_by_key(&hash, |entry| entry.hash)
            .ok()?;
        let entry = entries.get(position)?;
        let row = parse_row(section, line_at(&self.text, entry.offset as usize)?)?;
        (row.hash == hash).then_some(row)
    }

    /// The sorted entries of one section.
    pub fn entries(&self, section: Section) -> &[IndexEntry] {
        match section {
            Section::Content => &self.content,
            Section::Mtrace => &self.mtrace,
            Section::QtraceStr => &self.strings,
        }
    }

    /// The number of distinct hashes, all sections together.
    pub fn len(&self) -> usize {
        self.content
            .len()
            .saturating_add(self.mtrace.len())
            .saturating_add(self.strings.len())
    }

    /// True when the database has no rows in any section.
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// The inflated text table.
    pub fn text(&self) -> &[u8] {
        &self.text
    }

    /// The SHA-256 of the source `.qdb` file.
    pub fn sha256(&self) -> &[u8; 32] {
        &self.sha256
    }

    /// The image GUID from the `.qdb` header.
    pub fn guid(&self) -> QdbGuid {
        self.guid
    }

    /// Counts from the build. `None` for an index read from a file.
    pub fn stats(&self) -> Option<&QdbStats> {
        self.stats.as_ref()
    }
}

/// Sorts one section's entries by hash and keeps one entry per hash.
fn dedup(mut found: Vec<(IndexEntry, bool)>, duplicates: &mut usize) -> Vec<IndexEntry> {
    // A stable sort keeps rows with the same hash in text order.
    found.sort_by_key(|(entry, _)| entry.hash);
    let mut kept: Vec<(IndexEntry, bool)> = Vec::with_capacity(found.len());
    for (entry, stripped) in found {
        match kept.last_mut() {
            Some((last, last_stripped)) if last.hash == entry.hash => {
                *duplicates = duplicates.saturating_add(1);
                if !stripped || *last_stripped {
                    *last = entry;
                    *last_stripped = stripped;
                }
            }
            _ => kept.push((entry, stripped)),
        }
    }
    kept.into_iter().map(|(entry, _)| entry).collect()
}

/// Reads and checks one index file of `length` bytes from `reader`.
fn read_index<R: Read>(
    mut reader: R,
    length: u64,
    expected_sha256: &[u8; 32],
) -> Result<QdbIndex, QdbError> {
    let mut header = [0u8; INDEX_HEADER_LEN];
    reader
        .read_exact(&mut header)
        .map_err(|error| match error.kind() {
            ErrorKind::UnexpectedEof => QdbError::Truncated {
                what: "index header",
            },
            _ => QdbError::Io {
                op: "read index file",
                source: error,
            },
        })?;

    // The magic is `NJQDBIX` plus a one-byte format version.
    if header.get(0..7) != INDEX_MAGIC.get(0..7) {
        return Err(QdbError::CorruptIndex("magic is wrong"));
    }
    if header.get(7) != INDEX_MAGIC.get(7) {
        return Err(QdbError::UnsupportedIndexVersion);
    }
    let sha256: [u8; 32] = array_at(&header, 8)?;
    if sha256 != *expected_sha256 {
        return Err(QdbError::ShaMismatch { what: "index file" });
    }
    let guid = QdbGuid(array_at(&header, 40)?);
    let content_count = u32::from_le_bytes(array_at(&header, 56)?) as usize;
    let mtrace_count = u32::from_le_bytes(array_at(&header, 60)?) as usize;
    let string_count = u32::from_le_bytes(array_at(&header, 64)?) as usize;
    let text_len = u32::from_le_bytes(array_at(&header, 68)?) as usize;
    let stored_crc = u32::from_le_bytes(array_at(&header, 72)?);
    let reserved: [u8; 4] = array_at(&header, 76)?;
    if reserved != [0u8; 4] {
        return Err(QdbError::CorruptIndex("reserved bytes are not zero"));
    }
    let count = content_count
        .checked_add(mtrace_count)
        .and_then(|value| value.checked_add(string_count))
        .filter(|total| *total <= MAX_INDEX_ROWS)
        .ok_or(QdbError::CorruptIndex("entry count is above the cap"))?;
    if text_len > MAX_QDB_TEXT_BYTES {
        return Err(QdbError::CorruptIndex("text length is above the cap"));
    }
    let entries_len = count
        .checked_mul(INDEX_ENTRY_LEN)
        .ok_or(QdbError::CorruptIndex("entry count is above the cap"))?;
    let total = INDEX_HEADER_LEN
        .checked_add(entries_len)
        .and_then(|value| value.checked_add(text_len))
        .ok_or(QdbError::CorruptIndex("text length is above the cap"))?;
    // Check the length before the large buffers are allocated.
    if u64::try_from(total).ok() != Some(length) {
        return Err(QdbError::CorruptIndex(
            "file length does not match the header",
        ));
    }

    let raw_entries = read_block(&mut reader, entries_len)?;
    let text = read_block(&mut reader, text_len)?;
    let mut extra = [0u8; 1];
    loop {
        match reader.read(&mut extra) {
            Ok(0) => break,
            Ok(_) => {
                return Err(QdbError::CorruptIndex(
                    "file length does not match the header",
                ));
            }
            Err(error) if error.kind() == ErrorKind::Interrupted => {}
            Err(error) => {
                return Err(QdbError::Io {
                    op: "read index file",
                    source: error,
                });
            }
        }
    }

    let crc = crc32c::crc32c_append(crc32c::crc32c(&raw_entries), &text);
    if crc != stored_crc {
        return Err(QdbError::CorruptIndex("checksum does not match"));
    }

    let (rows, _) = raw_entries.as_chunks::<INDEX_ENTRY_LEN>();
    let mut chunks = rows.iter();
    let content = parse_entries(&mut chunks, content_count, text_len)?;
    let mtrace = parse_entries(&mut chunks, mtrace_count, text_len)?;
    let strings = parse_entries(&mut chunks, string_count, text_len)?;

    Ok(QdbIndex {
        text,
        content,
        mtrace,
        strings,
        sha256,
        guid,
        stats: None,
    })
}

/// Parses `count` entries of one section and checks their order and offsets.
fn parse_entries(
    chunks: &mut std::slice::Iter<'_, [u8; INDEX_ENTRY_LEN]>,
    count: usize,
    text_len: usize,
) -> Result<Vec<IndexEntry>, QdbError> {
    let mut entries: Vec<IndexEntry> = Vec::new();
    entries
        .try_reserve_exact(count)
        .map_err(|_| QdbError::CorruptIndex("entry count is above the cap"))?;
    let mut previous: Option<u32> = None;
    for _ in 0..count {
        let raw = chunks.next().ok_or(QdbError::CorruptIndex(
            "file length does not match the header",
        ))?;
        let hash = u32::from_le_bytes(array_at(raw, 0)?);
        let offset = u32::from_le_bytes(array_at(raw, 4)?);
        if previous.is_some_and(|before| hash <= before) {
            return Err(QdbError::CorruptIndex("entries are not sorted by hash"));
        }
        if offset as usize >= text_len {
            return Err(QdbError::CorruptIndex("entry offset is outside the text"));
        }
        previous = Some(hash);
        entries.push(IndexEntry { hash, offset });
    }
    Ok(entries)
}

/// Reads exactly `len` bytes into a new buffer of that capacity.
fn read_block<R: Read>(reader: &mut R, len: usize) -> Result<Vec<u8>, QdbError> {
    let mut block: Vec<u8> = Vec::new();
    block
        .try_reserve_exact(len)
        .map_err(|_| QdbError::CorruptIndex("text length is above the cap"))?;
    block.resize(len, 0);
    reader
        .read_exact(&mut block)
        .map_err(|error| match error.kind() {
            ErrorKind::UnexpectedEof => {
                QdbError::CorruptIndex("file length does not match the header")
            }
            _ => QdbError::Io {
                op: "read index file",
                source: error,
            },
        })?;
    Ok(block)
}

/// Syncs a directory so that a rename in it is durable.
#[cfg(unix)]
fn sync_directory(dir: &Path) -> Result<(), QdbError> {
    File::open(dir)
        .and_then(|handle| handle.sync_all())
        .map_err(QdbError::io("sync cache directory"))
}

/// Windows (host tests only) cannot open a directory as a file. NTFS
/// journals the rename itself.
#[cfg(not(unix))]
fn sync_directory(_dir: &Path) -> Result<(), QdbError> {
    Ok(())
}

/// SHA-256 of a byte string.
pub fn sha256(bytes: &[u8]) -> [u8; 32] {
    Sha256::digest(bytes).into()
}

/// Lower-case hex text of a SHA-256.
pub fn sha256_hex(sha256: &[u8; 32]) -> String {
    sha256.iter().map(|byte| format!("{byte:02x}")).collect()
}

/// Reads a file of at most `limit` bytes.
pub(crate) fn read_capped(
    path: &Path,
    limit: usize,
    what: &'static str,
) -> Result<Vec<u8>, QdbError> {
    let file = File::open(path).map_err(QdbError::io("open file"))?;
    let read_limit = u64::try_from(limit).unwrap_or(u64::MAX).saturating_add(1);
    let mut buf: Vec<u8> = Vec::new();
    file.take(read_limit)
        .read_to_end(&mut buf)
        .map_err(QdbError::io("read file"))?;
    if buf.len() > limit {
        return Err(QdbError::TooLarge { what, limit });
    }
    Ok(buf)
}

/// A fixed-size array at `offset` in `bytes`.
fn array_at<const N: usize>(bytes: &[u8], offset: usize) -> Result<[u8; N], QdbError> {
    let end = offset
        .checked_add(N)
        .ok_or(QdbError::Truncated { what: "index file" })?;
    bytes
        .get(offset..end)
        .and_then(|slice| <[u8; N]>::try_from(slice).ok())
        .ok_or(QdbError::Truncated { what: "index file" })
}

#[cfg(test)]
mod tests {
    use super::*;

    const GUID: QdbGuid = QdbGuid([7; 16]);
    const SHA: [u8; 32] = [9; 32];
    const HEAD: &str =
        "<GUID> 07070707-0707-0707-0707-070707070707 <\\GUID>\n<Version> 00.10.00 <\\Version>\n";

    fn table(content: &str, mtrace: &str, strings: &str) -> Vec<u8> {
        format!(
            "{HEAD}<Content>\n{content}<\\Content>\n<MtraceContent>\n{mtrace}<\\MtraceContent>\n<QtraceStrContent>\n{strings}<\\QtraceStrContent>\n"
        )
        .into_bytes()
    }

    fn sample() -> QdbIndex {
        let text = table(
            "30:1:0:1:f.c:thirty\n10:1:0:2::\n20:1:0:3:g.c:twenty %d\n10:1:0:4:h.c:ten again\n",
            "10:5|0a0b0c0d:2:CM:m.c:=CM=:mtrace ten\n",
            "10:string ten\n",
        );
        QdbIndex::from_text(GUID, SHA, text).unwrap()
    }

    #[test]
    fn sections_are_indexed_apart() {
        let index = sample();
        let hashes: Vec<u32> = index
            .entries(Section::Content)
            .iter()
            .map(|entry| entry.hash)
            .collect();
        assert_eq!(hashes, vec![10, 20, 30]);
        assert_eq!(
            index.lookup(Section::Content, 10).unwrap().text,
            b"ten again"
        );
        assert_eq!(
            index.lookup(Section::Mtrace, 10).unwrap().text,
            b"mtrace ten"
        );
        assert_eq!(
            index.lookup(Section::QtraceStr, 10).unwrap().text,
            b"string ten"
        );
        assert!(index.lookup(Section::Mtrace, 20).is_none());
        assert!(index.lookup(Section::Content, 11).is_none());
        assert_eq!(index.len(), 5);
        let stats = index.stats().unwrap();
        assert_eq!(stats.table.rows, [4, 1, 1]);
        assert_eq!(stats.table.stripped, 1);
        assert_eq!(stats.duplicate_hashes, 1);
    }

    #[test]
    fn row_cap_counts_rows_of_all_sections() {
        // One row in each section: three rows in all.
        let three = || table("1:1:0:1:a.c:x\n", "2:5|0a:2:CM:m.c:=CM=:y\n", "3:z\n");
        let index = QdbIndex::from_text_with_limit(GUID, SHA, three(), 3).unwrap();
        assert_eq!(index.len(), 3);
        assert!(matches!(
            QdbIndex::from_text_with_limit(GUID, SHA, three(), 2),
            Err(QdbError::TooLarge { limit: 2, .. })
        ));
        let four = table(
            "1:1:0:1:a.c:x\n4:1:0:1:b.c:w\n",
            "2:5|0a:2:CM:m.c:=CM=:y\n",
            "3:z\n",
        );
        assert!(matches!(
            QdbIndex::from_text_with_limit(GUID, SHA, four, 3),
            Err(QdbError::TooLarge { limit: 3, .. })
        ));
        // Malformed lines do not count as rows.
        let with_malformed = table(
            "1:1:0:1:a.c:x\nnot a row\n",
            "2:5|0a:2:CM:m.c:=CM=:y\n",
            "3:z\n",
        );
        assert!(QdbIndex::from_text_with_limit(GUID, SHA, with_malformed, 3).is_ok());
        // A duplicate hash still counts as a row read.
        let duplicate = table(
            "1:1:0:1:a.c:x\n1:1:0:2:a.c:x2\n",
            "2:5|0a:2:CM:m.c:=CM=:y\n",
            "3:z\n",
        );
        assert!(QdbIndex::from_text_with_limit(GUID, SHA, duplicate, 3).is_err());
        assert!(QdbIndex::from_text_with_limit(GUID, SHA, three(), 0).is_err());
    }

    #[test]
    fn stripped_row_never_hides_an_earlier_row_with_text() {
        let text = table(
            "",
            "5:1|0a0b0c0d:2:CM:real.c:=CM=:real text\n5:|0a0b0c0d:::::\n",
            "",
        );
        let index = QdbIndex::from_text(GUID, SHA, text).unwrap();
        let row = index.lookup(Section::Mtrace, 5).unwrap();
        assert!(!row.stripped());
        assert_eq!(row.text, b"real text");
        assert_eq!(index.stats().unwrap().duplicate_hashes, 1);
    }

    #[test]
    fn later_row_wins_among_rows_of_the_same_kind() {
        let text = table(
            "7:1:0:1:a.c:first\n7:1:0:2:b.c:second\n",
            "6:|00000001:::::\n6:|00000002:::::\n",
            "8:one\n8:two\n",
        );
        let index = QdbIndex::from_text(GUID, SHA, text).unwrap();
        assert_eq!(index.lookup(Section::Mtrace, 6).unwrap().line, b"|00000002");
        assert_eq!(index.lookup(Section::Content, 7).unwrap().text, b"second");
        assert_eq!(index.lookup(Section::QtraceStr, 8).unwrap().text, b"two");
        assert_eq!(index.stats().unwrap().duplicate_hashes, 3);
    }

    #[test]
    fn unsupported_tables_are_rejected() {
        let other_version = b"<GUID> 07070707-0707-0707-0707-070707070707 <\\GUID>\n<Version> 00.11.00 <\\Version>\n<Content>\n<\\Content>\n<MtraceContent>\n<\\MtraceContent>\n".to_vec();
        assert!(matches!(
            QdbIndex::from_text(GUID, SHA, other_version),
            Err(QdbError::UnsupportedQdb(_))
        ));
        let other_guid = table("", "", "");
        assert!(matches!(
            QdbIndex::from_text(QdbGuid([8; 16]), SHA, other_guid),
            Err(QdbError::UnsupportedQdb(_))
        ));
        let no_mtrace = format!("{HEAD}<Content>\n1:1:0:1:a.c:x\n<\\Content>\n").into_bytes();
        assert!(matches!(
            QdbIndex::from_text(GUID, SHA, no_mtrace),
            Err(QdbError::UnsupportedQdb(_))
        ));
        let unclosed = format!("{HEAD}<Content>\n1:1:0:1:a.c:x\n").into_bytes();
        assert!(matches!(
            QdbIndex::from_text(GUID, SHA, unclosed),
            Err(QdbError::UnsupportedQdb(_))
        ));
    }

    #[test]
    fn string_table_is_optional() {
        let text = format!(
            "{HEAD}<Content>\n1:1:0:1:a.c:x\n<\\Content>\n<MtraceContent>\n<\\MtraceContent>\n"
        )
        .into_bytes();
        let index = QdbIndex::from_text(GUID, SHA, text).unwrap();
        assert_eq!(index.entries(Section::QtraceStr).len(), 0);
        assert_eq!(index.lookup(Section::Content, 1).unwrap().text, b"x");
    }

    #[test]
    fn index_bytes_round_trip() {
        let index = sample();
        let bytes = index.to_index_bytes().unwrap();
        let expected_len = (INDEX_HEADER_LEN + 5 * INDEX_ENTRY_LEN)
            .checked_add(index.text().len())
            .unwrap();
        assert_eq!(bytes.len(), expected_len);
        let loaded = QdbIndex::from_index_bytes(&bytes, &SHA).unwrap();
        for section in Section::ALL {
            assert_eq!(loaded.entries(section), index.entries(section));
        }
        assert_eq!(loaded.text(), index.text());
        assert_eq!(loaded.guid(), GUID);
        assert!(loaded.stats().is_none());
        assert_eq!(
            loaded.lookup(Section::QtraceStr, 10).unwrap().text,
            b"string ten"
        );
    }

    #[test]
    fn index_bytes_reject_wrong_sha() {
        let bytes = sample().to_index_bytes().unwrap();
        assert!(matches!(
            QdbIndex::from_index_bytes(&bytes, &[1u8; 32]),
            Err(QdbError::ShaMismatch { .. })
        ));
    }

    #[test]
    fn flipped_text_byte_fails_the_checksum() {
        let mut bytes = sample().to_index_bytes().unwrap();
        let last = bytes.len().checked_sub(2).unwrap();
        bytes[last] ^= 0x01;
        assert!(matches!(
            QdbIndex::from_index_bytes(&bytes, &SHA),
            Err(QdbError::CorruptIndex("checksum does not match"))
        ));
    }

    #[test]
    fn non_zero_reserved_bytes_are_rejected() {
        let mut bytes = sample().to_index_bytes().unwrap();
        bytes[78] = 1;
        assert!(matches!(
            QdbIndex::from_index_bytes(&bytes, &SHA),
            Err(QdbError::CorruptIndex("reserved bytes are not zero"))
        ));
    }

    #[test]
    fn read_capped_rejects_a_file_above_the_cap() {
        let file = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("src/qdb/index.rs");
        let whole = read_capped(&file, 1 << 20, "source file").unwrap();
        assert!(!whole.is_empty());
        assert!(matches!(
            read_capped(&file, 10, "source file"),
            Err(QdbError::TooLarge { limit: 10, .. })
        ));
        assert!(matches!(
            read_capped(Path::new("no/such/file.idx"), 10, "missing file"),
            Err(QdbError::Io { .. })
        ));
    }

    #[test]
    fn oversize_text_and_counts_are_rejected() {
        let good = sample().to_index_bytes().unwrap();
        let mut bytes = good.clone();
        let too_long = u32::try_from(MAX_QDB_TEXT_BYTES + 1).unwrap();
        bytes[68..72].copy_from_slice(&too_long.to_le_bytes());
        assert!(matches!(
            QdbIndex::from_index_bytes(&bytes, &SHA),
            Err(QdbError::CorruptIndex(_))
        ));
        // Three counts that only overflow the cap together.
        let mut bytes = good;
        let third = u32::try_from(MAX_INDEX_ROWS / 3 + 1).unwrap();
        for range in [56..60, 60..64, 64..68] {
            bytes[range].copy_from_slice(&third.to_le_bytes());
        }
        assert!(matches!(
            QdbIndex::from_index_bytes(&bytes, &SHA),
            Err(QdbError::CorruptIndex("entry count is above the cap"))
        ));
    }

    #[test]
    fn index_path_uses_sha_hex() {
        let path = QdbIndex::path_in(Path::new("qdb"), &SHA);
        assert_eq!(
            path,
            Path::new("qdb")
                .join("0909090909090909090909090909090909090909090909090909090909090909.idx")
        );
    }
}
