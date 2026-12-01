//! Offline decode of a capture file: the same deframer and log packet decoder as the live path.

use nj_core::{BridgeError, Decoder, Normalize, NormalizeContext, Record};
use nj_hdlc::capture::{
    CaptureError, MAX_CAPTURE_BYTES, decode_capture, looks_like_packet_capture,
};
use nj_hdlc::encode;
use nj_logpkt::LogPacketDecoder;

type TestResult = Result<(), Box<dyn std::error::Error>>;

/// A plain log packet: 0x10, a zero byte, two equal lengths, the code, the time stamp, payload.
fn log_packet(code: u16, timestamp: u64, payload: &[u8]) -> Vec<u8> {
    let item = u16::try_from(payload.len().saturating_add(12)).unwrap_or(u16::MAX);
    let mut frame = vec![0x10, 0];
    frame.extend_from_slice(&item.to_le_bytes());
    frame.extend_from_slice(&item.to_le_bytes());
    frame.extend_from_slice(&code.to_le_bytes());
    frame.extend_from_slice(&timestamp.to_le_bytes());
    frame.extend_from_slice(payload);
    frame
}

/// Gives the log code of each log packet record, so a test can count and read events.
struct CodeNormalizer;

impl Normalize<u16> for CodeNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        _ctx: &NormalizeContext<'_>,
        out: &mut Vec<u16>,
    ) -> Result<usize, BridgeError> {
        match record {
            Record::LogPacket(packet) => {
                out.push(packet.log_code);
                Ok(1)
            }
            _ => Ok(0),
        }
    }
}

fn run(
    input: &[u8],
    max_events: u64,
) -> Result<(nj_hdlc::capture::CaptureStats, Vec<u16>), CaptureError> {
    let mut decoders: Vec<Box<dyn Decoder>> = vec![Box::new(LogPacketDecoder::new())];
    let mut normalizers: Vec<Box<dyn Normalize<u16>>> = vec![Box::new(CodeNormalizer)];
    let mut codes = Vec::new();
    let stats = decode_capture(
        input,
        &mut decoders,
        &mut normalizers,
        52.083,
        max_events,
        |code| {
            codes.push(code);
            true
        },
    )?;
    Ok((stats, codes))
}

#[test]
fn a_capture_of_two_packets_gives_two_events_in_order() -> TestResult {
    let mut file = encode(&log_packet(0x1544, 100, &[1, 2, 3]));
    file.extend(encode(&log_packet(0x1544, 200, &[4])));
    let (stats, codes) = run(&file, 100)?;
    assert_eq!(stats.frames, 2);
    assert_eq!(stats.dropped_frames, 0);
    assert_eq!(stats.records, 2);
    assert_eq!(stats.events, 2);
    assert!(!stats.truncated);
    assert_eq!(codes, vec![0x1544, 0x1544]);
    Ok(())
}

#[test]
fn a_frame_with_a_bad_checksum_is_dropped_and_counted() -> TestResult {
    let mut bad = encode(&log_packet(0x1544, 100, &[1]));
    // Flip a payload byte: the CRC no longer matches.
    if let Some(byte) = bad.get_mut(6) {
        *byte ^= 0x01;
    }
    let mut file = bad;
    file.extend(encode(&log_packet(0x1544, 200, &[2])));
    let (stats, codes) = run(&file, 100)?;
    assert_eq!(stats.frames, 1);
    assert_eq!(stats.dropped_frames, 1);
    assert_eq!(codes.len(), 1);
    Ok(())
}

#[test]
fn the_event_limit_stops_the_run_and_says_so() -> TestResult {
    let mut file = Vec::new();
    for stamp in 1..=5_u64 {
        file.extend(encode(&log_packet(0x1544, stamp, &[0])));
    }
    let (stats, codes) = run(&file, 2)?;
    assert_eq!(codes.len(), 2);
    assert_eq!(stats.events, 2);
    assert!(stats.truncated);
    Ok(())
}

#[test]
fn garbage_and_empty_input_give_no_events_and_no_panic() -> TestResult {
    let (stats, codes) = run(&[], 10)?;
    assert_eq!((stats.events, codes.len()), (0, 0));
    let (stats, codes) = run(&[0x7E, 0x7E, 0x7D, 0x7E, 0xFF, 0x00, 0x7E], 10)?;
    assert!(codes.is_empty());
    assert_eq!(stats.events, 0);
    Ok(())
}

#[test]
fn an_input_over_the_limit_is_refused() {
    let big = vec![0_u8; MAX_CAPTURE_BYTES.saturating_add(1)];
    assert_eq!(run(&big, 1).err(), Some(CaptureError::TooLarge));
}

#[test]
fn a_bad_tick_length_is_refused() {
    let mut decoders: Vec<Box<dyn Decoder>> = Vec::new();
    let mut normalizers: Vec<Box<dyn Normalize<u16>>> = Vec::new();
    let result = decode_capture(&[], &mut decoders, &mut normalizers, 0.0, 1, |_| true);
    assert_eq!(result.err(), Some(CaptureError::BadClock));
}

#[test]
fn packet_capture_magics_are_recognised() {
    assert!(looks_like_packet_capture(&[0xD4, 0xC3, 0xB2, 0xA1, 0, 0]));
    assert!(looks_like_packet_capture(&[0x0A, 0x0D, 0x0D, 0x0A]));
    assert!(!looks_like_packet_capture(&[0x7E, 0x7E, 0x10, 0x00]));
    assert!(!looks_like_packet_capture(&[0xD4, 0xC3]));
}
