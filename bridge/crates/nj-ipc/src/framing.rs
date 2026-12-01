//! Length-prefixed frames: a 4-byte big-endian length, then one encoded `Frame`.
//!
//! The decoder is incremental, so the reader thread can feed it any split of the byte stream.
//! It checks each length against [`MAX_FRAME_BYTES`] before it allocates the body buffer. After
//! a length error the decoder refuses all further input, because the stream position is lost.

use nj_proto::v1::Frame;
use prost::Message;

use crate::limits::{FRAME_LENGTH_PREFIX_BYTES, MAX_FRAME_BYTES};

/// Initial capacity of a body buffer. The buffer grows only with bytes that arrive, so a peer
/// that announces 1 MiB and sends nothing holds only this much memory.
const INITIAL_BODY_CAPACITY: usize = 65_536;

/// Why a frame could not be read or written.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum FrameError {
    /// The length is more than [`MAX_FRAME_BYTES`].
    #[error("frame length {len} is more than the limit of {limit} bytes")]
    TooLarge {
        /// The length that the prefix gives, or the encoded length of an outgoing frame.
        len: usize,
        /// The limit.
        limit: usize,
    },
    /// The body is not a valid encoded `Frame`.
    #[error("the frame body is not a valid protocol frame")]
    Malformed,
}

/// Encodes one frame with its length prefix.
///
/// # Errors
///
/// [`FrameError::TooLarge`] when the encoded frame is more than [`MAX_FRAME_BYTES`].
pub fn encode_frame(frame: &Frame) -> Result<Vec<u8>, FrameError> {
    let len = frame.encoded_len();
    let too_large = FrameError::TooLarge {
        len,
        limit: MAX_FRAME_BYTES,
    };
    if len > MAX_FRAME_BYTES {
        return Err(too_large);
    }
    let prefix = u32::try_from(len).map_err(|_| too_large.clone())?;
    let total = len
        .checked_add(FRAME_LENGTH_PREFIX_BYTES)
        .ok_or_else(|| too_large.clone())?;
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&prefix.to_be_bytes());
    // A Vec grows as needed, so the encoder cannot run out of room.
    frame.encode(&mut out).map_err(|_| FrameError::Malformed)?;
    Ok(out)
}

/// Decodes one frame body (without its length prefix).
///
/// An empty body is a valid `Frame` without a body. Unknown fields are skipped.
///
/// # Errors
///
/// [`FrameError::Malformed`] when the bytes are not a valid encoded `Frame`.
pub fn decode_body(body: &[u8]) -> Result<Frame, FrameError> {
    Frame::decode(body).map_err(|_| FrameError::Malformed)
}

/// Cuts a byte stream into frame bodies.
#[derive(Debug, Default)]
pub struct FrameDecoder {
    header: [u8; FRAME_LENGTH_PREFIX_BYTES],
    header_len: usize,
    /// The body length when the header is complete.
    body_len: Option<usize>,
    body: Vec<u8>,
    /// The first error. Once set, every call returns it.
    failed: Option<FrameError>,
}

impl FrameDecoder {
    /// Makes a decoder at the start of a stream.
    pub fn new() -> Self {
        Self::default()
    }

    /// True when the decoder holds part of a frame.
    pub fn is_mid_frame(&self) -> bool {
        self.header_len > 0 || self.body_len.is_some()
    }

    /// Takes bytes from the front of `input` until one frame body is complete or `input` is
    /// empty. Returns the body when one is complete. Call again with the rest of `input`.
    ///
    /// # Errors
    ///
    /// [`FrameError::TooLarge`] when a length prefix is more than [`MAX_FRAME_BYTES`]. No body
    /// buffer is allocated for that length, and the decoder refuses all later input.
    pub fn next_body<'a>(&mut self, input: &mut &'a [u8]) -> Result<Option<Vec<u8>>, FrameError> {
        if let Some(err) = &self.failed {
            return Err(err.clone());
        }
        loop {
            // A copy of the slice reference, so the rest keeps the lifetime of the input.
            let data: &'a [u8] = input;
            match self.body_len {
                None => {
                    if data.is_empty() {
                        return Ok(None);
                    }
                    let need = FRAME_LENGTH_PREFIX_BYTES.saturating_sub(self.header_len);
                    let take = need.min(data.len());
                    let (head, rest) = data.split_at_checked(take).ok_or(FrameError::Malformed)?;
                    let end = self.header_len.saturating_add(take);
                    let slot = self
                        .header
                        .get_mut(self.header_len..end)
                        .ok_or(FrameError::Malformed)?;
                    slot.copy_from_slice(head);
                    self.header_len = end;
                    *input = rest;
                    if self.header_len < FRAME_LENGTH_PREFIX_BYTES {
                        return Ok(None);
                    }
                    let len =
                        usize::try_from(u32::from_be_bytes(self.header)).unwrap_or(usize::MAX);
                    if len > MAX_FRAME_BYTES {
                        let err = FrameError::TooLarge {
                            len,
                            limit: MAX_FRAME_BYTES,
                        };
                        self.failed = Some(err.clone());
                        return Err(err);
                    }
                    self.body = Vec::with_capacity(len.min(INITIAL_BODY_CAPACITY));
                    self.body_len = Some(len);
                }
                Some(len) => {
                    let need = len.saturating_sub(self.body.len());
                    let take = need.min(data.len());
                    let (head, rest) = data.split_at_checked(take).ok_or(FrameError::Malformed)?;
                    self.body.extend_from_slice(head);
                    *input = rest;
                    if self.body.len() < len {
                        return Ok(None);
                    }
                    self.body_len = None;
                    self.header_len = 0;
                    return Ok(Some(std::mem::take(&mut self.body)));
                }
            }
        }
    }
}
