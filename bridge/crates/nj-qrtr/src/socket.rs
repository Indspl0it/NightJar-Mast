//! The datagram socket interface that lookup, the watcher and the transport use.
//!
//! The real socket is [`crate::QrtrSocket`] (Linux and Android only). Tests use an in-memory
//! socket that implements the same trait.

use std::sync::Arc;
use std::time::Duration;

use nj_core::BridgeError;

use crate::map::QrtrAddr;

/// The result of one receive.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub struct Received {
    /// The number of bytes copied into the buffer. Never more than the buffer length.
    pub len: usize,
    /// True when the datagram was longer than the buffer. The extra bytes are lost.
    pub truncated: bool,
    /// The sender, or `None` when the kernel gave no valid QRTR address.
    pub from: Option<QrtrAddr>,
    /// The `CLOCK_BOOTTIME` time in nanoseconds when the datagram was received.
    pub received_ns: i64,
}

impl Received {
    /// Makes a receive result.
    pub fn new(len: usize, truncated: bool, from: Option<QrtrAddr>, received_ns: i64) -> Self {
        Self {
            len,
            truncated,
            from,
            received_ns,
        }
    }
}

/// Makes a blocked [`DatagramSocket::recv_until`] return a timeout at once. It can be called from
/// any thread.
pub type Waker = Arc<dyn Fn() + Send + Sync>;

/// How long [`DatagramSocket::recv_until`] waits by default when the socket has no waker. Only
/// test sockets use it: the real socket has a waker and blocks with no timer.
pub const NO_WAKER_WAIT: Duration = Duration::from_millis(200);

/// One QRTR datagram socket.
///
/// Rules for every implementation:
/// - `send_to` and `recv_from` never block longer than their time limit.
/// - `recv_from` returns [`BridgeError::Timeout`] when no datagram comes in time, and
///   [`BridgeError::Closed`] when the network was reset (for example a modem restart).
/// - Dropping the socket closes it.
pub trait DatagramSocket: Send {
    /// The local address of the socket. The node is the local node.
    fn local_addr(&self) -> QrtrAddr;

    /// Sends one datagram to `to`.
    fn send_to(&mut self, bytes: &[u8], to: QrtrAddr) -> Result<(), BridgeError>;

    /// Receives one datagram into `buf`, and waits at most `timeout`.
    fn recv_from(&mut self, buf: &mut [u8], timeout: Duration) -> Result<Received, BridgeError>;

    /// A handle that makes a blocked [`recv_until`](Self::recv_until) return a timeout now.
    /// `None` for a socket that cannot be woken.
    fn waker(&self) -> Option<Waker> {
        None
    }

    /// Receives one datagram into `buf`. Waits until one comes, the [`waker`](Self::waker) is
    /// called, or `timeout` passes. With `timeout` of `None` the wait has no limit: the owner
    /// ends it with the waker. Returns [`BridgeError::Timeout`] when the wake or the limit ended
    /// it.
    ///
    /// The default is for sockets with no waker: it waits at most [`NO_WAKER_WAIT`].
    fn recv_until(
        &mut self,
        buf: &mut [u8],
        timeout: Option<Duration>,
    ) -> Result<Received, BridgeError> {
        self.recv_from(buf, timeout.map_or(NO_WAKER_WAIT, |t| t.min(NO_WAKER_WAIT)))
    }
}

/// Opens a new socket. The watcher and the transport call it again after a reset, so that
/// they never keep a socket across a modem restart.
pub type SocketFactory =
    Arc<dyn Fn() -> Result<Box<dyn DatagramSocket>, BridgeError> + Send + Sync>;
