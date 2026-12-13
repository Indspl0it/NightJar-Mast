//! The Unix socket server: accept, authenticate, run one session, drain at shutdown.
//!
//! # Threads
//!
//! * The accept thread accepts connections, authenticates each one before any read, and starts
//!   the session of an accepted peer. Only one session runs at a time. A second authenticated
//!   connection gets `HelloReject` with `REASON_BUSY` and is closed.
//! * Each session has four threads. The reader thread cuts the socket bytes into frames. The
//!   worker thread runs the requests on the [`RequestHandler`]. The session thread applies the
//!   protocol rules, reads events from the ring and makes the batches, heartbeats and health.
//!   The writer thread is the only writer to the socket (see [Back-pressure](#back-pressure)). When the connection closes, the session counts as ended for
//!   new connections at once, while its worker may still finish a request. The worker of the
//!   next session starts its handler calls only after that worker ended.
//!   When the handler gives a [`crate::Restorer`], a fourth thread runs `RestoreAll`, so a restore
//!   never waits behind a long request on the worker thread. Without a restorer, the worker
//!   runs the restore between two requests. A write, a firewall or system request, a module
//!   request and a mask or journal command hold the one journal lock ([`crate::lock_journal`])
//!   while they run, and so does every restore: a restore and a journal write never overlap.
//! * The bridge writer thread calls [`IpcServer::publish`]. It only appends to the ring, so a
//!   slow app never slows it down.
//!
//! All queues between the threads are bounded ([`crate::limits`]).
//!
//! # Back-pressure
//!
//! An app that reads slowly for a moment (an event burst, a dozing phone) never ends the link and
//! never holds up the session thread:
//!
//! * The session thread gives frames to the writer thread on two lanes. The control lane carries
//!   the replies and the protocol frames, bounded by [`CONTROL_QUEUE_LEN`]; nothing on it is ever
//!   dropped. The stream lane carries event, research and health frames and holds one frame.
//! * The writer thread takes a control frame first whenever one waits, so a reply never waits
//!   behind stream frames that are not written yet. Each lane keeps its own order.
//! * The session thread makes a stream frame only when the stream lane is free. Otherwise the
//!   events wait in the ring, and the writer wakes the session thread when it takes the frame
//!   from the lane: an event, never a timer. When the ring is full, it drops its oldest events and
//!   counts them in the dropped total of `Health` and in the next batch. A reply is never dropped.
//! * The writer blocks in the write until the socket can take bytes. The connection ends only on
//!   a real socket error or when a write makes no progress for [`WRITE_TIMEOUT`].
//!
//! # Shutdown
//!
//! [`IpcServer::shutdown`] stops the accept thread, lets the session send every event that is
//! in the ring, then `Goodbye`, and waits for the threads up to the drain time limit. Then it
//! writes the ring to storage. A thread that does not stop in time is left behind and counted
//! in the [`DrainReport`].

use std::io::{ErrorKind, Read, Write};
use std::os::unix::net::{SocketAddr, UnixListener, UnixStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crossbeam_channel::{Receiver, Sender, TryRecvError, TrySendError, bounded};
use nj_proto::v1::{
    ExtStatus, Frame, Health, HelloReject, ModemRestartRecord, NormalizedEvent, RawBatch,
    RestoreAll, RingEvents, RingReplay, StreamKind, command_result, frame, hello_ack, hello_reject,
    write_result,
};
use nj_ringbuf::ring::Ring;

use crate::auth::{Authenticate, AuthenticatedPeer};
use crate::batch::Batcher;
use crate::chunks::split_result;
use crate::events::{AppendError, ClearOutcome, EventLog, gap_event};
use crate::framing::{FrameDecoder, decode_body, encode_frame};
use crate::handler::{RequestHandler, Restorer, lock_journal};
use crate::limits::{
    BATCH_BYTE_BUDGET, BATCH_DELIMITER_RESERVE, BATCH_MAX_EVENTS, BUSY_WRITE_TIMEOUT,
    CAPABILITY_BRIDGE_RUNNING, CONTROL_QUEUE_LEN, DEFAULT_DRAIN_TIMEOUT, JOB_QUEUE_LEN,
    MAX_ENDING_SESSIONS, MAX_RING_READS_PER_POLL, READ_CHUNK_BYTES, READ_POLL, SESSION_QUEUE_LEN,
    SHA256_BYTES, WORKER_EXIT_WAIT, WRITE_TIMEOUT,
};
use crate::raw;
use crate::session::{
    EXT_RESULT_VERSION, Job, RingRange, Session, SessionParams, Step, StreamPlan, backup_answer,
    body, command_answer, ext_ack_answer, file_read_answer, firewall_answer, module_answer,
    offline_decode_answer, probe_answer, qmdl_answer, raw_read_answer, ring_events_answer,
    snapshot_status_answer, system_answer, write_refusal,
};

/// The most `RawBatch` frames of one research stream in one poll.
const MAX_RAW_BATCHES_PER_POLL: usize = 4;

/// What the session knows when it builds a `Health` message. The bridge puts these values on its
/// health board and answers with the other fields ([`ServerConfig::health_source`]).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HealthInput {
    /// The fill of the event ring, 0 to 100.
    pub ring_fill_pct: u32,
    /// Events dropped since the bridge started.
    pub dropped_total: u64,
    /// Events in the ring that this session has not sent yet.
    pub queue_depth: u32,
}

/// The default [`ServerConfig::health_source`]: the message has the session fields only.
fn no_health_source(_input: &HealthInput) -> Option<Health> {
    None
}

/// The default [`ServerConfig::modem_restarts`]: no record.
fn no_modem_restarts() -> Option<ModemRestartRecord> {
    None
}

/// The default [`ServerConfig::raw_streaming`]: research streams stay off.
fn research_off() -> bool {
    false
}

/// The default [`ServerConfig::raw_streaming_expires_in`]: no deadline.
fn no_expiry() -> Option<Duration> {
    None
}

/// The code that the server logs for each rejected peer.
pub const AUTH_REJECT: &str = "AUTH_REJECT";

/// Where the server listens.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ListenAddr {
    /// A name in the abstract Unix socket namespace. It needs no file and disappears with the
    /// bridge process. A second bridge cannot bind the same name.
    Abstract(String),
    /// A socket file. The path must not exist yet. The server never removes a file.
    Path(PathBuf),
}

/// Fixed settings of the server.
#[derive(Debug, Clone)]
pub struct ServerConfig {
    /// Where the server listens.
    pub listen: ListenAddr,
    /// The pinned certificate digest. `Configure.cert_pin` must equal it.
    pub cert_pin: [u8; SHA256_BYTES],
    /// Version text for `HelloAck`.
    pub bridge_version: String,
    /// Capability IDs for `HelloAck`.
    pub capabilities: Vec<String>,
    /// Returns the `CLOCK_BOOTTIME` time in nanoseconds, for the gap events.
    pub elapsed_ns: fn() -> i64,
    /// Time limit for the drain at shutdown.
    pub drain_timeout: Duration,
    /// True while research mode is on. The session sends the research streams
    /// (`STREAM_KIND_RAW_*`, `STREAM_KIND_QMI_INDICATIONS`) only then.
    pub raw_streaming: fn() -> bool,
    /// How long the current research mode push stays valid, while research mode is on. `None`
    /// when the push has no end (it holds until the connection ends) or research mode is off.
    /// The session sets one deadline from it, and reads [`ServerConfig::raw_streaming`] again at
    /// the deadline. A push or a reset wakes the session by itself
    /// ([`crate::raw::RawRing::notify_research_change`]), so nothing asks on a timer.
    pub raw_streaming_expires_in: fn() -> Option<Duration>,
    /// Gives the `Health` fields that the session does not own: transports, mask set, modem
    /// state, flood counters and unsupported requests. It runs when the session builds a `Health`
    /// message, so values like the DIAG silence are judged at that moment. It must not block.
    /// `None` gives a message with the session fields only. A change of the board wakes the
    /// session through [`Publisher::wake_health`].
    pub health_source: fn(&HealthInput) -> Option<Health>,
    /// Reads the persistent modem restart record for `HelloAck`. It runs once for each
    /// connection and must not block. `None` gives a `HelloAck` without a record.
    pub modem_restarts: fn() -> Option<ModemRestartRecord>,
}

impl ServerConfig {
    /// Settings with the default version text, capabilities and drain time limit.
    pub fn new(listen: ListenAddr, cert_pin: [u8; SHA256_BYTES], elapsed_ns: fn() -> i64) -> Self {
        Self {
            listen,
            cert_pin,
            bridge_version: env!("CARGO_PKG_VERSION").to_owned(),
            capabilities: vec![CAPABILITY_BRIDGE_RUNNING.to_owned()],
            elapsed_ns,
            drain_timeout: DEFAULT_DRAIN_TIMEOUT,
            raw_streaming: research_off,
            raw_streaming_expires_in: no_expiry,
            health_source: no_health_source,
            modem_restarts: no_modem_restarts,
        }
    }
}

/// What the shutdown found.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct DrainReport {
    /// True when a session was active at shutdown.
    pub session_was_active: bool,
    /// Threads that did not stop within the drain time limit.
    pub threads_left: usize,
    /// True when the final ring write to storage worked.
    pub ring_synced: bool,
}

/// State that the server threads share.
struct Shared {
    config: ServerConfig,
    events: Mutex<EventLog>,
    handler: Arc<Mutex<Box<dyn RequestHandler>>>,
    /// The restore without the handler, when the handler has one. Each session then runs its
    /// restores on a thread of their own.
    restorer: Option<Arc<dyn Restorer>>,
    authenticator: Box<dyn Authenticate>,
    stop: AtomicBool,
    /// Wakes the session thread when something is new: an event, dropped events, an
    /// authentication reject or the stop flag. One slot: a full slot means a wake is waiting.
    wake_tx: Sender<()>,
    wake_rx: Receiver<()>,
    /// Loop turns of the session thread. For tests and diagnostics: it shows that an idle
    /// session makes no turn.
    session_turns: AtomicU64,
    auth_rejects: AtomicU32,
    active: Mutex<Option<ActiveSession>>,
    /// Sessions whose connection closed while their threads still finish (the bounded wait for
    /// the worker). A new connection does not wait for them; the shutdown does. At most
    /// [`MAX_ENDING_SESSIONS`].
    ending: Mutex<Vec<ActiveSession>>,
    /// The worker end signal of the newest session. The worker of the next session waits for it
    /// before its first handler call, so the handler always sees `session_ended` of one
    /// connection before `session_started` of the next, and the requests of the two sessions
    /// never interleave.
    last_worker: Mutex<Option<Receiver<()>>>,
    started: Instant,
    next_session_id: AtomicU64,
    /// How the newest session ended (`hello_ack::SessionEnd`). A session sets it to "closed" when
    /// it starts; its writer sets it to "client stalled" before it closes a socket that took no
    /// byte for [`WRITE_TIMEOUT`]. The next session reads it for its `HelloAck`.
    last_end: AtomicI32,
    /// Ends the wait of the accept thread after an accept error such as "too many open files":
    /// notified when a session ends (its descriptors close), closed at the stop.
    accept_events: nj_core::ChangeHub,
}

/// The running session, as the accept thread and the shutdown see it.
struct ActiveSession {
    /// Disconnected when the connection closed: the reader is stopped, the socket is shut and
    /// the request queue is closed. From then on a new connection may start its session.
    open: Receiver<()>,
    /// Disconnected when the session thread ended, after its bounded wait for the worker.
    done: Receiver<()>,
    /// A second handle of the socket, to force the end of a session that does not stop. The
    /// session thread takes it out and closes it when the session ends, so no fd of an ended
    /// session stays open until the next connection.
    socket: Arc<Mutex<Option<UnixStream>>>,
}

impl Shared {
    /// Wakes the session thread. Never blocks.
    fn wake(&self) {
        let _ = self.wake_tx.try_send(());
    }
}

impl ActiveSession {
    /// True while the connection of the session is open.
    fn is_open(&self) -> bool {
        is_connected(&self.open)
    }

    /// True when the session thread ended.
    fn is_finished(&self) -> bool {
        !is_connected(&self.done)
    }
}

/// True while a sender of `signal` is alive.
fn is_connected(signal: &Receiver<()>) -> bool {
    matches!(
        signal.try_recv(),
        Err(crossbeam_channel::TryRecvError::Empty)
    )
}

/// A cloneable handle that publishes events to the ring of an [`IpcServer`].
#[derive(Clone)]
pub struct Publisher {
    shared: Arc<Shared>,
}

impl std::fmt::Debug for Publisher {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Publisher")
    }
}

impl Publisher {
    /// Wakes the session so that it builds a new `Health` message. The message goes out only when
    /// a value in it changed. Never blocks.
    pub fn wake_health(&self) {
        self.shared.wake();
    }

    /// True while an app connection is up. See [`IpcServer::has_session`].
    pub fn has_session(&self) -> bool {
        lock(&self.shared.active)
            .as_ref()
            .is_some_and(ActiveSession::is_open)
    }

    /// Writes one event to the ring. See [`IpcServer::publish`].
    ///
    /// # Errors
    ///
    /// [`AppendError`] when the event is not kept.
    pub fn publish(&self, event: &NormalizedEvent) -> Result<u64, AppendError> {
        self.shared.publish(event)
    }
}

impl Shared {
    fn publish(&self, event: &NormalizedEvent) -> Result<u64, AppendError> {
        let result = lock(&self.events).append(event);
        self.wake();
        result
    }
}

/// The IPC server.
pub struct IpcServer {
    shared: Arc<Shared>,
    accept: Option<(JoinHandle<()>, Receiver<()>)>,
}

impl std::fmt::Debug for IpcServer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("IpcServer")
            .field("listen", &self.shared.config.listen)
            .field("auth_rejects", &self.auth_rejects())
            .finish_non_exhaustive()
    }
}

impl IpcServer {
    /// Binds the socket and starts the accept thread.
    ///
    /// # Errors
    ///
    /// The I/O error of the bind or of the thread start.
    pub fn start(
        config: ServerConfig,
        ring: Ring,
        handler: Box<dyn RequestHandler>,
        authenticator: Box<dyn Authenticate>,
    ) -> std::io::Result<Self> {
        let listener = bind(&config.listen)?;
        let restorer = handler.restorer();
        // The accept thread blocks in accept: no wake-ups while no app connects. The shutdown ends
        // the wait with a connection of its own (see `wake_accept`).
        let (wake_tx, wake_rx) = bounded::<()>(1);
        let shared = Arc::new(Shared {
            config,
            events: Mutex::new(EventLog::new(ring)),
            handler: Arc::new(Mutex::new(handler)),
            restorer,
            authenticator,
            stop: AtomicBool::new(false),
            wake_tx,
            wake_rx,
            session_turns: AtomicU64::new(0),
            auth_rejects: AtomicU32::new(0),
            active: Mutex::new(None),
            ending: Mutex::new(Vec::new()),
            last_worker: Mutex::new(None),
            accept_events: nj_core::ChangeHub::new(),
            started: Instant::now(),
            next_session_id: AtomicU64::new(session_id_seed()),
            last_end: AtomicI32::new(hello_ack::SessionEnd::Unspecified as i32),
        });
        let (done_tx, done_rx) = bounded::<()>(1);
        let accept_shared = Arc::clone(&shared);
        let handle = thread::Builder::new()
            .name("nj-ipc-accept".to_owned())
            .spawn(move || {
                accept_loop(&accept_shared, &listener);
                drop(done_tx);
            })?;
        Ok(Self {
            shared,
            accept: Some((handle, done_rx)),
        })
    }

    /// Writes one event to the ring and returns its ring seq. An active session sends it in its
    /// next batch. Without a session the event waits in the ring.
    ///
    /// # Errors
    ///
    /// [`AppendError`] when the event is not kept. It is counted as dropped.
    pub fn publish(&self, event: &NormalizedEvent) -> Result<u64, AppendError> {
        self.shared.publish(event)
    }

    /// A handle that other threads use to publish events, as [`IpcServer::publish`] does. It
    /// stays valid after the server stops, and then publishing only fills the ring.
    pub fn publisher(&self) -> Publisher {
        Publisher {
            shared: Arc::clone(&self.shared),
        }
    }

    /// Adds `count` events that the bridge lost before they reached the server.
    pub fn note_dropped(&self, count: u32) {
        lock(&self.shared.events).note_dropped(count);
        self.shared.wake();
    }

    /// Connections refused at authentication since the server started.
    pub fn auth_rejects(&self) -> u32 {
        self.shared.auth_rejects.load(Ordering::Relaxed)
    }

    /// Events dropped since the server started.
    pub fn dropped_total(&self) -> u64 {
        lock(&self.shared.events).dropped_total()
    }

    /// How many times the session thread went round its loop since the server started. An idle
    /// session adds none.
    pub fn session_turns(&self) -> u64 {
        self.shared.session_turns.load(Ordering::Relaxed)
    }

    /// True while a session runs: its app connection is open. A session whose connection closed
    /// and whose worker still finishes a request does not count.
    pub fn has_session(&self) -> bool {
        lock(&self.shared.active)
            .as_ref()
            .is_some_and(ActiveSession::is_open)
    }

    /// Stops the server. The active session sends every event in the ring, then `Goodbye`.
    /// Waits for all threads up to the drain time limit, then writes the ring to storage.
    pub fn shutdown(mut self) -> DrainReport {
        self.stop_and_drain()
    }

    fn stop_and_drain(&mut self) -> DrainReport {
        // Read the session state before the stop flag: a session that sees the flag can finish
        // its drain before the checks below, and it was still active at shutdown.
        let mut report = DrainReport {
            session_was_active: lock(&self.shared.active)
                .as_ref()
                .is_some_and(ActiveSession::is_open),
            ..DrainReport::default()
        };
        self.shared.stop.store(true, Ordering::SeqCst);
        self.shared.accept_events.close();
        self.shared.wake();
        wake_accept(&self.shared.config.listen);
        let now = Instant::now();
        let deadline = now
            .checked_add(self.shared.config.drain_timeout)
            .unwrap_or(now);

        if let Some((handle, done)) = self.accept.take() {
            if wait_until(&done, deadline) {
                let _ = handle.join();
            } else {
                report.threads_left = report.threads_left.saturating_add(1);
            }
        }

        // The active session, and the sessions whose connection closed while their threads
        // still finish. The accept thread has stopped, so neither list grows now.
        let active = lock(&self.shared.active).take();
        let ending = std::mem::take(&mut *lock(&self.shared.ending));
        for session in active.into_iter().chain(ending) {
            if wait_until(&session.done, deadline) {
                continue;
            }
            // The session did not finish in time. End its socket so that its threads stop.
            if let Some(socket) = lock(&session.socket).as_ref() {
                close_socket(socket);
            }
            let grace = Instant::now()
                .checked_add(READ_POLL.saturating_mul(2))
                .unwrap_or(deadline);
            if !wait_until(&session.done, grace) {
                report.threads_left = report.threads_left.saturating_add(1);
            }
        }

        report.ring_synced = lock(&self.shared.events).sync();
        report
    }
}

impl Drop for IpcServer {
    fn drop(&mut self) {
        if self.accept.is_some() {
            let _ = self.stop_and_drain();
        }
    }
}

/// Locks a mutex. A panic in another holder cannot leave the data half written in a way that
/// matters here, so a poisoned lock is used as it is.
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// True when the sender side of `done` is gone before `deadline`.
fn wait_until(done: &Receiver<()>, deadline: Instant) -> bool {
    loop {
        match done.recv_deadline(deadline) {
            Ok(()) => continue,
            Err(crossbeam_channel::RecvTimeoutError::Disconnected) => return true,
            Err(crossbeam_channel::RecvTimeoutError::Timeout) => return false,
        }
    }
}

/// Ends both directions of a socket. Blocked reads and writes on every handle return.
fn close_socket(socket: &UnixStream) {
    let _ = rustix::net::shutdown(socket, rustix::net::Shutdown::Both);
}

/// Adds one to `counter` and stops at `u32::MAX`, so the counter never wraps to zero.
fn saturating_increment(counter: &AtomicU32) {
    let mut current = counter.load(Ordering::Relaxed);
    while current < u32::MAX {
        match counter.compare_exchange_weak(
            current,
            current.saturating_add(1),
            Ordering::Relaxed,
            Ordering::Relaxed,
        ) {
            Ok(_) => return,
            Err(seen) => current = seen,
        }
    }
}

/// Binds the listening socket.
fn bind(listen: &ListenAddr) -> std::io::Result<UnixListener> {
    match listen {
        ListenAddr::Path(path) => UnixListener::bind(path),
        ListenAddr::Abstract(name) => {
            let addr = abstract_addr(name)?;
            UnixListener::bind_addr(&addr)
        }
    }
}

/// The socket address of a name in the abstract namespace.
pub fn abstract_addr(name: &str) -> std::io::Result<SocketAddr> {
    #[cfg(target_os = "android")]
    use std::os::android::net::SocketAddrExt;
    #[cfg(target_os = "linux")]
    use std::os::linux::net::SocketAddrExt;
    SocketAddr::from_abstract_name(name.as_bytes())
}

/// A start value for session IDs that differs between bridge runs. Never 0.
fn session_id_seed() -> u64 {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    secs.saturating_mul(1_000).max(1)
}

/// The next session ID. Never 0.
fn next_session_id(shared: &Shared) -> u64 {
    loop {
        let id = shared.next_session_id.fetch_add(1, Ordering::Relaxed);
        if id != 0 {
            return id;
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Accept
// ---------------------------------------------------------------------------------------------

fn accept_loop(shared: &Arc<Shared>, listener: &UnixListener) {
    while !shared.stop.load(Ordering::SeqCst) {
        // Read before the accept: a session that ends during it is not missed.
        let seen = shared.accept_events.epoch();
        match listener.accept() {
            // The shutdown connects once to end the wait. It is not a peer.
            Ok(_) if shared.stop.load(Ordering::SeqCst) => return,
            Ok((stream, _)) => accept_one(shared, stream),
            Err(err) if err.kind() == ErrorKind::Interrupted => {}
            Err(err) if is_transient_accept_error(&err) => {
                // One connection broke before it was accepted. The next accept is not affected,
                // and the loop does not spin: each retry waits in the kernel for a new peer.
                log::debug!("ipc: a connection ended before accept: {err}");
            }
            Err(err) => {
                // For example too many open files. Wait for a descriptor to be freed (a rejected
                // peer, a busy refusal or an ended session) or for the stop. No timer, and the
                // loop does not spin.
                log::warn!("ipc: accept failed: {err}");
                if shared.accept_events.wait_after(seen, None) == nj_core::Wait::Closed {
                    return;
                }
            }
        }
    }
}

/// True for an accept error that belongs to one broken connection and leaves the listener
/// usable: the peer left before the accept, or a protocol error on that connection.
fn is_transient_accept_error(err: &std::io::Error) -> bool {
    if matches!(
        err.kind(),
        ErrorKind::ConnectionAborted | ErrorKind::ConnectionReset | ErrorKind::WouldBlock
    ) {
        return true;
    }
    // EPROTO (71) and ENETDOWN, ENOPROTOOPT, EHOSTDOWN, ENONET, EHOSTUNREACH, EOPNOTSUPP,
    // ENETUNREACH are the errors that accept(2) lists for a connection that failed.
    matches!(
        err.raw_os_error(),
        Some(71 | 100 | 92 | 112 | 64 | 113 | 95 | 101)
    )
}

/// Ends the blocking accept of the accept thread: connects to the listening address once. The
/// accept thread then sees the stop flag and ends. A failed connect is ignored: the thread is
/// then counted as left behind by the drain report.
fn wake_accept(listen: &ListenAddr) {
    let stream = match listen {
        ListenAddr::Path(path) => UnixStream::connect(path),
        ListenAddr::Abstract(name) => {
            abstract_addr(name).and_then(|addr| UnixStream::connect_addr(&addr))
        }
    };
    if let Err(err) = stream {
        log::warn!("ipc: cannot wake the accept thread: {err}");
    }
}

fn accept_one(shared: &Arc<Shared>, stream: UnixStream) {
    // The accepted socket must block, with time limits, for the session threads.
    if let Err(err) = stream.set_nonblocking(false) {
        log::warn!("ipc: cannot configure an accepted socket: {err}");
        return;
    }
    let peer = match shared.authenticator.authenticate(stream) {
        Ok(peer) => peer,
        Err(rejected) => {
            saturating_increment(&shared.auth_rejects);
            shared.wake();
            // The rejected stream is dropped at the end of this arm. A wait for a free
            // descriptor ends then.
            shared.accept_events.notify();
            log::warn!("ipc: {AUTH_REJECT}: {}", rejected.reason);
            return;
        }
    };
    let mut active = lock(&shared.active);
    if active.as_ref().is_some_and(ActiveSession::is_open) || !make_room(shared, &mut active) {
        drop(active);
        reject_busy(peer.stream);
        shared.accept_events.notify();
        return;
    }
    match start_session(shared, peer) {
        Ok(session) => *active = Some(session),
        Err(err) => {
            log::warn!("ipc: cannot start a session: {err}");
            shared.accept_events.notify();
        }
    }
}

/// Moves the previous session, whose connection is closed, to the ending list when its threads
/// still finish, so that the shutdown still waits for them. Returns false when the list is full
/// ([`MAX_ENDING_SESSIONS`] sessions each still wait for a worker); the new connection is then
/// refused as busy. Lock order: `active`, then `ending`.
fn make_room(shared: &Shared, active: &mut Option<ActiveSession>) -> bool {
    let mut ending = lock(&shared.ending);
    ending.retain(|session| !session.is_finished());
    let Some(previous) = active.take() else {
        return true;
    };
    if previous.is_finished() {
        return true;
    }
    if ending.len() >= MAX_ENDING_SESSIONS {
        *active = Some(previous);
        log::warn!("ipc: {MAX_ENDING_SESSIONS} closed sessions still wait for their workers");
        return false;
    }
    ending.push(previous);
    true
}

/// Answers a second connection with `HelloReject` `REASON_BUSY` and closes it.
fn reject_busy(mut stream: UnixStream) {
    let frame = body(frame::Body::HelloReject(HelloReject {
        reason: hello_reject::Reason::Busy as i32,
    }));
    if let Ok(bytes) = encode_frame(&frame) {
        let _ = stream.set_write_timeout(Some(BUSY_WRITE_TIMEOUT));
        let _ = stream.write_all(&bytes);
    }
    log::info!("ipc: refused a second connection while a session runs");
}

// ---------------------------------------------------------------------------------------------
// Session threads
// ---------------------------------------------------------------------------------------------

/// Input of the session thread.
enum Input {
    /// A received frame.
    Frame(Frame),
    /// A response of the worker thread.
    Reply(Frame),
    /// The peer closed the connection, or the socket failed.
    PeerClosed,
    /// A frame body did not decode.
    Malformed,
    /// A length prefix was more than the frame limit.
    TooLarge,
}

fn start_session(shared: &Arc<Shared>, peer: AuthenticatedPeer) -> std::io::Result<ActiveSession> {
    let AuthenticatedPeer { stream, uid } = peer;
    // A blocked write ends with an error only when no byte went out for this time.
    stream.set_write_timeout(Some(WRITE_TIMEOUT))?;
    let reader_stream = stream.try_clone()?;
    let writer_stream = stream.try_clone()?;
    // The reader blocks in read. Closing the socket (the end of the session, the force close at
    // the shutdown) ends the read at once, so it has no time limit and no wake-ups.
    let control = stream.try_clone()?;
    let control_slot = Arc::new(Mutex::new(Some(stream.try_clone()?)));

    let over = Arc::new(AtomicBool::new(false));
    let (input_tx, input_rx) = bounded::<Input>(SESSION_QUEUE_LEN);
    let (job_tx, job_rx) = bounded::<Job>(JOB_QUEUE_LEN);
    let restores = Arc::new(RestorePending::default());
    // One slot is enough: the pending flag holds the request, the wake only ends the wait.
    let (wake_tx, wake_rx) = bounded::<()>(1);
    let (worker_done_tx, worker_done_rx) = bounded::<()>(1);
    let (open_tx, open_rx) = bounded::<()>(1);
    let (done_tx, done_rx) = bounded::<()>(1);
    let (control_tx, control_rx) = bounded::<Vec<u8>>(CONTROL_QUEUE_LEN);
    let (stream_tx, stream_rx) = bounded::<Vec<u8>>(1);
    // One slot is enough: the session thread only needs to know that the stream lane has room.
    let (writable_tx, writable_rx) = bounded::<()>(1);
    let (writer_done_tx, writer_done_rx) = bounded::<()>(1);
    // The worker of the previous session may still run a request after its connection closed.
    // This session's worker waits for it to end before its first handler call (see
    // `Shared::last_worker`). Only the accept thread starts sessions, so nothing changes the
    // signal between this read and the update after the worker thread started.
    let previous_worker = lock(&shared.last_worker).clone();
    // Only the accept thread starts sessions, and the writer of the previous session marks a
    // stall before it closes the socket, so the mark is in place before the app can connect again.
    let previous_end = hello_ack::SessionEnd::try_from(
        shared
            .last_end
            .swap(hello_ack::SessionEnd::Closed as i32, Ordering::SeqCst),
    )
    .unwrap_or(hello_ack::SessionEnd::Unspecified);

    // When a thread does not start, the threads that did start must see the end at once.
    let abort = |err: std::io::Error| {
        over.store(true, Ordering::SeqCst);
        close_socket(&control);
        err
    };
    let writer_shared = Arc::clone(shared);
    thread::Builder::new()
        .name("nj-ipc-write".to_owned())
        .spawn(move || {
            writer_loop(
                writer_stream,
                &control_rx,
                &stream_rx,
                &writable_tx,
                &writer_shared.last_end,
            );
            drop(writer_done_tx);
        })
        .map_err(abort)?;
    {
        let over = Arc::clone(&over);
        let input_tx = input_tx.clone();
        thread::Builder::new()
            .name("nj-ipc-read".to_owned())
            .spawn(move || reader_loop(reader_stream, &input_tx, &over))
            .map_err(abort)?;
    }
    {
        let over = Arc::clone(&over);
        let handler = Arc::clone(&shared.handler);
        let events = Arc::clone(shared);
        let input_tx = input_tx.clone();
        let restores = Arc::clone(&restores);
        let worker_done_tx = worker_done_tx.clone();
        // With a restorer, the restores run on their own thread, so the worker neither waits for
        // the wake nor takes the waiting restores.
        let own_restores = shared.restorer.is_some();
        let wake_rx = if own_restores {
            crossbeam_channel::never()
        } else {
            wake_rx.clone()
        };
        thread::Builder::new()
            .name("nj-ipc-work".to_owned())
            .spawn(move || {
                if let Some(previous) = previous_worker {
                    wait_for_end(&previous);
                }
                let waiting = (!own_restores).then_some(&*restores);
                worker_loop(
                    &job_rx, &wake_rx, waiting, &input_tx, &handler, &events, &over,
                );
                drop(worker_done_tx);
            })
            .map_err(abort)?;
        *lock(&shared.last_worker) = Some(worker_done_rx.clone());
    }
    if let Some(restorer) = shared.restorer.clone() {
        let over = Arc::clone(&over);
        let input_tx = input_tx.clone();
        let restores = Arc::clone(&restores);
        let wake_rx = wake_rx.clone();
        let worker_done_tx = worker_done_tx.clone();
        thread::Builder::new()
            .name("nj-ipc-restore".to_owned())
            .spawn(move || {
                restore_loop(&wake_rx, &restores, &input_tx, restorer.as_ref(), &over);
                drop(worker_done_tx);
            })
            .map_err(abort)?;
    }
    drop(worker_done_tx);
    drop(wake_rx);
    drop(input_tx);

    let params = SessionParams {
        peer_uid: uid,
        cert_pin: shared.config.cert_pin,
        session_id: next_session_id(shared),
        bridge_version: shared.config.bridge_version.clone(),
        capabilities: shared.config.capabilities.clone(),
    };
    let ended_shared = Arc::clone(shared);
    let session_shared = Arc::clone(shared);
    let session_over = Arc::clone(&over);
    let thread_slot = Arc::clone(&control_slot);
    let spawned = thread::Builder::new()
        .name("nj-ipc-session".to_owned())
        .spawn(move || {
            let queues = Queues {
                jobs: job_tx,
                restores,
                restore_wake: wake_tx,
            };
            let lanes = Lanes {
                control: control_tx,
                stream: stream_tx,
            };
            let writer = WriterSignals {
                writable: writable_rx,
                done: writer_done_rx,
            };
            let mut conn = Conn::new(session_shared, stream, params, queues, lanes, writer)
                .with_previous_end(previous_end);
            conn.run(&input_rx);
            conn.finish(&session_over, &worker_done_rx, open_tx);
            // Close the force-close handle too: the socket then has no open fd left.
            drop(lock(&thread_slot).take());
            drop(done_tx);
            ended_shared.accept_events.notify();
        });
    if let Err(err) = spawned {
        // The reader and worker threads see the end and stop.
        return Err(abort(err));
    }
    Ok(ActiveSession {
        open: open_rx,
        done: done_rx,
        socket: control_slot,
    })
}

/// Waits until every sender of `signal` is gone. No time limit: the wait ends with the thread
/// that holds the sender, as a wait for the handler lock would.
fn wait_for_end(signal: &Receiver<()>) {
    while signal.recv().is_ok() {}
}

/// Sends one input to the session thread. Blocks while the queue is full. The wait ends when the
/// session thread takes the input or drops its receiver at its end, so no timer checks the end.
/// Returns false when the input cannot be delivered.
fn deliver(tx: &Sender<Input>, input: Input) -> bool {
    tx.send(input).is_ok()
}

/// What the writer thread takes next.
enum Taken {
    /// A reply or protocol frame.
    Control(Vec<u8>),
    /// An event, research or health frame.
    Stream(Vec<u8>),
    /// The session thread closed the control lane.
    ControlClosed,
    /// The session thread closed the stream lane.
    StreamClosed,
}

/// Takes the next frame: a waiting control frame first, else the first frame of either lane. It
/// blocks while both open lanes are empty. Call it only while at least one lane is open.
fn take_next(
    control: &Receiver<Vec<u8>>,
    stream: &Receiver<Vec<u8>>,
    control_open: bool,
    stream_open: bool,
) -> Taken {
    if control_open {
        match control.try_recv() {
            Ok(bytes) => return Taken::Control(bytes),
            Err(TryRecvError::Disconnected) => return Taken::ControlClosed,
            Err(TryRecvError::Empty) => {}
        }
    }
    match (control_open, stream_open) {
        (true, true) => crossbeam_channel::select! {
            recv(control) -> bytes => bytes.map_or(Taken::ControlClosed, Taken::Control),
            recv(stream) -> bytes => bytes.map_or(Taken::StreamClosed, Taken::Stream),
        },
        (true, false) => control.recv().map_or(Taken::ControlClosed, Taken::Control),
        (false, _) => stream.recv().map_or(Taken::StreamClosed, Taken::Stream),
    }
}

/// The writer thread: the only writer to the socket. It writes the frames of the two lanes (see
/// [Back-pressure](self#back-pressure)) and ends when the session thread closed both lanes and
/// every frame is written, or at the first write error. The write blocks until the socket takes
/// bytes; it fails only on a socket error or when no byte went out for [`WRITE_TIMEOUT`]. After a
/// failure it closes the socket, so the reader and the session thread end at once.
///
/// A stall marks `last_end` as "client stalled" before the socket closes, so the next session
/// tells the app why its previous session ended.
fn writer_loop(
    mut socket: UnixStream,
    control: &Receiver<Vec<u8>>,
    stream: &Receiver<Vec<u8>>,
    writable: &Sender<()>,
    last_end: &AtomicI32,
) {
    let mut control_open = true;
    let mut stream_open = true;
    while control_open || stream_open {
        let bytes = match take_next(control, stream, control_open, stream_open) {
            Taken::Control(bytes) => bytes,
            Taken::Stream(bytes) => {
                // The lane has room again: the session thread can make the next stream frame
                // while this one is written. A full slot means a wake already waits.
                let _ = writable.try_send(());
                bytes
            }
            Taken::ControlClosed => {
                control_open = false;
                continue;
            }
            Taken::StreamClosed => {
                stream_open = false;
                continue;
            }
        };
        if let Err(err) = socket.write_all(&bytes) {
            if err.kind() == ErrorKind::WouldBlock || err.kind() == ErrorKind::TimedOut {
                last_end.store(
                    hello_ack::SessionEnd::ClientStalled as i32,
                    Ordering::SeqCst,
                );
                log::info!(
                    "ipc: the app connection ended: the app read nothing for {} s",
                    WRITE_TIMEOUT.as_secs()
                );
            } else {
                log::info!("ipc: the app connection ended on write: {}", err.kind());
            }
            close_socket(&socket);
            return;
        }
    }
}

/// The reader thread: bytes to frames. It ends at the end of the stream, at the first framing
/// error, or when the session is over.
fn reader_loop(mut stream: UnixStream, tx: &Sender<Input>, over: &AtomicBool) {
    let mut decoder = FrameDecoder::new();
    let mut buf = vec![0_u8; READ_CHUNK_BYTES];
    while !over.load(Ordering::SeqCst) {
        let n = match stream.read(&mut buf) {
            Ok(0) => {
                deliver(tx, Input::PeerClosed);
                return;
            }
            Ok(n) => n,
            Err(err) if err.kind() == ErrorKind::Interrupted => continue,
            Err(_) => {
                deliver(tx, Input::PeerClosed);
                return;
            }
        };
        let mut input = buf.get(..n).unwrap_or_default();
        loop {
            match decoder.next_body(&mut input) {
                Ok(Some(bytes)) => {
                    let (message, last) = match decode_body(&bytes) {
                        Ok(frame) => (Input::Frame(frame), false),
                        Err(_) => (Input::Malformed, true),
                    };
                    if !deliver(tx, message) || last {
                        return;
                    }
                }
                Ok(None) => break,
                Err(_) => {
                    deliver(tx, Input::TooLarge);
                    return;
                }
            }
        }
    }
}

/// Largest number of waiting `RestoreAll` request IDs that the server keeps for the answer.
/// One restore run answers all of them. More IDs are counted, and the restore still runs.
pub const MAX_WAITING_RESTORE_IDS: usize = 64;

/// `RestoreAll` requests that wait for the worker. They never go through the request queue,
/// so a full queue can never refuse a restore.
#[derive(Debug, Default)]
struct RestorePending {
    state: Mutex<RestoreState>,
}

#[derive(Debug, Default)]
struct RestoreState {
    /// True when a restore must run.
    pending: bool,
    /// The request IDs to answer, in arrival order.
    ids: Vec<u64>,
    /// IDs that did not fit in `ids`. They get no answer of their own.
    overflow: u64,
}

impl RestorePending {
    /// Adds one request. Returns false when its ID did not fit and only the run is recorded.
    fn add(&self, request_id: u64) -> bool {
        let mut state = lock(&self.state);
        state.pending = true;
        if state.ids.len() < MAX_WAITING_RESTORE_IDS {
            state.ids.push(request_id);
            true
        } else {
            state.overflow = state.overflow.saturating_add(1);
            false
        }
    }

    /// Takes the waiting requests, or `None` when no restore must run.
    fn take(&self) -> Option<Vec<u64>> {
        let mut state = lock(&self.state);
        if !state.pending {
            return None;
        }
        state.pending = false;
        if state.overflow > 0 {
            log::warn!(
                "ipc: {} RestoreAll requests did not fit the waiting list; the restore runs",
                state.overflow
            );
            state.overflow = 0;
        }
        Some(std::mem::take(&mut state.ids))
    }
}

/// Runs one restore on the handler, under the journal lock, and answers every waiting request ID
/// with the same report. Used when the handler has no [`Restorer`].
fn run_restore(
    ids: Vec<u64>,
    tx: &Sender<Input>,
    handler: &Mutex<Box<dyn RequestHandler>>,
    over: &AtomicBool,
) {
    let first = ids.first().copied().unwrap_or(0);
    let report = {
        let _journal = lock_journal();
        lock(handler).restore_all(&RestoreAll { request_id: first })
    };
    answer_restore(ids, &report, tx, over);
}

/// Runs one restore on the [`Restorer`], under the journal lock, and answers every waiting
/// request ID with the same report.
fn run_restorer(ids: Vec<u64>, tx: &Sender<Input>, restorer: &dyn Restorer, over: &AtomicBool) {
    let first = ids.first().copied().unwrap_or(0);
    let report = {
        let _journal = lock_journal();
        restorer.restore_all(&RestoreAll { request_id: first })
    };
    answer_restore(ids, &report, tx, over);
}

/// The restore thread of a session: runs each waiting restore at once, and one last time when
/// the session ends, because a restore must never be lost.
fn restore_loop(
    wake: &Receiver<()>,
    restores: &RestorePending,
    tx: &Sender<Input>,
    restorer: &dyn Restorer,
    over: &AtomicBool,
) {
    loop {
        // An error is the end of the session: the session thread dropped the wake sender.
        let open = wake.recv().is_ok();
        if let Some(ids) = restores.take() {
            run_restorer(ids, tx, restorer, over);
        }
        if !open {
            return;
        }
    }
}

/// Sends the report of a restore to the session, once for each waiting request ID.
fn answer_restore(
    ids: Vec<u64>,
    report: &nj_proto::v1::RestoreReport,
    tx: &Sender<Input>,
    over: &AtomicBool,
) {
    if over.load(Ordering::SeqCst) {
        return;
    }
    for id in ids {
        let mut answer = report.clone();
        answer.request_id = id;
        if !deliver(tx, Input::Reply(body(frame::Body::RestoreReport(answer)))) {
            return;
        }
    }
}

/// Sends the restore reports of earlier runs outside the app, each with `request_id` 0. The
/// handler marks them as sent only when every one went out.
fn send_unsent_reports(tx: &Sender<Input>, handler: &Mutex<Box<dyn RequestHandler>>) {
    let reports = lock(handler).unsent_reports();
    if reports.is_empty() {
        return;
    }
    for mut report in reports {
        report.request_id = 0;
        if !deliver(tx, Input::Reply(body(frame::Body::RestoreReport(report)))) {
            return;
        }
    }
    lock(handler).reports_sent();
}

/// The worker thread: runs requests on the handler, in order, but a waiting restore always
/// runs before the next queued request.
///
/// After the session ended, the worker still runs a waiting restore, because a restore must
/// never be lost. Queued writes and commands are dropped then: they did not run, so nothing
/// changed, and the app learns the outcome from its journal after it reconnects.
fn worker_loop(
    jobs: &Receiver<Job>,
    restore_wake: &Receiver<()>,
    restores: Option<&RestorePending>,
    tx: &Sender<Input>,
    handler: &Mutex<Box<dyn RequestHandler>>,
    shared: &Shared,
    over: &AtomicBool,
) {
    lock(handler).session_started();
    send_unsent_reports(tx, handler);
    let mut wake_open = true;
    loop {
        if let Some(ids) = restores.and_then(RestorePending::take) {
            run_restore(ids, tx, handler, over);
            continue;
        }
        // `None`: the restore wake channel fired. `Some`: a queued request or the queue end.
        let received = if wake_open {
            crossbeam_channel::select! {
                recv(restore_wake) -> wake => {
                    // A closed wake channel would wake the select at once for ever.
                    wake_open = wake.is_ok();
                    None
                }
                recv(jobs) -> job => Some(job),
            }
        } else {
            Some(jobs.recv())
        };
        let Some(received) = received else {
            continue;
        };
        let Ok(job) = received else {
            // The session ended. Run a restore that came in at the last moment, then stop.
            if let Some(ids) = restores.and_then(RestorePending::take) {
                run_restore(ids, tx, handler, over);
            }
            lock(handler).session_ended();
            return;
        };
        let open = !over.load(Ordering::SeqCst);
        match job {
            Job::Restore(request) => {
                if let Some(restores) = restores {
                    restores.add(request.request_id);
                }
            }
            Job::Write(request) if open => {
                let _journal = lock_journal();
                let mut result = lock(handler).write(&request);
                result.txn_id = request.txn_id;
                deliver(tx, Input::Reply(body(frame::Body::WriteResult(result))));
            }
            Job::Command(request) if open && is_ring_stats(&request) => {
                // The ring belongs to the server, so the server answers this kind itself.
                let result = ring_stats_result(request.id, &lock(&shared.events));
                deliver(tx, Input::Reply(body(frame::Body::CommandResult(result))));
            }
            Job::Command(request) if open => {
                // Only the kinds that can write the journal take its lock. A long read, for
                // example a capture decode, must not hold a restore back.
                let _journal = command_touches_journal(&request).then(lock_journal);
                let mut result = lock(handler).command(&request);
                result.id = request.id;
                // A large result goes out in parts of the one result ID.
                for part in split_result(result) {
                    if !deliver(tx, Input::Reply(body(frame::Body::CommandResult(part)))) {
                        break;
                    }
                }
            }
            Job::Configure(request) if open => {
                if let Err(refusal) = lock(handler).configure(&request) {
                    log::warn!("ipc: Configure refused: {}", refusal.error_code);
                    let answer = command_answer(0, refusal.status, refusal.error_code);
                    deliver(tx, Input::Reply(answer));
                }
            }
            Job::Subscribed(request) if open => lock(handler).subscribed(&request),
            Job::Probe(request) if open => {
                let mut result = lock(handler).probe(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::ProbeResult(result))));
            }
            Job::Backup(request) if open => {
                let mut result = lock(handler).backup(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::BackupResult(result))));
            }
            Job::Firewall(request) if open => {
                let _journal = lock_journal();
                let mut result = lock(handler).firewall(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::FirewallResult(result))));
            }
            Job::RawRead(request) if open => {
                let result = raw::read_result(raw::global(), &request, raw::boot_id());
                deliver(
                    tx,
                    Input::Reply(body(frame::Body::RawFrameReadResult(result))),
                );
            }
            Job::Module(request) if open => {
                let _journal = lock_journal();
                let mut result = lock(handler).module(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::ModuleResult(result))));
            }
            Job::SnapshotBegin(request) if open => {
                let mut result = lock(handler).snapshot_begin(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::SnapshotStatus(result))));
            }
            Job::SnapshotRecord(request) if open => {
                let mut result = lock(handler).snapshot_record(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::ExtAck(result))));
            }
            Job::SnapshotStatus(request) if open => {
                let mut result = lock(handler).snapshot_status(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::SnapshotStatus(result))));
            }
            Job::System(request) if open => {
                let _journal = lock_journal();
                let mut result = lock(handler).system_command(&request);
                result.request_id = request.request_id;
                deliver(
                    tx,
                    Input::Reply(body(frame::Body::SystemCommandResult(result))),
                );
            }
            Job::FileRead(request) if open => {
                let mut result = lock(handler).file_read(&request);
                result.request_id = request.request_id;
                deliver(tx, Input::Reply(body(frame::Body::FileReadResult(result))));
            }
            Job::OfflineDecode(request) if open => {
                let results = lock(handler).offline_decode(&request);
                for mut result in results {
                    result.request_id = request.request_id;
                    if !deliver(
                        tx,
                        Input::Reply(body(frame::Body::OfflineDecodeResult(result))),
                    ) {
                        break;
                    }
                }
            }
            Job::RingReplay(request) if open => run_ring_replay(shared, &request, tx, over),
            Job::RingClear(request) if open => {
                let outcome = lock(&shared.events).clear_up_to(request.up_to_seq);
                let (status, code) = match outcome {
                    ClearOutcome::Cleared => (ExtStatus::Ok, ""),
                    ClearOutcome::Failed => (ExtStatus::Error, "clear_failed"),
                };
                deliver(
                    tx,
                    Input::Reply(ext_ack_answer(request.request_id, status, code)),
                );
            }
            Job::Qmdl(request) if open => {
                for chunk in raw::window_chunks(raw::global(), &request) {
                    if !deliver(tx, Input::Reply(body(frame::Body::QmdlChunk(chunk)))) {
                        break;
                    }
                }
            }
            Job::Write(_)
            | Job::Command(_)
            | Job::Configure(_)
            | Job::Subscribed(_)
            | Job::Probe(_)
            | Job::Backup(_)
            | Job::Firewall(_)
            | Job::RawRead(_)
            | Job::Qmdl(_)
            | Job::RingReplay(_)
            | Job::RingClear(_)
            | Job::FileRead(_)
            | Job::OfflineDecode(_)
            | Job::Module(_)
            | Job::SnapshotBegin(_)
            | Job::SnapshotRecord(_)
            | Job::SnapshotStatus(_)
            | Job::System(_) => {}
        }
    }
}

/// True for the ring statistics command.
fn is_ring_stats(request: &nj_proto::v1::Command) -> bool {
    request.kind == nj_proto::v1::command::Kind::RingStats as i32
}

/// The answer to the ring statistics command: the encoded `RingStatsResult`.
fn ring_stats_result(id: u64, events: &EventLog) -> nj_proto::v1::CommandResult {
    use prost::Message;
    let counters = events.counters();
    let payload = nj_proto::v1::RingStatsResult {
        capacity_bytes: counters.capacity_bytes,
        used_bytes: counters.used_bytes,
        fill_pct: counters.fill_pct,
        events_total: counters.events_total,
        dropped_total: counters.dropped_total,
        oldest_seq: counters.oldest_seq,
        newest_seq: counters.newest_seq,
    }
    .encode_to_vec();
    nj_proto::v1::CommandResult {
        id,
        status: command_result::Status::Ok as i32,
        payload,
        ..nj_proto::v1::CommandResult::default()
    }
}

/// True for the command kinds that can append to the enforcement journal.
fn command_touches_journal(request: &nj_proto::v1::Command) -> bool {
    use nj_proto::v1::command::Kind;
    matches!(
        Kind::try_from(request.kind),
        Ok(Kind::MaskApply | Kind::MaskRestore | Kind::JournalSync)
    )
}

/// Answers a `RingReplay`: the events from `from_seq` to `to_seq`, in parts of at most
/// `max_events` events, then one last part without events that holds the `missing` count.
fn run_ring_replay(shared: &Shared, request: &RingReplay, tx: &Sender<Input>, over: &AtomicBool) {
    let part_events = match usize::try_from(request.max_events) {
        Ok(0) | Err(_) => BATCH_MAX_EVENTS,
        Ok(n) => n.min(BATCH_MAX_EVENTS),
    };
    let part_bytes = BATCH_BYTE_BUDGET.saturating_sub(BATCH_DELIMITER_RESERVE);
    let mut cursor = request.from_seq;
    let mut missing: u64 = 0;
    let mut first = true;
    loop {
        if over.load(Ordering::SeqCst) {
            return;
        }
        let read = lock(&shared.events).read(cursor, part_events, part_bytes);
        if first {
            first = false;
            if let Some(gap) = read.gap {
                // Seq numbers from `requested_from` up to the oldest kept record are gone.
                // An empty ring does not say how many records were lost: the count stays 0.
                if let Some(oldest) = gap.oldest_kept {
                    let lost_to = oldest.min(request.to_seq.saturating_add(1));
                    missing = lost_to.saturating_sub(gap.requested_from);
                }
            }
        }
        let events: Vec<NormalizedEvent> = read
            .events
            .into_iter()
            .take_while(|(seq, _)| *seq <= request.to_seq)
            .map(|(_, event)| event)
            .collect();
        let finished = read.records_seen == 0 || read.next_seq > request.to_seq;
        if !events.is_empty() {
            let part = body(frame::Body::RingEvents(RingEvents {
                request_id: request.request_id,
                version: EXT_RESULT_VERSION,
                status: ExtStatus::Ok as i32,
                error_code: String::new(),
                events,
                missing: 0,
                last: false,
            }));
            if !deliver(tx, Input::Reply(part)) {
                return;
            }
        }
        if finished {
            break;
        }
        cursor = read.next_seq;
    }
    let last = body(frame::Body::RingEvents(RingEvents {
        request_id: request.request_id,
        version: EXT_RESULT_VERSION,
        status: ExtStatus::Ok as i32,
        error_code: String::new(),
        events: Vec::new(),
        missing,
        last: true,
    }));
    deliver(tx, Input::Reply(last));
}

/// Why the session loop ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum End {
    /// Keep going.
    Continue,
    /// The connection ends.
    Close,
}

/// The paths from the session thread to its worker.
struct Queues {
    /// Requests other than `RestoreAll`, bounded.
    jobs: Sender<Job>,
    /// Waiting `RestoreAll` requests.
    restores: Arc<RestorePending>,
    /// Wakes the worker for a waiting restore.
    restore_wake: Sender<()>,
}

/// The session thread's ends of the two writer lanes.
struct Lanes {
    /// Replies and protocol frames, bounded. A send waits while it is full; nothing is dropped.
    control: Sender<Vec<u8>>,
    /// Event, research and health frames: one frame.
    stream: Sender<Vec<u8>>,
}

/// What the writer thread tells the session thread.
struct WriterSignals {
    /// The writer took the frame of the stream lane. Closed when the writer ended.
    writable: Receiver<()>,
    /// Closed when the writer thread ended.
    done: Receiver<()>,
}

/// A stream frame that did not fit in the stream lane yet, with the dropped count that it reports.
struct Held {
    bytes: Vec<u8>,
    dropped: u32,
}

/// The session thread state.
struct Conn {
    shared: Arc<Shared>,
    /// Kept to close the socket at the end. The writer thread writes; this thread never does.
    stream: UnixStream,
    /// `None` after the session ended.
    lanes: Option<Lanes>,
    writer: WriterSignals,
    /// A stream frame that waits for room in the stream lane.
    held: Option<Held>,
    session: Session,
    /// The paths to the worker. `None` after the session ended.
    queues: Option<Queues>,
    batcher: Batcher,
    plan: Option<StreamPlan>,
    cursor: u64,
    /// The ring fill, the dropped total and the rejects of the last `Health` frame. `None` until
    /// the first one (the subscribe answers at once).
    health_sent: Option<Health>,
    /// The research streams of the plan, each with its raw data ring cursor.
    raw_cursors: Vec<(StreamKind, u64)>,
    /// True when the last poll stopped at its ring read limit with records still to read: the
    /// session reads again at once instead of waiting.
    more_pending: bool,
}

impl Conn {
    fn new(
        shared: Arc<Shared>,
        stream: UnixStream,
        params: SessionParams,
        queues: Queues,
        lanes: Lanes,
        writer: WriterSignals,
    ) -> Self {
        let modem_restarts = shared.config.modem_restarts;
        Self {
            shared,
            stream,
            lanes: Some(lanes),
            writer,
            held: None,
            session: Session::new(params).with_modem_restarts(modem_restarts),
            queues: Some(queues),
            batcher: Batcher::new(),
            plan: None,
            cursor: 0,
            health_sent: None,
            raw_cursors: Vec::new(),
            more_pending: false,
        }
    }

    /// Sets how the previous session ended, for the `HelloAck` of this one.
    fn with_previous_end(mut self, end: hello_ack::SessionEnd) -> Self {
        self.session.set_previous_end(end);
        self
    }

    fn elapsed_ns(&self) -> i64 {
        (self.shared.config.elapsed_ns)()
    }

    /// The session loop.
    ///
    /// The loop waits for the next input, for a wake from the bridge writer or the research
    /// state, or for the next deadline ([`Conn::next_wait`]). With no deadline it blocks with no
    /// time limit, so an idle session does not wake up in between.
    fn run(&mut self, inputs: &Receiver<Input>) {
        let wake = self.shared.wake_rx.clone();
        let writable = self.writer.writable.clone();
        // An app connected: the ring map goes to storage now, so events that came while no app
        // was connected survive a crash.
        lock(&self.shared.events).sync();
        loop {
            self.shared.session_turns.fetch_add(1, Ordering::Relaxed);
            let end = match self.next_wait() {
                Some(wait) => crossbeam_channel::select! {
                    recv(inputs) -> input => match input {
                        Ok(input) => self.on_input(input),
                        Err(_) => End::Close,
                    },
                    recv(wake) -> _ => End::Continue,
                    recv(writable) -> signal => if signal.is_ok() { End::Continue } else { End::Close },
                    default(wait) => End::Continue,
                },
                None => crossbeam_channel::select! {
                    recv(inputs) -> input => match input {
                        Ok(input) => self.on_input(input),
                        Err(_) => End::Close,
                    },
                    recv(wake) -> _ => End::Continue,
                    recv(writable) -> signal => if signal.is_ok() { End::Continue } else { End::Close },
                },
            };
            if end == End::Close {
                return;
            }
            if self.shared.stop.load(Ordering::SeqCst) {
                self.drain();
                return;
            }
            let now = Instant::now();
            if self.pump().is_err() || self.send_health(now).is_err() || self.pump_raw().is_err() {
                return;
            }
        }
    }

    /// How long the session thread may wait before the next deadline: the end of the current
    /// research mode push. Zero when the last poll left records in the ring. `None` when no
    /// deadline is set: the thread then waits for an input or a wake with no time limit.
    ///
    /// A waiting event batch has no deadline: it is sent in the turn that read it. A `Health`
    /// frame has no timer: it goes out when a value changed, and the thread wakes for that on the
    /// ring wake like for an event. The research streams have no timer either: a research push or
    /// reset and a pushed entry wake the thread. The one deadline is the end of a push that has a
    /// time limit, after which research mode reads off.
    fn next_wait(&self) -> Option<Duration> {
        if self.more_pending {
            return Some(Duration::ZERO);
        }
        self.plan?;
        if !self.raw_cursors.is_empty() && raw::global().streaming() {
            return (self.shared.config.raw_streaming_expires_in)();
        }
        None
    }

    fn on_input(&mut self, input: Input) -> End {
        match input {
            Input::Frame(frame) => {
                let range = {
                    let events = lock(&self.shared.events);
                    let (first, last) = events.range();
                    RingRange { first, last }
                };
                let steps = self.session.on_frame(frame, Instant::now(), range);
                self.apply(steps)
            }
            Input::Reply(frame) => self.send(&frame),
            Input::PeerClosed => End::Close,
            Input::Malformed => {
                let steps = self.session.goodbye("malformed_frame");
                self.apply(steps)
            }
            Input::TooLarge => {
                let steps = self.session.goodbye("frame_too_large");
                self.apply(steps)
            }
        }
    }

    /// Runs the steps in order. Stops at the first step that ends the connection.
    fn apply(&mut self, steps: Vec<Step>) -> End {
        for step in steps {
            let end = match step {
                Step::Send(frame) => self.send(&frame),
                Step::Run(job) => self.run_job(job),
                Step::Subscribe(plan) => self.subscribe(plan),
                Step::Close => End::Close,
            };
            if end == End::Close {
                return End::Close;
            }
        }
        End::Continue
    }

    /// Gives a reply or protocol frame to the writer, on the control lane. It waits while that
    /// lane is full and never drops the frame. A frame that ends the connection (`Goodbye`,
    /// `HelloReject`) goes after every waiting stream frame ([`Conn::send_last`]). A writer that
    /// ended (a write error or stall) ends the connection. Events stay in the ring for the next
    /// connection.
    fn send(&mut self, frame: &Frame) -> End {
        let Some(bytes) = encode(frame) else {
            return End::Close;
        };
        if ends_connection(frame) {
            return self.send_last(bytes);
        }
        let Some(lanes) = &self.lanes else {
            return End::Close;
        };
        match lanes.control.send(bytes) {
            Ok(()) => End::Continue,
            Err(_) => End::Close,
        }
    }

    /// Sends the last frame of the connection after the held stream frame and every frame in the
    /// lanes. The wait ends when the writer takes it or ends.
    fn send_last(&mut self, bytes: Vec<u8>) -> End {
        if self.push_held() == End::Close {
            return End::Close;
        }
        let Some(lanes) = &self.lanes else {
            return End::Close;
        };
        match lanes.stream.send(bytes) {
            Ok(()) => End::Continue,
            Err(_) => End::Close,
        }
    }

    /// Puts the held stream frame into the stream lane, waiting for room.
    fn push_held(&mut self) -> End {
        let Some(held) = self.held.take() else {
            return End::Continue;
        };
        let sent = self
            .lanes
            .as_ref()
            .is_some_and(|lanes| lanes.stream.send(held.bytes).is_ok());
        if sent {
            End::Continue
        } else {
            lock(&self.shared.events).restore_pending_dropped(held.dropped);
            End::Close
        }
    }

    /// Gives a stream frame to the writer without waiting: into the stream lane when it has room,
    /// else held until the writer takes the frame before it. `dropped` is the drop count that the
    /// frame reports; it goes back to the ring when the frame cannot be sent.
    fn send_stream(&mut self, frame: &Frame, dropped: u32) -> End {
        let Some(bytes) = encode(frame) else {
            return End::Close;
        };
        if self.push_held() == End::Close {
            return End::Close;
        }
        let Some(lanes) = &self.lanes else {
            return End::Close;
        };
        match lanes.stream.try_send(bytes) {
            Ok(()) => End::Continue,
            Err(TrySendError::Full(bytes)) => {
                self.held = Some(Held { bytes, dropped });
                End::Continue
            }
            Err(TrySendError::Disconnected(_)) => End::Close,
        }
    }

    /// True when the stream lane is empty and nothing is held, so the next stream frame goes to
    /// the writer at once. Moves a held frame into the lane when it has room. False while the
    /// writer has not taken the frame in the lane; the writer then wakes this thread.
    fn stream_free(&mut self) -> bool {
        let Some(lanes) = &self.lanes else {
            return false;
        };
        if let Some(held) = self.held.take() {
            match lanes.stream.try_send(held.bytes) {
                Ok(()) => {}
                Err(TrySendError::Full(bytes) | TrySendError::Disconnected(bytes)) => {
                    self.held = Some(Held {
                        bytes,
                        dropped: held.dropped,
                    });
                }
            }
            return false;
        }
        lanes.stream.is_empty()
    }

    /// Waits until the writer took the frame of the stream lane, up to `deadline`. False only
    /// when the writer ended: the connection is then over.
    fn wait_writable(&self, deadline: Instant) -> bool {
        !matches!(
            self.writer.writable.recv_deadline(deadline),
            Err(crossbeam_channel::RecvTimeoutError::Disconnected)
        )
    }

    /// Gives a request to the worker. A full queue gets a busy answer at once, except for
    /// `RestoreAll`: it takes its own path, which the worker serves before the queue, so it is
    /// never refused.
    fn run_job(&mut self, job: Job) -> End {
        let Some(queues) = &self.queues else {
            return End::Close;
        };
        let job = match job {
            Job::Restore(request) => {
                if !queues.restores.add(request.request_id) {
                    log::warn!("ipc: RestoreAll waiting list full; the restore still runs");
                }
                // A full wake slot means a wake is already waiting.
                return match queues.restore_wake.try_send(()) {
                    Ok(()) | Err(TrySendError::Full(())) => End::Continue,
                    Err(TrySendError::Disconnected(())) => {
                        log::warn!("ipc: the worker thread ended");
                        End::Close
                    }
                };
            }
            other => other,
        };
        match queues.jobs.try_send(job) {
            Ok(()) => End::Continue,
            Err(TrySendError::Full(job)) => match busy_answer(job) {
                Some(frame) => self.send(&frame),
                None => End::Continue,
            },
            Err(TrySendError::Disconnected(_)) => {
                log::warn!("ipc: the worker thread ended");
                End::Close
            }
        }
    }

    /// Starts or changes the streams. Waiting events of the old plan are sent first.
    fn subscribe(&mut self, plan: StreamPlan) -> End {
        if !self.batcher.is_empty() && self.flush().is_err() {
            return End::Close;
        }
        if plan.events {
            self.cursor = match plan.from_seq {
                Some(seq) => seq,
                None => lock(&self.shared.events).live_cursor(),
            };
        }
        self.health_sent = None;
        // Research streams are live only: they start at the newest ring entry.
        let ring = raw::global();
        let live = ring.live_cursor();
        self.raw_cursors = plan
            .raw_streams()
            .into_iter()
            .map(|stream| (stream, live))
            .collect();
        if self.raw_cursors.is_empty() {
            ring.set_streaming(false);
            ring.set_waker(None);
        } else {
            // A push of a research entry or a change of research mode wakes this thread, so it
            // blocks while nothing streams.
            ring.set_waker(Some(self.shared.wake_tx.clone()));
        }
        self.plan = Some(plan);
        End::Continue
    }

    /// Sends the new entries of each subscribed research stream as `RawBatch` frames, while
    /// research mode is on. While it is off, the cursors follow the ring so that nothing old is
    /// sent when it turns on.
    fn pump_raw(&mut self) -> Result<(), ()> {
        if self.raw_cursors.is_empty() {
            return Ok(());
        }
        let ring = raw::global();
        // Read at each turn: the turn comes from a research push or reset (a wake), a pushed
        // entry, the end of a push, or a subscribe.
        ring.set_streaming((self.shared.config.raw_streaming)());
        if !ring.streaming() {
            let live = ring.live_cursor();
            for slot in &mut self.raw_cursors {
                slot.1 = live;
            }
            return Ok(());
        }
        for index in 0..self.raw_cursors.len() {
            let Some(&(stream, start)) = self.raw_cursors.get(index) else {
                continue;
            };
            let mut cursor = start;
            for _ in 0..MAX_RAW_BATCHES_PER_POLL {
                // The entries wait in the research ring while the writer is busy.
                if !self.stream_free() {
                    break;
                }
                let read = ring.read(stream, cursor, raw::MAX_BATCH_RECORDS, raw::MAX_BATCH_BYTES);
                let moved = read.next_cursor != cursor;
                cursor = read.next_cursor;
                if !read.records.is_empty() {
                    let batch = RawBatch {
                        stream: stream as i32,
                        records: read.records,
                    };
                    if self.send_stream(&body(frame::Body::RawBatch(batch)), 0) == End::Close {
                        return Err(());
                    }
                }
                if !moved {
                    break;
                }
            }
            if let Some(slot) = self.raw_cursors.get_mut(index) {
                slot.1 = cursor;
            }
        }
        // No throttle window: pushes that come while this turn sends share the one wake slot, so a
        // fast stream makes batches, not one frame per entry, and the thread never spins.
        Ok(())
    }

    /// Reads the events that wait in the ring into the batch and sends the batch. A batch that
    /// is not empty is sent in the same turn: there is no age limit, and the speed of the socket
    /// paces the sends. Drops that wait go out with it, or alone when no event waits.
    fn pump(&mut self) -> Result<(), ()> {
        self.more_pending = false;
        if !self.plan.is_some_and(|plan| plan.events) {
            return Ok(());
        }
        // True while every read of this poll found records: the poll then stopped at its limit.
        // A poll that stops because the writer is busy is not at its limit: the writer wakes
        // this thread when it takes the frame, and the events wait in the ring until then.
        let mut at_limit = true;
        for _ in 0..MAX_RING_READS_PER_POLL {
            if self.batcher.needs_flush_before_read() {
                if !self.stream_free() {
                    at_limit = false;
                    break;
                }
                self.flush()?;
            }
            // One slot stays free for a gap marker.
            let max_records = self.batcher.room().saturating_sub(1);
            // The ring counts payload bytes. The delimiters of a full batch come on top.
            let max_bytes = self
                .batcher
                .byte_room()
                .saturating_sub(BATCH_DELIMITER_RESERVE);
            let read = lock(&self.shared.events).read(self.cursor, max_records, max_bytes);
            if let Some(gap) = read.gap {
                log::info!(
                    "ipc: ring gap from seq {} (oldest kept {:?})",
                    gap.requested_from,
                    gap.oldest_kept
                );
                let marker = gap_event(read.first_ts_elapsed_ns, self.elapsed_ns());
                self.batcher.push(None, marker);
            }
            for (seq, event) in read.events {
                self.batcher.push(Some(seq), event);
            }
            self.cursor = read.next_seq;
            if read.records_seen == 0 {
                at_limit = false;
                break;
            }
            if self.batcher.is_full() {
                if !self.stream_free() {
                    at_limit = false;
                    break;
                }
                self.flush()?;
            }
        }
        self.more_pending = at_limit;
        let has_drops = lock(&self.shared.events).pending_dropped() > 0;
        if (!self.batcher.is_empty() || has_drops) && self.stream_free() {
            self.flush()?;
        }
        Ok(())
    }

    /// Sends the waiting events with the drops not yet reported.
    fn flush(&mut self) -> Result<(), ()> {
        let dropped = lock(&self.shared.events).take_pending_dropped();
        let batch = self.batcher.take(dropped);
        if batch.events.is_empty() && dropped == 0 {
            return Ok(());
        }
        let frame = body(frame::Body::EventBatch(batch));
        match self.send_stream(&frame, dropped) {
            End::Continue => Ok(()),
            End::Close => {
                // The drops were not delivered. Keep them for the next connection.
                lock(&self.shared.events).restore_pending_dropped(dropped);
                Err(())
            }
        }
    }

    /// Sends `Health` on a health subscription: at once after `Subscribe`, and then when a value
    /// in it changed (the ring fill, the dropped total, the authentication rejects or a value
    /// from the health board). No timer.
    fn send_health(&mut self, now: Instant) -> Result<(), ()> {
        if !self.plan.is_some_and(|plan| plan.health) {
            return Ok(());
        }
        // While the writer is busy, the values wait: the next turn after the writer took its
        // frame compares them again.
        if !self.stream_free() {
            return Ok(());
        }
        let rejects = self.shared.auth_rejects.load(Ordering::Relaxed);
        let input = {
            let events = lock(&self.shared.events);
            HealthInput {
                ring_fill_pct: events.fill_pct(),
                dropped_total: events.dropped_total(),
                queue_depth: u32::try_from(events.live_cursor().saturating_sub(self.cursor))
                    .unwrap_or(u32::MAX),
            }
        };
        let mut health = Health {
            uptime_ms: u64::try_from(
                now.saturating_duration_since(self.shared.started)
                    .as_millis(),
            )
            .unwrap_or(u64::MAX),
            ring_fill_pct: input.ring_fill_pct,
            dropped_total: input.dropped_total,
            auth_rejects: rejects,
            ..Health::default()
        };
        // The source runs with no lock held.
        if let Some(extra) = (self.shared.config.health_source)(&input) {
            health.transports = extra.transports;
            health.masks_applied = extra.masks_applied;
            health.remoteproc_state = extra.remoteproc_state;
            health.mask_budget_fallbacks = extra.mask_budget_fallbacks;
            health.diag_flood = extra.diag_flood;
            health.unsupported_requests = extra.unsupported_requests;
        }
        // The uptime and the flood counters change at every look: only the other values decide
        // if a message goes out.
        let key = Health {
            uptime_ms: 0,
            diag_flood: None,
            ..health.clone()
        };
        if self.health_sent.as_ref() == Some(&key) {
            return Ok(());
        }
        self.health_sent = Some(key);
        match self.send_stream(&body(frame::Body::Health(health)), 0) {
            End::Continue => Ok(()),
            End::Close => Err(()),
        }
    }

    /// The drain at shutdown: sends every event in the ring up to the drain time limit, then
    /// `Goodbye`.
    fn drain(&mut self) {
        let start = Instant::now();
        let deadline = start
            .checked_add(self.shared.config.drain_timeout)
            .unwrap_or(start);
        loop {
            let now = Instant::now();
            if now >= deadline {
                log::warn!("ipc: drain time limit reached before the app had every event");
                break;
            }
            if !self.stream_free() {
                // The writer has a frame to write first. It wakes this thread when it takes it.
                if !self.wait_writable(deadline) {
                    return;
                }
                continue;
            }
            let before = self.cursor;
            if self.pump().is_err() {
                return;
            }
            let caught_up = !self.plan.is_some_and(|plan| plan.events)
                || self.cursor >= lock(&self.shared.events).live_cursor();
            if caught_up && self.batcher.is_empty() && self.held.is_none() {
                break;
            }
            if self.cursor == before && self.batcher.is_empty() && self.held.is_none() {
                // The ring gives nothing more (for example a corrupt region at the end).
                break;
            }
        }
        let steps = self.session.goodbye("shutdown");
        let _ = self.apply(steps);
    }

    /// Ends the connection: stops the reader, closes the request queue, marks the connection
    /// closed (`open`), and then waits a bounded time for the worker.
    ///
    /// The connection counts as closed before the worker wait, so an app that restarts during
    /// a long request (a PDC settle, a partition backup) connects again at once instead of
    /// getting `REASON_BUSY`. The new session's worker waits for this worker before its first
    /// handler call, so requests stay in order and writes stay serialised.
    fn finish(&mut self, over: &AtomicBool, worker_done: &Receiver<()>, open: Sender<()>) {
        over.store(true, Ordering::SeqCst);
        // The session ends: the ring map goes to storage now.
        lock(&self.shared.events).sync();
        // Research mode ends with the connection.
        raw::global().set_streaming(false);
        raw::global().set_waker(None);
        // The writer writes what the lanes hold (a last `Goodbye`), then ends. A frame that was
        // not given to it gives its drop count back to the ring.
        if let Some(held) = self.held.take() {
            lock(&self.shared.events).restore_pending_dropped(held.dropped);
        }
        self.lanes = None;
        let now = Instant::now();
        let flush_deadline = now.checked_add(BUSY_WRITE_TIMEOUT).unwrap_or(now);
        if !wait_until(&self.writer.done, flush_deadline) {
            log::info!("ipc: the last frames were not written before the session ended");
        }
        close_socket(&self.stream);
        // Closing both channels lets the worker run a waiting restore and then stop.
        self.queues = None;
        // A new connection may start its session from here on.
        drop(open);
        self.shared.accept_events.notify();
        let now = Instant::now();
        let deadline = now.checked_add(WORKER_EXIT_WAIT).unwrap_or(now);
        if !wait_until(worker_done, deadline) {
            log::warn!("ipc: the worker thread is still busy after the session ended");
        }
    }
}

/// Encodes one frame. `None`, with a log line, when it does not encode.
fn encode(frame: &Frame) -> Option<Vec<u8>> {
    match encode_frame(frame) {
        Ok(bytes) => Some(bytes),
        Err(err) => {
            log::warn!("ipc: cannot encode a frame: {err}");
            None
        }
    }
}

/// True for the frames after which the connection ends.
fn ends_connection(frame: &Frame) -> bool {
    matches!(
        frame.body,
        Some(frame::Body::Goodbye(_) | frame::Body::HelloReject(_))
    )
}

/// The answer to a request that did not fit in the worker queue. Nothing ran.
fn busy_answer(job: Job) -> Option<Frame> {
    match job {
        Job::Command(request) => Some(command_answer(
            request.id,
            command_result::Status::Refused,
            "busy",
        )),
        Job::Write(request) => Some(write_refusal(request.txn_id, write_result::Status::IoError)),
        // A restore never enters the request queue (see `Conn::run_job`), so it is never busy.
        Job::Restore(_) => None,
        // A configuration that does not fit is refused like any other refused profile: the
        // previous profile stays active.
        Job::Configure(_) => Some(command_answer(
            0,
            command_result::Status::Refused,
            "configure_busy",
        )),
        // A subscription report that does not fit is dropped with a log line: the stream itself
        // already changed, only the handler misses the report.
        Job::Subscribed(_) => {
            log::warn!("ipc: request queue full, a set-up report was dropped");
            None
        }
        Job::Probe(request) => Some(probe_answer(request.request_id, ExtStatus::Busy, "busy")),
        Job::Backup(request) => Some(backup_answer(request.request_id, ExtStatus::Busy, "busy")),
        Job::Firewall(request) => {
            Some(firewall_answer(request.request_id, ExtStatus::Busy, "busy"))
        }
        Job::RawRead(request) => Some(raw_read_answer(request.request_id, ExtStatus::Busy, "busy")),
        Job::Qmdl(request) => Some(qmdl_answer(request.request_id, ExtStatus::Busy, "busy")),
        Job::RingReplay(request) => Some(ring_events_answer(
            request.request_id,
            ExtStatus::Busy,
            "busy",
        )),
        Job::RingClear(request) => {
            Some(ext_ack_answer(request.request_id, ExtStatus::Busy, "busy"))
        }
        Job::FileRead(request) => Some(file_read_answer(
            request.request_id,
            ExtStatus::Busy,
            "busy",
        )),
        Job::OfflineDecode(request) => Some(offline_decode_answer(
            request.request_id,
            ExtStatus::Busy,
            "busy",
        )),
        Job::Module(request) => Some(module_answer(request.request_id, ExtStatus::Busy, "busy")),
        Job::System(request) => Some(system_answer(request.request_id, ExtStatus::Busy, "busy")),
        Job::SnapshotBegin(request) => Some(snapshot_status_answer(
            request.request_id,
            ExtStatus::Busy,
            "busy",
        )),
        Job::SnapshotRecord(request) => {
            Some(ext_ack_answer(request.request_id, ExtStatus::Busy, "busy"))
        }
        Job::SnapshotStatus(request) => Some(snapshot_status_answer(
            request.request_id,
            ExtStatus::Busy,
            "busy",
        )),
    }
}

#[cfg(test)]
mod accept_tests {
    use std::io::{Error, ErrorKind};

    use super::is_transient_accept_error;

    #[test]
    fn a_broken_connection_is_transient_and_resource_exhaustion_is_not() {
        assert!(is_transient_accept_error(&Error::from(
            ErrorKind::ConnectionAborted
        )));
        assert!(is_transient_accept_error(&Error::from_raw_os_error(71)));
        // EMFILE and ENFILE need a freed descriptor, so the accept thread waits for one.
        assert!(!is_transient_accept_error(&Error::from_raw_os_error(24)));
        assert!(!is_transient_accept_error(&Error::from_raw_os_error(23)));
        assert!(!is_transient_accept_error(&Error::from_raw_os_error(12)));
    }
}
