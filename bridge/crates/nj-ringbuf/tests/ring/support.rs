//! Shared helpers: temporary state directories, file images and a record model.

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nj_ringbuf::ring::{HEADER_LEN, RING_DIR, RING_FILE, Ring, RingConfig, RingRecord};

/// A small ring: 16 KiB file, 12 KiB data region. Small rings wrap often.
pub const SMALL_CAPACITY: u64 = 16_384;
/// Data region length of [`SMALL_CAPACITY`].
pub const SMALL_DATA_LEN: usize = 16_384 - HEADER_LEN;

/// Header field offsets (the file format is part of the contract).
pub const H_MAGIC: usize = 0;
pub const H_VERSION: usize = 4;
pub const H_WRITE_OFF: usize = 8;
pub const H_COMMIT_SEQ: usize = 16;
pub const H_DATA_LEN: usize = 24;
pub const H_SALT: usize = 32;

/// A state directory under the Cargo target temp folder. Removed on drop.
pub struct TempDir(PathBuf);

impl TempDir {
    pub fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("nj-ring-{tag}-{}-{n}", std::process::id()));
        if path.exists() {
            fs::remove_dir_all(&path).unwrap();
        }
        fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    pub fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

pub fn small_config() -> RingConfig {
    RingConfig::with_capacity_bytes(SMALL_CAPACITY).unwrap()
}

pub fn open_small(dir: &TempDir) -> Ring {
    Ring::open(dir.path(), small_config()).unwrap().0
}

pub fn ring_file(dir: &Path) -> PathBuf {
    dir.join(RING_DIR).join(RING_FILE)
}

/// The ring file bytes, read through the file system (the page cache is
/// shared with the map, so this sees every store at once).
pub fn read_image(dir: &Path) -> Vec<u8> {
    fs::read(ring_file(dir)).unwrap()
}

/// Writes a ring file image into a state directory.
pub fn write_image(dir: &Path, image: &[u8]) {
    fs::create_dir_all(dir.join(RING_DIR)).unwrap();
    fs::write(ring_file(dir), image).unwrap();
}

pub fn get_u64(image: &[u8], off: usize) -> u64 {
    u64::from_le_bytes(image[off..off + 8].try_into().unwrap())
}

pub fn set_u64(image: &mut [u8], off: usize, value: u64) {
    image[off..off + 8].copy_from_slice(&value.to_le_bytes());
}

pub fn get_u32(image: &[u8], off: usize) -> u32 {
    u32::from_le_bytes(image[off..off + 4].try_into().unwrap())
}

/// A payload whose bytes depend on `seed`, so mixed-up records are detected.
pub fn payload(seed: u64, len: usize) -> Vec<u8> {
    (0..len)
        .map(|i| (seed.wrapping_mul(31).wrapping_add(i as u64) & 0xFF) as u8)
        .collect()
}

/// All live records, oldest first.
pub fn all_records(ring: &mut Ring) -> Vec<RingRecord> {
    let batch = ring.read_batch(0, usize::MAX, usize::MAX);
    assert!(batch.gap.is_none());
    batch.records
}

/// All live records, oldest first, across seq holes. Each hole ends a
/// batch, and the next batch reports a gap.
pub fn read_everything(ring: &mut Ring) -> Vec<RingRecord> {
    let mut out: Vec<RingRecord> = Vec::new();
    let mut from = 0;
    for _ in 0..100_000 {
        let batch = ring.read_batch(from, usize::MAX, usize::MAX);
        if batch.records.is_empty() {
            break;
        }
        from = batch.next_seq;
        out.extend(batch.records);
    }
    out
}

/// What the test wrote, by seq.
#[derive(Default, Clone)]
pub struct Model {
    pub records: BTreeMap<u64, RingRecord>,
}

impl Model {
    /// Appends a record to the ring and to the model.
    pub fn append(&mut self, ring: &mut Ring, kind: u16, ts: u64, len: usize) -> u64 {
        let seq_hint = ring.commit_seq() + 1;
        let data = payload(seq_hint, len);
        let seq = ring.append(kind, ts, &data).unwrap();
        assert_eq!(seq, seq_hint);
        self.records.insert(
            seq,
            RingRecord {
                seq,
                ts_elapsed_ns: ts,
                kind,
                payload: data,
            },
        );
        seq
    }

    /// Checks that every record matches what was written for its seq.
    pub fn check(&self, records: &[RingRecord]) {
        for r in records {
            assert_eq!(
                self.records.get(&r.seq),
                Some(r),
                "record {} differs from the model",
                r.seq
            );
        }
    }
}

/// Seqs of `records`, checked to be strictly increasing.
pub fn seqs(records: &[RingRecord]) -> Vec<u64> {
    let s: Vec<u64> = records.iter().map(|r| r.seq).collect();
    assert!(
        s.windows(2).all(|w| w[0] < w[1]),
        "seqs not increasing: {s:?}"
    );
    s
}

/// Checks that the seqs form one run without holes.
pub fn assert_contiguous(seqs: &[u64]) {
    assert!(
        seqs.windows(2).all(|w| w[0] + 1 == w[1]),
        "seqs have a hole: {seqs:?}"
    );
}

/// A small deterministic random source for byte choices inside one case.
pub struct XorShift(pub u64);

impl XorShift {
    pub fn next(&mut self) -> u64 {
        let mut x = self.0 | 1;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.0 = x;
        x
    }
}
