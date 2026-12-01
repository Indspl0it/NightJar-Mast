//! Fuzzes the NAS network-reject path: the whole QMI message from the modem, then the
//! indication decoder on its TLV area. No input may panic, and the decoder counts each TLV it
//! skips or leaves out at most once.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_qmi::{QMI_HEADER_LEN, QmiMessage, nas};

fuzz_target!(|data: &[u8]| {
    let _ = QmiMessage::decode(data);
    let area = data.get(QMI_HEADER_LEN..).unwrap_or_default();
    for input in [data, area] {
        if let Ok(reject) = nas::NetworkReject::decode(input) {
            assert!(reject.unknown_tlvs + reject.malformed_optional <= input.len() / 3);
            if let nas::RadioInterface::Other(code) = reject.radio_interface {
                assert!(!matches!(code, 0x04 | 0x05 | 0x08 | 0x09 | 0x0C));
            }
        }
    }
});
