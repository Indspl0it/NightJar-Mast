//! Recovery scan: rebuilds the in-memory ring state from the data region.
//!
//! The scan runs when the ring opens and when a read finds a corrupt entry.
//! It trusts nothing in the data region without a valid salted checksum. It
//! never allocates in proportion to the input and every loop has a byte
//! budget, so corrupt input cannot make it panic or run without end.
//!
//! Steps:
//!
//! 0. Clear newer entries. Every valid entry with a seq above `commit_seq`
//!    is set to zero (see [`clear_newer_entries`]). After a kill this is at
//!    most the one uncommitted record. After power loss the header page can
//!    be older than data pages, and then there can be more of them.
//! 1. Commit fix-up. The writer stores `commit_seq` before `write_off`. If a
//!    kill came between the two stores, the record with seq `commit_seq` is at
//!    `write_off` (or at offset 0, after a wrap marker at `write_off`). The
//!    scan then moves `write_off` past it.
//! 2. Head search. The oldest live record is the first valid record after
//!    `write_off` in ring order. The scan steps forward in `ENTRY_ALIGN`
//!    steps from `write_off`. It follows wrap markers at or after
//!    `write_off`, because the bytes after a marker hold only evicted data.
//! 3. Chain walk. From the head, the scan follows entries until it comes
//!    back to `write_off`. Each record must have a seq above the one before
//!    it and at most `commit_seq`, and must not cross `write_off`. When an
//!    entry is not valid, the scan steps forward to the next valid record and
//!    counts the skipped bytes as corrupt.

use super::index::SeqIndex;
use super::layout::{ENTRY_ALIGN, Entry, next_off, parse_entry, wraps_here};

/// The result of a recovery scan.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Scan {
    /// Data offset where the next entry goes.
    pub write_off: usize,
    /// Data offset of the oldest live record. Equal to `write_off` when empty.
    pub head_off: usize,
    /// Seq of the oldest live record. 0 when empty.
    pub head_seq: u64,
    /// Seq of the newest live record. 0 when empty.
    pub tail_seq: u64,
    /// Number of live records.
    pub live_records: u64,
    /// Bytes skipped inside the live region because they did not parse.
    pub corrupt_bytes: u64,
}

/// What the scan needs to know about the ring.
#[derive(Debug, Clone, Copy)]
pub struct ScanInput<'a> {
    /// The data region.
    pub data: &'a [u8],
    /// Checksum salt from the header.
    pub salt: u64,
    /// Payload limit of this ring.
    pub max_payload: usize,
    /// `write_off` from the header. It must be aligned and outside the tail zone.
    pub write_off: usize,
    /// `commit_seq` from the header.
    pub commit_seq: u64,
}

impl ScanInput<'_> {
    fn parse(&self, off: usize, max_seq: u64) -> Option<Entry> {
        parse_entry(self.data, off, self.salt, self.max_payload, max_seq)
    }

    fn data_len(&self) -> usize {
        self.data.len()
    }
}

/// True when an entry of `size` bytes at `pos` crosses the write position `w`.
fn straddles(pos: usize, size: usize, w: usize) -> bool {
    pos < w && pos.checked_add(size).is_none_or(|end| end > w)
}

/// Step 1: returns the corrected write offset. Entries with seq above
/// `commit_seq` are already cleared by [`clear_newer_entries`].
fn fix_up_commit(input: &ScanInput<'_>) -> usize {
    let w = input.write_off;
    let cs = input.commit_seq;
    let dl = input.data_len();
    match input.parse(w, cs) {
        Some(m) if m.is_marker() => {
            if w == 0 {
                return w;
            }
            match input.parse(0, cs) {
                Some(r) if !r.is_marker() && r.seq == cs => next_off(dl, 0, &r),
                _ => w,
            }
        }
        Some(r) if r.seq == cs => next_off(dl, w, &r),
        _ => w,
    }
}

/// Data offset of a record found by [`find_record`].
struct Found {
    pos: usize,
}

/// Steps forward from `start` to the first valid record with seq above
/// `prev_seq`, and stops on reaching `w`. Also returns the bytes stepped
/// over (wrap jumps are not counted). A `start` equal to `w` scans one
/// full lap. Wrap markers at or after `w` with seq of at least `prev_seq`
/// send the scan to offset 0.
fn find_record(
    input: &ScanInput<'_>,
    start: usize,
    w: usize,
    prev_seq: u64,
) -> (Option<Found>, u64) {
    let dl = input.data_len();
    let budget = if start == w {
        dl
    } else if start < w {
        w.saturating_sub(start)
    } else {
        dl.saturating_sub(start).saturating_add(w)
    };
    let mut pos = start;
    let mut consumed: usize = 0;
    let mut stepped: u64 = 0;
    while consumed < budget {
        if wraps_here(dl, pos) {
            consumed = consumed.saturating_add(dl.saturating_sub(pos).max(ENTRY_ALIGN));
            pos = 0;
            continue;
        }
        match input.parse(pos, input.commit_seq) {
            Some(m) if m.is_marker() && pos >= w && m.seq >= prev_seq => {
                consumed = consumed.saturating_add(dl.saturating_sub(pos).max(ENTRY_ALIGN));
                pos = 0;
            }
            Some(r) if !r.is_marker() && r.seq > prev_seq && !straddles(pos, r.size, w) => {
                return (Some(Found { pos }), stepped);
            }
            _ => {
                consumed = consumed.saturating_add(ENTRY_ALIGN);
                stepped = stepped.saturating_add(ENTRY_ALIGN as u64);
                pos = match pos.checked_add(ENTRY_ALIGN) {
                    Some(p) => p,
                    None => return (None, stepped),
                };
            }
        }
    }
    (None, stepped)
}

/// Skips a bad entry at `bad_pos` inside the live region: steps forward to
/// the next valid record with seq above `prev_seq`, before the write position.
///
/// Returns that record's offset (or `None` when no record is left before the
/// write position) and the bytes skipped, the bad entry's first step included.
pub fn resync(input: &ScanInput<'_>, bad_pos: usize, prev_seq: u64) -> (Option<usize>, u64) {
    let dl = input.data_len();
    let w = input.write_off;
    let first_step = ENTRY_ALIGN as u64;
    let mut from = bad_pos.saturating_add(ENTRY_ALIGN);
    if wraps_here(dl, from) {
        from = 0;
    }
    if from == w {
        return (None, first_step);
    }
    let (found, stepped) = find_record(input, from, w, prev_seq);
    (found.map(|f| f.pos), stepped.saturating_add(first_step))
}

/// Sets to zero every valid entry in `data` with a seq above `commit_seq`
/// and returns how many it cleared.
///
/// The header says that nothing after `commit_seq` was committed. Such an
/// entry is the record that a kill stopped before its commit, or, after
/// power loss, records whose data pages reached storage while the newer
/// header page did not. The next appends use those seqs again, so the old
/// entries must not stay valid: a later scan or replay would see two
/// records with one seq.
///
/// The sweep goes through the data region once. A valid entry is passed in
/// one step of its full size, so the sweep does not read the payload of a
/// valid record as possible entries. In a full ring this is one checksum for
/// each record. Bytes that are not a valid entry are passed in `ENTRY_ALIGN`
/// steps. The payload of a record that stays valid is never changed.
pub fn clear_newer_entries(data: &mut [u8], salt: u64, max_payload: usize, commit_seq: u64) -> u64 {
    let mut cleared: u64 = 0;
    let mut pos: usize = 0;
    while !wraps_here(data.len(), pos) {
        let step = match parse_entry(data, pos, salt, max_payload, u64::MAX) {
            Some(e) => {
                if e.seq > commit_seq {
                    let end = pos.saturating_add(e.size);
                    if let Some(bytes) = data.get_mut(pos..end) {
                        bytes.fill(0);
                    }
                    cleared = cleared.saturating_add(1);
                }
                e.size
            }
            None => ENTRY_ALIGN,
        };
        pos = match pos.checked_add(step) {
            Some(p) => p,
            None => break,
        };
    }
    cleared
}

/// Runs the full recovery scan and refills `index` with the live records.
pub fn scan(input: &ScanInput<'_>, index: &mut SeqIndex) -> Scan {
    index.clear();
    let dl = input.data_len();
    let w = fix_up_commit(input);
    let empty = Scan {
        write_off: w,
        head_off: w,
        head_seq: 0,
        tail_seq: 0,
        live_records: 0,
        corrupt_bytes: 0,
    };
    let fixed = ScanInput {
        write_off: w,
        ..*input
    };
    let Some(head) = find_record(&fixed, w, w, 0).0 else {
        return empty;
    };

    let mut result = Scan {
        head_off: head.pos,
        ..empty
    };
    let mut pos = head.pos;
    let mut prev_seq: u64 = 0;
    let mut walked: usize = 0;
    let mut first = true;
    loop {
        if (!first && pos == w) || walked > dl {
            break;
        }
        first = false;
        match fixed.parse(pos, input.commit_seq) {
            Some(r) if !r.is_marker() && r.seq > prev_seq && !straddles(pos, r.size, w) => {
                if result.live_records == 0 {
                    result.head_off = pos;
                    result.head_seq = r.seq;
                }
                result.live_records = result.live_records.saturating_add(1);
                result.tail_seq = r.seq;
                prev_seq = r.seq;
                index.note(r.seq, pos);
                walked = walked.saturating_add(r.size);
                pos = next_off(dl, pos, &r);
            }
            Some(m) if m.is_marker() && pos > w && m.seq >= prev_seq => {
                walked = walked.saturating_add(dl.saturating_sub(pos));
                pos = 0;
            }
            _ => {
                let (found, stepped) = resync(&fixed, pos, prev_seq);
                result.corrupt_bytes = result.corrupt_bytes.saturating_add(stepped);
                match found {
                    Some(next) => {
                        let jump = if next >= pos {
                            next.saturating_sub(pos)
                        } else {
                            dl.saturating_sub(pos).saturating_add(next)
                        };
                        walked = walked.saturating_add(jump.max(ENTRY_ALIGN));
                        pos = next;
                    }
                    None => break,
                }
            }
        }
    }
    if result.live_records == 0 {
        result.head_off = w;
        result.head_seq = 0;
        result.tail_seq = 0;
    }
    result
}

#[cfg(test)]
mod tests {
    // Test code: an overflow panic here fails the test, which is wanted.
    #![allow(clippy::arithmetic_side_effects)]
    use super::super::layout::{MAX_PAYLOAD_LEN, encode_entry, entry_len};
    use super::*;

    const SALT: u64 = 0x0123_4567_89ab_cdef;

    fn encoded(seq: u64, payload: &[u8]) -> Vec<u8> {
        let mut buf = vec![0u8; entry_len(payload.len()).unwrap()];
        encode_entry(&mut buf, SALT, seq, 99, 3, payload).unwrap();
        buf
    }

    fn region(parts: &[&[u8]], len: usize) -> Vec<u8> {
        let mut data = parts.concat();
        assert!(data.len() <= len);
        data.resize(len, 0);
        data
    }

    #[test]
    fn the_sweep_clears_each_newer_entry_and_keeps_the_committed_ones() {
        let (a, b, c) = (encoded(1, b"one"), encoded(2, b"two"), encoded(3, b"three"));
        let mut data = region(&[&a, &b, &c], 4096);
        assert_eq!(clear_newer_entries(&mut data, SALT, MAX_PAYLOAD_LEN, 1), 2);
        assert!(parse_entry(&data, 0, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_some());
        assert!(data[a.len()..].iter().all(|&x| x == 0));
    }

    #[test]
    fn the_sweep_finds_a_newer_entry_after_bytes_that_are_not_an_entry() {
        let (a, c) = (encoded(1, b"one"), encoded(9, b"nine"));
        let junk = [0xa5u8; 40];
        let mut data = region(&[&a, &junk, &c], 4096);
        assert_eq!(clear_newer_entries(&mut data, SALT, MAX_PAYLOAD_LEN, 1), 1);
        let after = a.len() + junk.len();
        assert!(data[after..].iter().all(|&x| x == 0));
        assert_eq!(&data[a.len()..after], &junk);
    }

    #[test]
    fn the_sweep_does_not_change_the_payload_of_a_committed_record() {
        // The payload holds the bytes of an entry with a newer seq at an aligned offset.
        let inner = encoded(9, b"inner");
        let mut payload = vec![0u8; 6];
        payload.extend_from_slice(&inner);
        let outer = encoded(1, &payload);
        let mut data = region(&[&outer], 4096);
        let before = data.clone();
        assert!(parse_entry(&data, 32, SALT, MAX_PAYLOAD_LEN, u64::MAX).is_some());
        assert_eq!(clear_newer_entries(&mut data, SALT, MAX_PAYLOAD_LEN, 1), 0);
        assert_eq!(data, before);
    }
}
