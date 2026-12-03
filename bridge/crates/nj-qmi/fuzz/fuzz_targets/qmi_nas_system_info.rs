//! Fuzzes the NAS system-information ciphering path: the whole QMI message from the modem, then
//! the cipher decoder on its TLV area. No input may panic, the decoder counts each TLV it skips
//! or leaves out at most once, and a radio is present only with its service status.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_qmi::{QMI_HEADER_LEN, QmiMessage, nas};

fuzz_target!(|data: &[u8]| {
    let _ = QmiMessage::decode(data);
    let area = data.get(QMI_HEADER_LEN..).unwrap_or_default();
    for input in [data, area] {
        if let Ok(info) = nas::SystemInfoCipher::decode(input) {
            assert!(info.unknown_tlvs + info.malformed_optional <= input.len() / 3);
            // Each present radio needs its own service status TLV of at least four bytes.
            let radios = usize::from(info.gsm.is_some()) + usize::from(info.wcdma.is_some());
            assert!(radios.saturating_mul(4) <= input.len());
        }
    }
});
