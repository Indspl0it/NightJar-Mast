//! The plaintext header of one `0x9E` encrypted log frame.
//!
//! Layout, little endian, offsets in the unescaped frame:
//!
//! ```text
//! 0  9E 01 C7 00   fixed bytes
//! 4  u32 sub_id    subscription
//! 8  4 bytes       not interpreted (01 01 00 00 or 01 02 00 00 seen)
//! 12 u64 seq       sequence number
//! 20 u16 len       bytes from offset 20 to the end: the 12-byte log header plus the ciphertext
//! 22 u16 log_code  log code of the encrypted packet
//! 24 u64 ts        modem timestamp
//! 32 ciphertext    len - 12 bytes
//! ```
//!
//! On every frame of the device captures, `len` equals the frame length minus 20. A frame
//! shorter than 32 bytes, a `len` below 12 or a `len` that reaches past the frame is dropped.
//! Bytes after the end that `len` gives are not part of the record and are counted.

use nj_core::BridgeError;

/// The DIAG command code of an encrypted log frame.
pub const CMD_CODE: u8 = 0x9E;

/// The four fixed bytes that start every frame.
pub const MAGIC: [u8; 4] = [0x9E, 0x01, 0xC7, 0x00];

/// The size of the plaintext header.
pub const HEADER_LEN: usize = 32;

/// The offset of the `len` field. `len` counts the bytes from here to the end of the packet.
pub const LEN_FIELD_OFFSET: usize = 20;

/// The part of `len` that is header: the `len`, `log_code` and `ts` fields.
pub const LOG_HEADER_LEN: usize = 12;

/// One parsed header, with the ciphertext as a slice of the frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Header<'a> {
    /// The subscription ID.
    pub sub_id: u32,
    /// The 4 bytes at offset 8.
    pub reserved: [u8; 4],
    /// The sequence number.
    pub seq: u64,
    /// The `len` field.
    pub len: u16,
    /// The log code.
    pub log_code: u16,
    /// The modem timestamp.
    pub ts: u64,
    /// The 32 header bytes, as received.
    pub raw: [u8; HEADER_LEN],
    /// The ciphertext: the `len - 12` bytes after the header.
    pub ciphertext: &'a [u8],
    /// Bytes after the end that `len` gives.
    pub trailing: usize,
}

/// Parses a frame that starts with [`CMD_CODE`]. Returns `Ok(None)` for a frame with another
/// first byte, which is not an encrypted log frame.
///
/// Errors, all input errors:
/// * [`BridgeError::Truncated`]: shorter than [`HEADER_LEN`], or `len` reaches past the frame.
/// * [`BridgeError::Unsupported`]: the bytes after `0x9E` are not `01 C7 00`.
/// * [`BridgeError::Malformed`]: `len` is below [`LOG_HEADER_LEN`].
pub fn parse(frame: &[u8]) -> Result<Option<Header<'_>>, BridgeError> {
    if frame.first() != Some(&CMD_CODE) {
        return Ok(None);
    }
    let Some((raw, rest)) = frame.split_first_chunk::<HEADER_LEN>() else {
        return Err(BridgeError::Truncated {
            what: "encrypted log header",
            needed: HEADER_LEN,
            available: frame.len(),
        });
    };
    let fields = Fields::read(raw);
    if fields.magic != MAGIC {
        return Err(BridgeError::Unsupported {
            what: "encrypted log header version",
        });
    }
    let len = u16::from_le_bytes(fields.len);
    let body = usize::from(len);
    if body < LOG_HEADER_LEN {
        return Err(BridgeError::Malformed {
            what: "encrypted log header",
            detail: "length field is smaller than the log header",
        });
    }
    let ciphertext_len = body.saturating_sub(LOG_HEADER_LEN);
    let Some(ciphertext) = rest.get(..ciphertext_len) else {
        return Err(BridgeError::Truncated {
            what: "encrypted log payload",
            needed: LEN_FIELD_OFFSET.saturating_add(body),
            available: frame.len(),
        });
    };
    Ok(Some(Header {
        sub_id: u32::from_le_bytes(fields.sub_id),
        reserved: fields.reserved,
        seq: u64::from_le_bytes(fields.seq),
        len,
        log_code: u16::from_le_bytes(fields.log_code),
        ts: u64::from_le_bytes(fields.ts),
        raw: *raw,
        ciphertext,
        trailing: rest.len().saturating_sub(ciphertext_len),
    }))
}

/// The raw header fields, cut from the 32 header bytes without indexing.
struct Fields {
    magic: [u8; 4],
    sub_id: [u8; 4],
    reserved: [u8; 4],
    seq: [u8; 8],
    len: [u8; 2],
    log_code: [u8; 2],
    ts: [u8; 8],
}

impl Fields {
    fn read(raw: &[u8; HEADER_LEN]) -> Self {
        Self {
            magic: field(raw, 0),
            sub_id: field(raw, 4),
            reserved: field(raw, 8),
            seq: field(raw, 12),
            len: field(raw, LEN_FIELD_OFFSET),
            log_code: field(raw, 22),
            ts: field(raw, 24),
        }
    }
}

/// The `N` bytes at `at`. Every caller reads inside the 32 header bytes, so the zero fill for a
/// range outside them never happens.
fn field<const N: usize>(raw: &[u8; HEADER_LEN], at: usize) -> [u8; N] {
    let mut out = [0u8; N];
    if let Some(src) = raw.get(at..at.saturating_add(N)) {
        for (dst, byte) in out.iter_mut().zip(src) {
            *dst = *byte;
        }
    }
    out
}
