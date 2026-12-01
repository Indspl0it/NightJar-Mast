//! Snapshot file encoding and checked decoding.

use crate::crash::{CrashMarker, FromState, MAX_SNAPSHOT_BYTES};
use crate::ring::{MAX_PAYLOAD_LEN, RingRecord};

/// File magic.
pub const MAGIC: [u8; 4] = *b"NJCS";
/// File format version.
pub const VERSION: u32 = 1;
/// Length of the file header.
pub const FILE_HEADER_LEN: usize = 48;
/// Length of the CRC after the records.
pub const FILE_TRAILER_LEN: usize = 4;
/// Length of the header of one record.
pub const RECORD_HEADER_LEN: usize = 22;

/// A decoded snapshot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Snapshot {
    /// The crash marker.
    pub marker: CrashMarker,
    /// The records, in seq order.
    pub records: Vec<RingRecord>,
}

impl Snapshot {
    /// The seq of the last record. `None` when the snapshot has no record.
    pub fn last_seq(&self) -> Option<u64> {
        self.records.last().map(|r| r.seq)
    }
}

/// The encoded length of one record. `None` on overflow.
pub(crate) fn record_len(record: &RingRecord) -> Option<usize> {
    RECORD_HEADER_LEN.checked_add(record.payload.len())
}

/// Encodes a snapshot. `None` when it would be longer than [`MAX_SNAPSHOT_BYTES`], when a
/// payload is longer than the ring allows or longer than a u32, or when the records are not in
/// strictly rising seq order.
pub fn encode_snapshot(marker: &CrashMarker, records: &[RingRecord]) -> Option<Vec<u8>> {
    let mut total = FILE_HEADER_LEN.checked_add(FILE_TRAILER_LEN)?;
    let mut previous: Option<u64> = None;
    for record in records {
        if record.payload.len() > MAX_PAYLOAD_LEN || previous.is_some_and(|p| record.seq <= p) {
            return None;
        }
        previous = Some(record.seq);
        total = total.checked_add(record_len(record)?)?;
    }
    if total > MAX_SNAPSHOT_BYTES {
        return None;
    }
    let count = u32::try_from(records.len()).ok()?;
    let first = records.first().map_or(0, |r| r.seq);
    let last = records.last().map_or(0, |r| r.seq);

    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&MAGIC);
    out.extend_from_slice(&VERSION.to_le_bytes());
    out.extend_from_slice(&marker.seq.to_le_bytes());
    out.extend_from_slice(&marker.ts_elapsed_ns.to_le_bytes());
    out.push(marker.from_state.code());
    out.extend_from_slice(&[0, 0, 0]);
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&first.to_le_bytes());
    out.extend_from_slice(&last.to_le_bytes());
    for record in records {
        let len = u32::try_from(record.payload.len()).ok()?;
        out.extend_from_slice(&record.seq.to_le_bytes());
        out.extend_from_slice(&record.ts_elapsed_ns.to_le_bytes());
        out.extend_from_slice(&record.kind.to_le_bytes());
        out.extend_from_slice(&len.to_le_bytes());
        out.extend_from_slice(&record.payload);
    }
    let crc = crc32c::crc32c(&out);
    out.extend_from_slice(&crc.to_le_bytes());
    Some(out)
}

/// A cursor that reads little-endian values and never passes the end.
struct Reader<'a> {
    rest: &'a [u8],
}

impl<'a> Reader<'a> {
    fn take(&mut self, len: usize) -> Option<&'a [u8]> {
        let (head, tail) = self.rest.split_at_checked(len)?;
        self.rest = tail;
        Some(head)
    }

    fn array<const N: usize>(&mut self) -> Option<[u8; N]> {
        let (head, tail) = self.rest.split_first_chunk::<N>()?;
        self.rest = tail;
        Some(*head)
    }

    fn u16(&mut self) -> Option<u16> {
        self.array::<2>().map(u16::from_le_bytes)
    }

    fn u32(&mut self) -> Option<u32> {
        self.array::<4>().map(u32::from_le_bytes)
    }

    fn u64(&mut self) -> Option<u64> {
        self.array::<8>().map(u64::from_le_bytes)
    }
}

/// The header fields after the magic and the version.
type HeaderFields = (u64, u64, [u8; 4], u32, u64, u64);

fn read_header_fields(r: &mut Reader<'_>) -> Option<HeaderFields> {
    let seq = r.u64()?;
    let ts = r.u64()?;
    let state = r.array::<4>()?;
    let count = r.u32()?;
    let first = r.u64()?;
    let last = r.u64()?;
    Some((seq, ts, state, count, first, last))
}

/// Decodes a snapshot file. Returns a short reason when the bytes are not a valid snapshot.
pub fn decode_snapshot(bytes: &[u8]) -> Result<Snapshot, &'static str> {
    if bytes.len() > MAX_SNAPSHOT_BYTES {
        return Err("file is longer than the snapshot limit");
    }
    let body_len = bytes
        .len()
        .checked_sub(FILE_TRAILER_LEN)
        .filter(|len| *len >= FILE_HEADER_LEN)
        .ok_or("file is shorter than the header")?;
    let (body, trailer) = bytes
        .split_at_checked(body_len)
        .ok_or("file is truncated")?;
    let stored: [u8; 4] = trailer.try_into().map_err(|_| "file is truncated")?;
    if crc32c::crc32c(body) != u32::from_le_bytes(stored) {
        return Err("checksum does not match");
    }

    let mut r = Reader { rest: body };
    if r.array::<4>() != Some(MAGIC) {
        return Err("not a snapshot file");
    }
    if r.u32() != Some(VERSION) {
        return Err("unknown snapshot version");
    }
    let (seq, ts, state, count, first, last) =
        read_header_fields(&mut r).ok_or("header is truncated")?;
    let [state_code, pad_a, pad_b, pad_c] = state;
    if pad_a != 0 || pad_b != 0 || pad_c != 0 {
        return Err("header padding is not zero");
    }
    let marker = CrashMarker {
        seq,
        ts_elapsed_ns: ts,
        from_state: FromState::from_code(state_code),
    };

    // Every record needs at least its header, so the count is bounded by the body length
    // before any allocation.
    let count = usize::try_from(count).map_err(|_| "record count is too large")?;
    let max_records = r.rest.len().checked_div(RECORD_HEADER_LEN).unwrap_or(0);
    if count > max_records {
        return Err("record count does not fit the file");
    }
    let mut records = Vec::with_capacity(count);
    let mut previous: Option<u64> = None;
    for _ in 0..count {
        let seq = r.u64().ok_or("record is truncated")?;
        let ts = r.u64().ok_or("record is truncated")?;
        let kind = r.u16().ok_or("record is truncated")?;
        let len = r.u32().ok_or("record is truncated")?;
        let len = usize::try_from(len).map_err(|_| "record is too long")?;
        if len > MAX_PAYLOAD_LEN {
            return Err("record is longer than the ring allows");
        }
        if previous.is_some_and(|p| seq <= p) || seq >= marker.seq {
            return Err("record seqs are out of order");
        }
        previous = Some(seq);
        let payload = r.take(len).ok_or("record is truncated")?;
        records.push(RingRecord {
            seq,
            ts_elapsed_ns: ts,
            kind,
            payload: payload.to_vec(),
        });
    }
    if !r.rest.is_empty() {
        return Err("bytes after the last record");
    }
    let expected_first = records.first().map_or(0, |r| r.seq);
    let expected_last = records.last().map_or(0, |r| r.seq);
    if first != expected_first || last != expected_last {
        return Err("header seq range does not match the records");
    }
    Ok(Snapshot { marker, records })
}

#[cfg(test)]
#[allow(
    clippy::arithmetic_side_effects,
    reason = "test code: an overflow panic fails the test, which is wanted"
)]
mod tests {
    use super::*;

    fn record(seq: u64, payload: &[u8]) -> RingRecord {
        RingRecord {
            seq,
            ts_elapsed_ns: seq.saturating_mul(10),
            kind: 0x0E01,
            payload: payload.to_vec(),
        }
    }

    fn marker(seq: u64) -> CrashMarker {
        CrashMarker {
            seq,
            ts_elapsed_ns: 1_000,
            from_state: FromState::Running,
        }
    }

    #[test]
    fn snapshot_round_trips() {
        let records = vec![record(3, b"abc"), record(5, b""), record(9, &[7; 100])];
        let bytes = encode_snapshot(&marker(10), &records).unwrap();
        assert_eq!(bytes.len(), 48 + 22 * 3 + 103 + 4);
        let snap = decode_snapshot(&bytes).unwrap();
        assert_eq!(snap.marker, marker(10));
        assert_eq!(snap.records, records);
        assert_eq!(snap.last_seq(), Some(9));
    }

    #[test]
    fn empty_snapshot_round_trips() {
        let bytes = encode_snapshot(&marker(1), &[]).unwrap();
        assert_eq!(bytes.len(), 52);
        let snap = decode_snapshot(&bytes).unwrap();
        assert!(snap.records.is_empty());
        assert_eq!(snap.last_seq(), None);
    }

    #[test]
    fn encode_refuses_bad_input() {
        assert!(encode_snapshot(&marker(10), &[record(5, b""), record(5, b"")]).is_none());
        assert!(encode_snapshot(&marker(10), &[record(5, b""), record(4, b"")]).is_none());
        let big = vec![0u8; MAX_PAYLOAD_LEN];
        let many: Vec<RingRecord> = (1..=9).map(|s| record(s, &big)).collect();
        assert!(encode_snapshot(&marker(100), &many).is_none());
    }

    #[test]
    fn every_damaged_byte_is_refused() {
        let bytes = encode_snapshot(&marker(10), &[record(3, b"abc")]).unwrap();
        for i in 0..bytes.len() {
            let mut bad = bytes.clone();
            bad[i] ^= 0x40;
            assert!(decode_snapshot(&bad).is_err(), "byte {i}");
        }
        for cut in 0..bytes.len() {
            assert!(decode_snapshot(&bytes[..cut]).is_err(), "cut {cut}");
        }
    }

    #[test]
    fn records_at_or_above_the_marker_are_refused() {
        // Encode with a valid marker, then rewrite the marker seq and the CRC.
        let mut bytes = encode_snapshot(&marker(10), &[record(3, b"x")]).unwrap();
        bytes[8..16].copy_from_slice(&3u64.to_le_bytes());
        let body = bytes.len() - 4;
        let crc = crc32c::crc32c(&bytes[..body]);
        bytes[body..].copy_from_slice(&crc.to_le_bytes());
        assert_eq!(decode_snapshot(&bytes), Err("record seqs are out of order"));
    }

    #[test]
    fn a_huge_count_is_refused_before_allocation() {
        let mut bytes = encode_snapshot(&marker(10), &[]).unwrap();
        bytes[28..32].copy_from_slice(&u32::MAX.to_le_bytes());
        let body = bytes.len() - 4;
        let crc = crc32c::crc32c(&bytes[..body]);
        bytes[body..].copy_from_slice(&crc.to_le_bytes());
        assert_eq!(
            decode_snapshot(&bytes),
            Err("record count does not fit the file")
        );
    }
}
