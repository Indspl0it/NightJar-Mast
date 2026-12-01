//! Streaming HDLC deframer.

use crate::crc::crc16_x25;
use crate::{CRC_LEN, DEFAULT_MAX_FRAME_LEN, ESCAPE, ESCAPE_XOR, FLAG, MAX_FRAME_LEN_LIMIT};

/// Counters for the frames a [`Deframer`] has seen.
///
/// Every frame that ends with a flag lands in exactly one counter, except
/// empty frames (two flags in a row), which are idle fill and are not counted.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct DeframeStats {
    /// Frames with a valid CRC, given to the caller.
    pub frames: u64,
    /// Frames dropped because the CRC trailer did not match the payload.
    pub crc_errors: u64,
    /// Frames dropped because they were shorter than the CRC trailer.
    pub too_short: u64,
    /// Frames dropped because their unescaped length went past the cap.
    pub oversize: u64,
    /// Frames dropped because a flag came directly after an escape byte.
    pub aborted: u64,
}

impl DeframeStats {
    /// Total number of dropped frames.
    #[must_use]
    pub fn dropped(&self) -> u64 {
        self.crc_errors
            .saturating_add(self.too_short)
            .saturating_add(self.oversize)
            .saturating_add(self.aborted)
    }
}

/// Splits an HDLC byte stream into payloads.
///
/// Feed bytes with [`Deframer::push`] in chunks of any size. The deframer
/// keeps a partial frame, and a pending escape, until the next call. Each
/// payload it gives back has its escapes removed and its CRC checked and
/// stripped.
#[derive(Debug, Clone)]
pub struct Deframer {
    buf: Vec<u8>,
    escaped: bool,
    discarding: bool,
    max_len: usize,
    stats: DeframeStats,
}

impl Default for Deframer {
    fn default() -> Self {
        Self::new()
    }
}

impl Deframer {
    /// Creates a deframer with the [`DEFAULT_MAX_FRAME_LEN`] cap.
    #[must_use]
    pub fn new() -> Self {
        Self::with_max_len(DEFAULT_MAX_FRAME_LEN)
    }

    /// Creates a deframer that drops frames whose unescaped length (payload
    /// plus CRC) is more than `max_len` bytes.
    ///
    /// `max_len` is clamped to the range `CRC_LEN..=MAX_FRAME_LEN_LIMIT`.
    #[must_use]
    pub fn with_max_len(max_len: usize) -> Self {
        Self {
            buf: Vec::new(),
            escaped: false,
            discarding: false,
            max_len: max_len.clamp(CRC_LEN, MAX_FRAME_LEN_LIMIT),
            stats: DeframeStats::default(),
        }
    }

    /// The cap on the unescaped length of one frame, after clamping.
    #[must_use]
    pub fn max_len(&self) -> usize {
        self.max_len
    }

    /// Counters for all frames seen since creation.
    #[must_use]
    pub fn stats(&self) -> DeframeStats {
        self.stats
    }

    /// Number of unescaped bytes held for a frame that has not ended yet.
    #[must_use]
    pub fn pending_len(&self) -> usize {
        self.buf.len()
    }

    /// Drops any partial frame and pending escape. The counters stay.
    ///
    /// Call this when the transport reconnects, so that bytes from the old
    /// connection never join bytes from the new one.
    pub fn reset(&mut self) {
        self.buf.clear();
        self.escaped = false;
        self.discarding = false;
    }

    /// Consumes `input` and appends every complete, CRC-valid payload to `out`.
    pub fn push(&mut self, input: &[u8], out: &mut Vec<Vec<u8>>) {
        self.push_with(input, |payload| out.push(payload.to_vec()));
    }

    /// Consumes `input` and calls `on_frame` with every complete, CRC-valid payload.
    ///
    /// The payload is a view of the internal buffer. Nothing is allocated for a frame, so a hot
    /// path can copy the bytes to a place it owns, or use them in place.
    pub fn push_with<F: FnMut(&[u8])>(&mut self, input: &[u8], mut on_frame: F) {
        for &byte in input {
            if byte == FLAG {
                self.end_frame(&mut on_frame);
                continue;
            }
            if self.discarding {
                continue;
            }
            let value = if self.escaped {
                self.escaped = false;
                byte ^ ESCAPE_XOR
            } else if byte == ESCAPE {
                self.escaped = true;
                continue;
            } else {
                byte
            };
            if self.buf.len() >= self.max_len {
                self.buf.clear();
                self.discarding = true;
                self.stats.oversize = self.stats.oversize.saturating_add(1);
                continue;
            }
            self.buf.push(value);
        }
    }

    fn end_frame<F: FnMut(&[u8])>(&mut self, on_frame: &mut F) {
        let was_escaped = core::mem::replace(&mut self.escaped, false);
        if core::mem::replace(&mut self.discarding, false) {
            // Already counted as oversize when the cap was hit.
            self.buf.clear();
            return;
        }
        if was_escaped {
            self.buf.clear();
            self.stats.aborted = self.stats.aborted.saturating_add(1);
            return;
        }
        if self.buf.is_empty() {
            return;
        }
        let Some(split) = self.buf.len().checked_sub(CRC_LEN) else {
            self.buf.clear();
            self.stats.too_short = self.stats.too_short.saturating_add(1);
            return;
        };
        let Some((payload, trailer)) = self.buf.split_at_checked(split) else {
            self.buf.clear();
            self.stats.too_short = self.stats.too_short.saturating_add(1);
            return;
        };
        let received = match <[u8; CRC_LEN]>::try_from(trailer) {
            Ok(bytes) => u16::from_le_bytes(bytes),
            Err(_) => {
                self.buf.clear();
                self.stats.too_short = self.stats.too_short.saturating_add(1);
                return;
            }
        };
        if crc16_x25(payload) != received {
            self.buf.clear();
            self.stats.crc_errors = self.stats.crc_errors.saturating_add(1);
            return;
        }
        self.buf.truncate(split);
        on_frame(&self.buf);
        self.buf.clear();
        self.stats.frames = self.stats.frames.saturating_add(1);
    }
}

/// Decodes a complete byte stream, such as a DIAG mask file.
///
/// Returns the CRC-valid payloads, the counters, and the number of trailing
/// bytes that did not end with a flag (these bytes are not a frame).
#[must_use]
pub fn decode_all(input: &[u8]) -> (Vec<Vec<u8>>, DeframeStats, usize) {
    let mut deframer = Deframer::new();
    let mut out = Vec::new();
    deframer.push(input, &mut out);
    (out, deframer.stats(), deframer.pending_len())
}
