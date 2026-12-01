//! QMI client over QRTR.
//!
//! - [`frame`]: the QMI header, `u8 type | u16 txn | u16 msg_id | u16 len | TLVs`.
//! - [`tlv`]: TLV parsing and encoding, `u8 type | u16 len | value`.
//! - [`QmiClient`]: the client of one service, with a bounded transaction table, time limits
//!   and indication handlers.
//! - [`catalog`]: the messages the client may send. The read path refuses every mutating
//!   message. A [`MutatingMsg`] needs the one [`WriterKey`] that the guarded writer holds.
//! - [`dms`], [`nas`], [`uim`], [`pdc`], [`voice`]: read requests and decoders per service.
//!
//! Every byte from the modem is untrusted. Every length is checked against the remaining bytes
//! and a hard limit before use, and no decode path can panic.
#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

pub mod catalog;
pub mod client;
pub mod dms;
pub mod error;
pub mod frame;
pub mod nas;
pub mod pdc;
pub mod response;
pub mod service;
pub mod tlv;
mod txn;
pub mod uim;
pub mod voice;
mod wire;

pub use catalog::{KNOWN_MUTATING, MutatingMsg, READ_MESSAGES, ReadMsg, WriterKey};
pub use client::{
    DEFAULT_TXN_TIMEOUT, DropReason, IndicationHandler, MAX_INDICATION_HANDLERS, MAX_TXN_TIMEOUT,
    MIN_TXN_TIMEOUT, PumpEvent, QmiClient, QmiDropCounts,
};
pub use error::QmiError;
pub use frame::{
    MAX_TLV_AREA_LEN, MessageKind, QMI_HEADER_LEN, QmiMessage, encode_message, encode_request,
};
pub use response::{
    FailureKind, QMI_ERR_INVALID_QMI_CMD, QMI_ERR_MALFORMED_MSG, QMI_ERR_NOT_SUPPORTED,
    QmiResponse, QmiResult, classify_failure,
};
pub use service::{MODEM_NODE, QmiService, resolve_on_modem, resolve_with_watcher};
pub use tlv::{RESULT_TLV, TLV_HEADER_LEN, Tlv, TlvList, encode_tlvs, strict_tlvs};
pub use txn::{EXPIRED_MEMORY, MAX_OUTSTANDING};

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-qmi");
    }
}
