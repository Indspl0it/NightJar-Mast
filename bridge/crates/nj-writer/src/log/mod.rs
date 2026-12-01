//! The bridge mutation log: `journal/mutations.jsonl` in the bridge state directory.
//!
//! Every mutation gets a `pending` line before it runs and a final line after it (`verified`,
//! `failed` or `restored`). Each line is one JSON object with `txn`, `ts`, `kind`, `target`,
//! `prev` (hexadecimal or `ABSENT`), `new` and `state`. The latest line for a (`txn`, `target`)
//! pair is its state. Restore-all and the module uninstall replay the open entries.
//!
//! Durability: each append is one write of the whole line, then `fsync` of the file. When the
//! append creates the file, the directory is synced too, and when it creates the journal
//! directory, the parent directory is synced. After a process kill or a power loss
//! every line that an append returned for is on disk. A line that was being written can be cut
//! short: [`MutationLog::scan`] reports it as a torn tail and never uses it, and the next append
//! cuts it off. Its append never returned, so its mutation never started. A complete line that
//! does not parse is counted, never skipped silently.
//!
//! Bounds: the file may hold at most [`MAX_LOG_BYTES`]. When an append would pass the limit, the
//! log is compacted first: it keeps the latest line of every open entry and drops closed ones.
//! When it is still too large, the append fails, and the writer runs the change without a log
//! line: the answer says that the old value is not saved. An open entry is never dropped,
//! because restore-all needs its prior value.
//!
//! Damage: [`MutationLog::open`] scans the log, and every compaction scans it again. A damaged
//! line could be an open entry whose prior value is lost. The log reports the count
//! ([`MutationLog::damaged_lines`]) and keeps writing: a new mutation is recorded as before, and
//! only a compaction refuses to run, because it would drop the damaged line.
//! [`MutationLog::quarantine_damaged`] clears the state: restore-all calls it after it restored
//! every open entry. It keeps the damaged lines in
//! [`QUARANTINE_FILE`] for a person to read.

pub mod entry;

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

use entry::{Entry, EntryError};

/// The directory inside the bridge state directory.
pub const JOURNAL_DIR: &str = "journal";
/// The log file name.
pub const LOG_FILE: &str = "mutations.jsonl";
/// The `action_id` of a research write. The writer does not record it in the mutation log.
pub const RESEARCH_ACTION_ID: &str = "research_raw_write";

/// The file that keeps damaged lines after [`MutationLog::quarantine_damaged`]. It is bounded
/// by [`MAX_LOG_BYTES`] too.
pub const QUARANTINE_FILE: &str = "mutations.damaged.jsonl";
/// The largest log file, in bytes.
pub const MAX_LOG_BYTES: u64 = 8 * 1024 * 1024;
/// The longest line the reader accepts, in bytes. Two hexadecimal values of 65536 bytes fit.
pub const MAX_LINE_BYTES: usize = 300 * 1024;

/// Why the log refused an append or could not be read.
#[derive(Debug, thiserror::Error)]
pub enum LogError {
    /// The entry is not valid.
    #[error("bad entry: {0}")]
    Entry(#[from] EntryError),
    /// The log is full of open entries.
    #[error("the mutation log is full of open entries")]
    Full,
    /// The log holds a line that does not parse. A compaction would drop it, and it could be an
    /// open entry, so the log refuses to compact until [`MutationLog::quarantine_damaged`]
    /// clears it.
    #[error("the mutation log has {0} damaged lines")]
    Damaged(usize),
    /// The quarantine file has no room for more damaged lines. A person must read and remove it.
    #[error("the quarantine file of the mutation log is full")]
    QuarantineFull,
    /// A file operation failed.
    #[error("{op}: {source}")]
    Io {
        /// What failed.
        op: &'static str,
        /// The cause.
        #[source]
        source: io::Error,
    },
}

fn io_err(op: &'static str) -> impl FnOnce(io::Error) -> LogError {
    move |source| LogError::Io { op, source }
}

/// What a scan of the log found.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Scan {
    /// Every valid entry, in file order.
    pub entries: Vec<Entry>,
    /// Lines that end with a line break but do not parse, or are too long.
    pub damaged_lines: usize,
    /// True when the last line has no line break: an append was cut short.
    pub torn_tail: bool,
}

impl Scan {
    /// The latest entry of every (`txn`, `target`) pair whose state is open (pending or
    /// verified), in the order of their first line. Restore-all handles these.
    pub fn open_entries(&self) -> Vec<Entry> {
        let mut latest: BTreeMap<(u64, &str), (usize, &Entry)> = BTreeMap::new();
        for (index, entry) in self.entries.iter().enumerate() {
            let key = (entry.txn, entry.target.as_str());
            let first = latest.get(&key).map_or(index, |(first, _)| *first);
            latest.insert(key, (first, entry));
        }
        let mut open: Vec<(usize, Entry)> = latest
            .into_values()
            .filter(|(_, entry)| entry.state.is_open())
            .map(|(first, entry)| (first, entry.clone()))
            .collect();
        open.sort_by_key(|(first, _)| *first);
        open.into_iter().map(|(_, entry)| entry).collect()
    }
}

/// The mutation log. Calls take `&mut self`: one writer thread owns the log.
#[derive(Debug)]
pub struct MutationLog {
    dir: PathBuf,
    path: PathBuf,
    max_bytes: u64,
    /// The damaged lines that the last scan by [`Self::open`] or [`Self::compact`] found.
    damaged: usize,
    /// False for the log of a research write: it records nothing, so Restore everything has no
    /// entry to put back.
    record: bool,
}

impl MutationLog {
    /// Opens the log inside the bridge state directory and scans it. An absent log is empty and
    /// is not created here. A log that cannot be read is an error.
    pub fn open(state_dir: &Path) -> Result<Self, LogError> {
        Self::open_with_limit(state_dir, MAX_LOG_BYTES)
    }

    /// The same with another size limit, for tests.
    pub fn open_with_limit(state_dir: &Path, max_bytes: u64) -> Result<Self, LogError> {
        let dir = state_dir.join(JOURNAL_DIR);
        let path = dir.join(LOG_FILE);
        let mut log = Self {
            dir,
            path,
            max_bytes,
            damaged: 0,
            record: true,
        };
        log.damaged = log.scan()?.damaged_lines;
        Ok(log)
    }

    /// The log without the scan of [`Self::open`], for a log that cannot be read. An append may
    /// still work. When it does not, the executors apply the change and report that the old
    /// value is not saved.
    pub fn unscanned(state_dir: &Path) -> Self {
        let dir = state_dir.join(JOURNAL_DIR);
        let path = dir.join(LOG_FILE);
        Self {
            dir,
            path,
            max_bytes: MAX_LOG_BYTES,
            damaged: 0,
            record: true,
        }
    }

    /// A log that records nothing, for a research write: no restore, no auto-revert, not listed
    /// in Restore everything. An append succeeds and writes no line.
    pub fn unrecorded(state_dir: &Path) -> Self {
        let mut log = Self::unscanned(state_dir);
        log.record = false;
        log
    }

    /// The log file path.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// The damaged lines that the last scan at open or after a compaction found. The app shows
    /// the count. It does not stop a new entry.
    pub fn damaged_lines(&self) -> usize {
        self.damaged
    }

    /// Appends one entry and syncs it to disk. Returns only after the line is durable.
    pub fn append(&mut self, entry: &Entry) -> Result<(), LogError> {
        if !self.record {
            return Ok(());
        }
        let _journal = nj_core::lock_journal();
        entry.validate()?;
        let line = entry.to_line().map_err(|e| LogError::Io {
            op: "encode a log entry",
            source: io::Error::other(e),
        })?;
        let line_len = u64::try_from(line.len())
            .unwrap_or(u64::MAX)
            .saturating_add(2);
        let current = file_len(&self.path).map_err(io_err("read the log size"))?;
        if current.saturating_add(line_len) > self.max_bytes {
            self.compact()?;
            let compacted = file_len(&self.path).map_err(io_err("read the log size"))?;
            if compacted.saturating_add(line_len) > self.max_bytes {
                return Err(LogError::Full);
            }
        }
        if ends_without_break(&self.path).map_err(io_err("read the log tail"))? {
            self.trim_torn_tail()?;
        }
        let mut bytes = Vec::with_capacity(line.len().saturating_add(1));
        bytes.extend_from_slice(line.as_bytes());
        bytes.push(b'\n');

        let created = !self.path.exists();
        ensure_private_dir(&self.dir).map_err(io_err("create the journal directory"))?;
        let mut file = open_append(&self.path).map_err(io_err("open the mutation log"))?;
        file.write_all(&bytes)
            .map_err(io_err("write the mutation log"))?;
        file.sync_all().map_err(io_err("sync the mutation log"))?;
        if created {
            sync_dir(&self.dir).map_err(io_err("sync the journal directory"))?;
        }
        Ok(())
    }

    /// Cuts off a last line that has no line break. Such a line comes from an append whose sync
    /// never returned, so the mutation it describes never started. Without the cut, the next
    /// append would join it and make one damaged line.
    fn trim_torn_tail(&mut self) -> Result<(), LogError> {
        let bytes =
            read_bounded(&self.path, self.max_bytes).map_err(io_err("read the mutation log"))?;
        let keep = bytes
            .iter()
            .rposition(|b| *b == b'\n')
            .map_or(0, |pos| pos.saturating_add(1));
        let keep = u64::try_from(keep).unwrap_or(u64::MAX);
        let file = OpenOptions::new()
            .write(true)
            .open(&self.path)
            .map_err(io_err("open the mutation log"))?;
        file.set_len(keep)
            .map_err(io_err("cut the torn log tail"))?;
        file.sync_all().map_err(io_err("sync the mutation log"))
    }

    /// Reads the whole log. An absent log is an empty scan.
    pub fn scan(&self) -> Result<Scan, LogError> {
        let bytes = match read_bounded(&self.path, self.max_bytes) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Scan::default()),
            Err(e) => {
                return Err(LogError::Io {
                    op: "read the mutation log",
                    source: e,
                });
            }
        };
        Ok(parse_log(&bytes))
    }

    /// Rewrites the log with only the latest line of every open entry. Refuses when the log has
    /// a damaged line, because that line could be an open entry. The rewrite goes to a
    /// temporary file that is synced and renamed over the log, then the directory is synced, so
    /// a crash leaves the old or the new log, never a mix. The log is scanned again afterwards.
    pub fn compact(&mut self) -> Result<(), LogError> {
        let _journal = nj_core::lock_journal();
        let scan = self.scan()?;
        self.damaged = scan.damaged_lines;
        if scan.damaged_lines > 0 {
            return Err(LogError::Damaged(scan.damaged_lines));
        }
        self.rewrite_open_entries(&scan)?;
        self.damaged = self.scan()?.damaged_lines;
        Ok(())
    }

    /// Moves every damaged line to [`QUARANTINE_FILE`] and rewrites the log with the latest line
    /// of every valid open entry. Afterwards the log accepts `pending` lines again. Returns the
    /// number of lines moved.
    ///
    /// Only restore-all, after it restored every open entry, may call this: a damaged line could be an open entry whose prior value is then lost to
    /// restore-all.
    ///
    /// The damaged lines are added to the quarantine file and synced before the log is
    /// rewritten. A crash between the two steps leaves the damaged log in place, and the next
    /// call adds the same lines to the quarantine file again. Nothing is lost.
    ///
    /// # Errors
    /// [`LogError::QuarantineFull`] when the quarantine file would pass [`MAX_LOG_BYTES`]. The
    /// log then stays damaged.
    pub fn quarantine_damaged(&mut self) -> Result<usize, LogError> {
        let _journal = nj_core::lock_journal();
        let bytes = match read_bounded(&self.path, self.max_bytes) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                self.damaged = 0;
                return Ok(0);
            }
            Err(e) => {
                return Err(LogError::Io {
                    op: "read the mutation log",
                    source: e,
                });
            }
        };
        let scan = parse_log(&bytes);
        if scan.damaged_lines == 0 {
            self.damaged = 0;
            return Ok(0);
        }
        let mut damaged = Vec::new();
        for line in complete_lines(&bytes) {
            if parse_line(line).is_none() {
                damaged.extend_from_slice(line);
                damaged.push(b'\n');
            }
        }
        let quarantine = self.dir.join(QUARANTINE_FILE);
        let mut kept = match read_bounded(&quarantine, MAX_LOG_BYTES) {
            Ok(kept) => kept,
            Err(e) if e.kind() == io::ErrorKind::NotFound => Vec::new(),
            Err(e) if e.kind() == io::ErrorKind::InvalidData => {
                return Err(LogError::QuarantineFull);
            }
            Err(e) => {
                return Err(LogError::Io {
                    op: "read the quarantine file",
                    source: e,
                });
            }
        };
        let total = kept.len().saturating_add(damaged.len());
        if u64::try_from(total).unwrap_or(u64::MAX) > MAX_LOG_BYTES {
            return Err(LogError::QuarantineFull);
        }
        kept.extend_from_slice(&damaged);
        let temp = self.dir.join(format!(".{QUARANTINE_FILE}.tmp"));
        write_synced(&temp, &kept).map_err(io_err("write the quarantine file"))?;
        fs::rename(&temp, &quarantine).map_err(io_err("rename the quarantine file"))?;
        sync_dir(&self.dir).map_err(io_err("sync the journal directory"))?;

        self.rewrite_open_entries(&scan)?;
        self.damaged = self.scan()?.damaged_lines;
        Ok(scan.damaged_lines)
    }

    /// Replaces the log with the latest line of every open entry of `scan`.
    fn rewrite_open_entries(&self, scan: &Scan) -> Result<(), LogError> {
        let mut text = String::new();
        for entry in scan.open_entries() {
            let line = entry.to_line().map_err(|e| LogError::Io {
                op: "encode a log entry",
                source: io::Error::other(e),
            })?;
            text.push_str(&line);
            text.push('\n');
        }
        ensure_private_dir(&self.dir).map_err(io_err("create the journal directory"))?;
        let temp = self.dir.join(format!(".{LOG_FILE}.tmp"));
        write_synced(&temp, text.as_bytes()).map_err(io_err("write the compacted log"))?;
        fs::rename(&temp, &self.path).map_err(io_err("rename the compacted log"))?;
        sync_dir(&self.dir).map_err(io_err("sync the journal directory"))
    }
}

/// Splits the log into lines and parses each one.
fn parse_log(bytes: &[u8]) -> Scan {
    let mut scan = Scan {
        // The last line has no line break: an append was cut short. A cut line is never used,
        // even when it parses, because its fsync never returned.
        torn_tail: bytes.last().is_some_and(|b| *b != b'\n'),
        ..Scan::default()
    };
    for line in complete_lines(bytes) {
        match parse_line(line) {
            Some(entry) => scan.entries.push(entry),
            // A line of a removed kind is dropped: nothing can revert it, and it is not damage.
            None if is_removed_kind(line) => {}
            None => scan.damaged_lines = scan.damaged_lines.saturating_add(1),
        }
    }
    scan
}

/// The lines of `bytes` that end with a line break, without the break. Empty lines and a last
/// line without a break are left out.
fn complete_lines(bytes: &[u8]) -> impl Iterator<Item = &[u8]> {
    // Everything before the last line break. Without a break this is empty, and the one empty
    // item that `split` gives for it is dropped by the filter.
    let end = bytes.iter().rposition(|b| *b == b'\n').unwrap_or(0);
    bytes
        .get(..end)
        .unwrap_or_default()
        .split(|b| *b == b'\n')
        .filter(|line| !line.is_empty())
}

/// One complete line as an entry, or `None` when it is too long, not UTF-8 or not a valid entry.
fn parse_line(line: &[u8]) -> Option<Entry> {
    if line.len() > MAX_LINE_BYTES {
        return None;
    }
    std::str::from_utf8(line).ok().and_then(Entry::from_line)
}

/// True when `line` is a valid JSON line whose kind was removed from the writer (the USB
/// functions kind of an older build).
fn is_removed_kind(line: &[u8]) -> bool {
    serde_json::from_slice::<serde_json::Value>(line)
        .ok()
        .and_then(|value| {
            value
                .get("kind")
                .and_then(|kind| kind.as_str().map(str::to_owned))
        })
        .is_some_and(|kind| kind == "usb_functions")
}

fn file_len(path: &Path) -> io::Result<u64> {
    match fs::metadata(path) {
        Ok(meta) => Ok(meta.len()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(0),
        Err(e) => Err(e),
    }
}

/// True when the file exists, is not empty and its last byte is not a line break.
fn ends_without_break(path: &Path) -> io::Result<bool> {
    use std::io::{Seek, SeekFrom};
    let mut file = match File::open(path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
    };
    if file.metadata()?.len() == 0 {
        return Ok(false);
    }
    file.seek(SeekFrom::End(-1))?;
    let mut last = [0u8; 1];
    file.read_exact(&mut last)?;
    Ok(last != *b"\n")
}

/// Reads at most `limit` bytes. A longer file is an `InvalidData` error.
fn read_bounded(path: &Path, limit: u64) -> io::Result<Vec<u8>> {
    let file = File::open(path)?;
    let mut bytes = Vec::new();
    file.take(limit.saturating_add(1)).read_to_end(&mut bytes)?;
    if u64::try_from(bytes.len()).unwrap_or(u64::MAX) > limit {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "the mutation log is larger than its limit",
        ));
    }
    Ok(bytes)
}

fn open_append(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.append(true).create(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)
}

fn write_synced(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut options = OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path)?;
    file.write_all(bytes)?;
    file.sync_all()
}

/// Creates `dir` and any missing parent with mode 0700. When it creates a directory, it syncs
/// that directory's parent, so the new directory survives a power loss.
fn ensure_private_dir(dir: &Path) -> io::Result<()> {
    if dir.is_dir() {
        return Ok(());
    }
    // The missing directories, deepest first. The walk is bounded by the depth of the path.
    let missing: Vec<&Path> = dir.ancestors().take_while(|d| !d.exists()).collect();
    let mut builder = fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.create(dir)?;
    // Sync from the top down: each parent records its new child.
    for created in missing.iter().rev() {
        if let Some(parent) = created.parent().filter(|p| !p.as_os_str().is_empty()) {
            sync_dir(parent)?;
        }
    }
    Ok(())
}

/// Syncs a directory so that a new file or a rename in it survives a power loss. Windows
/// cannot open a directory as a file, and the bridge runs only on Android.
fn sync_dir(dir: &Path) -> io::Result<()> {
    #[cfg(unix)]
    File::open(dir)?.sync_all()?;
    #[cfg(not(unix))]
    let _ = dir;
    Ok(())
}
