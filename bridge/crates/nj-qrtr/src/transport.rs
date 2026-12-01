//! A [`Transport`] that exchanges datagrams with one QRTR server.

use std::time::{Duration, Instant};

use nj_core::{BridgeError, Frame, MAX_FRAME_LEN, Transport};

use crate::control::{ControlPacket, QRTR_PORT_CTRL};
use crate::lookup::DropCounts;
use crate::map::{QrtrAddr, Server};
use crate::socket::{DatagramSocket, SocketFactory};

/// The default time limit for one read.
pub const DEFAULT_READ_TIMEOUT: Duration = Duration::from_secs(5);

/// The longest read time limit. A longer limit is cut to this.
pub const MAX_READ_TIMEOUT: Duration = Duration::from_secs(60);

const NAME: &str = "qrtr";

/// Exchanges datagrams with one server, for example a QMI service on the modem.
///
/// Get the server address from a lookup or the watcher just before you open the transport.
/// After the transport returns [`BridgeError::Closed`], the server is gone: look it up again,
/// because a restarted modem uses new ports.
pub struct QrtrTransport {
    factory: SocketFactory,
    peer: QrtrAddr,
    /// The time limit of one read. `None`: no limit, the read ends with a datagram or the waker.
    read_timeout: Option<Duration>,
    sock: Option<Box<dyn DatagramSocket>>,
    buf: Vec<u8>,
    drops: DropCounts,
}

impl std::fmt::Debug for QrtrTransport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("QrtrTransport")
            .field("peer", &self.peer)
            .field("read_timeout", &self.read_timeout)
            .field("open", &self.sock.is_some())
            .field("drops", &self.drops)
            .finish_non_exhaustive()
    }
}

impl QrtrTransport {
    /// Makes a closed transport for `server`.
    ///
    /// # Errors
    /// [`BridgeError::Unsupported`] when the server address is the name service control port
    /// or the broadcast node. Control packets go only through lookup and the watcher.
    pub fn new(
        server: &Server,
        factory: SocketFactory,
        read_timeout: Duration,
    ) -> Result<Self, BridgeError> {
        if server.port == QRTR_PORT_CTRL || server.node == crate::control::QRTR_NODE_BCAST {
            return Err(BridgeError::Unsupported {
                what: "qrtr transport to the control port or broadcast node",
            });
        }
        Ok(Self {
            factory,
            peer: server.addr(),
            read_timeout: Some(read_timeout.min(MAX_READ_TIMEOUT)),
            sock: None,
            buf: Vec::new(),
            drops: DropCounts::default(),
        })
    }

    /// The address of the server.
    pub fn peer(&self) -> QrtrAddr {
        self.peer
    }

    /// The datagrams that reads dropped.
    pub fn drops(&self) -> DropCounts {
        self.drops
    }

    /// True when a control packet from `from_node` tells that the peer is gone.
    fn peer_gone(&self, packet: &ControlPacket, from_node: u32) -> bool {
        match *packet {
            ControlPacket::DelServer(body) => QrtrAddr::new(body.node, body.port) == self.peer,
            ControlPacket::DelClient { node, port } => QrtrAddr::new(node, port) == self.peer,
            ControlPacket::Bye => from_node == self.peer.node,
            _ => false,
        }
    }
}

fn bump(count: &mut u64) {
    *count = count.saturating_add(1);
}

impl Transport for QrtrTransport {
    fn name(&self) -> &'static str {
        NAME
    }

    fn set_read_limit(&mut self, limit: Option<Duration>) {
        self.read_timeout = limit.map(|l| l.min(MAX_READ_TIMEOUT));
    }

    fn waker(&self) -> Option<nj_core::WakeFn> {
        self.sock.as_ref().and_then(|sock| sock.waker())
    }

    /// Opens a new socket. Does nothing when the transport is open already.
    fn open(&mut self) -> Result<(), BridgeError> {
        if self.sock.is_some() {
            return Ok(());
        }
        let sock = (self.factory)()?;
        if self.buf.len() != MAX_FRAME_LEN {
            self.buf = vec![0_u8; MAX_FRAME_LEN];
        }
        self.sock = Some(sock);
        Ok(())
    }

    /// Reads the next datagram from the server.
    ///
    /// Datagrams from other senders, empty datagrams and datagrams longer than 64 KiB are
    /// dropped and counted. A `DEL_SERVER` or `DEL_CLIENT` for the peer, or a `BYE` from the
    /// peer node, sent from the control port, returns [`BridgeError::Closed`]. Returns
    /// [`BridgeError::Timeout`] when no datagram from the server comes in the read time limit.
    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        let limit = self.read_timeout;
        let limit_ms = limit.map_or(0, |l| u64::try_from(l.as_millis()).unwrap_or(u64::MAX));
        let deadline = limit.and_then(|l| Instant::now().checked_add(l));
        let timed_out = || BridgeError::Timeout {
            op: "qrtr read",
            limit_ms,
        };
        // A limit of zero polls once: the socket answers at once with a queued datagram or a
        // timeout.
        let mut polled = false;
        loop {
            // With no limit the read waits for a datagram or the waker.
            let remaining = match (limit, deadline) {
                (None, _) => None,
                (Some(_), Some(d)) => Some(d.saturating_duration_since(Instant::now())),
                (Some(_), None) => Some(Duration::ZERO),
            };
            if remaining.is_some_and(|r| r.is_zero()) && polled {
                return Err(timed_out());
            }
            polled = true;
            let sock = self
                .sock
                .as_mut()
                .ok_or(BridgeError::NotOpen { name: NAME })?;
            let result = match remaining {
                Some(left) => sock.recv_from(&mut self.buf, left),
                None => sock.recv_until(&mut self.buf, None),
            };
            let received = match result {
                Ok(r) => r,
                Err(BridgeError::Timeout { .. }) => return Err(timed_out()),
                Err(e) => return Err(e),
            };
            if received.truncated || received.len > MAX_FRAME_LEN {
                bump(&mut self.drops.oversized);
                continue;
            }
            let Some(bytes) = self.buf.get(..received.len) else {
                bump(&mut self.drops.short);
                continue;
            };
            if received.from != Some(self.peer) {
                if let Some(from) = received.from.filter(|a| a.port == QRTR_PORT_CTRL)
                    && let Ok(packet) = ControlPacket::decode(bytes)
                    && self.peer_gone(&packet, from.node)
                {
                    return Err(BridgeError::Closed { name: NAME });
                }
                bump(&mut self.drops.foreign);
                continue;
            }
            if bytes.is_empty() {
                bump(&mut self.drops.short);
                continue;
            }
            frame.extend(bytes)?;
            frame.set_received_ns(received.received_ns);
            return Ok(());
        }
    }

    /// Sends one frame to the server. Refuses an empty frame.
    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        let sock = self
            .sock
            .as_mut()
            .ok_or(BridgeError::NotOpen { name: NAME })?;
        if frame.is_empty() {
            return Err(BridgeError::Malformed {
                what: "qrtr frame",
                detail: "empty frame",
            });
        }
        sock.send_to(frame.bytes(), self.peer)
    }

    /// Closes the socket. Safe to call more than one time.
    fn close(&mut self) -> Result<(), BridgeError> {
        self.sock = None;
        Ok(())
    }
}
