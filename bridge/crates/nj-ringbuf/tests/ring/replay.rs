//! Replay after a reconnect: resume from a seq, and a gap first when that
//! seq was overwritten.

use nj_ringbuf::ring::{ReplayGap, Ring, RingConfig};
use proptest::prelude::*;

use crate::support::*;

/// Fills a small ring well past its size, so early records are overwritten.
fn wrapped_ring(dir: &TempDir) -> (Ring, Model) {
    let mut ring = open_small(dir);
    let mut model = Model::default();
    for i in 0..400u64 {
        model.append(&mut ring, (i % 3) as u16, i, 20 + (i as usize * 7) % 300);
    }
    (ring, model)
}

/// Reads every batch from `from_seq` on and returns the first gap and all records.
fn read_all_batches(
    ring: &mut Ring,
    from_seq: u64,
    max_records: usize,
    max_bytes: usize,
) -> (Option<ReplayGap>, Vec<u64>) {
    let mut from = from_seq;
    let mut first_gap = None;
    let mut out = Vec::new();
    for round in 0..10_000 {
        let batch = ring.read_batch(from, max_records, max_bytes);
        if round == 0 {
            first_gap = batch.gap;
        } else {
            assert!(batch.gap.is_none(), "only the first batch may report a gap");
        }
        if batch.records.is_empty() {
            assert_eq!(batch.next_seq, ring.commit_seq() + 1);
            break;
        }
        out.extend(batch.records.iter().map(|r| r.seq));
        from = batch.next_seq;
    }
    (first_gap, out)
}

#[test]
fn overwritten_resume_point_starts_at_oldest_with_a_gap_first() {
    let dir = TempDir::new("replay-gap");
    let (mut ring, model) = wrapped_ring(&dir);
    let oldest = ring.oldest_seq().unwrap();
    assert!(oldest > 1, "the test needs overwritten records");
    assert!(ring.stats().overwritten_records > 0);

    let batch = ring.read_batch(1, usize::MAX, usize::MAX);
    assert_eq!(
        batch.gap,
        Some(ReplayGap {
            requested_from: 1,
            oldest_kept: Some(oldest)
        })
    );
    assert_eq!(batch.records.first().unwrap().seq, oldest);
    assert_eq!(batch.records.last().unwrap().seq, ring.commit_seq());
    assert_contiguous(&seqs(&batch.records));
    model.check(&batch.records);
    assert_eq!(batch.next_seq, ring.commit_seq() + 1);

    // One seq before the oldest is also overwritten.
    let batch = ring.read_batch(oldest - 1, 1, usize::MAX);
    assert!(batch.gap.is_some());
    assert_eq!(batch.records[0].seq, oldest);
}

#[test]
fn kept_resume_point_has_no_gap() {
    let dir = TempDir::new("replay-kept");
    let (mut ring, model) = wrapped_ring(&dir);
    let oldest = ring.oldest_seq().unwrap();
    let newest = ring.commit_seq();
    for from in [oldest, oldest + 1, (oldest + newest) / 2, newest] {
        let batch = ring.read_batch(from, usize::MAX, usize::MAX);
        assert!(batch.gap.is_none(), "from {from}");
        assert_eq!(batch.records.first().unwrap().seq, from);
        assert_eq!(batch.records.len() as u64, newest - from + 1);
        model.check(&batch.records);
    }
}

#[test]
fn zero_means_no_resume_point() {
    let dir = TempDir::new("replay-zero");
    let (mut ring, _) = wrapped_ring(&dir);
    let batch = ring.read_batch(0, usize::MAX, usize::MAX);
    assert!(batch.gap.is_none());
    assert_eq!(
        batch.records.first().unwrap().seq,
        ring.oldest_seq().unwrap()
    );
}

#[test]
fn caught_up_reader_gets_nothing_and_no_gap() {
    let dir = TempDir::new("replay-caught-up");
    let (mut ring, _) = wrapped_ring(&dir);
    let next = ring.commit_seq() + 1;
    let batch = ring.read_batch(next, usize::MAX, usize::MAX);
    assert!(batch.gap.is_none());
    assert!(batch.records.is_empty());
    assert_eq!(batch.next_seq, next);
}

#[test]
fn reader_ahead_of_the_ring_gets_a_gap_and_the_oldest() {
    let dir = TempDir::new("replay-ahead");
    let (mut ring, _) = wrapped_ring(&dir);
    let batch = ring.read_batch(ring.commit_seq() + 50, usize::MAX, usize::MAX);
    assert_eq!(batch.gap.unwrap().oldest_kept, ring.oldest_seq());
    assert_eq!(
        batch.records.first().unwrap().seq,
        ring.oldest_seq().unwrap()
    );
}

#[test]
fn empty_ring_reports_no_gap_for_a_fresh_reader() {
    let dir = TempDir::new("replay-empty");
    let mut ring = open_small(&dir);
    for from in [0, 1] {
        let batch = ring.read_batch(from, 10, 1000);
        assert!(batch.gap.is_none());
        assert!(batch.records.is_empty());
        assert_eq!(batch.next_seq, 1);
    }
    let batch = ring.read_batch(7, 10, 1000);
    assert_eq!(
        batch.gap,
        Some(ReplayGap {
            requested_from: 7,
            oldest_kept: None
        })
    );
}

#[test]
fn batches_respect_record_and_byte_limits_and_cover_everything() {
    let dir = TempDir::new("replay-batches");
    let (mut ring, _) = wrapped_ring(&dir);
    let oldest = ring.oldest_seq().unwrap();
    let newest = ring.commit_seq();

    let batch = ring.read_batch(oldest, 3, usize::MAX);
    assert_eq!(batch.records.len(), 3);
    assert_eq!(batch.next_seq, oldest + 3);

    // A byte limit smaller than one payload still returns one record.
    let batch = ring.read_batch(oldest, usize::MAX, 1);
    assert_eq!(batch.records.len(), 1);

    let batch = ring.read_batch(oldest, usize::MAX, 600);
    let total: usize = batch.records.iter().map(|r| r.payload.len()).sum();
    assert!(total <= 600 || batch.records.len() == 1);

    let batch = ring.read_batch(oldest, 0, usize::MAX);
    assert!(batch.records.is_empty());
    assert_eq!(batch.next_seq, oldest);

    for (max_records, max_bytes) in [(1, usize::MAX), (7, 500), (usize::MAX, 1)] {
        let (gap, got) = read_all_batches(&mut ring, oldest, max_records, max_bytes);
        assert!(gap.is_none());
        assert_eq!(got, (oldest..=newest).collect::<Vec<_>>());
    }
    let (gap, got) = read_all_batches(&mut ring, 1, 5, 400);
    assert!(gap.is_some());
    assert_eq!(got, (oldest..=newest).collect::<Vec<_>>());
}

#[test]
fn a_record_overwritten_between_batches_gives_a_new_gap() {
    let dir = TempDir::new("replay-race");
    let (mut ring, mut model) = wrapped_ring(&dir);
    let oldest = ring.oldest_seq().unwrap();
    let batch = ring.read_batch(oldest, 2, usize::MAX);
    assert!(batch.gap.is_none());
    for i in 0..200u64 {
        model.append(&mut ring, 0, i, 200);
    }
    let batch = ring.read_batch(batch.next_seq, usize::MAX, usize::MAX);
    assert!(batch.gap.is_some());
    assert_eq!(
        batch.records.first().unwrap().seq,
        ring.oldest_seq().unwrap()
    );
}

proptest! {
    #![proptest_config(ProptestConfig {
        cases: 64,
        failure_persistence: None,
        ..ProptestConfig::default()
    })]

    /// On a larger ring the seq index is used. Every resume point returns the
    /// same records as the model.
    #[test]
    fn index_lookup_matches_the_model(
        sizes in prop::collection::vec(0usize..3000, 200..1500),
        picks in prop::collection::vec(any::<u64>(), 1..40),
    ) {
        let dir = TempDir::new("replay-index");
        let config = RingConfig::with_capacity_bytes(1024 * 1024).unwrap();
        let (mut ring, _) = Ring::open(dir.path(), config).unwrap();
        let mut model = Model::default();
        for (i, &len) in sizes.iter().enumerate() {
            model.append(&mut ring, (i % 7) as u16, i as u64, len);
        }
        let oldest = ring.oldest_seq().unwrap();
        let newest = ring.commit_seq();
        for p in picks {
            let from = oldest + p % (newest - oldest + 1);
            let batch = ring.read_batch(from, 5, usize::MAX);
            prop_assert!(batch.gap.is_none());
            prop_assert_eq!(batch.records.first().unwrap().seq, from);
            model.check(&batch.records);
            assert_contiguous(&seqs(&batch.records));
        }
    }
}
