//! Copies the modem partitions to a new backup folder and writes the manifest.
//!
//! For each partition the reader:
//!
//! 1. opens `/dev/block/by-name/<name>` with [`open_read_only`], which uses `File::open`
//!    and so `O_RDONLY`;
//! 2. finds the size by a seek to the end, refuses a size over [`MAX_PARTITION_BYTES`], and
//!    checks the free space before the first copy;
//! 3. copies the bytes to `<name>.img.part` in [`COPY_CHUNK`] pieces and hashes them;
//! 4. syncs the file, reads it back and compares the hash;
//! 5. renames the file to `<name>.img`.
//!
//! Each partition is read once, the `modemst` partitions too. The reader does not read a
//! partition again to look for a change.
//!
//! Output files are made with `create_new`, so an existing file, and so also an existing
//! device node, is never opened for writing. No code path opens a block device for writing.
//! Backup folders have mode `0700` and backup files mode `0600`, because they hold modem
//! data that only root may read.
//!
//! A run reports its progress in a [`Progress`]: the planned and the read bytes and
//! partitions. The time limit of a run scales with its size: [`Progress::new`] takes a base
//! time and the slowest read rate that counts as working, and the limit is set when the plan
//! knows the size. A run past its limit stops with [`BackupError::TimedOut`] at the next
//! piece; the folder then has no manifest, so it never counts as a backup.

use std::fs::{self, DirBuilder, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::{DirBuilderExt, FileTypeExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use log::info;
use sha2::{Digest, Sha256};

use crate::manifest::{
    MANIFEST_FILE, MANIFEST_VERSION, MAX_BUILD_LEN, Manifest, PartitionEntry, normalize_build,
};
use crate::{BackupError, MAX_PARTITIONS, is_partition_name};

/// The partition links on Android.
pub const DEFAULT_BY_NAME_DIR: &str = "/dev/block/by-name";

/// The size of one copy step.
pub const COPY_CHUNK: usize = 1024 * 1024;

/// The largest partition that is copied. `modem_a` is 350 MiB on the reference device.
pub const MAX_PARTITION_BYTES: u64 = 1024 * 1024 * 1024;

/// The most bytes that one backup copies.
pub const MAX_BACKUP_BYTES: u64 = 4 * 1024 * 1024 * 1024;

/// The free space that must stay after the backup.
pub const FREE_SPACE_MARGIN: u64 = 256 * 1024 * 1024;

/// The mode of backup folders and of the folders above them that the reader makes.
pub const DIR_MODE: u32 = 0o700;

/// The mode of backup files and of the manifest.
pub const FILE_MODE: u32 = 0o600;

/// The most folders tried when the folder name for this time is taken.
const MAX_FOLDER_TRIES: u64 = 16;

/// What the reader reads and where it writes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReaderConfig {
    /// The folder of partition links.
    pub by_name_dir: PathBuf,
    /// The backup root. Each backup is a new folder in it.
    pub backup_root: PathBuf,
    /// Refuse a source that is not a block device. True on a phone, false in tests.
    pub require_block_device: bool,
    /// Check the free space of the backup root before the copy.
    pub check_free_space: bool,
}

impl ReaderConfig {
    /// The setup on a phone: `/dev/block/by-name` and `<state_dir>/backup`.
    pub fn device(state_dir: &Path) -> Self {
        Self {
            by_name_dir: PathBuf::from(DEFAULT_BY_NAME_DIR),
            backup_root: state_dir.join("backup"),
            require_block_device: true,
            check_free_space: true,
        }
    }
}

/// A finished backup.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BackupOutcome {
    /// The new backup folder.
    pub dir: PathBuf,
    /// The manifest written in it.
    pub manifest: Manifest,
}

/// Opens a partition for reading. This is the only way the crate opens a source, and
/// `File::open` always opens `O_RDONLY`.
pub fn open_read_only(path: &Path) -> io::Result<File> {
    File::open(path)
}

/// Progress of one backup run. The run adds to it; other threads read it with
/// [`Progress::snapshot`]. Every counter only grows.
///
/// The planned work of a partition is its size twice: the copy and the check of the copy on
/// storage.
#[derive(Debug)]
pub struct Progress {
    started: Instant,
    base: Duration,
    min_bytes_per_sec: u64,
    total_partitions: AtomicU64,
    done_partitions: AtomicU64,
    total_bytes: AtomicU64,
    done_bytes: AtomicU64,
    limit_ms: AtomicU64,
    observer: Option<Observer>,
    last_notified_percent: AtomicU64,
}

/// What a [`Progress`] calls when its plan is set, a partition is done, or the bytes done pass
/// the next [`NOTIFY_PERCENT_STEP`] of the planned total. It carries no data: the caller reads
/// [`Progress::snapshot`]. It runs on the thread that does the copy, so it must be quick.
pub type ProgressObserver = std::sync::Arc<dyn Fn() + Send + Sync>;

/// The bytes done notify the observer each time they grow by this many percent of the total.
pub const NOTIFY_PERCENT_STEP: u64 = 5;

struct Observer(ProgressObserver);

impl std::fmt::Debug for Observer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Observer")
    }
}

/// One reading of a [`Progress`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ProgressSnapshot {
    /// Partitions in the plan. 0 before the plan is done.
    pub total_partitions: u64,
    /// Partitions copied and checked.
    pub done_partitions: u64,
    /// Planned bytes to read. 0 before the plan is done.
    pub total_bytes: u64,
    /// Bytes read, at most `total_bytes`.
    pub done_bytes: u64,
    /// The time limit of the run in milliseconds, or 0 when it has none (yet).
    pub limit_ms: u64,
    /// Milliseconds since the run started.
    pub elapsed_ms: u64,
}

impl Progress {
    /// A run with the time limit `base` plus the planned bytes at `min_bytes_per_sec`. A rate
    /// of 0 means no time limit.
    pub fn new(base: Duration, min_bytes_per_sec: u64) -> Self {
        Self {
            started: Instant::now(),
            base,
            min_bytes_per_sec,
            total_partitions: AtomicU64::new(0),
            done_partitions: AtomicU64::new(0),
            total_bytes: AtomicU64::new(0),
            done_bytes: AtomicU64::new(0),
            limit_ms: AtomicU64::new(0),
            observer: None,
            last_notified_percent: AtomicU64::new(0),
        }
    }

    /// Sets the observer: it is called on each change that the caller should report, so that
    /// nobody has to read the counters on a timer.
    #[must_use]
    pub fn with_observer(mut self, observer: ProgressObserver) -> Self {
        self.observer = Some(Observer(observer));
        self
    }

    fn notify(&self) {
        if let Some(Observer(observer)) = &self.observer {
            observer();
        }
    }

    /// A run without a time limit.
    pub fn unlimited() -> Self {
        Self::new(Duration::ZERO, 0)
    }

    /// The time limit for `total_bytes` of planned work: the base plus the work at the slowest
    /// rate, in milliseconds, at least 1. 0 (no limit) when the rate is 0.
    pub fn limit_for(&self, total_bytes: u64) -> u64 {
        let base_ms = u64::try_from(self.base.as_millis()).unwrap_or(u64::MAX);
        total_bytes
            .saturating_mul(1000)
            .checked_div(self.min_bytes_per_sec)
            // A limit is never 0, because 0 means no limit.
            .map_or(0, |work_ms| base_ms.saturating_add(work_ms).max(1))
    }

    /// Reads the counters now.
    pub fn snapshot(&self) -> ProgressSnapshot {
        let total_bytes = self.total_bytes.load(Ordering::SeqCst);
        ProgressSnapshot {
            total_partitions: self.total_partitions.load(Ordering::SeqCst),
            done_partitions: self.done_partitions.load(Ordering::SeqCst),
            total_bytes,
            done_bytes: self.done_bytes.load(Ordering::SeqCst).min(total_bytes),
            limit_ms: self.limit_ms.load(Ordering::SeqCst),
            elapsed_ms: u64::try_from(self.started.elapsed().as_millis()).unwrap_or(u64::MAX),
        }
    }

    fn set_plan(&self, partitions: u64, bytes: u64) {
        self.total_partitions.store(partitions, Ordering::SeqCst);
        self.total_bytes.store(bytes, Ordering::SeqCst);
        self.limit_ms.store(self.limit_for(bytes), Ordering::SeqCst);
        self.notify();
    }

    fn partition_done(&self) {
        self.done_partitions.fetch_add(1, Ordering::SeqCst);
        self.notify();
    }

    /// Counts `bytes` read, then checks the time limit.
    fn add(&self, bytes: u64) -> Result<(), BackupError> {
        let done = self
            .done_bytes
            .fetch_add(bytes, Ordering::SeqCst)
            .saturating_add(bytes);
        let total = self.total_bytes.load(Ordering::SeqCst);
        if let Some(percent) = done.min(total).saturating_mul(100).checked_div(total) {
            let last = self.last_notified_percent.load(Ordering::SeqCst);
            if percent >= last.saturating_add(NOTIFY_PERCENT_STEP)
                && self
                    .last_notified_percent
                    .compare_exchange(last, percent, Ordering::SeqCst, Ordering::SeqCst)
                    .is_ok()
            {
                self.notify();
            }
        }
        let limit = self.limit_ms.load(Ordering::SeqCst);
        let elapsed = u64::try_from(self.started.elapsed().as_millis()).unwrap_or(u64::MAX);
        if limit != 0 && elapsed > limit {
            return Err(BackupError::TimedOut);
        }
        Ok(())
    }
}

/// The planned read work of one source: see [`Progress`].
fn planned_work(source: &Source) -> u64 {
    source.size.saturating_mul(2)
}

/// The size of an open source, from a seek to the end. Block devices report size 0 in their
/// metadata, so the metadata is not used.
fn source_size(file: &mut File) -> io::Result<u64> {
    let size = file.seek(SeekFrom::End(0))?;
    file.seek(SeekFrom::Start(0))?;
    Ok(size)
}

/// The most times one read is tried again after an interrupted call.
const MAX_INTERRUPTS: usize = 16;

/// One read that is tried again when a signal interrupts it.
fn read_some(reader: &mut impl Read, buf: &mut [u8]) -> Result<usize, BackupError> {
    let mut interrupts = 0usize;
    loop {
        match reader.read(buf) {
            Ok(got) => return Ok(got),
            Err(e) if e.kind() == io::ErrorKind::Interrupted && interrupts < MAX_INTERRUPTS => {
                interrupts = interrupts.saturating_add(1);
            }
            Err(e) => return Err(BackupError::io("partition read", e)),
        }
    }
}

/// Hashes `size` bytes of `reader`, and copies them to `out` when it is given. A source that
/// ends early or gives more bytes than `size` is an error.
fn hash_stream(
    reader: &mut impl Read,
    size: u64,
    mut out: Option<&mut File>,
    progress: Option<&Progress>,
) -> Result<[u8; 32], BackupError> {
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; COPY_CHUNK];
    let mut left = size;
    while left > 0 {
        let want = usize::try_from(left).unwrap_or(COPY_CHUNK).min(COPY_CHUNK);
        let piece = buf.get_mut(..want).ok_or(BackupError::Internal("buffer"))?;
        let got = read_some(reader, piece)?;
        if got == 0 {
            return Err(BackupError::ShortRead);
        }
        let data = piece.get(..got).ok_or(BackupError::Internal("buffer"))?;
        hasher.update(data);
        if let Some(file) = out.as_deref_mut() {
            file.write_all(data)
                .map_err(|e| BackupError::io("backup write", e))?;
        }
        let counted = u64::try_from(got).unwrap_or(u64::MAX);
        left = left.saturating_sub(counted);
        if let Some(progress) = progress {
            progress.add(counted)?;
        }
    }
    // The source must end here. A longer source changed size during the copy.
    let mut probe = [0u8; 1];
    if read_some(reader, &mut probe)? != 0 {
        return Err(BackupError::SizeChanged);
    }
    Ok(hasher.finalize().into())
}

/// The SHA-256 of a stored backup file that must be `size` bytes long. A shorter or longer
/// file is an error. The gate uses it to check the `modemst` files again.
pub fn hash_file(path: &Path, size: u64) -> Result<[u8; 32], BackupError> {
    hash_file_counted(path, size, None)
}

fn hash_file_counted(
    path: &Path,
    size: u64,
    progress: Option<&Progress>,
) -> Result<[u8; 32], BackupError> {
    let mut file = File::open(path).map_err(|e| BackupError::io("backup open", e))?;
    hash_stream(&mut file, size, None, progress)
}

/// The size and SHA-256 of the live partition `name`, read with [`open_read_only`]. The name
/// must be a partition name, and on a phone ([`ReaderConfig::require_block_device`]) the
/// source must be a block device. Nothing is written.
pub fn hash_partition(config: &ReaderConfig, name: &str) -> Result<(u64, [u8; 32]), BackupError> {
    if !is_partition_name(name) {
        return Err(BackupError::BadPartitionName);
    }
    let path = config.by_name_dir.join(name);
    if config.require_block_device {
        let meta = fs::metadata(&path).map_err(|e| BackupError::io("partition stat", e))?;
        if !meta.file_type().is_block_device() {
            return Err(BackupError::NotBlockDevice);
        }
    }
    let mut file = open_read_only(&path).map_err(|e| BackupError::io("partition open", e))?;
    let size = source_size(&mut file).map_err(|e| BackupError::io("partition size", e))?;
    if size > MAX_PARTITION_BYTES {
        return Err(BackupError::PartitionTooLarge);
    }
    let sha256 = hash_stream(&mut file, size, None, None)?;
    Ok((size, sha256))
}

/// Makes the backup root and the folders above it with [`DIR_MODE`], and sets the root to
/// [`DIR_MODE`] also when it was there before.
fn ensure_root(root: &Path) -> Result<(), BackupError> {
    DirBuilder::new()
        .recursive(true)
        .mode(DIR_MODE)
        .create(root)
        .map_err(|e| BackupError::io("backup root", e))?;
    fs::set_permissions(root, fs::Permissions::from_mode(DIR_MODE))
        .map_err(|e| BackupError::io("backup root mode", e))
}

/// Makes a new, empty backup folder named after the time, with [`DIR_MODE`]. A taken name
/// gets a number.
fn new_folder(root: &Path, ts_unix_ms: u64) -> Result<PathBuf, BackupError> {
    ensure_root(root)?;
    for attempt in 0..MAX_FOLDER_TRIES {
        let name = if attempt == 0 {
            ts_unix_ms.to_string()
        } else {
            format!("{ts_unix_ms}-{attempt}")
        };
        let dir = root.join(name);
        match DirBuilder::new().mode(DIR_MODE).create(&dir) {
            Ok(()) => {
                // The umask can only remove bits. Set the exact mode.
                fs::set_permissions(&dir, fs::Permissions::from_mode(DIR_MODE))
                    .map_err(|e| BackupError::io("backup folder mode", e))?;
                return Ok(dir);
            }
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
            Err(e) => return Err(BackupError::io("backup folder", e)),
        }
    }
    Err(BackupError::FolderTaken)
}

/// Makes a new file for writing with [`FILE_MODE`]. An existing path is an error, so an
/// existing file or device node is never opened for writing.
fn create_private(path: &Path, op: &'static str) -> Result<File, BackupError> {
    let file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(FILE_MODE)
        .open(path)
        .map_err(|e| BackupError::io(op, e))?;
    file.set_permissions(fs::Permissions::from_mode(FILE_MODE))
        .map_err(|e| BackupError::io(op, e))?;
    Ok(file)
}

/// Syncs a folder, so that a rename in it survives a power loss.
fn sync_dir(dir: &Path) -> Result<(), BackupError> {
    File::open(dir)
        .and_then(|d| d.sync_all())
        .map_err(|e| BackupError::io("folder sync", e))
}

/// Writes `bytes` to `dir/name` through a new temporary file, a sync and a rename.
fn write_atomic(dir: &Path, name: &str, bytes: &[u8]) -> Result<(), BackupError> {
    let tmp = dir.join(format!("{name}.tmp"));
    let mut file = create_private(&tmp, "manifest create")?;
    file.write_all(bytes)
        .and_then(|()| file.sync_all())
        .map_err(|e| BackupError::io("manifest write", e))?;
    fs::rename(&tmp, dir.join(name)).map_err(|e| BackupError::io("manifest rename", e))?;
    sync_dir(dir)
}

/// The free bytes of the file system that holds `path`.
fn free_bytes(path: &Path) -> Result<u64, BackupError> {
    let stat = rustix::fs::statvfs(path).map_err(|e| BackupError::io("free space", e.into()))?;
    Ok(stat.f_bavail.saturating_mul(stat.f_frsize))
}

struct Source {
    name: String,
    path: PathBuf,
    size: u64,
}

/// Checks the names and opens each source once to find its size.
fn plan(config: &ReaderConfig, partitions: &[String]) -> Result<Vec<Source>, BackupError> {
    if partitions.is_empty() {
        return Err(BackupError::NoPartitions);
    }
    if partitions.len() > MAX_PARTITIONS {
        return Err(BackupError::TooManyPartitions);
    }
    let mut sources: Vec<Source> = Vec::with_capacity(partitions.len());
    let mut total = 0u64;
    for name in partitions {
        if !is_partition_name(name) {
            return Err(BackupError::BadPartitionName);
        }
        if sources.iter().any(|s| &s.name == name) {
            return Err(BackupError::DuplicatePartition);
        }
        let path = config.by_name_dir.join(name);
        if config.require_block_device {
            let meta = fs::metadata(&path).map_err(|e| BackupError::io("partition stat", e))?;
            if !meta.file_type().is_block_device() {
                return Err(BackupError::NotBlockDevice);
            }
        }
        let mut file = open_read_only(&path).map_err(|e| BackupError::io("partition open", e))?;
        let size = source_size(&mut file).map_err(|e| BackupError::io("partition size", e))?;
        if size > MAX_PARTITION_BYTES {
            return Err(BackupError::PartitionTooLarge);
        }
        total = total.saturating_add(size);
        sources.push(Source {
            name: name.clone(),
            path,
            size,
        });
    }
    if total > MAX_BACKUP_BYTES {
        return Err(BackupError::BackupTooLarge);
    }
    if config.check_free_space {
        ensure_root(&config.backup_root)?;
        let free = free_bytes(&config.backup_root)?;
        if free < total.saturating_add(FREE_SPACE_MARGIN) {
            return Err(BackupError::NoSpace);
        }
    }
    Ok(sources)
}

/// Copies one source to a new file `<name>.img.part` in `dir`, checks the copy on storage, and
/// returns the file and the hash of the read.
fn copy_once(
    dir: &Path,
    source: &Source,
    progress: &Progress,
) -> Result<(PathBuf, [u8; 32]), BackupError> {
    let part = dir.join(format!("{}.img.part", source.name));
    let mut out = create_private(&part, "backup create")?;
    let mut input =
        open_read_only(&source.path).map_err(|e| BackupError::io("partition open", e))?;
    let sha256 = hash_stream(&mut input, source.size, Some(&mut out), Some(progress))?;
    out.sync_all()
        .map_err(|e| BackupError::io("backup sync", e))?;
    drop(out);

    // The copy on storage must give the same hash.
    if hash_file_counted(&part, source.size, Some(progress))? != sha256 {
        return Err(BackupError::CopyMismatch);
    }
    Ok((part, sha256))
}

/// Copies one source into `dir` and returns its manifest entry.
fn copy_one(
    dir: &Path,
    source: &Source,
    progress: &Progress,
) -> Result<PartitionEntry, BackupError> {
    // Every partition copy is checked on storage.
    let (part, sha256) = copy_once(dir, source, progress)?;
    fs::rename(&part, dir.join(format!("{}.img", source.name)))
        .map_err(|e| BackupError::io("backup rename", e))?;
    Ok(PartitionEntry {
        partition: source.name.clone(),
        size: source.size,
        sha256,
        verified: true,
    })
}

/// Copies `partitions` to a new folder in the backup root and writes the manifest.
///
/// `modem_build` is the `EXT_BUILD_ID` that the modem reports now, or empty when unknown. An
/// empty build makes a manifest that the guarded writer never trusts. A failure leaves the
/// folder without a manifest, so it never counts as a backup.
pub fn run_backup(
    config: &ReaderConfig,
    partitions: &[String],
    modem_build: &str,
    ts_unix_ms: u64,
) -> Result<BackupOutcome, BackupError> {
    run_backup_with_progress(
        config,
        partitions,
        modem_build,
        ts_unix_ms,
        &Progress::unlimited(),
    )
}

/// [`run_backup`] that reports to `progress` and stops with [`BackupError::TimedOut`] when the
/// time limit of `progress` passes.
pub fn run_backup_with_progress(
    config: &ReaderConfig,
    partitions: &[String],
    modem_build: &str,
    ts_unix_ms: u64,
    progress: &Progress,
) -> Result<BackupOutcome, BackupError> {
    let build = normalize_build(modem_build);
    if build.len() > MAX_BUILD_LEN {
        return Err(BackupError::BadManifest("modem_build too long"));
    }
    let sources = plan(config, partitions)?;
    let work = sources
        .iter()
        .fold(0u64, |sum, source| sum.saturating_add(planned_work(source)));
    progress.set_plan(u64::try_from(sources.len()).unwrap_or(u64::MAX), work);
    let dir = new_folder(&config.backup_root, ts_unix_ms)?;
    let mut entries = Vec::with_capacity(sources.len());
    for source in &sources {
        let entry = copy_one(&dir, source, progress)?;
        progress.partition_done();
        info!(
            "backup of {} done: {} bytes, verified {}",
            entry.partition, entry.size, entry.verified
        );
        entries.push(entry);
    }
    sync_dir(&dir)?;
    let manifest = Manifest {
        version: MANIFEST_VERSION,
        ts_unix_ms,
        modem_build: build.to_owned(),
        partitions: entries,
    };
    write_atomic(&dir, MANIFEST_FILE, manifest.to_json().as_bytes())?;
    Ok(BackupOutcome { dir, manifest })
}
