//! The event log: normalized events in the ring buffer, plus the drop counters.
//!
//! Every event goes to the ring first, also when no app is connected. A session reads events
//! back from its own cursor. So an app that is slow, disconnected or killed loses no event
//! while the ring holds it. When the ring overwrote records that a session still needed, the
//! read reports a gap and the session sends a `MonitoringGap` event first.
//!
//! The ring is shared with other record kinds. A read skips records of other kinds.
//!
//! The ring buffer exists only on Linux and Android, so the log types do too. [`gap_event`] is
//! plain data and exists on every host.

use nj_proto::v1::{
    Confidence, MonitoringGap, NormalizedEvent, Source, monitoring_gap, normalized_event,
};
#[cfg(any(target_os = "linux", target_os = "android"))]
use nj_ringbuf::ring::{MIN_ENTRY_LEN, ReplayGap, Ring, RingError};
#[cfg(any(target_os = "linux", target_os = "android"))]
use prost::Message;

#[cfg(any(target_os = "linux", target_os = "android"))]
use crate::limits::{EVENT_RECORD_KIND, MAX_EVENT_BYTES, RING_SYNC_RECORDS};

/// Backend name of events that the bridge makes itself.
pub const BRIDGE_BACKEND: &str = "qualcomm";

/// Why an event was not kept. Every case is counted as dropped.
#[cfg(any(target_os = "linux", target_os = "android"))]
#[derive(Debug, thiserror::Error)]
pub enum AppendError {
    /// The encoded event is more than [`MAX_EVENT_BYTES`].
    #[error("the encoded event is {len} bytes, the limit is {limit} bytes")]
    TooLarge {
        /// Encoded length.
        len: usize,
        /// The limit.
        limit: usize,
    },
    /// The ring refused the record.
    #[error("the ring refused the event: {0}")]
    Ring(#[from] RingError),
}

/// Events read back from the ring.
#[cfg(any(target_os = "linux", target_os = "android"))]
#[derive(Debug, Default)]
pub struct EventRead {
    /// Set when records between the requested seq and the first returned record are lost.
    pub gap: Option<ReplayGap>,
    /// Events with their ring seq, in seq order.
    pub events: Vec<(u64, NormalizedEvent)>,
    /// Ring timestamp of the first record that the read returned, of any kind.
    pub first_ts_elapsed_ns: Option<u64>,
    /// Number of ring records that the read looked at, of any kind.
    pub records_seen: usize,
    /// Event records that did not decode. They are counted as dropped.
    pub undecodable: u32,
    /// The cursor for the next read.
    pub next_seq: u64,
}

/// The result of [`EventLog::clear_up_to`].
#[cfg(any(target_os = "linux", target_os = "android"))]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ClearOutcome {
    /// The ring holds no record now.
    Cleared,
    /// The ring could not be emptied.
    Failed,
}

/// The ring and the drop counters. Share it between threads in a mutex.
#[cfg(any(target_os = "linux", target_os = "android"))]
#[derive(Debug)]
pub struct EventLog {
    ring: Ring,
    /// Drops not yet reported in an `EventBatch`.
    pending_dropped: u64,
    /// Drops since the server started.
    dropped_total: u64,
    /// Events appended since the ring map was last written to storage.
    appended_since_sync: u64,
    sync_failures: u64,
}

/// Counters of the event ring. See [`EventLog::counters`].
#[cfg(any(target_os = "linux", target_os = "android"))]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RingCounters {
    /// The size of the ring in bytes.
    pub capacity_bytes: u64,
    /// The least number of bytes that the live records use.
    pub used_bytes: u64,
    /// The fill level, 0 to 100.
    pub fill_pct: u32,
    /// Records appended since the ring was opened.
    pub events_total: u64,
    /// Events dropped since the bridge started.
    pub dropped_total: u64,
    /// The oldest seq in the ring, 0 when it is empty.
    pub oldest_seq: u64,
    /// The newest seq in the ring, 0 when it is empty.
    pub newest_seq: u64,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
impl EventLog {
    /// Wraps an open ring.
    pub fn new(ring: Ring) -> Self {
        Self {
            ring,
            pending_dropped: 0,
            dropped_total: 0,
            appended_since_sync: 0,
            sync_failures: 0,
        }
    }

    /// Writes one event to the ring and returns its ring seq.
    ///
    /// # Errors
    ///
    /// [`AppendError`] when the event is too large or the ring refuses it. The event is then
    /// counted as dropped.
    pub fn append(&mut self, event: &NormalizedEvent) -> Result<u64, AppendError> {
        let len = event.encoded_len();
        if len > MAX_EVENT_BYTES {
            self.note_dropped(1);
            return Err(AppendError::TooLarge {
                len,
                limit: MAX_EVENT_BYTES,
            });
        }
        let bytes = event.encode_to_vec();
        // CLOCK_BOOTTIME is never negative. A negative value is bad input and is stored as 0.
        let ts = u64::try_from(event.ts_elapsed_ns).unwrap_or(0);
        match self.ring.append(EVENT_RECORD_KIND, ts, &bytes) {
            Ok(seq) => {
                // The ring map goes to storage after a count of events, never on a timer.
                self.appended_since_sync = self.appended_since_sync.saturating_add(1);
                if self.appended_since_sync >= RING_SYNC_RECORDS {
                    self.sync();
                }
                Ok(seq)
            }
            Err(err) => {
                self.note_dropped(1);
                Err(AppendError::Ring(err))
            }
        }
    }

    /// Adds `count` events that the bridge lost before they reached the log.
    pub fn note_dropped(&mut self, count: u32) {
        self.pending_dropped = self.pending_dropped.saturating_add(u64::from(count));
        self.dropped_total = self.dropped_total.saturating_add(u64::from(count));
    }

    /// Puts back drops that [`EventLog::take_pending_dropped`] took but that were not delivered.
    /// The total does not change, because these drops are already in it.
    pub fn restore_pending_dropped(&mut self, count: u32) {
        self.pending_dropped = self.pending_dropped.saturating_add(u64::from(count));
    }

    /// Drops not yet reported.
    pub fn pending_dropped(&self) -> u64 {
        self.pending_dropped
    }

    /// Takes the drops not yet reported, at most `u32::MAX`. A rest above that stays for the
    /// next batch, so no drop goes unreported.
    pub fn take_pending_dropped(&mut self) -> u32 {
        let now = u32::try_from(self.pending_dropped).unwrap_or(u32::MAX);
        self.pending_dropped = self.pending_dropped.saturating_sub(u64::from(now));
        now
    }

    /// Drops since the server started.
    pub fn dropped_total(&self) -> u64 {
        self.dropped_total
    }

    /// Oldest and newest seq in the ring, of any record kind.
    pub fn range(&self) -> (Option<u64>, Option<u64>) {
        (self.ring.oldest_seq(), self.ring.newest_seq())
    }

    /// Removes the records up to `up_to_seq` (inclusive). A clear at or above the newest record
    /// empties the ring, with a new salt, so the old bytes are useless. A clear below it removes
    /// the oldest records only and zeroes their bytes; the newer records stay. The seq numbers go
    /// on, so a reader that resumes from an old seq gets a gap marker. The ring map is written to
    /// storage at once, so a removed event cannot come back after a crash.
    pub fn clear_up_to(&mut self, up_to_seq: u64) -> ClearOutcome {
        let Some(newest) = self.ring.newest_seq() else {
            return ClearOutcome::Cleared;
        };
        let result = if up_to_seq >= newest {
            self.ring.wipe()
        } else {
            self.ring.discard_through(up_to_seq).map(|_| ())
        };
        match result {
            Ok(()) => {
                self.sync();
                ClearOutcome::Cleared
            }
            Err(err) => {
                log::warn!("ipc: the ring clear failed: {err}");
                ClearOutcome::Failed
            }
        }
    }

    /// The counters of the ring, for the ring statistics command. The ring keeps no byte count,
    /// so `used_bytes` is the least number of bytes that the live records use (one minimum entry
    /// each), the same figure that [`EventLog::fill_pct`] uses.
    pub fn counters(&self) -> RingCounters {
        let stats = self.ring.stats();
        let used_bytes = self
            .ring
            .len()
            .saturating_mul(u64::try_from(MIN_ENTRY_LEN).unwrap_or(u64::MAX));
        let (oldest, newest) = self.range();
        RingCounters {
            capacity_bytes: self.ring.capacity_bytes(),
            used_bytes,
            fill_pct: self.fill_pct(),
            events_total: stats.appended,
            dropped_total: self.dropped_total,
            oldest_seq: oldest.unwrap_or(0),
            newest_seq: newest.unwrap_or(0),
        }
    }

    /// The cursor of a live-only subscription: the seq that the next append gets.
    pub fn live_cursor(&self) -> u64 {
        self.ring.commit_seq().saturating_add(1)
    }

    /// Ring fill level, 0 to 100. The ring reports no byte count, so this is 100 after the
    /// ring overwrote a record and otherwise the share of the capacity that the live records
    /// use at least (one minimum entry each).
    pub fn fill_pct(&self) -> u32 {
        if self.ring.stats().overwritten_records > 0 {
            return 100;
        }
        let min_used = self
            .ring
            .len()
            .saturating_mul(u64::try_from(MIN_ENTRY_LEN).unwrap_or(u64::MAX));
        let capacity = self.ring.capacity_bytes().max(1);
        let pct = min_used
            .saturating_mul(100)
            .checked_div(capacity)
            .unwrap_or(0);
        u32::try_from(pct.min(100)).unwrap_or(100)
    }

    /// Reads up to `max_records` ring records from `from_seq` and keeps the events among them.
    /// The payload total stays at or below `max_bytes`, except that the first record is always
    /// returned.
    pub fn read(&mut self, from_seq: u64, max_records: usize, max_bytes: usize) -> EventRead {
        let batch = self.ring.read_batch(from_seq, max_records, max_bytes);
        let mut read = EventRead {
            gap: batch.gap,
            first_ts_elapsed_ns: batch.records.first().map(|r| r.ts_elapsed_ns),
            records_seen: batch.records.len(),
            next_seq: batch.next_seq,
            ..EventRead::default()
        };
        for record in batch.records {
            if record.kind != EVENT_RECORD_KIND {
                continue;
            }
            match NormalizedEvent::decode(record.payload.as_slice()) {
                Ok(event) => read.events.push((record.seq, event)),
                Err(_) => read.undecodable = read.undecodable.saturating_add(1),
            }
        }
        if read.undecodable > 0 {
            self.note_dropped(read.undecodable);
        }
        read
    }

    /// Writes the ring map to storage now. A failure is counted and logged. It is not tried
    /// again: the next count of events, the next session event or the shutdown writes it.
    pub fn sync(&mut self) -> bool {
        self.appended_since_sync = 0;
        match self.ring.sync() {
            Ok(()) => true,
            Err(err) => {
                self.sync_failures = self.sync_failures.saturating_add(1);
                log::warn!(
                    "ipc: ring sync failed ({} failures): {err}",
                    self.sync_failures
                );
                false
            }
        }
    }

    /// Ring sync failures since the server started.
    pub fn sync_failures(&self) -> u64 {
        self.sync_failures
    }
}

/// The `MonitoringGap` event that comes before the records after a ring gap.
///
/// The start of the gap is not known (the lost records are gone), so `start_elapsed_ns` is 0,
/// and 0 means "unknown" here, never "since boot". Consumers must not read it as a time.
/// The end is the time of the first record after the gap, or `now_elapsed_ns` when none is left.
pub fn gap_event(first_ts_elapsed_ns: Option<u64>, now_elapsed_ns: i64) -> NormalizedEvent {
    let end = first_ts_elapsed_ns
        .map(|ts| i64::try_from(ts).unwrap_or(i64::MAX))
        .unwrap_or(now_elapsed_ns);
    NormalizedEvent {
        seq: 0,
        ts_elapsed_ns: end,
        sim: -1,
        source: Source::Bridge as i32,
        confidence: Confidence::High as i32,
        backend: BRIDGE_BACKEND.to_owned(),
        schema_minor: crate::limits::SCHEMA_MINOR,
        body: Some(normalized_event::Body::MonitoringGap(MonitoringGap {
            start_elapsed_ns: 0,
            end_elapsed_ns: end,
            reason: monitoring_gap::Reason::RingOverflow as i32,
        })),
        ..NormalizedEvent::default()
    }
}
