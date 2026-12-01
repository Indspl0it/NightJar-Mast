//! Collects events into `EventBatch` frames.
//!
//! A batch is ready when it holds [`BATCH_MAX_EVENTS`] events or when its events reach the byte
//! budget. There is no age limit and no timer. The session wakes when an event is published,
//! reads every event that waits in the ring and sends what it has: a group send that the speed of
//! the socket paces. Events that come while a frame is written wait in the ring for the next
//! turn.
//!
//! `first_seq` and `last_seq` are ring sequence numbers. A `MonitoringGap` marker has no ring
//! sequence number, so it does not change them. A batch that holds only a marker has neither.

use nj_proto::v1::{EventBatch, NormalizedEvent};

use crate::limits::{BATCH_BYTE_BUDGET, BATCH_MAX_EVENTS, BATCH_READ_RESERVE};

/// Bytes that one event adds to an encoded `EventBatch`: its body, its length delimiter and one
/// field tag byte.
pub fn event_batch_len(event: &NormalizedEvent) -> usize {
    use prost::Message;
    let len = event.encoded_len();
    len.saturating_add(prost::length_delimiter_len(len))
        .saturating_add(1)
}

/// Events that wait for the next `EventBatch`.
#[derive(Debug, Default)]
pub struct Batcher {
    events: Vec<NormalizedEvent>,
    first_seq: Option<u64>,
    last_seq: Option<u64>,
    bytes: usize,
}

impl Batcher {
    /// Makes an empty batcher.
    pub fn new() -> Self {
        Self::default()
    }

    /// Number of waiting events, gap markers included.
    pub fn len(&self) -> usize {
        self.events.len()
    }

    /// True when no event waits.
    pub fn is_empty(&self) -> bool {
        self.events.is_empty()
    }

    /// Number of events that still fit by count.
    pub fn room(&self) -> usize {
        BATCH_MAX_EVENTS.saturating_sub(self.events.len())
    }

    /// Number of bytes that still fit in the byte budget.
    pub fn byte_room(&self) -> usize {
        BATCH_BYTE_BUDGET.saturating_sub(self.bytes)
    }

    /// True when the session must send this batch before it reads more records: fewer than two
    /// free event slots (one for a gap marker, one for a record) or less than
    /// [`BATCH_READ_RESERVE`] free bytes.
    pub fn needs_flush_before_read(&self) -> bool {
        self.room() < 2 || self.byte_room() < BATCH_READ_RESERVE
    }

    /// True when the batch holds [`BATCH_MAX_EVENTS`] events or used its byte budget.
    pub fn is_full(&self) -> bool {
        self.room() == 0 || self.bytes >= BATCH_BYTE_BUDGET
    }

    /// Adds one event. `seq` is its ring sequence number, or `None` for a gap marker.
    ///
    /// The caller keeps the batch within its limits with [`Batcher::needs_flush_before_read`]
    /// and the ring read limits. The event is always kept, so no event is lost here.
    pub fn push(&mut self, seq: Option<u64>, event: NormalizedEvent) {
        if let Some(seq) = seq {
            if self.first_seq.is_none() {
                self.first_seq = Some(seq);
            }
            self.last_seq = Some(seq);
        }
        self.bytes = self.bytes.saturating_add(event_batch_len(&event));
        self.events.push(event);
    }

    /// Takes the waiting events as one batch with `dropped` and empties the batcher.
    pub fn take(&mut self, dropped: u32) -> EventBatch {
        let batch = EventBatch {
            first_seq: self.first_seq.take(),
            last_seq: self.last_seq.take(),
            events: std::mem::take(&mut self.events),
            dropped,
        };
        self.bytes = 0;
        batch
    }
}
