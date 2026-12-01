//! The shared watcher state, the restart signal for modem clients, the link signal from the
//! QRTR side and the status for health.
//!
//! [`ModemWatch`] outlives each transport instance: the bridge makes a new transport after a
//! lost connection, and the state, the counters and the restart count stay. One process-wide
//! instance is at [`ModemWatch::global`].
//!
//! A modem client (QMI, EFS2, DIAG) holds a [`RestartSubscriber`] and calls
//! [`RestartSubscriber::poll`] before it uses its channel. The restart count is a single
//! atomic counter, so no restart is lost and no lock is needed: a subscriber that polls late
//! gets one notice that tells how many restarts it missed.

#[cfg(unix)]
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};

use nj_core::{ChangeHub, RemoteprocState};
use thiserror::Error;

use crate::state::state_text;
use crate::watcher::{Core, Counters, Observation};

/// The longest processor name hint from the profile, in bytes.
pub const MAX_HINT_LEN: usize = 32;

/// Why a name hint was refused.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Error)]
pub enum HintError {
    /// The hint is longer than [`MAX_HINT_LEN`] bytes.
    #[error("the processor name hint is longer than {max} bytes", max = MAX_HINT_LEN)]
    TooLong,
    /// The hint has a character other than printable ASCII.
    #[error("the processor name hint has a character that is not printable ASCII")]
    BadText,
}

/// A copy of the watcher state for the bridge health report.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ModemStatus {
    /// The selected processor entry, for example `remoteproc1`. Empty when none is selected.
    pub entry: String,
    /// The processor name, for example `mss`.
    pub name: String,
    /// The last state read. Unknown before the first reading and while no modem is found.
    pub state: RemoteprocState,
    /// The time of the last change (`CLOCK_BOOTTIME` nanoseconds).
    pub last_change_ns: Option<i64>,
    /// The counters.
    pub counters: Counters,
}

impl ModemStatus {
    /// The state text for the health report, for example `running` or `unknown`.
    pub fn state_text(&self) -> &'static str {
        state_text(self.state)
    }
}

/// One restart notice for a modem client.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RestartNotice {
    /// The restarts since the previous notice. More than 1 means the client polled late. It
    /// sets up its channels again once in all cases.
    pub restarts: u64,
}

/// A borrowed wake descriptor, for the watcher's `poll` call.
#[cfg(unix)]
pub type WakeFd<'a> = std::os::fd::BorrowedFd<'a>;

/// A host without local sockets has no wake descriptor. The type exists so that signatures
/// stay the same; no value of it is ever made.
#[cfg(not(unix))]
#[derive(Debug, Clone, Copy)]
pub struct WakeFd<'a>(std::marker::PhantomData<&'a ()>);

/// An event counter descriptor. A signal adds one to it. The watcher waits for it to become
/// readable in the same `poll` call as the kernel change notice, so a signal ends the wait at
/// once and no thread has to wake on a timer to look for it. It is not a socket.
#[cfg(unix)]
#[derive(Debug)]
struct WakePipe {
    fd: std::os::fd::OwnedFd,
}

#[cfg(unix)]
impl WakePipe {
    fn new() -> Option<Self> {
        let fd = rustix::event::eventfd(
            0,
            rustix::event::EventfdFlags::CLOEXEC | rustix::event::EventfdFlags::NONBLOCK,
        )
        .ok()?;
        Some(Self { fd })
    }
}

/// The shared watcher state. See the module documentation.
#[derive(Debug, Default)]
pub struct ModemWatch {
    /// Wakes a blocked watcher. Made on first use.
    #[cfg(unix)]
    wake: OnceLock<Option<WakePipe>>,
    /// Notified at each modem restart. A modem client may block on it instead of checking the
    /// restart count on a timer.
    restart_hub: Arc<ChangeHub>,
    /// Notified at each [`ModemWatch::request_read`] and closed by [`ModemWatch::close`]. The
    /// watcher blocks on it when it has no descriptor to wait on.
    request_hub: Arc<ChangeHub>,
    /// Set by [`ModemWatch::close`] at the shutdown. The watcher then ends.
    closed: AtomicBool,
    core: Mutex<Core>,
    /// The restart count that subscribers compare with. It changes only after the state that
    /// shows the restart is stored, so a subscriber that sees the new count also sees the new
    /// state.
    generation: AtomicU64,
    /// Set by a link signal. The transport reads the state at once when it sees it.
    read_requested: AtomicBool,
    hint: Mutex<Option<String>>,
}

impl ModemWatch {
    /// Makes a new, empty watcher state.
    pub fn new() -> Self {
        Self::default()
    }

    /// The process-wide watcher state that the bridge uses.
    pub fn global() -> &'static Arc<ModemWatch> {
        static GLOBAL: OnceLock<Arc<ModemWatch>> = OnceLock::new();
        GLOBAL.get_or_init(|| Arc::new(ModemWatch::new()))
    }

    /// Locks the state machine.
    ///
    /// Every change to the state machine is a few field assignments with no call that can
    /// fail in between, so a lock that a panic poisoned still holds a usable state.
    pub(crate) fn core(&self) -> MutexGuard<'_, Core> {
        self.core.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Feeds one state reading to the state machine and raises the restart count when the
    /// reading completed a restart. `None` means the state could not be read.
    ///
    /// The watcher transport calls it. Tests call it to drive a modem restart.
    pub fn observe(&self, reading: Option<RemoteprocState>, now_ns: i64) -> Observation {
        let mut core = self.core();
        let result = core.observe(reading, now_ns);
        if result.restarted {
            // Still under the lock: the new state is stored before the count changes.
            self.generation.fetch_add(1, Ordering::Release);
            self.restart_hub.notify();
        }
        result
    }

    /// Reports from the QRTR side that the modem link is lost: every modem server left, or
    /// the socket reported a network reset. The watcher reads the state at once.
    pub fn report_link_down(&self) {
        self.core().on_link_down();
        self.request_read();
    }

    /// Reports from the QRTR side that the modem link is back. After a loss, the watcher
    /// reads the state at once, and a reading of `running` with no other state seen in
    /// between counts as a restart with two missed transitions.
    pub fn report_link_up(&self) {
        self.core().on_link_up();
        self.request_read();
    }

    /// Asks the watcher to read the state now and wakes it if it waits. A link signal and a
    /// kernel device event for the modem subsystem call it.
    pub fn request_read(&self) {
        self.read_requested.store(true, Ordering::Release);
        self.request_hub.notify();
        #[cfg(unix)]
        {
            if let Some(pipe) = self.wake.get_or_init(WakePipe::new).as_ref() {
                // A counter that is full already holds a wake-up, and the flag above is set, so a
                // failed write loses nothing.
                let _ = rustix::io::write(&pipe.fd, &1_u64.to_ne_bytes());
            }
        }
    }

    /// Ends the watcher: a blocked read wakes and every later read returns closed. Call it at the
    /// shutdown. It never blocks.
    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
        self.request_hub.close();
        self.request_read();
    }

    /// True after [`ModemWatch::close`].
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire)
    }

    /// The hub that is notified at each read request and closed at [`ModemWatch::close`].
    pub fn request_hub(&self) -> &Arc<ChangeHub> {
        &self.request_hub
    }

    /// The descriptor that becomes readable when [`ModemWatch::request_read`] ran. The watcher
    /// adds it to its `poll` call. `None` when this host cannot make one.
    pub fn wake_fd(&self) -> Option<WakeFd<'_>> {
        #[cfg(unix)]
        {
            use std::os::fd::AsFd;
            self.wake
                .get_or_init(WakePipe::new)
                .as_ref()
                .map(|pipe| pipe.fd.as_fd())
        }
        #[cfg(not(unix))]
        {
            None
        }
    }

    /// Empties the wake pipe after the watcher saw it readable.
    pub fn drain_wake(&self) {
        #[cfg(unix)]
        {
            if let Some(pipe) = self.wake.get_or_init(WakePipe::new).as_ref() {
                // One read resets the counter to zero.
                let mut buf = [0u8; 8];
                let _ = rustix::io::read(&pipe.fd, &mut buf);
            }
        }
    }

    /// The hub that is notified at each modem restart.
    pub fn restart_hub(&self) -> &Arc<ChangeHub> {
        &self.restart_hub
    }

    /// True when a link signal asks for a reading. It does not take the request.
    pub fn read_requested(&self) -> bool {
        self.read_requested.load(Ordering::Acquire)
    }

    /// Takes the request for a reading.
    pub fn take_read_request(&self) -> bool {
        self.read_requested.swap(false, Ordering::AcqRel)
    }

    /// The number of modem restarts seen since the bridge started.
    pub fn generation(&self) -> u64 {
        self.generation.load(Ordering::Acquire)
    }

    /// Makes a subscriber that gets a notice for each restart from now on.
    pub fn subscribe(self: &Arc<Self>) -> RestartSubscriber {
        RestartSubscriber {
            watch: Arc::clone(self),
            seen: self.generation(),
        }
    }

    /// A copy of the state for the health report.
    pub fn status(&self) -> ModemStatus {
        let core = self.core();
        ModemStatus {
            entry: core.entry().to_owned(),
            name: core.name().to_owned(),
            state: core.state(),
            last_change_ns: core.last_change_ns(),
            counters: core.counters(),
        }
    }

    /// Takes the "modem restarted" flag for the health report. True once after one or more
    /// restarts, then false until the next restart.
    pub fn take_restart_flag(&self) -> bool {
        self.core().take_restart_flag()
    }

    /// Sets the processor name from the profile. `None` or an empty name means no hint: the
    /// watcher then looks for a name that contains `mss`. The next transport open uses it.
    ///
    /// # Errors
    /// See [`HintError`]. The old hint stays.
    pub fn set_name_hint(&self, hint: Option<&str>) -> Result<(), HintError> {
        let clean = match hint.map(str::trim) {
            None | Some("") => None,
            Some(text) if text.len() > MAX_HINT_LEN => return Err(HintError::TooLong),
            Some(text) if !text.bytes().all(|b| b.is_ascii_graphic()) => {
                return Err(HintError::BadText);
            }
            Some(text) => Some(text.to_owned()),
        };
        *self.hint.lock().unwrap_or_else(PoisonError::into_inner) = clean;
        Ok(())
    }

    /// The processor name hint from the profile, if any.
    pub fn name_hint(&self) -> Option<String> {
        self.hint
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }
}

/// Gets one notice per restart (or per group of restarts between two polls).
#[derive(Debug, Clone)]
pub struct RestartSubscriber {
    watch: Arc<ModemWatch>,
    seen: u64,
}

impl RestartSubscriber {
    /// Returns a notice when the modem restarted since the previous call (or since the
    /// subscriber was made), and `None` otherwise.
    pub fn poll(&mut self) -> Option<RestartNotice> {
        let now = self.watch.generation();
        if now == self.seen {
            return None;
        }
        let restarts = now.wrapping_sub(self.seen);
        self.seen = now;
        Some(RestartNotice { restarts })
    }

    /// True when a notice is waiting. It does not take the notice.
    pub fn is_pending(&self) -> bool {
        self.watch.generation() != self.seen
    }

    /// The watcher state that this subscriber follows.
    pub fn watch(&self) -> &Arc<ModemWatch> {
        &self.watch
    }
}
