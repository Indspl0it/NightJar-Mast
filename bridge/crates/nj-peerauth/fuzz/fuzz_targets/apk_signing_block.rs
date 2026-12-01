//! Fuzzes the APK signing block reader: the end-of-central-directory search, the signing block
//! location, the ID-value pairs and the v2, v3 and v3.1 signer lists.
//!
//! The whole input is one APK file that an attacker controls (any app can install one). No
//! input may panic, allocate past the signing block limit, or give a signer list over its
//! limits.
#![no_main]

use std::io::Cursor;

use libfuzzer_sys::fuzz_target;
use nj_peerauth::apk::{self, MAX_PAIRS, MAX_SIGNERS, MAX_SIGNING_BLOCK_LEN, SignatureScheme};

/// The length of the end-of-central-directory record without its comment.
const EOCD_MIN_LEN: usize = 22;

fuzz_target!(|data: &[u8]| {
    if let Some(pos) = apk::find_end_of_central_directory(data) {
        assert!(pos.saturating_add(EOCD_MIN_LEN) <= data.len());
    }

    // The pair parser and the signer parsers see the whole input as their value.
    if let Ok(pairs) = apk::signing_block_pairs(data) {
        assert!(pairs.len() <= MAX_PAIRS);
        for (_, value) in &pairs {
            assert!(value.len() <= data.len());
        }
    }
    for scheme in [
        SignatureScheme::V2,
        SignatureScheme::V3,
        SignatureScheme::V31,
    ] {
        if let Ok(signers) = apk::scheme_signer_certificates(scheme, data) {
            assert!(!signers.is_empty());
            assert!(signers.len() <= MAX_SIGNERS);
            assert!(signers.iter().all(|signer| signer.scheme == scheme));
        }
    }

    // The file readers see the input as an APK file.
    if let Ok(block) = apk::read_signing_block(&mut Cursor::new(data)) {
        assert!(block.len() <= data.len());
        assert!(u64::try_from(block.len()).is_ok_and(|len| len <= MAX_SIGNING_BLOCK_LEN));
    }
    if let Ok(signers) = apk::apk_signer_certificates(&mut Cursor::new(data)) {
        assert!(!signers.is_empty());
    }
});
