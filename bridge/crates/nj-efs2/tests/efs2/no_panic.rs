//! Property tests: no reply bytes make a decoder panic, and results stay inside the input.

use nj_efs2::wire::{self, Op};
use proptest::prelude::*;

proptest! {
    #[test]
    fn decoders_never_panic(reply in proptest::collection::vec(any::<u8>(), 0..512)) {
        let _ = wire::decode_hello(&reply);
        let _ = wire::decode_open(&reply);
        let _ = wire::decode_read(&reply, wire::READ_CHUNK);
        let _ = wire::decode_close(&reply, Op::Close);
        let _ = wire::decode_close(&reply, Op::Closedir);
        let _ = wire::decode_opendir(&reply);
        let _ = wire::decode_stat(&reply);
        if let Ok(entry) = wire::decode_readdir(&reply) {
            let _ = wire::check_entry_name(entry.name);
        }
        let _ = wire::check_read_only(&reply);
    }

    #[test]
    fn payload_is_a_suffix_after_the_echo(
        prefix in proptest::collection::vec(any::<u8>(), 0..40),
        body in proptest::collection::vec(any::<u8>(), 0..64),
    ) {
        // Without 0x4B the prefix cannot hold an echo, so the only echo is the one added here.
        let prefix: Vec<u8> = prefix.into_iter().map(|b| if b == 0x4B { 0 } else { b }).collect();
        let mut reply = prefix.clone();
        reply.extend_from_slice(&Op::Read.header());
        reply.extend_from_slice(&body);
        if let Ok(payload) = wire::payload(&reply, Op::Read) {
            prop_assert!(reply.ends_with(payload));
            prop_assert_eq!(payload, body.as_slice());
        } else {
            // The echo is missed only past the search window, or right after a DIAG error code.
            let after_error = prefix.last().is_some_and(|b| wire::DIAG_ERROR_CODES.contains(b));
            prop_assert!(prefix.len() > wire::ECHO_SEARCH_WINDOW || after_error);
        }
    }

    #[test]
    fn read_data_never_exceeds_the_request(
        count in any::<u32>(),
        nbytes in 0u32..1024,
        data in proptest::collection::vec(any::<u8>(), 0..1100),
    ) {
        let mut reply = Op::Read.header().to_vec();
        reply.extend_from_slice(&3i32.to_le_bytes());
        reply.extend_from_slice(&0i32.to_le_bytes());
        reply.extend_from_slice(&count.to_le_bytes());
        reply.extend_from_slice(&0u32.to_le_bytes());
        reply.extend_from_slice(&data);
        if let Ok(read) = wire::decode_read(&reply, nbytes) {
            prop_assert!(read.data.len() <= data.len());
            prop_assert!(u32::try_from(read.data.len()).is_ok_and(|n| n <= nbytes && n == count));
        }
    }
}
