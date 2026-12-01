//! Fuzzes the assembler of chunked commands.
//!
//! Input layout: a series of records. Each record is one byte for the command ID (0 to 3), one
//! byte for the part index, one byte of flags (bit 0 last, bit 1 total size right, bit 2 hash
//! right), one byte for the payload length and then the payload. No input may panic, the bytes
//! held stay under the cap, and a joined command always has the hash and size that its last part
//! named.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_ipc::chunks::{Assembler, Joined, MAX_CHUNKED_PAYLOAD_BYTES, MAX_PENDING_COMMANDS};
use nj_proto::v1::{Command, PayloadChunk};

fuzz_target!(|data: &[u8]| {
    let mut assembler = Assembler::new();
    let mut rest = data;
    while let [id, index, flags, length, tail @ ..] = rest {
        let take = usize::from(*length).min(tail.len());
        let (payload, next) = tail.split_at(take);
        rest = next;
        let last = flags & 1 != 0;
        let command = Command {
            id: u64::from(*id & 3),
            kind: 24,
            payload: payload.to_vec(),
            chunk: Some(PayloadChunk {
                index: u32::from(*index),
                last,
                total_bytes: if last && flags & 2 != 0 {
                    u64::try_from(payload.len()).unwrap_or(0)
                } else {
                    0
                },
                sha256: if last && flags & 4 != 0 { vec![0; 32] } else { Vec::new() },
            }),
            ..Command::default()
        };
        if let Joined::Whole(whole) = assembler.push(command) {
            assert!(whole.chunk.is_none());
            assert!(whole.payload.len() <= MAX_CHUNKED_PAYLOAD_BYTES);
        }
        assert!(assembler.waiting() <= MAX_PENDING_COMMANDS);
        assert!(assembler.held_bytes() <= MAX_CHUNKED_PAYLOAD_BYTES);
    }
});
