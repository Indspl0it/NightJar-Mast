//! Fuzz target: an arbitrary F3 map applied to arbitrary records.
//!
//! Input layout: see `nj_f3::map::map_untrusted`. The committed seeds hold the reference map
//! (`profiles/src/main/assets/f3maps/mpss-de-7.0.json`) followed by a zero byte and records.

#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_f3::map::map_untrusted;

fuzz_target!(|data: &[u8]| {
    let _ = map_untrusted(data);
});
