//! The one error type that bridge crates return.

use thiserror::Error;

/// An error from a transport, codec, decoder or normalizer.
///
/// Decode errors describe untrusted input. The bridge logs them and drops the frame. They never
/// stop the reader thread and never touch the radio.
#[derive(Debug, Error)]
#[non_exhaustive]
pub enum BridgeError {
    /// An operating-system call failed.
    #[error("{op}: {source}")]
    Io {
        /// The operation that failed, for example `qrtr open`.
        op: &'static str,
        /// The error from the operating system.
        #[source]
        source: std::io::Error,
    },

    /// An operation did not complete in its time limit.
    #[error("{op} timed out after {limit_ms} ms")]
    Timeout {
        /// The operation that timed out.
        op: &'static str,
        /// The time limit in milliseconds.
        limit_ms: u64,
    },

    /// The transport is not open, or it is closed.
    #[error("transport {name} is not open")]
    NotOpen {
        /// The transport name.
        name: &'static str,
    },

    /// The peer closed the connection.
    #[error("transport {name} was closed by the peer")]
    Closed {
        /// The transport name.
        name: &'static str,
    },

    /// The transport ended its session on purpose, so that the reader opens it again (a changed
    /// log mask or a modem restart). This is not a failure: the reader logs it at info level and
    /// reopens at once.
    #[error("transport {name} ends its session: {cause}")]
    Restart {
        /// The transport name.
        name: &'static str,
        /// Why the session ends, a fixed text without identifiers.
        cause: &'static str,
    },

    /// A frame or field is longer than its hard limit.
    #[error("{what} is {len} bytes, the limit is {limit} bytes")]
    TooLong {
        /// The item that is too long.
        what: &'static str,
        /// The length that was found or requested.
        len: usize,
        /// The hard limit.
        limit: usize,
    },

    /// The input ends before a field that its header promises.
    #[error("{what} needs {needed} bytes, only {available} are available")]
    Truncated {
        /// The item that is incomplete.
        what: &'static str,
        /// The number of bytes the item needs.
        needed: usize,
        /// The number of bytes that are available.
        available: usize,
    },

    /// The input breaks the format rules.
    #[error("malformed {what}: {detail}")]
    Malformed {
        /// The item that is malformed.
        what: &'static str,
        /// A short reason, without identifiers from the input.
        detail: &'static str,
    },

    /// The component does not support this input or request.
    #[error("unsupported: {what}")]
    Unsupported {
        /// The input or request that is not supported.
        what: &'static str,
    },

    /// A QRTR service that the transport needs is not on the modem node yet. The reader waits
    /// for that service to appear and does nothing else.
    #[error("waiting for service {service}")]
    Waiting {
        /// The QRTR service number that is awaited.
        service: u32,
    },
}

impl BridgeError {
    /// Wraps an operating-system error with the name of the operation.
    pub fn io(op: &'static str, source: std::io::Error) -> Self {
        Self::Io { op, source }
    }

    /// True when the error comes from bad input data, not from the system.
    ///
    /// The reader drops the frame and continues after such an error.
    pub fn is_input_error(&self) -> bool {
        matches!(
            self,
            Self::TooLong { .. }
                | Self::Truncated { .. }
                | Self::Malformed { .. }
                | Self::Unsupported { .. }
        )
    }
}
