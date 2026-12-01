//! Header layouts of the F3 frames (offsets in the HDLC-unescaped frame, CRC removed).
//!
//! `0x9D`, byte 1 `0xE5`: one F3 text message.
//!
//! | Offset | Size | Content |
//! |---|---|---|
//! | 0 | 1 | `0x9D` |
//! | 1 | 1 | `0xE5` (variant) |
//! | 2 | 2 | u16 LE: the Mtrace client id in bits 6 to 15, flags in bits 0 to 5 (not interpreted) |
//! | 4 | 1 | `0x13 + N`, N = number of u32 arguments |
//! | 5 | 1 | level in bits 6 and 7, advisory only |
//! | 6 | 2 | high 16 bits of the 19.2 MHz tick counter (LE) |
//! | 8 | 4 | low 32 bits of the tick counter (LE) |
//! | 12 | 4 | message hash (LE), looked up in `<MtraceContent>` |
//! | 16 | 4 N | N u32 arguments (LE) |
//!
//! The frame length is exactly `16 + 4 N`.
//!
//! `0x9D`, byte 1 `0xE9`: a binary blob (u16 length at offset 4). Not F3 text. Skipped.
//!
//! `0x9D`, byte 1 `0x0D`: a 20-byte clock record. Offset 4: u64 19.2 MHz tick. Offset 12: u64
//! DIAG time. It pairs the two clocks.
//!
//! `0x99`: one compact F3 message.
//!
//! | Offset | Size | Content |
//! |---|---|---|
//! | 0 | 1 | `0x99` |
//! | 1 | 1 | `0x00` |
//! | 2 | 1 | `W << 4 \| N`: argument width W (1 to 4 bytes), argument count N |
//! | 3 | 1 | `0x00` |
//! | 4 | 8 | DIAG time (LE): upper 48 bits count 1.25 ms, lower 16 bits count 1.25 ms / 49152 |
//! | 12 | 4 | message hash (LE), looked up in `<Content>` |
//! | 16 | 2 | qdb selector: the last two GUID bytes in reverse order |
//! | 18 | W N | N arguments of W bytes each (LE), zero-extended to 32 bits |
//!
//! The frame length is exactly `18 + W N`.
//!
//! Neither frame type carries a subscription ID. Some formats print one as an argument.

use nj_core::BridgeError;

/// DIAG command code of a compact F3 message.
pub const CMD_COMPACT: u8 = 0x99;
/// DIAG command code of an Mtrace frame (F3 text, blob or clock record).
pub const CMD_MTRACE: u8 = 0x9D;
/// `0x9D` variant byte of an F3 text message.
pub const VARIANT_TEXT: u8 = 0xE5;
/// `0x9D` variant byte of a binary blob.
pub const VARIANT_BLOB: u8 = 0xE9;
/// `0x9D` variant byte of a clock record.
pub const VARIANT_CLOCK: u8 = 0x0D;

/// The header length of a `0x9D` text frame.
pub const MTRACE_HEADER_LEN: usize = 16;
/// The length of a `0x9D` clock record.
pub const CLOCK_RECORD_LEN: usize = 20;
/// The header length of a `0x99` frame, selector included.
pub const COMPACT_HEADER_LEN: usize = 18;
/// The value of byte 4 of a `0x9D` text frame with no arguments.
pub const MTRACE_COUNT_BASE: u8 = 0x13;

/// 19.2 MHz ticks in one 1.25 ms DIAG time unit.
pub const TICKS_PER_DIAG_UNIT: u64 = 24_000;

/// The nominal length of one 19.2 MHz tick in nanoseconds.
pub const NS_PER_TICK: f64 = 1.0e9 / 19.2e6;

/// One parsed F3-family frame.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum F3Frame {
    /// A `0x9D` F3 text message.
    Mtrace(MtraceText),
    /// A `0x99` compact message.
    Compact(CompactText),
    /// A `0x9D` clock record.
    Clock {
        /// The 19.2 MHz tick.
        tick: u64,
        /// The DIAG time at the same instant.
        diag_time: u64,
    },
    /// A `0x9D` blob. Not F3 text.
    Blob,
    /// A `0x9D` frame with another variant byte.
    UnknownVariant(u8),
}

/// The fields of a `0x9D` text frame.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MtraceText {
    /// The Mtrace client id: bits 6 to 15 of the u16 at offset 2.
    pub client: u16,
    /// The 48-bit 19.2 MHz tick.
    pub tick: u64,
    /// The message hash.
    pub hash: u32,
    /// The arguments.
    pub args: ArgList,
}

/// The most arguments that one text frame can carry. A `0x9D` frame gives the count in one byte
/// that starts at [`MTRACE_COUNT_BASE`], so the format allows at most `0xFF - 0x13`; a `0x99`
/// frame has at most 15.
pub const MAX_ARGS: usize = 0xFF - MTRACE_COUNT_BASE as usize;

/// The arguments of one text frame: a fixed array and a length, so that parsing a frame
/// allocates nothing. It is a slice through `Deref`.
#[derive(Clone, Debug)]
pub struct ArgList {
    items: [u32; MAX_ARGS],
    len: usize,
}

impl ArgList {
    /// An empty list.
    pub const fn new() -> Self {
        Self {
            items: [0; MAX_ARGS],
            len: 0,
        }
    }

    /// Adds one argument at the end. Returns `false`, and keeps the list unchanged, when the
    /// list already holds [`MAX_ARGS`] arguments. The frame formats cannot give more, so a parser
    /// treats `false` as a malformed frame.
    #[must_use]
    pub fn push(&mut self, value: u32) -> bool {
        match self.items.get_mut(self.len) {
            Some(slot) => {
                *slot = value;
                self.len = self.len.saturating_add(1);
                true
            }
            None => false,
        }
    }
}

impl Default for ArgList {
    fn default() -> Self {
        Self::new()
    }
}

impl core::ops::Deref for ArgList {
    type Target = [u32];

    fn deref(&self) -> &[u32] {
        self.items.get(..self.len).unwrap_or_default()
    }
}

impl PartialEq for ArgList {
    fn eq(&self, other: &Self) -> bool {
        **self == **other
    }
}

impl Eq for ArgList {}

/// The fields of a `0x99` frame.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CompactText {
    /// The DIAG time.
    pub diag_time: u64,
    /// The message hash.
    pub hash: u32,
    /// The qdb selector bytes.
    pub selector: [u8; 2],
    /// The width of one argument in bytes (1 to 4).
    pub width: u8,
    /// The arguments, zero-extended.
    pub args: ArgList,
}

/// Parses one F3-family frame. Returns `Ok(None)` for a frame that is not `0x99` or `0x9D`.
///
/// Errors:
/// * [`BridgeError::Truncated`]: the frame is shorter than its header.
/// * [`BridgeError::Malformed`]: the length does not match the argument count.
/// * [`BridgeError::Unsupported`]: a `0x99` frame with header bytes never seen (byte 1 or 3
///   not zero, width 0 or above 4), so an unknown header version.
pub fn parse(frame: &[u8]) -> Result<Option<F3Frame>, BridgeError> {
    match frame.first() {
        Some(&CMD_MTRACE) => parse_mtrace(frame).map(Some),
        Some(&CMD_COMPACT) => parse_compact(frame).map(Some),
        _ => Ok(None),
    }
}

fn parse_mtrace(frame: &[u8]) -> Result<F3Frame, BridgeError> {
    let variant = *frame.get(1).ok_or(BridgeError::Truncated {
        what: "F3 0x9D frame",
        needed: 2,
        available: frame.len(),
    })?;
    match variant {
        VARIANT_TEXT => parse_mtrace_text(frame).map(F3Frame::Mtrace),
        VARIANT_BLOB => Ok(F3Frame::Blob),
        VARIANT_CLOCK => {
            if frame.len() != CLOCK_RECORD_LEN {
                return Err(BridgeError::Malformed {
                    what: "F3 0x9D clock record",
                    detail: "length is not 20 bytes",
                });
            }
            Ok(F3Frame::Clock {
                tick: read_u64(frame, 4)?,
                diag_time: read_u64(frame, 12)?,
            })
        }
        other => Ok(F3Frame::UnknownVariant(other)),
    }
}

fn parse_mtrace_text(frame: &[u8]) -> Result<MtraceText, BridgeError> {
    if frame.len() < MTRACE_HEADER_LEN {
        return Err(BridgeError::Truncated {
            what: "F3 0x9D text frame",
            needed: MTRACE_HEADER_LEN,
            available: frame.len(),
        });
    }
    let count_byte = byte_at(frame, 4)?;
    let count = count_byte
        .checked_sub(MTRACE_COUNT_BASE)
        .ok_or(BridgeError::Malformed {
            what: "F3 0x9D text frame",
            detail: "argument count byte is below 0x13",
        })?;
    let count = usize::from(count);
    let expected = count
        .checked_mul(4)
        .and_then(|bytes| bytes.checked_add(MTRACE_HEADER_LEN));
    if expected != Some(frame.len()) {
        return Err(BridgeError::Malformed {
            what: "F3 0x9D text frame",
            detail: "length does not match the argument count",
        });
    }
    let high = u64::from(read_u16(frame, 6)?);
    let low = u64::from(read_u32(frame, 8)?);
    let body = frame.get(MTRACE_HEADER_LEN..).unwrap_or_default();
    let (chunks, _) = body.as_chunks::<4>();
    let mut args = ArgList::new();
    for chunk in chunks {
        if !args.push(u32::from_le_bytes(*chunk)) {
            return Err(BridgeError::Malformed {
                what: "F3 0x9D text frame",
                detail: "more arguments than the format allows",
            });
        }
    }
    Ok(MtraceText {
        client: read_u16(frame, 2)?.wrapping_shr(6),
        tick: high.wrapping_shl(32) | low,
        hash: read_u32(frame, 12)?,
        args,
    })
}

fn parse_compact(frame: &[u8]) -> Result<F3Frame, BridgeError> {
    if frame.len() < COMPACT_HEADER_LEN {
        return Err(BridgeError::Truncated {
            what: "F3 0x99 frame",
            needed: COMPACT_HEADER_LEN,
            available: frame.len(),
        });
    }
    let shape = byte_at(frame, 2)?;
    let width = shape.wrapping_shr(4);
    let count = usize::from(shape & 0x0F);
    if byte_at(frame, 1)? != 0 || byte_at(frame, 3)? != 0 || !(1..=4).contains(&width) {
        return Err(BridgeError::Unsupported {
            what: "F3 0x99 frame with an unknown header version",
        });
    }
    let width_bytes = usize::from(width);
    let expected = count
        .checked_mul(width_bytes)
        .and_then(|bytes| bytes.checked_add(COMPACT_HEADER_LEN));
    if expected != Some(frame.len()) {
        return Err(BridgeError::Malformed {
            what: "F3 0x99 frame",
            detail: "length does not match the argument count and width",
        });
    }
    let mut args = ArgList::new();
    let body = frame.get(COMPACT_HEADER_LEN..).unwrap_or_default();
    for chunk in body.chunks_exact(width_bytes) {
        let mut wide = [0u8; 4];
        for (slot, byte) in wide.iter_mut().zip(chunk) {
            *slot = *byte;
        }
        if !args.push(u32::from_le_bytes(wide)) {
            return Err(BridgeError::Malformed {
                what: "F3 0x99 frame",
                detail: "more arguments than the format allows",
            });
        }
    }
    Ok(F3Frame::Compact(CompactText {
        diag_time: read_u64(frame, 4)?,
        hash: read_u32(frame, 12)?,
        selector: [byte_at(frame, 16)?, byte_at(frame, 17)?],
        width,
        args,
    }))
}

/// Converts a DIAG time to 19.2 MHz ticks: the upper 48 bits count 1.25 ms (24,000 ticks),
/// the lower 16 bits count 1.25 ms / 49152 (125/256 of a tick, rounded down).
pub fn diag_time_to_ticks(diag_time: u64) -> u128 {
    let units = u128::from(diag_time.wrapping_shr(16));
    let sub = u128::from(diag_time & 0xFFFF);
    // Both products fit in u128 by far: units < 2^48, sub < 2^16. The shift by 8 divides
    // by 256.
    units
        .saturating_mul(u128::from(TICKS_PER_DIAG_UNIT))
        .saturating_add(sub.saturating_mul(125).wrapping_shr(8))
}

fn byte_at(frame: &[u8], offset: usize) -> Result<u8, BridgeError> {
    frame.get(offset).copied().ok_or(BridgeError::Truncated {
        what: "F3 frame field",
        needed: offset.saturating_add(1),
        available: frame.len(),
    })
}

fn field<const N: usize>(frame: &[u8], offset: usize) -> Result<[u8; N], BridgeError> {
    let end = offset.checked_add(N).ok_or(BridgeError::Malformed {
        what: "F3 frame field",
        detail: "offset overflow",
    })?;
    frame
        .get(offset..end)
        .and_then(|bytes| <[u8; N]>::try_from(bytes).ok())
        .ok_or(BridgeError::Truncated {
            what: "F3 frame field",
            needed: end,
            available: frame.len(),
        })
}

fn read_u16(frame: &[u8], offset: usize) -> Result<u16, BridgeError> {
    field::<2>(frame, offset).map(u16::from_le_bytes)
}

fn read_u32(frame: &[u8], offset: usize) -> Result<u32, BridgeError> {
    field::<4>(frame, offset).map(u32::from_le_bytes)
}

fn read_u64(frame: &[u8], offset: usize) -> Result<u64, BridgeError> {
    field::<8>(frame, offset).map(u64::from_le_bytes)
}
