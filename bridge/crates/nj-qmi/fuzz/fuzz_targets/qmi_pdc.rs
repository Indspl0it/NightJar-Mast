//! Fuzzes the PDC decoders: the type-with-ID value, and the indication TLVs of
//! `GetSelectedConfig`, `ListConfigs` and `GetConfigInfo`.
//!
//! Byte 0 picks the decoder, the rest is the data from the modem. No input may panic.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_qmi::TlvList;
use nj_qmi::pdc::{self, MAX_CONFIG_ID_LEN};

fuzz_target!(|data: &[u8]| {
    let Some((&selector, value)) = data.split_first() else {
        return;
    };
    match selector % 4 {
        0 => {
            if let Ok(entry) = pdc::parse_type_with_id(value) {
                assert!(!entry.id.is_empty() && entry.id.len() <= MAX_CONFIG_ID_LEN);
                assert_eq!(entry.id.len() + 5, value.len());
            }
        }
        1 => {
            if let Ok(tlvs) = TlvList::parse(value) {
                if let Ok(selected) = pdc::decode_selected(&tlvs) {
                    assert!(selected.active.as_ref().is_none_or(|id| !id.is_empty()));
                    assert!(selected.pending.as_ref().is_none_or(|id| !id.is_empty()));
                }
            }
        }
        2 => {
            if let Ok(tlvs) = TlvList::parse(value) {
                if let Ok(configs) = pdc::decode_configs(&tlvs) {
                    // Each entry takes at least six bytes: type, length and one ID byte.
                    assert!(configs.len() * 6 <= value.len());
                }
            }
        }
        _ => {
            if let Ok(tlvs) = TlvList::parse(value) {
                let _ = pdc::decode_config_info(&tlvs);
            }
        }
    }
});
