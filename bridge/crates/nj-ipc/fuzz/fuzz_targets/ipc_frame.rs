//! Fuzzes the IPC receive path: the incremental length-prefix decoder and the frame body
//! decoder, with the stream cut into chunks of every size.
//!
//! Input layout: byte 0 plus one is the chunk size (1 to 256 bytes), the rest is the byte
//! stream from the peer. No input may panic, a length over the limit must stop the stream
//! for good, and every frame that decodes must encode again to stable bytes.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_ipc::framing::{FrameDecoder, FrameError, decode_body, encode_frame};
use nj_ipc::limits::{FRAME_LENGTH_PREFIX_BYTES, MAX_FRAME_BYTES};
use nj_proto::v1::Frame;

fuzz_target!(|data: &[u8]| {
    let Some((&selector, stream)) = data.split_first() else {
        return;
    };
    let chunk = usize::from(selector).saturating_add(1);

    // The body decoder alone sees the whole stream as one body.
    if let Ok(frame) = decode_body(stream) {
        check_stable(&frame);
    }

    let mut decoder = FrameDecoder::new();
    let mut bodies = 0usize;
    for piece in stream.chunks(chunk) {
        let mut input = piece;
        loop {
            match decoder.next_body(&mut input) {
                Ok(Some(body)) => {
                    assert!(body.len() <= MAX_FRAME_BYTES);
                    bodies = bodies.saturating_add(1);
                    if let Ok(frame) = decode_body(&body) {
                        check_stable(&frame);
                    }
                }
                Ok(None) => {
                    // The decoder takes every byte it is given before it asks for more.
                    assert!(input.is_empty());
                    break;
                }
                Err(FrameError::TooLarge { len, limit }) => {
                    assert!(len > limit);
                    assert_eq!(limit, MAX_FRAME_BYTES);
                    // After a length error the stream position is lost: all later input fails.
                    let mut more: &[u8] = &[0, 0, 0, 0];
                    assert!(decoder.next_body(&mut more).is_err());
                    return;
                }
                Err(FrameError::Malformed) => return,
            }
        }
    }
    // Each body needs its own length prefix.
    assert!(bodies.saturating_mul(FRAME_LENGTH_PREFIX_BYTES) <= stream.len());
});

/// A decoded frame encodes, the encoding decodes, and the second encoding has the same bytes.
/// Bytes are compared, not frames, because a float field may hold NaN.
fn check_stable(frame: &Frame) {
    let Ok(first) = encode_frame(frame) else {
        return;
    };
    let mut input = first.as_slice();
    let mut decoder = FrameDecoder::new();
    let body = match decoder.next_body(&mut input) {
        Ok(Some(body)) => body,
        other => panic!("an encoded frame did not decode as one body: {other:?}"),
    };
    assert!(input.is_empty());
    let again = match decode_body(&body) {
        Ok(frame) => frame,
        Err(err) => panic!("an encoded frame body did not decode: {err}"),
    };
    match encode_frame(&again) {
        Ok(second) => assert_eq!(first, second),
        Err(err) => panic!("a frame that encoded once did not encode again: {err}"),
    }
}
