//! Fuzzes the service decoders: the SIM files (home networks, SUCI calculation info), the
//! card status, the call states, the NAS serving-system TLVs and the NAS network-reject
//! indication.
//!
//! Byte 0 picks the decoder, the rest is the value from the modem. No input may panic.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_qmi::uim::{CardStatus, MAX_CARD_STATUS_ENTRIES, decode_hplmn_wact, decode_suci_calc_info};
use nj_qmi::{nas, voice};

fuzz_target!(|data: &[u8]| {
    let Some((&selector, value)) = data.split_first() else {
        return;
    };
    match selector % 7 {
        0 => {
            if let Ok(list) = decode_hplmn_wact(value) {
                assert!(list.entries.len() + list.invalid <= value.len() / 5);
                for e in &list.entries {
                    assert!(e.mcc <= 999 && e.mnc <= 999);
                    assert!(e.mnc_digits == 2 || e.mnc_digits == 3);
                }
            }
        }
        1 => {
            if let Ok(info) = decode_suci_calc_info(value) {
                assert!(info.schemes.len() <= value.len() / 2);
                assert!(info.keys.len() <= value.len());
            }
        }
        2 => {
            if let Ok(status) = CardStatus::decode(value) {
                assert!(status.cards.len() <= MAX_CARD_STATUS_ENTRIES);
                for card in &status.cards {
                    assert!(card.apps.len() <= MAX_CARD_STATUS_ENTRIES);
                }
            }
        }
        3 => {
            if let Ok(calls) = voice::decode_call_info(value) {
                assert_eq!(calls.len() * 7 + 1, value.len());
            }
        }
        4 => {
            let _ = nas::ServingSystem::decode(value);
        }
        5 => {
            if let Ok(reject) = nas::NetworkReject::decode(value) {
                // Every skipped or left-out TLV has at least a 3-byte header.
                assert!(reject.unknown_tlvs + reject.malformed_optional <= value.len() / 3);
            }
        }
        _ => {
            let _ = nas::CurrentPlmn::decode(value);
        }
    }
});
