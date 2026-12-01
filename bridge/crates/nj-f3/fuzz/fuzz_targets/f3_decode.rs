//! Fuzz target: F3 frames and format strings through the public untrusted-input entry.

#![no_main]

use std::sync::{Arc, OnceLock};

use libfuzzer_sys::fuzz_target;
use nj_f3::decode::decode_untrusted;
use nj_f3::qdb::{QdbGuid, QdbIndex, QdbSet, sha256};

/// The golden main database subset of the decoder tests.
const MAIN_TEXT: &[u8] = include_bytes!("../../tests/decode/golden/main.qdb.txt");
const MAIN_GUID: &str = "8832e367-ca1d-7400-0bd0-3e2fc76d6172";

/// The database set, built once. An empty set if the golden text does not load.
fn golden_set() -> &'static Arc<QdbSet> {
    static SET: OnceLock<Arc<QdbSet>> = OnceLock::new();
    SET.get_or_init(|| {
        let set = QdbGuid::parse(MAIN_GUID)
            .ok()
            .and_then(|guid| QdbIndex::from_text(guid, sha256(MAIN_TEXT), MAIN_TEXT.to_vec()).ok())
            .and_then(|index| QdbSet::new(vec![index]).ok())
            .unwrap_or_default();
        Arc::new(set)
    })
}

fuzz_target!(|data: &[u8]| {
    let _ = decode_untrusted(golden_set(), data);
});
