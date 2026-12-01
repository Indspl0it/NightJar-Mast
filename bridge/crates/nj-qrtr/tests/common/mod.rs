//! An in-memory QRTR network for tests, and the reference byte sequences.
//!
//! The byte sequences are what `struct.pack("<5I", ...)` gives in the reference Python client.

// Each test file uses a different part of this module.
#![allow(dead_code)]

use std::collections::VecDeque;
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender, channel};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use nj_core::BridgeError;
use nj_qrtr::{DatagramSocket, QRTR_PORT_CTRL, QrtrAddr, Received, SocketFactory};

/// The local node of the fake socket, the same fallback as the reference client.
pub const LOCAL_NODE: u32 = 1;
/// The local port of the fake socket.
pub const LOCAL_PORT: u32 = 0x4000;
/// The receive time that the fake socket reports.
pub const RECEIVED_NS: i64 = 7_000_000_000;
/// How long the tests wait for one watcher event.
pub const EVENT_WAIT: Duration = Duration::from_secs(5);

/// `struct.pack("<5I", 10, 4097, 0, 0, 0)`: NEW_LOOKUP for DIAG service 4097.
pub const LOOKUP_4097: [u8; 20] = [
    0x0a, 0x00, 0x00, 0x00, 0x01, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00,
];
/// `struct.pack("<5I", 10, 0, 0, 0, 0)`: NEW_LOOKUP for every service.
pub const LOOKUP_ALL: [u8; 20] = [
    0x0a, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00,
];
/// `struct.pack("<5I", 4, 4097, 1, 0, 35)`: NEW_SERVER DIAG MODEM:CMD, version 1, node 0,
/// port 35.
pub const NEW_SERVER_DIAG_CMD: [u8; 20] = [
    0x04, 0x00, 0x00, 0x00, 0x01, 0x10, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x23, 0x00, 0x00, 0x00,
];
/// `struct.pack("<5I", 4, 4097, 3, 0, 38)`: NEW_SERVER DIAG MODEM:DCI_CMD, version 3, node 0,
/// port 38.
pub const NEW_SERVER_DIAG_DCI: [u8; 20] = [
    0x04, 0x00, 0x00, 0x00, 0x01, 0x10, 0x00, 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x26, 0x00, 0x00, 0x00,
];
/// `struct.pack("<5I", 4, 0, 0, 0, 0)`: the reply that ends a lookup.
pub const NEW_SERVER_END: [u8; 20] = [
    0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00,
];
/// `struct.pack("<5I", 5, 4097, 1, 0, 35)`: DEL_SERVER DIAG MODEM:CMD on port 35.
pub const DEL_SERVER_DIAG_CMD: [u8; 20] = [
    0x05, 0x00, 0x00, 0x00, 0x01, 0x10, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x23, 0x00, 0x00, 0x00,
];
/// `struct.pack("<5I", 11, 4097, 0, 0, 0)`: DEL_LOOKUP for DIAG service 4097.
pub const DEL_LOOKUP_4097: [u8; 20] = [
    0x0b, 0x00, 0x00, 0x00, 0x01, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00,
];
/// `struct.pack("<5I", 4, 3, 0x101, 0, 41)`: NEW_SERVER NAS, version 1, instance 1, port 41.
pub const NEW_SERVER_NAS_INST1: [u8; 20] = [
    0x04, 0x00, 0x00, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x29, 0x00, 0x00, 0x00,
];

/// The address of the name service as the fake socket sees it.
pub fn ns_addr() -> QrtrAddr {
    QrtrAddr::new(LOCAL_NODE, QRTR_PORT_CTRL)
}

/// Packs five words little-endian, the same as `struct.pack("<5I", ...)`.
pub fn pack5(words: [u32; 5]) -> Vec<u8> {
    words.iter().flat_map(|w| w.to_le_bytes()).collect()
}

/// One thing that the fake socket returns from a receive.
#[derive(Debug)]
pub enum Step {
    /// One datagram.
    Datagram {
        bytes: Vec<u8>,
        from: Option<QrtrAddr>,
    },
    /// A receive error.
    Fail(BridgeError),
}

/// A datagram from the name service.
pub fn from_ns(bytes: &[u8]) -> Step {
    Step::Datagram {
        bytes: bytes.to_vec(),
        from: Some(ns_addr()),
    }
}

/// A datagram from another address, or from no valid address.
pub fn from_addr(bytes: &[u8], from: Option<QrtrAddr>) -> Step {
    Step::Datagram {
        bytes: bytes.to_vec(),
        from,
    }
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The shared state of the fake network. All sockets that one factory makes share it.
pub struct FakeNet {
    local_node: u32,
    feed: Mutex<Sender<Step>>,
    inbox: Mutex<Receiver<Step>>,
    sent: Mutex<Vec<(Vec<u8>, QrtrAddr)>>,
    opens: Mutex<usize>,
    open_failures: Mutex<usize>,
    send_failures: Mutex<usize>,
    private_replies: Mutex<VecDeque<Vec<Step>>>,
}

impl FakeNet {
    /// A network whose sockets report `LOCAL_NODE`.
    pub fn new() -> Arc<Self> {
        Self::with_local_node(LOCAL_NODE)
    }

    /// A network whose sockets report `local_node`.
    pub fn with_local_node(local_node: u32) -> Arc<Self> {
        let (feed, inbox) = channel();
        Arc::new(Self {
            local_node,
            feed: Mutex::new(feed),
            inbox: Mutex::new(inbox),
            sent: Mutex::new(Vec::new()),
            opens: Mutex::new(0),
            open_failures: Mutex::new(0),
            send_failures: Mutex::new(0),
            private_replies: Mutex::new(VecDeque::new()),
        })
    }

    /// Queues one step for the next receive.
    pub fn push(&self, step: Step) {
        // The receiver lives in self, so the send cannot fail.
        let _ignored = lock(&self.feed).send(step);
    }

    /// Queues several steps in order.
    pub fn push_all(&self, steps: Vec<Step>) {
        for step in steps {
            self.push(step);
        }
    }

    /// Every datagram that sockets sent, in order, with its destination.
    pub fn sent(&self) -> Vec<(Vec<u8>, QrtrAddr)> {
        lock(&self.sent).clone()
    }

    /// The number of sockets that opened.
    pub fn opens(&self) -> usize {
        *lock(&self.opens)
    }

    /// Makes the next `n` socket opens fail.
    pub fn fail_opens(&self, n: usize) {
        *lock(&self.open_failures) = n;
    }

    /// Makes the next `n` sends fail.
    pub fn fail_sends(&self, n: usize) {
        *lock(&self.send_failures) = n;
    }

    /// Queues a private reply list. The next socket that sends `NEW_LOOKUP` takes it and from
    /// then on reads only that list, not the shared queue. This models a second socket, for
    /// example a re-sync lookup, next to the persistent one.
    pub fn push_private_replies(&self, steps: Vec<Step>) {
        lock(&self.private_replies).push_back(steps);
    }

    /// Opens a socket directly.
    pub fn socket(self: &Arc<Self>) -> Result<FakeSocket, BridgeError> {
        {
            let mut failures = lock(&self.open_failures);
            if *failures > 0 {
                *failures = failures.saturating_sub(1);
                return Err(BridgeError::Io {
                    op: "fake open",
                    source: std::io::Error::other("open refused"),
                });
            }
        }
        let mut opens = lock(&self.opens);
        *opens = opens.saturating_add(1);
        Ok(FakeSocket {
            net: Arc::clone(self),
            private: None,
        })
    }

    /// A factory that opens sockets on this network.
    pub fn factory(self: &Arc<Self>) -> SocketFactory {
        let net = Arc::clone(self);
        Arc::new(move || {
            let sock = net.socket()?;
            Ok(Box::new(sock) as Box<dyn DatagramSocket>)
        })
    }
}

/// One socket on the fake network.
pub struct FakeSocket {
    net: Arc<FakeNet>,
    private: Option<VecDeque<Step>>,
}

impl DatagramSocket for FakeSocket {
    fn local_addr(&self) -> QrtrAddr {
        QrtrAddr::new(self.net.local_node, LOCAL_PORT)
    }

    fn send_to(&mut self, bytes: &[u8], to: QrtrAddr) -> Result<(), BridgeError> {
        {
            let mut failures = lock(&self.net.send_failures);
            if *failures > 0 {
                *failures = failures.saturating_sub(1);
                return Err(BridgeError::Closed { name: "fake" });
            }
        }
        let is_lookup = bytes.first() == Some(&10);
        if is_lookup && self.private.is_none() {
            self.private = lock(&self.net.private_replies)
                .pop_front()
                .map(VecDeque::from);
        }
        lock(&self.net.sent).push((bytes.to_vec(), to));
        Ok(())
    }

    fn recv_from(&mut self, buf: &mut [u8], timeout: Duration) -> Result<Received, BridgeError> {
        if let Some(private) = self.private.as_mut() {
            return match private.pop_front() {
                Some(step) => deliver(step, buf),
                None => {
                    std::thread::sleep(timeout.min(Duration::from_millis(20)));
                    Err(BridgeError::Timeout {
                        op: "fake recv",
                        limit_ms: 0,
                    })
                }
            };
        }
        let step = match lock(&self.net.inbox).recv_timeout(timeout) {
            Ok(step) => step,
            Err(RecvTimeoutError::Timeout) => {
                return Err(BridgeError::Timeout {
                    op: "fake recv",
                    limit_ms: 0,
                });
            }
            Err(RecvTimeoutError::Disconnected) => {
                return Err(BridgeError::Closed { name: "fake" });
            }
        };
        deliver(step, buf)
    }
}

fn deliver(step: Step, buf: &mut [u8]) -> Result<Received, BridgeError> {
    match step {
        Step::Fail(e) => Err(e),
        Step::Datagram { bytes, from } => {
            let n = bytes.len().min(buf.len());
            if let (Some(dst), Some(src)) = (buf.get_mut(..n), bytes.get(..n)) {
                dst.copy_from_slice(src);
            }
            let truncated = bytes.len() > buf.len();
            Ok(Received::new(n, truncated, from, RECEIVED_NS))
        }
    }
}
