//! The device event watcher: one thread that blocks on the kernel uevent socket and tells the
//! rest of the bridge that a device changed.
//!
//! Nothing in the bridge polls or retries on a timer. A reader that cannot open its transport
//! waits for this watcher. A transport that watches a remote processor waits for it before it
//! reads again. The watcher sleeps in `poll(2)` and wakes only for a kernel
//! uevent or for the shutdown. It reads no uevent field beyond the action, the device path and
//! the subsystem name, and it keeps none of them.
//!
//! If the uevent socket cannot open (no permission, or the kernel has none), the watcher does not
//! start and the bridge keeps running. A reader that waits for a device then wakes on the other
//! events: a request from the app, a QRTR service that appears, or the shutdown.

use std::io::Write;
use std::os::fd::AsRawFd;
use std::os::unix::net::UnixStream;
use std::sync::{Arc, Mutex, OnceLock, PoisonError};
use std::thread::{self, JoinHandle};

use log::{debug, info, warn};
use nj_core::{ChangeHub, IdleWait, Wait};
use nj_qrtr::uevent::{MAX_UEVENT_LEN, Uevent, UeventRead, UeventSocket, wait_readable};
use nj_remoteproc::ModemWatch;

use crate::runtime::ShutdownHandle;

static SERVICE_HUB: OnceLock<Arc<ChangeHub>> = OnceLock::new();

/// The process-wide hub for modem services: notified when a QRTR service appears or leaves and
/// at a modem subsystem uevent. A component that waits for a modem service blocks on it.
pub fn service_hub() -> Arc<ChangeHub> {
    Arc::clone(SERVICE_HUB.get_or_init(|| Arc::new(ChangeHub::new())))
}

static DAEMON_SHUTDOWN: Mutex<Option<ShutdownHandle>> = Mutex::new(None);

/// Closes `hub` at the shutdown of the running daemon, and only then: unlike a change listener,
/// the hub gets no notice at a device change. With no daemon (a unit test) nothing closes it.
pub fn close_at_shutdown(hub: Arc<ChangeHub>) {
    at_shutdown(Box::new(move || hub.close()));
}

/// A place for the wake of the socket that a reader blocks on. The reader sets it at each open;
/// the shutdown calls it, so a read that has no time limit ends.
pub struct WakeSlot {
    wake: Mutex<Option<nj_core::WakeFn>>,
    armed: std::sync::Once,
}

impl WakeSlot {
    /// An empty slot.
    pub const fn new() -> Self {
        Self {
            wake: Mutex::new(None),
            armed: std::sync::Once::new(),
        }
    }

    /// Sets the wake of the socket that is open now.
    pub fn set(&self, wake: Option<nj_core::WakeFn>) {
        *self.wake.lock().unwrap_or_else(PoisonError::into_inner) = wake;
    }

    /// Calls the wake, when one is set.
    pub fn fire(&self) {
        let wake = self
            .wake
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone();
        if let Some(wake) = wake {
            wake();
        }
    }

    /// Makes the shutdown of the running daemon call [`WakeSlot::fire`]. Call it once per slot;
    /// a second call does nothing. With no daemon (a unit test) nothing is registered.
    pub fn arm(&'static self) {
        self.armed.call_once(|| {
            at_shutdown(Box::new(move || self.fire()));
        });
    }
}

/// Runs `hook` at the shutdown of the running daemon. The hook must not block. With no daemon (a
/// unit test) nothing runs.
pub fn at_shutdown(hook: Box<dyn Fn() + Send + Sync>) {
    let handle = DAEMON_SHUTDOWN
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .clone();
    if let Some(handle) = handle {
        handle.add_stop_hook(hook);
    }
}

/// Wakes the readers that wait for a change (a failed open waits on it). No daemon: nothing.
pub fn notify_daemon_change() {
    let handle = DAEMON_SHUTDOWN
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .clone();
    if let Some(handle) = handle {
        handle.notify_change();
    }
}

static MDLOG_HUB: OnceLock<Arc<ChangeHub>> = OnceLock::new();

/// The process-wide hub that the mdlog transport blocks on. The shutdown closes it. The transport
/// factory runs again after each lost logger, so the hub is made once.
pub fn mdlog_hub() -> Arc<ChangeHub> {
    Arc::clone(MDLOG_HUB.get_or_init(|| Arc::new(ChangeHub::new())))
}

/// The hub of the running daemon. The shutdown closes it. `None` until a daemon starts.
static LIFECYCLE: Mutex<Option<Arc<ChangeHub>>> = Mutex::new(None);

/// Makes the lifecycle hub of a new daemon and registers it with `shutdown`, which closes it at
/// the shutdown. Call it once at the start of the daemon, before any transport is made.
pub fn begin_lifecycle(shutdown: &ShutdownHandle) {
    let hub = Arc::new(ChangeHub::new());
    shutdown.add_change_listener(Arc::clone(&hub));
    // The shutdown closes the scan hub, which ends the wait of the audit reader. Close only: a
    // change notice for every "add" or reconnect event would run a full /proc socket scan for
    // each one. A scan runs when the app subscribes and when a modem event comes.
    shutdown.add_stop_hook(Box::new(|| nj_sockaudit::scan_hub().close()));
    shutdown.add_change_listener(mdlog_hub());
    // The shutdown closes the service hub, which ends the waits for a modem service.
    shutdown.add_change_listener(service_hub());
    // The remoteproc watcher blocks in `poll` on descriptors, so a hub cannot end its wait: the
    // hook writes to its wake pipe and marks it closed.
    shutdown.add_stop_hook(Box::new(|| nj_remoteproc::ModemWatch::global().close()));
    *LIFECYCLE.lock().unwrap_or_else(PoisonError::into_inner) = Some(hub);
    *DAEMON_SHUTDOWN
        .lock()
        .unwrap_or_else(PoisonError::into_inner) = Some(shutdown.clone());
}

/// The wait for a transport that has nothing to read. It blocks until the shutdown closes the
/// lifecycle hub, then returns. With no daemon (a unit test) it returns at once, so that a
/// reader loop in a test cannot hang.
pub fn idle_until_shutdown() -> IdleWait {
    let hub = LIFECYCLE
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .clone();
    Arc::new(move || {
        let Some(hub) = &hub else {
            return;
        };
        let mut seen = hub.epoch();
        while let Wait::Changed(epoch) = hub.wait_after(seen, None) {
            seen = epoch;
        }
    })
}

/// What a modem event calls to ask for a QRTR re-sync. The QRTR wiring sets it.
type ResyncFn = Arc<dyn Fn() + Send + Sync>;

static RESYNC: Mutex<Option<ResyncFn>> = Mutex::new(None);

/// Sets the function that a modem event calls to re-sync the QRTR server map. A second call
/// replaces the first.
pub fn set_resync(resync: ResyncFn) {
    *RESYNC.lock().unwrap_or_else(PoisonError::into_inner) = Some(resync);
}

fn request_resync() {
    let resync = RESYNC
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .clone();
    if let Some(resync) = resync {
        resync();
    }
}

/// The thread name of the watcher.
pub const WATCHER_THREAD: &str = "nj-uevent";

/// The actions that mean a device is there now or may be there now. A reader that could not open
/// its transport tries again after one of them, for any subsystem.
const ARRIVAL_ACTIONS: &[&str] = &["add", "bind", "online", "move"];

/// The subsystems whose every action (a state change, a removal) can mean that a modem interface
/// is back, so that a reader that is waiting tries again.
const MODEM_SUBSYSTEMS: &[&str] = &["remoteproc", "rpmsg", "glink", "subsys", "qcom_smd"];

/// The subsystems that ask the modem state watcher to read: the remote processors and the device
/// coredump class.
const WATCHER_SUBSYSTEMS: &[&str] = &["remoteproc", "devcoredump", "subsys"];

/// Who a uevent concerns.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Route {
    /// A reader that waits to reopen a transport tries again.
    pub reconnect: bool,
    /// The modem remote processor watcher reads its state again.
    pub modem: bool,
}

/// Decides who a uevent concerns.
pub fn route(event: &Uevent) -> Route {
    let subsystem = event.subsystem.as_deref().unwrap_or("");
    Route {
        reconnect: ARRIVAL_ACTIONS.contains(&event.action.as_str())
            || MODEM_SUBSYSTEMS.contains(&subsystem),
        modem: WATCHER_SUBSYSTEMS.contains(&subsystem),
    }
}

/// The running watcher. Call [`UeventWatch::stop`] at the shutdown.
#[derive(Debug)]
pub struct UeventWatch {
    wake: UnixStream,
    handle: JoinHandle<()>,
}

impl UeventWatch {
    /// Opens the uevent socket and starts the watcher thread. Returns `None` and logs when the
    /// socket cannot open or the thread cannot start.
    ///
    /// The shutdown handle is notified for every uevent that can mean a transport can open now.
    pub fn start(shutdown: &ShutdownHandle) -> Option<Self> {
        let socket = match UeventSocket::open() {
            Ok(socket) => socket,
            Err(err) => {
                warn!(
                    "no device event socket: {err}; a transport that cannot open waits for another event"
                );
                return None;
            }
        };
        let (wake, wake_rx) = match UnixStream::pair() {
            Ok(pair) => pair,
            Err(err) => {
                warn!("device event watcher did not start: {err}");
                return None;
            }
        };
        let shutdown = shutdown.clone();
        let spawned = thread::Builder::new()
            .name(WATCHER_THREAD.to_owned())
            .spawn(move || watch_loop(&socket, &wake_rx, &shutdown));
        match spawned {
            Ok(handle) => {
                info!("device event watcher runs");
                Some(Self { wake, handle })
            }
            Err(err) => {
                warn!("device event watcher did not start: {err}");
                None
            }
        }
    }

    /// Wakes the watcher so that it ends, and returns its handle for the join.
    pub fn stop(self) -> JoinHandle<()> {
        // One byte makes the read end readable. A full or closed pipe means the watcher is
        // already waking or gone, so the error needs no handling.
        let mut wake = &self.wake;
        let _ = wake.write(&[1]);
        self.handle
    }
}

fn notify(route: Route, shutdown: &ShutdownHandle) {
    if route.reconnect {
        shutdown.notify_change();
    }
    if route.modem {
        ModemWatch::global().request_read();
        service_hub().notify();
        // The modem may have restarted: compare the server map with a fresh list.
        request_resync();
        // A modem restart can change which process holds a modem channel.
        nj_sockaudit::scan_hub().notify();
    }
}

/// Wakes every kind of waiter, as for an event that concerns all of them.
fn notify_everyone(shutdown: &ShutdownHandle) {
    notify(
        Route {
            reconnect: true,
            modem: true,
        },
        shutdown,
    );
}

/// The body of the watcher thread. It reads every queued datagram after each wake.
fn watch_loop(socket: &UeventSocket, wake_rx: &UnixStream, shutdown: &ShutdownHandle) {
    let mut buf = vec![0u8; MAX_UEVENT_LEN];
    let fds = [socket.raw_fd(), wake_rx.as_raw_fd()];
    loop {
        let ready = match wait_readable(&fds, None) {
            Ok(ready) => ready,
            Err(err) => {
                // An interrupted wait is retried inside `wait_readable`. Any other error ends the
                // watcher: wake the waiters one last time, so that none of them waits for a
                // watcher that is gone while a device has already changed.
                warn!("device event wait failed: {err}; the watcher stops");
                notify_everyone(shutdown);
                break;
            }
        };
        if ready.get(1).copied().unwrap_or(true) {
            break;
        }
        if !ready.first().copied().unwrap_or(false) {
            continue;
        }
        loop {
            match socket.read(&mut buf) {
                Ok(UeventRead::Empty) => break,
                Ok(UeventRead::Ignored) => {}
                Ok(UeventRead::Event(event)) => {
                    let route = route(&event);
                    debug!("device event {} {:?}", event.action, event.subsystem);
                    notify(route, shutdown);
                }
                Ok(UeventRead::Lost) => {
                    // Events were lost, so any device may have changed.
                    notify_everyone(shutdown);
                }
                Err(err) => {
                    warn!("device event read failed: {err}; the watcher stops");
                    // Wake the waiters one last time so that none of them waits for a watcher
                    // that is gone while a device has already changed.
                    notify_everyone(shutdown);
                    return;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn event(action: &str, subsystem: Option<&str>) -> Uevent {
        Uevent {
            action: action.to_owned(),
            devpath: "/devices/x".to_owned(),
            subsystem: subsystem.map(str::to_owned),
        }
    }

    #[test]
    fn an_arriving_device_wakes_a_waiting_reader() {
        let route = route(&event("add", Some("misc")));
        assert!(route.reconnect);
        assert!(!route.modem);
    }

    #[test]
    fn a_battery_or_usb_change_wakes_nobody() {
        for subsystem in ["power_supply", "usb", "typec", "backlight"] {
            assert_eq!(
                route(&event("change", Some(subsystem))),
                Route {
                    reconnect: false,
                    modem: false
                },
                "{subsystem}"
            );
        }
    }

    #[test]
    fn a_modem_subsystem_change_wakes_both() {
        let route = route(&event("change", Some("remoteproc")));
        assert!(route.reconnect);
        assert!(route.modem);
    }

    #[test]
    fn a_stop_wakes_the_watcher_and_it_ends() {
        let (wake, wake_rx) = UnixStream::pair().unwrap();
        let socket = match UeventSocket::open() {
            Ok(socket) => socket,
            // The build host may refuse the socket. The route tests above still hold.
            Err(_) => return,
        };
        let shutdown = ShutdownHandle::new();
        let handle = {
            let shutdown = shutdown.clone();
            thread::spawn(move || watch_loop(&socket, &wake_rx, &shutdown))
        };
        let watch = UeventWatch { wake, handle };
        let handle = watch.stop();
        handle.join().unwrap();
    }
}
