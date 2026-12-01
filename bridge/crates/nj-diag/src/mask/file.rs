//! Mask files and mask sets.
//!
//! A mask file is a stream of HDLC frames, each one a raw DIAG request, as `diag_mdlog`
//! `.cfg` files and the reference `mkmask.py` tool write them. [`MaskFile::parse`] accepts a
//! file only when every frame has a valid CRC and the stream ends on a flag, so a damaged
//! file is never applied in part. [`MaskFile::to_bytes`] encodes the frames again.
//!
//! A [`MaskSet`] is a named mask file reduced to the frames that change masks. Each frame is
//! checked against the outbound DIAG check when the set is made:
//!
//! * a frame that the check refuses (it writes the IMEI) is skipped;
//! * a frame that is not a mask command, for example a subsystem command, is skipped;
//! * a read-only query (version, build id, time, mask reads) is skipped, because the mask
//!   loader reads the masks itself;
//! * a mask command is kept, with its raw bytes, in file order.

use std::fmt;

use nj_hdlc::{decode_all, encode_into};

use crate::allow;
use crate::mask::MaskError;
use crate::mask::command::{Classified, MaskCommand, classify};

/// The longest mask file accepted.
pub const MAX_MASK_FILE_LEN: usize = 1024 * 1024;

/// The most frames one mask file may hold.
pub const MAX_MASK_FILE_FRAMES: usize = 4096;

/// The mask sets that a profile names.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum MaskSetName {
    /// The smallest set. A boot without a stored signed profile uses it.
    Minimal,
    /// The set for continuous detection.
    Standard,
    /// The set for a capture that the user starts.
    Research,
}

impl MaskSetName {
    /// Every mask set name.
    pub const ALL: [Self; 3] = [Self::Minimal, Self::Standard, Self::Research];

    /// The name as the profile writes it.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Minimal => "minimal",
            Self::Standard => "standard",
            Self::Research => "research",
        }
    }

    /// The set for a profile name, or `None` for an unknown name. Names are exact and
    /// lower case.
    pub fn from_name(name: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|n| n.as_str() == name)
    }
}

impl fmt::Display for MaskSetName {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// A parsed mask file: the raw DIAG requests, in file order, without HDLC framing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MaskFile {
    frames: Vec<Vec<u8>>,
}

impl MaskFile {
    /// Parses a mask file.
    ///
    /// # Errors
    /// * [`MaskError::FileTooLong`]: more than [`MAX_MASK_FILE_LEN`] bytes.
    /// * [`MaskError::BadFrames`]: a frame has a bad CRC, is too short, is too long or is
    ///   aborted.
    /// * [`MaskError::Unterminated`]: the file ends inside a frame.
    /// * [`MaskError::EmptyFile`]: the file holds no frames.
    /// * [`MaskError::TooManyFrames`]: more than [`MAX_MASK_FILE_FRAMES`] frames.
    pub fn parse(bytes: &[u8]) -> Result<Self, MaskError> {
        if bytes.len() > MAX_MASK_FILE_LEN {
            return Err(MaskError::FileTooLong {
                len: bytes.len(),
                limit: MAX_MASK_FILE_LEN,
            });
        }
        let (frames, stats, pending) = decode_all(bytes);
        if stats.dropped() > 0 {
            return Err(MaskError::BadFrames {
                dropped: stats.dropped(),
                crc_errors: stats.crc_errors,
            });
        }
        if pending > 0 {
            return Err(MaskError::Unterminated { pending });
        }
        if frames.is_empty() {
            return Err(MaskError::EmptyFile);
        }
        if frames.len() > MAX_MASK_FILE_FRAMES {
            return Err(MaskError::TooManyFrames {
                count: frames.len(),
                limit: MAX_MASK_FILE_FRAMES,
            });
        }
        Ok(Self { frames })
    }

    /// The raw DIAG requests, in file order.
    pub fn frames(&self) -> &[Vec<u8>] {
        &self.frames
    }

    /// Encodes the frames again as an HDLC stream.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::new();
        for frame in &self.frames {
            encode_into(frame, &mut out);
        }
        out
    }
}

/// One mask command of a set: the raw request from the file and its typed form.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MaskEntry {
    raw: Vec<u8>,
    command: MaskCommand,
}

impl MaskEntry {
    /// The raw DIAG request, sent as it is.
    pub fn raw(&self) -> &[u8] {
        &self.raw
    }

    /// The typed command.
    pub fn command(&self) -> &MaskCommand {
        &self.command
    }
}

/// A named set of mask commands, ready to apply.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MaskSet {
    name: MaskSetName,
    entries: Vec<MaskEntry>,
    skipped_read_only: u32,
    skipped_not_allowed: u32,
    skipped_not_mask: u32,
}

impl MaskSet {
    /// Makes a mask set from the bytes of a mask file.
    ///
    /// # Errors
    /// The errors of [`MaskFile::parse`] and [`Self::from_file`].
    pub fn from_mask_file(name: MaskSetName, bytes: &[u8]) -> Result<Self, MaskError> {
        Self::from_file(name, &MaskFile::parse(bytes)?)
    }

    /// Makes a mask set from a parsed mask file.
    ///
    /// # Errors
    /// * [`MaskError::BadCommand`]: a frame has a mask opcode but a broken layout.
    /// * [`MaskError::EmptySet`]: no frame changes a mask.
    pub fn from_file(name: MaskSetName, file: &MaskFile) -> Result<Self, MaskError> {
        let mut set = Self {
            name,
            entries: Vec::new(),
            skipped_read_only: 0,
            skipped_not_allowed: 0,
            skipped_not_mask: 0,
        };
        for (index, frame) in file.frames().iter().enumerate() {
            if frame.is_empty() {
                return Err(MaskError::BadCommand {
                    index,
                    source: nj_core::BridgeError::Malformed {
                        what: "mask file frame",
                        detail: "empty frame",
                    },
                });
            }
            if !allow::allows(frame) {
                set.skipped_not_allowed = set.skipped_not_allowed.saturating_add(1);
                continue;
            }
            match classify(frame).map_err(|source| MaskError::BadCommand { index, source })? {
                Classified::Command(command) => set.entries.push(MaskEntry {
                    raw: frame.clone(),
                    command,
                }),
                Classified::ReadOnly => {
                    set.skipped_read_only = set.skipped_read_only.saturating_add(1);
                }
                Classified::NotMask => {
                    set.skipped_not_mask = set.skipped_not_mask.saturating_add(1);
                }
            }
        }
        if set.entries.is_empty() {
            return Err(MaskError::EmptySet { name });
        }
        Ok(set)
    }

    /// The set name.
    pub fn name(&self) -> MaskSetName {
        self.name
    }

    /// The mask commands, in file order.
    pub fn entries(&self) -> &[MaskEntry] {
        &self.entries
    }

    /// Read-only queries in the file, not sent.
    pub fn skipped_read_only(&self) -> u32 {
        self.skipped_read_only
    }

    /// Frames that the outbound DIAG check refuses (they write the IMEI), not sent.
    pub fn skipped_not_allowed(&self) -> u32 {
        self.skipped_not_allowed
    }

    /// Allowed frames that are not mask commands (for example an unknown log operation),
    /// not sent.
    pub fn skipped_not_mask(&self) -> u32 {
        self.skipped_not_mask
    }
}
