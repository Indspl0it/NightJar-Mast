//! The persistent modem restart record.
//!
//! The record counts the modem restarts that the bridge saw, and keeps the time of the newest
//! eight. It lives in one small file in the bridge state directory, so it survives the death of
//! the app and the restart of the bridge. The app reads it in `HelloAck` at every connection, and
//! each live `ModemCrash` event carries the same number, so the app sees every restart once.
//!
//! A restart is a change of the modem to the running state from a state that is not running, the
//! same rule that the app uses for its reconcile request. A crash (a change to the crashed state)
//! does not count by itself: the restart that follows it counts.
//!
//! The file has a fixed layout (magic, version, generation, count, up to eight entries and a
//! checksum) and the reader checks every byte of it. A file that is missing, damaged or from
//! another version starts a new generation, a random number that is never 0. The count restarts at 0
//! with a new generation, so the app can tell a new record from a record that went back in time.
//! Nothing here panics on bad input, and no step waits or retries.

use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::{SystemTime, UNIX_EPOCH};

use nj_proto::v1::modem_crash::ModemState;
use nj_proto::v1::{ModemCrash, ModemRestartEntry, ModemRestartRecord};

/// The record file name, in the bridge state directory.
pub(crate) const FILE_NAME: &str = "modem_restarts.njm";

/// The most restarts that the record keeps entries for.
pub(crate) const MAX_RECENT: usize = 8;

const MAGIC: [u8; 4] = *b"NJMR";
const VERSION: u8 = 2;
/// Magic (4), version (1), generation (8), count (8), entry count (1).
const HEADER_BYTES: usize = 22;
/// The shortest entry: elapsed time (8), wall time (8), crash time (8), crash marker seq (8),
/// flags (1), subsystem length (1). The subsystem name follows.
const ENTRY_BYTES: usize = 34;
/// The longest subsystem name that an entry keeps, in bytes.
pub(crate) const MAX_SUBSYSTEM: usize = 32;
const SUM_BYTES: usize = 8;
const FLAG_AFTER_CRASH: u8 = 0b01;
const FLAG_DEVCOREDUMP: u8 = 0b10;
const FLAGS_MASK: u8 = FLAG_AFTER_CRASH | FLAG_DEVCOREDUMP;
/// The largest file that the reader accepts. A full record with the longest names is 558 bytes.
const MAX_FILE_BYTES: u64 = 1024;

/// One modem restart.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub(crate) struct Restart {
    /// `CLOCK_BOOTTIME` of the restart, in nanoseconds.
    pub elapsed_ns: u64,
    /// Wall-clock time of the restart, in milliseconds.
    pub wall_ms: i64,
    /// `CLOCK_BOOTTIME` of the crash event before the restart, or 0 when none came before.
    pub crash_ts_elapsed_ns: u64,
    /// The seq of the crash marker that the crash snapshot sink wrote for the crash before this
    /// restart, or 0 when none is known. It links the restart to the 60 s snapshot.
    pub crash_marker_seq: u64,
    /// The remote processor name of the modem (for example `modem`), at most [`MAX_SUBSYSTEM`]
    /// bytes of `a-z A-Z 0-9 _ -`.
    pub subsystem: String,
    /// True when the modem crashed before it came back.
    pub after_crash: bool,
    /// True when a device core dump appeared near the change.
    pub devcoredump: bool,
}

/// Why a record file was refused.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct DecodeError(&'static str);

impl std::fmt::Display for DecodeError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str(self.0)
    }
}

impl std::error::Error for DecodeError {}

/// The record: a generation, the count of that generation and the newest restarts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Record {
    generation: u64,
    count: u64,
    /// Oldest first, at most [`MAX_RECENT`].
    recent: Vec<Restart>,
}

impl Record {
    /// An empty record of a new generation. A generation of 0 reads as 1.
    pub(crate) fn new(generation: u64) -> Self {
        Self {
            generation: generation.max(1),
            count: 0,
            recent: Vec::new(),
        }
    }

    /// The generation. Never 0.
    pub(crate) fn generation(&self) -> u64 {
        self.generation
    }

    /// The restarts of this generation. It stops at `u64::MAX`.
    pub(crate) fn count(&self) -> u64 {
        self.count
    }

    /// The newest restarts, oldest first. The wire form reads the list in `to_proto`; only tests
    /// need this view.
    #[cfg(test)]
    pub(crate) fn recent(&self) -> &[Restart] {
        &self.recent
    }

    /// Adds one restart. The count stops at `u64::MAX`, and the entry list keeps the newest
    /// [`MAX_RECENT`].
    pub(crate) fn push(&mut self, restart: Restart) {
        self.count = self.count.saturating_add(1);
        self.recent.push(restart);
        let excess = self.recent.len().saturating_sub(MAX_RECENT);
        if excess > 0 {
            self.recent.drain(..excess);
        }
    }

    /// The bytes of the record file.
    pub(crate) fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(
            HEADER_BYTES
                .saturating_add(
                    self.recent
                        .len()
                        .saturating_mul(ENTRY_BYTES.saturating_add(MAX_SUBSYSTEM)),
                )
                .saturating_add(SUM_BYTES),
        );
        out.extend_from_slice(&MAGIC);
        out.push(VERSION);
        out.extend_from_slice(&self.generation.to_le_bytes());
        out.extend_from_slice(&self.count.to_le_bytes());
        // At most MAX_RECENT (8), so the cast cannot lose bits.
        out.push(u8::try_from(self.recent.len()).unwrap_or(0));
        for restart in &self.recent {
            out.extend_from_slice(&restart.elapsed_ns.to_le_bytes());
            out.extend_from_slice(&restart.wall_ms.to_le_bytes());
            out.extend_from_slice(&restart.crash_ts_elapsed_ns.to_le_bytes());
            out.extend_from_slice(&restart.crash_marker_seq.to_le_bytes());
            let mut flags = 0;
            if restart.after_crash {
                flags |= FLAG_AFTER_CRASH;
            }
            if restart.devcoredump {
                flags |= FLAG_DEVCOREDUMP;
            }
            out.push(flags);
            let name = restart.subsystem.as_bytes();
            let name = name.get(..MAX_SUBSYSTEM).unwrap_or(name);
            // At most MAX_SUBSYSTEM (32), so the conversion cannot fail.
            out.push(u8::try_from(name.len()).unwrap_or(0));
            out.extend_from_slice(name);
        }
        let sum = checksum(&out);
        out.extend_from_slice(&sum.to_le_bytes());
        out
    }

    /// Reads a record file.
    ///
    /// # Errors
    ///
    /// [`DecodeError`] for a file of the wrong size, magic, version, checksum, flags, generation
    /// or counts.
    pub(crate) fn decode(bytes: &[u8]) -> Result<Self, DecodeError> {
        let split = bytes
            .len()
            .checked_sub(SUM_BYTES)
            .ok_or(DecodeError("too short"))?;
        let (body, sum_bytes) = bytes
            .split_at_checked(split)
            .ok_or(DecodeError("too short"))?;
        let stored: [u8; 8] = sum_bytes
            .try_into()
            .map_err(|_| DecodeError("bad checksum field"))?;
        if checksum(body) != u64::from_le_bytes(stored) {
            return Err(DecodeError("checksum does not match"));
        }
        let mut reader = Reader {
            bytes: body,
            pos: 0,
        };
        if reader.take(MAGIC.len()) != Some(MAGIC.as_slice()) {
            return Err(DecodeError("bad magic"));
        }
        if reader.u8() != Some(VERSION) {
            return Err(DecodeError("unknown version"));
        }
        let generation = reader.u64().ok_or(DecodeError("too short"))?;
        let count = reader.u64().ok_or(DecodeError("too short"))?;
        let entries = usize::from(reader.u8().ok_or(DecodeError("too short"))?);
        if generation == 0 {
            return Err(DecodeError("generation is 0"));
        }
        if entries > MAX_RECENT {
            return Err(DecodeError("too many entries"));
        }
        if !u64::try_from(entries).is_ok_and(|n| n <= count) {
            return Err(DecodeError("more entries than restarts"));
        }
        let mut recent = Vec::with_capacity(entries);
        for _ in 0..entries {
            let elapsed_ns = reader.u64().ok_or(DecodeError("too short"))?;
            let wall_ms = reader.i64().ok_or(DecodeError("too short"))?;
            let crash_ts_elapsed_ns = reader.u64().ok_or(DecodeError("too short"))?;
            let crash_marker_seq = reader.u64().ok_or(DecodeError("too short"))?;
            let flags = reader.u8().ok_or(DecodeError("too short"))?;
            if flags & !FLAGS_MASK != 0 {
                return Err(DecodeError("unknown flags"));
            }
            let name_len = usize::from(reader.u8().ok_or(DecodeError("too short"))?);
            if name_len > MAX_SUBSYSTEM {
                return Err(DecodeError("subsystem name too long"));
            }
            let name = reader.take(name_len).ok_or(DecodeError("too short"))?;
            if !name.iter().all(|byte| is_name_byte(*byte)) {
                return Err(DecodeError("bad subsystem name"));
            }
            recent.push(Restart {
                elapsed_ns,
                wall_ms,
                crash_ts_elapsed_ns,
                crash_marker_seq,
                subsystem: String::from_utf8_lossy(name).into_owned(),
                after_crash: flags & FLAG_AFTER_CRASH != 0,
                devcoredump: flags & FLAG_DEVCOREDUMP != 0,
            });
        }
        if reader.pos != body.len() {
            return Err(DecodeError("bytes after the last entry"));
        }
        Ok(Self {
            generation,
            count,
            recent,
        })
    }

    /// The IPC message of the record.
    pub(crate) fn to_proto(&self) -> ModemRestartRecord {
        ModemRestartRecord {
            generation: self.generation,
            count: self.count,
            recent: self
                .recent
                .iter()
                .map(|restart| ModemRestartEntry {
                    elapsed_ns: restart.elapsed_ns,
                    wall_ms: restart.wall_ms,
                    crash_ts_elapsed_ns: restart.crash_ts_elapsed_ns,
                    crash_marker_seq: restart.crash_marker_seq,
                    subsystem: restart.subsystem.clone(),
                    after_crash: restart.after_crash,
                    devcoredump: restart.devcoredump,
                })
                .collect(),
        }
    }
}

/// True for a byte of a subsystem name: `a-z A-Z 0-9 _ -`.
fn is_name_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-'
}

/// The subsystem name for the record: only name bytes, at most [`MAX_SUBSYSTEM`].
pub(crate) fn clean_subsystem(name: &str) -> String {
    name.bytes()
        .filter(|byte| is_name_byte(*byte))
        .take(MAX_SUBSYSTEM)
        .map(char::from)
        .collect()
}

/// FNV-1a over `bytes`. It finds a damaged file. It is not a defence against a writer.
fn checksum(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// Reads fixed-size fields from a slice and never indexes it.
struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, len: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(len)?;
        let slice = self.bytes.get(self.pos..end)?;
        self.pos = end;
        Some(slice)
    }

    fn u8(&mut self) -> Option<u8> {
        self.take(1)?.first().copied()
    }

    fn u64(&mut self) -> Option<u64> {
        let bytes: [u8; 8] = self.take(8)?.try_into().ok()?;
        Some(u64::from_le_bytes(bytes))
    }

    fn i64(&mut self) -> Option<i64> {
        let bytes: [u8; 8] = self.take(8)?.try_into().ok()?;
        Some(i64::from_le_bytes(bytes))
    }
}

/// How [`Store::open`] found the file.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum LoadOutcome {
    /// The file was read.
    Loaded,
    /// There was no file. A new generation starts.
    Missing,
    /// The file could not be read or was refused. A new generation starts.
    Damaged,
}

/// The number that a restart or crash event carries.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Stamp {
    /// The generation of the record.
    pub generation: u64,
    /// The count of the record, with this event.
    pub count: u64,
    /// For a restart: the seq of the crash marker before it (0 when none is known). 0 for every
    /// other change.
    pub crash_marker_seq: u64,
}

/// What a modem state change means for the record and for the app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ChangeKind {
    /// The modem crashed.
    Crash,
    /// The modem came back after a state that was not running.
    Restart,
    /// Any other change.
    Other,
}

/// The kind of a modem state change.
pub(crate) fn change_kind(crash: &ModemCrash) -> ChangeKind {
    let to = crash.to_state();
    let from = crash.from_state();
    if to == ModemState::Crashed {
        ChangeKind::Crash
    } else if to == ModemState::Running && from != ModemState::Running {
        ChangeKind::Restart
    } else {
        ChangeKind::Other
    }
}

struct Inner {
    record: Record,
    /// `CLOCK_BOOTTIME` of the newest crash event that no restart took yet, or 0.
    pending_crash_ns: u64,
    /// The seq of the crash marker that the snapshot sink wrote for that crash, or 0.
    pending_marker_seq: u64,
}

/// The record in memory and in its file. One instance for the process.
///
/// Two locks: `inner` guards the record in memory and is never held during file I/O; `file`
/// orders the writes of the file. A writer takes `file`, then copies the record under `inner`
/// and writes that copy, so the last write always holds the newest record.
pub(crate) struct Store {
    path: PathBuf,
    inner: Mutex<Inner>,
    file: Mutex<()>,
}

impl Store {
    /// Opens the record in `dir`. A missing, unreadable or damaged file starts a new generation
    /// (`new_generation`), which is written at once so that the generation stays the same until
    /// the next restart.
    pub(crate) fn open(dir: &Path, new_generation: u64) -> (Self, LoadOutcome) {
        let path = dir.join(FILE_NAME);
        let (record, outcome) = match read_file(&path) {
            Ok(Some(record)) => (record, LoadOutcome::Loaded),
            Ok(None) => (Record::new(new_generation), LoadOutcome::Missing),
            Err(why) => {
                log::warn!("restart record: refused, a new generation starts: {why}");
                (Record::new(new_generation), LoadOutcome::Damaged)
            }
        };
        let store = Self {
            path,
            inner: Mutex::new(Inner {
                record,
                pending_crash_ns: 0,
                pending_marker_seq: 0,
            }),
            file: Mutex::new(()),
        };
        if outcome != LoadOutcome::Loaded {
            let record = store.snapshot();
            if let Err(err) = store.persist(&record) {
                log::warn!("restart record: the new file was not written: {err}");
            }
        }
        (store, outcome)
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// A copy of the record.
    pub(crate) fn snapshot(&self) -> Record {
        self.lock().record.clone()
    }

    /// Notes the seq of the crash marker that the crash snapshot sink wrote for the crash event
    /// at `crash_ts_elapsed_ns` (`CLOCK_BOOTTIME` of that event, 0 when not known).
    ///
    /// The sink runs on the writer thread, and the restart is stamped on the normalize thread,
    /// so the marker can come before or after the restart of its crash:
    /// - The crash still waits for its restart: the restart takes the marker.
    /// - The restart of that crash is already in the record with no marker: its entry gets the
    ///   marker now and the file is written again.
    /// - A crash time of 0 cannot be matched: the next restart takes the marker, as before.
    /// - Any other marker belongs to an older crash that a newer crash replaced: it is dropped.
    pub(crate) fn note_crash_marker(&self, seq: u64, crash_ts_elapsed_ns: i64) {
        let crash_ns = u64::try_from(crash_ts_elapsed_ns).unwrap_or(0);
        let patched = {
            let mut inner = self.lock();
            if crash_ns == 0 || inner.pending_crash_ns == crash_ns {
                inner.pending_marker_seq = seq;
                false
            } else if let Some(entry) = inner.record.recent.iter_mut().rev().find(|entry| {
                entry.after_crash
                    && entry.crash_marker_seq == 0
                    && entry.crash_ts_elapsed_ns == crash_ns
            }) {
                entry.crash_marker_seq = seq;
                true
            } else {
                log::debug!("restart record: crash marker {seq} links to no crash");
                false
            }
        };
        if patched {
            self.save();
        }
    }

    /// Takes one modem state change into the record and returns the number that the event
    /// carries. A crash only notes its time. A restart adds one entry and writes the file. A
    /// failed write is logged: the count in memory is right and the next write carries it.
    pub(crate) fn observe(&self, crash: &ModemCrash, ts_elapsed_ns: i64, wall_ms: i64) -> Stamp {
        let (stamp, changed) = self.take(crash, ts_elapsed_ns, wall_ms);
        if changed {
            self.save();
        }
        stamp
    }

    /// The memory part of [`Store::observe`]: the stamp, and true when the record changed.
    fn take(&self, crash: &ModemCrash, ts_elapsed_ns: i64, wall_ms: i64) -> (Stamp, bool) {
        let kind = change_kind(crash);
        let mut inner = self.lock();
        let elapsed_ns = u64::try_from(ts_elapsed_ns).unwrap_or(0);
        let mut crash_marker_seq = 0;
        match kind {
            ChangeKind::Crash => {
                inner.pending_crash_ns = elapsed_ns;
                inner.pending_marker_seq = 0;
            }
            ChangeKind::Restart => {
                let crash_ts_elapsed_ns = inner.pending_crash_ns;
                inner.pending_crash_ns = 0;
                crash_marker_seq = inner.pending_marker_seq;
                inner.pending_marker_seq = 0;
                inner.record.push(Restart {
                    elapsed_ns,
                    wall_ms,
                    crash_ts_elapsed_ns,
                    crash_marker_seq,
                    subsystem: clean_subsystem(&crash.subsystem),
                    after_crash: crash.from_state() == ModemState::Crashed
                        || crash_ts_elapsed_ns != 0,
                    devcoredump: crash.devcoredump,
                });
            }
            ChangeKind::Other => {}
        }
        let stamp = Stamp {
            generation: inner.record.generation(),
            count: inner.record.count(),
            crash_marker_seq,
        };
        (stamp, kind == ChangeKind::Restart)
    }

    /// Writes the newest record to the file. The memory lock is held only for the copy, never
    /// for the I/O. A failed write is logged: the record in memory is right and the next write
    /// carries it.
    fn save(&self) {
        let _file = self.file.lock().unwrap_or_else(PoisonError::into_inner);
        let record = self.snapshot();
        if let Err(err) = self.persist(&record) {
            log::warn!("restart record: the file was not written: {err}");
        }
    }

    /// Writes the file through a temporary file and a rename, so a reader sees the old or the
    /// new record and never a part of one.
    fn persist(&self, record: &Record) -> io::Result<()> {
        let temp = self.path.with_extension("njm.tmp");
        let mut file = fs::File::create(&temp)?;
        file.write_all(&record.encode())?;
        file.sync_all()?;
        drop(file);
        fs::rename(&temp, &self.path)
    }
}

/// The record of the file: `Ok(None)` when there is no file.
fn read_file(path: &Path) -> Result<Option<Record>, String> {
    let meta = match fs::metadata(path) {
        Ok(meta) => meta,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(err) => return Err(err.to_string()),
    };
    if !meta.is_file() || meta.len() > MAX_FILE_BYTES {
        return Err("not a record file".to_owned());
    }
    let bytes = fs::read(path).map_err(|err| err.to_string())?;
    Record::decode(&bytes)
        .map(Some)
        .map_err(|err| err.to_string())
}

/// A new generation: the wall clock in nanoseconds, never 0.
pub(crate) fn fresh_generation() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(1, |elapsed| {
            u64::try_from(elapsed.as_nanos()).unwrap_or(u64::MAX)
        })
        .max(1)
}

static GLOBAL: OnceLock<Store> = OnceLock::new();

/// Opens the process-wide record in `dir` once. A second call keeps the first.
pub(crate) fn init_global(dir: &Path) -> &'static Store {
    GLOBAL.get_or_init(|| {
        let (store, outcome) = Store::open(dir, fresh_generation());
        let record = store.snapshot();
        log::info!(
            "restart record: {outcome:?}, generation {}, {} restarts",
            record.generation(),
            record.count()
        );
        store
    })
}

/// The process-wide record, or `None` before [`init_global`].
pub(crate) fn global() -> Option<&'static Store> {
    GLOBAL.get()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn restart(elapsed_ns: u64) -> Restart {
        Restart {
            elapsed_ns,
            wall_ms: 1_700_000_000_000,
            crash_ts_elapsed_ns: 0,
            crash_marker_seq: 0,
            subsystem: String::new(),
            after_crash: false,
            devcoredump: false,
        }
    }

    fn change(from: ModemState, to: ModemState) -> ModemCrash {
        ModemCrash {
            subsystem: "modem".to_owned(),
            from_state: from as i32,
            to_state: to as i32,
            ..Default::default()
        }
    }

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "nj-restart-record-{name}-{}-{}",
            std::process::id(),
            fresh_generation()
        ));
        fs::create_dir_all(&dir).expect("temp dir");
        dir
    }

    #[test]
    fn empty_record_round_trips() {
        let record = Record::new(5);
        assert_eq!(Record::decode(&record.encode()), Ok(record));
    }

    #[test]
    fn generation_zero_reads_as_one() {
        assert_eq!(Record::new(0).generation(), 1);
    }

    #[test]
    fn full_record_round_trips_with_flags() {
        let mut record = Record::new(9);
        record.push(Restart {
            elapsed_ns: 1,
            wall_ms: -2,
            crash_ts_elapsed_ns: 3,
            crash_marker_seq: 0,
            subsystem: String::new(),
            after_crash: true,
            devcoredump: true,
        });
        record.push(restart(4));
        assert_eq!(Record::decode(&record.encode()), Ok(record.clone()));
        assert_eq!(record.count(), 2);
    }

    #[test]
    fn entry_list_keeps_the_newest_eight_and_the_count_goes_on() {
        let mut record = Record::new(1);
        for n in 1..=20_u64 {
            record.push(restart(n));
        }
        assert_eq!(record.count(), 20);
        assert_eq!(record.recent().len(), MAX_RECENT);
        assert_eq!(record.recent().first().map(|r| r.elapsed_ns), Some(13));
        assert_eq!(record.recent().last().map(|r| r.elapsed_ns), Some(20));
        assert_eq!(Record::decode(&record.encode()), Ok(record));
    }

    #[test]
    fn count_stops_at_the_largest_number() {
        let mut record = Record::new(1);
        record.count = u64::MAX;
        record.push(restart(1));
        assert_eq!(record.count(), u64::MAX);
        assert_eq!(record.recent().len(), 1);
        assert_eq!(Record::decode(&record.encode()), Ok(record));
    }

    #[test]
    fn full_record_size_is_the_documented_bound() {
        let mut record = Record::new(1);
        for n in 0..MAX_RECENT as u64 {
            record.push(restart(n));
        }
        let len = record.encode().len() as u64;
        assert_eq!(len, 302);
        assert!(len <= MAX_FILE_BYTES);
        // The longest names.
        let mut record = Record::new(1);
        for n in 0..MAX_RECENT as u64 {
            let mut entry = restart(n);
            entry.subsystem = "a".repeat(MAX_SUBSYSTEM);
            record.push(entry);
        }
        let len = record.encode().len() as u64;
        assert_eq!(len, 558);
        assert!(len <= MAX_FILE_BYTES);
    }

    #[test]
    fn subsystem_name_is_cleaned_and_round_trips() {
        assert_eq!(clean_subsystem("modem"), "modem");
        assert_eq!(clean_subsystem("m o/dém-1_x"), "modm-1_x");
        assert_eq!(clean_subsystem(&"z".repeat(99)).len(), MAX_SUBSYSTEM);
        let mut record = Record::new(2);
        let mut entry = restart(1);
        entry.subsystem = "modem".to_owned();
        entry.crash_marker_seq = u64::MAX;
        record.push(entry);
        assert_eq!(Record::decode(&record.encode()), Ok(record));
    }

    #[test]
    fn a_bad_subsystem_name_is_refused_even_with_a_good_checksum() {
        // Name length 33.
        let mut body = vec![b'N', b'J', b'M', b'R', 2];
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.push(1);
        body.extend_from_slice(&[0; 33]);
        body.push(33);
        body.extend_from_slice(&[b'a'; 33]);
        let sum = checksum(&body);
        body.extend_from_slice(&sum.to_le_bytes());
        assert_eq!(
            Record::decode(&body),
            Err(DecodeError("subsystem name too long"))
        );
        // A name byte outside the set.
        let mut body = vec![b'N', b'J', b'M', b'R', 2];
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.push(1);
        body.extend_from_slice(&[0; 33]);
        body.push(1);
        body.push(b'/');
        let sum = checksum(&body);
        body.extend_from_slice(&sum.to_le_bytes());
        assert_eq!(
            Record::decode(&body),
            Err(DecodeError("bad subsystem name"))
        );
    }

    #[test]
    fn a_version_one_file_starts_a_new_generation() {
        let dir = temp_dir("v1");
        let mut old = vec![b'N', b'J', b'M', b'R', 1];
        old.extend_from_slice(&1_u64.to_le_bytes());
        old.extend_from_slice(&0_u64.to_le_bytes());
        old.push(0);
        let sum = checksum(&old);
        old.extend_from_slice(&sum.to_le_bytes());
        fs::write(dir.join(FILE_NAME), &old).expect("write");
        let (_, outcome) = Store::open(&dir, 8);
        assert_eq!(outcome, LoadOutcome::Damaged);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_crash_marker_is_taken_once_by_the_restart_of_its_crash() {
        use ModemState::{Crashed, Running};
        let dir = temp_dir("marker");
        let (store, _) = Store::open(&dir, 3);
        store.note_crash_marker(7, 0);
        // A new crash starts over: the old marker belongs to an older crash.
        let _ = store.observe(&change(Running, Crashed), 10, 10);
        let stamp = store.observe(&change(Crashed, Running), 20, 20);
        assert_eq!(stamp.crash_marker_seq, 0);
        let _ = store.observe(&change(Running, Crashed), 30, 30);
        store.note_crash_marker(11, 30);
        let taken = store.observe(&change(Crashed, Running), 40, 40);
        assert_eq!(taken.crash_marker_seq, 11);
        let planned = store.observe(&change(ModemState::Offline, Running), 50, 50);
        assert_eq!(planned.crash_marker_seq, 0);
        let _ = fs::remove_dir_all(&dir);
    }

    /// The marker of the newest entry in the file, read back from the disk.
    fn marker_on_disk(dir: &Path) -> Option<u64> {
        match read_file(&dir.join(FILE_NAME)) {
            Ok(Some(record)) => record.recent().last().map(|entry| entry.crash_marker_seq),
            _ => None,
        }
    }

    #[test]
    fn a_restart_stamped_before_its_crash_marker_still_links_to_it() {
        use ModemState::{Crashed, Running};
        let dir = temp_dir("race-restart-first");
        let (store, _) = Store::open(&dir, 4);
        let store = std::sync::Arc::new(store);
        // The writer thread waits until the normalize thread stamped the crash and its restart,
        // then notes the marker of the crash: the order that lost the link.
        let (stamped_tx, stamped_rx) = std::sync::mpsc::channel::<()>();
        let writer_store = std::sync::Arc::clone(&store);
        let writer = std::thread::spawn(move || {
            assert_eq!(stamped_rx.recv(), Ok(()));
            writer_store.note_crash_marker(21, 100);
        });
        let normalize_store = std::sync::Arc::clone(&store);
        let normalize = std::thread::spawn(move || {
            let _ = normalize_store.observe(&change(Running, Crashed), 100, 1_000);
            let stamp = normalize_store.observe(&change(Crashed, Running), 900, 2_000);
            assert_eq!(stamp.crash_marker_seq, 0);
            assert_eq!(stamped_tx.send(()), Ok(()));
        });
        assert!(normalize.join().is_ok());
        assert!(writer.join().is_ok());
        let record = store.snapshot();
        let entry = record
            .recent()
            .last()
            .map(|e| (e.crash_ts_elapsed_ns, e.crash_marker_seq));
        assert_eq!(entry, Some((100, 21)));
        assert_eq!(marker_on_disk(&dir), Some(21));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_crash_marker_noted_before_the_restart_links_as_before() {
        use ModemState::{Crashed, Running};
        let dir = temp_dir("race-marker-first");
        let (store, _) = Store::open(&dir, 4);
        let store = std::sync::Arc::new(store);
        let _ = store.observe(&change(Running, Crashed), 100, 1_000);
        // The normalize thread waits until the writer thread noted the marker, then stamps the
        // restart.
        let (noted_tx, noted_rx) = std::sync::mpsc::channel::<()>();
        let writer_store = std::sync::Arc::clone(&store);
        let writer = std::thread::spawn(move || {
            writer_store.note_crash_marker(22, 100);
            assert_eq!(noted_tx.send(()), Ok(()));
        });
        let normalize_store = std::sync::Arc::clone(&store);
        let normalize = std::thread::spawn(move || {
            assert_eq!(noted_rx.recv(), Ok(()));
            normalize_store
                .observe(&change(Crashed, Running), 900, 2_000)
                .crash_marker_seq
        });
        assert!(writer.join().is_ok());
        assert_eq!(normalize.join().ok(), Some(22));
        assert_eq!(marker_on_disk(&dir), Some(22));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_late_marker_of_an_older_crash_changes_no_entry() {
        use ModemState::{Crashed, Running};
        let dir = temp_dir("race-old-marker");
        let (store, _) = Store::open(&dir, 4);
        let _ = store.observe(&change(Running, Crashed), 100, 1_000);
        let _ = store.observe(&change(Crashed, Running), 900, 2_000);
        store.note_crash_marker(23, 100);
        // A second crash and restart, then a marker with a crash time that matches neither.
        let _ = store.observe(&change(Running, Crashed), 3_000, 4_000);
        store.note_crash_marker(24, 50);
        let stamp = store.observe(&change(Crashed, Running), 3_500, 5_000);
        assert_eq!(stamp.crash_marker_seq, 0);
        let markers: Vec<u64> = store
            .snapshot()
            .recent()
            .iter()
            .map(|entry| entry.crash_marker_seq)
            .collect();
        assert_eq!(markers, vec![23, 0]);
        // A marker that is already set is never replaced.
        store.note_crash_marker(25, 100);
        let first = store
            .snapshot()
            .recent()
            .first()
            .map(|entry| entry.crash_marker_seq);
        assert_eq!(first, Some(23));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn golden_bytes_of_a_small_record() {
        let mut record = Record::new(0x0102_0304_0506_0708);
        record.push(Restart {
            elapsed_ns: 0x10,
            wall_ms: 0x20,
            crash_ts_elapsed_ns: 0x30,
            crash_marker_seq: 0x40,
            subsystem: "mss".to_owned(),
            after_crash: true,
            devcoredump: false,
        });
        let bytes = record.encode();
        let mut expected = vec![b'N', b'J', b'M', b'R', 2];
        expected.extend_from_slice(&[8, 7, 6, 5, 4, 3, 2, 1]);
        expected.extend_from_slice(&[1, 0, 0, 0, 0, 0, 0, 0]);
        expected.push(1);
        expected.extend_from_slice(&[0x10, 0, 0, 0, 0, 0, 0, 0]);
        expected.extend_from_slice(&[0x20, 0, 0, 0, 0, 0, 0, 0]);
        expected.extend_from_slice(&[0x30, 0, 0, 0, 0, 0, 0, 0]);
        expected.extend_from_slice(&[0x40, 0, 0, 0, 0, 0, 0, 0]);
        expected.push(1);
        expected.push(3);
        expected.extend_from_slice(b"mss");
        let sum = checksum(&expected);
        expected.extend_from_slice(&sum.to_le_bytes());
        assert_eq!(bytes, expected);
    }

    #[test]
    fn every_damage_is_refused_and_none_panics() {
        let mut record = Record::new(3);
        record.push(restart(7));
        let good = record.encode();
        // Every cut of the file.
        for len in 0..good.len() {
            assert!(Record::decode(&good[..len]).is_err(), "cut at {len}");
        }
        // Every single changed byte.
        for at in 0..good.len() {
            let mut bad = good.clone();
            bad[at] ^= 0x01;
            assert!(Record::decode(&bad).is_err(), "flip at {at}");
        }
        // Extra bytes at the end.
        let mut longer = good;
        longer.push(0);
        assert!(Record::decode(&longer).is_err());
    }

    #[test]
    fn a_correct_checksum_does_not_excuse_bad_content() {
        // Generation 0.
        let mut body = vec![b'N', b'J', b'M', b'R', 2];
        body.extend_from_slice(&[0; 8]);
        body.extend_from_slice(&[0; 8]);
        body.push(0);
        let sum = checksum(&body);
        body.extend_from_slice(&sum.to_le_bytes());
        assert_eq!(Record::decode(&body), Err(DecodeError("generation is 0")));
        // Nine entries.
        let mut body = vec![b'N', b'J', b'M', b'R', 2];
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.extend_from_slice(&9_u64.to_le_bytes());
        body.push(9);
        body.extend_from_slice(&[0; 9 * ENTRY_BYTES]);
        let sum = checksum(&body);
        body.extend_from_slice(&sum.to_le_bytes());
        assert_eq!(Record::decode(&body), Err(DecodeError("too many entries")));
        // More entries than restarts.
        let mut body = vec![b'N', b'J', b'M', b'R', 2];
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.extend_from_slice(&0_u64.to_le_bytes());
        body.push(1);
        body.extend_from_slice(&[0; ENTRY_BYTES]);
        let sum = checksum(&body);
        body.extend_from_slice(&sum.to_le_bytes());
        assert_eq!(
            Record::decode(&body),
            Err(DecodeError("more entries than restarts"))
        );
        // Unknown flags.
        let mut body = vec![b'N', b'J', b'M', b'R', 2];
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.extend_from_slice(&1_u64.to_le_bytes());
        body.push(1);
        body.extend_from_slice(&[0; ENTRY_BYTES - 2]);
        body.push(0x80);
        body.push(0);
        let sum = checksum(&body);
        body.extend_from_slice(&sum.to_le_bytes());
        assert_eq!(Record::decode(&body), Err(DecodeError("unknown flags")));
    }

    #[test]
    fn change_kinds_follow_the_app_rule() {
        use ModemState::{Crashed, Offline, Running, Unspecified};
        assert_eq!(change_kind(&change(Running, Crashed)), ChangeKind::Crash);
        assert_eq!(change_kind(&change(Crashed, Running)), ChangeKind::Restart);
        assert_eq!(change_kind(&change(Offline, Running)), ChangeKind::Restart);
        assert_eq!(
            change_kind(&change(Unspecified, Running)),
            ChangeKind::Restart
        );
        assert_eq!(change_kind(&change(Running, Running)), ChangeKind::Other);
        assert_eq!(change_kind(&change(Running, Offline)), ChangeKind::Other);
        assert_eq!(
            change_kind(&change(Running, Unspecified)),
            ChangeKind::Other
        );
    }

    #[test]
    fn missing_file_starts_a_new_generation_and_writes_it() {
        let dir = temp_dir("missing");
        let (store, outcome) = Store::open(&dir, 77);
        assert_eq!(outcome, LoadOutcome::Missing);
        assert_eq!(store.snapshot().generation(), 77);
        assert_eq!(store.snapshot().count(), 0);
        let (again, outcome) = Store::open(&dir, 99);
        assert_eq!(outcome, LoadOutcome::Loaded);
        assert_eq!(again.snapshot().generation(), 77);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn damaged_file_starts_a_new_generation() {
        let dir = temp_dir("damaged");
        fs::write(dir.join(FILE_NAME), b"not a record").expect("write");
        let (store, outcome) = Store::open(&dir, 5);
        assert_eq!(outcome, LoadOutcome::Damaged);
        assert_eq!(store.snapshot().generation(), 5);
        assert_eq!(store.snapshot().count(), 0);
        // The damaged file was replaced by a good one.
        let (_, outcome) = Store::open(&dir, 6);
        assert_eq!(outcome, LoadOutcome::Loaded);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn oversize_file_is_refused() {
        let dir = temp_dir("oversize");
        fs::write(dir.join(FILE_NAME), vec![0_u8; 4096]).expect("write");
        let (_, outcome) = Store::open(&dir, 5);
        assert_eq!(outcome, LoadOutcome::Damaged);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn restart_counts_once_and_survives_a_new_store() {
        use ModemState::{Crashed, Running};
        let dir = temp_dir("restart");
        let (store, _) = Store::open(&dir, 11);
        // A crash only notes its time.
        let stamp = store.observe(&change(Running, Crashed), 500, 1_000);
        // The crash snapshot sink writes its marker after the event, and notes its seq.
        store.note_crash_marker(42, 500);
        assert_eq!(
            stamp,
            Stamp {
                generation: 11,
                count: 0,
                crash_marker_seq: 0
            }
        );
        // The restart counts and carries the crash time.
        let stamp = store.observe(&change(Crashed, Running), 900, 2_000);
        assert_eq!(
            stamp,
            Stamp {
                generation: 11,
                count: 1,
                crash_marker_seq: 42
            }
        );
        // A change that is no restart keeps the count.
        let stamp = store.observe(&change(Running, ModemState::Offline), 1_000, 3_000);
        assert_eq!(
            stamp,
            Stamp {
                generation: 11,
                count: 1,
                crash_marker_seq: 0
            }
        );

        let (reopened, outcome) = Store::open(&dir, 12);
        assert_eq!(outcome, LoadOutcome::Loaded);
        let record = reopened.snapshot();
        assert_eq!((record.generation(), record.count()), (11, 1));
        assert_eq!(
            record.recent(),
            &[Restart {
                elapsed_ns: 900,
                wall_ms: 2_000,
                crash_ts_elapsed_ns: 500,
                crash_marker_seq: 42,
                subsystem: "modem".to_owned(),
                after_crash: true,
                devcoredump: false,
            }]
        );
        // The crash time went with the restart: the next planned restart has none.
        let _ = reopened.observe(&change(ModemState::Offline, Running), 2_000, 4_000);
        let second = reopened.snapshot();
        assert_eq!(second.count(), 2);
        assert_eq!(second.recent().last().map(|r| r.after_crash), Some(false));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn negative_time_reads_as_zero() {
        let dir = temp_dir("negative");
        let (store, _) = Store::open(&dir, 1);
        let _ = store.observe(&change(ModemState::Offline, ModemState::Running), -5, 10);
        assert_eq!(
            store.snapshot().recent().first().map(|r| r.elapsed_ns),
            Some(0)
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn proto_copy_holds_every_field() {
        let mut record = Record::new(4);
        record.push(Restart {
            elapsed_ns: 1,
            wall_ms: 2,
            crash_ts_elapsed_ns: 3,
            crash_marker_seq: 9,
            subsystem: "modem".to_owned(),
            after_crash: true,
            devcoredump: true,
        });
        let proto = record.to_proto();
        assert_eq!((proto.generation, proto.count), (4, 1));
        assert_eq!(
            proto.recent,
            vec![ModemRestartEntry {
                elapsed_ns: 1,
                wall_ms: 2,
                crash_ts_elapsed_ns: 3,
                crash_marker_seq: 9,
                subsystem: "modem".to_owned(),
                after_crash: true,
                devcoredump: true,
            }]
        );
    }
}
