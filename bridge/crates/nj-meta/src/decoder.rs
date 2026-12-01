//! The `0x9E` decoder: one frame in, a metadata record (and maybe a gap record) out.

use nj_core::{BridgeError, Decoder, Frame, MetaGapRecord, MetaRecord, Record, RecordTime};

use crate::gap::{GapTracker, Step};
use crate::header::{self, Header};

/// Decoder counters since the decoder was made. Every counter saturates.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct MetaStats {
    /// Frames decoded into a record.
    pub frames: u64,
    /// Frames dropped because they are shorter than the header or `len` reaches past them.
    pub truncated: u64,
    /// Frames dropped because `len` is smaller than the log header.
    pub malformed: u64,
    /// Frames dropped because the fixed header bytes are unknown.
    pub unknown_header: u64,
    /// Frames with bytes after the end that `len` gives. They are decoded.
    pub trailing_bytes: u64,
    /// Gap records emitted.
    pub gaps: u64,
    /// Sequence numbers inside all gaps.
    pub missing_seq: u64,
    /// Repeated sequence numbers.
    pub repeats: u64,
    /// Backward steps of the sequence number.
    pub backward: u64,
    /// Frames of a subscription beyond the tracker limit, without a gap check.
    pub untracked: u64,
    /// Ciphertext bytes discarded because research mode is off.
    pub ciphertext_discarded: u64,
}

/// Decodes `0x9E` frames.
///
/// By default only the 32-byte header is kept and the ciphertext is discarded. With
/// `keep_ciphertext`, research mode keeps the ciphertext in the record so that the ring can
/// store it. The bridge never decrypts it.
#[derive(Debug, Clone)]
pub struct MetaDecoder {
    keep_ciphertext: bool,
    gaps: GapTracker,
    stats: MetaStats,
}

impl MetaDecoder {
    /// A decoder. `keep_ciphertext` is true only in research mode.
    pub fn new(keep_ciphertext: bool) -> Self {
        Self {
            keep_ciphertext,
            gaps: GapTracker::new(),
            stats: MetaStats::default(),
        }
    }

    /// The counters.
    pub fn stats(&self) -> MetaStats {
        self.stats
    }

    /// Forgets the sequence numbers of every subscription, for example after a transport
    /// reconnect. The counters stay.
    pub fn reset_gaps(&mut self) {
        self.gaps.reset();
    }

    /// Decodes one frame's bytes received at `received_ns` and appends the records.
    ///
    /// A frame that does not start with `0x9E` gives no record and no error. A bad `0x9E`
    /// frame is counted and returned as an input error. It changes no sequence state.
    pub fn decode_bytes(
        &mut self,
        bytes: &[u8],
        received_ns: i64,
        out: &mut Vec<Record>,
    ) -> Result<usize, BridgeError> {
        let parsed = match header::parse(bytes) {
            Ok(Some(parsed)) => parsed,
            Ok(None) => return Ok(0),
            Err(error) => {
                match &error {
                    BridgeError::Truncated { .. } => bump(&mut self.stats.truncated),
                    BridgeError::Unsupported { .. } => bump(&mut self.stats.unknown_header),
                    _ => bump(&mut self.stats.malformed),
                }
                return Err(error);
            }
        };
        bump(&mut self.stats.frames);
        if parsed.trailing > 0 {
            bump(&mut self.stats.trailing_bytes);
        }
        let time = RecordTime::modem(parsed.ts, received_ns);
        let mut appended = 0usize;
        match self.gaps.observe(parsed.sub_id, parsed.seq) {
            Step::Gap { from, to } => {
                bump(&mut self.stats.gaps);
                let missing = to.saturating_sub(from).saturating_add(1);
                self.stats.missing_seq = self.stats.missing_seq.saturating_add(missing);
                let mut gap = MetaGapRecord::new(time);
                gap.sub_id = parsed.sub_id;
                gap.from = from;
                gap.to = to;
                out.push(Record::MetaGap(gap));
                appended = appended.saturating_add(1);
            }
            Step::Repeat => bump(&mut self.stats.repeats),
            Step::Backward => bump(&mut self.stats.backward),
            Step::Untracked => bump(&mut self.stats.untracked),
            Step::First | Step::Next => {}
        }
        out.push(Record::Meta(self.record(&parsed, time)));
        Ok(appended.saturating_add(1))
    }

    fn record(&mut self, parsed: &Header<'_>, time: RecordTime) -> MetaRecord {
        let mut record = MetaRecord::new(time);
        record.sub_id = parsed.sub_id;
        record.reserved = parsed.reserved;
        record.seq = parsed.seq;
        record.len = parsed.len;
        record.log_code = parsed.log_code;
        record.header = parsed.raw;
        if self.keep_ciphertext {
            record.ciphertext = Some(parsed.ciphertext.to_vec());
        } else {
            let discarded = u64::try_from(parsed.ciphertext.len()).unwrap_or(u64::MAX);
            self.stats.ciphertext_discarded =
                self.stats.ciphertext_discarded.saturating_add(discarded);
        }
        record
    }
}

impl Decoder for MetaDecoder {
    fn name(&self) -> &'static str {
        "meta"
    }

    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        self.decode_bytes(frame.bytes(), frame.received_ns(), out)
    }
}

fn bump(counter: &mut u64) {
    *counter = counter.saturating_add(1);
}
