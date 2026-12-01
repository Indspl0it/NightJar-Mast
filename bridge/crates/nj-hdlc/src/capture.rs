//! Offline decode of a modem log capture (a QMDL file).
//!
//! A QMDL file is the DIAG byte stream that the modem log tool writes: HDLC frames, each with
//! a CRC-16/X.25. [`decode_capture`] runs the same chain as the live DIAG path on such a file:
//! the [`Deframer`] cuts the stream into frames, the given decoders turn each frame into
//! records, and the given normalizers turn each record into events. The caller passes the
//! decoders and normalizers that the live path uses, so no decoder is written twice.
//!
//! There is no receive clock in a file. The modem time stamp of each record stands in for it:
//! each stamp goes into the clock fit as its own receive time, so the fit is the nominal tick
//! length and an event time is the modem time. A stamp that goes back (reorder or a modem
//! restart in the file) is handled by the fit like on the live path.
//!
//! The input is untrusted: no input can cause a panic, the work is bounded by the input size,
//! and the caller can stop the run with `max_events` or by returning `false` from the sink.

use nj_core::{ClockFit, Decoder, Frame, Normalize, NormalizeContext, Record};

use crate::Deframer;

/// The largest capture that [`decode_capture`] accepts, in bytes.
pub const MAX_CAPTURE_BYTES: usize = 64 * 1024 * 1024;

/// How many input bytes go into the deframer at one time.
const PUSH_BYTES: usize = 64 * 1024;

/// What a [`decode_capture`] run counted.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct CaptureStats {
    /// HDLC frames with a valid CRC.
    pub frames: u64,
    /// HDLC frames that were dropped (bad CRC, too short, too long, bad escape).
    pub dropped_frames: u64,
    /// Records that the decoders produced.
    pub records: u64,
    /// Events that the normalizers produced and the sink took.
    pub events: u64,
    /// Frames that a decoder or normalizer refused as malformed.
    pub input_errors: u64,
    /// True when the run stopped before the end of the input: the event limit was reached or the
    /// sink returned `false`.
    pub truncated: bool,
}

/// Why a capture was not decoded at all.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CaptureError {
    /// The input is longer than [`MAX_CAPTURE_BYTES`].
    TooLarge,
    /// The clock fit refused the nominal tick length.
    BadClock,
}

impl core::fmt::Display for CaptureError {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        match self {
            Self::TooLarge => f.write_str("the capture is too large"),
            Self::BadClock => f.write_str("the modem tick length is not valid"),
        }
    }
}

impl std::error::Error for CaptureError {}

/// Decodes the QMDL bytes in `input`.
///
/// - `decoders` get every frame, in order. A decoder that fails on a frame only drops that frame.
/// - `normalizers` get every record. Each event goes to `sink`. A sink that returns `false` stops
///   the run: the stats then say `truncated`.
/// - `nominal_ns_per_tick` is the length of one modem tick in nanoseconds.
/// - `max_events` stops the run after that many events.
///
/// # Errors
/// [`CaptureError::TooLarge`] for an input over [`MAX_CAPTURE_BYTES`]; [`CaptureError::BadClock`]
/// for a tick length that is not a positive finite number.
pub fn decode_capture<E>(
    input: &[u8],
    decoders: &mut [Box<dyn Decoder>],
    normalizers: &mut [Box<dyn Normalize<E>>],
    nominal_ns_per_tick: f64,
    max_events: u64,
    mut sink: impl FnMut(E) -> bool,
) -> Result<CaptureStats, CaptureError> {
    if input.len() > MAX_CAPTURE_BYTES {
        return Err(CaptureError::TooLarge);
    }
    let mut clock = ClockFit::new(nominal_ns_per_tick).map_err(|_| CaptureError::BadClock)?;
    let mut deframer = Deframer::new();
    let mut stats = CaptureStats::default();
    let mut payloads: Vec<Vec<u8>> = Vec::new();
    let mut records: Vec<Record> = Vec::new();
    let mut events: Vec<E> = Vec::new();

    'run: for piece in input.chunks(PUSH_BYTES) {
        payloads.clear();
        deframer.push(piece, &mut payloads);
        for payload in &payloads {
            let Ok(frame) = Frame::from_bytes(payload, 0) else {
                stats.input_errors = stats.input_errors.saturating_add(1);
                continue;
            };
            records.clear();
            for decoder in decoders.iter_mut() {
                if let Err(err) = decoder.decode(&frame, &mut records)
                    && err.is_input_error()
                {
                    stats.input_errors = stats.input_errors.saturating_add(1);
                }
            }
            for record in &records {
                stats.records = stats.records.saturating_add(1);
                add_stamp(&mut clock, record, nominal_ns_per_tick);
                let ctx = NormalizeContext::new(&clock);
                events.clear();
                for normalizer in normalizers.iter_mut() {
                    if let Err(err) = normalizer.normalize(record, &ctx, &mut events)
                        && err.is_input_error()
                    {
                        stats.input_errors = stats.input_errors.saturating_add(1);
                    }
                }
                for event in events.drain(..) {
                    if stats.events >= max_events || !sink(event) {
                        stats.truncated = true;
                        break 'run;
                    }
                    stats.events = stats.events.saturating_add(1);
                }
            }
        }
    }
    let deframed = deframer.stats();
    stats.frames = deframed.frames;
    stats.dropped_frames = deframed.dropped();
    Ok(stats)
}

/// Puts the modem stamp of `record` into the clock fit as its own receive time.
fn add_stamp(clock: &mut ClockFit, record: &Record, nominal_ns_per_tick: f64) {
    let Some(ticks) = record.time().modem_ts else {
        return;
    };
    let ns = ticks as f64 * nominal_ns_per_tick;
    // A stamp too large for i64 nanoseconds is left out of the fit.
    if !ns.is_finite() || ns >= i64::MAX as f64 {
        return;
    }
    let _ = clock.add_pair(ticks, ns as i64);
}

/// True when `bytes` start like a PCAP or PCAPNG file. Such a capture holds packets, not DIAG
/// frames, and [`decode_capture`] does not read it.
#[must_use]
pub fn looks_like_packet_capture(bytes: &[u8]) -> bool {
    const MAGICS: [[u8; 4]; 5] = [
        [0xD4, 0xC3, 0xB2, 0xA1],
        [0xA1, 0xB2, 0xC3, 0xD4],
        [0x4D, 0x3C, 0xB2, 0xA1],
        [0xA1, 0xB2, 0x3C, 0x4D],
        [0x0A, 0x0D, 0x0D, 0x0A],
    ];
    bytes
        .get(..4)
        .is_some_and(|head| MAGICS.iter().any(|magic| magic.as_slice() == head))
}
