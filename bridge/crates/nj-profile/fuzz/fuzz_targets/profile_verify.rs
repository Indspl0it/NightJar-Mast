//! Fuzzes the signature check with an arbitrary profile and signature. The first 64 bytes are
//! the signature, the rest is the profile. Nothing may panic, and the compiled-in data key must
//! never accept a fuzzer-made signature.

#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_profile::ProfileVerifier;

fuzz_target!(|data: &[u8]| {
    let Ok(verifier) = ProfileVerifier::data_key() else {
        return;
    };
    let split = data.len().min(64);
    let (signature, profile) = data.split_at(split);
    if verifier.verify(profile, signature).is_ok() {
        panic!("the data key accepted a fuzzer-made signature");
    }
});
