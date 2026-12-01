//! Fuzzes the log-packet frame parser, the OTA header parser and the decoder.
//!
//! Input layout: the whole input is one frame. For the OTA parser, the first
//! byte selects the log code (the byte modulo the number of OTA codes is an
//! index into `OTA_CODES`) and the rest is the payload. No input may panic,
//! and every result must stay inside its input.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::{Decoder, Frame, Record};
use nj_logpkt::{LogPacketDecoder, OTA_CODES, Ota, Parsed, parse_frame, parse_ota};

fuzz_target!(|data: &[u8]| {
    if let Ok(Parsed::Packet(packet)) = parse_frame(data) {
        assert!(packet.payload.len() < data.len());
        assert!(packet.payload.len().saturating_add(16) <= data.len());
    }

    if let Some((selector, payload)) = data.split_first() {
        let code = OTA_CODES
            .get(usize::from(*selector) % OTA_CODES.len())
            .copied()
            .unwrap_or_default();
        let result = parse_ota(code, payload);
        // An OTA code is never read as not OTA.
        assert!(!matches!(result, Ok(Ota::NotOta)));
        match result {
            Ok(Ota::Known(fields)) => assert!(fields.pdu.len() < payload.len()),
            Ok(Ota::UnknownLayout { version }) => assert_eq!(version, payload.first().copied()),
            Ok(Ota::NotOta) | Err(_) => {}
        }
    }

    if let Ok(frame) = Frame::from_bytes(data, 0) {
        let mut decoder = LogPacketDecoder::new();
        let mut out = Vec::new();
        if let Ok(count) = decoder.decode(&frame, &mut out) {
            assert_eq!(count, out.len());
            assert!(count <= 1);
            for record in &out {
                if let Record::LogPacket(record) = record {
                    assert!(record.payload.len() < data.len());
                }
            }
        }
        let stats = decoder.stats();
        assert!(stats.records <= stats.packets);
    }
});
