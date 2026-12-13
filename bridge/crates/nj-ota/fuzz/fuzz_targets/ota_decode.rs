//! Fuzzes the OTA decoders with untrusted PDUs from the modem.
//!
//! Input layout: byte 0 picks the log code, byte 1 the packet version and byte 2 the PDU type
//! (the LTE RRC channel); the rest is the PDU. The target runs the PDU through the direct
//! decoder for every RRC channel, then through the normalizer as a log packet record. No
//! input may panic, and an error is always an input error.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::{LogPacketRecord, RecordTime};
use nj_ota::OtaNormalizer;
use nj_ota::decode::{self, RrcChannel};
use nj_ota::lte_rrc::LteChannel;
use nj_ota::nr_rrc::NrChannel;

const CODES: [u16; 10] = [
    decode::LTE_RRC,
    decode::LTE_NAS_IN,
    decode::LTE_NAS_OUT,
    decode::NR_RRC,
    decode::NR_NAS_IN,
    decode::NR_NAS_OUT,
    decode::GSM_RR,
    decode::GSM_RR_V,
    decode::UMTS_NAS,
    0x1234,
];

const CHANNELS: [Option<RrcChannel>; 11] = [
    None,
    Some(RrcChannel::Lte(LteChannel::BcchBch)),
    Some(RrcChannel::Lte(LteChannel::BcchDlSch)),
    Some(RrcChannel::Lte(LteChannel::Mcch)),
    Some(RrcChannel::Lte(LteChannel::Pcch)),
    Some(RrcChannel::Lte(LteChannel::DlCcch)),
    Some(RrcChannel::Lte(LteChannel::DlDcch)),
    Some(RrcChannel::Lte(LteChannel::UlCcch)),
    Some(RrcChannel::Lte(LteChannel::UlDcch)),
    Some(RrcChannel::Nr(NrChannel::DlCcch)),
    Some(RrcChannel::Nr(NrChannel::DlDcch)),
];

fuzz_target!(|data: &[u8]| {
    let [code_sel, version, pdu_type, pdu @ ..] = data else {
        return;
    };
    let log_code = CODES
        .get(usize::from(*code_sel) % CODES.len())
        .copied()
        .unwrap_or(0);
    for channel in CHANNELS {
        for code in CODES {
            let _ = decode::decode_pdu(code, channel, pdu);
        }
    }
    let mut record = LogPacketRecord::new(RecordTime::received(0));
    record.log_code = log_code;
    record.version = Some(*version);
    record.channel = Some(*pdu_type);
    record.sub_id = Some(*version & 0x03);
    record.pci = Some(u16::from(*version >> 4));
    record.arfcn = Some(u32::from(*pdu_type >> 6));
    record.payload = pdu.to_vec();
    let mut normalizer = OtaNormalizer::new();
    // Two passes: the second one runs with the cell cache that the first one filled.
    for _ in 0..2 {
        let mut events = Vec::new();
        match normalizer.normalize_packet(&record, 0, &mut events) {
            Ok(count) => assert_eq!(count, events.len()),
            Err(_) => assert!(events.is_empty()),
        }
    }
    if let Ok(decode::Outcome::Decoded(decoded)) = decode::decode_log_packet(&record) {
        let records = decoded.to_records(RecordTime::received(0), record.sub_id, pdu);
        assert!(!records.is_empty());
    }
});
