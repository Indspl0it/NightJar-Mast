//! Shared helpers: fixtures, `.qdb` construction and temporary directories.

use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

use flate2::Compression;
use flate2::write::ZlibEncoder;
use nj_f3::qdb::{INDEX_HEADER_LEN, QDB_HEADER_LEN, QDB_MAGIC, QdbGuid, Section};

/// The synthetic table text. Git may check it out with CRLF line ends.
pub const TABLE_TEXT: &[u8] = include_bytes!("fixtures/table.txt");

/// Expected rows from the section rule, run in Python on `TABLE_TEXT`. One
/// row per line, tab separated: section, hash, ss_mask, ssid, line, level,
/// client, file, tag, text, stripped (1 or 0).
pub const EXPECTED_ROWS: &str = include_str!("fixtures/table.rows.tsv");

/// The synthetic `.qdb` file that Python built from `TABLE_TEXT`.
pub const SYNTHETIC_QDB: &[u8] = include_bytes!("fixtures/synthetic.qdb");

/// SHA-256 of `SYNTHETIC_QDB`, as Python's `hashlib` gave it.
pub const SYNTHETIC_QDB_SHA256_HEX: &str =
    "7dc093c862f03c1c8d5b641283814e9af17b8f8c458ec25cbee936f97ff8a2c6";

/// The GUID in the header of `SYNTHETIC_QDB` and in its `<GUID>` line.
pub const SYNTHETIC_GUID: &str = "00000000-0000-4000-8000-000000000001";

/// Counts in `TABLE_TEXT`, from the Python run.
pub const SYNTHETIC_ROWS: usize = 15;
pub const SYNTHETIC_ROWS_PER_SECTION: [usize; 3] = [6, 5, 4];
pub const SYNTHETIC_STRIPPED: usize = 4;
pub const SYNTHETIC_MALFORMED: usize = 5;

/// One expected row.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ExpectedRow {
    pub section: Section,
    pub hash: u32,
    pub ss_mask: Vec<u8>,
    pub ssid: Vec<u8>,
    pub line: Vec<u8>,
    pub level: Vec<u8>,
    pub client: Vec<u8>,
    pub file: Vec<u8>,
    pub tag: Vec<u8>,
    pub text: Vec<u8>,
    pub stripped: bool,
}

/// Parses `EXPECTED_ROWS`.
pub fn expected_rows() -> Vec<ExpectedRow> {
    EXPECTED_ROWS
        .lines()
        .map(|line| line.strip_suffix('\r').unwrap_or(line))
        .filter(|line| !line.is_empty())
        .map(|line| {
            let fields: Vec<&str> = line.split('\t').collect();
            assert_eq!(fields.len(), 11, "bad expected row {line:?}");
            let section = match fields[0] {
                "Content" => Section::Content,
                "Mtrace" => Section::Mtrace,
                "QtraceStr" => Section::QtraceStr,
                other => panic!("unknown section {other}"),
            };
            let bytes = |position: usize| fields[position].as_bytes().to_vec();
            ExpectedRow {
                section,
                hash: fields[1].parse().unwrap(),
                ss_mask: bytes(2),
                ssid: bytes(3),
                line: bytes(4),
                level: bytes(5),
                client: bytes(6),
                file: bytes(7),
                tag: bytes(8),
                text: bytes(9),
                stripped: fields[10] == "1",
            }
        })
        .collect()
}

/// A valid version `00.10.00` table with the given section bodies. Each body
/// is a list of lines that end with `\n`. `strings` of `None` leaves the
/// string table out.
pub fn table_text(guid: QdbGuid, content: &str, mtrace: &str, strings: Option<&str>) -> Vec<u8> {
    let mut text = format!(
        "# generated\n<GUID> {guid} <\\GUID> \n<Version> 00.10.00 <\\Version> \n<Content> \n{content}<\\Content> \n<MtraceContent> \n{mtrace}<\\MtraceContent> \n"
    );
    if let Some(strings) = strings {
        text.push_str(&format!(
            "<QtraceStrContent> \n{strings}<\\QtraceStrContent> \n"
        ));
    }
    text.into_bytes()
}

/// `text` with every CRLF changed to LF.
pub fn to_lf(text: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(text.len());
    let mut bytes = text.iter().peekable();
    while let Some(&byte) = bytes.next() {
        if byte == b'\r' && bytes.peek() == Some(&&b'\n') {
            continue;
        }
        out.push(byte);
    }
    out
}

/// `text` with every LF changed to CRLF (input must be LF only).
pub fn to_crlf(text: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(text.len());
    for &byte in text {
        if byte == b'\n' {
            out.push(b'\r');
        }
        out.push(byte);
    }
    out
}

/// Builds a `.qdb` file in the device layout from a text table.
pub fn qdb_bytes(guid: QdbGuid, text: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&QDB_MAGIC);
    out.extend_from_slice(&guid.0);
    out.resize(QDB_HEADER_LEN, 0);
    let mut encoder = ZlibEncoder::new(out, Compression::best());
    encoder.write_all(text).unwrap();
    encoder.finish().unwrap()
}

/// Parses a lower-case SHA-256 hex text.
pub fn sha_from_hex(hex: &str) -> [u8; 32] {
    assert_eq!(hex.len(), 64);
    let mut out = [0u8; 32];
    let (pairs, _) = hex.as_bytes().as_chunks::<2>();
    for (slot, pair) in out.iter_mut().zip(pairs) {
        *slot = u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap();
    }
    out
}

/// Writes a fresh CRC32C into an index file after a test changed it, so
/// the test reaches the checks behind the checksum.
pub fn reseal(index_file: &mut [u8]) {
    let crc = crc32c::crc32c(&index_file[INDEX_HEADER_LEN..]);
    index_file[72..76].copy_from_slice(&crc.to_le_bytes());
}

/// A fresh, empty directory under Cargo's temporary directory for
/// integration tests. Dropping it removes the directory.
pub struct TempDir {
    path: PathBuf,
}

impl TempDir {
    pub fn new(tag: &str) -> Self {
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let serial = NEXT.fetch_add(1, Ordering::Relaxed);
        let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("nj-f3-qdb-{tag}-{}-{serial}", std::process::id()));
        if path.exists() {
            std::fs::remove_dir_all(&path).unwrap();
        }
        std::fs::create_dir_all(&path).unwrap();
        Self { path }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.path);
    }
}
