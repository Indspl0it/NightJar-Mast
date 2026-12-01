//! The watcher as a bridge transport.
//!
//! The watcher does not poll. The state is read when something says it changed. Each
//! [`RemoteprocTransport::read`] call does one round:
//!
//! 1. Return a waiting event, if any.
//! 2. Read the state when a link signal from the QRTR side or a kernel device event already
//!    asked for it.
//! 3. Block in one `poll(2)` call on two descriptors: the open `state` attribute (a kernel
//!    change notice, `POLLPRI`) and the wake pipe of the [`ModemWatch`] (a link signal, a
//!    device event or the shutdown). The call has no time limit. With no descriptor to wait on,
//!    it blocks on the request hub of the [`ModemWatch`].
//! 4. Read the state when the wait ended on a notice or a wake. Return the event, or
//!    [`BridgeError::Timeout`] (no event this round) when nothing changed. After
//!    [`ModemWatch::close`] it returns [`BridgeError::Closed`].
//!
//! So a change is seen at once when the kernel, the QRTR link or a uevent reports it. If none of
//! them reports a change, the watcher reads nothing and sleeps: the kernel is the source of the
//! notice.
//!
//! Every poll also lists the device coredump class. A name that was not there before is a new
//! crash dump. The first listing at open is the starting point and reports nothing.
//!
//! The transport opens no socket and writes nothing. A reconnect makes a new transport on the
//! same [`ModemWatch`], so the last state survives and a change made in between is reported.

use std::fs::File;
use std::io;
use std::path::PathBuf;
use std::sync::Arc;

use log::{debug, info, warn};
use nj_core::{BridgeError, Frame, RemoteprocState, Transport};
#[cfg(any(target_os = "linux", target_os = "android"))]
use rustix::event::{PollFd, PollFlags, poll};
#[cfg(any(target_os = "linux", target_os = "android"))]
use rustix::io::Errno;
#[cfg(any(target_os = "linux", target_os = "android"))]
use rustix::time::{ClockId, clock_gettime};

use crate::signal::{ModemWatch, WakeFd};
use crate::state::{parse_state, state_text};
use crate::sysfs::{
    DEFAULT_DEVCOREDUMP_ROOT, DEFAULT_ROOT, ModemNode, find_modem, list_entries, read_open_attr,
};
use crate::wire;

/// The transport name.
pub const TRANSPORT_NAME: &str = "remoteproc";

/// The current `CLOCK_BOOTTIME` time in nanoseconds.
pub type Clock = Arc<dyn Fn() -> i64 + Send + Sync>;

/// Blocks until the open `state` attribute reports a kernel change notice or the wake descriptor
/// is readable. Returns true for either. The caller gives at least one of the two. Tests give a
/// waiter that returns at once.
pub type Waiter = Arc<dyn Fn(Option<&File>, Option<WakeFd<'_>>) -> io::Result<bool> + Send + Sync>;

/// The current `CLOCK_BOOTTIME` time in nanoseconds. It counts on during suspend, like the
/// event times of every other bridge source.
#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn boottime_ns() -> i64 {
    let now = clock_gettime(ClockId::Boottime);
    now.tv_sec
        .saturating_mul(1_000_000_000)
        .saturating_add(now.tv_nsec)
}

/// A host without `CLOCK_BOOTTIME` (the bridge runs only on Android; this lets the workspace
/// build and test on other hosts): a monotonic time in nanoseconds since the first call. It is
/// never compared with the event times of a phone.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn boottime_ns() -> i64 {
    static START: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
    let start = START.get_or_init(std::time::Instant::now);
    i64::try_from(start.elapsed().as_nanos()).unwrap_or(i64::MAX)
}

/// The device waiter: one `poll` call with `POLLPRI` on the attribute, which is how sysfs
/// reports a change notice, and `POLLIN` on the wake descriptor. The call has no time limit.
///
/// # Errors
/// The error of `poll`, except an interrupted wait, which returns false. With neither
/// descriptor the wait is refused (`InvalidInput`): the caller waits on a hub then.
pub fn wait_for_notice(file: Option<&File>, wake: Option<WakeFd<'_>>) -> io::Result<bool> {
    if file.is_none() && wake.is_none() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "no descriptor to wait on",
        ));
    }
    notice_on(file, wake)
}

/// `poll` with `POLLPRI` on an open sysfs attribute and `POLLIN` on the wake descriptor.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn notice_on(file: Option<&File>, wake: Option<WakeFd<'_>>) -> io::Result<bool> {
    let mut fds: Vec<PollFd<'_>> = Vec::with_capacity(2);
    if let Some(file) = file {
        fds.push(PollFd::new(file, PollFlags::PRI));
    }
    if let Some(wake) = wake.as_ref() {
        fds.push(PollFd::new(wake, PollFlags::IN));
    }
    match poll(&mut fds, None) {
        Ok(0) => Ok(false),
        Ok(_) => Ok(fds.iter().any(|fd| {
            fd.revents()
                .intersects(PollFlags::PRI | PollFlags::IN | PollFlags::ERR | PollFlags::HUP)
        })),
        Err(Errno::INTR) => Ok(false),
        Err(err) => Err(err.into()),
    }
}

/// A host without sysfs change notices: the wait is refused, never reported as "no change".
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn notice_on(_file: Option<&File>, _wake: Option<WakeFd<'_>>) -> io::Result<bool> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "sysfs change notices need Linux or Android",
    ))
}

/// What the transport uses. [`WatcherConfig::device`] is the setup on a phone. Tests give a
/// fake directory tree, a fake clock and a waiter that returns at once.
pub struct WatcherConfig {
    /// The remoteproc class directory.
    pub root: PathBuf,
    /// The device coredump class directory.
    pub devcoredump_root: PathBuf,
    /// The clock.
    pub clock: Clock,
    /// Waits for a kernel change notice.
    pub waiter: Waiter,
}

impl std::fmt::Debug for WatcherConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WatcherConfig")
            .field("root", &self.root)
            .field("devcoredump_root", &self.devcoredump_root)
            .finish_non_exhaustive()
    }
}

impl WatcherConfig {
    /// The setup on a phone: `/sys/class/remoteproc`, `/sys/class/devcoredump`,
    /// `CLOCK_BOOTTIME` and the `POLLPRI` waiter.
    pub fn device() -> Self {
        Self {
            root: PathBuf::from(DEFAULT_ROOT),
            devcoredump_root: PathBuf::from(DEFAULT_DEVCOREDUMP_ROOT),
            clock: Arc::new(boottime_ns),
            waiter: Arc::new(wait_for_notice),
        }
    }
}

/// The watcher transport. See the module documentation.
pub struct RemoteprocTransport {
    watch: Arc<ModemWatch>,
    config: WatcherConfig,
    node: Option<ModemNode>,
    /// The open `state` attribute that the waiter waits on.
    notice_file: Option<File>,
    /// The device coredump names of the last listing.
    dumps: Vec<String>,
    open: bool,
}

impl std::fmt::Debug for RemoteprocTransport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RemoteprocTransport")
            .field("config", &self.config)
            .field("node", &self.node)
            .field("open", &self.open)
            .finish_non_exhaustive()
    }
}

impl RemoteprocTransport {
    /// Makes a closed transport that keeps its state in `watch`.
    pub fn new(watch: Arc<ModemWatch>, config: WatcherConfig) -> Self {
        Self {
            watch,
            config,
            node: None,
            notice_file: None,
            dumps: Vec::new(),
            open: false,
        }
    }

    /// The selected modem processor, when the transport found one.
    pub fn node(&self) -> Option<&ModemNode> {
        self.node.as_ref()
    }

    /// True when the `state` attribute is open for change notices.
    pub fn has_notice_file(&self) -> bool {
        self.notice_file.is_some()
    }

    fn now(&self) -> i64 {
        (self.config.clock)()
    }

    /// Finds the modem processor and stores the selection.
    fn discover(&mut self) -> Result<(), BridgeError> {
        let hint = self.watch.name_hint();
        let found = find_modem(&self.config.root, hint.as_deref())
            .map_err(|e| BridgeError::io("remoteproc scan", e))?;
        if found.truncated {
            warn!(
                "remoteproc directory has more than {} entries; the rest were not read",
                found.scanned
            );
        }
        if found.matches > 1 {
            warn!(
                "{} remote processors match the modem name; the lowest entry is used",
                found.matches
            );
        }
        let Some(node) = found.node else {
            return Err(BridgeError::io(
                "remoteproc scan",
                io::Error::new(
                    io::ErrorKind::NotFound,
                    "no remote processor has the modem name",
                ),
            ));
        };
        info!("modem remote processor is {} ({})", node.entry, node.name);
        self.watch.core().select(&node.entry, &node.name);
        self.node = Some(node);
        self.notice_file = None;
        Ok(())
    }

    /// Opens the `state` attribute for change notices, when it is not open. The first read
    /// arms the notice: sysfs reports a change since the last read through this file.
    fn open_notice_file(&mut self) {
        if self.notice_file.is_some() {
            return;
        }
        let Some(node) = self.node.as_ref() else {
            return;
        };
        match node.open_state() {
            Ok(mut file) => {
                if read_open_attr(&mut file).is_ok() {
                    self.notice_file = Some(file);
                }
            }
            Err(err) => debug!("remoteproc state notice file did not open: {err}"),
        }
    }

    /// Reads the state through a fresh open of the attribute. A failed read is tried once
    /// more. When the processor directory has gone, the modem is looked up again.
    fn read_state(&mut self) -> Option<RemoteprocState> {
        if self.node.is_none() && self.discover().is_err() {
            return None;
        }
        let node = self.node.as_ref()?;
        let result = node.read_state_text().or_else(|_| node.read_state_text());
        match result {
            Ok(text) => Some(parse_state(&text)),
            Err(err) => {
                debug!("remoteproc state read failed: {err}");
                self.watch.core().count_read_error();
                if err.kind() == io::ErrorKind::NotFound {
                    self.node = None;
                    self.notice_file = None;
                }
                None
            }
        }
    }

    /// Lists the device coredumps and reports the new names.
    fn check_dumps(&mut self, now: i64) {
        let names = match list_entries(&self.config.devcoredump_root) {
            Ok(names) => names,
            Err(err) => {
                debug!("device coredump listing failed: {err}");
                return;
            }
        };
        let new = names.iter().filter(|n| !self.dumps.contains(n)).count();
        if new > 0 {
            info!("{new} new device coredump(s)");
            let mut core = self.watch.core();
            for _ in 0..new {
                core.note_devcoredump(now);
            }
        }
        self.dumps = names;
    }

    /// Reads the state now and feeds it to the state machine.
    fn poll_now(&mut self, now: i64) {
        self.watch.take_read_request();
        // The wake byte that came with the request is used up too. A signal that comes after
        // the line above sets the flag again, and the next wait sees the flag first.
        self.watch.drain_wake();
        self.check_dumps(now);
        let reading = self.read_state();
        let result = self.watch.observe(reading, now);
        if result.changed {
            info!(
                "modem remote processor state is {}",
                reading.map_or("unknown", state_text)
            );
        }
        if result.restarted {
            info!("modem restart detected; modem clients must set up their channels again");
        }
        self.open_notice_file();
    }

    /// Blocks until a kernel change notice or a wake signal arrives. Returns true when a notice or
    /// a signal ended the wait. One `poll` call with no time limit: no slices, no loop, no timer.
    /// With no descriptor to wait on, it blocks on the request hub of the watcher state.
    fn wait(&mut self) -> bool {
        // Read before the checks below, so that a request that comes after them is not lost.
        let seen = self.watch.request_hub().epoch();
        if self.watch.read_requested() || self.watch.is_closed() {
            return true;
        }
        if self.notice_file.is_none() && self.watch.wake_fd().is_none() {
            return self.wait_on_hub(seen);
        }
        let woke = (self.config.waiter)(self.notice_file.as_ref(), self.watch.wake_fd());
        match woke {
            Ok(true) => {
                // Read through the notice file to arm the next notice.
                if let Some(file) = self.notice_file.as_mut()
                    && read_open_attr(file).is_err()
                {
                    self.notice_file = None;
                }
                true
            }
            Ok(false) => self.watch.read_requested(),
            Err(err) => {
                debug!("remoteproc notice wait failed: {err}; waiting for signals only");
                self.notice_file = None;
                if self.watch.wake_fd().is_none() {
                    return self.wait_on_hub(seen);
                }
                self.watch.read_requested()
            }
        }
    }

    /// Blocks on the request hub of the watcher state until a request or the close.
    fn wait_on_hub(&self, seen: u64) -> bool {
        let hub = self.watch.request_hub();
        match hub.wait_after(seen, None) {
            nj_core::Wait::Changed(_) | nj_core::Wait::Closed => true,
            nj_core::Wait::TimedOut => self.watch.read_requested(),
        }
    }

    /// Writes the oldest waiting event into `frame`. Returns false when no event waits.
    fn emit(&mut self, frame: &mut Frame) -> Result<bool, BridgeError> {
        let Some(event) = self.watch.core().take_event() else {
            return Ok(false);
        };
        wire::encode(&event, frame)?;
        Ok(true)
    }

    /// The result of a round that woke with nothing to report. The reader treats it as idle.
    fn quiet() -> BridgeError {
        BridgeError::Timeout {
            op: "remoteproc watch",
            limit_ms: 0,
        }
    }

    fn closed() -> BridgeError {
        BridgeError::Closed {
            name: TRANSPORT_NAME,
        }
    }
}

impl Transport for RemoteprocTransport {
    fn name(&self) -> &'static str {
        TRANSPORT_NAME
    }

    /// Finds the modem, takes the first coredump listing as the starting point and reads the
    /// first state. Opening an open transport does nothing.
    fn open(&mut self) -> Result<(), BridgeError> {
        if self.open {
            return Ok(());
        }
        self.discover()?;
        self.dumps = list_entries(&self.config.devcoredump_root).unwrap_or_default();
        let now = self.now();
        self.poll_now(now);
        self.open = true;
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        if !self.open {
            return Err(BridgeError::NotOpen {
                name: TRANSPORT_NAME,
            });
        }
        frame.clear();
        if self.watch.is_closed() {
            return Err(Self::closed());
        }
        if self.emit(frame)? {
            return Ok(());
        }

        if self.watch.read_requested() {
            let now = self.now();
            self.poll_now(now);
            if self.emit(frame)? {
                return Ok(());
            }
        }

        if self.wait() {
            if self.watch.is_closed() {
                return Err(Self::closed());
            }
            let after = self.now();
            self.poll_now(after);
        }
        if self.emit(frame)? {
            return Ok(());
        }
        Err(Self::quiet())
    }

    /// The watcher only reads. Every write is refused.
    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported {
            what: "the remoteproc watcher only reads",
        })
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        self.notice_file = None;
        self.node = None;
        self.open = false;
        Ok(())
    }
}
