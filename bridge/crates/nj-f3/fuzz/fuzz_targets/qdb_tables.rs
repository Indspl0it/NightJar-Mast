//! Fuzz target: decoding with a database built from arbitrary text.

#![no_main]

use std::sync::Arc;

use libfuzzer_sys::fuzz_target;
use nj_f3::decode::{F3Decoder, StringSource};
use nj_f3::qdb::{QdbGuid, QdbIndex, QdbSet, Section};

fuzz_target!(|data: &[u8]| {
    let guid = QdbGuid([0x5A; 16]);
    let Ok(index) = QdbIndex::from_text(guid, [0u8; 32], data.to_vec()) else {
        return;
    };
    let mut hashes: Vec<u32> = Vec::new();
    for section in Section::ALL {
        hashes.extend(
            index
                .entries(section)
                .iter()
                .map(|entry| entry.hash)
                .take(32),
        );
    }
    for hash in &hashes {
        for section in Section::ALL {
            let _ = index.lookup(section, *hash);
        }
        let _ = index.string(*hash);
    }
    let Ok(set) = QdbSet::new(vec![index]) else {
        return;
    };
    let Ok(mut decoder) = F3Decoder::new(Arc::new(set)) else {
        return;
    };
    let selector = guid.selector();
    for hash in hashes {
        let mut mtrace = vec![0x9D, 0xE5, 0, 0, 0x14, 0, 0, 0, 0, 0, 0, 0];
        mtrace.extend_from_slice(&hash.to_le_bytes());
        mtrace.extend_from_slice(&hash.to_le_bytes());
        let _ = decoder.decode_frame(&mtrace, 0);
        let mut compact = vec![0x99, 0, 0x41, 0, 0, 0, 1, 0, 0, 0, 0, 0];
        compact.extend_from_slice(&hash.to_le_bytes());
        compact.extend_from_slice(&selector);
        compact.extend_from_slice(&hash.to_le_bytes());
        let _ = decoder.decode_frame(&compact, 1);
    }
});
