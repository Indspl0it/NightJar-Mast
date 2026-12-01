//! Fuzzes the path check of the file read request.
//!
//! The input is read as text (invalid UTF-8 is cut to the valid prefix). No input may panic. A
//! path that passes is absolute, within the length limit, and has no empty, `.` or `..` part and
//! no NUL byte.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_ipc::session::{MAX_FILE_PATH_BYTES, file_path_is_plain};

fuzz_target!(|data: &[u8]| {
    let text = match std::str::from_utf8(data) {
        Ok(text) => text,
        Err(err) => std::str::from_utf8(data.get(..err.valid_up_to()).unwrap_or_default())
            .unwrap_or_default(),
    };
    if file_path_is_plain(text) {
        assert!(text.starts_with('/'));
        assert!(text.len() <= MAX_FILE_PATH_BYTES);
        assert!(!text.contains('\0'));
        assert!(text.split('/').skip(1).all(|part| !part.is_empty() && part != "." && part != ".."));
    }
});
