//! Picking the records of a crash window: from an in-memory window or from the main ring.

use std::collections::VecDeque;

use crate::crash::file::{FILE_HEADER_LEN, FILE_TRAILER_LEN, record_len};
use crate::crash::{CrashMarker, MAX_SNAPSHOT_BYTES, WINDOW_NS};
use crate::ring::{MAX_PAYLOAD_LEN, Ring, RingRecord};

/// Bytes available for records in one snapshot file.
pub(crate) const RECORD_BUDGET: usize = MAX_SNAPSHOT_BYTES - FILE_HEADER_LEN - FILE_TRAILER_LEN;

/// Records per ring read.
const RING_BATCH_RECORDS: usize = 256;
/// Payload bytes per ring read.
const RING_BATCH_BYTES: usize = 1_048_576;

/// A bounded list of records in seq order that keeps the newest within a byte budget.
#[derive(Debug, Default)]
struct Bounded {
    records: VecDeque<RingRecord>,
    bytes: usize,
    dropped: u64,
}

impl Bounded {
    fn push(&mut self, record: RingRecord) {
        let Some(len) = record_len(&record).filter(|len| *len <= RECORD_BUDGET) else {
            self.dropped = self.dropped.saturating_add(1);
            return;
        };
        self.bytes = self.bytes.saturating_add(len);
        self.records.push_back(record);
        while self.bytes > RECORD_BUDGET {
            self.pop_front();
        }
    }

    fn pop_front(&mut self) {
        if let Some(old) = self.records.pop_front() {
            self.bytes = self.bytes.saturating_sub(record_len(&old).unwrap_or(0));
            self.dropped = self.dropped.saturating_add(1);
        }
    }
}

/// The records a snapshot may hold: inside the 60 s window of `marker`, below the marker seq,
/// and above `after_seq` (the last record of the previous snapshot).
fn eligible(record: &RingRecord, marker: &CrashMarker, after_seq: Option<u64>) -> bool {
    record.seq < marker.seq
        && after_seq.is_none_or(|after| record.seq > after)
        && record.ts_elapsed_ns >= marker.window_start_ns()
}

/// The last records that the bridge saw, for a snapshot when the main ring is not at hand.
///
/// It keeps the records of the last 60 s (by the newest timestamp it saw) and at most the
/// bytes of one snapshot file. Records come in seq order. Older records leave the window and
/// are counted in [`RecordWindow::evicted`].
#[derive(Debug, Default)]
pub struct RecordWindow {
    inner: Bounded,
    newest_ts: u64,
    last_seq: Option<u64>,
    refused: u64,
}

impl RecordWindow {
    /// An empty window.
    pub fn new() -> Self {
        Self::default()
    }

    /// Adds one record. A record whose seq is not above the last one, or whose payload is
    /// longer than the ring allows, is refused and counted.
    pub fn push(&mut self, record: RingRecord) {
        if record.payload.len() > MAX_PAYLOAD_LEN
            || self.last_seq.is_some_and(|last| record.seq <= last)
        {
            self.refused = self.refused.saturating_add(1);
            return;
        }
        self.last_seq = Some(record.seq);
        self.newest_ts = self.newest_ts.max(record.ts_elapsed_ns);
        self.inner.push(record);
        let oldest_kept = self.newest_ts.saturating_sub(WINDOW_NS);
        while self
            .inner
            .records
            .front()
            .is_some_and(|front| front.ts_elapsed_ns < oldest_kept)
        {
            self.inner.pop_front();
        }
    }

    /// Records in the window now.
    pub fn len(&self) -> usize {
        self.inner.records.len()
    }

    /// True when the window holds no record.
    pub fn is_empty(&self) -> bool {
        self.inner.records.is_empty()
    }

    /// Records that left the window because they were too old or over the byte budget.
    pub fn evicted(&self) -> u64 {
        self.inner.dropped
    }

    /// Records refused by [`RecordWindow::push`].
    pub fn refused(&self) -> u64 {
        self.refused
    }

    /// The seq of the newest record pushed.
    pub fn last_seq(&self) -> Option<u64> {
        self.last_seq
    }

    /// Copies the records for the snapshot of `marker`, in seq order.
    pub fn select(&self, marker: &CrashMarker, after_seq: Option<u64>) -> Vec<RingRecord> {
        self.inner
            .records
            .iter()
            .filter(|record| eligible(record, marker, after_seq))
            .cloned()
            .collect()
    }
}

/// Reads the records for the snapshot of `marker` from the main ring, in seq order, with the
/// number of window records left out because of the byte budget.
///
/// The read starts after `after_seq` (or at the oldest record) and stops at the marker seq. It
/// reads bounded batches, and the loop runs at most once per ring record, so a damaged ring
/// cannot make it spin.
pub fn ring_window(
    ring: &mut Ring,
    marker: &CrashMarker,
    after_seq: Option<u64>,
) -> (Vec<RingRecord>, u64) {
    let mut out = Bounded::default();
    let mut from = after_seq.map_or(0, |after| after.saturating_add(1));
    let max_rounds = ring.len().saturating_add(2);
    let mut rounds: u64 = 0;
    while rounds < max_rounds {
        rounds = rounds.saturating_add(1);
        let batch = ring.read_batch(from, RING_BATCH_RECORDS, RING_BATCH_BYTES);
        if batch.records.is_empty() {
            break;
        }
        let mut reached_marker = false;
        for record in batch.records {
            if record.seq >= marker.seq {
                reached_marker = true;
                break;
            }
            if eligible(&record, marker, after_seq) {
                out.push(record);
            }
        }
        if reached_marker || batch.next_seq <= from {
            break;
        }
        from = batch.next_seq;
    }
    let dropped = out.dropped;
    (out.records.into_iter().collect(), dropped)
}

#[cfg(test)]
#[allow(
    clippy::arithmetic_side_effects,
    reason = "test code: an overflow panic fails the test, which is wanted"
)]
mod tests {
    use super::*;
    use crate::crash::FromState;

    const S: u64 = 1_000_000_000;

    fn record(seq: u64, ts: u64, len: usize) -> RingRecord {
        RingRecord {
            seq,
            ts_elapsed_ns: ts,
            kind: 1,
            payload: vec![0; len],
        }
    }

    fn marker(seq: u64, ts: u64) -> CrashMarker {
        CrashMarker {
            seq,
            ts_elapsed_ns: ts,
            from_state: FromState::Running,
        }
    }

    #[test]
    fn window_keeps_the_last_sixty_seconds() {
        let mut window = RecordWindow::new();
        for i in 0..100 {
            window.push(record(i + 1, i * S, 4));
        }
        // Newest ts is 99 s, so records from 39 s on stay.
        assert_eq!(window.len(), 61);
        assert_eq!(window.evicted(), 39);
        let picked = window.select(&marker(200, 99 * S), None);
        assert_eq!(picked.first().map(|r| r.seq), Some(40));
        assert_eq!(picked.last().map(|r| r.seq), Some(100));
    }

    #[test]
    fn window_refuses_old_seqs_and_huge_payloads() {
        let mut window = RecordWindow::new();
        window.push(record(5, 0, 1));
        window.push(record(5, 0, 1));
        window.push(record(4, 0, 1));
        window.push(record(6, 0, MAX_PAYLOAD_LEN + 1));
        assert_eq!(window.len(), 1);
        assert_eq!(window.refused(), 3);
        assert_eq!(window.last_seq(), Some(5));
    }

    #[test]
    fn window_stays_inside_the_byte_budget() {
        let mut window = RecordWindow::new();
        for i in 0..20 {
            window.push(record(i + 1, 0, MAX_PAYLOAD_LEN));
        }
        let picked = window.select(&marker(100, 0), None);
        let bytes: usize = picked.iter().map(|r| record_len(r).unwrap()).sum();
        assert!(bytes <= RECORD_BUDGET);
        assert_eq!(picked.last().map(|r| r.seq), Some(20));
        assert!(window.evicted() > 0);
    }

    #[test]
    fn select_respects_marker_and_previous_snapshot() {
        let mut window = RecordWindow::new();
        for i in 1..=10 {
            window.push(record(i, 100 * S + i, 1));
        }
        let picked = window.select(&marker(8, 100 * S + 8), Some(3));
        let seqs: Vec<u64> = picked.iter().map(|r| r.seq).collect();
        assert_eq!(seqs, vec![4, 5, 6, 7]);
    }
}
