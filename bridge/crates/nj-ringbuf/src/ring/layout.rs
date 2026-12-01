//! On-disk layout of the ring file: header, entries and checksums.
//!
//! All integers are little-endian. The file is one header page followed by
//! the data region:
//!
//! ```text
//! file offset 0      header page (HEADER_LEN bytes)
//!   0  magic       [u8; 4]  "NJRB"
//!   4  version     u32
//!   8  write_off   u64      data offset where the next entry goes
//!  16  commit_seq  u64      sequence number of the last committed record
//!  24  data_len    u64      length of the data region in bytes
//!  32  salt        u64      random per ring, mixed into every entry checksum
//!  40  header_crc  u32      CRC-32C of magic, version, data_len and salt
//!  44  zero up to HEADER_LEN
//! file offset HEADER_LEN   data region (data_len bytes)
//! ```
//!
//! An entry in the data region starts at a multiple of [`ENTRY_ALIGN`]:
//!
//! ```text
//!   0  len            u32   payload length
//!   4  crc32c         u32   CRC-32C of salt, len, seq, ts, kind and payload
//!   8  seq            u64
//!  16  ts_elapsed_ns  u64
//!  24  kind           u16
//!  26  payload        [u8; len]
//!      zero padding up to the next multiple of ENTRY_ALIGN
//! ```
//!
//! A wrap marker is an entry with kind [`WRAP_KIND`] and no payload. It says
//! "the next entry is at data offset 0". Its `seq` is the sequence number of
//! the last record written before it. When fewer than [`MIN_ENTRY_LEN`] bytes
//! are left before the end of the data region, the next entry is also at
//! offset 0, without a marker.
//!
//! The salt makes the checksum secret to the bridge. Payloads hold modem data
//! that a hostile network can shape. Without the salt, such a payload could
//! hold bytes that look like a valid entry to the recovery scan.

use std::hash::{BuildHasher, Hash};
use std::time::{SystemTime, UNIX_EPOCH};

/// The four bytes at the start of a ring file.
pub const MAGIC: [u8; 4] = *b"NJRB";
/// The layout version that this code writes and reads.
pub const VERSION: u32 = 1;
/// Length of the header page. The data region starts at this file offset.
pub const HEADER_LEN: usize = 4096;
/// Length of the fixed part of an entry, before the payload.
pub const ENTRY_HEADER_LEN: usize = 26;
/// Every entry starts at a multiple of this many bytes.
pub const ENTRY_ALIGN: usize = 8;
/// `ENTRY_ALIGN - 1`, for bit masks.
const ALIGN_MASK: usize = 7;
/// Length of the smallest entry (an entry with no payload, padded).
pub const MIN_ENTRY_LEN: usize = 32;
/// The entry kind reserved for wrap markers. Records cannot use it.
pub const WRAP_KIND: u16 = u16::MAX;
/// The largest payload that one record can carry, in bytes (1 MiB).
pub const MAX_PAYLOAD_LEN: usize = 1_048_576;

const OFF_MAGIC: usize = 0;
const OFF_VERSION: usize = 4;
/// Header offset of `write_off`. It is a multiple of 8.
pub const OFF_WRITE_OFF: usize = 8;
/// Header offset of `commit_seq`. It is a multiple of 8.
pub const OFF_COMMIT_SEQ: usize = 16;
const OFF_DATA_LEN: usize = 24;
const OFF_SALT: usize = 32;
const OFF_HEADER_CRC: usize = 40;
/// Number of header bytes that carry fields.
pub const HEADER_FIELDS_LEN: usize = 44;

const E_LEN: usize = 0;
const E_CRC: usize = 4;
const E_SEQ: usize = 8;
const E_TS: usize = 16;
const E_KIND: usize = 24;

/// The header fields, as read from a file.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Header {
    /// True when the first four bytes are [`MAGIC`].
    pub magic_ok: bool,
    /// The layout version.
    pub version: u32,
    /// Data offset where the next entry goes.
    pub write_off: u64,
    /// Sequence number of the last committed record.
    pub commit_seq: u64,
    /// Length of the data region.
    pub data_len: u64,
    /// Checksum salt.
    pub salt: u64,
    /// True when the stored header checksum matches magic, version, data_len and salt.
    pub crc_ok: bool,
}

impl Header {
    /// True when magic, version and the header checksum are all valid.
    ///
    /// These fields never change after the ring is set up, so a valid
    /// identity means `commit_seq` is from this ring and can seed a new one.
    pub fn identity_ok(&self) -> bool {
        self.magic_ok && self.version == VERSION && self.crc_ok
    }

    /// The `commit_seq` to carry into a cleared ring, or 0.
    ///
    /// A header rewrite stores `commit_seq` (with the same value) before the
    /// salt and the header checksum. A kill between the salt and checksum
    /// stores leaves magic and version valid but the checksum wrong. The
    /// `commit_seq` field is still right then, so it is used whenever magic
    /// and version match. This keeps seqs from going back.
    pub fn seed(&self) -> u64 {
        if self.magic_ok && self.version == VERSION {
            self.commit_seq
        } else {
            0
        }
    }
}

fn read_u16(buf: &[u8], off: usize) -> Option<u16> {
    let end = off.checked_add(2)?;
    let bytes: [u8; 2] = buf.get(off..end)?.try_into().ok()?;
    Some(u16::from_le_bytes(bytes))
}

fn read_u32(buf: &[u8], off: usize) -> Option<u32> {
    let end = off.checked_add(4)?;
    let bytes: [u8; 4] = buf.get(off..end)?.try_into().ok()?;
    Some(u32::from_le_bytes(bytes))
}

fn read_u64(buf: &[u8], off: usize) -> Option<u64> {
    let end = off.checked_add(8)?;
    let bytes: [u8; 8] = buf.get(off..end)?.try_into().ok()?;
    Some(u64::from_le_bytes(bytes))
}

fn put(buf: &mut [u8], off: usize, bytes: &[u8]) -> Option<()> {
    let end = off.checked_add(bytes.len())?;
    buf.get_mut(off..end)?.copy_from_slice(bytes);
    Some(())
}

/// CRC-32C over the header fields that never change.
fn header_crc(version: u32, data_len: u64, salt: u64) -> u32 {
    let crc = crc32c::crc32c(&MAGIC);
    let crc = crc32c::crc32c_append(crc, &version.to_le_bytes());
    let crc = crc32c::crc32c_append(crc, &data_len.to_le_bytes());
    crc32c::crc32c_append(crc, &salt.to_le_bytes())
}

/// Reads the header fields. Returns `None` when `buf` is shorter than the fields.
pub fn decode_header(buf: &[u8]) -> Option<Header> {
    let magic = buf.get(OFF_MAGIC..OFF_VERSION)?;
    let version = read_u32(buf, OFF_VERSION)?;
    let write_off = read_u64(buf, OFF_WRITE_OFF)?;
    let commit_seq = read_u64(buf, OFF_COMMIT_SEQ)?;
    let data_len = read_u64(buf, OFF_DATA_LEN)?;
    let salt = read_u64(buf, OFF_SALT)?;
    let stored_crc = read_u32(buf, OFF_HEADER_CRC)?;
    Some(Header {
        magic_ok: magic == MAGIC,
        version,
        write_off,
        commit_seq,
        data_len,
        salt,
        crc_ok: stored_crc == header_crc(version, data_len, salt),
    })
}

/// Writes every header field except the magic into `buf` (the header page).
///
/// The fields go in this order: version, `write_off`, `commit_seq`,
/// `data_len`, salt, header checksum. `commit_seq` comes before the salt, so
/// [`Header::seed`] can still read it if a kill stops the rewrite between
/// the salt and the checksum. The caller writes the magic last with [`write_magic`], so a kill before
/// that point leaves a header that fails validation.
pub fn encode_header_body(
    buf: &mut [u8],
    data_len: u64,
    salt: u64,
    commit_seq: u64,
    write_off: u64,
) -> Option<()> {
    put(buf, OFF_VERSION, &VERSION.to_le_bytes())?;
    put(buf, OFF_WRITE_OFF, &write_off.to_le_bytes())?;
    put(buf, OFF_COMMIT_SEQ, &commit_seq.to_le_bytes())?;
    put(buf, OFF_DATA_LEN, &data_len.to_le_bytes())?;
    put(buf, OFF_SALT, &salt.to_le_bytes())?;
    put(
        buf,
        OFF_HEADER_CRC,
        &header_crc(VERSION, data_len, salt).to_le_bytes(),
    )
}

/// Writes the magic into `buf` (the header page).
pub fn write_magic(buf: &mut [u8]) -> Option<()> {
    put(buf, OFF_MAGIC, &MAGIC)
}

/// Rounds `n` up to a multiple of [`ENTRY_ALIGN`]. `None` on overflow.
pub fn align_up(n: usize) -> Option<usize> {
    Some(n.checked_add(ALIGN_MASK)? & !ALIGN_MASK)
}

/// True when `off` is a multiple of [`ENTRY_ALIGN`].
pub fn is_aligned(off: usize) -> bool {
    off & ALIGN_MASK == 0
}

/// Total entry length, padding included, for a payload of `payload_len` bytes.
pub fn entry_len(payload_len: usize) -> Option<usize> {
    align_up(ENTRY_HEADER_LEN.checked_add(payload_len)?)
}

/// True when an entry cannot start at `off`, because fewer than
/// [`MIN_ENTRY_LEN`] bytes are left before `data_len`. The next entry is
/// then at offset 0.
pub fn wraps_here(data_len: usize, off: usize) -> bool {
    data_len.saturating_sub(off) < MIN_ENTRY_LEN
}

fn entry_crc(salt: u64, len_field: &[u8], rest: &[u8]) -> u32 {
    let crc = crc32c::crc32c(&salt.to_le_bytes());
    let crc = crc32c::crc32c_append(crc, len_field);
    crc32c::crc32c_append(crc, rest)
}

/// One parsed entry. Offsets are data-region offsets.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Entry {
    /// Sequence number.
    pub seq: u64,
    /// `CLOCK_BOOTTIME` nanoseconds that the writer gave.
    pub ts_elapsed_ns: u64,
    /// Entry kind. [`WRAP_KIND`] for a wrap marker.
    pub kind: u16,
    /// Offset of the first payload byte.
    pub payload_start: usize,
    /// Payload length.
    pub payload_len: usize,
    /// Total entry length, padding included.
    pub size: usize,
}

impl Entry {
    /// True for a wrap marker.
    pub fn is_marker(&self) -> bool {
        self.kind == WRAP_KIND
    }
}

/// Parses and checks the entry at `off`.
///
/// Returns `None` unless the whole entry fits in `data`, its payload is at
/// most `max_payload` bytes, its checksum is valid, a marker has no payload,
/// a record has `1 <= seq <= max_seq` and a marker has `seq <= max_seq`.
/// The cheap checks run before the checksum, so a scan over zeroed or stale
/// bytes is fast.
pub fn parse_entry(
    data: &[u8],
    off: usize,
    salt: u64,
    max_payload: usize,
    max_seq: u64,
) -> Option<Entry> {
    if !is_aligned(off) || wraps_here(data.len(), off) {
        return None;
    }
    let remaining = data.len().checked_sub(off)?;
    let payload_len = usize::try_from(read_u32(data, off.checked_add(E_LEN)?)?).ok()?;
    if payload_len > max_payload {
        return None;
    }
    let size = entry_len(payload_len)?;
    if size > remaining {
        return None;
    }
    let seq = read_u64(data, off.checked_add(E_SEQ)?)?;
    let kind = read_u16(data, off.checked_add(E_KIND)?)?;
    let is_marker = kind == WRAP_KIND;
    if seq > max_seq || (is_marker && payload_len != 0) || (!is_marker && seq == 0) {
        return None;
    }
    let len_start = off.checked_add(E_LEN)?;
    let len_field = data.get(len_start..len_start.checked_add(4)?)?;
    let rest_start = off.checked_add(E_SEQ)?;
    let payload_start = off.checked_add(ENTRY_HEADER_LEN)?;
    let payload_end = payload_start.checked_add(payload_len)?;
    let rest = data.get(rest_start..payload_end)?;
    let stored_crc = read_u32(data, off.checked_add(E_CRC)?)?;
    if stored_crc != entry_crc(salt, len_field, rest) {
        return None;
    }
    Some(Entry {
        seq,
        ts_elapsed_ns: read_u64(data, off.checked_add(E_TS)?)?,
        kind,
        payload_start,
        payload_len,
        size,
    })
}

/// Writes one entry into `slot`, which must be exactly [`entry_len`] long.
///
/// Returns `None` when `slot` has the wrong length or the payload is longer
/// than `u32::MAX`.
pub fn encode_entry(
    slot: &mut [u8],
    salt: u64,
    seq: u64,
    ts_elapsed_ns: u64,
    kind: u16,
    payload: &[u8],
) -> Option<()> {
    if slot.len() != entry_len(payload.len())? {
        return None;
    }
    let len_field = u32::try_from(payload.len()).ok()?.to_le_bytes();
    put(slot, E_LEN, &len_field)?;
    put(slot, E_SEQ, &seq.to_le_bytes())?;
    put(slot, E_TS, &ts_elapsed_ns.to_le_bytes())?;
    put(slot, E_KIND, &kind.to_le_bytes())?;
    put(slot, ENTRY_HEADER_LEN, payload)?;
    let payload_end = ENTRY_HEADER_LEN.checked_add(payload.len())?;
    slot.get_mut(payload_end..)?.fill(0);
    let crc = entry_crc(salt, &len_field, slot.get(E_SEQ..payload_end)?);
    put(slot, E_CRC, &crc.to_le_bytes())
}

/// Data offset of the entry after the entry `e` at `off`.
pub fn next_off(data_len: usize, off: usize, e: &Entry) -> usize {
    if e.is_marker() {
        return 0;
    }
    match off.checked_add(e.size) {
        Some(n) if !wraps_here(data_len, n) => n,
        _ => 0,
    }
}

/// A new random checksum salt.
///
/// `RandomState` keys come from the operating system random source, so no
/// extra dependency is needed. Time and process id add more variation.
pub fn new_salt() -> u64 {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let state = std::collections::hash_map::RandomState::new();
    let mut hasher = state.build_hasher();
    nanos.hash(&mut hasher);
    std::process::id().hash(&mut hasher);
    std::hash::Hasher::finish(&hasher)
}

#[cfg(test)]
mod tests {
    // Test code: an overflow panic here fails the test, which is wanted.
    #![allow(clippy::arithmetic_side_effects)]
    use super::*;

    const SALT: u64 = 0x0123_4567_89ab_cdef;

    fn encoded(seq: u64, kind: u16, payload: &[u8]) -> Vec<u8> {
        let mut buf = vec![0u8; entry_len(payload.len()).unwrap()];
        encode_entry(&mut buf, SALT, seq, 99, kind, payload).unwrap();
        buf
    }

    #[test]
    fn entry_round_trips_and_is_padded() {
        let buf = encoded(7, 3, b"abc");
        assert_eq!(buf.len(), 32);
        let e = parse_entry(&buf, 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).unwrap();
        assert_eq!(
            (e.seq, e.ts_elapsed_ns, e.kind, e.payload_len, e.size),
            (7, 99, 3, 3, 32)
        );
        assert_eq!(&buf[e.payload_start..e.payload_start + 3], b"abc");
        assert!(buf[29..].iter().all(|&b| b == 0));
    }

    #[test]
    fn entry_lengths_are_aligned() {
        assert_eq!(entry_len(0), Some(32));
        assert_eq!(entry_len(6), Some(32));
        assert_eq!(entry_len(7), Some(40));
        assert_eq!(entry_len(usize::MAX), None);
    }

    #[test]
    fn wrong_salt_or_flipped_bit_fails() {
        let buf = encoded(1, 0, b"payload");
        assert!(parse_entry(&buf, 0, SALT ^ 1, MAX_PAYLOAD_LEN, u64::MAX).is_none());
        for i in 0..buf.len() - 1 {
            let mut bad = buf.clone();
            bad[i] ^= 0x01;
            // Padding bytes are not covered by the checksum.
            if i >= ENTRY_HEADER_LEN + 7 {
                continue;
            }
            assert!(
                parse_entry(&bad, 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none(),
                "bit flip at {i}"
            );
        }
    }

    #[test]
    fn seq_limits_are_checked_before_use() {
        let buf = encoded(5, 0, b"");
        assert!(parse_entry(&buf, 0, SALT, MAX_PAYLOAD_LEN, 4).is_none());
        assert!(parse_entry(&buf, 0, SALT, MAX_PAYLOAD_LEN, 5).is_some());
        let zero_seq = encoded(0, 0, b"");
        assert!(parse_entry(&zero_seq, 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none());
    }

    #[test]
    fn marker_must_have_no_payload() {
        let marker = encoded(0, WRAP_KIND, b"");
        let e = parse_entry(&marker, 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).unwrap();
        assert!(e.is_marker());
        let bad_marker = encoded(3, WRAP_KIND, b"x");
        assert!(parse_entry(&bad_marker, 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none());
    }

    #[test]
    fn truncated_oversize_and_unaligned_input_is_refused() {
        let buf = encoded(1, 0, b"0123456789");
        assert!(parse_entry(&buf[..buf.len() - 8], 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none());
        assert!(parse_entry(&buf, 0, SALT, 9, u64::MAX).is_none());
        let mut shifted = vec![0u8; 4];
        shifted.extend_from_slice(&buf);
        assert!(parse_entry(&shifted, 4, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none());
        let mut huge_len = buf.clone();
        huge_len[..4].copy_from_slice(&u32::MAX.to_le_bytes());
        assert!(parse_entry(&huge_len, 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none());
        assert!(parse_entry(&[], 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none());
        assert!(parse_entry(&buf, usize::MAX - 7, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_none());
    }

    #[test]
    fn encode_refuses_wrong_slot_length() {
        let mut slot = vec![0u8; 40];
        assert!(encode_entry(&mut slot, SALT, 1, 0, 0, b"abc").is_none());
    }

    #[test]
    fn header_round_trips_and_detects_damage() {
        let mut page = vec![0u8; HEADER_LEN];
        encode_header_body(&mut page, 1 << 20, SALT, 42, 64).unwrap();
        assert!(!decode_header(&page).unwrap().identity_ok());
        write_magic(&mut page).unwrap();
        let h = decode_header(&page).unwrap();
        assert!(h.identity_ok());
        assert_eq!(
            (h.write_off, h.commit_seq, h.data_len, h.salt),
            (64, 42, 1 << 20, SALT)
        );
        let mut bad = page.clone();
        bad[OFF_SALT] ^= 1;
        assert!(!decode_header(&bad).unwrap().identity_ok());
        assert!(decode_header(&page[..HEADER_FIELDS_LEN - 1]).is_none());
    }

    #[test]
    fn next_offset_wraps_in_tail_zone_and_after_marker() {
        let data_len = 4096;
        let rec = Entry {
            seq: 1,
            ts_elapsed_ns: 0,
            kind: 0,
            payload_start: 26,
            payload_len: 0,
            size: 32,
        };
        assert_eq!(next_off(data_len, 0, &rec), 32);
        assert_eq!(next_off(data_len, 4096 - 64, &rec), 4096 - 32);
        assert_eq!(next_off(data_len, 4096 - 32, &rec), 0);
        let marker = Entry {
            kind: WRAP_KIND,
            ..rec
        };
        assert_eq!(next_off(data_len, 64, &marker), 0);
        assert!(wraps_here(data_len, 4096 - 24));
        assert!(!wraps_here(data_len, 4096 - 32));
    }
}
