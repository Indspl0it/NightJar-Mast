//! Wiring of the `0x9E` metadata decoder and its count normalizer.
//!
//! [`register`] adds the `meta` decoder for the DIAG log transports and the `meta` normalizer.
//! The normalizer never sends one event per frame: the modem sends 95 to 145 of these frames each
//! second for each of 14 log codes. It counts the frames per SIM, log code and frame length and
//! sends one `EncryptedLogMeta` event with a `count` for each group. The length is the common
//! length of the counted frames, so the app can still tell a frame of one length from another.
//! It sends the counts when a plaintext over-the-air message or a sequence skip arrives on the
//! same decode thread, when the logger session that made the frames has ended (see
//! [`session_ended`]; the counts go out with the next record), and when [`FLUSH_FRAMES`] frames
//! are waiting. QMI and modem state records reach other decode threads and do not flush these
//! counts. At daemon stop up to [`FLUSH_FRAMES`] counted frames are dropped. There is no timer.
//! The header has no direction, so the events have no direction.
//! Each decode thread gets its own decoder, so each one tracks sequence gaps on its own.
//!
//! By default a decoder keeps only the 32-byte header of each frame and discards the
//! ciphertext. The research-mode handler calls [`set_keep_ciphertext`] on each push and at the
//! start and end of each app connection. The runtime makes the decoders once per decode thread,
//! so the decoder reads the setting at each frame ([`ResearchMetaDecoder`]): one atomic load
//! while research mode is off, plus a monotonic clock read while it is on with a time limit.
//! The time limit of a push is checked when a frame arrives, so no timer ends it.

use std::collections::BTreeMap;
use std::sync::LazyLock;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use nj_core::{BridgeError, Decoder, Normalize, NormalizeContext, Record};
use nj_meta::MetaDecoder;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, EncryptedLogMeta, NormalizedEvent, Source};

use super::{DecoderEntry, Registry};

/// The transports whose frames carry DIAG `0x9E` frames: the live DIAG stream and the
/// `diag_mdlog` fallback.
const META_TRANSPORTS: &[&str] = &["diag", "mdlog"];

/// The most frames that wait for a flush. A flush then sends one event for each group.
const FLUSH_FRAMES: u32 = 1_024;

/// The most groups (SIM, log code and length) that wait for a flush. A new group above it flushes first.
const MAX_GROUPS: usize = 256;

/// The backend name of the events.
const BACKEND: &str = "qualcomm";

/// The sequence number of the next event. One counter for the process, as in the other
/// normalizers. The IPC layer owns the numbers that the app sees.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

/// Counts the ended logger sessions. A counter that sees a new value sends its counts first.
static SESSION_EPOCH: AtomicU64 = AtomicU64::new(0);

/// Tells every count normalizer that a logger session ended: the counts of the old session go out
/// with the next record.
pub(crate) fn session_ended() {
    SESSION_EPOCH.fetch_add(1, Ordering::AcqRel);
}

/// Frames of one SIM, log code and length that wait for a flush.
#[derive(Debug, Default, Clone, Copy)]
struct Pending {
    frames: u32,
    last_seq: u64,
    last_modem_ts: u64,
    last_elapsed_ns: i64,
}

/// Counts `0x9E` header records and sends the counts. See the module comment.
#[derive(Debug, Default)]
struct MetaCounter {
    groups: BTreeMap<(u32, u16, u16), Pending>,
    waiting: u32,
    epoch: u64,
}

impl MetaCounter {
    fn flush(&mut self, out: &mut Vec<NormalizedEvent>) -> usize {
        let groups = std::mem::take(&mut self.groups);
        self.waiting = 0;
        let count = groups.len();
        for ((sub_id, log_code, len), pending) in groups {
            out.push(NormalizedEvent {
                seq: NEXT_SEQ.fetch_add(1, Ordering::Relaxed),
                ts_elapsed_ns: pending.last_elapsed_ns,
                sim: i32::try_from(sub_id).unwrap_or(-1),
                source: Source::Meta as i32,
                confidence: Confidence::High as i32,
                backend: BACKEND.to_owned(),
                ts_wall_ms: wall_clock_ms(),
                body: Some(Body::EncryptedLogMeta(EncryptedLogMeta {
                    log_code: u32::from(log_code),
                    length: u32::from(len),
                    diag_seq: u32::try_from(pending.last_seq).unwrap_or(u32::MAX),
                    modem_ts: pending.last_modem_ts,
                    count: pending.frames,
                    ..Default::default()
                })),
                ..Default::default()
            });
        }
        count
    }
}

fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

impl Normalize<NormalizedEvent> for MetaCounter {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let epoch = SESSION_EPOCH.load(Ordering::Acquire);
        let mut sent = 0;
        if epoch != self.epoch {
            self.epoch = epoch;
            sent = self.flush(out);
        }
        match record {
            Record::Meta(meta) => {
                let key = (meta.sub_id, meta.log_code, meta.len);
                if !self.groups.contains_key(&key) && self.groups.len() >= MAX_GROUPS {
                    sent = sent.saturating_add(self.flush(out));
                }
                let entry = self.groups.entry(key).or_default();
                entry.frames = entry.frames.saturating_add(1);
                entry.last_seq = meta.seq;
                entry.last_modem_ts = meta.time.modem_ts.unwrap_or(0);
                entry.last_elapsed_ns = ctx.elapsed_ns(&meta.time);
                self.waiting = self.waiting.saturating_add(1);
                if self.waiting >= FLUSH_FRAMES {
                    sent = sent.saturating_add(self.flush(out));
                }
                Ok(sent)
            }
            Record::Ota(_) | Record::Qmi(_) | Record::Remoteproc(_) | Record::MetaGap(_) => {
                Ok(sent.saturating_add(self.flush(out)))
            }
            _ => Ok(sent),
        }
    }
}

fn make_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
    Ok(Box::new(MetaCounter::default()))
}

/// Until when research mode keeps the ciphertext, in nanoseconds after [`KEEP_EPOCH`]:
/// [`KEEP_OFF`] (the default) or [`KEEP_UNTIL_RESET`].
static KEEP_UNTIL_NS: AtomicU64 = AtomicU64::new(KEEP_OFF);

/// The start of the [`KEEP_UNTIL_NS`] clock: a monotonic instant, so a wall-clock change does
/// not move the end of research mode.
static KEEP_EPOCH: LazyLock<Instant> = LazyLock::new(Instant::now);

/// [`KEEP_UNTIL_NS`] value: the ciphertext is dropped.
const KEEP_OFF: u64 = 0;

/// [`KEEP_UNTIL_NS`] value: the ciphertext is kept until the next call of
/// [`set_keep_ciphertext`] (the push holds until the connection ends).
const KEEP_UNTIL_RESET: u64 = u64::MAX;

/// Registers the `meta` decoder.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_decoder(DecoderEntry {
        name: "meta",
        transports: META_TRANSPORTS,
        factory: make_decoder,
    });
    registry.add_normalizer("meta", make_normalizer);
}

/// Makes one decoder that follows the research-mode setting at each frame.
fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    Ok(Box::new(ResearchMetaDecoder::new(keep_ciphertext_now)))
}

/// Sets whether the decoders keep the ciphertext from the next frame on. Only research mode
/// turns it on: `keep` is true while research mode is on, and `valid_for` is the time that the
/// push stays valid, or `None` when it holds until the connection ends. With `keep` false the
/// ciphertext is dropped.
pub(crate) fn set_keep_ciphertext(keep: bool, valid_for: Option<Duration>) {
    let until = keep_until(keep, valid_for, elapsed_ns());
    KEEP_UNTIL_NS.store(until, Ordering::Release);
}

/// The [`KEEP_UNTIL_NS`] value for a setting made at `now_ns`.
fn keep_until(keep: bool, valid_for: Option<Duration>, now_ns: u64) -> u64 {
    match (keep, valid_for) {
        (false, _) => KEEP_OFF,
        (true, None) => KEEP_UNTIL_RESET,
        (true, Some(valid_for)) => {
            let valid_ns = u64::try_from(valid_for.as_nanos()).unwrap_or(u64::MAX);
            // A zero time limit is already over. The sum stays below the "until reset" value.
            match now_ns.saturating_add(valid_ns) {
                end if end == now_ns => KEEP_OFF,
                end => end.min(KEEP_UNTIL_RESET.saturating_sub(1)),
            }
        }
    }
}

/// True when the setting `until` keeps the ciphertext at `now_ns`.
fn keeps_at(until: u64, now_ns: u64) -> bool {
    match until {
        KEEP_OFF => false,
        KEEP_UNTIL_RESET => true,
        end => now_ns < end,
    }
}

/// True when research mode keeps the ciphertext now. Reads the clock only while a time limit
/// runs.
fn keep_ciphertext_now() -> bool {
    match KEEP_UNTIL_NS.load(Ordering::Acquire) {
        KEEP_OFF => false,
        KEEP_UNTIL_RESET => true,
        end => keeps_at(end, elapsed_ns()),
    }
}

/// Nanoseconds since [`KEEP_EPOCH`].
fn elapsed_ns() -> u64 {
    u64::try_from(KEEP_EPOCH.elapsed().as_nanos()).unwrap_or(u64::MAX)
}

/// The `meta` decoder of the runtime: a [`MetaDecoder`] that follows the research-mode setting.
///
/// The setting of a [`MetaDecoder`] is fixed when it is made, and the runtime makes its
/// decoders once. When the setting changes, the next frame gets a new [`MetaDecoder`] with the
/// new setting. Its sequence tracking starts again, so a skip that spans the change is not
/// reported; the frames themselves are all decoded.
struct ResearchMetaDecoder {
    inner: MetaDecoder,
    keep: bool,
    source: fn() -> bool,
}

impl ResearchMetaDecoder {
    /// A decoder that reads the setting from `source` at each frame.
    fn new(source: fn() -> bool) -> Self {
        let keep = source();
        Self {
            inner: MetaDecoder::new(keep),
            keep,
            source,
        }
    }
}

impl Decoder for ResearchMetaDecoder {
    fn name(&self) -> &'static str {
        self.inner.name()
    }

    fn decode(
        &mut self,
        frame: &nj_core::Frame,
        out: &mut Vec<Record>,
    ) -> Result<usize, BridgeError> {
        let keep = (self.source)();
        if keep != self.keep {
            self.inner = MetaDecoder::new(keep);
            self.keep = keep;
        }
        self.inner.decode(frame, out)
    }
}

#[cfg(test)]
mod tests {
    use nj_core::{Frame, Record};

    use super::*;

    #[test]
    fn register_adds_the_meta_decoder_for_the_log_transports() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty());
        let entry = registry.decoders().iter().find(|d| d.name == "meta");
        assert_eq!(entry.map(|e| e.transports), Some(META_TRANSPORTS));
        assert!(registry.normalizers().iter().any(|n| n.name == "meta"));
    }

    fn meta_record(sub_id: u32, code: u16, len: u16, seq: u64) -> Record {
        let mut meta = nj_core::MetaRecord::new(nj_core::RecordTime::received(seq as i64));
        meta.sub_id = sub_id;
        meta.log_code = code;
        meta.len = len;
        meta.seq = seq;
        Record::Meta(meta)
    }

    fn feed(
        counter: &mut MetaCounter,
        record: &Record,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let fit = nj_core::ClockFit::new(1.0)?;
        counter.normalize(record, &NormalizeContext::new(&fit), out)
    }

    #[test]
    fn frames_are_counted_per_sim_and_code_and_sent_at_a_flush_point() -> Result<(), BridgeError> {
        let mut counter = MetaCounter::default();
        let mut out = Vec::new();
        for seq in 1..=3 {
            assert_eq!(
                feed(&mut counter, &meta_record(0, 0xB821, 40, seq), &mut out)?,
                0
            );
        }
        feed(&mut counter, &meta_record(0, 0xB0C0, 53, 4), &mut out)?;
        feed(&mut counter, &meta_record(1, 0xB821, 10, 5), &mut out)?;
        feed(&mut counter, &meta_record(0, 0xB821, 53, 6), &mut out)?;
        assert!(out.is_empty(), "nothing goes out before a flush point");

        let ota = Record::Ota(nj_core::OtaRecord::default());
        assert_eq!(feed(&mut counter, &ota, &mut out)?, 4);
        let mut seen: Vec<(i32, u32, u32, u32, u32)> = out
            .iter()
            .filter_map(|e| match &e.body {
                Some(Body::EncryptedLogMeta(m)) => {
                    Some((e.sim, m.log_code, m.count, m.length, m.diag_seq))
                }
                _ => None,
            })
            .collect();
        seen.sort_unstable();
        assert_eq!(
            seen,
            vec![
                (0, 0xB0C0, 1, 53, 4),
                (0, 0xB821, 1, 53, 6),
                (0, 0xB821, 3, 40, 3),
                (1, 0xB821, 1, 10, 5),
            ]
        );
        // The counts start again after a flush.
        out.clear();
        assert_eq!(feed(&mut counter, &ota, &mut out)?, 0);
        Ok(())
    }

    #[test]
    fn a_full_queue_of_frames_flushes_without_a_flush_point() -> Result<(), BridgeError> {
        let mut counter = MetaCounter::default();
        let mut out = Vec::new();
        let mut sent = 0;
        for seq in 0..u64::from(FLUSH_FRAMES) {
            sent += feed(&mut counter, &meta_record(0, 0xB821, 1, seq), &mut out)?;
        }
        assert_eq!(sent, 1);
        let Some(Body::EncryptedLogMeta(m)) = out.first().and_then(|e| e.body.as_ref()) else {
            return Err(BridgeError::Unsupported { what: "no event" });
        };
        assert_eq!(m.count, FLUSH_FRAMES);
        Ok(())
    }

    /// One `0x9E` frame of log code 0xB821 with sequence number `seq` and 4 ciphertext bytes.
    fn meta_frame(seq: u64) -> Result<Frame, BridgeError> {
        let mut bytes = vec![0x9E, 0x01, 0xC7, 0x00, 1, 0, 0, 0, 1, 2, 0, 0];
        bytes.extend_from_slice(&7u64.to_le_bytes());
        bytes.extend_from_slice(&16u16.to_le_bytes());
        bytes.extend_from_slice(&0xB821u16.to_le_bytes());
        bytes.extend_from_slice(&seq.to_le_bytes());
        bytes.extend_from_slice(&[0xAB; 4]);
        Frame::from_bytes(&bytes, 0)
    }

    /// The ciphertext of the one meta record that `decoder` makes of `frame`.
    fn ciphertext_of(
        decoder: &mut dyn Decoder,
        frame: &Frame,
    ) -> Result<Option<Vec<u8>>, Box<dyn std::error::Error>> {
        let mut out = Vec::new();
        decoder.decode(frame, &mut out)?;
        let [Record::Meta(meta)] = out.as_slice() else {
            return Err("expected one meta record".into());
        };
        assert_eq!(meta.log_code, 0xB821);
        Ok(meta.ciphertext.clone())
    }

    #[test]
    fn the_runtime_decoder_is_named_meta() -> Result<(), BridgeError> {
        assert_eq!(make_decoder()?.name(), "meta");
        Ok(())
    }

    #[test]
    fn a_decoder_with_research_mode_off_keeps_only_the_header()
    -> Result<(), Box<dyn std::error::Error>> {
        let mut decoder = ResearchMetaDecoder::new(|| false);
        assert_eq!(ciphertext_of(&mut decoder, &meta_frame(1)?)?, None);
        Ok(())
    }

    static FAKE_RESEARCH: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

    fn fake_research() -> bool {
        FAKE_RESEARCH.load(Ordering::Acquire)
    }

    /// The decoder is made once, as the runtime does. Research mode on: the next frame keeps
    /// its ciphertext. Off: the next frame drops it.
    #[test]
    fn a_running_decoder_follows_research_mode_at_the_next_frame()
    -> Result<(), Box<dyn std::error::Error>> {
        FAKE_RESEARCH.store(false, Ordering::Release);
        let mut decoder = ResearchMetaDecoder::new(fake_research);
        assert_eq!(ciphertext_of(&mut decoder, &meta_frame(1)?)?, None);
        FAKE_RESEARCH.store(true, Ordering::Release);
        assert_eq!(
            ciphertext_of(&mut decoder, &meta_frame(2)?)?,
            Some(vec![0xAB; 4])
        );
        assert_eq!(
            ciphertext_of(&mut decoder, &meta_frame(3)?)?,
            Some(vec![0xAB; 4])
        );
        FAKE_RESEARCH.store(false, Ordering::Release);
        assert_eq!(ciphertext_of(&mut decoder, &meta_frame(4)?)?, None);
        Ok(())
    }

    #[test]
    fn the_keep_setting_follows_the_push_and_its_time_limit() {
        let now = 1_000_u64;
        // Off, whatever the time limit.
        assert_eq!(keep_until(false, None, now), KEEP_OFF);
        assert_eq!(
            keep_until(false, Some(Duration::from_secs(5)), now),
            KEEP_OFF
        );
        // On until the connection ends.
        let until = keep_until(true, None, now);
        assert_eq!(until, KEEP_UNTIL_RESET);
        assert!(keeps_at(until, u64::MAX));
        // On for 30 s: kept before the end, dropped from the end on.
        let until = keep_until(true, Some(Duration::from_secs(30)), now);
        assert!(keeps_at(until, now));
        assert!(keeps_at(until, now.saturating_add(29_999_999_999)));
        assert!(!keeps_at(until, now.saturating_add(30_000_000_000)));
        // A zero time limit is already over.
        assert_eq!(keep_until(true, Some(Duration::ZERO), now), KEEP_OFF);
        // A huge time limit does not turn into "until the connection ends" or wrap.
        let until = keep_until(true, Some(Duration::MAX), now);
        assert_ne!(until, KEEP_UNTIL_RESET);
        assert!(keeps_at(until, now));
        assert!(!keeps_at(KEEP_OFF, now));
    }
}
