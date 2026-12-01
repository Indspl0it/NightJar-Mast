//! Crash snapshot tests: marker and window, survival of a ring wrap, repeated crashes, limits
//! and restart.

// Test code: an overflow panic here fails the test, which is wanted.
#![allow(clippy::arithmetic_side_effects)]
#![cfg(any(target_os = "linux", target_os = "android"))]
// Marked as test code so the test lint settings (unwrap allowed) also cover the helper
// functions, which are not #[test] functions themselves.
#![cfg(test)]

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nj_ringbuf::crash::{
    CRASH_DIR, CRASH_MARKER_KIND, CrashMarker, CrashWriter, FromState, KEEP_SNAPSHOTS,
    MAX_SNAPSHOT_BYTES, RecordWindow, list_snapshots, read_snapshot, ring_window,
};
use nj_ringbuf::ring::{MAX_PAYLOAD_LEN, Ring, RingConfig, RingRecord};

const S: u64 = 1_000_000_000;
const EVENT_KIND: u16 = 0x0E01;

/// A state directory under the Cargo target temp folder. Removed on drop.
struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("nj-crash-{tag}-{}-{n}", std::process::id()));
        if path.exists() {
            fs::remove_dir_all(&path).unwrap();
        }
        fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn marker(seq: u64, ts: u64) -> CrashMarker {
    CrashMarker {
        seq,
        ts_elapsed_ns: ts,
        from_state: FromState::Running,
    }
}

fn small_ring(dir: &TempDir) -> Ring {
    Ring::open(dir.path(), RingConfig::with_capacity_bytes(16_384).unwrap())
        .unwrap()
        .0
}

/// Appends one event record per second from `from_s` to `to_s` (inclusive).
fn append_seconds(ring: &mut Ring, from_s: u64, to_s: u64) {
    for s in from_s..=to_s {
        ring.append(EVENT_KIND, s * S, &s.to_le_bytes()).unwrap();
    }
}

#[test]
fn crash_writes_a_marker_and_the_preceding_sixty_seconds() {
    let dir = TempDir::new("window");
    let mut ring = Ring::open(
        dir.path(),
        RingConfig::with_capacity_bytes(1 << 20).unwrap(),
    )
    .unwrap()
    .0;
    append_seconds(&mut ring, 0, 99);
    let crash_ts = 100 * S;
    let pending = marker(ring.commit_seq() + 1, crash_ts);
    let seq = ring
        .append(CRASH_MARKER_KIND, crash_ts, &pending.encode())
        .unwrap();
    assert_eq!(seq, pending.seq);

    let mut writer = CrashWriter::open(dir.path()).unwrap();
    let (records, dropped) = ring_window(&mut ring, &pending, writer.last_copied_seq());
    assert_eq!(dropped, 0);
    let outcome = writer.write(&pending, records).unwrap();

    // 40 s to 99 s: the 60 records of the window, without the marker itself.
    assert_eq!(outcome.records, 60);
    let snap = read_snapshot(&outcome.info.path).unwrap();
    assert_eq!(snap.marker, pending);
    assert_eq!(snap.records.first().map(|r| r.ts_elapsed_ns), Some(40 * S));
    assert_eq!(snap.records.last().map(|r| r.ts_elapsed_ns), Some(99 * S));
    assert!(snap.records.iter().all(|r| r.kind == EVENT_KIND));
    assert_eq!(
        outcome.info.path,
        dir.path().join(CRASH_DIR).join(format!("{crash_ts}.njr"))
    );
    // The marker in the ring decodes back.
    let batch = ring.read_batch(seq, 1, 1024);
    let stored = batch.records.first().unwrap();
    assert_eq!(stored.kind, CRASH_MARKER_KIND);
    assert_eq!(CrashMarker::decode(&stored.payload), Some(pending));
}

#[test]
fn snapshot_is_listed_after_the_main_ring_wrapped() {
    let dir = TempDir::new("wrap");
    let mut ring = small_ring(&dir);
    append_seconds(&mut ring, 0, 30);
    let crash = marker(ring.commit_seq() + 1, 31 * S);
    let mut writer = CrashWriter::open(dir.path()).unwrap();
    let (records, _) = ring_window(&mut ring, &crash, None);
    writer.write(&crash, records).unwrap();

    // Fill the small ring many times over: every record of the window is gone from it.
    for i in 0..5_000u64 {
        ring.append(EVENT_KIND, (40 + i) * S, &[0; 64]).unwrap();
    }
    assert!(ring.oldest_seq().unwrap() > crash.seq);

    let list = list_snapshots(dir.path()).unwrap();
    assert_eq!(list.len(), 1);
    let snap = read_snapshot(&list[0].path).unwrap();
    assert_eq!(snap.marker, crash);
    assert!(!snap.records.is_empty());
}

#[test]
fn repeated_crashes_copy_each_record_into_one_snapshot_only() {
    let dir = TempDir::new("repeat");
    let mut ring = Ring::open(
        dir.path(),
        RingConfig::with_capacity_bytes(1 << 20).unwrap(),
    )
    .unwrap()
    .0;
    let mut writer = CrashWriter::open(dir.path()).unwrap();

    append_seconds(&mut ring, 0, 50);
    let first = marker(ring.commit_seq() + 1, 51 * S);
    ring.append(CRASH_MARKER_KIND, first.ts_elapsed_ns, &first.encode())
        .unwrap();
    let (records, _) = ring_window(&mut ring, &first, writer.last_copied_seq());
    let a = writer.write(&first, records).unwrap();

    // A second crash 20 s later: its 60 s window overlaps the first one.
    append_seconds(&mut ring, 52, 70);
    let second = marker(ring.commit_seq() + 1, 71 * S);
    ring.append(CRASH_MARKER_KIND, second.ts_elapsed_ns, &second.encode())
        .unwrap();
    let (records, _) = ring_window(&mut ring, &second, writer.last_copied_seq());
    let b = writer.write(&second, records).unwrap();

    let snap_a = read_snapshot(&a.info.path).unwrap();
    let snap_b = read_snapshot(&b.info.path).unwrap();
    assert_ne!(a.info.path, b.info.path);
    let last_a = snap_a.last_seq().unwrap();
    let first_b = snap_b.records.first().unwrap().seq;
    assert!(first_b > last_a);
    // The first marker sits between the snapshots and belongs to neither.
    assert!(snap_b.records.iter().any(|r| r.kind == CRASH_MARKER_KIND));
    let mut all: Vec<u64> = snap_a
        .records
        .iter()
        .chain(&snap_b.records)
        .map(|r| r.seq)
        .collect();
    let total = all.len();
    all.sort_unstable();
    all.dedup();
    assert_eq!(all.len(), total);

    // A third crash at once gets its own marker and snapshot. It holds only what came after
    // the second snapshot: the second marker record.
    let third = marker(ring.commit_seq() + 1, 71 * S + 1);
    let (records, _) = ring_window(&mut ring, &third, writer.last_copied_seq());
    let c = writer.write(&third, records).unwrap();
    let snap_c = read_snapshot(&c.info.path).unwrap();
    assert_eq!(snap_c.marker, third);
    assert!(
        snap_c
            .records
            .iter()
            .all(|r| r.seq > snap_b.last_seq().unwrap())
    );
}

#[test]
fn the_newest_eight_snapshots_are_kept() {
    let dir = TempDir::new("keep");
    let mut writer = CrashWriter::open(dir.path()).unwrap();
    for i in 1..=11u64 {
        let outcome = writer.write(&marker(i * 10, i * S), Vec::new()).unwrap();
        assert_eq!(outcome.pruned, usize::from(i > 8));
    }
    let list = list_snapshots(dir.path()).unwrap();
    assert_eq!(list.len(), KEEP_SNAPSHOTS);
    assert_eq!(list.first().map(|i| i.ts_elapsed_ns), Some(4 * S));
    assert_eq!(list.last().map(|i| i.ts_elapsed_ns), Some(11 * S));
}

#[test]
fn a_snapshot_never_passes_eight_mebibytes() {
    let dir = TempDir::new("size");
    let mut writer = CrashWriter::open(dir.path()).unwrap();
    let records: Vec<RingRecord> = (1..=12u64)
        .map(|seq| RingRecord {
            seq,
            ts_elapsed_ns: seq,
            kind: EVENT_KIND,
            payload: vec![seq as u8; MAX_PAYLOAD_LEN],
        })
        .collect();
    let outcome = writer.write(&marker(100, 100), records).unwrap();
    assert!(outcome.info.len <= MAX_SNAPSHOT_BYTES as u64);
    assert_eq!(outcome.records, 7);
    assert_eq!(outcome.left_out, 5);
    let snap = read_snapshot(&outcome.info.path).unwrap();
    // The newest records stay.
    assert_eq!(snap.last_seq(), Some(12));
    assert_eq!(snap.records.first().map(|r| r.seq), Some(6));
}

#[test]
fn same_crash_time_gets_a_free_name() {
    let dir = TempDir::new("name");
    let mut writer = CrashWriter::open(dir.path()).unwrap();
    let a = writer.write(&marker(5, 7 * S), Vec::new()).unwrap();
    let b = writer.write(&marker(6, 7 * S), Vec::new()).unwrap();
    assert_ne!(a.info.path, b.info.path);
    assert_eq!(list_snapshots(dir.path()).unwrap().len(), 2);
}

#[test]
fn restart_keeps_the_copy_once_rule_and_skips_damaged_files() {
    let dir = TempDir::new("restart");
    let records: Vec<RingRecord> = (1..=5u64)
        .map(|seq| RingRecord {
            seq,
            ts_elapsed_ns: seq * S,
            kind: EVENT_KIND,
            payload: vec![1, 2, 3],
        })
        .collect();
    {
        let mut writer = CrashWriter::open(dir.path()).unwrap();
        writer.write(&marker(6, 6 * S), records.clone()).unwrap();
    }
    let crash_dir = dir.path().join(CRASH_DIR);
    fs::write(crash_dir.join("1.njr"), b"not a snapshot").unwrap();
    fs::write(crash_dir.join(".9.njr.tmp"), b"half written").unwrap();

    let mut writer = CrashWriter::open(dir.path()).unwrap();
    assert_eq!(writer.last_copied_seq(), Some(5));
    assert!(!crash_dir.join(".9.njr.tmp").exists());
    // The same records offered again are left out.
    let outcome = writer.write(&marker(7, 7 * S), records).unwrap();
    assert_eq!(outcome.records, 0);
    assert_eq!(outcome.left_out, 5);
    assert!(read_snapshot(&crash_dir.join("1.njr")).is_err());
}

#[test]
fn records_at_or_after_the_marker_are_left_out() {
    let dir = TempDir::new("after");
    let mut writer = CrashWriter::open(dir.path()).unwrap();
    let records: Vec<RingRecord> = [3u64, 1, 2, 2, 9, 10]
        .iter()
        .map(|&seq| RingRecord {
            seq,
            ts_elapsed_ns: seq,
            kind: EVENT_KIND,
            payload: Vec::new(),
        })
        .collect();
    let outcome = writer.write(&marker(9, 100), records).unwrap();
    let snap = read_snapshot(&outcome.info.path).unwrap();
    let seqs: Vec<u64> = snap.records.iter().map(|r| r.seq).collect();
    assert_eq!(seqs, vec![1, 2, 3]);
}

#[test]
fn in_memory_window_feeds_the_writer() {
    let dir = TempDir::new("memory");
    let mut window = RecordWindow::new();
    for s in 0..120u64 {
        window.push(RingRecord {
            seq: s + 1,
            ts_elapsed_ns: s * S,
            kind: EVENT_KIND,
            payload: vec![0; 8],
        });
    }
    let crash = marker(121, 120 * S);
    let mut writer = CrashWriter::open(dir.path()).unwrap();
    let outcome = writer
        .write(&crash, window.select(&crash, writer.last_copied_seq()))
        .unwrap();
    let snap = read_snapshot(&outcome.info.path).unwrap();
    assert_eq!(snap.records.first().map(|r| r.ts_elapsed_ns), Some(60 * S));
    assert_eq!(snap.records.len(), 60);
}

#[test]
fn listing_a_missing_directory_is_empty() {
    let dir = TempDir::new("missing");
    assert!(list_snapshots(dir.path()).unwrap().is_empty());
}
