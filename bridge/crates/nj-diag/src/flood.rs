//! The DIAG flood counters.
//!
//! A large log mask can make the modem send more log data than the phone can carry. The
//! counters watch the live log stream and tell Health how much arrived and from where. They
//! only count. They never change the mask, never close the stream and have no timer: the caller
//! gives the time in milliseconds of a monotonic clock with each frame, and the counters keep
//! no clock of their own.
//!
//! * Totals: frames and bytes since the stream opened, the highest frame rate and byte rate seen
//!   in one second, and the number of streams opened.
//! * Open burst: right after a stream opens, the modem sends old buffered messages (about 90
//!   seconds of UIM lines on the reference phone, 20 000 to 57 000 frames in 3 seconds) and the
//!   `diag_mdlog` session uploads the message database. Frames in the first [`OPEN_BURST_MS`]
//!   count in `open_burst_frames` and in the totals. They do not count in the peak rates or
//!   in the source list, because they are not a rate that the mask causes.
//! * Sources: the frames and bytes of each source (SSID, Mtrace client id, log code), counted
//!   after the open burst. The snapshot lists the [`MAX_TOP_SOURCES`] sources with the most
//!   frames.

use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};

use crate::stream::Source;

/// The time after a stream opens in which frames count as the open burst, in milliseconds.
pub const OPEN_BURST_MS: u64 = 10_000;
/// Most distinct sources counted. Frames of further sources count as unattributed.
pub const MAX_SOURCES: usize = 4_096;
/// Most sources in a snapshot.
pub const MAX_TOP_SOURCES: usize = 16;

/// Slots in the source table. Twice [`MAX_SOURCES`], so a probe always meets an empty slot.
const TABLE_SLOTS: usize = MAX_SOURCES * 2;
/// The value of an empty slot key. A used key is the wire id of the source plus one.
const EMPTY: u32 = 0;
/// The value of `current_sec` before any frame.
const NO_SECOND: u64 = u64::MAX;
/// The value of `opened_ms` before any stream.
const NOT_OPENED: u64 = u64::MAX;

/// The frames and bytes of one source.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SourceTotal {
    /// The source.
    pub source: Source,
    /// Frames counted.
    pub frames: u64,
    /// Unescaped frame bytes counted.
    pub bytes: u64,
}

/// What the counters hold at one moment.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct FloodSnapshot {
    /// Frames received since the stream opened, the open burst included.
    pub frames_total: u64,
    /// Bytes received since the stream opened, the open burst included.
    pub bytes_total: u64,
    /// The most frames in one second after the open burst.
    pub peak_frames_per_s: u32,
    /// The most bytes in one second after the open burst.
    pub peak_bytes_per_s: u32,
    /// Frames in the first [`OPEN_BURST_MS`] after the stream opened.
    pub open_burst_frames: u64,
    /// Streams opened since the counters were made.
    pub streams_opened: u32,
    /// The sources with the most frames, most frames first, at most [`MAX_TOP_SOURCES`].
    pub top_sources: Vec<SourceTotal>,
    /// Frames after the open burst that have no source, or whose source did not fit in the
    /// table of [`MAX_SOURCES`] entries.
    pub unattributed_frames: u64,
}

/// One entry of the source table.
#[derive(Debug, Default)]
struct Slot {
    key: AtomicU32,
    frames: AtomicU64,
    bytes: AtomicU64,
}

/// The flood counters. See the module notes.
///
/// Every counter is an atomic and every method takes `&self`, so the reader thread counts a frame
/// with no lock, and another thread can take a snapshot at any time. The reader thread is the only
/// writer of a stream; a snapshot taken during a frame can miss that frame, and nothing else.
#[derive(Debug)]
pub struct FloodCounters {
    opened_ms: AtomicU64,
    streams_opened: AtomicU32,
    frames_total: AtomicU64,
    bytes_total: AtomicU64,
    open_burst_frames: AtomicU64,
    peak_frames: AtomicU64,
    peak_bytes: AtomicU64,
    current_sec: AtomicU64,
    current_frames: AtomicU64,
    current_bytes: AtomicU64,
    unattributed: AtomicU64,
    /// Number of used slots.
    used: AtomicU32,
    table: Box<[Slot]>,
}

impl Default for FloodCounters {
    fn default() -> Self {
        Self::new()
    }
}

impl FloodCounters {
    /// Counters with no stream.
    pub fn new() -> Self {
        let mut table = Vec::with_capacity(TABLE_SLOTS);
        table.resize_with(TABLE_SLOTS, Slot::default);
        Self {
            opened_ms: AtomicU64::new(NOT_OPENED),
            streams_opened: AtomicU32::new(0),
            frames_total: AtomicU64::new(0),
            bytes_total: AtomicU64::new(0),
            open_burst_frames: AtomicU64::new(0),
            peak_frames: AtomicU64::new(0),
            peak_bytes: AtomicU64::new(0),
            current_sec: AtomicU64::new(NO_SECOND),
            current_frames: AtomicU64::new(0),
            current_bytes: AtomicU64::new(0),
            unattributed: AtomicU64::new(0),
            used: AtomicU32::new(0),
            table: table.into_boxed_slice(),
        }
    }

    /// Call this when a log stream opens. The totals, the peaks and the sources start again, and
    /// the open burst window starts at `now_ms`. The number of streams opened keeps counting.
    pub fn stream_opened(&self, now_ms: u64) {
        self.opened_ms.store(now_ms, Ordering::Relaxed);
        let _ = self
            .streams_opened
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |n| {
                Some(n.saturating_add(1))
            });
        self.frames_total.store(0, Ordering::Relaxed);
        self.bytes_total.store(0, Ordering::Relaxed);
        self.open_burst_frames.store(0, Ordering::Relaxed);
        self.peak_frames.store(0, Ordering::Relaxed);
        self.peak_bytes.store(0, Ordering::Relaxed);
        self.current_sec.store(NO_SECOND, Ordering::Relaxed);
        self.current_frames.store(0, Ordering::Relaxed);
        self.current_bytes.store(0, Ordering::Relaxed);
        self.unattributed.store(0, Ordering::Relaxed);
        for slot in &self.table {
            slot.key.store(EMPTY, Ordering::Relaxed);
            slot.frames.store(0, Ordering::Relaxed);
            slot.bytes.store(0, Ordering::Relaxed);
        }
        self.used.store(0, Ordering::Release);
    }

    /// Counts one frame of `bytes` bytes from `source` at `now_ms`.
    ///
    /// A frame before any [`Self::stream_opened`] starts the open burst window at its own time.
    pub fn observe(&self, now_ms: u64, bytes: usize, source: Option<Source>) {
        let bytes = u64::try_from(bytes).unwrap_or(u64::MAX);
        let opened = match self.opened_ms.compare_exchange(
            NOT_OPENED,
            now_ms,
            Ordering::Relaxed,
            Ordering::Relaxed,
        ) {
            Ok(_) => now_ms,
            Err(already) => already,
        };
        add(&self.frames_total, 1);
        add(&self.bytes_total, bytes);
        if now_ms.saturating_sub(opened) < OPEN_BURST_MS {
            add(&self.open_burst_frames, 1);
            return;
        }
        let sec = now_ms / 1_000;
        if sec != self.current_sec.load(Ordering::Relaxed) {
            self.close_second();
            self.current_sec.store(sec, Ordering::Relaxed);
            self.current_frames.store(0, Ordering::Relaxed);
            self.current_bytes.store(0, Ordering::Relaxed);
        }
        add(&self.current_frames, 1);
        add(&self.current_bytes, bytes);
        self.add_source(source, bytes);
    }

    fn close_second(&self) {
        self.peak_frames.fetch_max(
            self.current_frames.load(Ordering::Relaxed),
            Ordering::Relaxed,
        );
        self.peak_bytes.fetch_max(
            self.current_bytes.load(Ordering::Relaxed),
            Ordering::Relaxed,
        );
    }

    fn add_source(&self, source: Option<Source>, bytes: u64) {
        let Some(source) = source else {
            add(&self.unattributed, 1);
            return;
        };
        match self.slot_for(source) {
            Some(slot) => {
                add(&slot.frames, 1);
                add(&slot.bytes, bytes);
            }
            None => add(&self.unattributed, 1),
        }
    }

    /// The slot of `source`, taking a free slot for a new source. `None` when the table holds
    /// [`MAX_SOURCES`] other sources.
    fn slot_for(&self, source: Source) -> Option<&Slot> {
        let key = source.wire_id().saturating_add(1);
        let start = usize::try_from(key.wrapping_mul(0x9E37_79B1))
            .unwrap_or(0)
            .checked_rem(TABLE_SLOTS)
            .unwrap_or(0);
        for step in 0..TABLE_SLOTS {
            let index = start.wrapping_add(step).checked_rem(TABLE_SLOTS)?;
            let slot = self.table.get(index)?;
            let seen = slot.key.load(Ordering::Acquire);
            if seen == key {
                return Some(slot);
            }
            if seen == EMPTY {
                let used = usize::try_from(self.used.load(Ordering::Relaxed)).unwrap_or(usize::MAX);
                if used >= MAX_SOURCES {
                    return None;
                }
                match slot
                    .key
                    .compare_exchange(EMPTY, key, Ordering::AcqRel, Ordering::Acquire)
                {
                    Ok(_) => {
                        self.used.fetch_add(1, Ordering::Relaxed);
                        return Some(slot);
                    }
                    Err(other) if other == key => return Some(slot),
                    Err(_) => {}
                }
            }
        }
        None
    }

    /// The counters now. The second in progress counts in the peaks.
    pub fn snapshot(&self) -> FloodSnapshot {
        let mut top: Vec<SourceTotal> = Vec::new();
        for slot in &self.table {
            let key = slot.key.load(Ordering::Acquire);
            if key == EMPTY {
                continue;
            }
            let Some(source) = Source::from_wire_id(key.saturating_sub(1)) else {
                continue;
            };
            top.push(SourceTotal {
                source,
                frames: slot.frames.load(Ordering::Relaxed),
                bytes: slot.bytes.load(Ordering::Relaxed),
            });
        }
        top.sort_by(|a, b| {
            b.frames
                .cmp(&a.frames)
                .then(b.bytes.cmp(&a.bytes))
                .then(a.source.cmp(&b.source))
        });
        top.truncate(MAX_TOP_SOURCES);
        let current_frames = self.current_frames.load(Ordering::Relaxed);
        let current_bytes = self.current_bytes.load(Ordering::Relaxed);
        FloodSnapshot {
            frames_total: self.frames_total.load(Ordering::Relaxed),
            bytes_total: self.bytes_total.load(Ordering::Relaxed),
            peak_frames_per_s: saturate(
                self.peak_frames.load(Ordering::Relaxed).max(current_frames),
            ),
            peak_bytes_per_s: saturate(self.peak_bytes.load(Ordering::Relaxed).max(current_bytes)),
            open_burst_frames: self.open_burst_frames.load(Ordering::Relaxed),
            streams_opened: self.streams_opened.load(Ordering::Relaxed),
            top_sources: top,
            unattributed_frames: self.unattributed.load(Ordering::Relaxed),
        }
    }
}

/// Adds `by` to a counter and stops at the largest value.
fn add(counter: &AtomicU64, by: u64) {
    let _ = counter.try_update(Ordering::Relaxed, Ordering::Relaxed, |n| {
        Some(n.saturating_add(by))
    });
}

fn saturate(value: u64) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
}

/// Text of the sources for the bridge log, for example
/// `mtrace_client 83 (52000 frames, 3100 KiB), ssid 21 (900 frames, 40 KiB)`.
pub fn describe_sources(sources: &[SourceTotal]) -> String {
    let parts: Vec<String> = sources
        .iter()
        .map(|s| {
            format!(
                "{} {} ({} frames, {} KiB)",
                s.source.kind.name(),
                s.source.id,
                s.frames,
                s.bytes / 1_024
            )
        })
        .collect();
    if parts.is_empty() {
        "no known source".to_owned()
    } else {
        parts.join(", ")
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::arithmetic_side_effects)]

    use super::*;
    use crate::stream::SourceKind;

    fn ssid(id: u16) -> Option<Source> {
        Some(Source {
            kind: SourceKind::Ssid,
            id,
        })
    }

    fn client(id: u16) -> Option<Source> {
        Some(Source {
            kind: SourceKind::MtraceClient,
            id,
        })
    }

    #[test]
    fn a_source_survives_the_wire_id_round_trip_and_unknown_numbers_have_no_source() {
        for source in [ssid(0), ssid(65_535), client(83)].into_iter().flatten() {
            assert_eq!(Source::from_wire_id(source.wire_id()), Some(source));
        }
        assert_eq!(Source::from_wire_id(0x5_0000), None);
    }

    #[test]
    fn more_sources_than_the_table_holds_count_as_unattributed() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        let total = MAX_SOURCES + 10;
        for i in 0..total {
            let id = u16::try_from(i % 65_536).unwrap();
            let kind = if i < 65_536 {
                SourceKind::Ssid
            } else {
                SourceKind::LogCode
            };
            counters.observe(20_000, 10, Some(Source { kind, id }));
        }
        let snap = counters.snapshot();
        assert_eq!(snap.frames_total, total as u64);
        assert_eq!(snap.unattributed_frames, 10);
    }

    #[test]
    fn a_new_counter_is_empty() {
        let counters = FloodCounters::new();
        assert_eq!(counters.snapshot(), FloodSnapshot::default());
    }

    #[test]
    fn frames_in_the_open_burst_count_apart_from_the_peaks_and_the_sources() {
        let counters = FloodCounters::new();
        counters.stream_opened(5_000);
        // 40 000 old buffered frames in 3 seconds, as after a stream opens on the lab phone.
        for i in 0..40_000u64 {
            counters.observe(5_000 + i / 14, 60, ssid(21));
        }
        let snap = counters.snapshot();
        assert_eq!(snap.frames_total, 40_000);
        assert_eq!(snap.bytes_total, 40_000 * 60);
        assert_eq!(snap.open_burst_frames, 40_000);
        assert_eq!(snap.peak_frames_per_s, 0);
        assert_eq!(snap.peak_bytes_per_s, 0);
        assert!(snap.top_sources.is_empty());
        assert_eq!(snap.unattributed_frames, 0);
        assert_eq!(snap.streams_opened, 1);
    }

    #[test]
    fn frames_after_the_open_burst_count_in_the_peaks_and_the_sources() {
        let counters = FloodCounters::new();
        counters.stream_opened(1_000);
        // The last millisecond of the window is still the burst, the next one is not.
        counters.observe(1_000 + OPEN_BURST_MS - 1, 10, ssid(1));
        counters.observe(1_000 + OPEN_BURST_MS, 10, ssid(1));
        let snap = counters.snapshot();
        assert_eq!(snap.open_burst_frames, 1);
        assert_eq!(snap.frames_total, 2);
        assert_eq!(snap.peak_frames_per_s, 1);
        assert_eq!(snap.top_sources.len(), 1);
    }

    #[test]
    fn the_peak_is_the_busiest_second() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        let start = OPEN_BURST_MS;
        // Second 10: 3 frames of 100 bytes. Second 11: 7 frames of 1000 bytes. Second 12: 2.
        for _ in 0..3 {
            counters.observe(start + 100, 100, ssid(1));
        }
        for _ in 0..7 {
            counters.observe(start + 1_100, 1_000, ssid(1));
        }
        for _ in 0..2 {
            counters.observe(start + 2_100, 10, ssid(1));
        }
        let snap = counters.snapshot();
        assert_eq!(snap.peak_frames_per_s, 7);
        assert_eq!(snap.peak_bytes_per_s, 7_000);
        assert_eq!(snap.frames_total, 12);
    }

    #[test]
    fn the_second_in_progress_counts_in_the_snapshot() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        for _ in 0..5 {
            counters.observe(OPEN_BURST_MS + 5, 8, None);
        }
        let snap = counters.snapshot();
        assert_eq!(snap.peak_frames_per_s, 5);
        assert_eq!(snap.peak_bytes_per_s, 40);
        assert_eq!(snap.unattributed_frames, 5);
    }

    #[test]
    fn the_source_list_is_sorted_by_frames_and_capped() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        let t = OPEN_BURST_MS;
        // Client 83 sends 30 frames, SSID 21 sends 10, and 20 clients send 1 each.
        for _ in 0..30 {
            counters.observe(t, 100, client(83));
        }
        for _ in 0..10 {
            counters.observe(t, 200, ssid(21));
        }
        for id in 100..120u16 {
            counters.observe(t, 5, client(id));
        }
        let snap = counters.snapshot();
        assert_eq!(snap.top_sources.len(), MAX_TOP_SOURCES);
        assert_eq!(
            snap.top_sources.first(),
            Some(&SourceTotal {
                source: Source {
                    kind: SourceKind::MtraceClient,
                    id: 83
                },
                frames: 30,
                bytes: 3_000
            })
        );
        assert_eq!(
            snap.top_sources
                .get(1)
                .map(|s| (s.source.id, s.frames, s.bytes)),
            Some((21, 10, 2_000))
        );
    }

    #[test]
    fn one_id_of_two_kinds_is_two_sources() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        counters.observe(OPEN_BURST_MS, 1, ssid(13));
        counters.observe(OPEN_BURST_MS, 1, client(13));
        assert_eq!(counters.snapshot().top_sources.len(), 2);
    }

    #[test]
    fn sources_past_the_table_size_count_as_unattributed() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        assert_eq!(MAX_SOURCES, 4_096);
        for id in 0..4_096u16 {
            counters.observe(
                OPEN_BURST_MS,
                1,
                Some(Source {
                    kind: SourceKind::LogCode,
                    id,
                }),
            );
        }
        counters.observe(OPEN_BURST_MS, 1, ssid(1));
        counters.observe(OPEN_BURST_MS, 1, ssid(1));
        let snap = counters.snapshot();
        assert_eq!(snap.unattributed_frames, 2);
        // A source that is in the table still counts.
        counters.observe(
            OPEN_BURST_MS,
            1,
            Some(Source {
                kind: SourceKind::LogCode,
                id: 0,
            }),
        );
        assert_eq!(counters.snapshot().unattributed_frames, 2);
    }

    #[test]
    fn a_new_stream_starts_the_counts_again_and_keeps_the_stream_number() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        counters.observe(OPEN_BURST_MS, 50, ssid(1));
        counters.observe(1, 50, ssid(1));
        counters.stream_opened(100_000);
        let snap = counters.snapshot();
        assert_eq!(snap.streams_opened, 2);
        assert_eq!(snap.frames_total, 0);
        assert_eq!(snap.bytes_total, 0);
        assert_eq!(snap.open_burst_frames, 0);
        assert!(snap.top_sources.is_empty());
        // The new window starts at the new open time.
        counters.observe(100_001, 1, ssid(2));
        assert_eq!(counters.snapshot().open_burst_frames, 1);
    }

    #[test]
    fn a_frame_before_any_open_starts_the_burst_window_itself() {
        let counters = FloodCounters::new();
        counters.observe(77_000, 5, ssid(1));
        counters.observe(77_000 + OPEN_BURST_MS, 5, ssid(1));
        let snap = counters.snapshot();
        assert_eq!(snap.open_burst_frames, 1);
        assert_eq!(snap.streams_opened, 0);
        assert_eq!(snap.top_sources.len(), 1);
    }

    #[test]
    fn a_clock_that_runs_backwards_never_panics_or_loses_frames() {
        let counters = FloodCounters::new();
        counters.stream_opened(50_000);
        counters.observe(10, 1, ssid(1));
        counters.observe(u64::MAX, 1, ssid(1));
        counters.observe(0, 1, ssid(1));
        assert_eq!(counters.snapshot().frames_total, 3);
    }

    #[test]
    fn rates_and_totals_saturate() {
        let counters = FloodCounters::new();
        counters.stream_opened(0);
        counters.observe(OPEN_BURST_MS, usize::MAX, ssid(1));
        counters.observe(OPEN_BURST_MS, usize::MAX, ssid(1));
        let snap = counters.snapshot();
        assert_eq!(snap.peak_bytes_per_s, u32::MAX);
        assert!(snap.bytes_total >= u64::from(u32::MAX));
    }

    #[test]
    fn the_description_names_each_source() {
        assert_eq!(describe_sources(&[]), "no known source");
        let text = describe_sources(&[
            SourceTotal {
                source: Source {
                    kind: SourceKind::MtraceClient,
                    id: 83,
                },
                frames: 52_000,
                bytes: 3_174_400,
            },
            SourceTotal {
                source: Source {
                    kind: SourceKind::Ssid,
                    id: 21,
                },
                frames: 900,
                bytes: 40_960,
            },
        ]);
        assert_eq!(
            text,
            "mtrace_client 83 (52000 frames, 3100 KiB), ssid 21 (900 frames, 40 KiB)"
        );
    }
}
