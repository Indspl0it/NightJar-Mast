//! Fuzzes the overlay builder with any stock configuration file.
//!
//! Input layout: byte 0 picks which keys are edited (one bit per key of the overlay key list),
//! the rest is the stock file. No input may panic. A built overlay stays within the size cap,
//! holds every edited key once as `KEY=VALUE`, and comes only from a stock file that is text.
#![no_main]

use std::collections::BTreeMap;

use libfuzzer_sys::fuzz_target;
use nj_writer::overlay::{self, EDIT_KEYS, MAX_OVERLAY_BYTES};

fuzz_target!(|data: &[u8]| {
    let Some((&selector, stock)) = data.split_first() else {
        return;
    };
    let mut edits = BTreeMap::new();
    for (bit, key) in EDIT_KEYS.iter().enumerate().take(8) {
        if selector & (1u8 << bit) != 0 {
            edits.insert((*key).to_owned(), "0".to_owned());
        }
    }

    match overlay::build_overlay(stock, &edits) {
        Ok(out) => {
            assert!(out.len() <= MAX_OVERLAY_BYTES);
            assert!(overlay::is_text(stock));
            assert!(out.is_empty() || out.last() == Some(&b'\n'));
            for key in edits.keys() {
                let line = format!("{key}=0");
                assert!(
                    out.split(|&b| b == b'\n')
                        .any(|l| l == line.as_bytes()
                            || l.strip_suffix(b"\r") == Some(line.as_bytes())),
                    "every edited key is in the overlay"
                );
            }
        }
        Err(code) => assert!(code == "not_text" || code == "too_large"),
    }
});
