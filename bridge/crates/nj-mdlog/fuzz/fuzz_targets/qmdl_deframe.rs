//! Fuzzes the path that a log file of `diag_mdlog` takes: the tailer reads the file in chunks
//! and the HDLC deframer cuts the frames. The file is untrusted modem data. No input may
//! panic, every frame respects the frame cap, and the cut of the stream into chunks does not
//! change the frames.
#![no_main]

use std::fs;
use std::path::PathBuf;

use libfuzzer_sys::fuzz_target;
use nj_core::MAX_FRAME_LEN;
use nj_hdlc::{Deframer, decode_all};
use nj_mdlog::QmdlTailer;

fn work_dir() -> PathBuf {
    std::env::temp_dir().join(format!("nj-mdlog-fuzz-{}", std::process::id()))
}

fuzz_target!(|data: &[u8]| {
    let dir = work_dir();
    if fs::create_dir_all(&dir).is_err() {
        return;
    }
    let file = dir.join("diag_logs_0000.qmdl");
    if fs::write(&file, data).is_err() {
        return;
    }
    let mut tailer = QmdlTailer::new(&dir);
    let mut deframer = Deframer::with_max_len(MAX_FRAME_LEN);
    let mut frames = Vec::new();
    // A small buffer makes the tailer cut the file into many reads.
    let mut buf = [0_u8; 97];
    loop {
        match tailer.read_chunk(&mut buf) {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                if let Some(chunk) = buf.get(..n) {
                    deframer.push(chunk, &mut frames);
                }
            }
        }
    }
    for frame in &frames {
        assert!(frame.len() <= MAX_FRAME_LEN);
    }
    // The frames do not depend on the chunk size.
    let (whole, _, _) = decode_all(data);
    if data.len() <= MAX_FRAME_LEN {
        assert_eq!(frames, whole);
    }
    let _ = fs::remove_file(&file);
});
