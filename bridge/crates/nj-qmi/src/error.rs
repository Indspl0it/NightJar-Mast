//! Errors of the QMI client.

use nj_core::BridgeError;
use thiserror::Error;

/// An error from a QMI call.
#[derive(Debug, Error)]
#[non_exhaustive]
pub enum QmiError {
    /// The transport failed, or a message could not be encoded or decoded.
    #[error(transparent)]
    Transport(#[from] BridgeError),

    /// No response came in the time limit. The transaction slot is free again.
    #[error("qmi service {service} message {msg_id:#06x} timed out after {limit_ms} ms")]
    Timeout {
        /// The QRTR service number.
        service: u32,
        /// The message ID of the request.
        msg_id: u16,
        /// The time limit in milliseconds.
        limit_ms: u64,
    },

    /// The client refused to send the message. Mutating messages exist only behind the guarded
    /// writer.
    #[error("refused qmi service {service} message {msg_id:#06x}: {reason}")]
    Refused {
        /// The QRTR service number.
        service: u32,
        /// The message ID.
        msg_id: u16,
        /// A short, fixed reason.
        reason: &'static str,
    },

    /// The service already has the largest number of outstanding transactions.
    #[error("qmi service {service} has {limit} outstanding transactions")]
    Busy {
        /// The QRTR service number.
        service: u32,
        /// The limit.
        limit: usize,
    },

    /// The service answered with a failure result.
    #[error("qmi service {service} message {msg_id:#06x} failed with error {error:#06x}")]
    Failed {
        /// The QRTR service number.
        service: u32,
        /// The message ID.
        msg_id: u16,
        /// The QMI error code from the result TLV.
        error: u16,
    },

    /// The service went away, for example after a modem restart. Resolve the service again
    /// and make a new client.
    #[error("qmi service {service} is closed")]
    Closed {
        /// The QRTR service number.
        service: u32,
    },

    /// The modem node has no server for the service, or the service map is not synced.
    #[error("no qmi service {service} on the modem node")]
    NoServer {
        /// The QRTR service number.
        service: u32,
    },

    /// The client has no record of this transaction.
    #[error("unknown qmi transaction {txn}")]
    UnknownTxn {
        /// The transaction ID.
        txn: u16,
    },

    /// The client already has the largest number of indication handlers.
    #[error("too many qmi indication handlers, the limit is {limit}")]
    TooManyHandlers {
        /// The limit.
        limit: usize,
    },
}
