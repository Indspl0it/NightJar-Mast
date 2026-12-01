//! Plaintext log packet decoder for codes 0x10 and 0x98.
//!
//! The decoder reads plaintext DIAG log packets, plain (`0x10`) or inside the
//! multi-SIM wrapper (`0x98`), into a [`nj_core::LogPacketRecord`]: the log
//! code, the modem timestamp, the subscription ID from the wrapper, and the
//! payload. For OTA signalling codes of a known layout it also reads the
//! header fields and keeps the raw PDU. An OTA code or version without a
//! known layout gives no record and is counted per code. Input is untrusted modem data: no read passes the end of the
//! frame, and every length field is checked against the bytes that remain.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

mod bytes;
pub mod decoder;
pub mod ota;
pub mod packet;

pub use decoder::{
    CodeCounts, DecodeStats, LogPacketDecoder, MAX_COUNTED_CODES, PLAINTEXT_CODES, is_recorded_code,
};
pub use ota::{OTA_CODES, Ota, OtaFields, is_ota_code, parse_ota};
pub use packet::{LogPacket, Parsed, Wrapper, parse_frame};
