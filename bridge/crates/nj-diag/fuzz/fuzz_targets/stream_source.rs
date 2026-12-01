//! Fuzzes the log stream readers: the frame source decoder, the `/proc/<pid>/stat` parser,
//! the log transport selection and the flood counters.
//!
//! No input may panic. A found source must come from a frame type that has one, and the
//! flood counters must keep their totals within the input they were given.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_diag::flood::{FloodCounters, MAX_TOP_SOURCES, describe_sources};
use nj_diag::stream::others::parse_stat;
use nj_diag::stream::{CompactResolver, select, source_of, source_of_with};

/// A resolver that answers from the hash, so that both the known and the unknown path run.
struct HashResolver;

impl CompactResolver for HashResolver {
    fn ssid_of(&self, hash: u32, selector: [u8; 2]) -> Option<u16> {
        (hash % 2 == 0).then(|| u16::from_le_bytes(selector))
    }
}

fuzz_target!(|data: &[u8]| {
    // The whole input as one log frame.
    if let Some(source) = source_of(data) {
        assert!(matches!(
            data.first(),
            Some(0x10 | 0x79 | 0x98 | 0x99 | 0x9D | 0x9E)
        ));
        let _ = source.kind.name();
        // The wire id keeps the id in its low 16 bits.
        assert_eq!(source.wire_id() & 0xFFFF, u32::from(source.id));
    }
    // With a resolver, a frame that has a source without it still has one.
    assert_eq!(
        source_of(data).is_some(),
        source_of_with(data, Some(&HashResolver)).is_some()
    );

    // The whole input as one stat line.
    if let Some(stat) = parse_stat(data) {
        assert!(stat.comm.len() < data.len());
    }

    // The input as a profile order, one name per line.
    let text = String::from_utf8_lossy(data);
    let order: Vec<&str> = text.lines().collect();
    let selection = select(order.first().copied(), &order);
    assert!(selection.skipped.len() <= order.len());

    // The input as a stream: each 4-byte group is a time step (2 bytes, ms), a frame length
    // (1 byte, in 256-byte units) and a frame type (1 byte) whose source is the first byte.
    // A group with the type 0 opens the stream again.
    let counters = FloodCounters::new();
    let mut now: u64 = 0;
    let mut frames: u64 = 0;
    let mut bytes_in: u64 = 0;
    for group in data.chunks_exact(4) {
        let [a, b, len, kind] = [group[0], group[1], group[2], group[3]];
        now = now.saturating_add(u64::from(u16::from_le_bytes([a, b])));
        if kind == 0 {
            counters.stream_opened(now);
            frames = 0;
            bytes_in = 0;
            continue;
        }
        let frame = [kind, 0xE5, 0, len, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, kind, len];
        let bytes = usize::from(len).saturating_mul(256);
        counters.observe(now, bytes, source_of(&frame));
        frames = frames.saturating_add(1);
        bytes_in = bytes_in.saturating_add(u64::try_from(bytes).unwrap_or(u64::MAX));
    }
    let snap = counters.snapshot();
    assert_eq!(snap.frames_total, frames);
    assert_eq!(snap.bytes_total, bytes_in);
    assert!(snap.open_burst_frames <= snap.frames_total);
    assert!(snap.top_sources.len() <= MAX_TOP_SOURCES);
    let counted: u64 = snap.top_sources.iter().map(|s| s.frames).sum();
    assert!(counted.saturating_add(snap.unattributed_frames) <= snap.frames_total);
    let _ = describe_sources(&snap.top_sources);
});
