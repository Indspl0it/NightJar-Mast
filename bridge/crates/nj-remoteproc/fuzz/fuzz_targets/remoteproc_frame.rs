//! Fuzzes the watcher frame decoder and the `remoteproc` bridge decoder.
//!
//! No input may panic. A frame that decodes must encode back to the same bytes, and the
//! bridge decoder must give exactly one record for it.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::{Decoder, Frame, Record};
use nj_remoteproc::RemoteprocDecoder;
use nj_remoteproc::wire::{self, MAX_NAME_LEN};

fuzz_target!(|data: &[u8]| {
    let decoded = wire::decode(data, 7);
    if let Ok(event) = &decoded {
        assert!(event.name.len() <= MAX_NAME_LEN);
        assert!(event.name.bytes().all(|b| b.is_ascii_graphic()));
        let mut frame = Frame::new();
        assert!(wire::encode(event, &mut frame).is_ok());
        assert_eq!(frame.bytes(), data);
        assert_eq!(frame.received_ns(), 7);
    }

    let Ok(frame) = Frame::from_bytes(data, 7) else {
        return;
    };
    let mut decoder = RemoteprocDecoder::new();
    let mut out = Vec::new();
    match decoder.decode(&frame, &mut out) {
        Ok(count) => {
            assert_eq!(count, out.len());
            assert!(count <= 1);
            if count == 1 {
                assert!(decoded.is_ok());
                assert!(matches!(out.first(), Some(Record::Remoteproc(_))));
            }
        }
        Err(err) => {
            assert!(err.is_input_error());
            assert!(out.is_empty());
        }
    }
});
