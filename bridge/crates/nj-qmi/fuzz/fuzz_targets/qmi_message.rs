//! Fuzzes the QMI receive path: the header decoder, the TLV parser, the result TLV and the
//! client dispatch (transaction matching and indication routing).
//!
//! The whole input is one datagram from the modem. No input may panic, and the client must
//! keep its limits.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::{BridgeError, Frame, QmiIndication, Transport};
use nj_qmi::catalog::NAS_GET_SERVING_SYSTEM;
use nj_qmi::{
    MAX_OUTSTANDING, MAX_TLV_AREA_LEN, PumpEvent, QMI_HEADER_LEN, QmiClient, QmiMessage, QmiResult,
    QmiService, Tlv, TlvList, encode_tlvs, strict_tlvs,
};

/// A transport that returns one datagram, then times out.
struct OneShot {
    datagram: Option<Vec<u8>>,
}

impl Transport for OneShot {
    fn name(&self) -> &'static str {
        "fuzz"
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        match self.datagram.take() {
            Some(bytes) => frame.extend(&bytes),
            None => Err(BridgeError::Timeout {
                op: "fuzz read",
                limit_ms: 0,
            }),
        }
    }

    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        Ok(())
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        Ok(())
    }
}

fuzz_target!(|data: &[u8]| {
    if let Ok(msg) = QmiMessage::decode(data) {
        assert!(msg.tlvs.len() <= MAX_TLV_AREA_LEN);
        assert_eq!(msg.tlvs.len() + QMI_HEADER_LEN, data.len());
        if let Ok(tlvs) = TlvList::parse(msg.tlvs) {
            assert!(tlvs.len() <= 256);
            if QmiResult::from_tlvs(&tlvs).is_ok() {
                assert_eq!(tlvs.get(0x02).map(<[u8]>::len), Some(4));
            }
        }
    }
    let _ = TlvList::parse(data);

    // The request TLV area check of the writer gate and the read path. An area it accepts is
    // whole TLVs that encode back to the same bytes, with no type twice, inside the area cap.
    if let Some(owned) = strict_tlvs(data) {
        assert!(data.len() <= MAX_TLV_AREA_LEN);
        let borrowed: Vec<Tlv<'_>> = owned.iter().map(|(ty, v)| Tlv::new(*ty, v)).collect();
        assert_eq!(encode_tlvs(&borrowed).ok().as_deref(), Some(data));
        let mut types: Vec<u8> = owned.iter().map(|(ty, _)| *ty).collect();
        types.sort_unstable();
        types.dedup();
        assert_eq!(types.len(), owned.len());
    }

    let Ok(mut client) = QmiClient::new(
        QmiService::Nas,
        OneShot {
            datagram: Some(data.to_vec()),
        },
    ) else {
        return;
    };
    let Ok(txn) = client.send(NAS_GET_SERVING_SYSTEM, &[]) else {
        return;
    };
    let _ = client.register_indication(0x0024, Box::new(|_: &QmiIndication| {}));
    match client.pump() {
        Ok(PumpEvent::Response { txn: got, msg_id }) => {
            assert_eq!(got, txn);
            assert_eq!(msg_id, 0x0024);
        }
        Ok(PumpEvent::Indication(ind)) => {
            assert_eq!(ind.message_id, 0x0024);
            assert_eq!(ind.service, 3);
        }
        Ok(PumpEvent::Dropped(_) | PumpEvent::Idle) | Err(_) => {}
    }
    assert!(client.outstanding() <= MAX_OUTSTANDING);
});
