//! Errors of the message database loader and index.

use crate::qdb::acquire::Attempt;

/// Everything that can go wrong while the bridge reads, builds, stores or
/// loads a message database.
///
/// No variant carries data from the database itself, so an error is safe to
/// log.
#[derive(Debug, thiserror::Error)]
pub enum QdbError {
    /// The input ends before a required field.
    #[error("{what} is truncated")]
    Truncated {
        /// The part of the input that is too short.
        what: &'static str,
    },

    /// The input is larger than the hard cap for its kind.
    #[error("{what} is larger than {limit} bytes")]
    TooLarge {
        /// The part of the input that is too large.
        what: &'static str,
        /// The cap in bytes (or in rows for a row count).
        limit: usize,
    },

    /// The file does not start with the message database magic `7F 'Q' 'D' 'B'`.
    #[error("message database magic is wrong")]
    BadMagic,

    /// The zlib stream of the message database is not valid.
    #[error("message database stream is corrupt: {0}")]
    Inflate(String),

    /// The SHA-256 of the data is not the SHA-256 that the profile expects.
    #[error("SHA-256 of the {what} does not match the expected value")]
    ShaMismatch {
        /// The data that was checked.
        what: &'static str,
    },

    /// The index file is not in the expected format.
    #[error("index file is corrupt: {0}")]
    CorruptIndex(&'static str),

    /// The index file has another format version. The bridge builds the
    /// index again from the `.qdb` file.
    #[error("index file format version is not supported")]
    UnsupportedIndexVersion,

    /// The text table has a version, structure or GUID line the loader does
    /// not support. F3 decoding for this image stays off.
    #[error("message database table is not supported: {0}")]
    UnsupportedQdb(&'static str),

    /// A database digest from the app has a field of the wrong length, or
    /// the digest list has the wrong shape.
    #[error("message database digest is not valid: {0}")]
    BadDigest(&'static str),

    /// The same image GUID appears twice where each GUID must be unique.
    #[error("image GUID {0} appears twice")]
    DuplicateGuid(String),

    /// The text is not a valid GUID or GUID list.
    #[error("GUID text is not valid: {0}")]
    BadGuid(&'static str),

    /// A file operation failed.
    #[error("{op} failed: {source}")]
    Io {
        /// The operation that failed.
        op: &'static str,
        /// The cause.
        #[source]
        source: std::io::Error,
    },

    /// No source gave a message database with the expected SHA-256.
    /// The attempts are in the order the bridge tried them.
    #[error("no message database with the expected SHA-256 was found ({} attempts)", .attempts.len())]
    NoMatchingQdb {
        /// Each source the bridge tried, and the result.
        attempts: Vec<Attempt>,
    },
}

impl QdbError {
    /// Wraps an I/O error with the name of the operation.
    pub(crate) fn io(op: &'static str) -> impl FnOnce(std::io::Error) -> Self {
        move |source| Self::Io { op, source }
    }
}
