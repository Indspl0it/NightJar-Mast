//! The transport trait: raw bytes to and from one modem interface.

use std::sync::Arc;
use std::time::Duration;

use crate::error::BridgeError;
use crate::frame::Frame;

/// A call that ends a blocked [`Transport::read`] from another thread. The read then returns
/// [`BridgeError::Timeout`]. Calling it more than once is safe.
pub type WakeFn = Arc<dyn Fn() + Send + Sync>;

/// Moves raw frames to and from one modem interface, for example a QRTR port or the DIAG node.
///
/// A new transport implements only these four methods. It registers through its own wiring file
/// in the bridge binary and needs no change to the bridge entry point.
///
/// Rules for every implementation:
/// - Every call that can block has a time limit and returns [`BridgeError::Timeout`] after it.
/// - `read` refuses data longer than [`crate::MAX_FRAME_LEN`] before it allocates.
/// - `close` is safe to call more than one time and on a transport that never opened.
/// - A transport opens no network socket and runs no command.
pub trait Transport: Send {
    /// A short, fixed name for logs and health reports, for example `qrtr` or `diag`.
    fn name(&self) -> &'static str;

    /// Opens the interface. Calling it on an open transport is an error or a no-op, never a
    /// second connection.
    fn open(&mut self) -> Result<(), BridgeError>;

    /// Reads one frame into `frame`.
    ///
    /// The transport clears `frame` first, fills it, and sets the receive time from
    /// `CLOCK_BOOTTIME`. It returns [`BridgeError::Closed`] when the peer closed the interface.
    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError>;

    /// Writes one complete frame.
    ///
    /// Modem writes that change state never come here directly. They go through the guarded
    /// writer, which then uses a transport.
    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError>;

    /// Closes the interface and releases its resources.
    fn close(&mut self) -> Result<(), BridgeError>;

    /// Sets the time limit of the next reads. `Some(limit)` bounds a read; `None` removes the
    /// limit: a read then blocks until a frame comes or [`Transport::waker`] is called. A
    /// transport that has one fixed way to wait ignores it.
    fn set_read_limit(&mut self, limit: Option<Duration>) {
        let _ = limit;
    }

    /// A handle that ends a blocked read from another thread, for the shutdown. `None` when the
    /// transport cannot be woken.
    fn waker(&self) -> Option<WakeFn> {
        None
    }
}

/// Makes a transport. A wiring file in the bridge binary registers one factory per transport.
pub type TransportFactory = fn() -> Result<Box<dyn Transport>, BridgeError>;
