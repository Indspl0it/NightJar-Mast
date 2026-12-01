//! Golden check on a scrubbed subset of capture A from the reference phone.
//!
//! The subset keeps every plain and multi-SIM log packet of the five codes the
//! count check names, and the first three packets of every other code. Every
//! payload is removed, the length fields are rewritten to match, and the clock
//! timestamps are rebased, so no radio content and no wall time remain.
//!
//! Files in `tests/golden/`:
//!
//! * `capture_a_subset.qmdl`: the frames, HDLC framed like a `diag_mdlog` file.
//! * `capture_a_subset.qmdl_stats.txt`: what the reference `qmdl_stats.py`
//!   tool prints for that file. The tool reads plain `0x10` packets only: it
//!   looks for the inner packet of a multi-SIM wrapper at offset 4, where no
//!   frame of the reference phone has one.
//! * `capture_a_subset.wrapped_counts.txt`: the counts of multi-SIM packets with
//!   the inner packet at offset 8, the layout of the reference phone.
//! * `capture_a_subset.frames.tsv`: per frame, the kind, subscription ID, log
//!   code, timestamp and payload length that the generator wrote. Its first
//!   line, which starts with `#`, explains the two timestamps above 2^63.

use std::collections::BTreeMap;

use nj_core::{Decoder, Frame, Record};
use nj_logpkt::{LogPacketDecoder, Parsed, Wrapper, parse_frame};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const CAPTURE: &[u8] = include_bytes!("golden/capture_a_subset.qmdl");
const QMDL_STATS: &str = include_str!("golden/capture_a_subset.qmdl_stats.txt");
const WRAPPED_COUNTS: &str = include_str!("golden/capture_a_subset.wrapped_counts.txt");
const FRAMES: &str = include_str!("golden/capture_a_subset.frames.tsv");

/// Splits a capture into frames exactly as `qmdl_stats.py` does: undo the
/// `0x7D` escapes, end a frame at each `0x7E`, drop its last two (CRC) bytes.
fn tool_frames(data: &[u8]) -> Vec<Vec<u8>> {
    let mut frames = Vec::new();
    let mut current = Vec::new();
    let mut escaped = false;
    for &byte in data {
        if escaped {
            current.push(byte ^ 0x20);
            escaped = false;
        } else if byte == 0x7D {
            escaped = true;
        } else if byte == 0x7E {
            let keep = current.len().saturating_sub(2);
            current.truncate(keep);
            frames.push(std::mem::take(&mut current));
        } else {
            current.push(byte);
        }
    }
    frames
}

fn parse_code(text: &str) -> Result<u16, String> {
    let digits = text
        .strip_prefix("0x")
        .ok_or_else(|| format!("not a hex code: {text}"))?;
    u16::from_str_radix(digits, 16).map_err(|error| format!("{text}: {error}"))
}

/// Reads the `0x1544 n=  2148 ...` lines of the tool output.
fn tool_counts(text: &str) -> Result<BTreeMap<u16, u64>, String> {
    let mut counts = BTreeMap::new();
    for line in text.lines().filter(|line| line.starts_with("0x")) {
        let mut words = line.split_whitespace();
        let code = parse_code(words.next().unwrap_or_default())?;
        let count = words
            .find_map(|word| word.strip_prefix("n="))
            .map(|rest| {
                if rest.is_empty() {
                    words.next().unwrap_or_default()
                } else {
                    rest
                }
            })
            .ok_or_else(|| format!("no count in: {line}"))?;
        let count: u64 = count.parse().map_err(|error| format!("{line}: {error}"))?;
        counts.insert(code, count);
    }
    Ok(counts)
}

fn tool_frame_total(text: &str) -> Result<usize, String> {
    let line = text.lines().next().unwrap_or_default();
    let mut words = line.split_whitespace();
    match (words.next(), words.next()) {
        (Some("frames"), Some(total)) => total.parse().map_err(|error| format!("{error}")),
        _ => Err(format!("unexpected first line: {line}")),
    }
}

fn listed_counts(text: &str) -> Result<BTreeMap<u16, u64>, String> {
    let mut counts = BTreeMap::new();
    for line in text.lines().filter(|line| !line.is_empty()) {
        let mut words = line.split_whitespace();
        let code = parse_code(words.next().unwrap_or_default())?;
        let count = words
            .next()
            .ok_or_else(|| format!("no count in: {line}"))?
            .parse()
            .map_err(|error| format!("{line}: {error}"))?;
        counts.insert(code, count);
    }
    Ok(counts)
}

fn decoder_counts(counts: &nj_logpkt::CodeCounts) -> BTreeMap<u16, u64> {
    counts.iter().collect()
}

#[test]
fn plain_packet_counts_equal_the_reference_tool() -> TestResult {
    let frames = tool_frames(CAPTURE);
    assert_eq!(frames.len(), tool_frame_total(QMDL_STATS)?);

    let mut decoder = LogPacketDecoder::new();
    let mut records = Vec::new();
    for (index, bytes) in frames.iter().enumerate() {
        let frame = Frame::from_bytes(bytes, 0)?;
        decoder
            .decode(&frame, &mut records)
            .map_err(|error| format!("frame {index}: {error}"))?;
    }
    let stats = decoder.stats();

    // Plain packets: the same codes and counts as the reference tool.
    assert_eq!(decoder_counts(&stats.plain_codes), tool_counts(QMDL_STATS)?);
    // Multi-SIM packets: the counts with the inner packet at offset 8.
    assert_eq!(
        decoder_counts(&stats.wrapped_codes),
        listed_counts(WRAPPED_COUNTS)?
    );

    // The five codes the count check names.
    assert_eq!(stats.plain_codes.get(0x1544), 2148);
    assert_eq!(stats.plain_codes.get(0x7001), 271);
    assert_eq!(stats.plain_codes.get(0x1D15), 12);
    assert_eq!(stats.wrapped_codes.get(0x184E), 58);
    // Capture A has no 0xB192 packet. The tool counts none either.
    assert_eq!(stats.wrapped_codes.get(0xB192), 0);
    assert_eq!(stats.plain_codes.get(0xB192), 0);

    // Only the kept codes become records; the others are skipped and counted.
    // 2148 + 271 + 12 + 58 records.
    assert_eq!(records.len(), 2489);
    assert_eq!(stats.records, 2489);
    assert_eq!(stats.malformed, 0);
    assert_eq!(stats.codes_over_limit(), 0);
    assert_eq!(
        stats.packets,
        stats.records.saturating_add(stats.skipped_codes)
    );
    assert!(
        records
            .iter()
            .all(|record| matches!(record, Record::LogPacket(_)))
    );
    Ok(())
}

#[test]
fn every_frame_matches_the_generator_listing() -> TestResult {
    let frames = tool_frames(CAPTURE);
    // Lines that start with "#" explain the listing. The first other line is
    // the column header.
    let rows: Vec<&str> = FRAMES
        .lines()
        .filter(|row| !row.starts_with('#'))
        .skip(1)
        .filter(|row| !row.is_empty())
        .collect();
    assert_eq!(rows.len(), frames.len());
    for (index, (bytes, row)) in frames.iter().zip(rows).enumerate() {
        let columns: Vec<&str> = row.split('\t').collect();
        let [kind, sub, code, timestamp, payload_len] = columns.as_slice() else {
            return Err(format!("row {index} has {} columns", columns.len()).into());
        };
        match parse_frame(bytes).map_err(|error| format!("frame {index}: {error}"))? {
            Parsed::Packet(packet) => {
                let expected_wrapper = match *kind {
                    "plain" => Wrapper::Plain,
                    "wrapped" => Wrapper::MultiSim,
                    other => return Err(format!("row {index}: packet, listed as {other}").into()),
                };
                assert_eq!(packet.wrapper, expected_wrapper, "row {index}");
                let expected_sub = match *sub {
                    "-" => None,
                    value => Some(value.parse::<u32>()?),
                };
                assert_eq!(packet.sub_id, expected_sub, "row {index}");
                assert_eq!(packet.log_code, parse_code(code)?, "row {index}");
                assert_eq!(packet.timestamp, timestamp.parse::<u64>()?, "row {index}");
                assert_eq!(
                    packet.payload.len(),
                    payload_len.parse::<usize>()?,
                    "row {index}"
                );
            }
            Parsed::WrappedOther { sub_id, inner_cmd } => {
                assert_eq!(*kind, "other", "row {index}");
                assert_eq!(sub_id, sub.parse::<u32>()?, "row {index}");
                let listed = u8::from_str_radix(code.trim_start_matches("0x"), 16)?;
                assert_eq!(inner_cmd, listed, "row {index}");
            }
            Parsed::NotLogPacket => {
                return Err(format!("row {index}: frame is not a log packet").into());
            }
        }
    }
    Ok(())
}

#[test]
fn reference_tool_finds_no_wrapped_packet_where_the_phone_puts_none() {
    // The tool's multi-SIM rule reads byte 4 as the inner command. On the
    // reference phone byte 4 is the low byte of the subscription ID (0, 1, 2).
    let frames = tool_frames(CAPTURE);
    let tool_form = frames
        .iter()
        .filter(|frame| frame.first() == Some(&0x98) && frame.get(4) == Some(&0x10))
        .count();
    assert_eq!(tool_form, 0);
}
