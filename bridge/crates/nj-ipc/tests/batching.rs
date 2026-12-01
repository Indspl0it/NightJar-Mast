//! `EventBatch` rules: a batch is full at 256 events or at the byte budget, it carries the drop
//! count, and it has no age limit and no timer.

use nj_ipc::Batcher;
use nj_ipc::batch::event_batch_len;
use nj_ipc::limits::{
    BATCH_BYTE_BUDGET, BATCH_MAX_EVENTS, BATCH_READ_RESERVE, MAX_EVENT_BYTES, MAX_FRAME_BYTES,
};
use nj_ipc::{encode_frame, events::gap_event};
use nj_proto::v1::{Frame, GenericEvent, NormalizedEvent, frame, normalized_event};

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn event(seq: u64, payload: usize) -> NormalizedEvent {
    NormalizedEvent {
        seq,
        ts_elapsed_ns: 1_000,
        sim: 0,
        backend: "qualcomm".to_owned(),
        body: Some(normalized_event::Body::GenericEvent(GenericEvent {
            fields: std::iter::once(("k".to_owned(), "v".repeat(payload))).collect(),
            ..GenericEvent::default()
        })),
        ..NormalizedEvent::default()
    }
}

#[test]
fn batch_is_full_at_256_events() {
    let mut batcher = Batcher::new();
    for seq in 1..=255_u64 {
        batcher.push(Some(seq), event(seq, 1));
        assert!(!batcher.is_full(), "seq {seq}");
    }
    batcher.push(Some(256), event(256, 1));
    assert!(batcher.is_full());
    assert_eq!(batcher.len(), BATCH_MAX_EVENTS);
    let batch = batcher.take(0);
    assert_eq!(batch.first_seq, Some(1));
    assert_eq!(batch.last_seq, Some(256));
    assert_eq!(batch.events.len(), BATCH_MAX_EVENTS);
    assert!(batcher.is_empty());
}

#[test]
fn a_waiting_batch_has_no_age_and_take_empties_it() {
    let mut batcher = Batcher::new();
    assert!(batcher.is_empty());
    batcher.push(Some(1), event(1, 1));
    batcher.push(Some(2), event(2, 1));
    assert!(!batcher.is_empty());
    assert!(!batcher.is_full(), "two events are not a full batch");
    let batch = batcher.take(0);
    assert_eq!(batch.events.len(), 2);
    assert!(batcher.is_empty());
}

#[test]
fn drops_travel_in_the_batch_and_an_empty_batch_has_no_seqs() {
    let mut batcher = Batcher::new();
    let batch = batcher.take(7);
    assert_eq!(batch.dropped, 7);
    assert_eq!(batch.first_seq, None);
    assert_eq!(batch.last_seq, None);
    assert!(batch.events.is_empty());
}

#[test]
fn gap_marker_does_not_change_the_seq_range() {
    let mut batcher = Batcher::new();
    batcher.push(None, gap_event(Some(5_000), 9_000));
    batcher.push(Some(40), event(40, 1));
    batcher.push(Some(41), event(41, 1));
    let batch = batcher.take(0);
    assert_eq!(batch.first_seq, Some(40));
    assert_eq!(batch.last_seq, Some(41));
    assert_eq!(batch.events.len(), 3);
    assert!(matches!(
        batch.events.first().and_then(|e| e.body.as_ref()),
        Some(normalized_event::Body::MonitoringGap(_))
    ));
}

#[test]
fn byte_budget_keeps_the_frame_below_one_mib() -> TestResult {
    // Fill the batch the way the session does: read only while the reserve is free.
    let mut batcher = Batcher::new();
    let big = event(1, MAX_EVENT_BYTES.saturating_sub(64));
    assert!(event_batch_len(&big) <= MAX_EVENT_BYTES.saturating_add(16));
    let mut seq = 0_u64;
    batcher.push(None, gap_event(None, 1));
    while !batcher.needs_flush_before_read() {
        seq = seq.saturating_add(1);
        batcher.push(Some(seq), big.clone());
    }
    assert!(batcher.byte_room() < BATCH_READ_RESERVE || batcher.room() < 2);
    assert!(!batcher.is_empty());
    let frame = Frame {
        body: Some(frame::Body::EventBatch(batcher.take(u32::MAX))),
    };
    let bytes = encode_frame(&frame)?;
    assert!(bytes.len() <= MAX_FRAME_BYTES.saturating_add(4));
    assert!(bytes.len() > BATCH_BYTE_BUDGET.saturating_sub(BATCH_READ_RESERVE));
    Ok(())
}
