//! Fuzzes the mask decoders: mask file parsing, mask set building and mask command
//! classification.
//!
//! No input may panic. A decoded command must encode to bytes that classify back to it.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_diag::mask::command::{Classified, classify};
use nj_diag::mask::{MaskFile, MaskSet, MaskSetName};

fuzz_target!(|data: &[u8]| {
    // The whole input as one raw DIAG frame.
    if let Ok(Classified::Command(cmd)) = classify(data) {
        let again = classify(&cmd.encode());
        assert!(matches!(again, Ok(Classified::Command(ref c)) if *c == cmd));
    }

    // The whole input as a mask file.
    if let Ok(file) = MaskFile::parse(data) {
        assert!(!file.frames().is_empty());
        let _ = MaskSet::from_file(MaskSetName::Research, &file);
    }
});
