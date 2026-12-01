//! Errors of the mdlog transport.

use nj_core::BridgeError;
use nj_exec::ExecError;
use thiserror::Error;

/// An error of the mdlog transport.
#[derive(Debug, Error)]
#[non_exhaustive]
pub enum MdlogError {
    /// A file or folder operation failed.
    #[error("{op}: {source}")]
    Io {
        /// The operation.
        op: &'static str,
        /// The error from the system.
        #[source]
        source: std::io::Error,
    },
    /// The mask set has no mask command, so the logger would log nothing.
    #[error("the mask set has no mask command")]
    EmptyMask,
    /// The logger could not be started or stopped.
    #[error("diag_mdlog: {0}")]
    Exec(#[from] ExecError),
}

impl MdlogError {
    pub(crate) fn io(op: &'static str, source: std::io::Error) -> Self {
        Self::Io { op, source }
    }
}

impl From<MdlogError> for BridgeError {
    fn from(err: MdlogError) -> Self {
        match err {
            MdlogError::Io { op, source } => BridgeError::Io { op, source },
            MdlogError::EmptyMask => BridgeError::Unsupported {
                what: "mdlog: the mask set has no mask command",
            },
            MdlogError::Exec(exec) => BridgeError::Io {
                op: "diag_mdlog",
                source: std::io::Error::other(exec.to_string()),
            },
        }
    }
}
