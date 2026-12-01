//! Fuzzes the decoder of the socket audit frame. No input may panic.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::{Decoder, Frame};
use nj_sockaudit::SockAuditDecoder;

fuzz_target!(|data: &[u8]| {
    let mut frame = Frame::new();
    if frame.extend(data).is_err() {
        return;
    }
    let mut decoder = SockAuditDecoder::new();
    let mut records = Vec::new();
    let _ = decoder.decode(&frame, &mut records);
});
