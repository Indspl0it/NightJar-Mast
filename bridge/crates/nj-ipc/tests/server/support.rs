//! Test harness: a server on a unique abstract socket, a ring in a temporary folder, test
//! authenticators, a recording handler and a protocol client.

use std::collections::VecDeque;
use std::error::Error;
use std::fs;
use std::io::{ErrorKind, Read, Write};
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use nj_ipc::limits::{IDENTIFIER_SALT_BYTES, MIN_API_LEVEL};
use nj_ipc::server::abstract_addr;
use nj_ipc::{
    Authenticate, AuthenticatedPeer, ConfigureRefusal, DrainReport, FrameDecoder, IpcServer,
    ListenAddr, Rejected, RequestHandler, Restorer, ServerConfig, decode_body, encode_frame,
};
use nj_proto::v1::{
    Command, CommandResult, Configure, EventBatch, ExtStatus, FileRead, FileReadResult, Frame,
    GenericEvent, Hello, HelloAck, NormalizedEvent, OfflineDecodeRequest, OfflineDecodeResult,
    ProbeRequest, ProbeResult, RestoreAll, RestoreReport, StreamKind, Subscribe, WriteRequest,
    WriteResult, command_result, frame, normalized_event, write_result,
};
use nj_ringbuf::ring::{Ring, RingConfig};

pub type TestResult = Result<(), Box<dyn Error>>;
pub type AnyResult<T> = Result<T, Box<dyn Error>>;

/// The certificate pin of the test server.
pub const TEST_PIN: [u8; 32] = [0xBA; 32];

/// Ring size of most tests (1 MiB).
pub const RING_BYTES: u64 = 1_048_576;

/// A long wait for one expected frame.
pub const WAIT: Duration = Duration::from_secs(10);

/// A folder under the Cargo temporary folder. Removed on drop.
pub struct TempDir(PathBuf);

impl TempDir {
    pub fn new(tag: &str) -> AnyResult<Self> {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("nj-ipc-{tag}-{}-{n}", std::process::id()));
        fs::create_dir_all(&path)?;
        Ok(Self(path))
    }

    pub fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

/// A unique abstract socket name for one test.
pub fn socket_name(tag: &str) -> String {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("nj-ipc-test-{tag}-{}-{n}", std::process::id())
}

/// The UID of this test process, from `SO_PEERCRED` of a socket pair.
pub fn own_uid() -> AnyResult<u32> {
    let (a, _b) = UnixStream::pair()?;
    Ok(nj_peerauth::peer_credentials(&a)?.uid)
}

/// Accepts a peer when its UID is `uid`, unless `reject` is set. Reads nothing.
pub struct TestAuth {
    pub uid: u32,
    pub reject: Arc<AtomicBool>,
}

impl Authenticate for TestAuth {
    fn authenticate(&self, stream: UnixStream) -> Result<AuthenticatedPeer, Rejected> {
        if self.reject.load(Ordering::SeqCst) {
            drop(stream);
            return Err(Rejected {
                reason: "test_reject",
            });
        }
        match nj_peerauth::check_peer_uid(stream, self.uid) {
            Ok((stream, cred)) => Ok(AuthenticatedPeer {
                stream,
                uid: cred.uid,
            }),
            Err(reject) => Err(Rejected {
                reason: reject.reason(),
            }),
        }
    }
}

/// Records every handler call and answers with success.
#[derive(Clone, Default)]
pub struct Recorder {
    pub calls: Arc<Mutex<Vec<String>>>,
    /// While set, `command` waits (at most [`WAIT`]), so the worker stays busy.
    pub hold: Arc<AtomicBool>,
    /// True: the handler gives the server a restorer, so restores run on their own thread.
    pub own_restorer: bool,
    /// Count of journal steps (write or restore) that run now.
    pub active: Arc<AtomicUsize>,
    /// Set when two journal steps ran at the same time.
    pub overlap: Arc<AtomicBool>,
}

/// The restorer of a [`Recorder`].
pub struct RecorderRestorer {
    recorder: Recorder,
}

impl Recorder {
    /// Runs a journal step of `pause` and notes an overlap with another journal step.
    fn journal_step(&self, pause: Duration) {
        if self.active.fetch_add(1, Ordering::SeqCst) != 0 {
            self.overlap.store(true, Ordering::SeqCst);
        }
        std::thread::sleep(pause);
        self.active.fetch_sub(1, Ordering::SeqCst);
    }
}

impl Restorer for RecorderRestorer {
    fn restore_all(&self, request: &RestoreAll) -> RestoreReport {
        self.recorder
            .note(format!("restorer:{}", request.request_id));
        self.recorder.journal_step(Duration::from_millis(30));
        RestoreReport::default()
    }
}

impl Recorder {
    pub fn calls(&self) -> Vec<String> {
        self.calls.lock().map(|c| c.clone()).unwrap_or_default()
    }

    fn note(&self, call: String) {
        if let Ok(mut calls) = self.calls.lock() {
            calls.push(call);
        }
    }
}

impl RequestHandler for Recorder {
    fn configure(&mut self, request: &Configure) -> Result<(), ConfigureRefusal> {
        self.note(format!("configure:{}", request.app_uid));
        if request.profile_bytes == b"bad" {
            return Err(ConfigureRefusal {
                status: command_result::Status::Refused,
                error_code: "profile_signature_invalid",
            });
        }
        Ok(())
    }

    fn subscribed(&mut self, request: &Subscribe) {
        self.note(format!("subscribed:{:?}", request.from_seq));
    }

    fn session_started(&mut self) {
        self.note("session_started".to_owned());
    }

    fn session_ended(&mut self) {
        self.note("session_ended".to_owned());
    }

    fn command(&mut self, request: &Command) -> CommandResult {
        self.note(format!("command:{}", request.id));
        let start = Instant::now();
        while self.hold.load(Ordering::SeqCst) && start.elapsed() < WAIT {
            std::thread::sleep(Duration::from_millis(5));
        }
        CommandResult {
            // A wrong id: the server must replace it with the request id.
            id: 0,
            status: command_result::Status::Ok as i32,
            ..CommandResult::default()
        }
    }

    fn restorer(&self) -> Option<Arc<dyn Restorer>> {
        self.own_restorer.then(|| {
            Arc::new(RecorderRestorer {
                recorder: self.clone(),
            }) as Arc<dyn Restorer>
        })
    }

    fn file_read(&mut self, request: &FileRead) -> FileReadResult {
        self.note(format!("file_read:{}", request.path));
        FileReadResult {
            // A wrong id: the server must replace it with the request id.
            request_id: 0,
            status: ExtStatus::Ok as i32,
            data: vec![7, 8, 9],
            file_size: 3,
            eof: true,
            ..FileReadResult::default()
        }
    }

    fn offline_decode(&mut self, request: &OfflineDecodeRequest) -> Vec<OfflineDecodeResult> {
        self.note(format!("offline:{}:{}", request.request_id, request.index));
        let part = |last| OfflineDecodeResult {
            request_id: 0,
            status: ExtStatus::Ok as i32,
            last,
            ..OfflineDecodeResult::default()
        };
        vec![part(false), part(true)]
    }

    fn write(&mut self, request: &WriteRequest) -> WriteResult {
        self.note(format!("write:{}", request.txn_id));
        self.journal_step(Duration::from_millis(30));
        WriteResult {
            txn_id: 0,
            status: write_result::Status::Written as i32,
            ..WriteResult::default()
        }
    }

    fn restore_all(&mut self, request: &RestoreAll) -> RestoreReport {
        self.note(format!("restore:{}", request.request_id));
        RestoreReport::default()
    }

    // `backup` keeps the default body, so the tests also see the default answer.
    fn probe(&mut self, request: &ProbeRequest) -> ProbeResult {
        self.note(format!(
            "probe:{}:{}",
            request.request_id, request.timeout_ms
        ));
        ProbeResult {
            // A wrong id: the server must replace it with the request id.
            request_id: 0,
            status: ExtStatus::Ok as i32,
            ..ProbeResult::default()
        }
    }
}

fn test_clock() -> i64 {
    1_000
}

/// A running server with its ring folder. The server stops before the folder goes.
pub struct Harness {
    pub server: Option<IpcServer>,
    pub name: String,
    pub uid: u32,
    pub recorder: Recorder,
    pub reject: Arc<AtomicBool>,
    _dir: TempDir,
}

impl Harness {
    pub fn start(tag: &str) -> AnyResult<Self> {
        Self::start_with(tag, RING_BYTES)
    }

    pub fn start_with(tag: &str, ring_bytes: u64) -> AnyResult<Self> {
        Self::start_configured(tag, ring_bytes, |_| {})
    }

    /// Starts a server after `change` adjusted its configuration.
    pub fn start_configured(
        tag: &str,
        ring_bytes: u64,
        change: impl FnOnce(&mut ServerConfig),
    ) -> AnyResult<Self> {
        Self::start_recorder(tag, ring_bytes, Recorder::default(), change)
    }

    /// Starts a server whose handler gives the server a restorer.
    pub fn start_with_restorer(tag: &str) -> AnyResult<Self> {
        let recorder = Recorder {
            own_restorer: true,
            ..Recorder::default()
        };
        Self::start_recorder(tag, RING_BYTES, recorder, |_| {})
    }

    fn start_recorder(
        tag: &str,
        ring_bytes: u64,
        recorder: Recorder,
        change: impl FnOnce(&mut ServerConfig),
    ) -> AnyResult<Self> {
        let dir = TempDir::new(tag)?;
        let (ring, _) = Ring::open(dir.path(), RingConfig::with_capacity_bytes(ring_bytes)?)?;
        let name = socket_name(tag);
        let uid = own_uid()?;
        let reject = Arc::new(AtomicBool::new(false));
        let listen = ListenAddr::Abstract(name.clone());
        let mut config = ServerConfig::new(listen, TEST_PIN, test_clock);
        config.drain_timeout = Duration::from_secs(5);
        change(&mut config);
        let auth = TestAuth {
            uid,
            reject: Arc::clone(&reject),
        };
        let server = IpcServer::start(config, ring, Box::new(recorder.clone()), Box::new(auth))?;
        Ok(Self {
            server: Some(server),
            name,
            uid,
            recorder,
            reject,
            _dir: dir,
        })
    }

    pub fn server(&self) -> AnyResult<&IpcServer> {
        self.server.as_ref().ok_or_else(|| "server stopped".into())
    }

    pub fn publish_range(&self, seqs: std::ops::RangeInclusive<u64>) -> TestResult {
        let server = self.server()?;
        for seq in seqs {
            server.publish(&event(seq))?;
        }
        Ok(())
    }

    pub fn shutdown(&mut self) -> AnyResult<DrainReport> {
        let server = self.server.take().ok_or("server stopped")?;
        Ok(server.shutdown())
    }

    pub fn connect(&self) -> AnyResult<Client> {
        Client::connect(&self.name)
    }

    /// Waits until the server has no session.
    pub fn wait_no_session(&self) -> TestResult {
        let deadline = Instant::now().checked_add(WAIT).ok_or("time overflow")?;
        while self.server()?.has_session() {
            if Instant::now() >= deadline {
                return Err("the session did not end".into());
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        Ok(())
    }
}

/// A small event whose own `seq` field is `seq`.
pub fn event(seq: u64) -> NormalizedEvent {
    NormalizedEvent {
        seq,
        ts_elapsed_ns: i64::try_from(seq).unwrap_or(i64::MAX),
        sim: 0,
        backend: "qualcomm".to_owned(),
        body: Some(normalized_event::Body::GenericEvent(GenericEvent {
            r#type: "test".to_owned(),
            ..GenericEvent::default()
        })),
        ..NormalizedEvent::default()
    }
}

pub fn wrap(body: frame::Body) -> Frame {
    Frame { body: Some(body) }
}

pub fn hello(api_level: u32) -> Frame {
    wrap(frame::Body::Hello(Hello {
        api_level,
        identifier_salt: vec![7; IDENTIFIER_SALT_BYTES],
        ..Hello::default()
    }))
}

pub fn configure(uid: u32) -> Frame {
    wrap(frame::Body::Configure(Configure {
        profile_bytes: vec![1],
        profile_sig: vec![0; 64],
        app_uid: uid,
        cert_pin: TEST_PIN.to_vec(),
        ..Configure::default()
    }))
}

pub fn subscribe(streams: &[StreamKind], from_seq: Option<u64>) -> Frame {
    wrap(frame::Body::Subscribe(Subscribe {
        streams: streams.iter().map(|s| *s as i32).collect(),
        from_seq,
        ..Subscribe::default()
    }))
}

/// A protocol client.
pub struct Client {
    stream: UnixStream,
    decoder: FrameDecoder,
    pending: VecDeque<Frame>,
    closed: bool,
}

impl Client {
    pub fn connect(name: &str) -> AnyResult<Self> {
        let stream = UnixStream::connect_addr(&abstract_addr(name)?)?;
        stream.set_read_timeout(Some(Duration::from_millis(50)))?;
        stream.set_write_timeout(Some(WAIT))?;
        Ok(Self {
            stream,
            decoder: FrameDecoder::new(),
            pending: VecDeque::new(),
            closed: false,
        })
    }

    pub fn send(&mut self, frame: &Frame) -> TestResult {
        self.stream.write_all(&encode_frame(frame)?)?;
        Ok(())
    }

    pub fn send_raw(&mut self, bytes: &[u8]) -> TestResult {
        self.stream.write_all(bytes)?;
        Ok(())
    }

    /// The next frame, or `None` when the server closed the connection. Fails after `timeout`.
    pub fn recv(&mut self, timeout: Duration) -> AnyResult<Option<Frame>> {
        let deadline = Instant::now().checked_add(timeout).ok_or("time overflow")?;
        let mut buf = vec![0_u8; 65_536];
        loop {
            if let Some(frame) = self.pending.pop_front() {
                return Ok(Some(frame));
            }
            if self.closed {
                return Ok(None);
            }
            if Instant::now() >= deadline {
                return Err("no frame before the time limit".into());
            }
            match self.stream.read(&mut buf) {
                Ok(0) => self.closed = true,
                Ok(n) => {
                    let mut input = buf.get(..n).ok_or("read past the buffer")?;
                    while let Some(body) = self.decoder.next_body(&mut input)? {
                        self.pending.push_back(decode_body(&body)?);
                    }
                }
                Err(err) if matches!(err.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {}
                Err(err) if err.kind() == ErrorKind::ConnectionReset => self.closed = true,
                Err(err) => return Err(err.into()),
            }
        }
    }

    /// The next frame that is not a `Heartbeat` or `Health`.
    pub fn recv_message(&mut self, timeout: Duration) -> AnyResult<Option<Frame>> {
        loop {
            match self.recv(timeout)? {
                Some(Frame {
                    body: Some(frame::Body::Heartbeat(_) | frame::Body::Health(_)),
                }) => continue,
                other => return Ok(other),
            }
        }
    }

    /// The next `EventBatch`, skipping heartbeats and health.
    pub fn recv_batch(&mut self, timeout: Duration) -> AnyResult<EventBatch> {
        match self.recv_message(timeout)? {
            Some(Frame {
                body: Some(frame::Body::EventBatch(batch)),
            }) => Ok(batch),
            other => Err(format!("expected EventBatch, got {other:?}").into()),
        }
    }

    /// Hello, Configure, Subscribe(EVENTS). Returns the `HelloAck`.
    pub fn setup(&mut self, uid: u32, from_seq: Option<u64>) -> AnyResult<HelloAck> {
        self.send(&hello(MIN_API_LEVEL))?;
        let ack = match self.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::HelloAck(ack)),
            }) => ack,
            other => return Err(format!("expected HelloAck, got {other:?}").into()),
        };
        self.send(&configure(uid))?;
        self.send(&subscribe(&[StreamKind::Events], from_seq))?;
        Ok(ack)
    }

    /// Reads batches until `count` ring events arrived. Returns the batches.
    pub fn collect_events(&mut self, count: usize) -> AnyResult<Vec<EventBatch>> {
        let mut batches = Vec::new();
        let mut seen = 0_usize;
        while seen < count {
            let batch = self.recv_batch(WAIT)?;
            seen = seen.saturating_add(batch.events.len());
            batches.push(batch);
        }
        Ok(batches)
    }

    /// True when the server closed the connection within `timeout`, after any frames.
    pub fn is_closed_within(&mut self, timeout: Duration) -> AnyResult<bool> {
        let deadline = Instant::now().checked_add(timeout).ok_or("time overflow")?;
        loop {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Ok(false);
            }
            match self.recv(left) {
                Ok(None) => return Ok(true),
                Ok(Some(_)) => {}
                Err(_) => return Ok(false),
            }
        }
    }
}

/// The `seq` fields of the events in the batches, gap markers excluded.
pub fn event_seqs(batches: &[EventBatch]) -> Vec<u64> {
    batches
        .iter()
        .flat_map(|b| b.events.iter())
        .filter(|e| !matches!(e.body, Some(normalized_event::Body::MonitoringGap(_))))
        .map(|e| e.seq)
        .collect()
}
