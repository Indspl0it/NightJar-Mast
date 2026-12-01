//! The daemon runtime: threads, shutdown, logging, the single-instance lock and the panic hook.
//!
//! Thread model:
//!
//! - One reader thread per transport. It opens the transport, reads frames, cuts a byte stream
//!   into frames with the transport codec, and queues each frame for decoding. It reconnects
//!   with a growing delay after a lost connection.
//! - A decode pool of [`DECODE_THREADS`] threads. All frames of one transport go to the same
//!   decode thread, so their order stays the same. Each thread has its own decoders,
//!   normalizers and one clock fit per transport.
//! - One writer thread. It gives each normalized event at once to every registered sink, for
//!   example the IPC server. The sinks do their own batching.
//!
//! Queues are bounded. When a queue is full, the frame or event is dropped and counted. The
//! writer then tells every sink how many items were lost. A modem reader never blocks on a slow
//! consumer.
//!
//! Graceful shutdown starts on SIGTERM, SIGINT or SIGHUP, on the end of standard input (when
//! asked for), or on a request from a sink. It stops the readers, closes every transport, drains
//! the queues. The `diag_mdlog` logger closes with its transport, and `diag_mdlog -k` removes the
//! masks of its session. SIGKILL cannot be caught: after it nothing runs, and the next logger
//! start stops a logger that this bridge left behind.
//!
//! A panic does none of this. The panic hook writes a crash report and exits with code
//! [`PANIC_EXIT_CODE`] before any destructor runs, so no code touches the radio on the way out.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crossbeam_channel::{Receiver, RecvTimeoutError, Select, Sender, TrySendError, bounded};
use log::{LevelFilter, Log, Metadata, debug, error, info, warn};
use nj_core::{
    BridgeError, ChangeHub, ClockFit, Decoder, FitUpdate, Frame, Normalize, NormalizeContext,
    Record, Transport, Wait,
};
use nj_proto::v1::NormalizedEvent;
use signal_hook::consts::{SIGHUP, SIGINT, SIGTERM};
use signal_hook::iterator::Signals;

use crate::uevents;
use crate::wiring::{self, EventSink, MaintenanceFn, Named, Registry, SinkContext, TransportEntry};

/// The number of decode threads.
pub const DECODE_THREADS: usize = 2;

/// The capacity of each frame queue from the readers to one decode thread.
pub const FRAME_QUEUE_LEN: usize = 1024;

/// The capacity of the event queue from the decode threads to the writer.
pub const EVENT_QUEUE_LEN: usize = 4096;

/// How long a graceful shutdown waits for the threads before it continues without them.
pub const SHUTDOWN_DEADLINE: Duration = Duration::from_secs(5);

/// The exit code after a panic in any thread.
pub const PANIC_EXIT_CODE: i32 = 101;

/// The logcat tag of the bridge.
pub const LOG_TAG: &str = "NjBridge";

/// The name of the log file in the log directory.
pub const LOG_FILE_NAME: &str = "bridge.log";

/// The size limit of one log file. The log keeps two files: the current one and one backup.
pub const LOG_FILE_LIMIT: u64 = 1_048_576;

/// The longest log line in bytes. A longer message is cut.
const MAX_LOG_LINE: usize = 4096;

/// The name of the single-instance lock file in the run directory.
pub const LOCK_FILE_NAME: &str = "bridge.lock";

/// The largest number of crash reports with the same millisecond time.
const MAX_REPORTS_PER_MS: u32 = 100;

/// Locks a mutex. A poisoned mutex still gives its data: the panic hook ends the process on any
/// panic, so poisoning only happens in tests.
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn bump(counter: &AtomicU64) {
    counter.fetch_add(1, Ordering::Relaxed);
}

fn len_u64(len: usize) -> u64 {
    u64::try_from(len).unwrap_or(u64::MAX)
}

fn unix_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

// ---------------------------------------------------------------------------------------------
// State directory
// ---------------------------------------------------------------------------------------------

/// The root state directory and its subdirectories.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StateDir {
    root: PathBuf,
}

impl StateDir {
    /// Uses `root` as the state directory.
    pub fn new(root: PathBuf) -> Self {
        Self { root }
    }

    /// The root directory.
    pub fn root(&self) -> &Path {
        &self.root
    }

    /// The directory for crash reports.
    pub fn crash_dir(&self) -> PathBuf {
        self.root.join("crash")
    }

    /// The directory for the log files.
    pub fn log_dir(&self) -> PathBuf {
        self.root.join("log")
    }

    /// The directory for the lock file.
    pub fn run_dir(&self) -> PathBuf {
        self.root.join("run")
    }

    /// Makes the root, crash, log and run directories, each private to the owner.
    pub fn prepare(&self) -> io::Result<()> {
        make_private_dir(&self.root)?;
        make_private_dir(&self.crash_dir())?;
        make_private_dir(&self.log_dir())?;
        make_private_dir(&self.run_dir())
    }
}

/// Makes `dir` (and missing parents) with mode `0700`, or checks an existing one.
///
/// Refuses a symbolic link or a file at `dir`. Sets the mode of an existing directory to `0700`.
pub fn make_private_dir(dir: &Path) -> io::Result<()> {
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(dir)?;
    let meta = fs::symlink_metadata(dir)?;
    if !meta.is_dir() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("{} is not a plain directory", dir.display()),
        ));
    }
    if meta.permissions().mode() & 0o777 != 0o700 {
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Single-instance lock
// ---------------------------------------------------------------------------------------------

/// Why the instance lock is not available.
#[derive(Debug)]
pub enum LockError {
    /// Another bridge process holds the lock.
    Busy,
    /// The lock file could not be opened or locked.
    Io(io::Error),
}

/// An exclusive lock that only one bridge process can hold. Two bridges must never talk to the
/// modem at the same time. The kernel releases the lock when the process ends, also after a
/// crash.
#[derive(Debug)]
pub struct InstanceLock {
    _file: File,
}

impl InstanceLock {
    /// Takes the lock in `run_dir`. Never waits: returns [`LockError::Busy`] when it is held.
    pub fn acquire(run_dir: &Path) -> Result<Self, LockError> {
        let path = run_dir.join(LOCK_FILE_NAME);
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(&path)
            .map_err(LockError::Io)?;
        match rustix::fs::flock(&file, rustix::fs::FlockOperation::NonBlockingLockExclusive) {
            Ok(()) => Ok(Self { _file: file }),
            Err(err) if err == rustix::io::Errno::WOULDBLOCK => Err(LockError::Busy),
            Err(err) => Err(LockError::Io(io::Error::from(err))),
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Shutdown
// ---------------------------------------------------------------------------------------------

#[derive(Default)]
struct ShutdownInner {
    triggered: AtomicBool,
    reason: Mutex<Option<&'static str>>,
    wake: Condvar,
    /// Changes in the phone that a blocked thread waits for, for example a device that came
    /// back. The shutdown closes it, so every such wait ends.
    changes: ChangeHub,
    /// Other hubs that get every change notice and that the shutdown closes, so that a thread
    /// that blocks on one of them wakes on a change and ends at the shutdown.
    listeners: Mutex<Vec<Arc<ChangeHub>>>,
    /// Calls that run once at the request, for a wait that no hub can end (a `poll` on a
    /// descriptor). Each call must not block.
    stop_hooks: Mutex<Vec<StopHook>>,
    /// The services whose hub already has a stop hook, so a reader that waits again registers none.
    hooked_services: Mutex<std::collections::BTreeSet<u32>>,
}

/// A call that runs once at the shutdown request.
type StopHook = Box<dyn Fn() + Send + Sync>;

impl std::fmt::Debug for ShutdownInner {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ShutdownInner")
            .field("triggered", &self.triggered)
            .field("reason", &self.reason)
            .field("changes", &self.changes)
            .field("listeners", &self.listeners)
            .finish_non_exhaustive()
    }
}

/// A shared request to stop the daemon. Clones share the same request.
#[derive(Debug, Clone, Default)]
pub struct ShutdownHandle {
    inner: Arc<ShutdownInner>,
}

impl ShutdownHandle {
    /// Makes a handle with no request.
    pub fn new() -> Self {
        Self::default()
    }

    /// Requests a shutdown. The first reason stays. Later calls change nothing.
    pub fn trigger(&self, reason: &'static str) {
        let mut slot = lock(&self.inner.reason);
        if slot.is_none() {
            *slot = Some(reason);
        }
        self.inner.triggered.store(true, Ordering::SeqCst);
        drop(slot);
        self.inner.wake.notify_all();
        self.inner.changes.close();
        for hub in lock(&self.inner.listeners).iter() {
            hub.close();
        }
        for hook in lock(&self.inner.stop_hooks).iter() {
            hook();
        }
    }

    /// Adds a call that runs at the shutdown request, or at once when the request already came.
    /// The call must not block.
    pub fn add_stop_hook(&self, hook: Box<dyn Fn() + Send + Sync>) {
        let mut hooks = lock(&self.inner.stop_hooks);
        if self.is_triggered() {
            hook();
        }
        hooks.push(hook);
    }

    /// Makes the shutdown close `hub`, the hub of `service` that readers wait on. It registers one
    /// stop hook for each service, however often readers ask. Returns true when it registered one.
    pub(crate) fn close_service_hub_at_stop(&self, service: u32, hub: &Arc<ChangeHub>) -> bool {
        if !lock(&self.inner.hooked_services).insert(service) {
            return false;
        }
        let closer = Arc::clone(hub);
        self.add_stop_hook(Box::new(move || closer.close()));
        true
    }

    /// Adds `hub` as a listener: it is notified at each change notice and closed at the
    /// shutdown, so that a thread that blocks on it wakes on a change and ends at the shutdown.
    /// A hub added after the request is closed at once.
    pub fn add_change_listener(&self, hub: Arc<ChangeHub>) {
        let mut listeners = lock(&self.inner.listeners);
        if self.is_triggered() {
            hub.close();
        }
        listeners.push(hub);
    }

    /// The current change epoch. Read it before the step that may need a change.
    pub fn change_epoch(&self) -> u64 {
        self.inner.changes.epoch()
    }

    /// Tells every thread that waits in [`ShutdownHandle::wait_change`] that something in the
    /// phone changed, for example a kernel uevent or a new QRTR service.
    pub fn notify_change(&self) {
        self.inner.changes.notify();
        for hub in lock(&self.inner.listeners).iter() {
            hub.notify();
        }
    }

    /// Blocks until a change after epoch `seen` or until the shutdown request. No timer: the wait
    /// ends only on one of the two. Returns [`Wait::Closed`] on the shutdown and
    /// [`Wait::Changed`] with the new epoch on a change.
    pub fn wait_change(&self, seen: u64) -> Wait {
        self.inner.changes.wait_after(seen, None)
    }

    /// True after the first request.
    pub fn is_triggered(&self) -> bool {
        self.inner.triggered.load(Ordering::SeqCst)
    }

    /// The reason of the first request.
    pub fn reason(&self) -> Option<&'static str> {
        *lock(&self.inner.reason)
    }

    /// Waits until a request comes.
    pub fn wait(&self) {
        let mut slot = lock(&self.inner.reason);
        while slot.is_none() {
            slot = self
                .inner
                .wake
                .wait(slot)
                .unwrap_or_else(PoisonError::into_inner);
        }
    }

    /// Waits for `duration` or until a request comes. Returns true when a request came.
    /// Tests only: the bridge itself never sleeps on a timer.
    #[cfg(test)]
    pub fn sleep(&self, duration: Duration) -> bool {
        let deadline = Instant::now().checked_add(duration);
        let mut slot = lock(&self.inner.reason);
        loop {
            if slot.is_some() {
                return true;
            }
            let left = match deadline {
                Some(at) => at.saturating_duration_since(Instant::now()),
                None => duration,
            };
            if left.is_zero() {
                return false;
            }
            let (next, _) = self
                .inner
                .wake
                .wait_timeout(slot, left)
                .unwrap_or_else(PoisonError::into_inner);
            slot = next;
        }
    }
}

/// Starts a thread that requests a shutdown when standard input reaches its end or fails.
///
/// The process that starts the bridge keeps the pipe open. When that process ends, the pipe
/// closes and the daemon stops in order.
pub fn watch_stdin(shutdown: ShutdownHandle) -> io::Result<()> {
    let spawned = thread::Builder::new()
        .name("nj-stdin".to_owned())
        .spawn(move || {
            let mut stdin = io::stdin().lock();
            let mut buf = [0u8; 256];
            loop {
                match stdin.read(&mut buf) {
                    Ok(0) => break,
                    Ok(_) => {}
                    Err(err) if err.kind() == io::ErrorKind::Interrupted => {}
                    Err(_) => break,
                }
            }
            shutdown.trigger("standard input closed");
        })?;
    // The thread blocks in read and cannot be joined. It ends with the process.
    drop(spawned);
    Ok(())
}

/// Starts the `nj-signal` thread. SIGTERM, SIGINT and SIGHUP request a graceful shutdown with
/// the reason `signal <name>`. Later signals change nothing.
///
/// SIGKILL cannot be caught. After a SIGKILL no code of the bridge runs: the transports stay as
/// the kernel leaves them.
///
/// The returned handle keeps the signal registration. The daemon keeps it until the process
/// ends, so that a late signal never kills the shutdown half way. Only tests close it.
pub fn watch_signals(shutdown: ShutdownHandle) -> io::Result<signal_hook::iterator::Handle> {
    let mut signals = Signals::new([SIGTERM, SIGINT, SIGHUP])?;
    let handle = signals.handle();
    let _thread = thread::Builder::new()
        .name("nj-signal".to_owned())
        .spawn(move || {
            for signal in signals.forever() {
                let reason = signal_reason(signal);
                info!("received {reason}");
                shutdown.trigger(reason);
            }
        })?;
    Ok(handle)
}

/// The shutdown reason for a signal number.
fn signal_reason(signal: i32) -> &'static str {
    match signal {
        SIGTERM => "signal SIGTERM",
        SIGINT => "signal SIGINT",
        SIGHUP => "signal SIGHUP",
        _ => "signal of another kind",
    }
}

// ---------------------------------------------------------------------------------------------
// Statistics and report
// ---------------------------------------------------------------------------------------------

/// A one-slot signal that tells the writer thread that frames or events were dropped, so that it
/// reports the loss with no event to carry it. A full slot means a wake already waits.
#[derive(Debug)]
struct DropWake {
    tx: Sender<()>,
    rx: Receiver<()>,
}

impl Default for DropWake {
    fn default() -> Self {
        let (tx, rx) = bounded(1);
        Self { tx, rx }
    }
}

impl DropWake {
    fn signal(&self) {
        let _ = self.tx.try_send(());
    }
}

/// Counters that the threads share.
#[derive(Debug, Default)]
pub struct Stats {
    frames_read: AtomicU64,
    frames_dropped: AtomicU64,
    input_errors: AtomicU64,
    transport_errors: AtomicU64,
    reconnects: AtomicU64,
    records: AtomicU64,
    decode_errors: AtomicU64,
    events: AtomicU64,
    events_dropped: AtomicU64,
    deliveries: AtomicU64,
    sink_errors: AtomicU64,
    events_undelivered: AtomicU64,
    /// Frames and events dropped since the sinks were last told.
    drops_pending: AtomicU64,
    /// Wakes the writer thread when something was dropped.
    drop_wake: DropWake,
}

impl Stats {
    fn drop_frame(&self) {
        bump(&self.frames_dropped);
        bump(&self.drops_pending);
        self.drop_wake.signal();
    }

    fn drop_event(&self) {
        bump(&self.events_dropped);
        bump(&self.drops_pending);
        self.drop_wake.signal();
    }

    /// A copy of the counters.
    pub fn snapshot(&self) -> StatsSnapshot {
        let get = |c: &AtomicU64| c.load(Ordering::Relaxed);
        StatsSnapshot {
            frames_read: get(&self.frames_read),
            frames_dropped: get(&self.frames_dropped),
            input_errors: get(&self.input_errors),
            transport_errors: get(&self.transport_errors),
            reconnects: get(&self.reconnects),
            records: get(&self.records),
            decode_errors: get(&self.decode_errors),
            events: get(&self.events),
            events_dropped: get(&self.events_dropped),
            deliveries: get(&self.deliveries),
            sink_errors: get(&self.sink_errors),
            events_undelivered: get(&self.events_undelivered),
        }
    }
}

/// A copy of the counters at one time.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct StatsSnapshot {
    /// Reads that gave data.
    pub frames_read: u64,
    /// Frames dropped because a decode queue was full.
    pub frames_dropped: u64,
    /// Frames or reads refused as bad input.
    pub input_errors: u64,
    /// Transport failures that caused a reconnect.
    pub transport_errors: u64,
    /// Reconnects after a transport failure.
    pub reconnects: u64,
    /// Records from the decoders.
    pub records: u64,
    /// Decoder or normalizer errors that are not input errors.
    pub decode_errors: u64,
    /// Events queued for the writer.
    pub events: u64,
    /// Events dropped because the writer queue was full.
    pub events_dropped: u64,
    /// Events that a sink accepted. One event counts one time per sink.
    pub deliveries: u64,
    /// Failed sink deliveries.
    pub sink_errors: u64,
    /// Events that no sink received because no sink is registered.
    pub events_undelivered: u64,
}

impl std::fmt::Display for StatsSnapshot {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "frames read {}, frames dropped {}, input errors {}, transport errors {}, \
             reconnects {}, records {}, decode errors {}, events {}, events dropped {}, \
             deliveries {}, sink errors {}, events undelivered {}",
            self.frames_read,
            self.frames_dropped,
            self.input_errors,
            self.transport_errors,
            self.reconnects,
            self.records,
            self.decode_errors,
            self.events,
            self.events_dropped,
            self.deliveries,
            self.sink_errors,
            self.events_undelivered
        )
    }
}

/// The result of a group of maintenance steps.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HookOutcome {
    /// This build has no step of the kind.
    NoneRegistered,
    /// Every step ran.
    Done {
        /// The number of steps that ran.
        ran: usize,
        /// The number of steps that failed.
        failed: usize,
    },
}

/// What happened during one daemon run.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DaemonReport {
    /// The reason of the shutdown request.
    pub reason: Option<&'static str>,
    /// True when a thread did not start. The daemon then stopped at once.
    pub start_failed: bool,
    /// Threads that did not stop before the shutdown deadline.
    pub leaked_threads: usize,
    /// The transports whose reader did not stop before the shutdown deadline. Such a transport
    /// may still be open.
    pub leaked_transports: Vec<String>,
    /// Threads that ended with a panic. Only possible without the panic hook, as in tests.
    pub panicked_threads: usize,
    /// The counters at the end.
    pub stats: StatsSnapshot,
}

// ---------------------------------------------------------------------------------------------
// Maintenance steps
// ---------------------------------------------------------------------------------------------

/// Runs every step in order. A failed step does not stop the next ones.
pub fn run_hooks(label: &str, hooks: &[Named<MaintenanceFn>], state_dir: &Path) -> HookOutcome {
    if hooks.is_empty() {
        return HookOutcome::NoneRegistered;
    }
    let mut failed = 0usize;
    for hook in hooks {
        match (hook.func)(state_dir) {
            Ok(()) => info!("{label} {}: done", hook.name),
            Err(err) => {
                failed = failed.saturating_add(1);
                error!("{label} {}: failed: {err}", hook.name);
            }
        }
    }
    HookOutcome::Done {
        ran: hooks.len(),
        failed,
    }
}

// ---------------------------------------------------------------------------------------------
// Daemon
// ---------------------------------------------------------------------------------------------

/// One frame on its way from a reader to a decode thread.
struct Job {
    transport: usize,
    frame: Frame,
}

/// Runs the daemon until `shutdown` gets a request, then stops in order.
///
/// The caller holds the instance lock and has prepared `state`.
pub fn run_daemon(registry: Registry, state: &StateDir, shutdown: &ShutdownHandle) -> DaemonReport {
    run_daemon_with_deadline(registry, state, shutdown, SHUTDOWN_DEADLINE)
}

/// [`run_daemon`] with a chosen time limit for the threads to stop.
fn run_daemon_with_deadline(
    registry: Registry,
    state: &StateDir,
    shutdown: &ShutdownHandle,
    stop_limit: Duration,
) -> DaemonReport {
    for message in registry.errors() {
        warn!("wiring: {message}");
    }
    info!(
        "daemon start: wiring files {:?}, {} transports, {} decoders, {} normalizers, {} sinks",
        wiring::wiring_files(),
        registry.transports().len(),
        registry.decoders().len(),
        registry.normalizers().len(),
        registry.sinks().len()
    );
    if registry.transports().is_empty() {
        warn!("this build has no transport; the daemon waits for a shutdown request");
    }

    let stats = Arc::new(Stats::default());
    let restart_gen = Arc::new(AtomicU64::new(0));
    let mut start_failed = false;

    // Writer.
    let (event_tx, event_rx) = bounded::<NormalizedEvent>(EVENT_QUEUE_LEN);
    let sink_ctx = SinkContext {
        state_dir: state.root().to_path_buf(),
        shutdown: shutdown.clone(),
    };
    run_start_steps(&registry, &sink_ctx);
    let sinks = open_sinks(&registry, &sink_ctx);
    let mut writers = Vec::new();
    // One thread blocks on the kernel uevent socket. Readers that cannot open a transport and
    // the device state watchers wait for it; none of them polls.
    uevents::begin_lifecycle(shutdown);
    let uevent_watch = uevents::UeventWatch::start(shutdown);
    {
        let stats = Arc::clone(&stats);
        match spawn_named("nj-writer".to_owned(), move || {
            writer_loop(&event_rx, sinks, &stats);
        }) {
            Ok(handle) => writers.push(("nj-writer".to_owned(), handle)),
            Err(err) => {
                error!("writer thread did not start: {err}");
                start_failed = true;
            }
        }
    }

    // Decode pool.
    let mut workers = Vec::new();
    let mut job_txs: Vec<Sender<Job>> = Vec::new();
    if !start_failed {
        for index in 0..DECODE_THREADS {
            let (job_tx, job_rx) = bounded::<Job>(FRAME_QUEUE_LEN);
            let worker = DecodeWorker::new(&registry, Arc::clone(&restart_gen), Arc::clone(&stats));
            let out = event_tx.clone();
            let name = format!("nj-decode-{index}");
            match spawn_named(name.clone(), move || worker_loop(worker, &job_rx, &out)) {
                Ok(handle) => {
                    workers.push((name, handle));
                    job_txs.push(job_tx);
                }
                Err(err) => {
                    error!("decode thread {index} did not start: {err}");
                    start_failed = true;
                    break;
                }
            }
        }
    }
    // Only the decode threads may hold the event sender, so that the writer sees the end.
    drop(event_tx);

    // Readers.
    let mut readers = Vec::new();
    if !start_failed && !job_txs.is_empty() {
        for (index, registered) in registry.transports().iter().enumerate() {
            let slot = index.checked_rem(job_txs.len()).unwrap_or(0);
            let Some(tx) = job_txs.get(slot).cloned() else {
                continue;
            };
            let entry = registered.entry;
            let stop = shutdown.clone();
            let stats = Arc::clone(&stats);
            match spawn_named(format!("nj-read-{}", entry.name), move || {
                reader_loop(index, entry, &tx, &stop, &stats);
            }) {
                Ok(handle) => readers.push((entry.name.to_owned(), handle)),
                Err(err) => {
                    error!("reader thread for {} did not start: {err}", entry.name);
                    start_failed = true;
                    break;
                }
            }
        }
    }
    // Only the readers may hold the frame senders, so that the decode threads see the end.
    drop(job_txs);

    if start_failed {
        shutdown.trigger("a bridge thread did not start");
    }
    shutdown.wait();
    info!(
        "daemon stop: {}",
        shutdown.reason().unwrap_or("no reason given")
    );
    let mut watchers = Vec::new();
    if let Some(watch) = uevent_watch {
        watchers.push((uevents::WATCHER_THREAD.to_owned(), watch.stop()));
    }

    let deadline = Instant::now().checked_add(stop_limit);
    // Every join helper starts before the first wait.
    let reader_joins = start_joins(readers);
    let group_joins: Vec<Vec<PendingJoin>> = [workers, writers, watchers]
        .into_iter()
        .map(start_joins)
        .collect();
    let (leaked_transports, readers_panicked) = collect_joins(reader_joins, deadline);
    for transport in &leaked_transports {
        warn!(
            "transport {transport} did not close before the shutdown deadline; \
             its reader thread is left running"
        );
    }
    let mut leaked = leaked_transports.len();
    let mut panicked = readers_panicked;
    for group in group_joins {
        let (group_leaked, group_panicked) = collect_joins(group, deadline);
        for name in &group_leaked {
            warn!("thread {name} did not stop before the shutdown deadline");
        }
        leaked = leaked.saturating_add(group_leaked.len());
        panicked = panicked.saturating_add(group_panicked);
    }

    let stats = stats.snapshot();
    info!("daemon stopped: {stats}");
    DaemonReport {
        reason: shutdown.reason(),
        start_failed,
        leaked_threads: leaked,
        leaked_transports,
        panicked_threads: panicked,
        stats,
    }
}

fn spawn_named<F>(name: String, body: F) -> io::Result<JoinHandle<()>>
where
    F: FnOnce() + Send + 'static,
{
    thread::Builder::new().name(name).spawn(body)
}

/// Joins each thread, but waits only until `deadline`. Returns the labels of the threads that
/// did not stop, and the number of threads that panicked.
///
/// A thread that does not stop in time is left running. It ends with the process.
#[cfg(test)]
fn join_before(
    handles: Vec<(String, JoinHandle<()>)>,
    deadline: Option<Instant>,
) -> (Vec<String>, usize) {
    collect_joins(start_joins(handles), deadline)
}

/// A thread whose end a helper thread reports.
struct PendingJoin {
    name: String,
    /// `None` when the helper thread did not start: the thread counts as not stopped.
    done: Option<Receiver<bool>>,
}

/// Starts one helper thread for each handle. Each helper blocks in `join` and reports the
/// result. All helpers start before any wait, so a thread that ends at once is not counted as
/// left running only because an earlier thread used up the time.
fn start_joins(handles: Vec<(String, JoinHandle<()>)>) -> Vec<PendingJoin> {
    handles
        .into_iter()
        .map(|(name, handle)| {
            let (done_tx, done_rx) = bounded::<bool>(1);
            let helper = thread::Builder::new()
                .name(format!("nj-join-{name}"))
                .spawn(move || {
                    let _ = done_tx.send(handle.join().is_err());
                });
            PendingJoin {
                name,
                done: helper.ok().map(|_| done_rx),
            }
        })
        .collect()
}

/// Waits for the reports of `pending`: each ends on its report or at `deadline`, with no timer
/// in between. Returns the names of the threads that did not stop and the number that panicked.
fn collect_joins(pending: Vec<PendingJoin>, deadline: Option<Instant>) -> (Vec<String>, usize) {
    let mut leaked = Vec::new();
    let mut panicked = 0usize;
    for PendingJoin { name, done } in pending {
        let Some(done) = done else {
            leaked.push(name);
            continue;
        };
        let outcome = match deadline {
            Some(at) => done.recv_timeout(at.saturating_duration_since(Instant::now())),
            None => done.recv().map_err(|_| RecvTimeoutError::Disconnected),
        };
        match outcome {
            Ok(true) => panicked = panicked.saturating_add(1),
            Ok(false) => {}
            Err(_) => leaked.push(name),
        }
    }
    (leaked, panicked)
}

/// Runs the start steps of the wiring files once, in registration order, before the sinks open.
/// A failed step is logged; the daemon starts without it. Returns the number of failed steps.
fn run_start_steps(registry: &Registry, ctx: &SinkContext) -> usize {
    let mut failed = 0usize;
    for step in registry.starts() {
        match (step.func)(ctx) {
            Ok(()) => info!("start step {}: done", step.name),
            Err(err) => {
                failed = failed.saturating_add(1);
                warn!("start step {}: failed: {err}", step.name);
            }
        }
    }
    failed
}

fn open_sinks(registry: &Registry, ctx: &SinkContext) -> Vec<Box<dyn EventSink>> {
    let mut sinks = Vec::new();
    for named in registry.sinks() {
        match (named.func)(ctx) {
            Ok(sink) => sinks.push(sink),
            Err(err) => error!("sink {} did not start: {err}", named.name),
        }
    }
    if sinks.is_empty() {
        warn!("this build has no event sink; events are counted and dropped");
    }
    sinks
}

fn open_transport(entry: &TransportEntry) -> Result<Box<dyn Transport>, BridgeError> {
    let mut transport = (entry.factory)()?;
    if let Err(err) = transport.open() {
        // Release whatever the failed open left behind. The open error is the one to report.
        let _ = transport.close();
        return Err(err);
    }
    Ok(transport)
}

/// Queues one frame. Returns false when the decode thread is gone.
fn send_job(tx: &Sender<Job>, transport: usize, frame: Frame, stats: &Stats) -> bool {
    match tx.try_send(Job { transport, frame }) {
        Ok(()) => true,
        Err(TrySendError::Full(_)) => {
            stats.drop_frame();
            true
        }
        Err(TrySendError::Disconnected(_)) => false,
    }
}

/// Remembers the cause of the last failed open of one transport, so that only a new cause is a
/// warning. The same cause again is a debug line.
#[derive(Debug, Default)]
struct OpenFailureLog {
    last: Option<String>,
}

impl OpenFailureLog {
    /// Logs one failed open. Returns true when the line was a warning (a new cause).
    fn note(&mut self, transport: &str, cause: &str) -> bool {
        if self.last.as_deref() == Some(cause) {
            debug!("transport {transport} did not open: {cause}");
            false
        } else {
            warn!("transport {transport} did not open: {cause}");
            self.last = Some(cause.to_owned());
            true
        }
    }

    /// Forgets the cause after a successful open, so a later failure is a warning again.
    fn clear(&mut self) {
        self.last = None;
    }
}

/// The body of one reader thread.
fn reader_loop(
    index: usize,
    entry: TransportEntry,
    tx: &Sender<Job>,
    shutdown: &ShutdownHandle,
    stats: &Stats,
) {
    let mut codec = entry.codec.map(|make| make());
    let mut transport: Option<Box<dyn Transport>> = None;
    let mut frame = Frame::new();
    let mut frames: Vec<Frame> = Vec::new();
    // The change epoch before the current open, and whether the open gave any frame.
    let mut opened_at = shutdown.change_epoch();
    let mut got_frame = false;
    // The cause of the last failed open. The first failure of a cause is a warning, a repeat of
    // the same cause is a debug line, so a long wait does not fill the log.
    let mut open_failure = OpenFailureLog::default();
    // The service whose hub this reader waits on, when the open said `Waiting`.
    let mut awaiting: Option<(u32, Arc<ChangeHub>)> = None;

    while !shutdown.is_triggered() {
        if transport.is_none() {
            // Read the epochs before the attempt: a change that comes during it is not lost.
            let seen = shutdown.change_epoch();
            let service_seen = awaiting.as_ref().map(|(_, hub)| hub.epoch());
            match open_transport(&entry) {
                Ok(opened) => {
                    info!("transport {} is open", entry.name);
                    transport = Some(opened);
                    opened_at = seen;
                    got_frame = false;
                    open_failure.clear();
                    awaiting = None;
                }
                Err(BridgeError::Waiting { service }) => {
                    open_failure.note(entry.name, &format!("waiting for service {service}"));
                    match (&awaiting, service_seen) {
                        (Some((awaited, hub)), Some(epoch)) if *awaited == service => {
                            // No timer. The wait ends when that service is added on the modem
                            // node, or at the shutdown. An unrelated service wakes nobody.
                            if hub.wait_after(epoch, None) == Wait::Closed {
                                break;
                            }
                        }
                        _ => {
                            // The first wait for this service: make its hub, let the shutdown
                            // close it, and look once more now that the epoch is known. A service
                            // that came during the first attempt is then not lost.
                            let hub = crate::service_wait::hub(service);
                            shutdown.close_service_hub_at_stop(service, &hub);
                            awaiting = Some((service, hub));
                        }
                    }
                }
                Err(err) => {
                    open_failure.note(entry.name, &err.to_string());
                    awaiting = None;
                    // No timer. The next attempt waits for a device event (a node that
                    // appeared, a modem subsystem that came back) or for the shutdown.
                    if shutdown.wait_change(seen) == Wait::Closed {
                        break;
                    }
                }
            }
            continue;
        }
        let Some(active) = transport.as_mut() else {
            continue;
        };

        match active.read(&mut frame) {
            Ok(()) => {
                if frame.is_empty() {
                    // An empty frame carries nothing. Every transport waits inside `read` for
                    // its input (a blocking read with a limit), so this is not a spin.
                    continue;
                }
                got_frame = true;
                bump(&stats.frames_read);
                let delivered = match codec.as_mut() {
                    None => send_job(tx, index, std::mem::take(&mut frame), stats),
                    Some(codec) => {
                        frames.clear();
                        if let Err(err) =
                            codec.decode(frame.bytes(), frame.received_ns(), &mut frames)
                        {
                            warn!(
                                "codec of transport {} failed: {err}; state reset",
                                entry.name
                            );
                            codec.reset();
                        }
                        frames
                            .drain(..)
                            .all(|piece| send_job(tx, index, piece, stats))
                    }
                };
                if !delivered {
                    warn!("decode thread is gone; reader {} stops", entry.name);
                    break;
                }
            }
            Err(BridgeError::Timeout { .. }) => {}
            Err(err) if err.is_input_error() => {
                bump(&stats.input_errors);
                debug!("transport {} gave bad input: {err}", entry.name);
            }
            Err(err) => {
                if let BridgeError::Restart { cause, .. } = &err {
                    // A planned end of the session, not a failure.
                    info!("transport {} restarts its session ({cause})", entry.name);
                } else {
                    bump(&stats.transport_errors);
                    warn!("transport {} failed: {err}; reconnecting", entry.name);
                }
                if let Err(close_err) = active.close() {
                    debug!("transport {} close after failure: {close_err}", entry.name);
                }
                transport = None;
                if let Some(codec) = codec.as_mut() {
                    codec.reset();
                }
                bump(&stats.reconnects);
                // A transport that gave frames since its open reopens at once. One that failed
                // with no frame at all waits for a device event or for the shutdown, so a
                // peer that closes on every connect cannot make the reader spin.
                if !got_frame && shutdown.wait_change(opened_at) == Wait::Closed {
                    break;
                }
            }
        }
    }

    if let Some(mut open) = transport.take() {
        match open.close() {
            Ok(()) => info!("transport {} is closed", entry.name),
            Err(err) => warn!("transport {} close failed: {err}", entry.name),
        }
    }
}

/// The transports whose frames are DIAG frames. The decode threads copy each of their frames
/// into the raw data ring ([`nj_ipc::raw`]), so that events can name the frame they came from.
const RAW_TAP_TRANSPORTS: &[&str] = &["diag", "mdlog"];

/// Per-transport state inside one decode thread.
struct WorkerTransport {
    clock: ClockFit,
    /// True when the frames of this transport go into the raw data ring.
    raw_tap: bool,
    /// Indexes into the decode thread's decoder list.
    decoders: Vec<usize>,
}

/// The state of one decode thread.
struct DecodeWorker {
    transports: Vec<WorkerTransport>,
    decoders: Vec<Box<dyn Decoder>>,
    normalizers: Vec<Box<dyn Normalize<NormalizedEvent>>>,
    restart_gen: Arc<AtomicU64>,
    restart_seen: u64,
    stats: Arc<Stats>,
    records: Vec<Record>,
    events: Vec<NormalizedEvent>,
}

impl DecodeWorker {
    /// Makes the decoders and normalizers for one decode thread. A factory that fails is logged
    /// and left out. The other components still run.
    fn new(registry: &Registry, restart_gen: Arc<AtomicU64>, stats: Arc<Stats>) -> Self {
        let mut decoders = Vec::new();
        let mut decoder_entries = Vec::new();
        for entry in registry.decoders() {
            match (entry.factory)() {
                Ok(decoder) => {
                    decoders.push(decoder);
                    decoder_entries.push(*entry);
                }
                Err(err) => error!("decoder {} did not start: {err}", entry.name),
            }
        }
        let transports = registry
            .transports()
            .iter()
            .map(|registered| WorkerTransport {
                clock: registered.clock.clone(),
                raw_tap: RAW_TAP_TRANSPORTS.contains(&registered.entry.name),
                decoders: decoder_entries
                    .iter()
                    .enumerate()
                    .filter(|(_, entry)| {
                        entry.transports.is_empty()
                            || entry.transports.contains(&registered.entry.name)
                    })
                    .map(|(index, _)| index)
                    .collect(),
            })
            .collect();
        let mut normalizers = Vec::new();
        for named in registry.normalizers() {
            match (named.func)() {
                Ok(normalizer) => normalizers.push(normalizer),
                Err(err) => error!("normalizer {} did not start: {err}", named.name),
            }
        }
        let restart_seen = restart_gen.load(Ordering::Acquire);
        Self {
            transports,
            decoders,
            normalizers,
            restart_gen,
            restart_seen,
            stats,
            records: Vec::new(),
            events: Vec::new(),
        }
    }

    fn reset_clocks(&mut self) {
        for transport in &mut self.transports {
            transport.clock.reset();
        }
    }

    /// Decodes and normalizes one frame and queues the events. Returns false when the writer is
    /// gone.
    fn process(&mut self, job: &Job, out: &Sender<NormalizedEvent>) -> bool {
        // A modem restart seen by any decode thread resets every clock fit.
        let generation = self.restart_gen.load(Ordering::Acquire);
        if generation != self.restart_seen {
            self.restart_seen = generation;
            self.reset_clocks();
        }

        self.records.clear();
        let Some(transport) = self.transports.get(job.transport) else {
            bump(&self.stats.decode_errors);
            return true;
        };
        let raw = nj_ipc::raw::global();
        // The raw reference of this frame, which the events of the frame carry.
        let raw_ref = if transport.raw_tap {
            raw.push_frame(job.frame.received_ns(), job.frame.bytes())
        } else {
            None
        };
        for &index in &transport.decoders {
            let Some(decoder) = self.decoders.get_mut(index) else {
                continue;
            };
            if let Err(err) = decoder.decode(&job.frame, &mut self.records) {
                if err.is_input_error() {
                    bump(&self.stats.input_errors);
                } else {
                    bump(&self.stats.decode_errors);
                }
                debug!("decoder {} dropped a frame: {err}", decoder.name());
            }
        }
        if self.records.is_empty() {
            return true;
        }

        if self
            .records
            .iter()
            .any(|record| matches!(record, Record::Remoteproc(_)))
        {
            self.restart_seen = self
                .restart_gen
                .fetch_add(1, Ordering::AcqRel)
                .wrapping_add(1);
            self.reset_clocks();
            info!("remote processor state changed; clock fits reset");
        }

        let Some(transport) = self.transports.get_mut(job.transport) else {
            return true;
        };
        for record in &self.records {
            bump(&self.stats.records);
            tap_record(raw, record);
            let time = record.time();
            if let Some(ticks) = time.modem_ts
                && transport.clock.add_pair(ticks, time.received_ns) == FitUpdate::RestartDetected
            {
                debug!("modem clock went back; clock fit restarted");
            }
            let ctx = NormalizeContext::new(&transport.clock);
            self.events.clear();
            for normalizer in &mut self.normalizers {
                if let Err(err) = normalizer.normalize(record, &ctx, &mut self.events) {
                    if err.is_input_error() {
                        bump(&self.stats.input_errors);
                    } else {
                        bump(&self.stats.decode_errors);
                    }
                    debug!("normalizer dropped a {} record: {err}", record.kind());
                }
            }
            for mut event in self.events.drain(..) {
                if let Some(raw_ref) = raw_ref
                    && event.raw_refs.is_empty()
                {
                    event.raw_refs.push(raw_ref);
                }
                match out.try_send(event) {
                    Ok(()) => bump(&self.stats.events),
                    Err(TrySendError::Full(_)) => self.stats.drop_event(),
                    Err(TrySendError::Disconnected(_)) => return false,
                }
            }
        }
        true
    }
}

/// Copies the research view of one decoded record into the raw data ring: the text of a debug
/// message, or the bytes of a QMI indication. A debug message without text (no message database)
/// gives its hash and arguments as text. Only while the research streams are on: nothing else
/// reads these entries, and they would push frames out of the ring.
fn tap_record(raw: &nj_ipc::raw::RawRing, record: &Record) {
    if !raw.streaming() {
        return;
    }
    match record {
        Record::F3(f3) => {
            let ts = f3.time.received_ns;
            match &f3.text {
                Some(text) => {
                    let _ = raw.push_f3_text(ts, text);
                }
                None => {
                    let args: Vec<String> = f3.args.iter().map(|arg| format!("{arg:#x}")).collect();
                    let text = format!("#{:08x} [{}]", f3.hash, args.join(", "));
                    let _ = raw.push_f3_text(ts, &text);
                }
            }
        }
        Record::Qmi(ind) => {
            let encoded =
                nj_ipc::raw::encode_indication(ind.service, ind.txn, ind.message_id, &ind.tlvs);
            let _ = raw.push_indication(ind.time.received_ns, &encoded);
        }
        _ => {}
    }
}

/// The body of one decode thread. It drains its queue before it stops.
///
/// It sleeps in `recv` until a frame comes, with no timer: only the reader threads hold the
/// frame senders, so the queue ends (and the thread stops) when the last reader of this queue
/// stopped at shutdown. A reader that does not stop keeps its decode thread too.
fn worker_loop(mut worker: DecodeWorker, rx: &Receiver<Job>, out: &Sender<NormalizedEvent>) {
    while let Ok(job) = rx.recv() {
        if !worker.process(&job, out) {
            warn!("writer is gone; decode thread stops");
            break;
        }
    }
}

/// Per-sink delivery state, so that a failing sink logs once and not for every event.
struct SinkSlot {
    sink: Box<dyn EventSink>,
    failing: bool,
}

/// The body of the writer thread. It gives each event at once to every sink, tells the sinks
/// about losses, and at the end reports the last losses and closes every sink.
///
/// The thread blocks until an event comes or a loss is signalled. It has no timer and no
/// deadline, so an idle phone has no wake-up. A flood of drops is already one signal: the
/// signal slot holds one wake, and the count of drops goes to the sinks in one report.
fn writer_loop(rx: &Receiver<NormalizedEvent>, sinks: Vec<Box<dyn EventSink>>, stats: &Stats) {
    let mut slots: Vec<SinkSlot> = sinks
        .into_iter()
        .map(|sink| SinkSlot {
            sink,
            failing: false,
        })
        .collect();
    loop {
        let mut select = Select::new();
        let event_index = select.recv(rx);
        let drop_index = select.recv(&stats.drop_wake.rx);
        let operation = select.select();
        let index = operation.index();
        if index == event_index {
            match operation.recv(rx) {
                Ok(mut event) => {
                    report_drops(&mut slots, stats);
                    for slot in slots.iter_mut() {
                        slot.sink.prepare(&mut event);
                    }
                    deliver(&mut slots, &event, stats);
                }
                Err(_) => {
                    report_drops(&mut slots, stats);
                    break;
                }
            }
        } else if index == drop_index {
            let _ = operation.recv(&stats.drop_wake.rx);
            report_drops(&mut slots, stats);
        }
    }
    for slot in &mut slots {
        slot.sink.close();
    }
}

/// Tells every sink how many frames and events were lost since the last report.
fn report_drops(slots: &mut [SinkSlot], stats: &Stats) {
    if stats.drops_pending.load(Ordering::Relaxed) == 0 {
        return;
    }
    let dropped = stats.drops_pending.swap(0, Ordering::Relaxed);
    let dropped = u32::try_from(dropped).unwrap_or(u32::MAX);
    if dropped == 0 {
        return;
    }
    for slot in slots.iter_mut() {
        let result = slot.sink.dropped(dropped);
        track(slot, result, stats);
    }
}

/// Gives one event to every sink.
fn deliver(slots: &mut [SinkSlot], event: &NormalizedEvent, stats: &Stats) {
    if slots.is_empty() {
        bump(&stats.events_undelivered);
        return;
    }
    for slot in slots.iter_mut() {
        let result = slot.sink.send(event);
        if track(slot, result, stats) {
            bump(&stats.deliveries);
        }
    }
}

/// Counts a sink result and logs only the change between working and failing. Returns true
/// when the call worked.
fn track(slot: &mut SinkSlot, result: Result<(), BridgeError>, stats: &Stats) -> bool {
    match result {
        Ok(()) => {
            if slot.failing {
                info!("sink {} delivers again", slot.sink.name());
                slot.failing = false;
            }
            true
        }
        Err(err) => {
            bump(&stats.sink_errors);
            if !slot.failing {
                warn!("sink {} failed: {err}", slot.sink.name());
                slot.failing = true;
            }
            false
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Logging
// ---------------------------------------------------------------------------------------------

/// A log file with one backup. When the next line would make the file longer than the limit,
/// the file becomes the backup (the old backup goes away) and a new file starts. The two files
/// together never hold more than two times the limit.
#[derive(Debug)]
pub struct RotatingFile {
    path: PathBuf,
    backup: PathBuf,
    limit: u64,
    file: Option<File>,
    size: u64,
}

impl RotatingFile {
    /// Opens or makes the log file at `path`. The backup is `path` with `.1` added.
    pub fn open(path: PathBuf, limit: u64) -> io::Result<Self> {
        let mut backup_name = path.as_os_str().to_owned();
        backup_name.push(".1");
        let backup = PathBuf::from(backup_name);
        let limit = limit.max(2);
        let file = open_append(&path)?;
        let size = file.metadata()?.len();
        let mut rotating = Self {
            path,
            backup,
            limit,
            file: Some(file),
            size,
        };
        if rotating.size >= rotating.limit {
            rotating.rotate()?;
        }
        Ok(rotating)
    }

    /// Writes one line. Line breaks in `line` become spaces, and a line longer than the file
    /// limit or [`MAX_LOG_LINE`] is cut at a character boundary.
    pub fn write_line(&mut self, line: &str) -> io::Result<()> {
        let max_len = usize::try_from(self.limit.saturating_sub(1))
            .unwrap_or(usize::MAX)
            .min(MAX_LOG_LINE);
        let line = cut_at_char_boundary(line, max_len).replace(['\n', '\r'], " ");
        let needed = len_u64(line.len()).saturating_add(1);
        if self.size > 0 && self.size.saturating_add(needed) > self.limit {
            self.rotate()?;
        }
        if self.file.is_none() {
            let file = open_append(&self.path)?;
            self.size = file.metadata()?.len();
            self.file = Some(file);
        }
        let Some(file) = self.file.as_mut() else {
            return Err(io::Error::other("log file is not open"));
        };
        file.write_all(line.as_bytes())?;
        file.write_all(b"\n")?;
        self.size = self.size.saturating_add(needed);
        Ok(())
    }

    /// Writes buffered data to the file.
    pub fn flush(&mut self) -> io::Result<()> {
        match self.file.as_mut() {
            Some(file) => file.flush(),
            None => Ok(()),
        }
    }

    fn rotate(&mut self) -> io::Result<()> {
        self.file = None;
        if let Err(err) = fs::rename(&self.path, &self.backup)
            && err.kind() != io::ErrorKind::NotFound
        {
            // No backup is possible. Empty the file so that the size limit still holds.
            OpenOptions::new()
                .write(true)
                .truncate(true)
                .custom_flags(libc::O_NOFOLLOW)
                .open(&self.path)?;
        }
        let file = open_append(&self.path)?;
        self.size = file.metadata()?.len();
        self.file = Some(file);
        Ok(())
    }
}

fn open_append(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)
}

/// The longest start of `text` that is at most `max` bytes and ends on a character boundary.
fn cut_at_char_boundary(text: &str, max: usize) -> &str {
    if text.len() <= max {
        return text;
    }
    let end = (0..=max)
        .rev()
        .find(|&index| text.is_char_boundary(index))
        .unwrap_or(0);
    text.get(..end).unwrap_or("")
}

/// Formats one log file line.
fn format_line(time_ms: u128, level: log::Level, target: &str, message: &str) -> String {
    format!("{time_ms} {level:<5} {target}: {message}")
}

/// The bridge logger: logcat (or standard error off Android) plus the rotating log file.
struct BridgeLogger {
    level: LevelFilter,
    file: Option<Mutex<RotatingFile>>,
    #[cfg(target_os = "android")]
    android: android_logger::AndroidLogger,
}

impl Log for BridgeLogger {
    fn enabled(&self, metadata: &Metadata<'_>) -> bool {
        metadata.level() <= self.level
    }

    fn log(&self, record: &log::Record<'_>) {
        if !self.enabled(record.metadata()) {
            return;
        }
        #[cfg(target_os = "android")]
        {
            self.android.log(record);
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = writeln!(
                io::stderr(),
                "{LOG_TAG} {} {}: {}",
                record.level(),
                record.target(),
                record.args()
            );
        }
        if let Some(file) = &self.file {
            let line = format_line(
                unix_ms(),
                record.level(),
                record.target(),
                &record.args().to_string(),
            );
            // A full disk must not stop the bridge. The line is lost.
            let _ = lock(file).write_line(&line);
        }
    }

    fn flush(&self) {
        if let Some(file) = &self.file {
            let _ = lock(file).flush();
        }
    }
}

/// Starts logging to logcat tag [`LOG_TAG`] and, when `log_dir` is given, to
/// `log_dir/bridge.log` with one backup of at most [`LOG_FILE_LIMIT`] bytes each.
///
/// Returns the error when the log file does not open. Logcat logging still starts. A second
/// call changes nothing.
pub fn init_logging(log_dir: Option<&Path>, verbose: bool) -> Option<io::Error> {
    let level = if verbose {
        LevelFilter::Debug
    } else {
        LevelFilter::Info
    };
    let (file, file_error) =
        match log_dir.map(|dir| RotatingFile::open(dir.join(LOG_FILE_NAME), LOG_FILE_LIMIT)) {
            Some(Ok(file)) => (Some(Mutex::new(file)), None),
            Some(Err(err)) => (None, Some(err)),
            None => (None, None),
        };
    let logger = BridgeLogger {
        level,
        file,
        #[cfg(target_os = "android")]
        android: android_logger::AndroidLogger::new(
            android_logger::Config::default()
                .with_max_level(level)
                .with_tag(LOG_TAG),
        ),
    };
    let logger: &'static BridgeLogger = Box::leak(Box::new(logger));
    if log::set_logger(logger).is_ok() {
        log::set_max_level(level);
    }
    file_error
}

// ---------------------------------------------------------------------------------------------
// Panic hook
// ---------------------------------------------------------------------------------------------

/// Set by the first panic. Every later panic parks its thread.
static IN_PANIC: AtomicBool = AtomicBool::new(false);

/// The content of one crash report.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CrashReport {
    /// The panic message.
    pub message: String,
    /// The name of the thread that panicked.
    pub thread: String,
    /// The source location of the panic.
    pub location: String,
    /// The backtrace text.
    pub backtrace: String,
    /// The wall-clock time in milliseconds since 1970.
    pub time_ms: u128,
}

impl CrashReport {
    /// Builds the report for a panic in the current thread.
    pub fn from_panic(info: &std::panic::PanicHookInfo<'_>) -> Self {
        let payload = info.payload();
        let message = payload
            .downcast_ref::<&str>()
            .map(|text| (*text).to_owned())
            .or_else(|| payload.downcast_ref::<String>().cloned())
            .unwrap_or_else(|| "panic with a payload that is not text".to_owned());
        let location = info.location().map_or_else(
            || "unknown".to_owned(),
            |at| format!("{}:{}:{}", at.file(), at.line(), at.column()),
        );
        Self {
            message,
            thread: thread::current().name().unwrap_or("unnamed").to_owned(),
            location,
            backtrace: std::backtrace::Backtrace::force_capture().to_string(),
            time_ms: unix_ms(),
        }
    }

    /// The report text.
    pub fn render(&self) -> String {
        format!(
            "message: {}\nthread: {}\nlocation: {}\ntime_ms: {}\nbacktrace:\n{}\n",
            self.message, self.thread, self.location, self.time_ms, self.backtrace
        )
    }
}

/// Writes `report` to `dir/panic-<time_ms>.txt`. Never overwrites a report: when the name is
/// taken, it adds `-1`, `-2` and so on. Makes `dir` when it is missing.
pub fn write_crash_report(dir: &Path, report: &CrashReport) -> io::Result<PathBuf> {
    make_private_dir(dir)?;
    let base = format!("panic-{}", report.time_ms);
    for attempt in 0..MAX_REPORTS_PER_MS {
        let name = if attempt == 0 {
            format!("{base}.txt")
        } else {
            format!("{base}-{attempt}.txt")
        };
        let path = dir.join(name);
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(&path)
        {
            Ok(mut file) => {
                file.write_all(report.render().as_bytes())?;
                file.sync_all()?;
                return Ok(path);
            }
            Err(err) if err.kind() == io::ErrorKind::AlreadyExists => {}
            Err(err) => return Err(err),
        }
    }
    Err(io::Error::new(
        io::ErrorKind::AlreadyExists,
        "too many crash reports with the same time",
    ))
}

/// Lets only the first panicking thread write a report.
///
/// The first caller builds the report with `make`, writes it to `crash_dir` and gets the report
/// and the write result. Every later caller gets `None`. It must park and leave the exit to the
/// first caller, so that a second panic never cuts the first report short.
fn first_panic_report(
    gate: &AtomicBool,
    crash_dir: &Path,
    make: impl FnOnce() -> CrashReport,
) -> Option<(CrashReport, io::Result<PathBuf>)> {
    if gate.swap(true, Ordering::SeqCst) {
        return None;
    }
    let report = make();
    let written = write_crash_report(crash_dir, &report);
    Some((report, written))
}

/// Parks the current thread for good. The first panicking thread ends the process.
fn park_forever() -> ! {
    loop {
        thread::park();
    }
}

/// Installs the panic hook. On a panic in any thread it writes a crash report to `crash_dir`
/// (or to standard error when that fails) and exits the process with [`PANIC_EXIT_CODE`].
/// When a second thread panics during the report, that thread parks, and the first one finishes
/// the report and exits.
///
/// It exits before the stack unwinds. No destructor runs, no transport closes and no
/// maintenance step runs, so the panic never touches the radio on the way out. The next start
/// of the daemon restores the modem state.
pub fn install_panic_hook(crash_dir: PathBuf) {
    std::panic::set_hook(Box::new(move |info| {
        let Some((report, written)) =
            first_panic_report(&IN_PANIC, &crash_dir, || CrashReport::from_panic(info))
        else {
            park_forever();
        };
        let mut stderr = io::stderr();
        match written {
            Ok(path) => {
                let _ = writeln!(
                    stderr,
                    "nightjar-mast-bridge: panic in thread {}, report in {}",
                    report.thread,
                    path.display()
                );
            }
            Err(err) => {
                let _ = writeln!(
                    stderr,
                    "nightjar-mast-bridge: panic, report not written ({err}):\n{}",
                    report.render()
                );
            }
        }
        std::process::exit(PANIC_EXIT_CODE);
    }));
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wiring::DecoderEntry;
    use nj_core::{LogPacketRecord, ProtocolCodec, RecordTime, RemoteprocEvent};
    use std::sync::atomic::AtomicUsize;

    fn temp_dir(tag: &str) -> PathBuf {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "nj-bridge-{tag}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn timeout() -> BridgeError {
        BridgeError::Timeout {
            op: "test read",
            limit_ms: 5,
        }
    }

    fn quiet_read() -> Result<(), BridgeError> {
        thread::sleep(Duration::from_millis(5));
        Err(timeout())
    }

    /// Stops the run after 20 s, so that a broken test fails instead of hanging.
    fn watchdog(shutdown: &ShutdownHandle) {
        let stop = shutdown.clone();
        thread::spawn(move || {
            if !stop.sleep(Duration::from_secs(20)) {
                stop.trigger("test watchdog");
            }
        });
    }

    fn event(seq: u64) -> NormalizedEvent {
        NormalizedEvent {
            seq,
            ..Default::default()
        }
    }

    /// Makes one log packet record per frame, with the first byte as the log code.
    struct ByteDecoder;

    impl Decoder for ByteDecoder {
        fn name(&self) -> &'static str {
            "bytes"
        }
        fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
            let Some(&first) = frame.bytes().first() else {
                return Err(BridgeError::Truncated {
                    what: "test frame",
                    needed: 1,
                    available: 0,
                });
            };
            if first == 0xFF {
                let mut rec = RemoteprocEvent::new(RecordTime::received(frame.received_ns()));
                rec.name = "mss".to_owned();
                out.push(Record::Remoteproc(rec));
                return Ok(1);
            }
            let mut rec = LogPacketRecord::new(RecordTime::modem(
                u64::from(first).wrapping_mul(1_000),
                frame.received_ns(),
            ));
            rec.log_code = u16::from(first);
            out.push(Record::LogPacket(rec));
            Ok(1)
        }
    }

    fn make_byte_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
        Ok(Box::new(ByteDecoder))
    }

    /// Turns each log packet record into one event with the log code as the sequence number.
    struct SeqNormalizer;

    impl Normalize<NormalizedEvent> for SeqNormalizer {
        fn normalize(
            &mut self,
            record: &Record,
            ctx: &NormalizeContext<'_>,
            out: &mut Vec<NormalizedEvent>,
        ) -> Result<usize, BridgeError> {
            let Record::LogPacket(rec) = record else {
                return Ok(0);
            };
            out.push(NormalizedEvent {
                seq: u64::from(rec.log_code),
                ts_elapsed_ns: ctx.elapsed_ns(&rec.time),
                ..Default::default()
            });
            Ok(1)
        }
    }

    fn make_seq_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
        Ok(Box::new(SeqNormalizer))
    }

    fn base_registry() -> Registry {
        let mut registry = Registry::default();
        registry.add_decoder(DecoderEntry {
            name: "bytes",
            transports: &[],
            factory: make_byte_decoder,
        });
        registry.add_normalizer("seq", make_seq_normalizer);
        registry
    }

    fn prepared_state(tag: &str) -> (PathBuf, StateDir) {
        let dir = temp_dir(tag);
        let state = StateDir::new(dir.join("state"));
        state.prepare().unwrap();
        (dir, state)
    }

    #[test]
    fn daemon_moves_frames_to_the_sink_in_order_and_restores_the_mask_on_shutdown() {
        static OPENS: AtomicUsize = AtomicUsize::new(0);
        static CLOSES: AtomicUsize = AtomicUsize::new(0);
        static SEEN: Mutex<Vec<u64>> = Mutex::new(Vec::new());

        struct Source {
            next: u8,
        }
        impl Transport for Source {
            fn name(&self) -> &'static str {
                "src"
            }
            fn open(&mut self) -> Result<(), BridgeError> {
                OPENS.fetch_add(1, Ordering::SeqCst);
                Ok(())
            }
            fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
                if self.next >= 5 {
                    return quiet_read();
                }
                frame.clear();
                frame.extend(&[self.next])?;
                frame.set_received_ns(1_000_000);
                self.next = self.next.wrapping_add(1);
                Ok(())
            }
            fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) -> Result<(), BridgeError> {
                CLOSES.fetch_add(1, Ordering::SeqCst);
                Ok(())
            }
        }
        fn make_source() -> Result<Box<dyn Transport>, BridgeError> {
            Ok(Box::new(Source { next: 0 }))
        }
        struct Collect {
            shutdown: ShutdownHandle,
        }
        impl EventSink for Collect {
            fn name(&self) -> &'static str {
                "collect"
            }
            fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
                let mut seen = SEEN.lock().unwrap();
                seen.push(event.seq);
                if seen.len() >= 5 {
                    self.shutdown.trigger("test done");
                }
                Ok(())
            }
            fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) {}
        }
        fn make_sink(ctx: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
            Ok(Box::new(Collect {
                shutdown: ctx.shutdown.clone(),
            }))
        }

        let mut registry = base_registry();
        registry.add_transport(TransportEntry {
            name: "src",
            factory: make_source,
            codec: None,
            nominal_ns_per_tick: 1.0,
        });
        registry.add_sink("collect", make_sink);

        let (dir, state) = prepared_state("daemon");
        let shutdown = ShutdownHandle::new();
        watchdog(&shutdown);
        let report = run_daemon(registry, &state, &shutdown);

        assert_eq!(report.reason, Some("test done"));
        assert_eq!(*SEEN.lock().unwrap(), vec![0, 1, 2, 3, 4]);
        assert_eq!(OPENS.load(Ordering::SeqCst), 1);
        assert_eq!(CLOSES.load(Ordering::SeqCst), 1);
        assert!(!report.start_failed);
        assert_eq!(report.leaked_threads, 0);
        assert_eq!(report.panicked_threads, 0);
        assert_eq!(report.stats.frames_read, 5);
        assert_eq!(report.stats.events, 5);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn reader_reopens_the_transport_after_the_peer_closes_it() {
        static FACTORY_CALLS: AtomicUsize = AtomicUsize::new(0);
        static SEEN: Mutex<Vec<u64>> = Mutex::new(Vec::new());

        struct Flaky {
            first: bool,
            sent: bool,
        }
        impl Transport for Flaky {
            fn name(&self) -> &'static str {
                "flaky"
            }
            fn open(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
            fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
                if !self.sent {
                    self.sent = true;
                    frame.clear();
                    frame.extend(&[if self.first { 1 } else { 2 }])?;
                    return Ok(());
                }
                if self.first {
                    return Err(BridgeError::Closed { name: "flaky" });
                }
                quiet_read()
            }
            fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
        }
        fn make_flaky() -> Result<Box<dyn Transport>, BridgeError> {
            let call = FACTORY_CALLS.fetch_add(1, Ordering::SeqCst);
            Ok(Box::new(Flaky {
                first: call == 0,
                sent: false,
            }))
        }
        struct Collect {
            shutdown: ShutdownHandle,
        }
        impl EventSink for Collect {
            fn name(&self) -> &'static str {
                "collect"
            }
            fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
                let mut seen = SEEN.lock().unwrap();
                seen.push(event.seq);
                if seen.contains(&2) {
                    self.shutdown.trigger("test done");
                }
                Ok(())
            }
            fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) {}
        }
        fn make_sink(ctx: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
            Ok(Box::new(Collect {
                shutdown: ctx.shutdown.clone(),
            }))
        }

        let mut registry = base_registry();
        registry.add_transport(TransportEntry {
            name: "flaky",
            factory: make_flaky,
            codec: None,
            nominal_ns_per_tick: 1.0,
        });
        registry.add_sink("collect", make_sink);

        let (dir, state) = prepared_state("reconnect");
        let shutdown = ShutdownHandle::new();
        watchdog(&shutdown);
        let report = run_daemon(registry, &state, &shutdown);

        assert_eq!(report.reason, Some("test done"));
        assert_eq!(*SEEN.lock().unwrap(), vec![1, 2]);
        assert_eq!(FACTORY_CALLS.load(Ordering::SeqCst), 2);
        assert_eq!(report.stats.reconnects, 1);
        assert_eq!(report.stats.transport_errors, 1);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn bad_input_and_open_failures_do_not_stop_the_reader() {
        static FACTORY_CALLS: AtomicUsize = AtomicUsize::new(0);
        static SEEN: Mutex<Vec<u64>> = Mutex::new(Vec::new());
        static HANDLE: Mutex<Option<ShutdownHandle>> = Mutex::new(None);

        struct Picky {
            step: u8,
        }
        impl Transport for Picky {
            fn name(&self) -> &'static str {
                "picky"
            }
            fn open(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
            fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
                self.step = self.step.saturating_add(1);
                match self.step {
                    1 => Err(BridgeError::Malformed {
                        what: "test frame",
                        detail: "bad",
                    }),
                    2 => {
                        // An empty read gives no frame.
                        frame.clear();
                        Ok(())
                    }
                    3 => {
                        frame.clear();
                        frame.extend(&[7])?;
                        Ok(())
                    }
                    _ => quiet_read(),
                }
            }
            fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
        }
        fn make_picky() -> Result<Box<dyn Transport>, BridgeError> {
            // The first factory call fails, as when the device node is not there yet.
            if FACTORY_CALLS.fetch_add(1, Ordering::SeqCst) == 0 {
                // The node then appears: a device event tells the reader to try again.
                if let Some(handle) = HANDLE.lock().unwrap().as_ref() {
                    handle.notify_change();
                }
                return Err(BridgeError::io(
                    "test open",
                    io::Error::from(io::ErrorKind::NotFound),
                ));
            }
            Ok(Box::new(Picky { step: 0 }))
        }
        struct Collect {
            shutdown: ShutdownHandle,
        }
        impl EventSink for Collect {
            fn name(&self) -> &'static str {
                "collect"
            }
            fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
                let mut seen = SEEN.lock().unwrap();
                seen.push(event.seq);
                if !seen.is_empty() {
                    self.shutdown.trigger("test done");
                }
                Ok(())
            }
            fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) {}
        }
        fn make_sink(ctx: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
            Ok(Box::new(Collect {
                shutdown: ctx.shutdown.clone(),
            }))
        }

        let mut registry = base_registry();
        registry.add_transport(TransportEntry {
            name: "picky",
            factory: make_picky,
            codec: None,
            nominal_ns_per_tick: 1.0,
        });
        registry.add_sink("collect", make_sink);

        let (dir, state) = prepared_state("badinput");
        let shutdown = ShutdownHandle::new();
        *HANDLE.lock().unwrap() = Some(shutdown.clone());
        watchdog(&shutdown);
        let report = run_daemon(registry, &state, &shutdown);

        assert_eq!(report.reason, Some("test done"));
        assert_eq!(*SEEN.lock().unwrap(), vec![7]);
        assert_eq!(report.stats.input_errors, 1);
        assert_eq!(report.stats.frames_read, 1);
        assert_eq!(FACTORY_CALLS.load(Ordering::SeqCst), 2);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn codec_cuts_a_byte_stream_into_frames() {
        static SEEN: Mutex<Vec<u64>> = Mutex::new(Vec::new());

        /// Ends each frame with a zero byte.
        #[derive(Default)]
        struct ZeroCodec {
            partial: Vec<u8>,
        }
        impl ProtocolCodec for ZeroCodec {
            fn decode(
                &mut self,
                input: &[u8],
                received_ns: i64,
                frames: &mut Vec<Frame>,
            ) -> Result<usize, BridgeError> {
                let mut count = 0usize;
                for &byte in input {
                    if byte == 0 {
                        frames.push(Frame::from_bytes(&self.partial, received_ns)?);
                        self.partial.clear();
                        count = count.saturating_add(1);
                    } else {
                        self.partial.push(byte);
                    }
                }
                Ok(count)
            }
            fn encode(&self, payload: &[u8], out: &mut Frame) -> Result<(), BridgeError> {
                out.extend(payload)?;
                out.extend(&[0])
            }
            fn dropped_frames(&self) -> u64 {
                0
            }
            fn reset(&mut self) {
                self.partial.clear();
            }
        }
        fn make_codec() -> Box<dyn ProtocolCodec> {
            Box::new(ZeroCodec::default())
        }
        struct Stream {
            sent: bool,
        }
        impl Transport for Stream {
            fn name(&self) -> &'static str {
                "stream"
            }
            fn open(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
            fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
                if self.sent {
                    return quiet_read();
                }
                self.sent = true;
                frame.clear();
                // Two whole frames and the start of a third that never ends.
                frame.extend(&[3, 0, 4, 0, 5])?;
                Ok(())
            }
            fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
        }
        fn make_stream() -> Result<Box<dyn Transport>, BridgeError> {
            Ok(Box::new(Stream { sent: false }))
        }
        struct Collect {
            shutdown: ShutdownHandle,
        }
        impl EventSink for Collect {
            fn name(&self) -> &'static str {
                "collect"
            }
            fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
                let mut seen = SEEN.lock().unwrap();
                seen.push(event.seq);
                if seen.len() >= 2 {
                    self.shutdown.trigger("test done");
                }
                Ok(())
            }
            fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) {}
        }
        fn make_sink(ctx: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
            Ok(Box::new(Collect {
                shutdown: ctx.shutdown.clone(),
            }))
        }

        let mut registry = base_registry();
        registry.add_transport(TransportEntry {
            name: "stream",
            factory: make_stream,
            codec: Some(make_codec),
            nominal_ns_per_tick: 1.0,
        });
        registry.add_sink("collect", make_sink);

        let (dir, state) = prepared_state("codec");
        let shutdown = ShutdownHandle::new();
        watchdog(&shutdown);
        let report = run_daemon(registry, &state, &shutdown);

        assert_eq!(report.reason, Some("test done"));
        assert_eq!(*SEEN.lock().unwrap(), vec![3, 4]);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn daemon_without_components_waits_for_shutdown_and_stops_cleanly() {
        let (dir, state) = prepared_state("empty");
        let shutdown = ShutdownHandle::new();
        let stop = shutdown.clone();
        thread::spawn(move || {
            thread::sleep(Duration::from_millis(50));
            stop.trigger("test stop");
        });
        let report = run_daemon(Registry::default(), &state, &shutdown);
        assert_eq!(report.reason, Some("test stop"));
        assert_eq!(report.leaked_threads, 0);
        assert_eq!(report.stats, StatsSnapshot::default());
        fs::remove_dir_all(dir).unwrap();
    }

    /// What a recording sink saw, in order.
    #[derive(Debug, Clone, PartialEq, Eq)]
    enum Seen {
        Event(u64),
        Dropped(u32),
        Closed,
    }

    struct Recorder(Arc<Mutex<Vec<Seen>>>);

    impl EventSink for Recorder {
        fn name(&self) -> &'static str {
            "recorder"
        }
        fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
            self.0.lock().unwrap().push(Seen::Event(event.seq));
            Ok(())
        }
        fn dropped(&mut self, count: u32) -> Result<(), BridgeError> {
            self.0.lock().unwrap().push(Seen::Dropped(count));
            Ok(())
        }
        fn close(&mut self) {
            self.0.lock().unwrap().push(Seen::Closed);
        }
    }

    #[test]
    fn writer_fans_out_every_event_in_order_reports_drops_and_closes_sinks() {
        let first = Arc::new(Mutex::new(Vec::new()));
        let second = Arc::new(Mutex::new(Vec::new()));
        let stats = Stats::default();
        stats.drop_event();
        stats.drop_frame();
        stats.drop_event();
        let (tx, rx) = bounded(1000);
        for seq in 0..600u64 {
            tx.send(event(seq)).unwrap();
        }
        drop(tx);
        let sinks: Vec<Box<dyn EventSink>> = vec![
            Box::new(Recorder(Arc::clone(&first))),
            Box::new(Recorder(Arc::clone(&second))),
        ];
        writer_loop(&rx, sinks, &stats);

        let mut expected = vec![Seen::Dropped(3)];
        expected.extend((0..600u64).map(Seen::Event));
        expected.push(Seen::Closed);
        assert_eq!(*first.lock().unwrap(), expected);
        assert_eq!(*second.lock().unwrap(), expected);
        assert_eq!(stats.snapshot().deliveries, 1200);
        assert_eq!(stats.drops_pending.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn event_reaches_the_sink_without_waiting_for_a_batch() {
        struct Probe(Sender<u64>);
        impl EventSink for Probe {
            fn name(&self) -> &'static str {
                "probe"
            }
            fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
                let _ = self.0.send(event.seq);
                Ok(())
            }
            fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) {}
        }
        let (probe_tx, probe_rx) = bounded(4);
        let (tx, rx) = bounded(4);
        let writer = thread::spawn(move || {
            let sinks: Vec<Box<dyn EventSink>> = vec![Box::new(Probe(probe_tx))];
            writer_loop(&rx, sinks, &Stats::default());
        });
        let start = Instant::now();
        tx.send(event(7)).unwrap();
        assert_eq!(probe_rx.recv_timeout(Duration::from_secs(2)).unwrap(), 7);
        assert!(start.elapsed() < Duration::from_millis(500));
        drop(tx);
        writer.join().unwrap();
    }

    #[test]
    fn writer_reports_a_loss_at_once_with_no_event() {
        struct Probe(Sender<u32>);
        impl EventSink for Probe {
            fn name(&self) -> &'static str {
                "probe"
            }
            fn send(&mut self, _event: &NormalizedEvent) -> Result<(), BridgeError> {
                Ok(())
            }
            fn dropped(&mut self, count: u32) -> Result<(), BridgeError> {
                let _ = self.0.send(count);
                Ok(())
            }
            fn close(&mut self) {}
        }
        let stats = Arc::new(Stats::default());
        let (probe_tx, probe_rx) = bounded(4);
        let (tx, rx) = bounded::<NormalizedEvent>(4);
        let writer_stats = Arc::clone(&stats);
        let writer = thread::spawn(move || {
            let sinks: Vec<Box<dyn EventSink>> = vec![Box::new(Probe(probe_tx))];
            writer_loop(&rx, sinks, &writer_stats);
        });
        // Two losses, one after the other: the count reaches the sink with no event and with no
        // time gap. The sink may get them in one report or in two, never fewer than the count.
        stats.drop_frame();
        let mut seen = probe_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        stats.drop_event();
        seen += probe_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        assert_eq!(seen, 2);
        drop(tx);
        writer.join().unwrap();
        // No loss is left to report.
        assert!(probe_rx.try_recv().is_err());
    }

    #[test]
    fn writer_does_not_wake_while_no_event_comes_and_no_loss_is_signalled() {
        static REPORTS: AtomicUsize = AtomicUsize::new(0);
        struct Counter;
        impl EventSink for Counter {
            fn name(&self) -> &'static str {
                "counter"
            }
            fn send(&mut self, _event: &NormalizedEvent) -> Result<(), BridgeError> {
                REPORTS.fetch_add(1, Ordering::SeqCst);
                Ok(())
            }
            fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
                REPORTS.fetch_add(1, Ordering::SeqCst);
                Ok(())
            }
            fn close(&mut self) {}
        }
        let stats = Arc::new(Stats::default());
        let (tx, rx) = bounded::<NormalizedEvent>(4);
        let writer_stats = Arc::clone(&stats);
        let writer = thread::spawn(move || {
            let sinks: Vec<Box<dyn EventSink>> = vec![Box::new(Counter)];
            writer_loop(&rx, sinks, &writer_stats);
        });
        thread::sleep(Duration::from_millis(300));
        drop(tx);
        writer.join().unwrap();
        // No event and no loss: the writer slept the whole time and told the sink nothing.
        assert_eq!(REPORTS.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn writer_without_sinks_counts_undelivered_events() {
        let stats = Stats::default();
        let (tx, rx) = bounded(16);
        for seq in 0..10u64 {
            tx.send(event(seq)).unwrap();
        }
        drop(tx);
        writer_loop(&rx, Vec::new(), &stats);
        assert_eq!(stats.snapshot().events_undelivered, 10);
    }

    #[test]
    fn failing_sink_is_counted_and_other_sinks_still_receive() {
        struct Broken;
        impl EventSink for Broken {
            fn name(&self) -> &'static str {
                "broken"
            }
            fn send(&mut self, _event: &NormalizedEvent) -> Result<(), BridgeError> {
                Err(BridgeError::NotOpen { name: "broken" })
            }
            fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
                Err(BridgeError::NotOpen { name: "broken" })
            }
            fn close(&mut self) {}
        }
        let seen = Arc::new(Mutex::new(Vec::new()));
        let stats = Stats::default();
        let (tx, rx) = bounded(16);
        for seq in 0..3u64 {
            tx.send(event(seq)).unwrap();
        }
        drop(tx);
        let sinks: Vec<Box<dyn EventSink>> =
            vec![Box::new(Broken), Box::new(Recorder(Arc::clone(&seen)))];
        writer_loop(&rx, sinks, &stats);
        assert_eq!(
            *seen.lock().unwrap(),
            vec![Seen::Event(0), Seen::Event(1), Seen::Event(2), Seen::Closed]
        );
        let snap = stats.snapshot();
        assert_eq!(snap.sink_errors, 3);
        assert_eq!(snap.deliveries, 3);
    }

    fn two_transport_registry(decoder_transports: &'static [&'static str]) -> Registry {
        fn never() -> Result<Box<dyn Transport>, BridgeError> {
            Err(BridgeError::Unsupported { what: "test" })
        }
        let mut registry = Registry::default();
        for name in ["a", "b"] {
            registry.add_transport(TransportEntry {
                name,
                factory: never,
                codec: None,
                nominal_ns_per_tick: 1.0,
            });
        }
        registry.add_decoder(DecoderEntry {
            name: "bytes",
            transports: decoder_transports,
            factory: make_byte_decoder,
        });
        registry.add_normalizer("seq", make_seq_normalizer);
        registry
    }

    fn job(transport: usize, byte: u8, received_ns: i64) -> Job {
        Job {
            transport,
            frame: Frame::from_bytes(&[byte], received_ns).unwrap(),
        }
    }

    #[test]
    fn decoder_gets_only_the_frames_of_its_transports() {
        let registry = two_transport_registry(&["a"]);
        let mut worker = DecodeWorker::new(
            &registry,
            Arc::new(AtomicU64::new(0)),
            Arc::new(Stats::default()),
        );
        let (tx, rx) = bounded(16);
        assert!(worker.process(&job(0, 1, 10), &tx));
        assert!(worker.process(&job(1, 2, 20), &tx));
        let seqs: Vec<u64> = rx.try_iter().map(|e| e.seq).collect();
        assert_eq!(seqs, vec![1]);
    }

    #[test]
    fn unknown_transport_index_is_counted_not_a_panic() {
        let registry = two_transport_registry(&[]);
        let stats = Arc::new(Stats::default());
        let mut worker =
            DecodeWorker::new(&registry, Arc::new(AtomicU64::new(0)), Arc::clone(&stats));
        let (tx, _rx) = bounded(16);
        assert!(worker.process(&job(9, 1, 10), &tx));
        assert_eq!(stats.snapshot().decode_errors, 1);
    }

    #[test]
    fn decoder_input_error_is_counted_and_the_worker_continues() {
        let registry = two_transport_registry(&[]);
        let stats = Arc::new(Stats::default());
        let mut worker =
            DecodeWorker::new(&registry, Arc::new(AtomicU64::new(0)), Arc::clone(&stats));
        let (tx, rx) = bounded(16);
        let empty = Job {
            transport: 0,
            frame: Frame::from_bytes(&[], 10).unwrap(),
        };
        assert!(worker.process(&empty, &tx));
        assert!(worker.process(&job(0, 4, 20), &tx));
        assert_eq!(stats.snapshot().input_errors, 1);
        assert_eq!(rx.try_iter().count(), 1);
    }

    #[test]
    fn modem_restart_resets_the_clock_fits_of_every_decode_thread() {
        let registry = two_transport_registry(&[]);
        let generation = Arc::new(AtomicU64::new(0));
        let stats = Arc::new(Stats::default());
        let mut first = DecodeWorker::new(&registry, Arc::clone(&generation), Arc::clone(&stats));
        let mut second = DecodeWorker::new(&registry, Arc::clone(&generation), Arc::clone(&stats));
        let (tx, _rx) = bounded(64);

        assert!(first.process(&job(0, 1, 1_000), &tx));
        assert!(second.process(&job(1, 1, 1_000), &tx));
        assert!(second.process(&job(1, 2, 2_000), &tx));
        assert_eq!(first.transports[0].clock.len(), 1);
        assert_eq!(second.transports[1].clock.len(), 2);

        // A remote processor record on the first thread.
        assert!(first.process(&job(0, 0xFF, 3_000), &tx));
        assert_eq!(generation.load(Ordering::SeqCst), 1);
        assert!(first.transports.iter().all(|t| t.clock.is_empty()));

        // The second thread resets on its next frame, before it adds the new pair.
        assert!(second.process(&job(1, 3, 4_000), &tx));
        assert_eq!(second.transports[1].clock.len(), 1);
    }

    #[test]
    fn worker_reports_a_gone_writer() {
        let registry = two_transport_registry(&[]);
        let mut worker = DecodeWorker::new(
            &registry,
            Arc::new(AtomicU64::new(0)),
            Arc::new(Stats::default()),
        );
        let (tx, rx) = bounded(16);
        drop(rx);
        assert!(!worker.process(&job(0, 1, 10), &tx));
    }

    #[test]
    fn full_event_queue_drops_and_counts_events() {
        let registry = two_transport_registry(&[]);
        let stats = Arc::new(Stats::default());
        let mut worker =
            DecodeWorker::new(&registry, Arc::new(AtomicU64::new(0)), Arc::clone(&stats));
        let (tx, _rx) = bounded(1);
        assert!(worker.process(&job(0, 1, 10), &tx));
        assert!(worker.process(&job(0, 2, 20), &tx));
        let snap = stats.snapshot();
        assert_eq!(snap.events, 1);
        assert_eq!(snap.events_dropped, 1);
        assert_eq!(stats.drops_pending.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn frame_queue_full_drops_and_counts_frames() {
        let stats = Stats::default();
        let (tx, rx) = bounded(1);
        assert!(send_job(&tx, 0, Frame::new(), &stats));
        assert!(send_job(&tx, 0, Frame::new(), &stats));
        assert_eq!(stats.snapshot().frames_dropped, 1);
        drop(rx);
        assert!(!send_job(&tx, 0, Frame::new(), &stats));
    }

    #[test]
    fn wait_change_ends_on_a_change_or_on_the_shutdown() {
        let shutdown = ShutdownHandle::new();
        let seen = shutdown.change_epoch();
        shutdown.notify_change();
        assert_eq!(
            shutdown.wait_change(seen),
            Wait::Changed(seen.saturating_add(1))
        );
        let blocked = {
            let shutdown = shutdown.clone();
            let seen = shutdown.change_epoch();
            thread::spawn(move || shutdown.wait_change(seen))
        };
        shutdown.trigger("stop");
        assert_eq!(blocked.join().unwrap(), Wait::Closed);
        assert_eq!(shutdown.wait_change(0), Wait::Closed);
    }

    #[test]
    fn a_reader_that_cannot_open_waits_for_a_device_event() {
        static CALLS: AtomicUsize = AtomicUsize::new(0);
        static PING: Mutex<Option<Sender<()>>> = Mutex::new(None);

        fn never_opens() -> Result<Box<dyn Transport>, BridgeError> {
            CALLS.fetch_add(1, Ordering::SeqCst);
            if let Some(ping) = PING.lock().unwrap().as_ref() {
                let _ = ping.send(());
            }
            Err(BridgeError::io(
                "test open",
                io::Error::from(io::ErrorKind::NotFound),
            ))
        }

        let (ping_tx, ping_rx) = bounded::<()>(8);
        *PING.lock().unwrap() = Some(ping_tx);
        let shutdown = ShutdownHandle::new();
        let (job_tx, _job_rx) = bounded::<Job>(4);
        let stats = Arc::new(Stats::default());
        let entry = TransportEntry {
            name: "absent",
            factory: never_opens,
            codec: None,
            nominal_ns_per_tick: 1.0,
        };
        let reader = {
            let shutdown = shutdown.clone();
            let stats = Arc::clone(&stats);
            thread::spawn(move || reader_loop(0, entry, &job_tx, &shutdown, &stats))
        };
        ping_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        // No timer retries the open. Only a device event does.
        assert!(ping_rx.recv_timeout(Duration::from_millis(200)).is_err());
        shutdown.notify_change();
        ping_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        shutdown.trigger("test done");
        reader.join().unwrap();
        assert_eq!(CALLS.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn a_reader_that_waits_for_a_service_ignores_unrelated_changes() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        static CALLS: AtomicUsize = AtomicUsize::new(0);
        static PING: Mutex<Option<Sender<()>>> = Mutex::new(None);
        const AWAITED: u32 = 9_101;

        fn needs_service() -> Result<Box<dyn Transport>, BridgeError> {
            CALLS.fetch_add(1, Ordering::SeqCst);
            if let Some(ping) = PING.lock().unwrap().as_ref() {
                let _ = ping.send(());
            }
            Err(BridgeError::Waiting { service: AWAITED })
        }

        let (ping_tx, ping_rx) = bounded::<()>(256);
        *PING.lock().unwrap() = Some(ping_tx);
        let shutdown = ShutdownHandle::new();
        let (job_tx, _job_rx) = bounded::<Job>(4);
        let stats = Arc::new(Stats::default());
        let entry = TransportEntry {
            name: "needs-service",
            factory: needs_service,
            codec: None,
            nominal_ns_per_tick: 1.0,
        };
        let reader = {
            let shutdown = shutdown.clone();
            let stats = Arc::clone(&stats);
            thread::spawn(move || reader_loop(0, entry, &job_tx, &shutdown, &stats))
        };
        // The first attempt makes the hub, the second one waits on it.
        ping_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        ping_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        // A burst of 60 unrelated QRTR changes: device changes and other services.
        for other in 0..60u32 {
            shutdown.notify_change();
            crate::service_wait::notify_added(other);
        }
        assert!(
            ping_rx.recv_timeout(Duration::from_millis(300)).is_err(),
            "an unrelated change must not wake the reader"
        );
        // The awaited service is added: one more attempt.
        crate::service_wait::notify_added(AWAITED);
        ping_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        assert!(ping_rx.recv_timeout(Duration::from_millis(200)).is_err());
        shutdown.trigger("test done");
        reader.join().unwrap();
        assert_eq!(CALLS.load(Ordering::SeqCst), 3);
    }

    #[test]
    fn a_service_hub_gets_one_stop_hook_however_often_readers_wait() {
        let shutdown = ShutdownHandle::new();
        let hub = crate::service_wait::hub(9_020);
        assert!(shutdown.close_service_hub_at_stop(9_020, &hub));
        assert!(!shutdown.close_service_hub_at_stop(9_020, &hub));
        assert!(!shutdown.close_service_hub_at_stop(9_020, &hub));
        assert_eq!(lock(&shutdown.inner.stop_hooks).len(), 1);
        // A second service gets its own hook.
        let other = crate::service_wait::hub(9_021);
        assert!(shutdown.close_service_hub_at_stop(9_021, &other));
        assert_eq!(lock(&shutdown.inner.stop_hooks).len(), 2);
        // The hook closes the hub at the shutdown.
        let seen = hub.epoch();
        shutdown.trigger("test done");
        assert_eq!(hub.wait_after(seen, None), Wait::Closed);
    }

    #[test]
    fn only_a_new_open_failure_cause_is_a_warning() {
        let mut log = OpenFailureLog::default();
        assert!(log.note("t", "waiting for service 3"));
        assert!(!log.note("t", "waiting for service 3"));
        assert!(log.note("t", "other cause"));
        log.clear();
        assert!(log.note("t", "other cause"));
    }

    #[test]
    fn shutdown_keeps_the_first_reason_and_wakes_sleepers() {
        let shutdown = ShutdownHandle::new();
        assert!(!shutdown.is_triggered());
        assert!(!shutdown.sleep(Duration::from_millis(1)));
        let sleeper = {
            let shutdown = shutdown.clone();
            thread::spawn(move || shutdown.sleep(Duration::from_secs(30)))
        };
        thread::sleep(Duration::from_millis(20));
        shutdown.trigger("first");
        shutdown.trigger("second");
        assert!(sleeper.join().unwrap());
        assert!(shutdown.is_triggered());
        assert_eq!(shutdown.reason(), Some("first"));
        shutdown.wait();
        assert!(shutdown.sleep(Duration::ZERO));
    }

    #[test]
    fn join_gives_up_at_the_deadline() {
        let (tx, rx) = bounded::<()>(1);
        let slow = thread::spawn(move || {
            let _ = rx.recv_timeout(Duration::from_secs(5));
        });
        let fast = thread::spawn(|| {});
        let deadline = Instant::now().checked_add(Duration::from_millis(50));
        let (leaked, panicked) = join_before(
            vec![("fast".to_owned(), fast), ("slow".to_owned(), slow)],
            deadline,
        );
        assert_eq!((leaked, panicked), (vec!["slow".to_owned()], 0));
        tx.send(()).unwrap();
    }

    #[test]
    fn join_counts_a_panicked_thread() {
        let handle = thread::spawn(|| panic!("test panic"));
        let deadline = Instant::now().checked_add(Duration::from_secs(5));
        assert_eq!(
            join_before(vec![("p".to_owned(), handle)], deadline),
            (Vec::new(), 1)
        );
    }

    #[test]
    fn maintenance_steps_all_run_and_failures_are_counted() {
        static RUNS: AtomicUsize = AtomicUsize::new(0);
        fn fails(_dir: &Path) -> Result<(), BridgeError> {
            RUNS.fetch_add(1, Ordering::SeqCst);
            Err(BridgeError::Unsupported { what: "test" })
        }
        fn works(_dir: &Path) -> Result<(), BridgeError> {
            RUNS.fetch_add(1, Ordering::SeqCst);
            Ok(())
        }
        let hooks = [
            Named {
                name: "a",
                func: fails as MaintenanceFn,
            },
            Named {
                name: "b",
                func: works as MaintenanceFn,
            },
        ];
        assert_eq!(
            run_hooks("test", &hooks, Path::new("/nonexistent")),
            HookOutcome::Done { ran: 2, failed: 1 }
        );
        assert_eq!(RUNS.load(Ordering::SeqCst), 2);
        assert_eq!(
            run_hooks("test", &[], Path::new("/nonexistent")),
            HookOutcome::NoneRegistered
        );
    }

    #[test]
    fn start_steps_run_once_in_order_and_a_failure_does_not_stop_the_others() {
        static ORDER: Mutex<Vec<&'static str>> = Mutex::new(Vec::new());
        fn first(_ctx: &SinkContext) -> Result<(), BridgeError> {
            lock(&ORDER).push("first");
            Err(BridgeError::Unsupported { what: "test" })
        }
        fn second(_ctx: &SinkContext) -> Result<(), BridgeError> {
            lock(&ORDER).push("second");
            Ok(())
        }
        let mut registry = Registry::default();
        registry.add_start("first", first);
        registry.add_start("second", second);
        let ctx = SinkContext {
            state_dir: temp_dir("start-steps"),
            shutdown: ShutdownHandle::new(),
        };
        assert_eq!(run_start_steps(&registry, &ctx), 1);
        assert_eq!(*lock(&ORDER), vec!["first", "second"]);
    }

    #[test]
    fn instance_lock_is_exclusive_and_freed_on_drop() {
        let dir = temp_dir("lock");
        let first = InstanceLock::acquire(&dir).unwrap();
        assert!(matches!(InstanceLock::acquire(&dir), Err(LockError::Busy)));
        drop(first);
        assert!(InstanceLock::acquire(&dir).is_ok());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn instance_lock_reports_a_missing_directory() {
        let dir = temp_dir("lockmissing").join("absent");
        assert!(matches!(InstanceLock::acquire(&dir), Err(LockError::Io(_))));
    }

    #[test]
    fn state_dirs_are_private_and_symlinks_are_refused() {
        let dir = temp_dir("state");
        let state = StateDir::new(dir.join("root"));
        state.prepare().unwrap();
        let dirs = [
            state.root().to_path_buf(),
            state.crash_dir(),
            state.log_dir(),
            state.run_dir(),
        ];
        for sub in dirs {
            let mode = fs::metadata(&sub).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o700, "{}", sub.display());
        }
        // An existing directory with a wider mode is narrowed.
        fs::set_permissions(state.log_dir(), fs::Permissions::from_mode(0o755)).unwrap();
        state.prepare().unwrap();
        let mode = fs::metadata(state.log_dir()).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o700);

        let target = dir.join("elsewhere");
        fs::create_dir(&target).unwrap();
        let link = dir.join("link");
        std::os::unix::fs::symlink(&target, &link).unwrap();
        assert!(make_private_dir(&link).is_err());

        let file = dir.join("file");
        fs::write(&file, b"x").unwrap();
        assert!(make_private_dir(&file).is_err());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn log_file_rotates_and_keeps_at_most_two_files_within_the_limit() {
        let dir = temp_dir("log");
        let path = dir.join(LOG_FILE_NAME);
        let limit = 100u64;
        let mut log = RotatingFile::open(path.clone(), limit).unwrap();
        for index in 0..50u32 {
            log.write_line(&format!("line {index:04} with some text"))
                .unwrap();
            let main = fs::metadata(&path).unwrap().len();
            assert!(main <= limit, "main file is {main} bytes");
        }
        log.flush().unwrap();
        let backup = fs::metadata(&log.backup).unwrap().len();
        assert!(backup <= limit);
        assert!(backup > 0);
        let text = fs::read_to_string(&path).unwrap();
        assert!(text.ends_with("line 0049 with some text\n"));
        // Only the file and one backup exist.
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 2);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn log_file_that_is_already_full_rotates_on_open() {
        let dir = temp_dir("logfull");
        let path = dir.join(LOG_FILE_NAME);
        fs::write(&path, vec![b'x'; 200]).unwrap();
        let log = RotatingFile::open(path.clone(), 100).unwrap();
        assert_eq!(fs::metadata(&path).unwrap().len(), 0);
        assert_eq!(fs::metadata(&log.backup).unwrap().len(), 200);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn long_and_multi_line_messages_stay_one_bounded_line() {
        let dir = temp_dir("loglong");
        let path = dir.join(LOG_FILE_NAME);
        let mut log = RotatingFile::open(path.clone(), 50).unwrap();
        log.write_line(&format!("a\nb\r{}", "é".repeat(100)))
            .unwrap();
        let text = fs::read_to_string(&path).unwrap();
        assert_eq!(text.lines().count(), 1);
        assert!(text.len() <= 50);
        assert!(text.starts_with("a b "));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn cut_keeps_character_boundaries() {
        assert_eq!(cut_at_char_boundary("abc", 10), "abc");
        assert_eq!(cut_at_char_boundary("abc", 2), "ab");
        assert_eq!(cut_at_char_boundary("éé", 3), "é");
        assert_eq!(cut_at_char_boundary("é", 1), "");
        assert_eq!(cut_at_char_boundary("", 0), "");
    }

    #[test]
    fn log_line_format_has_time_level_target_and_message() {
        let line = format_line(42, log::Level::Warn, "nj", "hello");
        assert_eq!(line, "42 WARN  nj: hello");
    }

    fn sample_report(time_ms: u128) -> CrashReport {
        CrashReport {
            message: "index out of range".to_owned(),
            thread: "nj-decode-1".to_owned(),
            location: "src/x.rs:1:2".to_owned(),
            backtrace: "0: frame".to_owned(),
            time_ms,
        }
    }

    #[test]
    fn crash_report_names_message_thread_and_backtrace() {
        let text = sample_report(7).render();
        assert!(text.contains("message: index out of range\n"));
        assert!(text.contains("thread: nj-decode-1\n"));
        assert!(text.contains("location: src/x.rs:1:2\n"));
        assert!(text.contains("backtrace:\n0: frame"));
    }

    #[test]
    fn crash_report_file_is_written_and_never_overwritten() {
        let dir = temp_dir("crash").join("crash");
        let first = write_crash_report(&dir, &sample_report(1234)).unwrap();
        let second = write_crash_report(&dir, &sample_report(1234)).unwrap();
        assert_eq!(
            first.file_name().unwrap().to_str().unwrap(),
            "panic-1234.txt"
        );
        assert_eq!(
            second.file_name().unwrap().to_str().unwrap(),
            "panic-1234-1.txt"
        );
        let text = fs::read_to_string(&first).unwrap();
        assert!(text.contains("thread: nj-decode-1"));
        let mode = fs::metadata(&first).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
        fs::remove_dir_all(dir.parent().unwrap()).unwrap();
    }

    #[test]
    fn crash_report_from_a_real_panic_in_a_named_thread() {
        let captured: Arc<Mutex<Option<CrashReport>>> = Arc::new(Mutex::new(None));
        let slot = Arc::clone(&captured);
        let handle = thread::Builder::new()
            .name("nj-test-panic".to_owned())
            .spawn(move || {
                // Build the report inside a panic in this thread, as the hook does, then catch
                // the panic so that the test process goes on.
                let previous = std::panic::take_hook();
                std::panic::set_hook(Box::new(move |info| {
                    if thread::current().name() == Some("nj-test-panic") {
                        *slot.lock().unwrap() = Some(CrashReport::from_panic(info));
                    }
                }));
                let result = std::panic::catch_unwind(|| panic!("boom {}", 7));
                std::panic::set_hook(previous);
                assert!(result.is_err());
            })
            .unwrap();
        handle.join().unwrap();
        let report = captured.lock().unwrap().clone().unwrap();
        assert_eq!(report.message, "boom 7");
        assert_eq!(report.thread, "nj-test-panic");
        assert!(report.location.contains("runtime.rs"));
        assert!(!report.backtrace.is_empty());
        assert_eq!(PANIC_EXIT_CODE, 101);
    }

    #[test]
    fn two_concurrent_panics_give_one_complete_report() {
        let dir = temp_dir("twopanics").join("crash");
        let gate = Arc::new(AtomicBool::new(false));
        let barrier = Arc::new(std::sync::Barrier::new(2));
        let handles: Vec<_> = ["nj-panic-a", "nj-panic-b"]
            .into_iter()
            .map(|name| {
                let gate = Arc::clone(&gate);
                let barrier = Arc::clone(&barrier);
                let dir = dir.clone();
                thread::Builder::new()
                    .name(name.to_owned())
                    .spawn(move || {
                        barrier.wait();
                        first_panic_report(&gate, &dir, || {
                            let mut report = sample_report(555);
                            report.thread = name.to_owned();
                            report
                        })
                        .map(|(report, written)| (report, written.unwrap()))
                    })
                    .unwrap()
            })
            .collect();
        let results: Vec<_> = handles.into_iter().map(|h| h.join().unwrap()).collect();
        let winners: Vec<_> = results.iter().flatten().collect();
        assert_eq!(winners.len(), 1);
        let (report, path) = winners[0];
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
        assert_eq!(fs::read_to_string(path).unwrap(), report.render());
        fs::remove_dir_all(dir.parent().unwrap()).unwrap();
    }

    #[test]
    fn sigterm_stops_the_daemon_gracefully() {
        let registry = Registry::default();
        let (dir, state) = prepared_state("signal");
        let shutdown = ShutdownHandle::new();
        watchdog(&shutdown);
        let handle = watch_signals(shutdown.clone()).unwrap();
        let raiser = thread::spawn(|| {
            thread::sleep(Duration::from_millis(50));
            signal_hook::low_level::raise(SIGTERM).unwrap();
        });
        let report = run_daemon(registry, &state, &shutdown);
        raiser.join().unwrap();
        handle.close();
        assert_eq!(report.reason, Some("signal SIGTERM"));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn signal_reasons_name_the_signal() {
        assert_eq!(signal_reason(SIGTERM), "signal SIGTERM");
        assert_eq!(signal_reason(SIGINT), "signal SIGINT");
        assert_eq!(signal_reason(SIGHUP), "signal SIGHUP");
        assert_eq!(signal_reason(0), "signal of another kind");
    }

    #[test]
    fn transport_that_does_not_stop_is_named() {
        struct Stuck;
        impl Transport for Stuck {
            fn name(&self) -> &'static str {
                "stuck"
            }
            fn open(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
            fn read(&mut self, _frame: &mut Frame) -> Result<(), BridgeError> {
                // Breaks the time limit rule on purpose.
                thread::sleep(Duration::from_secs(2));
                Err(timeout())
            }
            fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
                Ok(())
            }
            fn close(&mut self) -> Result<(), BridgeError> {
                Ok(())
            }
        }
        fn make_stuck() -> Result<Box<dyn Transport>, BridgeError> {
            Ok(Box::new(Stuck))
        }
        let mut registry = base_registry();
        registry.add_transport(TransportEntry {
            name: "stuck",
            factory: make_stuck,
            codec: None,
            nominal_ns_per_tick: 1.0,
        });
        let (dir, state) = prepared_state("stuck");
        let shutdown = ShutdownHandle::new();
        let stop = shutdown.clone();
        thread::spawn(move || {
            thread::sleep(Duration::from_millis(50));
            stop.trigger("test stop");
        });
        let report =
            run_daemon_with_deadline(registry, &state, &shutdown, Duration::from_millis(200));
        assert_eq!(report.reason, Some("test stop"));
        assert_eq!(report.leaked_transports, vec!["stuck".to_owned()]);
        // The stuck reader, its decode thread (it waits for the reader's frames) and the writer
        // (it waits for the decode thread's events). All end when the reader returns.
        assert_eq!(report.leaked_threads, 3);
        fs::remove_dir_all(dir).unwrap();
    }
}
