//! The DIAG mask loader: mask files and mask sets.
//!
//! The bridge sends no mask command over the DIAG command port: the modem answers it with status
//! 0x13, and the DIAG router owns the masks of the `diag_mdlog` session. The mask sets here are
//! the source of the cfg file of that session.
//!
//! * [`file`]: parses a mask file (HDLC frames) and makes a named [`MaskSet`] (`minimal`,
//!   `standard` or `research`) of its mask commands, checked against the outbound DIAG check.
//! * [`command`]: the typed mask commands and the layouts of mask queries and replies.

pub mod command;
pub mod file;

use thiserror::Error;

use nj_core::BridgeError;

pub use crate::mask::file::{MaskEntry, MaskFile, MaskSet, MaskSetName};

/// An error from the mask loader.
#[derive(Debug, Error)]
#[non_exhaustive]
pub enum MaskError {
    /// The mask file is longer than its limit.
    #[error("mask file is {len} bytes, the limit is {limit}")]
    FileTooLong {
        /// The file length.
        len: usize,
        /// The limit.
        limit: usize,
    },

    /// The mask file holds no frames.
    #[error("mask file has no frames")]
    EmptyFile,

    /// The mask file holds more frames than its limit.
    #[error("mask file has {count} frames, the limit is {limit}")]
    TooManyFrames {
        /// The number of frames.
        count: usize,
        /// The limit.
        limit: usize,
    },

    /// Frames of the mask file were dropped. The file is refused as a whole.
    #[error("mask file has {dropped} bad frames, {crc_errors} of them with a bad CRC")]
    BadFrames {
        /// Frames dropped for any reason.
        dropped: u64,
        /// Frames dropped for a bad CRC.
        crc_errors: u64,
    },

    /// The mask file ends inside a frame.
    #[error("mask file ends inside a frame after {pending} bytes")]
    Unterminated {
        /// The bytes after the last flag.
        pending: usize,
    },

    /// A frame has a mask opcode but a broken layout. The file is refused as a whole.
    #[error("mask file frame {index} is bad: {source}")]
    BadCommand {
        /// The frame index, from 0.
        index: usize,
        /// What is wrong.
        #[source]
        source: BridgeError,
    },

    /// No frame of the file changes a mask.
    #[error("mask set {name} has no mask commands")]
    EmptySet {
        /// The set name.
        name: MaskSetName,
    },
}
