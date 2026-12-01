//! Fuzzes the 0x9E header parser and the metadata decoder with a run of frames.
//!
//! Byte 0 holds the options: bit 0 keeps the ciphertext, bit 1 resets the sequence state after
//! every frame. The rest is a list of frames, each one a little-endian `u16` length and that
//! many bytes. A short last frame takes what is left. No input may panic, and the counters and
//! records must agree with the parser.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_meta::MetaDecoder;
use nj_meta::header::{self, HEADER_LEN, LOG_HEADER_LEN, MAGIC};

/// The most frames one input feeds to the decoder.
const MAX_FRAMES: usize = 4096;

fuzz_target!(|data: &[u8]| {
    let Some((&options, mut rest)) = data.split_first() else {
        return;
    };
    let keep_ciphertext = options & 0x01 != 0;
    let reset_each = options & 0x02 != 0;
    let mut decoder = MetaDecoder::new(keep_ciphertext);
    let mut out = Vec::new();
    let mut parsed_ok = 0u64;
    let mut parse_errors = 0u64;

    for (received_ns, _) in (0i64..).zip(0..MAX_FRAMES) {
        let Some((len, after)) = rest.split_first_chunk::<2>() else {
            break;
        };
        let len = usize::from(u16::from_le_bytes(*len));
        let take = len.min(after.len());
        let (frame, next) = after.split_at(take);
        rest = next;

        match header::parse(frame) {
            Ok(Some(h)) => {
                parsed_ok += 1;
                assert_eq!(frame.get(..HEADER_LEN), Some(&h.raw[..]));
                assert_eq!(h.raw.get(..4), Some(&MAGIC[..]));
                assert!(usize::from(h.len) >= LOG_HEADER_LEN);
                assert_eq!(h.ciphertext.len() + LOG_HEADER_LEN, usize::from(h.len));
                assert_eq!(HEADER_LEN + h.ciphertext.len() + h.trailing, frame.len());
            }
            Ok(None) => assert_ne!(frame.first(), Some(&header::CMD_CODE)),
            Err(error) => {
                parse_errors += 1;
                assert!(error.is_input_error());
            }
        }

        let before = out.len();
        match decoder.decode_bytes(frame, received_ns, &mut out) {
            Ok(added) => {
                assert_eq!(out.len() - before, added);
                assert!(added <= 2);
            }
            Err(error) => {
                assert!(error.is_input_error());
                assert_eq!(out.len(), before);
            }
        }
        if reset_each {
            decoder.reset_gaps();
        }
    }

    let stats = decoder.stats();
    assert_eq!(stats.frames, parsed_ok);
    assert_eq!(
        stats.truncated + stats.malformed + stats.unknown_header,
        parse_errors
    );
    assert!(stats.gaps + stats.repeats + stats.backward + stats.untracked <= stats.frames);
    assert!(stats.trailing_bytes <= stats.frames);
});
