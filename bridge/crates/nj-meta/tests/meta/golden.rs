//! Golden frames from two device captures: every header field matches the reference model, the
//! log codes are the NR encrypted log codes, and the gap records match.
//!
//! The frames keep their 32-byte headers exactly. Their ciphertext was replaced with synthetic
//! bytes of the same length before the files were written, so they hold no device data beyond
//! the plaintext headers.

use nj_core::Record;
use nj_meta::MetaDecoder;

use crate::support::{TestResult, line, unhex};

const CAPTURE_ONE_FRAMES: &str = include_str!("golden/capture_one.frames.txt");
const CAPTURE_ONE_EXPECTED: &str = include_str!("golden/capture_one.expected.txt");
const CAPTURE_TWO_FRAMES: &str = include_str!("golden/capture_two.frames.txt");
const CAPTURE_TWO_EXPECTED: &str = include_str!("golden/capture_two.expected.txt");

/// Lines without line ends (the files can come out with CRLF on Windows) and without empty lines.
fn lines(text: &str) -> impl Iterator<Item = &str> {
    text.lines().map(str::trim_end).filter(|l| !l.is_empty())
}

fn decode_all(frames: &str) -> Result<Vec<Record>, Box<dyn std::error::Error>> {
    let mut decoder = MetaDecoder::new(false);
    let mut records = Vec::new();
    for (index, hex) in lines(frames).enumerate() {
        let bytes = unhex(hex).ok_or(format!("frame {index} is not hexadecimal"))?;
        decoder.decode_bytes(&bytes, 0, &mut records)?;
    }
    let stats = decoder.stats();
    assert_eq!(stats.truncated, 0);
    assert_eq!(stats.malformed, 0);
    assert_eq!(stats.unknown_header, 0);
    assert_eq!(stats.trailing_bytes, 0);
    Ok(records)
}

fn check_capture(frames: &str, expected: &str) -> TestResult {
    let records = decode_all(frames)?;
    let actual: Vec<String> = records.iter().filter_map(line).collect();
    let expected: Vec<&str> = lines(expected).collect();
    assert_eq!(actual.len(), expected.len());
    for (index, (got, want)) in actual.iter().zip(&expected).enumerate() {
        assert_eq!(got, want, "record {index}");
    }

    let codes: Vec<u16> = records
        .iter()
        .filter_map(|r| match r {
            Record::Meta(meta) => Some(meta.log_code),
            _ => None,
        })
        .collect();
    assert!(!codes.is_empty());
    for code in &codes {
        assert!((0xB800..=0xB9FF).contains(code), "log code {code:#06x}");
    }
    assert!(codes.contains(&0xB821));

    // Metadata only by default: no record keeps ciphertext.
    for record in &records {
        if let Record::Meta(meta) = record {
            assert!(meta.ciphertext.is_none());
        }
    }
    Ok(())
}

#[test]
fn capture_one_matches_the_reference_model() -> TestResult {
    check_capture(CAPTURE_ONE_FRAMES, CAPTURE_ONE_EXPECTED)
}

#[test]
fn capture_two_matches_the_reference_model() -> TestResult {
    check_capture(CAPTURE_TWO_FRAMES, CAPTURE_TWO_EXPECTED)
}

#[test]
fn golden_frames_keep_their_header_bytes_and_length() -> TestResult {
    for frames in [CAPTURE_ONE_FRAMES, CAPTURE_TWO_FRAMES] {
        let mut decoder = MetaDecoder::new(true);
        for hex in lines(frames) {
            let bytes = unhex(hex).ok_or("bad hexadecimal")?;
            let mut records = Vec::new();
            decoder.decode_bytes(&bytes, 0, &mut records)?;
            let meta = records
                .iter()
                .find_map(|r| match r {
                    Record::Meta(meta) => Some(meta),
                    _ => None,
                })
                .ok_or("no meta record")?;
            assert_eq!(bytes.get(..32), Some(meta.header.as_slice()));
            let ciphertext = meta
                .ciphertext
                .as_ref()
                .ok_or("research mode kept no ciphertext")?;
            assert_eq!(bytes.get(32..), Some(ciphertext.as_slice()));
            assert_eq!(usize::from(meta.len), bytes.len().saturating_sub(20));
        }
    }
    Ok(())
}
