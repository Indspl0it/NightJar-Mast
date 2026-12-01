//! Frame format: a 4-byte big-endian length, then one encoded `Frame`, at most 1 MiB.

use nj_ipc::limits::MAX_FRAME_BYTES;
use nj_ipc::{FrameDecoder, FrameError, decode_body, encode_frame};
use nj_proto::v1::{Frame, Heartbeat, frame};
use proptest::prelude::*;

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn heartbeat(seq: u64) -> Frame {
    Frame {
        body: Some(frame::Body::Heartbeat(Heartbeat {
            seq,
            sent_elapsed_ns: 7,
        })),
    }
}

/// Feeds `bytes` in pieces of `step` bytes and collects the decoded frames.
fn decode_all(bytes: &[u8], step: usize) -> Result<Vec<Frame>, FrameError> {
    let mut decoder = FrameDecoder::new();
    let mut frames = Vec::new();
    for piece in bytes.chunks(step.max(1)) {
        let mut input = piece;
        while let Some(body) = decoder.next_body(&mut input)? {
            frames.push(decode_body(&body)?);
        }
    }
    Ok(frames)
}

#[test]
fn length_prefix_is_four_bytes_big_endian() -> TestResult {
    let frame = heartbeat(1);
    let bytes = encode_frame(&frame)?;
    let body_len = bytes.len().checked_sub(4).ok_or("frame too short")?;
    let prefix: [u8; 4] = bytes.get(..4).ok_or("no prefix")?.try_into()?;
    assert_eq!(usize::try_from(u32::from_be_bytes(prefix))?, body_len);
    assert_eq!(decode_all(&bytes, bytes.len())?, vec![frame]);
    Ok(())
}

#[test]
fn frames_survive_any_split_of_the_stream() -> TestResult {
    let mut stream = Vec::new();
    for seq in 1..=5 {
        stream.extend_from_slice(&encode_frame(&heartbeat(seq))?);
    }
    for step in [1, 2, 3, 4, 5, 7, 64] {
        let frames = decode_all(&stream, step)?;
        let seqs: Vec<u64> = frames
            .iter()
            .filter_map(|f| match &f.body {
                Some(frame::Body::Heartbeat(h)) => Some(h.seq),
                _ => None,
            })
            .collect();
        assert_eq!(seqs, vec![1, 2, 3, 4, 5], "step {step}");
    }
    Ok(())
}

#[test]
fn zero_length_frame_is_a_frame_without_body() -> TestResult {
    let frames = decode_all(&[0, 0, 0, 0], 4)?;
    assert_eq!(frames, vec![Frame { body: None }]);
    Ok(())
}

#[test]
fn a_frame_of_exactly_one_mib_is_accepted() -> TestResult {
    let len = u32::try_from(MAX_FRAME_BYTES)?;
    let mut decoder = FrameDecoder::new();
    let prefix = len.to_be_bytes();
    let mut input = prefix.as_slice();
    assert_eq!(decoder.next_body(&mut input)?, None);
    assert!(decoder.is_mid_frame());
    // Unknown field 100, wire type 2 (bytes), filled up to the frame limit.
    let mut body = vec![0xA2, 0x06];
    // Two tag bytes and a three-byte length come before the payload.
    let payload_len = MAX_FRAME_BYTES.checked_sub(5).ok_or("limit too small")?;
    let mut varint = Vec::new();
    prost::encoding::encode_varint(u64::try_from(payload_len)?, &mut varint);
    assert_eq!(varint.len(), 3);
    body.extend_from_slice(&varint);
    body.resize(MAX_FRAME_BYTES, 0);
    let mut input = body.as_slice();
    let decoded = decoder.next_body(&mut input)?.ok_or("frame not complete")?;
    assert_eq!(decoded.len(), MAX_FRAME_BYTES);
    assert_eq!(decode_body(&decoded)?, Frame { body: None });
    Ok(())
}

#[test]
fn a_length_above_one_mib_fails_before_any_body_byte() {
    let too_large = MAX_FRAME_BYTES
        .checked_add(1)
        .and_then(|len| u32::try_from(len).ok())
        .unwrap_or(u32::MAX);
    let mut decoder = FrameDecoder::new();
    let prefix = too_large.to_be_bytes();
    let mut input = prefix.as_slice();
    let first = decoder.next_body(&mut input);
    assert!(matches!(first, Err(FrameError::TooLarge { .. })));
    // The stream position is lost, so every later call fails too.
    let mut more: &[u8] = &[0, 0, 0, 0];
    assert!(decoder.next_body(&mut more).is_err());
}

#[test]
fn the_largest_length_prefix_fails_without_allocating() {
    let mut decoder = FrameDecoder::new();
    let mut input: &[u8] = &[0xFF, 0xFF, 0xFF, 0xFF];
    assert!(matches!(
        decoder.next_body(&mut input),
        Err(FrameError::TooLarge { len, .. }) if len == u32::MAX as usize
    ));
}

#[test]
fn encode_refuses_a_frame_above_one_mib() {
    let frame = Frame {
        body: Some(frame::Body::Goodbye(nj_proto::v1::Goodbye {
            reason: "x".repeat(MAX_FRAME_BYTES),
        })),
    };
    assert!(matches!(
        encode_frame(&frame),
        Err(FrameError::TooLarge { .. })
    ));
}

#[test]
fn a_bad_body_is_malformed_not_a_panic() {
    let cases: [&[u8]; 3] = [&[0x0A, 0xFF, 0x01], &[0x0F], &[0x08, 0xFF, 0xFF, 0xFF]];
    for case in cases {
        assert_eq!(
            decode_body(case),
            Err(FrameError::Malformed),
            "case {case:?}"
        );
    }
}

proptest! {
    #[test]
    fn random_bytes_never_panic(bytes in proptest::collection::vec(any::<u8>(), 0..512),
                                step in 1_usize..64) {
        let mut decoder = FrameDecoder::new();
        for piece in bytes.chunks(step) {
            let mut input = piece;
            while let Ok(Some(body)) = decoder.next_body(&mut input) {
                prop_assert!(body.len() <= MAX_FRAME_BYTES);
                let _ = decode_body(&body);
            }
        }
    }

    #[test]
    fn encoded_frames_round_trip(seq in any::<u64>(), step in 1_usize..32) {
        let frame = heartbeat(seq);
        let bytes = encode_frame(&frame).map_err(|e| TestCaseError::fail(e.to_string()))?;
        let frames = decode_all(&bytes, step).map_err(|e| TestCaseError::fail(e.to_string()))?;
        prop_assert_eq!(frames, vec![frame]);
    }
}
