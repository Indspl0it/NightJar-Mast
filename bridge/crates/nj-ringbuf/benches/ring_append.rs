//! Append latency of the ring buffer.
//!
//! `paced_p99` writes 5,000 records at 1,000 records per second into a full
//! 64 MiB ring (so every append also evicts) and fails when the 99th
//! percentile append latency is above 50 microseconds. The criterion groups
//! measure unpaced append and replay cost.
//!
//! The bench runs on a Linux host only, because the ring exists only on Linux and Android.
//! criterion is a host-only dev-dependency, because it pulls in C code that needs an Android
//! C compiler. On Android and on other hosts this target builds to an empty main, so
//! `cargo clippy --all-targets --target aarch64-linux-android` stays clean.
//! The 50 microsecond p99 check on the device is a separate device run, not this bench.

// Bench code is not built with cfg(test), so the test relaxations in
// clippy.toml do not reach it. A panic here fails the bench, which is wanted.
#![allow(
    clippy::arithmetic_side_effects,
    clippy::unwrap_used,
    clippy::indexing_slicing
)]

#[cfg(target_os = "linux")]
mod host {
    use std::hint::black_box;
    use std::path::{Path, PathBuf};
    use std::time::{Duration, Instant};

    use criterion::{Criterion, Throughput, criterion_group};
    use nj_ringbuf::ring::{Ring, RingConfig};

    /// Payload sizes that a DIAG stream has: short log packets up to large frames.
    const SIZES: [usize; 8] = [48, 64, 96, 128, 256, 512, 1024, 2048];
    /// Records per second in the paced run.
    const RATE_PER_S: u32 = 1_000;
    /// Records in the paced run.
    const PACED_RECORDS: usize = 5_000;
    /// The latency limit for the 99th percentile.
    const P99_LIMIT: Duration = Duration::from_micros(50);

    struct BenchDir(PathBuf);

    impl BenchDir {
        fn new(tag: &str) -> Self {
            let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
                .join(format!("nj-ring-bench-{tag}-{}", std::process::id()));
            let _ = std::fs::remove_dir_all(&path);
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for BenchDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    /// Opens a default 64 MiB ring and fills it past one lap, so appends evict.
    fn full_ring(dir: &BenchDir) -> Ring {
        let (mut ring, _) = Ring::open(&dir.0, RingConfig::default()).unwrap();
        let payload = vec![0x5Au8; 2048];
        let mut written = 0u64;
        let mut i = 0usize;
        while written < ring.capacity_bytes() + ring.capacity_bytes() / 4 {
            let len = SIZES[i % SIZES.len()];
            ring.append((i % 16) as u16, i as u64, &payload[..len])
                .unwrap();
            written += len as u64 + 32;
            i += 1;
        }
        assert!(ring.stats().overwritten_records > 0);
        ring
    }

    fn percentile(sorted: &[Duration], pct: usize) -> Duration {
        let idx = (sorted.len() * pct / 100).min(sorted.len() - 1);
        sorted[idx]
    }

    fn paced_p99(_c: &mut Criterion) {
        let dir = BenchDir::new("paced");
        let mut ring = full_ring(&dir);
        let payload = vec![0xA5u8; 2048];
        let slot = Duration::from_secs(1) / RATE_PER_S;
        let mut latencies = Vec::with_capacity(PACED_RECORDS);
        let start = Instant::now();
        for i in 0..PACED_RECORDS {
            let due = start + slot * i as u32;
            let now = Instant::now();
            if due > now {
                std::thread::sleep(due - now);
            }
            let len = SIZES[i % SIZES.len()];
            let t0 = Instant::now();
            let seq = ring.append(3, i as u64, &payload[..len]).unwrap();
            latencies.push(t0.elapsed());
            black_box(seq);
        }
        latencies.sort_unstable();
        let p50 = percentile(&latencies, 50);
        let p99 = percentile(&latencies, 99);
        let max = latencies[latencies.len() - 1];
        println!("ring append at {RATE_PER_S}/s: p50 {p50:?}, p99 {p99:?}, max {max:?}");
        assert!(
            p99 <= P99_LIMIT,
            "p99 append latency {p99:?} is above {P99_LIMIT:?}"
        );
    }

    fn unpaced_append(c: &mut Criterion) {
        let dir = BenchDir::new("unpaced");
        let mut ring = full_ring(&dir);
        let payload = vec![0x3Cu8; 2048];
        let mut group = c.benchmark_group("ring_append");
        for len in [64usize, 512, 2048] {
            group.throughput(Throughput::Bytes(len as u64));
            group.bench_function(format!("{len}_bytes"), |b| {
                b.iter(|| ring.append(1, 0, black_box(&payload[..len])).unwrap());
            });
        }
        group.finish();
    }

    fn replay_batch(c: &mut Criterion) {
        let dir = BenchDir::new("replay");
        let mut ring = full_ring(&dir);
        let oldest = ring.oldest_seq().unwrap();
        let newest = ring.commit_seq();
        let mut from = oldest;
        c.bench_function("ring_replay_64_records", |b| {
            b.iter(|| {
                let batch = ring.read_batch(from, 64, 256 * 1024);
                from = if batch.next_seq > newest {
                    oldest
                } else {
                    batch.next_seq
                };
                black_box(batch.records.len())
            });
        });
    }

    criterion_group!(benches, paced_p99, unpaced_append, replay_batch);
}

#[cfg(target_os = "linux")]
criterion::criterion_main!(host::benches);

/// On Android the bench is not built: see the module documentation. On a host other than
/// Linux the ring does not exist, so there is nothing to measure.
#[cfg(not(target_os = "linux"))]
fn main() {}
