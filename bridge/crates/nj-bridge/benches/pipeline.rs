//! Performance budget of the bridge decode path.
//!
//! The bench drives the same stages as the daemon: HDLC deframing, the F3 and log-packet
//! decoders, the F3 map interpreter (normalization), the bounded frame and event queues with
//! the runtime sizes, and the IPC `EventBatch` encoder. It checks these budgets:
//!
//! 1. Throughput: one thread decodes at least 1,000 frames per second (unpaced), and a paced
//!    run at 1,000 frames per second at wall speed drops nothing (no frame, event or HDLC
//!    drop).
//! 2. Memory and CPU (soak mode only, see below): at the reference live rate of 530 frames per
//!    second the private dirty memory stays at or below 48 MiB and the average CPU at or below
//!    3% of one core. The bench maps no ring buffer, so nothing has to be left out.
//! 3. Latency: from frame arrival to the encoded `EventBatch` that carries its events, the
//!    99th percentile is at most 100 ms. Arrival to decode end is checked with the same limit.
//!    An event that a map rule holds for its enrich lines is timed from the frame that
//!    releases it, because the hold time is a rule setting, not a decode cost.
//! 4. Bounded queues: the runtime frame and event queues and the IPC session queue hold at
//!    most 4,096 items, and a stalled writer makes the event queue drop and count events
//!    instead of growing memory.
//!
//! How to run (the target is a test harness, so `cargo test` runs it):
//!
//! ```text
//! cargo test --release -p nj-bridge --bench pipeline -- --nocapture --test-threads=1
//! ```
//!
//! Settings come from the environment:
//!
//! * `NJ_PERF_SECONDS`: length of the paced run at 1,000 frames per second (default 5).
//! * `NJ_PERF_MODE=soak`: also run the soak at 530 frames per second and check memory and CPU.
//! * `NJ_PERF_SOAK_SECONDS`: length of the soak (default 3600).
//! * `NJ_PERF_OUT`: a file for the results, one `name value` line per metric.
//! * `NJ_PERF_BASELINE`: a results file of an earlier run. A metric that is more than 20%
//!   worse than its baseline value fails the bench.
//!
//! `bridge/ci/perf-device.sh` builds this target for the phone, runs the soak there and
//! compares the results with a recorded baseline.
//!
//! The fixture is synthetic: a message database with four templates of the reference modem
//! that the production F3 map knows, and frames with invented argument values. It holds no
//! device data.

use std::fmt::Write as _;
use std::fs;
use std::hint::black_box;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use crossbeam_channel::{Receiver, Sender, TrySendError, bounded};
use nj_core::{ClockFit, Decoder, Frame, Normalize, NormalizeContext, Record};
use nj_f3::decode::F3Decoder;
use nj_f3::map::{F3Map, F3Mapper, MapStats};
use nj_f3::qdb::{QdbGuid, QdbIndex, QdbSet};
use nj_hdlc::Deframer;
use nj_ipc::limits::{BATCH_MAX_EVENTS, SESSION_QUEUE_LEN};
use nj_ipc::session::body;
use nj_ipc::{Batcher, encode_frame};
use nj_logpkt::LogPacketDecoder;
use nj_proto::v1::{NormalizedEvent, frame};

/// The result of a bench step. The error text says what failed.
type BenchResult<T = ()> = Result<T, String>;

/// An item with its arrival time.
type Timed<T> = (Instant, T);

// ---------------------------------------------------------------------------------------------
// Budgets
// ---------------------------------------------------------------------------------------------

/// The paced rate and the smallest unpaced decode rate, in frames per second.
const TARGET_RATE: u32 = 1_000;

/// The reference live rate of the `standard` mask, in frames per second.
const REFERENCE_RATE: u32 = 530;

/// The largest 99th percentile latency.
const MAX_P99: Duration = Duration::from_millis(100);

/// The largest queue, in records or events.
const MAX_QUEUE: usize = 4_096;

/// The largest private dirty memory in the soak, in KiB.
const MAX_PRIVATE_DIRTY_KIB: u64 = 48 * 1024;

/// The largest average CPU in the soak, in percent of one core.
const MAX_CPU_PERCENT: f64 = 3.0;

/// The largest memory growth while the writer is stalled, in KiB.
const MAX_STALL_GROWTH_KIB: u64 = 16 * 1024;

/// A metric that is worse than its baseline by more than this part fails.
const REGRESSION_LIMIT: f64 = 0.20;

/// Frames in the unpaced throughput run.
const THROUGHPUT_FRAMES: u64 = 100_000;

/// Default length of the paced run, in seconds.
const DEFAULT_PACED_SECONDS: u64 = 5;

/// Default length of the soak, in seconds.
const DEFAULT_SOAK_SECONDS: u64 = 3_600;

/// The kernel clock tick of `/proc/<pid>/stat` (`USER_HZ`). It is 100 on Linux and Android.
const USER_HZ: f64 = 100.0;

/// How often a stalled writer checks whether it may start.
const GATE_POLL: Duration = Duration::from_millis(1);

/// How often the producer reads the memory use.
const MEMORY_SAMPLE: Duration = Duration::from_secs(1);

/// The runtime source. The queue sizes are read from it, so the bench follows the runtime.
const RUNTIME_SRC: &str = include_str!("../src/runtime.rs");

// ---------------------------------------------------------------------------------------------
// Fixture
// ---------------------------------------------------------------------------------------------

/// The production F3 map of the reference modem build.
const PRODUCTION_MAP: &[u8] =
    include_bytes!("../../../../profiles/src/main/assets/f3maps/mpss-de-7.0.json");

/// The GUID of the main image database of the reference build.
const MAIN_GUID: &str = "8832e367-ca1d-7400-0bd0-3e2fc76d6172";

/// The rows of the bench database: hash, source file, template, and the argument values of
/// the frames that use the row. The templates are reference modem templates that the
/// production map has rules for. The argument values are invented.
const ROWS: [(u32, &str, &str, &[u32]); 4] = [
    (
        101,
        "nr5g_rrc_paging.c",
        "RRC PAGING: UE ID (5G-S-TMSI), amf_pointer = %d, amf_set_id = %d, tmsi_5g = %d",
        &[1, 2, 3],
    ),
    (
        102,
        "nr5g_rrc_crp.c",
        "CRP: Sent NR5G_RRC_CONN_REL_IND to NAS, rel_reason %d, redir_net_type %d",
        &[0, 0xFFFF_FFFF],
    ),
    (
        103,
        "lte_rrc_sec.c",
        "Initial Security Activation: copy comp K-RRC-enc. Ciphering Algo = %d",
        &[2],
    ),
    (
        104,
        "cmss_c.c",
        "REG_REJECT_IND: domain %d, cause %d, net_type %d, tac %d, stack2_oper %d, sub %d",
        &[1, 15, 9, 1, 0, 0],
    ),
];

/// A plaintext log packet frame (log code 0x7001), as the log-packet decoder test uses.
const LOG_PACKET: [u8; 17] = [
    0x10, 0x00, 0x0D, 0x00, 0x0D, 0x00, 0x01, 0x70, 3, 0, 0, 0, 0, 0, 0, 0, 0xAB,
];

/// Distinct frames in the stream. The paced runs repeat them.
const CYCLE_FRAMES: u64 = 1_000;

/// Every fifth frame is a log packet, the rest are F3 frames.
const LOG_PACKET_EVERY: u64 = 5;

/// The database text in the format of the reference tables.
fn table_text() -> Vec<u8> {
    let mut text = format!("<GUID> {MAIN_GUID} <\\GUID> \n<Version> 00.10.00 <\\Version> \n");
    text.push_str("<Content> \n");
    for (line, (hash, file, template, _)) in (1u32..).zip(ROWS) {
        let _ = writeln!(text, "{hash}:8:0:{line}:{file}:{template}");
    }
    text.push_str("<\\Content> \n<MtraceContent> \n");
    for (line, (hash, file, template, _)) in (1u32..).zip(ROWS) {
        let _ = writeln!(text, "{hash}:{line}:2:MM:{file}:MM:{template}");
    }
    text.push_str("<\\MtraceContent> \n");
    text.into_bytes()
}

/// A `0x99` frame with 4-byte arguments (at most 15).
fn compact(diag_time: u64, hash: u32, selector: [u8; 2], args: &[u32]) -> Vec<u8> {
    let count = u8::try_from(args.len()).unwrap_or(0x0F) & 0x0F;
    let mut frame = vec![0x99, 0x00, (4u8 << 4) | count, 0x00];
    frame.extend_from_slice(&diag_time.to_le_bytes());
    frame.extend_from_slice(&hash.to_le_bytes());
    frame.extend_from_slice(&selector);
    for arg in args {
        frame.extend_from_slice(&arg.to_le_bytes());
    }
    frame
}

/// The payload of frame `index` of the cycle.
fn payload(index: u64, selector: [u8; 2]) -> Vec<u8> {
    if index % LOG_PACKET_EVERY == LOG_PACKET_EVERY - 1 {
        return LOG_PACKET.to_vec();
    }
    let row = usize::try_from(index % 4).unwrap_or(0);
    let (hash, _, _, args) = ROWS.get(row).copied().unwrap_or(ROWS[0]);
    // DIAG time: 1.25 ms units in the high 48 bits.
    let diag_time = index.saturating_add(1) << 16;
    compact(diag_time, hash, selector, args)
}

/// The decoder database, the map and the encoded frames.
struct Fixture {
    map: Arc<F3Map>,
    set: Arc<QdbSet>,
    encoded: Vec<Vec<u8>>,
}

impl Fixture {
    fn new() -> BenchResult<Self> {
        let map = Arc::new(F3Map::parse(PRODUCTION_MAP).map_err(|e| format!("F3 map: {e}"))?);
        // The interpreter accepts a database whose digest the map lists. The bench table
        // stands in for that database.
        let Some(sha256) = map.qdb_sha256().first().copied() else {
            return Err("the F3 map lists no database".to_owned());
        };
        let guid = QdbGuid::parse(MAIN_GUID).map_err(|e| format!("database GUID: {e}"))?;
        let selector = guid.selector();
        let index = QdbIndex::from_text(guid, sha256, table_text())
            .map_err(|e| format!("database table: {e}"))?;
        let set = Arc::new(QdbSet::new(vec![index]).map_err(|e| format!("database set: {e}"))?);
        let encoded = (0..CYCLE_FRAMES)
            .map(|i| nj_hdlc::encode(&payload(i, selector)))
            .collect();
        Ok(Self { map, set, encoded })
    }

    /// The HDLC bytes of frame `index` (the cycle repeats).
    fn encoded(&self, index: u64) -> &[u8] {
        let len = u64::try_from(self.encoded.len()).unwrap_or(1).max(1);
        let at = usize::try_from(index.checked_rem(len).unwrap_or(0)).unwrap_or(0);
        self.encoded.get(at).map_or(&[], Vec::as_slice)
    }
}

// ---------------------------------------------------------------------------------------------
// The decode stages
// ---------------------------------------------------------------------------------------------

/// The decoders and the normalizer of one decode thread.
struct Pipeline {
    f3: F3Decoder,
    logpkt: LogPacketDecoder,
    mapper: F3Mapper,
    clock: ClockFit,
    records: Vec<Record>,
}

impl Pipeline {
    fn new(fx: &Fixture) -> BenchResult<Self> {
        let f3 = F3Decoder::new(Arc::clone(&fx.set)).map_err(|e| format!("F3 decoder: {e}"))?;
        let mapper = F3Mapper::new(
            Arc::clone(&fx.map),
            Arc::clone(&fx.set),
            Arc::new(MapStats::default()),
        )
        .map_err(|e| format!("F3 map interpreter: {e}"))?;
        let clock = ClockFit::new(1.0).map_err(|e| format!("clock fit: {e}"))?;
        Ok(Self {
            f3,
            logpkt: LogPacketDecoder::new(),
            mapper,
            clock,
            records: Vec::new(),
        })
    }

    /// Decodes and normalizes one frame. Appends the events that go out now and returns how
    /// many it appended. Every decoder sees every frame and ignores the frames it does not
    /// handle, as in the runtime.
    fn process(&mut self, frame: &Frame, out: &mut Vec<NormalizedEvent>) -> BenchResult<usize> {
        let start = out.len();
        self.records.clear();
        self.f3
            .decode(frame, &mut self.records)
            .map_err(|e| format!("F3 decode: {e}"))?;
        self.logpkt
            .decode(frame, &mut self.records)
            .map_err(|e| format!("log packet decode: {e}"))?;
        let ctx = NormalizeContext::new(&self.clock);
        for record in &self.records {
            self.mapper
                .normalize(record, &ctx, out)
                .map_err(|e| format!("normalize: {e}"))?;
        }
        self.mapper.poll(frame.received_ns(), out);
        Ok(out.len().saturating_sub(start))
    }

    /// Sends the events that still wait for enrich lines.
    fn finish(&mut self, out: &mut Vec<NormalizedEvent>) -> usize {
        self.mapper.flush(out)
    }
}

/// Nanoseconds from `base` to `at`, as a receive time.
fn ns_since(base: Instant, at: Instant) -> i64 {
    i64::try_from(at.saturating_duration_since(base).as_nanos())
        .unwrap_or(i64::MAX)
        .saturating_add(1)
}

/// Encodes the waiting events as one `EventBatch` frame and records the latency of each.
fn flush(
    batcher: &mut Batcher,
    arrivals: &mut Vec<Instant>,
    out: &mut WriteOut,
) -> BenchResult<()> {
    let batch = batcher.take(0);
    let bytes = encode_frame(&body(frame::Body::EventBatch(batch)))
        .map_err(|e| format!("EventBatch encode: {e}"))?;
    let done = Instant::now();
    let len = u64::try_from(bytes.len()).unwrap_or(u64::MAX);
    out.batches = out.batches.saturating_add(1);
    out.bytes = out.bytes.saturating_add(len);
    for arrival in arrivals.drain(..) {
        out.latency.add(done.saturating_duration_since(arrival));
    }
    black_box(bytes);
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Measurement helpers
// ---------------------------------------------------------------------------------------------

/// Latency buckets of 100 microseconds up to 1 s, and one overflow count. Memory stays the
/// same for a run of any length.
#[derive(Debug, Clone)]
struct Histogram {
    buckets: Vec<u64>,
    overflow: u64,
    count: u64,
    max: Duration,
}

const BUCKET_US: u64 = 100;
const BUCKETS: usize = 10_000;

impl Default for Histogram {
    fn default() -> Self {
        Self {
            buckets: vec![0; BUCKETS],
            overflow: 0,
            count: 0,
            max: Duration::ZERO,
        }
    }
}

impl Histogram {
    fn add(&mut self, latency: Duration) {
        let index = latency
            .as_micros()
            .checked_div(u128::from(BUCKET_US))
            .and_then(|bucket| usize::try_from(bucket).ok())
            .unwrap_or(BUCKETS);
        match self.buckets.get_mut(index) {
            Some(bucket) => *bucket = bucket.saturating_add(1),
            None => self.overflow = self.overflow.saturating_add(1),
        }
        self.count = self.count.saturating_add(1);
        self.max = self.max.max(latency);
    }

    /// The upper edge of the bucket that holds percentile `p` (0 to 1). Zero for no samples.
    fn percentile(&self, p: f64) -> Duration {
        if self.count == 0 {
            return Duration::ZERO;
        }
        let rank = ((self.count as f64) * p).ceil().max(1.0) as u64;
        let mut seen = 0u64;
        for (index, n) in (1u64..).zip(&self.buckets) {
            seen = seen.saturating_add(*n);
            if seen >= rank {
                return Duration::from_micros(index.saturating_mul(BUCKET_US));
            }
        }
        self.max
    }
}

/// The private dirty memory of this process in KiB, from `smaps_rollup` (or the sum over
/// `smaps` on older kernels). `None` when neither file can be read.
fn private_dirty_kib() -> Option<u64> {
    let text = fs::read_to_string("/proc/self/smaps_rollup")
        .or_else(|_| fs::read_to_string("/proc/self/smaps"))
        .ok()?;
    let total = text
        .lines()
        .filter_map(|line| line.strip_prefix("Private_Dirty:"))
        .filter_map(|rest| rest.trim().strip_suffix("kB")?.trim().parse::<u64>().ok())
        .fold(0u64, u64::saturating_add);
    Some(total)
}

/// User and system CPU time of this process in clock ticks, from `/proc/self/stat`.
fn cpu_ticks() -> Option<u64> {
    let text = fs::read_to_string("/proc/self/stat").ok()?;
    // The command name can hold spaces and brackets, so the fields start after the last `)`.
    let (_, after) = text.rsplit_once(')')?;
    let fields: Vec<&str> = after.split_whitespace().collect();
    // Field 3 (state) is at index 0, so utime (field 14) is at 11 and stime (15) at 12.
    let utime: u64 = fields.get(11)?.parse().ok()?;
    let stime: u64 = fields.get(12)?.parse().ok()?;
    Some(utime.saturating_add(stime))
}

/// A `usize` constant of the runtime source, for example `FRAME_QUEUE_LEN`.
fn runtime_const(name: &str) -> BenchResult<usize> {
    let head = format!("pub const {name}: usize = ");
    let line = RUNTIME_SRC
        .lines()
        .map(str::trim)
        .find(|line| line.starts_with(&head))
        .ok_or_else(|| format!("{name} is not in the runtime source"))?;
    line.get(head.len()..)
        .and_then(|value| value.strip_suffix(';'))
        .map(|value| value.replace('_', ""))
        .and_then(|value| value.parse().ok())
        .ok_or_else(|| format!("{name} has no number value"))
}

/// The time of frame `index` at `rate` frames per second, from the run start.
fn schedule(index: u64, rate: u32) -> Duration {
    let ns = u128::from(index)
        .saturating_mul(1_000_000_000)
        .checked_div(u128::from(rate.max(1)))
        .unwrap_or(u128::MAX);
    Duration::from_nanos(u64::try_from(ns).unwrap_or(u64::MAX))
}

// ---------------------------------------------------------------------------------------------
// Runs
// ---------------------------------------------------------------------------------------------

/// The unpaced decode rate of one thread.
#[derive(Debug, Default)]
struct Throughput {
    frames: u64,
    events: u64,
    batches: u64,
    deframe_drops: u64,
    frames_per_s: f64,
}

/// Decodes `frames` frames on one thread as fast as it can: deframe, decode, normalize,
/// batch and encode.
fn throughput(fx: &Fixture, frames: u64) -> BenchResult<Throughput> {
    let mut stream = Vec::new();
    for index in 0..frames {
        stream.extend_from_slice(fx.encoded(index));
    }
    let mut pipeline = Pipeline::new(fx)?;
    let mut deframer = Deframer::new();
    let mut batcher = Batcher::new();
    let mut arrivals = Vec::with_capacity(BATCH_MAX_EVENTS);
    let mut written = WriteOut::default();
    let mut payloads = Vec::new();
    let mut events = Vec::new();
    let mut result = Throughput::default();
    let mut seq = 0u64;
    let start = Instant::now();
    // Reads of 64 KiB, as the IPC and transport reads use.
    for chunk in stream.chunks(64 * 1024) {
        payloads.clear();
        deframer.push(chunk, &mut payloads);
        for bytes in &payloads {
            let now = Instant::now();
            let frame = Frame::from_bytes(bytes, ns_since(start, now))
                .map_err(|e| format!("frame: {e}"))?;
            events.clear();
            pipeline.process(&frame, &mut events)?;
            result.frames = result.frames.saturating_add(1);
            for event in events.drain(..) {
                seq = seq.saturating_add(1);
                arrivals.push(now);
                batcher.push(Some(seq), event);
                result.events = result.events.saturating_add(1);
                if batcher.needs_flush_before_read() {
                    flush(&mut batcher, &mut arrivals, &mut written)?;
                }
            }
        }
    }
    events.clear();
    pipeline.finish(&mut events);
    for event in events.drain(..) {
        let now = Instant::now();
        seq = seq.saturating_add(1);
        arrivals.push(now);
        batcher.push(Some(seq), event);
        result.events = result.events.saturating_add(1);
        if batcher.needs_flush_before_read() {
            flush(&mut batcher, &mut arrivals, &mut written)?;
        }
    }
    if !batcher.is_empty() {
        flush(&mut batcher, &mut arrivals, &mut written)?;
    }
    let elapsed = start.elapsed().as_secs_f64().max(f64::MIN_POSITIVE);
    result.batches = written.batches;
    result.deframe_drops = deframer.stats().dropped();
    result.frames_per_s = result.frames as f64 / elapsed;
    Ok(result)
}

/// One threaded run.
#[derive(Debug, Clone, Copy)]
struct RunConfig {
    /// Frames per second, or `None` for as fast as the producer can.
    rate: Option<u32>,
    /// Frames to produce.
    frames: u64,
    /// Capacity of the frame queue.
    frame_queue: usize,
    /// Capacity of the event queue.
    event_queue: usize,
    /// Hold the writer until the decode thread has finished, so the event queue fills. The
    /// producer then waits for room in the frame queue, so every frame is decoded and the
    /// event count is known.
    stall_writer: bool,
}

/// What the decode thread counted.
#[derive(Debug, Default)]
struct DecodeOut {
    decoded: u64,
    events_made: u64,
    event_drops: u64,
    latency: Histogram,
}

/// What the writer counted.
#[derive(Debug, Default)]
struct WriteOut {
    events: u64,
    batches: u64,
    bytes: u64,
    max_queue: usize,
    latency: Histogram,
}

/// The result of one threaded run.
#[derive(Debug)]
struct RunReport {
    produced: u64,
    frame_drops: u64,
    deframe_drops: u64,
    max_frame_queue: usize,
    decode: DecodeOut,
    write: WriteOut,
    wall: Duration,
    cpu_percent: Option<f64>,
    dirty_start_kib: Option<u64>,
    dirty_max_kib: Option<u64>,
}

impl RunReport {
    fn dirty_growth_kib(&self) -> Option<u64> {
        Some(self.dirty_max_kib?.saturating_sub(self.dirty_start_kib?))
    }
}

/// Offers one event to the writer queue. A full queue drops and counts it.
fn offer(
    tx: &Sender<Timed<NormalizedEvent>>,
    item: Timed<NormalizedEvent>,
    out: &mut DecodeOut,
) -> BenchResult<()> {
    out.events_made = out.events_made.saturating_add(1);
    match tx.try_send(item) {
        Ok(()) => Ok(()),
        Err(TrySendError::Full(_)) => {
            out.event_drops = out.event_drops.saturating_add(1);
            Ok(())
        }
        Err(TrySendError::Disconnected(_)) => Err("the writer stopped early".to_owned()),
    }
}

/// The decode thread: frames in, events out, until the frame queue closes.
fn decode_loop(
    mut pipeline: Pipeline,
    rx: &Receiver<Timed<Frame>>,
    tx: &Sender<Timed<NormalizedEvent>>,
) -> BenchResult<DecodeOut> {
    let mut out = DecodeOut::default();
    let mut events = Vec::new();
    while let Ok((arrival, frame)) = rx.recv() {
        events.clear();
        pipeline.process(&frame, &mut events)?;
        out.decoded = out.decoded.saturating_add(1);
        out.latency.add(arrival.elapsed());
        for event in events.drain(..) {
            offer(tx, (arrival, event), &mut out)?;
        }
    }
    events.clear();
    pipeline.finish(&mut events);
    let now = Instant::now();
    for event in events.drain(..) {
        offer(tx, (now, event), &mut out)?;
    }
    Ok(out)
}

/// The writer thread: batches events as the IPC session does, until the event queue closes.
fn write_loop(
    rx: &Receiver<Timed<NormalizedEvent>>,
    release: &AtomicBool,
) -> BenchResult<WriteOut> {
    let mut out = WriteOut::default();
    let mut batcher = Batcher::new();
    let mut arrivals = Vec::with_capacity(BATCH_MAX_EVENTS);
    let mut seq = 0u64;
    while !release.load(Ordering::Acquire) {
        out.max_queue = out.max_queue.max(rx.len());
        thread::sleep(GATE_POLL);
    }
    // Like the session: wait for an event, take every event that waits, and send the group.
    while let Ok((arrival, event)) = rx.recv() {
        out.max_queue = out.max_queue.max(rx.len());
        let mut next = Some((arrival, event));
        while let Some((arrival, event)) = next.take() {
            seq = seq.saturating_add(1);
            arrivals.push(arrival);
            batcher.push(Some(seq), event);
            out.events = out.events.saturating_add(1);
            if batcher.needs_flush_before_read() {
                flush(&mut batcher, &mut arrivals, &mut out)?;
            }
            next = rx.try_recv().ok();
        }
        if !batcher.is_empty() {
            flush(&mut batcher, &mut arrivals, &mut out)?;
        }
    }
    Ok(out)
}

/// Runs the producer (as the transport reader) on this thread, with a decode thread and a
/// writer thread behind bounded queues of the runtime sizes.
fn run_pipeline(fx: &Fixture, config: RunConfig) -> BenchResult<RunReport> {
    let pipeline = Pipeline::new(fx)?;
    let (frame_tx, frame_rx) = bounded::<Timed<Frame>>(config.frame_queue);
    let (event_tx, event_rx) = bounded::<Timed<NormalizedEvent>>(config.event_queue);
    let release = Arc::new(AtomicBool::new(!config.stall_writer));

    let decode = thread::Builder::new()
        .name("nj-bench-decode".to_owned())
        .spawn(move || decode_loop(pipeline, &frame_rx, &event_tx))
        .map_err(|e| format!("decode thread: {e}"))?;
    let writer_release = Arc::clone(&release);
    let writer = thread::Builder::new()
        .name("nj-bench-writer".to_owned())
        .spawn(move || write_loop(&event_rx, &writer_release))
        .map_err(|e| format!("writer thread: {e}"))?;

    let cpu_start = cpu_ticks();
    let dirty_start = private_dirty_kib();
    let mut dirty_max = dirty_start;
    let sample = |max: &mut Option<u64>| {
        if let Some(now) = private_dirty_kib() {
            *max = Some(max.map_or(now, |m| m.max(now)));
        }
    };
    let base = Instant::now();
    let mut next_sample = base.checked_add(MEMORY_SAMPLE).unwrap_or(base);
    let mut deframer = Deframer::new();
    let mut payloads = Vec::new();
    let mut produced = 0u64;
    let mut frame_drops = 0u64;
    let mut max_frame_queue = 0usize;
    let mut failure = None;
    'produce: for index in 0..config.frames {
        if let Some(rate) = config.rate {
            let due = base.checked_add(schedule(index, rate)).unwrap_or(base);
            let now = Instant::now();
            if due > now {
                thread::sleep(due.saturating_duration_since(now));
            }
        }
        payloads.clear();
        deframer.push(fx.encoded(index), &mut payloads);
        for bytes in &payloads {
            let arrival = Instant::now();
            let frame = match Frame::from_bytes(bytes, ns_since(base, arrival)) {
                Ok(frame) => frame,
                Err(e) => {
                    failure = Some(format!("frame: {e}"));
                    break 'produce;
                }
            };
            produced = produced.saturating_add(1);
            max_frame_queue = max_frame_queue.max(frame_tx.len());
            let sent = if config.stall_writer {
                frame_tx.send((arrival, frame)).map_err(|_| ())
            } else {
                match frame_tx.try_send((arrival, frame)) {
                    Ok(()) => Ok(()),
                    Err(TrySendError::Full(_)) => {
                        frame_drops = frame_drops.saturating_add(1);
                        Ok(())
                    }
                    Err(TrySendError::Disconnected(_)) => Err(()),
                }
            };
            if sent.is_err() {
                failure = Some("the decode thread stopped early".to_owned());
                break 'produce;
            }
        }
        if Instant::now() >= next_sample {
            sample(&mut dirty_max);
            next_sample = next_sample
                .checked_add(MEMORY_SAMPLE)
                .unwrap_or(next_sample);
        }
    }
    drop(frame_tx);
    // The decode thread never blocks on the event queue, so it ends once the frames are done.
    let decode = decode
        .join()
        .map_err(|_| "the decode thread panicked".to_owned())??;
    // A stalled writer has not read anything yet: the event queue is now as full as it gets.
    sample(&mut dirty_max);
    release.store(true, Ordering::Release);
    let write = writer
        .join()
        .map_err(|_| "the writer thread panicked".to_owned())??;
    let wall = base.elapsed();
    sample(&mut dirty_max);
    if let Some(failure) = failure {
        return Err(failure);
    }
    let cpu_percent = match (cpu_start, cpu_ticks()) {
        (Some(start), Some(end)) => {
            let busy = end.saturating_sub(start) as f64 / USER_HZ;
            Some(100.0 * busy / wall.as_secs_f64().max(f64::MIN_POSITIVE))
        }
        _ => None,
    };
    Ok(RunReport {
        produced,
        frame_drops,
        deframe_drops: deframer.stats().dropped(),
        max_frame_queue,
        decode,
        write,
        wall,
        cpu_percent,
        dirty_start_kib: dirty_start,
        dirty_max_kib: dirty_max,
    })
}

// ---------------------------------------------------------------------------------------------
// Results
// ---------------------------------------------------------------------------------------------

/// Which direction of a metric is better.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Better {
    Higher,
    Lower,
}

/// One measured value.
#[derive(Debug, Clone)]
struct Metric {
    name: &'static str,
    value: f64,
    better: Better,
    /// A lower-is-better value at or below this floor never counts as a regression, because a
    /// change of a very small value is noise.
    floor: f64,
}

fn ms(duration: Duration) -> f64 {
    duration.as_secs_f64() * 1_000.0
}

/// The settings from the environment.
#[derive(Debug, Clone)]
struct Settings {
    paced_seconds: u64,
    soak_seconds: Option<u64>,
    out: Option<String>,
    baseline: Option<String>,
}

fn env_seconds(name: &str, default: u64) -> BenchResult<u64> {
    match std::env::var(name) {
        Ok(text) => match text.trim().parse::<u64>() {
            Ok(0) | Err(_) => Err(format!("{name} must be a whole number of seconds above 0")),
            Ok(seconds) => Ok(seconds),
        },
        Err(_) => Ok(default),
    }
}

impl Settings {
    fn from_env() -> BenchResult<Self> {
        let paced_seconds = env_seconds("NJ_PERF_SECONDS", DEFAULT_PACED_SECONDS)?;
        let soak = match std::env::var("NJ_PERF_MODE").as_deref() {
            Ok("soak") => true,
            Ok("") | Err(_) => false,
            Ok(other) => return Err(format!("NJ_PERF_MODE {other:?} is not known, use soak")),
        };
        let soak_seconds = if soak {
            Some(env_seconds("NJ_PERF_SOAK_SECONDS", DEFAULT_SOAK_SECONDS)?)
        } else {
            None
        };
        let path = |name: &str| std::env::var(name).ok().filter(|p| !p.trim().is_empty());
        Ok(Self {
            paced_seconds,
            soak_seconds,
            out: path("NJ_PERF_OUT"),
            baseline: path("NJ_PERF_BASELINE"),
        })
    }
}

/// Parses a results file: `name value` lines. Empty lines and `#` lines are skipped.
fn parse_results(text: &str) -> Vec<(String, f64)> {
    text.lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .filter_map(|line| {
            let (name, value) = line.split_once(char::is_whitespace)?;
            Some((name.to_owned(), value.trim().parse().ok()?))
        })
        .collect()
}

/// The regressions of `metrics` against `baseline`, as messages. A metric that is not in the
/// baseline is skipped.
fn regressions(metrics: &[Metric], baseline: &[(String, f64)]) -> Vec<String> {
    let mut found = Vec::new();
    for metric in metrics {
        let Some((_, base)) = baseline.iter().find(|(name, _)| name == metric.name) else {
            continue;
        };
        let base = *base;
        let worse = match metric.better {
            Better::Higher => base > 0.0 && metric.value < base * (1.0 - REGRESSION_LIMIT),
            Better::Lower => metric.value > base.max(metric.floor) * (1.0 + REGRESSION_LIMIT),
        };
        if worse {
            found.push(format!(
                "{} is {:.3}, more than 20% worse than the baseline {:.3}",
                metric.name, metric.value, base
            ));
        }
    }
    found
}

/// Adds a failure when `ok` is false.
fn check(failures: &mut Vec<String>, ok: bool, message: impl FnOnce() -> String) {
    if !ok {
        failures.push(message());
    }
}

// ---------------------------------------------------------------------------------------------
// The bench
// ---------------------------------------------------------------------------------------------

/// Runs every measurement, prints and stores the results, and returns every budget failure.
fn run() -> BenchResult<()> {
    let settings = Settings::from_env()?;
    let fx = Fixture::new()?;
    let frame_queue = runtime_const("FRAME_QUEUE_LEN")?;
    let event_queue = runtime_const("EVENT_QUEUE_LEN")?;
    let mut metrics: Vec<Metric> = Vec::new();
    let mut failures: Vec<String> = Vec::new();

    // Bounded queues: the runtime and IPC sizes.
    for (name, len) in [
        ("frame queue", frame_queue),
        ("event queue", event_queue),
        ("IPC session queue", SESSION_QUEUE_LEN),
    ] {
        check(&mut failures, (1..=MAX_QUEUE).contains(&len), || {
            format!("the {name} holds {len} items, the limit is 1 to {MAX_QUEUE}")
        });
    }

    // Throughput on one thread, unpaced.
    let unpaced = throughput(&fx, THROUGHPUT_FRAMES)?;
    println!(
        "unpaced: {} frames, {} events, {} batches, {:.0} frames/s",
        unpaced.frames, unpaced.events, unpaced.batches, unpaced.frames_per_s
    );
    check(&mut failures, unpaced.frames == THROUGHPUT_FRAMES, || {
        format!(
            "unpaced: {} of {THROUGHPUT_FRAMES} frames decoded",
            unpaced.frames
        )
    });
    check(&mut failures, unpaced.deframe_drops == 0, || {
        format!(
            "unpaced: {} frames dropped by the deframer",
            unpaced.deframe_drops
        )
    });
    check(&mut failures, unpaced.events > 0, || {
        "unpaced: no events, so the map did not match the bench table".to_owned()
    });
    check(
        &mut failures,
        unpaced.frames_per_s >= f64::from(TARGET_RATE),
        || {
            format!(
                "unpaced: {:.0} frames/s, the minimum is {TARGET_RATE}",
                unpaced.frames_per_s
            )
        },
    );
    metrics.push(Metric {
        name: "unpaced_frames_per_s",
        value: unpaced.frames_per_s,
        better: Better::Higher,
        floor: 0.0,
    });

    // Paced at the target rate: no drops, and the latency limits.
    let paced_frames = u64::from(TARGET_RATE).saturating_mul(settings.paced_seconds);
    let paced = run_pipeline(
        &fx,
        RunConfig {
            rate: Some(TARGET_RATE),
            frames: paced_frames,
            frame_queue,
            event_queue,
            stall_writer: false,
        },
    )?;
    report_run("paced", &paced);
    check_no_drops("paced", &paced, &mut failures);
    check_latency("paced", &paced, &mut failures);
    let paced_rate = paced.decode.decoded as f64 / paced.wall.as_secs_f64().max(f64::MIN_POSITIVE);
    check(&mut failures, paced.decode.decoded == paced_frames, || {
        format!(
            "paced: {} of {paced_frames} frames decoded",
            paced.decode.decoded
        )
    });
    metrics.push(Metric {
        name: "paced_event_p99_ms",
        value: ms(paced.write.latency.percentile(0.99)),
        better: Better::Lower,
        floor: 5.0,
    });
    metrics.push(Metric {
        name: "paced_decode_p99_ms",
        value: ms(paced.decode.latency.percentile(0.99)),
        better: Better::Lower,
        floor: 5.0,
    });
    println!("paced: {paced_rate:.0} frames/s at wall speed");

    // Soak at the reference rate: memory and CPU.
    if let Some(seconds) = settings.soak_seconds {
        let soak_frames = u64::from(REFERENCE_RATE).saturating_mul(seconds);
        let soak = run_pipeline(
            &fx,
            RunConfig {
                rate: Some(REFERENCE_RATE),
                frames: soak_frames,
                frame_queue,
                event_queue,
                stall_writer: false,
            },
        )?;
        report_run("soak", &soak);
        check_no_drops("soak", &soak, &mut failures);
        check_latency("soak", &soak, &mut failures);
        match soak.dirty_max_kib {
            Some(kib) => {
                check(&mut failures, kib <= MAX_PRIVATE_DIRTY_KIB, || {
                    format!("soak: private dirty {kib} KiB, limit {MAX_PRIVATE_DIRTY_KIB} KiB")
                });
                metrics.push(Metric {
                    name: "soak_private_dirty_kib",
                    value: kib as f64,
                    better: Better::Lower,
                    floor: 4_096.0,
                });
            }
            None => failures.push("soak: the private dirty memory could not be read".to_owned()),
        }
        match soak.cpu_percent {
            Some(cpu) => {
                check(&mut failures, cpu <= MAX_CPU_PERCENT, || {
                    format!("soak: average CPU {cpu:.2}% of one core, limit {MAX_CPU_PERCENT}%")
                });
                metrics.push(Metric {
                    name: "soak_cpu_percent",
                    value: cpu,
                    better: Better::Lower,
                    floor: 0.5,
                });
            }
            None => failures.push("soak: the CPU time could not be read".to_owned()),
        }
    }

    // A stalled writer: the queues stay bounded and the overflow is counted. The run makes
    // about twice as many events as the event queue holds, from the event rate of the
    // unpaced run.
    let events_per_frame = unpaced.events as f64 / unpaced.frames.max(1) as f64;
    let wanted_events = 2.0 * event_queue as f64;
    let stall_frames = (wanted_events / events_per_frame.max(1e-3)).ceil() as u64;
    let stall = run_pipeline(
        &fx,
        RunConfig {
            rate: None,
            frames: stall_frames.clamp(1, 10 * THROUGHPUT_FRAMES),
            frame_queue,
            event_queue,
            stall_writer: true,
        },
    )?;
    report_run("stall", &stall);
    let held = stall.write.max_queue;
    check(&mut failures, held <= event_queue, || {
        format!("stall: the event queue held {held} items, its size is {event_queue}")
    });
    let held = stall.max_frame_queue;
    check(&mut failures, held <= frame_queue, || {
        format!("stall: the frame queue held {held} items, its size is {frame_queue}")
    });
    check(&mut failures, stall.decode.event_drops > 0, || {
        "stall: the event queue never overflowed, so the stall did not test the bound".to_owned()
    });
    check(
        &mut failures,
        stall.decode.decoded.saturating_add(stall.frame_drops) == stall.produced,
        || {
            format!(
                "stall: {} frames produced, {} decoded and {} dropped do not add up",
                stall.produced, stall.decode.decoded, stall.frame_drops
            )
        },
    );
    check(
        &mut failures,
        stall.write.events.saturating_add(stall.decode.event_drops) == stall.decode.events_made,
        || {
            format!(
                "stall: {} events made, {} written and {} dropped do not add up",
                stall.decode.events_made, stall.write.events, stall.decode.event_drops
            )
        },
    );
    if let Some(growth) = stall.dirty_growth_kib() {
        check(&mut failures, growth <= MAX_STALL_GROWTH_KIB, || {
            format!("stall: memory grew by {growth} KiB, the limit is {MAX_STALL_GROWTH_KIB} KiB")
        });
    }

    // Results and the baseline.
    let mut text = String::from("# name value\n");
    for metric in &metrics {
        let _ = writeln!(text, "{} {:.3}", metric.name, metric.value);
    }
    print!("{text}");
    if let Some(path) = &settings.out {
        fs::write(path, &text).map_err(|e| format!("results file {path}: {e}"))?;
    }
    if let Some(path) = &settings.baseline {
        let baseline =
            fs::read_to_string(path).map_err(|e| format!("baseline file {path}: {e}"))?;
        failures.extend(regressions(&metrics, &parse_results(&baseline)));
    }

    if failures.is_empty() {
        Ok(())
    } else {
        Err(failures.join("\n"))
    }
}

fn report_run(label: &str, run: &RunReport) {
    println!(
        "{label}: produced {} decoded {} frame drops {} HDLC drops {} events {} written {} \
         event drops {} batches {} ({} bytes) event p99 {:.2} ms max {:.2} ms decode p99 {:.2} ms \
         max queues {}/{} cpu {:?}% dirty {:?}..{:?} KiB in {:.1} s",
        run.produced,
        run.decode.decoded,
        run.frame_drops,
        run.deframe_drops,
        run.decode.events_made,
        run.write.events,
        run.decode.event_drops,
        run.write.batches,
        run.write.bytes,
        ms(run.write.latency.percentile(0.99)),
        ms(run.write.latency.max),
        ms(run.decode.latency.percentile(0.99)),
        run.max_frame_queue,
        run.write.max_queue,
        run.cpu_percent,
        run.dirty_start_kib,
        run.dirty_max_kib,
        run.wall.as_secs_f64(),
    );
}

fn check_no_drops(label: &str, run: &RunReport, failures: &mut Vec<String>) {
    let drops = run
        .frame_drops
        .saturating_add(run.deframe_drops)
        .saturating_add(run.decode.event_drops);
    check(failures, drops == 0, || {
        format!(
            "{label}: {} frame, {} HDLC and {} event drops, the limit is none",
            run.frame_drops, run.deframe_drops, run.decode.event_drops
        )
    });
    check(failures, run.decode.events_made > 0, || {
        format!("{label}: no events, so the map did not match the bench table")
    });
}

fn check_latency(label: &str, run: &RunReport, failures: &mut Vec<String>) {
    for (what, histogram) in [
        ("frame to EventBatch", &run.write.latency),
        ("frame to decode end", &run.decode.latency),
    ] {
        let p99 = histogram.percentile(0.99);
        check(failures, p99 <= MAX_P99, || {
            format!(
                "{label}: {what} p99 is {:.2} ms, the limit is {:.0} ms",
                ms(p99),
                ms(MAX_P99)
            )
        });
    }
}

/// The entry point when the target runs without the test harness.
#[cfg(not(test))]
fn main() {
    if let Err(failures) = run() {
        eprintln!("performance budget failed:\n{failures}");
        std::process::exit(1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The whole budget in one test, so no other test runs at the same time and changes the
    /// timing.
    #[test]
    fn pipeline_meets_the_performance_budget() -> BenchResult<()> {
        run()
    }

    #[test]
    fn helpers_work() -> BenchResult<()> {
        let mut histogram = Histogram::default();
        assert_eq!(histogram.percentile(0.99), Duration::ZERO);
        for us in 1..=100u64 {
            histogram.add(Duration::from_micros(us * 1_000));
        }
        histogram.add(Duration::from_secs(5));
        // 101 samples: the 51st is 51 ms, in the bucket that ends at 51.1 ms.
        assert_eq!(histogram.percentile(0.5), Duration::from_micros(51_100));
        // The last sample is past the buckets, so the maximum is the answer.
        assert_eq!(histogram.percentile(1.0), Duration::from_secs(5));

        assert!(runtime_const("FRAME_QUEUE_LEN").is_ok_and(|len| len > 0));
        assert!(runtime_const("EVENT_QUEUE_LEN").is_ok_and(|len| len > 0));
        assert!(runtime_const("NOT_A_CONSTANT").is_err());
        assert_eq!(schedule(1_000, 1_000), Duration::from_secs(1));
        assert_eq!(schedule(5, 0), Duration::from_secs(5));

        let baseline = parse_results("# c\nfps 1000\nlat 10\n\nbad line x\n");
        assert_eq!(baseline.len(), 2);
        let metric = |name, value, better| Metric {
            name,
            value,
            better,
            floor: 5.0,
        };
        assert!(regressions(&[metric("fps", 850.0, Better::Higher)], &baseline).is_empty());
        assert_eq!(
            regressions(&[metric("fps", 790.0, Better::Higher)], &baseline).len(),
            1
        );
        assert!(regressions(&[metric("lat", 11.9, Better::Lower)], &baseline).is_empty());
        assert_eq!(
            regressions(&[metric("lat", 12.1, Better::Lower)], &baseline).len(),
            1
        );
        assert!(regressions(&[metric("new", 1.0, Better::Lower)], &baseline).is_empty());
        Ok(())
    }
}
