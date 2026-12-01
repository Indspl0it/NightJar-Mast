//! Fuzzes the HDLC encoder against the deframer.
//!
//! Input layout: byte 0 picks where the payload is cut in two; the rest is the payload. Each
//! part is encoded as one frame into one stream (the mask file form). Decoding the stream
//! must give back both parts, byte for byte, with no CRC error and no pending byte.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_hdlc::{CRC_LEN, DEFAULT_MAX_FRAME_LEN, FLAG, decode_all, encode, encode_into};

fuzz_target!(|data: &[u8]| {
    let Some((&cut_sel, payload)) = data.split_first() else {
        return;
    };
    if payload.len() + CRC_LEN > DEFAULT_MAX_FRAME_LEN {
        return;
    }

    // One frame.
    let wire = encode(payload);
    assert_eq!(wire.last(), Some(&FLAG));
    // The flag byte appears only at the end: every other one is escaped.
    assert_eq!(wire.iter().filter(|&&b| b == FLAG).count(), 1);
    let (frames, stats, pending) = decode_all(&wire);
    assert_eq!(frames, vec![payload.to_vec()]);
    assert_eq!(stats.crc_errors, 0);
    assert_eq!(pending, 0);

    // Two frames in one stream.
    let cut = usize::from(cut_sel).min(payload.len());
    let (first, second) = payload.split_at(cut);
    let mut stream = Vec::new();
    encode_into(first, &mut stream);
    encode_into(second, &mut stream);
    let (frames, _, pending) = decode_all(&stream);
    assert_eq!(frames, vec![first.to_vec(), second.to_vec()]);
    assert_eq!(pending, 0);
});
