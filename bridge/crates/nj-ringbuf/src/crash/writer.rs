//! Writing, listing, reading and pruning snapshot files.

use std::fs::{self, DirBuilder, File, OpenOptions};
use std::io::{ErrorKind, Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

use crate::crash::file::{Snapshot, decode_snapshot, encode_snapshot, record_len};
use crate::crash::window::RECORD_BUDGET;
use crate::crash::{CRASH_DIR, CrashMarker, KEEP_SNAPSHOTS, MAX_SNAPSHOT_BYTES, SNAPSHOT_EXT};
use crate::ring::{RingError, RingRecord};

/// Most directory entries looked at by one listing. A directory with more entries is cut.
const MAX_DIR_ENTRIES: usize = 1024;

/// Most name candidates tried for one snapshot.
const MAX_NAME_TRIES: u64 = 16;

/// One snapshot file in the directory.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SnapshotInfo {
    /// The file path.
    pub path: PathBuf,
    /// The crash time from the file name, `CLOCK_BOOTTIME` ns.
    pub ts_elapsed_ns: u64,
    /// The file length in bytes.
    pub len: u64,
}

/// What [`CrashWriter::write`] did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WriteOutcome {
    /// The new snapshot.
    pub info: SnapshotInfo,
    /// Records in the snapshot.
    pub records: usize,
    /// Records left out: copied already into an earlier snapshot, at or above the marker seq,
    /// or over the byte budget.
    pub left_out: u64,
    /// Older snapshots deleted to keep the newest [`KEEP_SNAPSHOTS`].
    pub pruned: usize,
}

fn io(err: std::io::Error) -> RingError {
    RingError::Io(err)
}

/// Writes one snapshot file per crash and keeps the newest [`KEEP_SNAPSHOTS`].
///
/// The writer remembers the last record seq it copied, so that each record goes into at most
/// one snapshot. At open it reads that seq from the existing snapshots, so the rule holds over
/// a bridge restart too.
#[derive(Debug)]
pub struct CrashWriter {
    dir: PathBuf,
    last_copied_seq: Option<u64>,
}

impl CrashWriter {
    /// Opens `<state_dir>/crash`, creates it with mode `0700` when it is missing, deletes
    /// temporary files that a crash of the bridge left, and reads the last copied seq from the
    /// valid snapshots. Damaged snapshots are skipped.
    ///
    /// # Errors
    ///
    /// [`RingError::Io`] when the directory cannot be created or read.
    pub fn open(state_dir: &Path) -> Result<Self, RingError> {
        let dir = state_dir.join(CRASH_DIR);
        match DirBuilder::new().mode(0o700).create(&dir) {
            Ok(()) => {}
            Err(err) if err.kind() == ErrorKind::AlreadyExists => {}
            Err(err) => return Err(io(err)),
        }
        remove_temp_files(&dir)?;
        let mut last_copied_seq: Option<u64> = None;
        for info in list_in(&dir)? {
            if let Ok(snapshot) = read_snapshot(&info.path) {
                last_copied_seq = max_opt(last_copied_seq, snapshot.last_seq());
            }
        }
        Ok(Self {
            dir,
            last_copied_seq,
        })
    }

    /// The snapshot directory.
    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// The seq of the last record copied into a snapshot. `None` before the first record.
    pub fn last_copied_seq(&self) -> Option<u64> {
        self.last_copied_seq
    }

    /// Forgets the last copied seq, for example after the main ring was wiped and its seqs
    /// start again.
    pub fn reset_last_copied(&mut self) {
        self.last_copied_seq = None;
    }

    /// Writes the snapshot of `marker` with `records`.
    ///
    /// The writer keeps only records below the marker seq and above the last copied seq, in
    /// seq order without duplicates, and leaves out the oldest records when the file would
    /// pass [`MAX_SNAPSHOT_BYTES`]. A crash without such records still gets a snapshot with
    /// its marker. Then it deletes the oldest snapshots beyond [`KEEP_SNAPSHOTS`].
    ///
    /// # Errors
    ///
    /// [`RingError::Io`] when the file cannot be written or renamed. The last copied seq
    /// changes only after the file is in place.
    pub fn write(
        &mut self,
        marker: &CrashMarker,
        mut records: Vec<RingRecord>,
    ) -> Result<WriteOutcome, RingError> {
        let offered = records.len();
        let after = self.last_copied_seq;
        records.retain(|r| r.seq < marker.seq && after.is_none_or(|a| r.seq > a));
        records.sort_by_key(|r| r.seq);
        records.dedup_by_key(|r| r.seq);
        // Keep the newest records that fit the budget.
        let mut bytes: usize = 0;
        let mut keep_from = records.len();
        for (index, record) in records.iter().enumerate().rev() {
            let len = record_len(record).unwrap_or(usize::MAX);
            match bytes
                .checked_add(len)
                .filter(|total| *total <= RECORD_BUDGET)
            {
                Some(total) => {
                    bytes = total;
                    keep_from = index;
                }
                None => break,
            }
        }
        let records = records.split_off(keep_from);
        let left_out = u64::try_from(offered.saturating_sub(records.len())).unwrap_or(u64::MAX);

        let bytes = encode_snapshot(marker, &records).ok_or_else(|| {
            io(std::io::Error::new(
                ErrorKind::InvalidData,
                "snapshot records do not fit the file format",
            ))
        })?;
        let path = self.write_file(marker, &bytes)?;
        if let Some(last) = records.last() {
            self.last_copied_seq = max_opt(self.last_copied_seq, Some(last.seq));
        }
        let pruned = prune(&self.dir)?;
        Ok(WriteOutcome {
            info: SnapshotInfo {
                path,
                ts_elapsed_ns: marker.ts_elapsed_ns,
                len: u64::try_from(bytes.len()).unwrap_or(u64::MAX),
            },
            records: records.len(),
            left_out,
            pruned,
        })
    }

    /// Writes `bytes` to a free name `<ts>.njr` through a synced temporary file.
    fn write_file(&self, marker: &CrashMarker, bytes: &[u8]) -> Result<PathBuf, RingError> {
        let mut ts = marker.ts_elapsed_ns;
        let mut tries: u64 = 0;
        let final_path = loop {
            let candidate = self.dir.join(format!("{ts}.{SNAPSHOT_EXT}"));
            if !candidate.exists() {
                break candidate;
            }
            tries = tries.saturating_add(1);
            if tries >= MAX_NAME_TRIES {
                return Err(io(std::io::Error::new(
                    ErrorKind::AlreadyExists,
                    "no free snapshot name",
                )));
            }
            // Same crash time as an earlier snapshot: the next nanosecond keeps names in order.
            ts = ts.saturating_add(1);
        };
        let temp = self.dir.join(format!(".{ts}.{SNAPSHOT_EXT}.tmp"));
        if let Err(err) = write_synced(&self.dir, &temp, &final_path, bytes) {
            let _ = fs::remove_file(&temp);
            return Err(io(err));
        }
        Ok(final_path)
    }
}

/// Writes `bytes` to `temp`, syncs it, renames it to `final_path` and syncs `dir`.
fn write_synced(dir: &Path, temp: &Path, final_path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let mut file = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(temp)?;
    file.write_all(bytes)?;
    file.sync_all()?;
    fs::rename(temp, final_path)?;
    File::open(dir)?.sync_all()
}

fn max_opt(a: Option<u64>, b: Option<u64>) -> Option<u64> {
    match (a, b) {
        (Some(x), Some(y)) => Some(x.max(y)),
        (x, None) => x,
        (None, y) => y,
    }
}

/// The crash time in a snapshot file name `<ts>.njr`. `None` for any other name.
fn parse_name(name: &str) -> Option<u64> {
    let stem = name.strip_suffix(SNAPSHOT_EXT)?.strip_suffix('.')?;
    if stem.is_empty() || !stem.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    stem.parse().ok()
}

fn list_in(dir: &Path) -> Result<Vec<SnapshotInfo>, RingError> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == ErrorKind::NotFound => return Ok(Vec::new()),
        Err(err) => return Err(io(err)),
    };
    let mut out = Vec::new();
    for entry in entries.take(MAX_DIR_ENTRIES) {
        let Ok(entry) = entry else { continue };
        let Some(ts) = entry.file_name().to_str().and_then(parse_name) else {
            continue;
        };
        let Ok(meta) = entry.metadata() else { continue };
        if !meta.is_file() {
            continue;
        }
        out.push(SnapshotInfo {
            path: entry.path(),
            ts_elapsed_ns: ts,
            len: meta.len(),
        });
    }
    out.sort_by(|a, b| {
        a.ts_elapsed_ns
            .cmp(&b.ts_elapsed_ns)
            .then(a.path.cmp(&b.path))
    });
    Ok(out)
}

fn remove_temp_files(dir: &Path) -> Result<(), RingError> {
    let entries = fs::read_dir(dir).map_err(io)?;
    for entry in entries.take(MAX_DIR_ENTRIES) {
        let Ok(entry) = entry else { continue };
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if name.starts_with('.') && name.ends_with(".tmp") {
            let _ = fs::remove_file(entry.path());
        }
    }
    Ok(())
}

/// Deletes the oldest snapshots beyond [`KEEP_SNAPSHOTS`]. Returns how many it deleted.
fn prune(dir: &Path) -> Result<usize, RingError> {
    let list = list_in(dir)?;
    let extra = list.len().saturating_sub(KEEP_SNAPSHOTS);
    let mut removed = 0usize;
    for info in list.iter().take(extra) {
        match fs::remove_file(&info.path) {
            Ok(()) => removed = removed.saturating_add(1),
            Err(err) if err.kind() == ErrorKind::NotFound => {}
            Err(err) => return Err(io(err)),
        }
    }
    Ok(removed)
}

/// The snapshots in `<state_dir>/crash`, oldest first. This is the list that `RingDrain`
/// offers with `kind=crash_snapshot`. It does not depend on the main ring.
///
/// # Errors
///
/// [`RingError::Io`] when the directory exists but cannot be read.
pub fn list_snapshots(state_dir: &Path) -> Result<Vec<SnapshotInfo>, RingError> {
    list_in(&state_dir.join(CRASH_DIR))
}

/// Reads and checks one snapshot file.
///
/// # Errors
///
/// [`RingError::Io`] when the file cannot be read, is longer than [`MAX_SNAPSHOT_BYTES`] or is
/// not a valid snapshot.
pub fn read_snapshot(path: &Path) -> Result<Snapshot, RingError> {
    let file = File::open(path).map_err(io)?;
    let limit = u64::try_from(MAX_SNAPSHOT_BYTES).unwrap_or(u64::MAX);
    let mut bytes = Vec::new();
    // One byte more than the limit shows a file that is too long without reading all of it.
    file.take(limit.saturating_add(1))
        .read_to_end(&mut bytes)
        .map_err(io)?;
    decode_snapshot(&bytes)
        .map_err(|reason| io(std::io::Error::new(ErrorKind::InvalidData, reason)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_parse_only_in_the_exact_form() {
        assert_eq!(parse_name("123.njr"), Some(123));
        assert_eq!(parse_name("0.njr"), Some(0));
        assert_eq!(parse_name(".123.njr.tmp"), None);
        assert_eq!(parse_name("12a.njr"), None);
        assert_eq!(parse_name(".njr"), None);
        assert_eq!(parse_name("123.njrx"), None);
        assert_eq!(parse_name("-1.njr"), None);
        assert_eq!(parse_name("99999999999999999999999.njr"), None);
    }

    #[test]
    fn max_opt_keeps_the_larger_value() {
        assert_eq!(max_opt(None, None), None);
        assert_eq!(max_opt(Some(3), None), Some(3));
        assert_eq!(max_opt(None, Some(4)), Some(4));
        assert_eq!(max_opt(Some(9), Some(4)), Some(9));
    }
}
