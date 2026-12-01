//! Fuzzes the parsers of the text that the socket audit reads from /proc: the socket table, the
//! DIAG socket list, the socket link text and the device node link text. No input may panic.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_sockaudit::scan::{diag_unix_inodes, node_kind, socket_inode, table_inodes};

fuzz_target!(|data: &[u8]| {
    let text = String::from_utf8_lossy(data);
    let _ = table_inodes(&text);
    let _ = diag_unix_inodes(&text);
    let _ = socket_inode(&text);
    let _ = node_kind(&text);
});
