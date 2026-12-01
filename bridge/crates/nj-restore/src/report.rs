//! The restore report: `restore/restore-<unix ms>.json` in the bridge state directory.
//!
//! One JSON object for each run:
//!
//! ```text
//! {"version":1,"source":"cli","unix_ms":1700000000000,"all_reverted":false,"exit_code":2,
//!  "log":{"damaged_lines":0,"torn_tail":false,"quarantine":"not_needed",
//!         "quarantined_lines":0,"quarantine_reason":null,"error":null},
//!  "entries":[{"txn":7,"kind":"efs2","target":"efs:/nv/item_files/test/flag",
//!              "result":"reverted","already_prior":false,"already_closed":false,
//!              "recorded":true,"reason":null,"readback":"01"}]}
//! ```
//!
//! `result` is `reverted` or `revert_failed`. `readback` is the value read back after the
//! revert (lower case hexadecimal, or `ABSENT` when the target does not exist), or null when
//! nothing was read back. The entries are in the order of the reverts, newest first.
//!
//! Durability: the report goes to a temporary file that is synced and renamed, then the
//! directory is synced. A crash leaves the whole report or no report.
//!
//! Delivery: a restore from the command line runs without the app. Its report stays
//! undelivered until the bridge sends it to the app and calls [`mark_delivered`]. The file
//! [`DELIVERED_FILE`] holds the time of the newest delivered report.
//!
//! Bounds: the directory keeps the newest [`MAX_REPORTS`] reports. A report file larger than
//! [`MAX_REPORT_BYTES`] is not read.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

use nj_writer::log::entry::Value;
use serde_json::{Value as Json, json};

use crate::engine::{Item, ItemResult, Quarantine, RestoreRun};

/// The report directory inside the bridge state directory.
pub const RESTORE_DIR: &str = "restore";
/// The file that holds the time of the newest delivered report.
pub const DELIVERED_FILE: &str = "delivered";
/// The report format version.
pub const REPORT_VERSION: u64 = 1;
/// The most reports the directory keeps.
pub const MAX_REPORTS: usize = 32;
/// The largest report file that [`undelivered_reports`] reads.
pub const MAX_REPORT_BYTES: u64 = 16 * 1024 * 1024;
/// The most directory entries one listing reads.
const MAX_DIR_ENTRIES: usize = 1024;
/// The most file names a write tries when a name is in use.
const MAX_NAME_TRIES: u64 = 1000;
/// The prefix and the suffix of a report file name.
const NAME_PREFIX: &str = "restore-";
const NAME_SUFFIX: &str = ".json";

/// Who started the restore.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Source {
    /// The `restore-all` command, without the app (for example the module scripts).
    Cli,
    /// The app, over IPC.
    App,
}

impl Source {
    fn text(self) -> &'static str {
        match self {
            Self::Cli => "cli",
            Self::App => "app",
        }
    }
}

/// Why a report could not be written or read.
#[derive(Debug, thiserror::Error)]
pub enum ReportError {
    /// A file operation failed.
    #[error("{op}: {source}")]
    Io {
        /// What failed.
        op: &'static str,
        /// The cause.
        #[source]
        source: io::Error,
    },
    /// Every candidate file name was in use.
    #[error("no free report file name")]
    NoName,
}

fn io_err(op: &'static str) -> impl FnOnce(io::Error) -> ReportError {
    move |source| ReportError::Io { op, source }
}

/// The JSON report of `run`.
pub fn to_json(run: &RestoreRun, source: Source, unix_ms: u64) -> Json {
    let (quarantine, moved, reason) = match &run.quarantine {
        Quarantine::NotNeeded => ("not_needed", 0, None),
        Quarantine::Moved(moved) => ("moved", *moved, None),
        Quarantine::Kept(reason) => ("kept", 0, Some(reason.clone())),
    };
    json!({
        "version": REPORT_VERSION,
        "source": source.text(),
        "unix_ms": unix_ms,
        "all_reverted": run.all_reverted(),
        "exit_code": run.exit_code(),
        "log": {
            "damaged_lines": run.damaged_lines,
            "torn_tail": run.torn_tail,
            "quarantine": quarantine,
            "quarantined_lines": moved,
            "quarantine_reason": reason,
            "error": run.log_error,
        },
        "entries": run.items.iter().map(item_json).collect::<Vec<_>>(),
    })
}

fn item_json(item: &Item) -> Json {
    let (result, already_prior, already_closed, recorded, reason) = match item.result {
        ItemResult::Reverted {
            already_prior,
            recorded,
        } => ("reverted", already_prior, false, recorded, None),
        ItemResult::AlreadyClosed => ("reverted", false, true, true, None),
        ItemResult::RevertFailed { reason } => ("revert_failed", false, false, false, Some(reason)),
        ItemResult::Refused { reason } => ("revert_failed", false, false, false, Some(reason)),
        // The value stays as it is and the entry is closed. The app does not count it as put
        // back: the result names why.
        ItemResult::ChangedOutside { recorded } => {
            ("changed_outside", false, false, recorded, None)
        }
        ItemResult::FirmwareChanged { recorded } => {
            ("firmware_changed", false, false, recorded, None)
        }
        // The entry stays open: a later run, or a new install, tries it again.
        ItemResult::Skipped { reason } => ("skipped", false, false, false, Some(reason)),
    };
    json!({
        "txn": item.txn,
        "kind": serde_json::to_value(item.kind).unwrap_or(Json::Null),
        "target": item.target,
        "result": result,
        "already_prior": already_prior,
        "already_closed": already_closed,
        "recorded": recorded,
        "reason": reason,
        "note": item.note,
        "readback": item.readback().map(Value::to_text),
    })
}

/// Writes the report of `run` to `restore/restore-<unix_ms>.json` and returns its path. When
/// that name is in use, the next free millisecond is used. Old reports beyond [`MAX_REPORTS`]
/// are removed afterwards.
pub fn write_report(
    state_dir: &Path,
    run: &RestoreRun,
    source: Source,
    unix_ms: u64,
) -> Result<PathBuf, ReportError> {
    let dir = state_dir.join(RESTORE_DIR);
    ensure_private_dir(&dir).map_err(io_err("create the restore directory"))?;
    let (path, ms) = free_name(&dir, unix_ms)?;
    let mut text = to_json(run, source, ms).to_string();
    text.push('\n');
    write_atomic(&dir, &path, text.as_bytes())?;
    prune(&dir);
    Ok(path)
}

/// The first `restore-<ms>.json` from `unix_ms` on that does not exist.
fn free_name(dir: &Path, unix_ms: u64) -> Result<(PathBuf, u64), ReportError> {
    let mut ms = unix_ms;
    for _ in 0..MAX_NAME_TRIES {
        let path = dir.join(report_name(ms));
        if !path.exists() {
            return Ok((path, ms));
        }
        ms = ms.checked_add(1).ok_or(ReportError::NoName)?;
    }
    Err(ReportError::NoName)
}

fn report_name(ms: u64) -> String {
    format!("{NAME_PREFIX}{ms}{NAME_SUFFIX}")
}

/// The time in a report file name, or `None` for any other name.
fn report_ms(name: &str) -> Option<u64> {
    let digits = name.strip_prefix(NAME_PREFIX)?.strip_suffix(NAME_SUFFIX)?;
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok()
}

/// The times of the report files in `dir`, oldest first. An absent directory has none.
fn report_times(dir: &Path) -> Result<Vec<u64>, ReportError> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => {
            return Err(ReportError::Io {
                op: "list the restore directory",
                source: e,
            });
        }
    };
    let mut times: Vec<u64> = entries
        .take(MAX_DIR_ENTRIES)
        .filter_map(Result::ok)
        .filter_map(|entry| entry.file_name().to_str().and_then(report_ms))
        .collect();
    times.sort_unstable();
    times.dedup();
    Ok(times)
}

/// Removes the oldest reports beyond [`MAX_REPORTS`]. A failure only leaves an extra file.
fn prune(dir: &Path) {
    let times = match report_times(dir) {
        Ok(times) => times,
        Err(err) => {
            log::warn!("restore: old reports were not removed: {err}");
            return;
        }
    };
    let extra = times.len().saturating_sub(MAX_REPORTS);
    for ms in times.iter().take(extra) {
        if let Err(err) = fs::remove_file(dir.join(report_name(*ms))) {
            log::warn!("restore: an old report was not removed: {err}");
        }
    }
}

/// One entry of a stored report.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredEntry {
    /// The journal transaction.
    pub txn: u64,
    /// The target in text form.
    pub target: String,
    /// True when the prior value is in place (`result` is `reverted`).
    pub reverted: bool,
    /// The value read back after the revert.
    pub readback: Option<Value>,
}

/// A report that a restore without the app wrote.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredReport {
    /// The time in the file name.
    pub unix_ms: u64,
    /// True when the restore reverted every open entry.
    pub all_reverted: bool,
    /// The entries, in the order of the reverts.
    pub entries: Vec<StoredEntry>,
}

/// The reports of command line restores that the app has not received, oldest first. A
/// report that cannot be read or parsed is left out and logged.
pub fn undelivered_reports(state_dir: &Path) -> Result<Vec<StoredReport>, ReportError> {
    let dir = state_dir.join(RESTORE_DIR);
    let delivered = delivered_ms(&dir)?;
    let mut reports = Vec::new();
    for ms in report_times(&dir)? {
        if delivered.is_some_and(|done| ms <= done) {
            continue;
        }
        match read_report(&dir.join(report_name(ms)), ms) {
            Some(report) => reports.push(report),
            None => log::info!(
                "restore: the report of {ms} is from the app or cannot be read; it is not sent"
            ),
        }
    }
    Ok(reports)
}

/// Records that every report up to `unix_ms` reached the app. The time never goes back.
pub fn mark_delivered(state_dir: &Path, unix_ms: u64) -> Result<(), ReportError> {
    let dir = state_dir.join(RESTORE_DIR);
    if delivered_ms(&dir)?.is_some_and(|done| done >= unix_ms) {
        return Ok(());
    }
    ensure_private_dir(&dir).map_err(io_err("create the restore directory"))?;
    let text = format!("{unix_ms}\n");
    write_atomic(&dir, &dir.join(DELIVERED_FILE), text.as_bytes())
}

/// The time in [`DELIVERED_FILE`]. An absent file is `None`; a file that does not hold a
/// number counts as absent, so the reports are sent again rather than lost.
fn delivered_ms(dir: &Path) -> Result<Option<u64>, ReportError> {
    match read_bounded(&dir.join(DELIVERED_FILE), 64) {
        Ok(bytes) => Ok(std::str::from_utf8(&bytes)
            .ok()
            .and_then(|text| text.trim().parse().ok())),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) if e.kind() == io::ErrorKind::InvalidData => Ok(None),
        Err(e) => Err(ReportError::Io {
            op: "read the delivered report time",
            source: e,
        }),
    }
}

/// Reads one report of a command line restore. `None` when it cannot be read, is not valid,
/// or came from the app.
fn read_report(path: &Path, unix_ms: u64) -> Option<StoredReport> {
    let bytes = read_bounded(path, MAX_REPORT_BYTES).ok()?;
    let json: Json = serde_json::from_slice(&bytes).ok()?;
    if json.get("version")?.as_u64()? != REPORT_VERSION {
        return None;
    }
    if json.get("source")?.as_str()? != Source::Cli.text() {
        return None;
    }
    let all_reverted = json.get("all_reverted")?.as_bool()?;
    let entries = json
        .get("entries")?
        .as_array()?
        .iter()
        .map(stored_entry)
        .collect::<Option<Vec<_>>>()?;
    Some(StoredReport {
        unix_ms,
        all_reverted,
        entries,
    })
}

fn stored_entry(json: &Json) -> Option<StoredEntry> {
    let readback = match json.get("readback")? {
        Json::Null => None,
        Json::String(text) => Some(Value::from_text(text)?),
        _ => return None,
    };
    Some(StoredEntry {
        txn: json.get("txn")?.as_u64()?,
        target: json.get("target")?.as_str()?.to_owned(),
        reverted: json.get("result")?.as_str()? == "reverted",
        readback,
    })
}

/// Reads at most `limit` bytes. A longer file is `InvalidData`.
fn read_bounded(path: &Path, limit: u64) -> io::Result<Vec<u8>> {
    let file = File::open(path)?;
    let mut bytes = Vec::new();
    file.take(limit.saturating_add(1)).read_to_end(&mut bytes)?;
    if u64::try_from(bytes.len()).unwrap_or(u64::MAX) > limit {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "the file is too large",
        ));
    }
    Ok(bytes)
}

/// Writes `bytes` to a temporary file in `dir`, syncs it, renames it to `path` and syncs `dir`.
fn write_atomic(dir: &Path, path: &Path, bytes: &[u8]) -> Result<(), ReportError> {
    let name = path
        .file_name()
        .and_then(|name| name.to_str())
        .unwrap_or("report");
    let tmp = dir.join(format!(".{name}.tmp"));
    let mut file = open_private(&tmp).map_err(io_err("create a temporary report file"))?;
    file.write_all(bytes)
        .map_err(io_err("write a temporary report file"))?;
    file.sync_all()
        .map_err(io_err("sync a temporary report file"))?;
    drop(file);
    fs::rename(&tmp, path).map_err(io_err("rename a report file"))?;
    sync_dir(dir).map_err(io_err("sync the restore directory"))
}

#[cfg(unix)]
fn open_private(path: &Path) -> io::Result<File> {
    use std::os::unix::fs::OpenOptionsExt;
    OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(path)
}

#[cfg(not(unix))]
fn open_private(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .open(path)
}

#[cfg(unix)]
fn ensure_private_dir(dir: &Path) -> io::Result<()> {
    use std::os::unix::fs::DirBuilderExt;
    match fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(dir)
    {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists && dir.is_dir() => Ok(()),
        Err(e) => Err(e),
    }
}

#[cfg(not(unix))]
fn ensure_private_dir(dir: &Path) -> io::Result<()> {
    fs::create_dir_all(dir)
}

#[cfg(unix)]
fn sync_dir(dir: &Path) -> io::Result<()> {
    File::open(dir)?.sync_all()
}

#[cfg(not(unix))]
fn sync_dir(_dir: &Path) -> io::Result<()> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn report_names_parse_only_the_report_pattern() {
        assert_eq!(
            report_ms("restore-1700000000000.json"),
            Some(1_700_000_000_000)
        );
        assert_eq!(report_ms(&report_name(42)), Some(42));
        for bad in [
            "restore-.json",
            "restore-12a.json",
            "restore-12.json.tmp",
            ".restore-12.json.tmp",
            "delivered",
            "restore-+12.json",
            "restore-99999999999999999999999.json",
        ] {
            assert_eq!(report_ms(bad), None, "{bad}");
        }
    }
}
