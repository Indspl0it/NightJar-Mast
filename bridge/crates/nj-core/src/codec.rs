//! The codec and decoder traits.

use crate::error::BridgeError;
use crate::frame::Frame;
use crate::record::Record;

/// Cuts a byte stream into frames, and builds the bytes for an outgoing frame.
///
/// Examples are HDLC framing for DIAG and the QMUX header for QMI. The input is untrusted:
/// an implementation never panics and checks every length field against the remaining bytes
/// and a hard limit.
pub trait ProtocolCodec: Send {
    /// Adds received bytes and appends every complete, valid frame to `frames`.
    ///
    /// Bytes of an incomplete frame stay inside the codec until the next call. Each new frame
    /// gets the receive time `received_ns`. Returns the number of frames appended.
    ///
    /// A bad frame (too long, bad checksum, bad escape, bad length field) is dropped and added
    /// to [`ProtocolCodec::dropped_frames`]. Decoding then continues, so that the valid frames
    /// before and after it are still appended. One bad frame never makes this call fail.
    ///
    /// Returns `Err` only for a fault that stops decoding, for example a broken internal state.
    /// Frames appended before the fault stay in `frames`.
    fn decode(
        &mut self,
        input: &[u8],
        received_ns: i64,
        frames: &mut Vec<Frame>,
    ) -> Result<usize, BridgeError>;

    /// Builds the bytes for one outgoing frame with `payload` and appends them to `out`.
    fn encode(&self, payload: &[u8], out: &mut Frame) -> Result<(), BridgeError>;

    /// The number of bad frames that `decode` dropped since the codec was made. The bridge
    /// reports it in its decoder statistics.
    fn dropped_frames(&self) -> u64;

    /// Drops all bytes of an incomplete frame, for example after a transport reconnect. The
    /// dropped-frame count stays.
    fn reset(&mut self);
}

/// Turns one frame into internal records.
///
/// The frame is untrusted: an implementation never panics and returns an input error for bad
/// data. A frame that the decoder does not handle gives zero records and no error.
pub trait Decoder: Send {
    /// A short, fixed name for logs and health reports, for example `f3` or `logpkt`.
    fn name(&self) -> &'static str;

    /// Decodes `frame` and appends the records to `out`. Returns the number of records appended.
    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError>;
}
