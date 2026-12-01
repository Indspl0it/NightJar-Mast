//! A persistent lookup on its own thread. It tracks servers that appear and leave.
//!
//! The name service keeps a lookup open while its socket lives. It first sends every matching
//! server and the end reply, then a `NEW_SERVER` or `DEL_SERVER` each time a server appears or
//! leaves. When the modem restarts, the name service sends `DEL_SERVER` for each modem server,
//! and later `NEW_SERVER` with the new ports. A `BYE` from a node removes every server of that
//! node. The watcher applies each packet to its map and sends one event to each subscriber.
//!
//! The watcher does not trust that it saw every change. It compares the map with a fresh list
//! and sends the differences as events:
//! - after it opens a new lookup socket (the first list on that socket is the fresh list),
//! - after it dropped a datagram that was too long or too short (it can be a lost change),
//! - when the owner asks ([`Watcher::request_resync`], for example after a modem restart).
//!
//! A re-sync is a one-shot lookup on a second socket. There is no re-sync timer: the lookup
//! socket sends every change, and the re-sync only covers a change that the watcher may have
//! lost. The thread blocks on the socket with no time limit. [`Watcher::stop`] and
//! [`Watcher::request_resync`] wake it through the socket waker. A flood of bad datagrams gives
//! one re-sync per burst: the re-sync runs when the socket queue is empty. There is no time gap.
//!
//! When a lookup socket with a complete list is reset (for example by a network reset), the reset
//! is itself an event: the watcher opens one new socket at once and starts a new lookup. When that
//! open or lookup fails, the next one waits for the phone to report a change
//! ([`Watcher::notify_retry`], for example a kernel uevent of the modem subsystem). There is no
//! timer, no backoff and no retry loop. Until that new list is complete, [`Watcher::is_synced`] is false and
//! [`Watcher::find`] returns `None`, so no caller uses a port from before the reset. When the
//! watcher cannot open a socket or send the lookup, it removes every server.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, SyncSender, TrySendError, sync_channel};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use log::warn;
use nj_core::{BridgeError, ChangeHub, MAX_FRAME_LEN, Wait};

use crate::control::{ControlPacket, QRTR_PORT_CTRL};
use crate::lookup::{
    Applied, DEFAULT_LOOKUP_TIMEOUT, DropCounts, accept_control, apply_server, bump, lookup,
};
use crate::map::{InsertOutcome, MAX_SERVERS, QrtrAddr, Server, ServiceMap};
use crate::socket::{SocketFactory, Waker};

/// The number of events that one subscriber can hold. A subscriber whose queue is full is
/// disconnected and counted in [`DropCounts::subscribers_dropped`].
pub const SUBSCRIBER_QUEUE_LEN: usize = 4096;

// A new subscriber gets one event per server plus `Synced`. That snapshot must always fit.
const _: () = assert!(SUBSCRIBER_QUEUE_LEN.saturating_sub(MAX_SERVERS) > 1);

/// One change that the watcher sends to subscribers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum ServiceEvent {
    /// A server is present.
    Added(Server),
    /// A server is gone. Do not use its port again.
    Removed(Server),
    /// The list of servers on a new lookup socket is complete and the map agrees with it.
    Synced,
}

#[derive(Debug, Default)]
struct State {
    map: ServiceMap,
    synced: bool,
    /// The first list on the current lookup socket, while it is still arriving.
    staging: Option<ServiceMap>,
    subscribers: Vec<SyncSender<ServiceEvent>>,
    drops: DropCounts,
    opens: u64,
}

impl State {
    fn broadcast(&mut self, event: ServiceEvent) {
        let dropped = &mut self.drops.subscribers_dropped;
        self.subscribers.retain(|tx| match tx.try_send(event) {
            Ok(()) => true,
            Err(TrySendError::Full(_)) => {
                warn!("qrtr watcher: a subscriber is too slow, it is disconnected");
                bump(dropped);
                false
            }
            // A receiver that the caller dropped is removed and not counted.
            Err(TrySendError::Disconnected(_)) => false,
        });
    }

    /// Removes every server and tells the subscribers.
    fn lose_all(&mut self) {
        self.synced = false;
        self.staging = None;
        for server in self.map.clear() {
            self.broadcast(ServiceEvent::Removed(server));
        }
    }

    /// Makes the map equal to `fresh` and sends one event per difference: first the removals,
    /// then the additions and replacements.
    fn apply_fresh(&mut self, fresh: &ServiceMap) {
        let gone: Vec<Server> = self
            .map
            .servers()
            .iter()
            .filter(|s| !fresh.servers().iter().any(|f| f.addr() == s.addr()))
            .copied()
            .collect();
        for server in gone {
            if self.map.remove(server.addr()).is_some() {
                self.broadcast(ServiceEvent::Removed(server));
            }
        }
        for server in fresh.servers() {
            match self.map.insert(*server) {
                InsertOutcome::Added => self.broadcast(ServiceEvent::Added(*server)),
                InsertOutcome::Replaced(old) => {
                    self.broadcast(ServiceEvent::Removed(old));
                    self.broadcast(ServiceEvent::Added(*server));
                }
                InsertOutcome::Unchanged => {}
                InsertOutcome::Full => bump(&mut self.drops.overflow),
            }
        }
    }

    /// Removes every server of `node`, from the staging list too.
    fn remove_node(&mut self, node: u32) {
        if let Some(staging) = self.staging.as_mut() {
            let _gone = staging.remove_node(node);
        }
        for server in self.map.remove_node(node) {
            self.broadcast(ServiceEvent::Removed(server));
        }
    }

    fn handle(&mut self, packet: &ControlPacket, from_node: Option<u32>) {
        if *packet == ControlPacket::Bye {
            if let Some(node) = from_node {
                self.remove_node(node);
            }
            return;
        }
        if let Some(mut staging) = self.staging.take() {
            let mut drops = self.drops;
            let applied = apply_server(&mut staging, packet, &mut drops);
            self.drops = drops;
            if applied == Applied::End {
                self.apply_fresh(&staging);
                self.synced = true;
                self.broadcast(ServiceEvent::Synced);
            } else {
                self.staging = Some(staging);
            }
            return;
        }
        let mut drops = self.drops;
        let applied = apply_server(&mut self.map, packet, &mut drops);
        self.drops = drops;
        match applied {
            // The name service sends the end reply once per lookup. A later one changes nothing.
            Applied::End | Applied::Nothing => {}
            Applied::Added(server) => self.broadcast(ServiceEvent::Added(server)),
            Applied::Replaced { old, new } => {
                self.broadcast(ServiceEvent::Removed(old));
                self.broadcast(ServiceEvent::Added(new));
            }
            Applied::Removed(server) => self.broadcast(ServiceEvent::Removed(server)),
        }
    }
}

#[derive(Default)]
struct Shared {
    state: Mutex<State>,
    stop: AtomicBool,
    /// The watcher thread blocks here after a socket failure. A change of the phone, the stop
    /// request or the close of this hub ends the wait.
    retry: Arc<ChangeHub>,
    /// Makes the blocked receive of the current lookup socket return. `None` between sockets and
    /// for a socket that cannot be woken.
    waker: Mutex<Option<Waker>>,
    /// Set by [`Watcher::request_resync`]; the thread clears it when it re-syncs.
    resync_requested: AtomicBool,
}

impl std::fmt::Debug for Shared {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Shared")
            .field("state", &self.state)
            .field("stop", &self.stop)
            .field("retry", &self.retry)
            .field("resync_requested", &self.resync_requested)
            .finish_non_exhaustive()
    }
}

impl Shared {
    fn lock(&self) -> MutexGuard<'_, State> {
        // The state stays valid after a panic in another holder, so a poisoned lock is used.
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn stopped(&self) -> bool {
        self.stop.load(Ordering::Acquire)
    }

    fn wake(&self) {
        let waker = self
            .waker
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone();
        if let Some(waker) = waker {
            waker();
        }
    }
}

/// A cloneable handle that asks a [`Watcher`] for a re-sync from any thread.
#[derive(Debug, Clone)]
pub struct ResyncHandle {
    shared: Arc<Shared>,
}

impl ResyncHandle {
    /// Asks for a re-sync now. It has no effect before the first list is complete.
    pub fn request(&self) {
        self.shared.resync_requested.store(true, Ordering::Release);
        self.shared.wake();
    }
}

/// A persistent lookup for one service (0 = every service) on a background thread.
///
/// Dropping the watcher stops the thread and disconnects every subscriber. A stop can wait for
/// one running re-sync lookup, at most [`DEFAULT_LOOKUP_TIMEOUT`].
#[derive(Debug)]
pub struct Watcher {
    shared: Arc<Shared>,
    thread: Option<JoinHandle<()>>,
}

impl Watcher {
    /// Starts the watcher thread. It opens sockets with `factory`.
    ///
    /// # Errors
    /// [`BridgeError::Io`] when the thread cannot start.
    pub fn start(service: u32, factory: SocketFactory) -> Result<Self, BridgeError> {
        Self::start_with_retry_hub(service, factory, Arc::new(ChangeHub::new()))
    }

    /// Starts the watcher thread with a hub that ends its wait after a socket failure. The owner
    /// notifies the hub when the phone changes in a way that can make a new socket work, and
    /// closes it at the shutdown, which ends the thread.
    ///
    /// # Errors
    /// [`BridgeError::Io`] when the thread cannot start.
    pub fn start_with_retry_hub(
        service: u32,
        factory: SocketFactory,
        retry: Arc<ChangeHub>,
    ) -> Result<Self, BridgeError> {
        let shared = Arc::new(Shared {
            state: Mutex::default(),
            stop: AtomicBool::new(false),
            retry,
            waker: Mutex::new(None),
            resync_requested: AtomicBool::new(false),
        });
        let worker = Arc::clone(&shared);
        let thread = thread::Builder::new()
            .name("qrtr-watch".to_owned())
            .spawn(move || run(service, &factory, &worker))
            .map_err(|e| BridgeError::io("qrtr watcher start", e))?;
        Ok(Self {
            shared,
            thread: Some(thread),
        })
    }

    /// Tells the watcher that the phone changed, so that a watcher that waits after a socket
    /// failure opens a new socket now. It has no effect while the lookup socket works.
    pub fn notify_retry(&self) {
        self.shared.retry.notify();
    }

    /// Asks for a re-sync now, for example after a modem restart. See [`ResyncHandle`].
    pub fn request_resync(&self) {
        self.resync_handle().request();
    }

    /// A handle that asks for a re-sync from another thread.
    pub fn resync_handle(&self) -> ResyncHandle {
        ResyncHandle {
            shared: Arc::clone(&self.shared),
        }
    }

    /// Subscribes to changes.
    ///
    /// The receiver first gets an `Added` event for each server in the map now, then `Synced`
    /// when the map is synced, then each later change. When the receiver reports
    /// `Disconnected`, the watcher stopped, or the receiver fell more than
    /// [`SUBSCRIBER_QUEUE_LEN`] events behind. In the second case, subscribe again to get a new
    /// snapshot.
    pub fn subscribe(&self) -> Receiver<ServiceEvent> {
        let (tx, rx) = sync_channel(SUBSCRIBER_QUEUE_LEN);
        if self.shared.stopped() {
            return rx;
        }
        let mut state = self.shared.lock();
        let snapshot = state
            .map
            .servers()
            .iter()
            .map(|s| ServiceEvent::Added(*s))
            .chain(state.synced.then_some(ServiceEvent::Synced));
        let mut complete = true;
        for event in snapshot {
            if tx.try_send(event).is_err() {
                complete = false;
                break;
            }
        }
        if complete {
            state.subscribers.push(tx);
        }
        rx
    }

    /// A copy of the map now. While [`Watcher::is_synced`] is false it can hold servers from
    /// before a reset.
    pub fn snapshot(&self) -> ServiceMap {
        self.shared.lock().map.clone()
    }

    /// The first present server with this service and version. `None` while the map is not
    /// synced.
    pub fn find(&self, service: u32, version: u32) -> Option<Server> {
        let state = self.shared.lock();
        if !state.synced {
            return None;
        }
        state.map.find(service, version)
    }

    /// The first present server with this service and version on one node. `None` while the
    /// map is not synced.
    pub fn find_on_node(&self, service: u32, version: u32, node: u32) -> Option<Server> {
        let state = self.shared.lock();
        if !state.synced {
            return None;
        }
        state.map.find_on_node(service, version, node)
    }

    /// True after the list on the current lookup socket is complete, until the next reset.
    pub fn is_synced(&self) -> bool {
        self.shared.lock().synced
    }

    /// The datagrams, servers and subscribers that the watcher dropped.
    pub fn drops(&self) -> DropCounts {
        self.shared.lock().drops
    }

    /// The number of persistent lookup sockets that the watcher opened. More than 1 means it
    /// recovered from a reset. Re-sync sockets are not counted.
    pub fn opens(&self) -> u64 {
        self.shared.lock().opens
    }

    /// Stops the thread, waits for it, clears the map and disconnects every subscriber.
    /// Calling it again does nothing.
    pub fn stop(&mut self) {
        self.shared.stop.store(true, Ordering::Release);
        // Wakes the thread if it waits after a socket failure, and if it blocks in a receive.
        self.shared.retry.notify();
        self.shared.wake();
        if let Some(handle) = self.thread.take()
            && handle.join().is_err()
        {
            warn!("qrtr watcher: the thread ended with a panic");
        }
        let mut state = self.shared.lock();
        state.synced = false;
        state.staging = None;
        let _gone = state.map.clear();
        state.subscribers.clear();
    }
}

impl Drop for Watcher {
    fn drop(&mut self) {
        self.stop();
    }
}

/// Why a lookup socket ended.
enum SessionError {
    /// The socket did not open, or the lookup was not sent. The map is unknown.
    BeforeLookup(BridgeError),
    /// The socket failed after the lookup was sent. The next socket re-syncs the map.
    AfterLookup(BridgeError),
}

fn run(service: u32, factory: &SocketFactory, shared: &Shared) {
    let mut buf = vec![0_u8; MAX_FRAME_LEN];
    while !shared.stopped() {
        // Read before the attempt: a change that comes during it ends the next wait at once.
        let seen = shared.retry.epoch();
        let result = session(service, factory, shared, &mut buf);
        *shared.waker.lock().unwrap_or_else(PoisonError::into_inner) = None;
        // A socket that was reset after its list was complete is an event: the modem side may
        // have changed, and no device event need follow. One new socket opens at once for it.
        let mut reopen = false;
        match result {
            Ok(()) => {}
            Err(SessionError::BeforeLookup(e)) => {
                warn!("qrtr watcher: cannot start the lookup, all servers removed: {e}");
                shared.lock().lose_all();
            }
            Err(SessionError::AfterLookup(e)) => {
                let mut state = shared.lock();
                reopen = state.synced;
                state.synced = false;
                state.staging = None;
                if reopen {
                    warn!("qrtr watcher: lookup socket was reset, opening a new one: {e}");
                } else {
                    warn!(
                        "qrtr watcher: lookup socket failed again, the next change opens a new one: {e}"
                    );
                }
            }
        }
        if shared.stopped() {
            break;
        }
        // A reopen that fails before its list is complete does not reopen again. No timer and no
        // retry loop: the next socket opens when the phone reports a change.
        if reopen {
            continue;
        }
        if shared.retry.wait_after(seen, None) == Wait::Closed {
            break;
        }
    }
}

/// Runs a one-shot lookup on a second socket and applies the differences to the map.
fn resync(service: u32, factory: &SocketFactory, shared: &Shared) {
    let fresh =
        factory().and_then(|mut sock| lookup(sock.as_mut(), service, DEFAULT_LOOKUP_TIMEOUT));
    match fresh {
        Ok(result) => {
            let mut state = shared.lock();
            // A reset during the lookup makes the next lookup socket re-sync instead.
            if state.synced {
                state.apply_fresh(&result.map);
            }
        }
        Err(e) => warn!("qrtr watcher: re-sync lookup failed, it tries again later: {e}"),
    }
}

/// Runs one lookup socket until it fails or a stop is requested.
fn session(
    service: u32,
    factory: &SocketFactory,
    shared: &Shared,
    buf: &mut [u8],
) -> Result<(), SessionError> {
    let mut sock = factory().map_err(SessionError::BeforeLookup)?;
    *shared.waker.lock().unwrap_or_else(PoisonError::into_inner) = sock.waker();
    {
        let mut state = shared.lock();
        state.opens = state.opens.saturating_add(1);
    }
    let ns = QrtrAddr::new(sock.local_addr().node, QRTR_PORT_CTRL);
    let request = ControlPacket::NewLookup {
        service,
        instance: 0,
    };
    sock.send_to(&request.encode(), ns)
        .map_err(SessionError::BeforeLookup)?;
    {
        let mut state = shared.lock();
        state.synced = false;
        state.staging = Some(ServiceMap::new());
    }

    // Set when a dropped datagram may have been a lost change. The re-sync runs when the burst
    // of datagrams that caused it is read (the socket queue is empty), so one burst gives one
    // lookup. There is no time gap.
    let mut resync_due = false;
    loop {
        if shared.stopped() {
            return Ok(());
        }
        if shared.resync_requested.load(Ordering::Acquire) && shared.lock().synced {
            shared.resync_requested.store(false, Ordering::Release);
            resync(service, factory, shared);
            resync_due = false;
        }
        // Block with no limit. After a dropped datagram the read has a zero limit: it takes what
        // waits in the queue and ends the burst with a timeout.
        let limit = resync_due.then_some(Duration::ZERO);
        let received = match sock.recv_until(buf, limit) {
            Ok(r) => r,
            Err(BridgeError::Timeout { .. }) => {
                if resync_due {
                    resync_due = false;
                    // While the lookup list is not complete, that lookup covers the lost change.
                    if shared.lock().synced {
                        resync(service, factory, shared);
                    }
                }
                continue;
            }
            Err(e) => return Err(SessionError::AfterLookup(e)),
        };
        let mut state = shared.lock();
        let before = state.drops;
        let mut drops = before;
        let packet = accept_control(buf, &received, &mut drops);
        state.drops = drops;
        if drops.oversized != before.oversized || drops.short != before.short {
            // The dropped datagram can be a lost change. Compare with a fresh list soon.
            resync_due = true;
        }
        if let Some(packet) = packet {
            state.handle(&packet, received.from.map(|a| a.node));
        }
    }
}
