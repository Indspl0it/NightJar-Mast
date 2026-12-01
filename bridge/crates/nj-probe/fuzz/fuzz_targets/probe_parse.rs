//! Fuzzes the text and frame parsers of the porting probe with untrusted input: build property
//! files, VINTF manifests and DIAG frames from the phone.
//!
//! Input layout: byte 0 is the length of the property key (0 to 31 bytes of the rest), the key
//! follows, and the rest is the text or the frame. The same bytes go to every parser. No input
//! may panic, and the counters stay consistent.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_probe::parse::{
    OtaCounts, bounded, classify_frame, iradio_version, manifest_hals, oem_radio_hals, prop_value,
};

const MAX_KEY: usize = 31;

fuzz_target!(|data: &[u8]| {
    let Some((&first, rest)) = data.split_first() else {
        return;
    };
    let key_len = usize::from(first).min(MAX_KEY).min(rest.len());
    let (key_bytes, body) = rest.split_at(key_len);
    let key = String::from_utf8_lossy(key_bytes);
    let text = String::from_utf8_lossy(body);

    let _ = prop_value(&text, &key);
    let _ = bounded(&text);

    let hals = manifest_hals(&text);
    let _ = iradio_version(&hals);
    let _ = oem_radio_hals(&hals);

    let _ = classify_frame(body);
    let mut counts = OtaCounts::default();
    counts.add(body);
    assert_eq!(
        counts
            .encrypted
            .saturating_add(counts.plaintext)
            .saturating_add(counts.other),
        1
    );
    let _ = counts.status();
});
