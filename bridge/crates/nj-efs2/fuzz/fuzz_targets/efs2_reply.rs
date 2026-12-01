//! Fuzzes the EFS2 reply decoders, the entry name check and the read-only request check.
//!
//! Input layout: byte 0 times two is the READ size (0 to 510 bytes), the rest is the reply
//! from the modem. No input may panic.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_efs2::wire::{self, Op};

fuzz_target!(|data: &[u8]| {
    // The read-only check sees the whole input as a request.
    let _ = wire::check_read_only(data);

    let Some((&selector, reply)) = data.split_first() else {
        return;
    };
    let nbytes = u32::from(selector).saturating_mul(2);

    let _ = wire::decode_hello(reply);
    let _ = wire::decode_open(reply);
    let _ = wire::decode_close(reply, Op::Close);
    let _ = wire::decode_close(reply, Op::Closedir);
    let _ = wire::decode_opendir(reply);
    let _ = wire::decode_stat(reply);

    if let Ok(read) = wire::decode_read(reply, nbytes) {
        assert!(read.data.len() <= reply.len());
        assert!(u32::try_from(read.data.len()).is_ok_and(|n| n <= nbytes));
        if read.errno != 0 {
            assert!(read.data.is_empty());
        }
    }
    if let Ok(entry) = wire::decode_readdir(reply) {
        assert!(entry.name.len() <= nj_efs2::path::MAX_NAME_LEN);
        assert!(!entry.name.contains(&0));
        if let Ok(name) = wire::check_entry_name(entry.name) {
            assert!(nj_efs2::Efs2Path::root().join(name).is_ok());
        }
    }
    for op in Op::ALL {
        if let Ok(payload) = wire::payload(reply, op) {
            assert!(reply.ends_with(payload));
            // The echo starts at most ECHO_SEARCH_WINDOW bytes in and is 4 bytes long.
            assert!(reply.len() - payload.len() <= wire::ECHO_SEARCH_WINDOW + wire::HEADER_LEN);
        }
    }
});
