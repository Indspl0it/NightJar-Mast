//! A bounded byte buffer that carries one frame and its receive time.

use crate::error::BridgeError;

/// The hard limit for one frame, in bytes.
///
/// The largest DIAG and QRTR frames are well below this. A longer frame is refused before any
/// allocation.
pub const MAX_FRAME_LEN: usize = 64 * 1024;

/// One frame of bytes plus the `CLOCK_BOOTTIME` time when the bridge received it.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Frame {
    bytes: Vec<u8>,
    received_ns: i64,
}

impl Frame {
    /// Makes an empty frame.
    pub fn new() -> Self {
        Self::default()
    }

    /// Makes a frame from bytes. Refuses bytes longer than [`MAX_FRAME_LEN`].
    pub fn from_bytes(bytes: &[u8], received_ns: i64) -> Result<Self, BridgeError> {
        let mut frame = Self::new();
        frame.extend(bytes)?;
        frame.received_ns = received_ns;
        Ok(frame)
    }

    /// The bytes of the frame.
    pub fn bytes(&self) -> &[u8] {
        &self.bytes
    }

    /// The number of bytes in the frame.
    pub fn len(&self) -> usize {
        self.bytes.len()
    }

    /// True when the frame has no bytes.
    pub fn is_empty(&self) -> bool {
        self.bytes.is_empty()
    }

    /// The `CLOCK_BOOTTIME` time in nanoseconds when the bridge received the frame.
    pub fn received_ns(&self) -> i64 {
        self.received_ns
    }

    /// Sets the receive time.
    pub fn set_received_ns(&mut self, received_ns: i64) {
        self.received_ns = received_ns;
    }

    /// Removes all bytes and keeps the allocation, so that a reader can reuse the frame.
    pub fn clear(&mut self) {
        self.bytes.clear();
        self.received_ns = 0;
    }

    /// Adds bytes to the end of the frame.
    ///
    /// Refuses the bytes, and keeps the frame unchanged, when the result is longer than
    /// [`MAX_FRAME_LEN`].
    pub fn extend(&mut self, more: &[u8]) -> Result<(), BridgeError> {
        let total = self
            .bytes
            .len()
            .checked_add(more.len())
            .ok_or(BridgeError::TooLong {
                what: "frame",
                len: usize::MAX,
                limit: MAX_FRAME_LEN,
            })?;
        if total > MAX_FRAME_LEN {
            return Err(BridgeError::TooLong {
                what: "frame",
                len: total,
                limit: MAX_FRAME_LEN,
            });
        }
        self.bytes.extend_from_slice(more);
        Ok(())
    }
}
