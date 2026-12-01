//! Fuzzes the streaming HDLC deframer with untrusted bytes from the modem.
//!
//! Input layout: byte 0 picks the chunk size (1 to 256 bytes) and byte 1 the frame cap; the
//! rest is the stream. No input may panic. The frames must not depend on how the stream is
//! cut into reads, every frame must respect the cap, and the pending bytes stay bounded.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_hdlc::{CRC_LEN, Deframer, decode_all};

fuzz_target!(|data: &[u8]| {
    let [chunk_sel, cap_sel, stream @ ..] = data else {
        let _ = decode_all(data);
        return;
    };
    let chunk = usize::from(*chunk_sel) + 1;

    // One push of the whole stream against pushes of `chunk` bytes.
    let (whole, whole_stats, whole_pending) = decode_all(stream);
    let mut deframer = Deframer::new();
    let mut parts = Vec::new();
    for piece in stream.chunks(chunk) {
        deframer.push(piece, &mut parts);
        assert!(deframer.pending_len() <= deframer.max_len());
    }
    assert_eq!(parts, whole);
    assert_eq!(deframer.stats(), whole_stats);
    assert_eq!(deframer.pending_len(), whole_pending);

    // A small cap drops long frames and keeps short ones.
    let mut capped = Deframer::with_max_len(usize::from(*cap_sel));
    let mut short = Vec::new();
    capped.push(stream, &mut short);
    for frame in &short {
        assert!(frame.len() + CRC_LEN <= capped.max_len());
    }
    assert!(short.len() <= whole.len());

    // A reset drops the partial frame.
    capped.reset();
    assert_eq!(capped.pending_len(), 0);
});
