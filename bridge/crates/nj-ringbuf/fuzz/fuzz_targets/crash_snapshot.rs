//! Fuzzes the parser of the crash snapshot file that the bridge reads back after a crash. The
//! file is on disk and the app or a fault can change it, so no input may panic. A file that
//! parses must encode again and parse to the same snapshot.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_ringbuf::crash::{decode_snapshot, encode_snapshot};

fuzz_target!(|data: &[u8]| {
    let Ok(snapshot) = decode_snapshot(data) else {
        return;
    };
    if let Some(bytes) = encode_snapshot(&snapshot.marker, &snapshot.records) {
        assert_eq!(decode_snapshot(&bytes), Ok(snapshot));
    }
});
