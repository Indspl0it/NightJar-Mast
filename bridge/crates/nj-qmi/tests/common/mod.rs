//! Test helpers: a scripted transport that answers like the modem, and the golden frames.
//!
//! The golden frames in `golden/qmi_frames.txt` were built with the request packing and the
//! TLV parser of the reference QMI probe. All values are synthetic.

// Each test file uses a different part of this module.
#![allow(dead_code)]

use std::collections::VecDeque;
use std::error::Error;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use nj_core::{BridgeError, Frame, Transport};

/// The error type of the test helpers and tests.
pub type TestError = Box<dyn Error>;

/// The result type of every test.
pub type TestResult = Result<(), TestError>;

/// The receive time that the fake transport reports.
pub const RECEIVED_NS: i64 = 5_000_000_000;

/// The error of a call that must fail. Returns an error when the call succeeded.
pub fn err_of<T: std::fmt::Debug, E>(result: Result<T, E>) -> Result<E, TestError> {
    match result {
        Ok(value) => Err(format!("expected an error, got {value:?}").into()),
        Err(e) => Ok(e),
    }
}

/// Locks any test mutex, also after a panic in another test thread.
pub fn hold<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

const GOLDEN: &str = include_str!("../golden/qmi_frames.txt");

/// What the fake transport returns on one read.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Step {
    /// One datagram from the service.
    Bytes(Vec<u8>),
    /// No datagram in the read time limit.
    Timeout,
    /// The service left, for example a modem restart.
    Closed,
    /// An operating-system error.
    Io,
}

/// Makes the replies for one written request.
pub type Responder = Box<dyn FnMut(&[u8]) -> Vec<Step> + Send>;

/// The state that the test keeps after the transport moves into the client.
#[derive(Debug, Default)]
pub struct Shared {
    /// The queued reads.
    pub reads: VecDeque<Step>,
    /// Every frame written, in order.
    pub writes: Vec<Vec<u8>>,
    /// The number of `open` calls.
    pub opens: usize,
    /// The number of `close` calls.
    pub closes: usize,
    /// The number of writes that still fail.
    pub fail_writes: usize,
    /// The read limits that the client set before each read, in order.
    pub limits: Vec<Option<std::time::Duration>>,
}

/// Locks the shared state, also after a panic in another test thread.
pub fn lock(shared: &Mutex<Shared>) -> MutexGuard<'_, Shared> {
    shared.lock().unwrap_or_else(PoisonError::into_inner)
}

/// A scripted transport.
pub struct FakeTransport {
    shared: Arc<Mutex<Shared>>,
    responder: Option<Responder>,
    open: bool,
}

impl FakeTransport {
    /// A transport that only returns the reads that the test queues.
    pub fn new() -> (Self, Arc<Mutex<Shared>>) {
        let shared = Arc::new(Mutex::new(Shared::default()));
        let transport = Self {
            shared: Arc::clone(&shared),
            responder: None,
            open: false,
        };
        (transport, shared)
    }

    /// A transport that also queues the responder's replies after each write.
    pub fn with_responder(responder: Responder) -> (Self, Arc<Mutex<Shared>>) {
        let (mut transport, shared) = Self::new();
        transport.responder = Some(responder);
        (transport, shared)
    }
}

impl Transport for FakeTransport {
    fn name(&self) -> &'static str {
        "fake"
    }

    fn set_read_limit(&mut self, limit: Option<std::time::Duration>) {
        lock(&self.shared).limits.push(limit);
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        let mut s = lock(&self.shared);
        s.opens = s.opens.saturating_add(1);
        self.open = true;
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        if !self.open {
            return Err(BridgeError::NotOpen { name: "fake" });
        }
        let step = lock(&self.shared).reads.pop_front();
        match step {
            None | Some(Step::Timeout) => Err(BridgeError::Timeout {
                op: "fake read",
                limit_ms: 0,
            }),
            Some(Step::Bytes(bytes)) => {
                frame.extend(&bytes)?;
                frame.set_received_ns(RECEIVED_NS);
                Ok(())
            }
            Some(Step::Closed) => Err(BridgeError::Closed { name: "fake" }),
            Some(Step::Io) => Err(BridgeError::io(
                "fake read",
                std::io::Error::other("fake failure"),
            )),
        }
    }

    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        if !self.open {
            return Err(BridgeError::NotOpen { name: "fake" });
        }
        {
            let mut s = lock(&self.shared);
            if s.fail_writes > 0 {
                s.fail_writes = s.fail_writes.saturating_sub(1);
                return Err(BridgeError::io(
                    "fake write",
                    std::io::Error::other("fake failure"),
                ));
            }
            s.writes.push(frame.bytes().to_vec());
        }
        if let Some(responder) = self.responder.as_mut() {
            let steps = responder(frame.bytes());
            lock(&self.shared).reads.extend(steps);
        }
        Ok(())
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        let mut s = lock(&self.shared);
        s.closes = s.closes.saturating_add(1);
        self.open = false;
        Ok(())
    }
}

/// Queues one read.
pub fn push(shared: &Mutex<Shared>, step: Step) {
    lock(shared).reads.push_back(step);
}

/// Every frame written so far.
pub fn writes(shared: &Mutex<Shared>) -> Vec<Vec<u8>> {
    lock(shared).writes.clone()
}

/// The transaction ID of a request frame.
pub fn request_txn(req: &[u8]) -> Option<u16> {
    Some(u16::from_le_bytes([*req.get(1)?, *req.get(2)?]))
}

/// The message ID of a request frame.
pub fn request_msg_id(req: &[u8]) -> Option<u16> {
    Some(u16::from_le_bytes([*req.get(3)?, *req.get(4)?]))
}

/// A copy of a message frame with another transaction ID.
pub fn with_txn(frame: &[u8], txn: u16) -> Vec<u8> {
    let mut out = frame.to_vec();
    let [lo, hi] = txn.to_le_bytes();
    if let Some(b) = out.get_mut(1) {
        *b = lo;
    }
    if let Some(b) = out.get_mut(2) {
        *b = hi;
    }
    out
}

/// A responder that answers every request with `reply`, with the request's transaction ID.
pub fn echo(reply: Vec<u8>) -> Responder {
    Box::new(move |req: &[u8]| match request_txn(req) {
        Some(txn) => vec![Step::Bytes(with_txn(&reply, txn))],
        None => Vec::new(),
    })
}

/// Decodes a hex string.
pub fn hex(s: &str) -> Option<Vec<u8>> {
    let (pairs, rest) = s.as_bytes().as_chunks::<2>();
    if !rest.is_empty() {
        return None;
    }
    pairs
        .iter()
        .map(|pair| {
            std::str::from_utf8(pair)
                .ok()
                .and_then(|t| u8::from_str_radix(t, 16).ok())
        })
        .collect()
}

/// The fields after `<kind> <name>` on the golden line, or `None`.
fn golden_fields(kind: &str, name: &str) -> Option<Vec<&'static str>> {
    GOLDEN.lines().find_map(|line| {
        let mut parts = line.split_whitespace();
        if parts.next() != Some(kind) || parts.next() != Some(name) {
            return None;
        }
        Some(parts.collect())
    })
}

/// One TLV as `(type, value)`.
pub type TlvPair = (u8, Vec<u8>);

/// The golden frame `name`.
pub fn golden(name: &str) -> Result<Vec<u8>, TestError> {
    golden_fields("frame", name)
        .and_then(|f| f.first().copied().and_then(hex))
        .ok_or_else(|| format!("no golden frame {name}").into())
}

/// The TLVs that the reference parser found in golden frame `name`, in wire order.
pub fn golden_tlvs(name: &str) -> Result<Vec<TlvPair>, TestError> {
    golden_fields("tlvs", name)
        .and_then(|fields| {
            fields
                .into_iter()
                .map(|item| {
                    let (ty, value) = item.split_once(':')?;
                    Some((u8::from_str_radix(ty, 16).ok()?, hex(value)?))
                })
                .collect::<Option<Vec<TlvPair>>>()
        })
        .ok_or_else(|| format!("no golden tlvs {name}").into())
}

/// The result that the reference probe printed for golden frame `name`: `None` for OK, or
/// the error code.
pub fn golden_result(name: &str) -> Result<Option<u16>, TestError> {
    let fields = golden_fields("result", name).ok_or("no golden result")?;
    match fields.as_slice() {
        ["OK"] => Ok(None),
        ["FAIL", code] => Ok(Some(u16::from_str_radix(code, 16)?)),
        _ => Err(format!("bad golden result {name}").into()),
    }
}
