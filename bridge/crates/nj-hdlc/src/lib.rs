//! HDLC framing with CRC-16/X.25, as the Qualcomm DIAG interface uses it.
//!
//! A frame on the wire is the payload, then the CRC-16/X.25 of the payload
//! as two little-endian bytes, with every `0x7E` and `0x7D` byte escaped as
//! `0x7D, byte ^ 0x20`, and then one `0x7E` flag that ends the frame. There
//! is no opening flag.
//!
//! * [`crc16_x25`] computes the checksum (table driven).
//! * [`encode`] and [`encode_into`] build one wire frame from a payload.
//! * [`Deframer`] splits a byte stream into payloads. It keeps its state
//!   between calls, so input may arrive in chunks of any size. Frames with a
//!   bad CRC, a broken escape or an oversize body are dropped and counted in
//!   [`DeframeStats`].
//!
//! * [`capture::decode_capture`] runs a whole QMDL file through the deframer, the decoders and
//!   the normalizers (offline decode).
//!
//! The input is untrusted modem data, so no input can cause a panic and the
//! frame buffer never grows past a hard cap.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod capture;
mod crc;
mod deframe;
mod encode;

pub use crate::crc::{X25, crc16_x25};
pub use crate::deframe::{DeframeStats, Deframer, decode_all};
pub use crate::encode::{encode, encode_into};

/// The flag byte that ends every frame.
pub const FLAG: u8 = 0x7E;

/// The escape byte. The byte after it is XORed with [`ESCAPE_XOR`].
pub const ESCAPE: u8 = 0x7D;

/// The value an escaped byte is XORed with.
pub const ESCAPE_XOR: u8 = 0x20;

/// Length of the CRC trailer, in unescaped bytes.
pub const CRC_LEN: usize = 2;

/// Default cap on the unescaped length of one frame (payload plus CRC).
///
/// The largest frame in the DIAG mask files and captures seen so far is far
/// below this value. A longer frame is dropped and counted as oversize.
pub const DEFAULT_MAX_FRAME_LEN: usize = 16 * 1024;

/// Hard upper limit for [`Deframer::with_max_len`]. No configuration can
/// make the frame buffer grow past this many bytes.
pub const MAX_FRAME_LEN_LIMIT: usize = 1024 * 1024;

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-hdlc");
    }

    #[test]
    fn escape_bytes_stay_escaped_after_xor() {
        assert_eq!(super::FLAG ^ super::ESCAPE_XOR, 0x5E);
        assert_eq!(super::ESCAPE ^ super::ESCAPE_XOR, 0x5D);
    }
}
