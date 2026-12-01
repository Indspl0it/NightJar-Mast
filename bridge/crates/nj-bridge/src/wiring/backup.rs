//! Wiring of the partition backup reader.
//!
//! The backup component adds no transport, decoder, normalizer or sink, so [`register`] adds
//! nothing to the registry. It is used through these functions:
//!
//! * The `PARTITION_BACKUP` command handler calls [`start_backup_job`]. A backup reads about
//!   800 MB twice on the reference phone, so it runs as a job on its own thread and the command
//!   answers at once with the job status. One job runs at a time; a start while a job runs
//!   gives the status of that job. The job reads the modem `EXT_BUILD_ID` first
//!   ([`current_modem_build`]), because a backup without a build cannot be matched to a modem
//!   build. Its time
//!   limit scales with its size ([`JOB_BASE`] plus the planned bytes at [`JOB_MIN_RATE`]).
//! * The app polls the job and the backup state with `PARTITION_HASH` and an empty partition
//!   name ([`status_payload`]). `PARTITION_HASH` with a partition name gives the size and
//!   SHA-256 of that live partition ([`hash_payload`]).
//! * [`latest_valid_backup`] finds the newest backup for the current modem build whose `modemst1` and
//!   `modemst2` files still give the manifest hashes. The status payload reports it. The guarded
//!   writer does not need a backup.
//!
//! # Status payload
//!
//! Little-endian. Text fields are a `u8` length and that many UTF-8 bytes.
//!
//! The backup part is computed also while a job runs: the folder of a running job has no
//! manifest yet, so it never counts.
//!
//! ```text
//! u8   version (1)
//! u8   job phase: 0 no job since the bridge started, 1 running, 2 done, 3 failed
//! u32  partitions planned          u32  partitions done
//! u64  bytes planned               u64  bytes read
//! u64  job time limit in ms (0 before the plan)
//! u64  job run time in ms
//! u64  job start, Unix time in ms
//! text job error code (empty unless failed)
//! u8   1 when a valid backup exists for the current modem build, else 0
//! if 1:
//!   [32] SHA-256 of manifest.json
//!   u64  backup time, Unix ms (the manifest ts_unix_ms)
//!   text modem build of the manifest
//!   text backup folder name
//!   u8   entry count, then per entry: text partition, u64 size, [32] SHA-256
//! if 0:
//!   text reason: modem_build_unknown or no_valid_backup
//! ```
//!
//! # Hash payload
//!
//! `u64 size | [32] SHA-256`, little-endian.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use log::{info, warn};

use nj_backup::gate::folder_key;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, GenericEvent, NormalizedEvent, Source};

use nj_backup::{
    BackupError, BackupOutcome, GateRefusal, MANIFEST_FILE, Manifest, Progress, ProgressSnapshot,
    ReaderConfig, hash_partition, latest_valid_with, modem_fs_partitions, read_manifest,
    run_backup_with_progress,
};

use super::Registry;
use super::wiring_profile::PROFILE;

/// The modem file system partitions of the active device profile, or the generic default.
pub(crate) fn active_modem_fs() -> Vec<String> {
    modem_fs_partitions(&PROFILE.active().profile.modem_fs_partitions)
}

/// The backup component adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// The base time limit of a backup job.
pub(crate) const JOB_BASE: Duration = Duration::from_secs(60);

/// The slowest read rate that still counts as a working backup: 8 MiB/s. The reference phone
/// reads several hundred MiB/s, so only a stuck read passes the limit.
pub(crate) const JOB_MIN_RATE: u64 = 8 * 1024 * 1024;

/// The version of the status payload.
const STATUS_VERSION: u8 = 1;

/// The largest manifest that the status hashes.
const MAX_MANIFEST_BYTES: u64 = 1024 * 1024;

/// Time limit of the modem build read.
const BUILD_READ_TIMEOUT: Duration = Duration::from_secs(2);

/// The phase of the backup job.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub(crate) enum JobPhase {
    /// No job since the bridge started.
    #[default]
    Idle,
    /// A job runs.
    Running,
    /// The last job made a complete backup.
    Done,
    /// The last job failed. It left no manifest.
    Failed,
}

impl JobPhase {
    const fn code(self) -> u8 {
        match self {
            Self::Idle => 0,
            Self::Running => 1,
            Self::Done => 2,
            Self::Failed => 3,
        }
    }
}

/// The state of the backup job.
#[derive(Debug, Clone, Default)]
pub(crate) struct JobStatus {
    /// The phase.
    pub(crate) phase: JobPhase,
    /// The progress of the running or the last job.
    pub(crate) progress: ProgressSnapshot,
    /// The start of the running or the last job, Unix time in ms.
    pub(crate) started_unix_ms: u64,
    /// Why the last job failed. Empty unless failed.
    pub(crate) error_code: &'static str,
    /// The backup that the last complete job made.
    pub(crate) outcome: Option<BackupOutcome>,
}

/// The job slot: the status and, while a job runs, its live progress.
#[derive(Default)]
struct JobSlot {
    status: JobStatus,
    live: Option<Arc<Progress>>,
}

static JOB: Mutex<JobSlot> = Mutex::new(JobSlot {
    status: JobStatus {
        phase: JobPhase::Idle,
        progress: ProgressSnapshot {
            total_partitions: 0,
            done_partitions: 0,
            total_bytes: 0,
            done_bytes: 0,
            limit_ms: 0,
            elapsed_ms: 0,
        },
        started_unix_ms: 0,
        error_code: "",
        outcome: None,
    },
    live: None,
});

/// The `type` of the [`GenericEvent`] that reports the job to the app.
pub(crate) const JOB_EVENT_TYPE: &str = "backup_job";

/// The job phases that the event reports in its `phase` field.
const EVENT_STARTED: &str = "started";
const EVENT_PROGRESS: &str = "progress";
const EVENT_DONE: &str = "done";
const EVENT_FAILED: &str = "failed";

/// Where the job events go. The IPC wiring sets it when the server runs.
type JobPublisher = Box<dyn Fn(NormalizedEvent) + Send + Sync>;
static PUBLISHER: OnceLock<JobPublisher> = OnceLock::new();

/// Sets the place that gets the job events. Only the first call counts.
pub(crate) fn set_job_publisher(publisher: JobPublisher) {
    if PUBLISHER.set(publisher).is_err() {
        warn!("backup: the job event publisher was already set");
    }
}

/// The event for one job change. The fields are text:
/// `phase` (started, progress, done or failed), `started_unix_ms`, `partitions_done`,
/// `partitions_total`, `bytes_done`, `bytes_total`, `limit_ms` and, for a failed job, `error_code`.
pub(crate) fn job_event(
    phase: &str,
    snapshot: &ProgressSnapshot,
    started_unix_ms: u64,
    error_code: &str,
    backend: &str,
) -> NormalizedEvent {
    let mut fields = std::collections::BTreeMap::new();
    fields.insert("phase".to_owned(), phase.to_owned());
    fields.insert("started_unix_ms".to_owned(), started_unix_ms.to_string());
    fields.insert(
        "partitions_done".to_owned(),
        snapshot.done_partitions.to_string(),
    );
    fields.insert(
        "partitions_total".to_owned(),
        snapshot.total_partitions.to_string(),
    );
    fields.insert("bytes_done".to_owned(), snapshot.done_bytes.to_string());
    fields.insert("bytes_total".to_owned(), snapshot.total_bytes.to_string());
    fields.insert("limit_ms".to_owned(), snapshot.limit_ms.to_string());
    if !error_code.is_empty() {
        fields.insert("error_code".to_owned(), error_code.to_owned());
    }
    NormalizedEvent {
        ts_elapsed_ns: nj_remoteproc::boottime_ns(),
        sim: -1,
        source: Source::Bridge as i32,
        confidence: Confidence::High as i32,
        backend: backend.to_owned(),
        ts_wall_ms: i64::try_from(unix_ms_now()).unwrap_or(0),
        body: Some(Body::GenericEvent(GenericEvent {
            r#type: JOB_EVENT_TYPE.to_owned(),
            fields,
        })),
        ..NormalizedEvent::default()
    }
}

/// Sends a job event to the app, when a publisher is set.
fn publish_job_event(phase: &str, snapshot: &ProgressSnapshot, started: u64, error_code: &str) {
    if let Some(publisher) = PUBLISHER.get() {
        publisher(job_event(
            phase,
            snapshot,
            started,
            error_code,
            crate::backend::active(),
        ));
    }
}

/// The observer of the live progress: a plan was made, a partition is done, or the bytes done
/// grew by a step. It sends a `progress` event with the numbers of that moment.
fn progress_notice() {
    let reading = {
        let slot = job();
        slot.live
            .as_ref()
            .map(|live| (live.snapshot(), slot.status.started_unix_ms))
    };
    if let Some((snapshot, started)) = reading {
        publish_job_event(EVENT_PROGRESS, &snapshot, started, "");
    }
}

/// Wakes the threads that wait for the job to end. It pairs with the [`JOB`] lock.
static JOB_ENDED: Condvar = Condvar::new();

/// The modem build, once read. A firmware update needs a reboot, which restarts the bridge.
static BUILD: Mutex<Option<String>> = Mutex::new(None);

fn job() -> MutexGuard<'static, JobSlot> {
    // A panic in the job thread leaves at worst an old status, which the next job replaces.
    JOB.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The job status now. While a job runs, the progress is read live.
pub(crate) fn job_status() -> JobStatus {
    let slot = job();
    let mut status = slot.status.clone();
    if let Some(live) = &slot.live {
        status.progress = live.snapshot();
    }
    status
}

/// Blocks until the job is not running or `timeout` passes, then gives the job status. The wait
/// ends on the notice of the job thread, not on a timer: the limit is only the longest a caller
/// is willing to wait for one request.
pub(crate) fn wait_job_end(timeout: Duration) -> JobStatus {
    let until = Instant::now().checked_add(timeout);
    let mut slot = job();
    while slot.status.phase == JobPhase::Running {
        let left = until.map_or(timeout, |at| at.saturating_duration_since(Instant::now()));
        if left.is_zero() {
            break;
        }
        slot = JOB_ENDED
            .wait_timeout(slot, left)
            .unwrap_or_else(PoisonError::into_inner)
            .0;
    }
    drop(slot);
    job_status()
}

/// Starts a backup job of `partitions` under `state_dir`, unless one runs. Returns the job
/// status after the start.
pub(crate) fn start_backup_job(state_dir: &Path, partitions: Vec<String>) -> JobStatus {
    let config = ReaderConfig::device(state_dir);
    start_job_with(
        config,
        partitions,
        Progress::new(JOB_BASE, JOB_MIN_RATE),
        current_modem_build,
    )
}

/// [`start_backup_job`] with the reader setup, the progress and the build source given, so
/// tests can run a job on fake partitions.
fn start_job_with(
    config: ReaderConfig,
    partitions: Vec<String>,
    progress: Progress,
    build: fn() -> Option<String>,
) -> JobStatus {
    let mut slot = job();
    if slot.status.phase == JobPhase::Running {
        drop(slot);
        return job_status();
    }
    let started = unix_ms_now();
    let live = Arc::new(progress.with_observer(Arc::new(progress_notice)));
    slot.live = Some(Arc::clone(&live));
    slot.status = JobStatus {
        phase: JobPhase::Running,
        progress: ProgressSnapshot::default(),
        started_unix_ms: started,
        error_code: "",
        outcome: None,
    };
    let thread_live = Arc::clone(&live);
    // The start event goes out before the thread starts, so a `progress` or `failed` event of the
    // job can never come before it. The job lock is held: the job thread waits for it.
    publish_job_event(EVENT_STARTED, &ProgressSnapshot::default(), started, "");
    let spawned = std::thread::Builder::new()
        .name("nj-backup".to_owned())
        .spawn(move || run_job(&config, &partitions, &thread_live, started, build));
    if let Err(err) = spawned {
        warn!("backup: job thread not started: {err}");
        slot.live = None;
        slot.status.phase = JobPhase::Failed;
        slot.status.error_code = "backup_failed";
    }
    let phase = slot.status.phase;
    drop(slot);
    JOB_ENDED.notify_all();
    // A thread that did not start ends the job at once: `failed` follows `started`.
    if phase == JobPhase::Failed {
        publish_job_event(
            EVENT_FAILED,
            &ProgressSnapshot::default(),
            started,
            "backup_failed",
        );
    }
    job_status()
}

/// The body of the job thread.
fn run_job(
    config: &ReaderConfig,
    partitions: &[String],
    progress: &Progress,
    started: u64,
    build: fn() -> Option<String>,
) {
    let modem_build = build();
    if modem_build.is_none() {
        warn!("backup: modem build unknown; the backup cannot be matched to a modem build");
    }
    let result = run_backup_with_progress(
        config,
        partitions,
        modem_build.as_deref().unwrap_or_default(),
        started,
        progress,
    );
    if let Ok(outcome) = &result {
        info!(
            "backup: job done, {} partitions",
            outcome.manifest.partitions.len()
        );
    }
    let snapshot = progress.snapshot();
    let mut slot = job();
    slot.status.progress = snapshot;
    slot.live = None;
    let (phase, error_code) = match result {
        Ok(outcome) => {
            slot.status.phase = JobPhase::Done;
            slot.status.outcome = Some(outcome);
            (EVENT_DONE, "")
        }
        Err(err) => {
            warn!("backup: job failed: {err}");
            slot.status.phase = JobPhase::Failed;
            slot.status.error_code = job_error_code(&err);
            (EVENT_FAILED, slot.status.error_code)
        }
    };
    drop(slot);
    JOB_ENDED.notify_all();
    // The end event goes out after the status is final, so a reader that gets it finds the job
    // status already done or failed.
    publish_job_event(phase, &snapshot, started, error_code);
}

/// The short code of a job error. Codes hold no paths and no identifiers.
pub(crate) fn job_error_code(err: &BackupError) -> &'static str {
    match err {
        BackupError::TimedOut => "backup_timeout",
        BackupError::NoSpace => "no_space",
        BackupError::NotBlockDevice | BackupError::BadPartitionName => "partition_invalid",
        BackupError::PartitionTooLarge | BackupError::BackupTooLarge => "backup_too_large",
        _ => "backup_failed",
    }
}

/// The `EXT_BUILD_ID` that the modem reports, or `None` when the DIAG command channel or the
/// read fails. The read is read-only. The first build read is kept for the life of the bridge.
pub(crate) fn current_modem_build() -> Option<String> {
    let mut known = BUILD.lock().unwrap_or_else(PoisonError::into_inner);
    if let Some(build) = known.as_ref() {
        return Some(build.clone());
    }
    let read = read_modem_build();
    if let Some(build) = &read {
        *known = Some(build.clone());
    }
    read
}

fn read_modem_build() -> Option<String> {
    let mut channel = match super::wiring_reads::open_diag(BUILD_READ_TIMEOUT) {
        Ok(channel) => channel,
        Err(err) => {
            warn!("backup: no DIAG channel for the modem build: {err}");
            return None;
        }
    };
    let build = channel.ext_build_id();
    if let Err(err) = channel.close() {
        warn!("backup: DIAG channel close failed: {err}");
    }
    match build {
        Ok(build) if !build.build_id.trim().is_empty() => Some(build.build_id),
        Ok(_) => {
            warn!("backup: the modem reported an empty build");
            None
        }
        Err(err) => {
            warn!("backup: modem build read failed: {err}");
            None
        }
    }
}

/// The newest valid backup for the current modem build.
pub(crate) fn latest_valid_backup(
    state_dir: &Path,
    modem_build: Option<&str>,
) -> Result<(PathBuf, Manifest), GateRefusal> {
    latest_valid_with(
        &ReaderConfig::device(state_dir).backup_root,
        modem_build,
        &active_modem_fs(),
    )
}

/// The status payload (see the module comment) for the backups under `state_dir`.
pub(crate) fn status_payload(state_dir: &Path) -> Vec<u8> {
    let status = job_status();
    let build = current_modem_build();
    let latest = match latest_valid_backup(state_dir, build.as_deref()) {
        Ok((dir, manifest)) => manifest_digest(&dir)
            .map(|digest| (dir, manifest, digest))
            .ok_or("no_valid_backup"),
        Err(GateRefusal::ModemBuildUnknown) => Err("modem_build_unknown"),
        Err(_) => Err("no_valid_backup"),
    };
    encode_status(&status, latest)
}

/// The SHA-256 of `manifest.json` in `dir`.
fn manifest_digest(dir: &Path) -> Option<[u8; 32]> {
    let path = dir.join(MANIFEST_FILE);
    let meta = std::fs::symlink_metadata(&path).ok()?;
    if !meta.is_file() || meta.len() > MAX_MANIFEST_BYTES {
        return None;
    }
    nj_backup::reader::hash_file(&path, meta.len()).ok()
}

/// A backup view for [`encode_status`]: the valid folder, its manifest and the manifest digest,
/// or the reason why there is no valid backup.
type LatestBackup = Result<(PathBuf, Manifest, [u8; 32]), &'static str>;

fn push_text(out: &mut Vec<u8>, text: &str) {
    // Codes, builds, folder and partition names are short; a longer text is cut at 255 bytes
    // on a character boundary.
    let mut end = text.len().min(255);
    while !text.is_char_boundary(end) {
        end = end.saturating_sub(1);
    }
    let cut = text.get(..end).unwrap_or_default();
    out.push(u8::try_from(cut.len()).unwrap_or(u8::MAX));
    out.extend_from_slice(cut.as_bytes());
}

fn encode_status(status: &JobStatus, latest: LatestBackup) -> Vec<u8> {
    let p = status.progress;
    let mut out = Vec::with_capacity(256);
    out.push(STATUS_VERSION);
    out.push(status.phase.code());
    for count in [p.total_partitions, p.done_partitions] {
        out.extend_from_slice(&u32::try_from(count).unwrap_or(u32::MAX).to_le_bytes());
    }
    for value in [
        p.total_bytes,
        p.done_bytes,
        p.limit_ms,
        p.elapsed_ms,
        status.started_unix_ms,
    ] {
        out.extend_from_slice(&value.to_le_bytes());
    }
    push_text(&mut out, status.error_code);
    match latest {
        Ok((dir, manifest, digest)) => {
            out.push(1);
            out.extend_from_slice(&digest);
            out.extend_from_slice(&manifest.ts_unix_ms.to_le_bytes());
            push_text(&mut out, &manifest.modem_build);
            let folder = dir
                .file_name()
                .and_then(|name| name.to_str())
                .unwrap_or_default();
            push_text(&mut out, folder);
            let entries: Vec<_> = manifest
                .partitions
                .iter()
                .take(usize::from(u8::MAX))
                .collect();
            out.push(u8::try_from(entries.len()).unwrap_or(u8::MAX));
            for entry in entries {
                push_text(&mut out, &entry.partition);
                out.extend_from_slice(&entry.size.to_le_bytes());
                out.extend_from_slice(&entry.sha256);
            }
        }
        Err(reason) => {
            out.push(0);
            push_text(&mut out, reason);
        }
    }
    out
}

/// The hash payload (see the module comment) of the live partition `name`.
pub(crate) fn hash_payload(state_dir: &Path, name: &str) -> Result<Vec<u8>, &'static str> {
    let (size, sha256) = hash_partition(&ReaderConfig::device(state_dir), name).map_err(|err| {
        warn!("backup: partition hash failed: {err}");
        match err {
            BackupError::BadPartitionName | BackupError::NotBlockDevice => "partition_invalid",
            BackupError::PartitionTooLarge => "partition_too_large",
            _ => "hash_failed",
        }
    })?;
    let mut out = Vec::with_capacity(40);
    out.extend_from_slice(&size.to_le_bytes());
    out.extend_from_slice(&sha256);
    Ok(out)
}

/// The shared-storage folder that backup exports go to. Root writes it through the storage
/// layer, so the user and file managers can open the copies.
pub(crate) const EXPORT_ROOT: &str = "/storage/emulated/0/Download/NightJar";

/// The newest backup folder under `backup_root` whose manifest reads (a complete backup).
fn newest_complete(backup_root: &Path) -> Option<PathBuf> {
    let mut folders: Vec<_> = std::fs::read_dir(backup_root)
        .ok()?
        .filter_map(Result::ok)
        .filter(|entry| entry.file_type().is_ok_and(|t| t.is_dir()))
        .filter_map(|entry| {
            let name = entry.file_name().to_str()?.to_owned();
            Some((folder_key(&name), entry.path()))
        })
        .collect();
    folders.sort_unstable_by(|a, b| b.0.cmp(&a.0));
    folders
        .into_iter()
        .map(|(_, dir)| dir)
        .find(|dir| read_manifest(dir).is_ok())
}

/// Copies the newest complete backup under `state_dir` to `export_root/modem-backup-<folder>/`:
/// every regular file of the folder (the partition images and `manifest.json`). An earlier copy
/// of the same folder is overwritten. Returns the destination folder.
pub(crate) fn export_latest(state_dir: &Path, export_root: &Path) -> Result<PathBuf, &'static str> {
    let source =
        newest_complete(&ReaderConfig::device(state_dir).backup_root).ok_or("no_backup")?;
    let folder = source
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or("no_backup")?;
    let dest = export_root.join(format!("modem-backup-{folder}"));
    std::fs::create_dir_all(&dest).map_err(|err| {
        warn!("backup: export folder not made: {err}");
        "export_failed"
    })?;
    let entries = std::fs::read_dir(&source).map_err(|_| "export_failed")?;
    let mut copied = 0usize;
    for entry in entries.filter_map(Result::ok) {
        if !entry.file_type().is_ok_and(|t| t.is_file()) {
            continue;
        }
        let target = dest.join(entry.file_name());
        std::fs::copy(entry.path(), &target).map_err(|err| {
            warn!("backup: export copy failed: {err}");
            "export_failed"
        })?;
        copied = copied.saturating_add(1);
    }
    info!("backup: exported {copied} files of backup {folder}");
    Ok(dest)
}

/// Wall-clock time in milliseconds since 1970, or 0 when the clock is before 1970.
fn unix_ms_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|elapsed| u64::try_from(elapsed.as_millis()).ok())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_job_event_carries_the_phase_and_the_numbers_as_text() {
        let snapshot = ProgressSnapshot {
            total_partitions: 4,
            done_partitions: 1,
            total_bytes: 800,
            done_bytes: 200,
            limit_ms: 90_000,
            elapsed_ms: 5,
        };

        let event = job_event("progress", &snapshot, 1234, "", "test_backend");

        assert_eq!(event.sim, -1);
        // The chipset backend that ran the backup, never the app.
        assert_eq!(event.backend, "test_backend");
        let Some(Body::GenericEvent(generic)) = event.body else {
            panic!("a job event is a generic event");
        };
        assert_eq!(generic.r#type, JOB_EVENT_TYPE);
        let get = |key: &str| generic.fields.get(key).map(String::as_str);
        assert_eq!(get("phase"), Some("progress"));
        assert_eq!(get("started_unix_ms"), Some("1234"));
        assert_eq!(get("partitions_done"), Some("1"));
        assert_eq!(get("partitions_total"), Some("4"));
        assert_eq!(get("bytes_done"), Some("200"));
        assert_eq!(get("bytes_total"), Some("800"));
        assert_eq!(get("limit_ms"), Some("90000"));
        assert_eq!(
            get("error_code"),
            None,
            "no error code unless the job failed"
        );
    }

    #[test]
    fn a_failed_job_event_names_the_error_code() {
        let event = job_event(
            "failed",
            &ProgressSnapshot::default(),
            1,
            "backup_timeout",
            "test_backend",
        );

        let Some(Body::GenericEvent(generic)) = event.body else {
            panic!("a job event is a generic event");
        };
        assert_eq!(
            generic.fields.get("error_code").map(String::as_str),
            Some("backup_timeout")
        );
        assert_eq!(
            generic.fields.get("phase").map(String::as_str),
            Some("failed")
        );
    }

    use std::fs;

    use super::*;

    /// Held while a test runs a job, so job tests run one at a time.
    static JOB_TEST: Mutex<()> = Mutex::new(());

    /// The length of the fixed part of the status payload: version, phase, two `u32` counts
    /// and five `u64` values.
    const STATUS_HEAD: usize = 50;

    fn temp_dir(name: &str) -> std::io::Result<PathBuf> {
        let dir = std::env::temp_dir().join("nj-bridge-backup-job").join(name);
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(dir.join("by-name"))?;
        Ok(dir)
    }

    fn config(dir: &Path) -> ReaderConfig {
        ReaderConfig {
            by_name_dir: dir.join("by-name"),
            backup_root: dir.join("backup"),
            require_block_device: false,
            check_free_space: false,
        }
    }

    fn test_build() -> Option<String> {
        Some("MPSS.TEST.1.0".to_owned())
    }

    /// Waits until the job is not running, at most 10 s.
    fn wait_done() -> JobStatus {
        wait_job_end(Duration::from_secs(10))
    }

    #[test]
    fn register_adds_nothing() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.transports().is_empty());
        assert!(registry.errors().is_empty());
    }

    #[test]
    fn no_backup_is_valid_without_a_build_or_a_backup() {
        // The search only reads, so a folder that does not exist is safe here.
        let dir = PathBuf::from("/nonexistent/nightjar-backup-gate-test");
        assert_eq!(
            latest_valid_backup(&dir, None).map(|(d, _)| d),
            Err(GateRefusal::ModemBuildUnknown)
        );
        assert_eq!(
            latest_valid_backup(&dir.join("absent"), Some("MPSS.DE.7.0")).map(|(d, _)| d),
            Err(GateRefusal::NoValidBackup)
        );
    }

    #[test]
    fn a_job_runs_on_its_own_thread_and_reports_progress() -> TestResult {
        let _serial = JOB_TEST.lock().unwrap_or_else(PoisonError::into_inner);
        let dir = temp_dir("job")?;
        fs::write(dir.join("by-name").join("modemst1"), vec![1u8; 4096])?;
        fs::write(dir.join("by-name").join("modemst2"), vec![2u8; 4096])?;
        fs::write(dir.join("by-name").join("fsg"), vec![3u8; 8192])?;
        let names: Vec<String> = ["modemst1", "modemst2", "fsg"]
            .iter()
            .map(|n| (*n).to_owned())
            .collect();
        let mut folders = Vec::new();
        for _ in 0..3 {
            let started = start_job_with(
                config(&dir),
                names.clone(),
                Progress::new(JOB_BASE, JOB_MIN_RATE),
                test_build,
            );
            assert_ne!(started.phase, JobPhase::Idle);
            let done = wait_done();
            assert_eq!(done.phase, JobPhase::Done, "{}", done.error_code);
            assert_eq!(done.progress.done_partitions, 3);
            assert_eq!(done.progress.done_bytes, done.progress.total_bytes);
            folders.push(done.outcome.clone().ok_or("no backup")?.dir);
            // Folder names are the start time in ms; wait so the next one differs.
            std::thread::sleep(Duration::from_millis(5));
        }
        // The bridge removes no backup.
        assert!(folders.iter().all(|f| f.exists()));
        Ok(())
    }

    #[test]
    fn a_failed_job_reports_a_code_and_leaves_no_manifest() -> TestResult {
        let _serial = JOB_TEST.lock().unwrap_or_else(PoisonError::into_inner);
        let dir = temp_dir("job-fail")?;
        let started = start_job_with(
            config(&dir),
            vec!["absent".to_owned()],
            Progress::new(JOB_BASE, JOB_MIN_RATE),
            test_build,
        );
        assert_ne!(started.phase, JobPhase::Idle);
        let done = wait_done();
        assert_eq!(done.phase, JobPhase::Failed);
        assert_eq!(done.error_code, "backup_failed");
        assert!(done.outcome.is_none());
        Ok(())
    }

    #[test]
    fn export_copies_the_newest_complete_backup() -> TestResult {
        let _serial = JOB_TEST.lock().unwrap_or_else(PoisonError::into_inner);
        let dir = temp_dir("export")?;
        fs::write(dir.join("by-name").join("modemst1"), vec![1u8; 4096])?;
        fs::write(dir.join("by-name").join("modemst2"), vec![2u8; 4096])?;
        let names = vec!["modemst1".to_owned(), "modemst2".to_owned()];
        let started = start_job_with(
            config(&dir),
            names,
            Progress::new(JOB_BASE, JOB_MIN_RATE),
            test_build,
        );
        assert_ne!(started.phase, JobPhase::Idle);
        let done = wait_done();
        let made = done.outcome.ok_or("no backup")?.dir;
        // A newer folder without a manifest is not complete and is skipped.
        fs::create_dir_all(dir.join("backup").join("9999999999999"))?;
        let out = dir.join("export");
        let dest = export_latest(&dir, &out)?;
        let folder = made.file_name().and_then(|n| n.to_str()).ok_or("name")?;
        assert_eq!(dest, out.join(format!("modem-backup-{folder}")));
        assert_eq!(fs::read(dest.join("modemst1.img"))?, vec![1u8; 4096]);
        assert!(dest.join(MANIFEST_FILE).is_file());
        assert_eq!(export_latest(&dir.join("absent"), &out), Err("no_backup"));
        Ok(())
    }

    #[test]
    fn job_error_codes() {
        assert_eq!(job_error_code(&BackupError::TimedOut), "backup_timeout");
        assert_eq!(job_error_code(&BackupError::NoSpace), "no_space");
        assert_eq!(job_error_code(&BackupError::ShortRead), "backup_failed");
    }

    #[test]
    fn the_status_payload_has_the_documented_layout() {
        let status = JobStatus {
            phase: JobPhase::Running,
            progress: ProgressSnapshot {
                total_partitions: 8,
                done_partitions: 3,
                total_bytes: 1000,
                done_bytes: 400,
                limit_ms: 90_000,
                elapsed_ms: 1234,
            },
            started_unix_ms: 1_700_000_000_000,
            error_code: "",
            outcome: None,
        };
        let running = encode_status(&status, Err("no_valid_backup"));
        let mut expected = vec![1u8, 1];
        expected.extend_from_slice(&8u32.to_le_bytes());
        expected.extend_from_slice(&3u32.to_le_bytes());
        for value in [1000u64, 400, 90_000, 1234, 1_700_000_000_000] {
            expected.extend_from_slice(&value.to_le_bytes());
        }
        expected.push(0);
        expected.push(0);
        expected.push(15);
        expected.extend_from_slice(b"no_valid_backup");
        assert_eq!(running, expected);

        let manifest = Manifest {
            version: 1,
            ts_unix_ms: 1_700_000_000_000,
            modem_build: "MPSS.TEST.1.0".to_owned(),
            partitions: vec![nj_backup::PartitionEntry {
                partition: "modemst1".to_owned(),
                size: 4096,
                sha256: [0xAB; 32],
                verified: true,
            }],
        };
        let done = JobStatus {
            phase: JobPhase::Done,
            ..status
        };
        let valid = encode_status(
            &done,
            Ok((
                PathBuf::from("/x/backup/1700000000000"),
                manifest,
                [0xCD; 32],
            )),
        );
        assert_eq!(valid.get(1), Some(&2), "phase done");
        assert_eq!(valid.get(STATUS_HEAD), Some(&0), "empty error code");
        assert_eq!(valid.get(51), Some(&1), "a valid backup");
        assert_eq!(valid.get(52..84), Some(&[0xCD; 32][..]));
        let rest = valid.get(84..).unwrap_or_default();
        let mut tail = Vec::new();
        tail.extend_from_slice(&1_700_000_000_000u64.to_le_bytes());
        tail.push(13);
        tail.extend_from_slice(b"MPSS.TEST.1.0");
        tail.push(13);
        tail.extend_from_slice(b"1700000000000");
        tail.push(1);
        tail.push(8);
        tail.extend_from_slice(b"modemst1");
        tail.extend_from_slice(&4096u64.to_le_bytes());
        tail.extend_from_slice(&[0xAB; 32]);
        assert_eq!(rest, &tail[..]);
    }

    type TestResult = Result<(), Box<dyn std::error::Error>>;
}
