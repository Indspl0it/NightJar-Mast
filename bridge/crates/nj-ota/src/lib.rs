//! Over-the-air PDU decoder for RRC and NAS subsets.
//!
//! The crate decodes the plaintext signalling messages that the T2 analyzers need, and only
//! the fields they need:
//!
//! - [`lte_rrc`]: LTE RRC (TS 36.331, UPER) on BCCH-DL-SCH and DL-DCCH: SIB1, the neighbour
//!   blocks SIB4, SIB5, SIB6, SIB7 and SIB24, the serving priority of SIB3,
//!   `RRCConnectionRelease` redirect and idle-mode priorities, the measurement
//!   configuration flag `includeLocationInfo`, `UECapabilityEnquiry`, `SecurityModeCommand`
//!   and `UEInformationRequest`.
//! - [`nr_rrc`]: NR RRC (TS 38.331, UPER) on DL-DCCH: `RRCRelease` redirect and
//!   `SecurityModeCommand`.
//! - [`nas`]: EPS mobility management (TS 24.301), 5G mobility management (TS 24.501), and
//!   UMTS MM and GMM (TS 24.008): identity request, security mode command, rejects and
//!   authentication reject.
//! - [`gsm_rr`]: GSM RR (TS 44.018): ciphering mode command, and the system information
//!   messages type 2, 2bis, 2ter, 2quater and 3 that give the neighbour lists and the cell.
//! - [`sysinfo`]: joins the neighbour blocks of both network types to the cell that sent them.
//!
//! The PER decoders are written by hand for this message subset. Every structure that comes
//! before a wanted field is decoded in full, and extension additions are passed by their
//! length. A structure that the subset does not hold stops the decoding of that message
//! with [`OtaError::Unsupported`] or a partial result, never with a guess.
//!
//! [`decode::decode_log_packet`] picks the decoder for a plaintext log packet, and
//! [`normalize::OtaNormalizer`] turns the result into normalized events. [`decode::Decoded`]
//! also gives the compact [`nj_core::OtaRecord`]s.
//!
//! All input is untrusted. A short or broken PDU gives [`OtaError::Malformed`]. No input can
//! panic: the crate has no indexing, no unwrap and no unchecked arithmetic.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod bits;
pub mod decode;
pub mod gsm_rr;
pub mod lte_rrc;
pub mod nas;
pub mod normalize;
pub mod nr_rrc;
pub mod sysinfo;

pub use decode::{Decoded, decode_log_packet};
pub use normalize::OtaNormalizer;

/// Why a PDU could not be decoded.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum OtaError {
    /// The PDU breaks the format: it ends inside a field, or a value is out of range.
    #[error("malformed PDU: {0}")]
    Malformed(&'static str),
    /// The PDU uses a structure that the decoder subset does not hold.
    #[error("unsupported PDU content: {0}")]
    Unsupported(&'static str),
}

impl From<OtaError> for nj_core::BridgeError {
    fn from(error: OtaError) -> Self {
        match error {
            OtaError::Malformed(detail) => Self::Malformed {
                what: "OTA PDU",
                detail,
            },
            OtaError::Unsupported(what) => Self::Unsupported { what },
        }
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-ota");
    }

    #[test]
    fn errors_map_to_input_errors() {
        let malformed = nj_core::BridgeError::from(super::OtaError::Malformed("x"));
        assert!(malformed.is_input_error());
        let unsupported = nj_core::BridgeError::from(super::OtaError::Unsupported("y"));
        assert!(unsupported.is_input_error());
    }
}
