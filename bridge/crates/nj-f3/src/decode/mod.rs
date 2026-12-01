//! The F3 frame decoder and argument renderer.
//!
//! [`F3Decoder`] turns one HDLC-unescaped DIAG frame (CRC already checked by the HDLC codec)
//! into at most one [`F3Record`]:
//!
//! * `0x99` compact messages: the hash is looked up in the `<Content>` section of the database
//!   that the frame's selector names. The arguments are N values of W bytes.
//! * `0x9D` text messages (variant `0xE5`): the hash is looked up in the `<MtraceContent>`
//!   sections, in database list order. The arguments are N u32 values, and `%s` arguments are
//!   string-table hashes.
//! * `0x9D` clock records (variant `0x0D`) give no record. They pair the DIAG time with the
//!   19.2 MHz tick, so that `0x99` times can join the tick timeline.
//! * `0x9D` blobs (`0xE9`) and unknown variants give no record and are counted.
//!
//! Every record carries the hash, the raw arguments and the database SHA-256 (when it was
//! decoded), so it can be decoded again later. When F3 decoding is off (database mismatch or no
//! database), records still carry hash and arguments, without text.
//!
//! Times: every record's modem timestamp is in 19.2 MHz ticks ([`NS_PER_TICK`]). A `0x9D`
//! record has its own tick. A `0x99` record gets the tick of the newest clock record plus its
//! DIAG time offset from that record, or no modem timestamp before the first clock record (the
//! receive time then stands in). The bridge runtime fits these ticks to `CLOCK_BOOTTIME` and
//! gives each record its `ts_elapsed_ns` through [`nj_core::NormalizeContext`].
//!
//! Several decoders can share one database set: each decode thread has its own decoder, and the
//! set is held in an [`Arc`], so the database text is in memory once.

mod frame;
mod render;
mod stats;

pub use crate::decode::frame::{
    ArgList, CLOCK_RECORD_LEN, CMD_COMPACT, CMD_MTRACE, COMPACT_HEADER_LEN, CompactText, F3Frame,
    MAX_ARGS, MTRACE_COUNT_BASE, MTRACE_HEADER_LEN, MtraceText, NS_PER_TICK, TICKS_PER_DIAG_UNIT,
    VARIANT_BLOB, VARIANT_CLOCK, VARIANT_TEXT, diag_time_to_ticks, parse,
};
pub use crate::decode::render::{
    ArgMatch, MAX_FIELD_WIDTH, Rendered, StringArgs, StringSource, render,
};
pub use crate::decode::stats::{DecodeStats, TypeStats};

use std::borrow::Cow;
use std::sync::Arc;

use nj_core::{BridgeError, Decoder, F3Record, Frame, Record, RecordTime};

use crate::decode::stats::bump;
use crate::qdb::{QdbIndex, QdbRow, QdbSet, Section};

/// The largest backward step of the tick counter, in ticks, that counts as reordered frames
/// (1 s at 19.2 MHz). A larger step means that the modem restarted.
pub const RESTART_STEP_TICKS: u64 = 19_200_000;

/// Why F3 decoding is off. Records then carry the raw hash and arguments only.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RawReason {
    /// The modem build does not match the profile, so its database is not the one the profile
    /// names. The bridge reports a database mismatch.
    QdbMismatch,
    /// No source gave the main database with the SHA-256 that the profile names (a file with
    /// an unsupported format counts as not given).
    QdbUnavailable,
    /// The bridge could not read the modem build ID, so it cannot tell whether the database
    /// matches. This is not a database mismatch: the state is unknown.
    ModemBuildUnknown,
}

/// What the decoder does with a hash.
#[derive(Debug)]
enum Mode {
    /// Look the hash up and render the text.
    Decode(Arc<QdbSet>),
    /// Keep the hash and arguments only.
    Raw(RawReason),
}

/// The F3 decoder. See the module documentation.
#[derive(Debug)]
pub struct F3Decoder {
    mode: Mode,
    /// The newest clock record: (tick, DIAG time).
    clock_pair: Option<(u64, u64)>,
    /// The newest tick seen in a `0x9D` frame or clock record, for restart detection.
    last_tick: Option<u64>,
    /// The newest `0x99` DIAG time in ticks (or the DIAG time of the newest clock record), for
    /// restart detection in streams with `0x99` frames only.
    last_compact_ticks: Option<u128>,
    stats: DecodeStats,
    /// Tells if the message text is rendered now. The text only serves the research live log, so
    /// the bridge turns it on only while research streaming runs. Argument match counters count
    /// only rendered messages.
    text_gate: fn() -> bool,
}

/// The default text gate: the text is always rendered.
fn text_always() -> bool {
    true
}

impl F3Decoder {
    /// Makes a decoder that decodes with the databases of `set`, in set order (main database
    /// first). Refuses an empty set: use [`F3Decoder::raw_only`] when no database is available.
    pub fn new(set: Arc<QdbSet>) -> Result<Self, BridgeError> {
        if set.is_empty() {
            return Err(BridgeError::Unsupported {
                what: "F3 decoding with no message database",
            });
        }
        Ok(Self::with_mode(Mode::Decode(set)))
    }

    /// Makes a decoder with F3 decoding off. Records keep the raw hash and arguments, so they
    /// can be decoded again when the right database is available.
    pub fn raw_only(reason: RawReason) -> Self {
        Self::with_mode(Mode::Raw(reason))
    }

    fn with_mode(mode: Mode) -> Self {
        Self {
            mode,
            clock_pair: None,
            last_tick: None,
            last_compact_ticks: None,
            stats: DecodeStats::default(),
            text_gate: text_always,
        }
    }

    /// Sets the function that tells if the message text is rendered. It is read for each message
    /// that has a database row. When it gives false the record keeps its hash, arguments, file,
    /// line and level but no text.
    #[must_use]
    pub fn with_text_gate(mut self, gate: fn() -> bool) -> Self {
        self.text_gate = gate;
        self
    }

    /// Why decoding is off, or `None` when the decoder decodes.
    pub fn raw_reason(&self) -> Option<RawReason> {
        match self.mode {
            Mode::Decode(_) => None,
            Mode::Raw(reason) => Some(reason),
        }
    }

    /// True when decoding is off because the modem build does not match the profile.
    pub fn qdb_mismatch(&self) -> bool {
        self.raw_reason() == Some(RawReason::QdbMismatch)
    }

    /// The databases, or `None` when decoding is off.
    pub fn qdb_set(&self) -> Option<&QdbSet> {
        match &self.mode {
            Mode::Decode(set) => Some(set.as_ref()),
            Mode::Raw(_) => None,
        }
    }

    /// The counters since the decoder was made.
    pub fn stats(&self) -> &DecodeStats {
        &self.stats
    }

    /// Forgets the clock state: the clock record, the newest tick and the newest `0x99` DIAG
    /// time. Call it when the modem restarts or the log transport reconnects. Counters stay.
    pub fn reset(&mut self) {
        self.clock_pair = None;
        self.last_tick = None;
        self.last_compact_ticks = None;
    }

    /// Decodes one frame. Returns `Ok(None)` for a frame that gives no record: not `0x99` or
    /// `0x9D`, a clock record, a blob or an unknown `0x9D` variant.
    ///
    /// Returns an input error, and counts it, for a frame that is too short
    /// ([`BridgeError::Truncated`]), whose length does not match its argument count
    /// ([`BridgeError::Malformed`]) or whose `0x99` header bytes are unknown
    /// ([`BridgeError::Unsupported`]). The decoder state does not change for such a frame.
    pub fn decode_frame(
        &mut self,
        bytes: &[u8],
        received_ns: i64,
    ) -> Result<Option<F3Record>, BridgeError> {
        let parsed = match frame::parse(bytes) {
            Ok(Some(parsed)) => parsed,
            Ok(None) => return Ok(None),
            Err(error) => {
                match &error {
                    BridgeError::Truncated { .. } => bump(&mut self.stats.truncated),
                    BridgeError::Unsupported { .. } => bump(&mut self.stats.unknown_version),
                    _ => bump(&mut self.stats.malformed),
                }
                return Err(error);
            }
        };
        let record = match parsed {
            F3Frame::Blob => {
                bump(&mut self.stats.blobs);
                None
            }
            F3Frame::UnknownVariant(variant) => {
                self.stats.count_unknown_variant(variant);
                None
            }
            F3Frame::Clock { tick, diag_time } => {
                self.observe_tick(tick);
                self.clock_pair = Some((tick, diag_time));
                // A clock record pairs both clocks again, so its DIAG time is the new reference.
                self.last_compact_ticks = Some(diag_time_to_ticks(diag_time));
                bump(&mut self.stats.clock_records);
                None
            }
            F3Frame::Mtrace(text) => {
                self.observe_tick(text.tick);
                Some(self.mtrace_record(text, received_ns))
            }
            F3Frame::Compact(text) => {
                self.observe_compact_time(text.diag_time);
                let ticks = self.compact_ticks(text.diag_time);
                Some(self.compact_record(text, ticks, received_ns))
            }
        };
        Ok(record)
    }

    /// Notes a tick from a `0x9D` frame or clock record. A backward step of more than
    /// [`RESTART_STEP_TICKS`] is a modem restart: the clock record is dropped and the clock
    /// state starts again from this tick.
    fn observe_tick(&mut self, tick: u64) {
        match self.last_tick {
            Some(last) if tick < last && last.saturating_sub(tick) > RESTART_STEP_TICKS => {
                self.reset();
                self.last_tick = Some(tick);
                bump(&mut self.stats.restarts);
            }
            Some(last) if tick <= last => {}
            _ => self.last_tick = Some(tick),
        }
    }

    /// Notes the DIAG time of a `0x99` frame. A backward step of more than
    /// [`RESTART_STEP_TICKS`] against the newest `0x99` DIAG time is a modem restart, the same
    /// rule as for the tick, so a stream with `0x99` frames only also drops a stale clock record.
    fn observe_compact_time(&mut self, diag_time: u64) {
        let now = diag_time_to_ticks(diag_time);
        let step = u128::from(RESTART_STEP_TICKS);
        match self.last_compact_ticks {
            Some(last) if now < last && last.saturating_sub(now) > step => {
                self.reset();
                self.last_compact_ticks = Some(now);
                bump(&mut self.stats.restarts);
            }
            Some(last) if now <= last => {}
            _ => self.last_compact_ticks = Some(now),
        }
    }

    /// The tick of a `0x99` DIAG time, from the newest clock record. `None` before the first
    /// clock record, after a restart, and when the result is below zero or above `u64`.
    fn compact_ticks(&self, diag_time: u64) -> Option<u64> {
        let (pair_tick, pair_diag) = self.clock_pair?;
        let now = i128::try_from(diag_time_to_ticks(diag_time)).ok()?;
        let then = i128::try_from(diag_time_to_ticks(pair_diag)).ok()?;
        let ticks = i128::from(pair_tick).checked_add(now.checked_sub(then)?)?;
        u64::try_from(ticks).ok()
    }

    fn mtrace_record(&mut self, text: MtraceText, received_ns: i64) -> F3Record {
        let mut record = F3Record::new(RecordTime::modem(text.tick, received_ns));
        record.frame_type = CMD_MTRACE;
        record.ssid = Some(text.client);
        record.hash = text.hash;
        record.arg_width = 4;
        record.args = text.args.iter().map(|arg| u64::from(*arg)).collect();
        bump(&mut self.stats.mtrace.frames);
        let render_now = (self.text_gate)();
        match &self.mode {
            Mode::Raw(_) => bump(&mut self.stats.raw_only),
            Mode::Decode(set) => match mtrace_row(set, text.hash, &mut self.stats) {
                None => bump(&mut self.stats.mtrace.misses),
                Some((index, row)) => {
                    fill_mtrace(
                        &mut record,
                        index,
                        &row,
                        &text.args,
                        &mut self.stats.mtrace,
                        render_now,
                    );
                }
            },
        }
        record
    }

    fn compact_record(
        &mut self,
        text: CompactText,
        ticks: Option<u64>,
        received_ns: i64,
    ) -> F3Record {
        let time = match ticks {
            Some(ticks) => RecordTime::modem(ticks, received_ns),
            None => RecordTime::received(received_ns),
        };
        let mut record = F3Record::new(time);
        record.frame_type = CMD_COMPACT;
        record.hash = text.hash;
        record.arg_width = text.width;
        record.args = text.args.iter().map(|arg| u64::from(*arg)).collect();
        bump(&mut self.stats.compact.frames);
        let render_now = (self.text_gate)();
        match &self.mode {
            Mode::Raw(_) => bump(&mut self.stats.raw_only),
            Mode::Decode(set) => match set.by_selector(text.selector) {
                None => bump(&mut self.stats.unknown_selector),
                Some(index) => match index.lookup(Section::Content, text.hash) {
                    None => bump(&mut self.stats.compact.misses),
                    Some(row) => {
                        fill_compact(
                            &mut record,
                            index,
                            &row,
                            &text.args,
                            &mut self.stats.compact,
                            render_now,
                        );
                    }
                },
            },
        }
        record
    }
}

/// The frame separator of [`decode_untrusted`] input (the HDLC flag byte).
pub const UNTRUSTED_FRAME_SEPARATOR: u8 = 0x7E;

/// Decodes untrusted bytes with a loaded database set and returns the counters. It never
/// panics and is the entry point for fuzzing.
///
/// The input is cut into frames at each [`UNTRUSTED_FRAME_SEPARATOR`] byte, and the frames go
/// through one decoder in order, so one input drives the decoder state (clock records,
/// restarts) across several frames. Each frame gets a receive time 1 µs after the one before.
/// The whole input is also rendered as a format string, with its 4-byte little-endian groups as
/// arguments, once in the `0x99` pointer form and once with the string table of each database.
/// An empty set decodes with decoding off.
pub fn decode_untrusted(set: &Arc<QdbSet>, bytes: &[u8]) -> DecodeStats {
    let mut decoder = match F3Decoder::new(Arc::clone(set)) {
        Ok(decoder) => decoder,
        Err(_) => F3Decoder::raw_only(RawReason::QdbUnavailable),
    };
    let mut received_ns: i64 = 0;
    for frame in bytes.split(|byte| *byte == UNTRUSTED_FRAME_SEPARATOR) {
        let _ = decoder.decode_frame(frame, received_ns);
        received_ns = received_ns.saturating_add(1_000);
    }
    let (chunks, _) = bytes.as_chunks::<4>();
    let args: Vec<u32> = chunks
        .iter()
        .map(|chunk| u32::from_le_bytes(*chunk))
        .collect();
    let format = String::from_utf8_lossy(bytes);
    let _ = render(&format, &args, StringArgs::Pointer);
    for index in set.iter() {
        let _ = render(&format, &args, StringArgs::Table(index));
    }
    decoder.stats
}

impl Decoder for F3Decoder {
    fn name(&self) -> &'static str {
        "f3"
    }

    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        match self.decode_frame(frame.bytes(), frame.received_ns())? {
            Some(record) => {
                out.push(Record::F3(record));
                Ok(1)
            }
            None => Ok(0),
        }
    }
}

/// The `0x9D` row for a hash: the first database in set order (main database first) with an
/// Mtrace row for it. A hash with rows in more than one database is counted as ambiguous.
fn mtrace_row<'a>(
    set: &'a QdbSet,
    hash: u32,
    stats: &mut DecodeStats,
) -> Option<(&'a QdbIndex, QdbRow<'a>)> {
    let mut found = set
        .iter()
        .filter_map(|index| index.lookup(Section::Mtrace, hash).map(|row| (index, row)));
    let first = found.next()?;
    if found.next().is_some() {
        bump(&mut stats.mtrace_ambiguous);
    }
    Some(first)
}

/// `%s` arguments of `0x9D` frames are hashes in the string table of the same database.
impl StringSource for QdbIndex {
    fn string(&self, hash: u32) -> Option<Cow<'_, str>> {
        self.lookup(Section::QtraceStr, hash)
            .map(|row| String::from_utf8_lossy(row.text))
    }
}

/// Fills a `0x99` record from its `<Content>` row: `hash:ss_mask:ssid:line:file:format`.
fn fill_compact(
    record: &mut F3Record,
    index: &QdbIndex,
    row: &QdbRow<'_>,
    args: &[u32],
    stats: &mut TypeStats,
    render_text: bool,
) {
    record.format_id = Some(row.hash);
    record.qdb_sha256 = Some(*index.sha256());
    record.level = decimal_u32(row.ss_mask);
    record.ssid = decimal_u32(row.ssid).and_then(|ssid| u16::try_from(ssid).ok());
    record.line = row.line_number();
    if row.stripped() {
        record.stripped = true;
        bump(&mut stats.stripped);
        return;
    }
    record.file = Some(row.file_lossy().into_owned());
    if !render_text {
        stats.hits = stats.hits.saturating_add(1);
        return;
    }
    let rendered = render(&row.text_lossy(), args, StringArgs::Pointer);
    stats.count_hit(rendered.arg_match);
    record.text = Some(rendered.text);
}

/// Fills a `0x9D` record from its `<MtraceContent>` row:
/// `hash:line|filehash:level:client:file:tag:format`. The tag is not part of the text.
fn fill_mtrace(
    record: &mut F3Record,
    index: &QdbIndex,
    row: &QdbRow<'_>,
    args: &[u32],
    stats: &mut TypeStats,
    render_text: bool,
) {
    record.format_id = Some(row.hash);
    record.qdb_sha256 = Some(*index.sha256());
    record.line = row.line_number();
    record.level = decimal_u32(row.level);
    if row.stripped() {
        record.stripped = true;
        bump(&mut stats.stripped);
        return;
    }
    record.file = Some(row.file_lossy().into_owned());
    if !render_text {
        stats.hits = stats.hits.saturating_add(1);
        return;
    }
    let rendered = render(&row.text_lossy(), args, StringArgs::Table(index));
    stats.count_hit(rendered.arg_match);
    record.text = Some(rendered.text);
}

/// Parses a non-empty run of ASCII digits as a `u32`.
fn decimal_u32(digits: &[u8]) -> Option<u32> {
    if digits.is_empty() {
        return None;
    }
    let mut value: u32 = 0;
    for &byte in digits {
        if !byte.is_ascii_digit() {
            return None;
        }
        value = value
            .checked_mul(10)?
            .checked_add(u32::from(byte.wrapping_sub(b'0')))?;
    }
    Some(value)
}
