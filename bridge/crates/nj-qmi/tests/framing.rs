//! QMI framing: the request layout, the TLV layout, the result TLV, and the refusal of bad
//! input. Golden frames come from the reference QMI probe.

mod common;

use common::{TestResult, TlvPair, err_of, golden, golden_result, golden_tlvs};
use nj_core::{BridgeError, MAX_FRAME_LEN};
use nj_qmi::{
    MessageKind, QMI_HEADER_LEN, QmiMessage, QmiResult, Tlv, TlvList, encode_message,
    encode_request,
};
use proptest::prelude::*;

const RESPONSES: [&str; 9] = [
    "RESP_DMS_GET_MODEL",
    "RESP_DMS_GET_REVISION",
    "RESP_NAS_GET_SERVING_SYSTEM",
    "RESP_NAS_GET_SYS_SEL_PREF",
    "RESP_FAILURE",
    "RESP_UIM_READ_HPLMN",
    "RESP_UIM_READ_SUCI",
    "RESP_UIM_CARD_STATUS",
    "RESP_VOICE_ALL_CALL_INFO",
];

fn pairs(list: &TlvList) -> Vec<TlvPair> {
    list.iter().map(|(t, v)| (t, v.to_vec())).collect()
}

#[test]
fn request_header_matches_the_reference_packing() -> TestResult {
    let cases = [
        ("REQ_DMS_GET_MODEL", 0x0022_u16),
        ("REQ_DMS_GET_REVISION", 0x0023),
        ("REQ_NAS_GET_SERVING_SYSTEM", 0x0024),
        ("REQ_NAS_GET_SYS_SEL_PREF", 0x0034),
        ("REQ_DMS_GET_MSISDN", 0x0024),
        ("REQ_DMS_GET_IDS", 0x0025),
        ("REQ_VOICE_GET_CALL_INFO", 0x0024),
        ("REQ_VOICE_GET_CONFIG", 0x0041),
    ];
    for (name, msg_id) in cases {
        let frame = encode_request(1, msg_id, &[])?;
        assert_eq!(frame.bytes(), golden(name)?.as_slice(), "{name}");
    }
    Ok(())
}

#[test]
fn request_layout_is_type_txn_msg_len_then_tlvs() -> TestResult {
    let frame = encode_request(
        0x1234,
        0xABCD,
        &[Tlv::new(0x01, &[0xAA, 0xBB]), Tlv::new(0x10, &[0xCC])],
    )?;
    // Type 0, txn 0x1234, message 0xABCD, TLV area of 9 bytes, then TLV 0x01 and TLV 0x10.
    let expected: [u8; 16] = [
        0x00, 0x34, 0x12, 0xCD, 0xAB, 0x09, 0x00, 0x01, 0x02, 0x00, 0xAA, 0xBB, 0x10, 0x01, 0x00,
        0xCC,
    ];
    assert_eq!(frame.bytes(), expected);
    Ok(())
}

#[test]
fn request_with_tlvs_matches_the_reference_packing() -> TestResult {
    let session = [0x00, 0x00];
    let file = [0x62, 0x6F, 0x04, 0x00, 0x3F, 0xFF, 0x7F];
    let read = [0x00, 0x00, 0x00, 0x00];
    let frame = encode_request(
        1,
        0x0020,
        &[
            Tlv::new(0x01, &session),
            Tlv::new(0x02, &file),
            Tlv::new(0x03, &read),
        ],
    )?;
    assert_eq!(frame.bytes(), golden("REQ_UIM_READ_HPLMN")?.as_slice());
    Ok(())
}

#[test]
fn responses_decode_to_the_same_tlvs_as_the_reference_parser() -> TestResult {
    for name in RESPONSES {
        let bytes = golden(name)?;
        let msg = QmiMessage::decode(&bytes)?;
        assert_eq!(msg.kind, MessageKind::Response, "{name}");
        assert_eq!(msg.txn, 1, "{name}");
        let tlvs = TlvList::parse(msg.tlvs)?;
        assert_eq!(pairs(&tlvs), golden_tlvs(name)?, "{name}");
    }
    Ok(())
}

#[test]
fn result_tlv_maps_zero_to_ok_and_keeps_the_error_code() -> TestResult {
    for name in RESPONSES {
        let bytes = golden(name)?;
        let msg = QmiMessage::decode(&bytes)?;
        let result = QmiResult::from_tlvs(&TlvList::parse(msg.tlvs)?)?;
        let expected = match golden_result(name)? {
            None => QmiResult::Ok,
            Some(error) => QmiResult::Failed { error },
        };
        assert_eq!(result, expected, "{name}");
    }
    let failure = golden("RESP_FAILURE")?;
    let msg = QmiMessage::decode(&failure)?;
    let result = QmiResult::from_tlvs(&TlvList::parse(msg.tlvs)?)?;
    assert_eq!(result, QmiResult::Failed { error: 0x0010 });
    assert!(!result.is_ok());
    Ok(())
}

#[test]
fn result_with_error_code_but_result_zero_is_ok() -> TestResult {
    let tlvs = TlvList::parse(&[0x02, 0x04, 0x00, 0x00, 0x00, 0x05, 0x00])?;
    assert_eq!(QmiResult::from_tlvs(&tlvs)?, QmiResult::Ok);
    Ok(())
}

#[test]
fn missing_or_wrong_size_result_tlv_is_malformed() -> TestResult {
    let none = TlvList::parse(&[0x01, 0x01, 0x00, 0x00])?;
    assert!(matches!(
        QmiResult::from_tlvs(&none),
        Err(BridgeError::Malformed { .. })
    ));
    for len in [0_u8, 2, 3, 5, 8] {
        let mut area = vec![0x02, len, 0x00];
        area.extend(std::iter::repeat_n(0_u8, usize::from(len)));
        let tlvs = TlvList::parse(&area)?;
        assert!(
            matches!(
                QmiResult::from_tlvs(&tlvs),
                Err(BridgeError::Malformed { .. })
            ),
            "len {len}"
        );
    }
    Ok(())
}

#[test]
fn indications_decode_with_their_kind() -> TestResult {
    for name in ["IND_NAS_SERVING_SYSTEM", "IND_VOICE_ALL_CALL_STATUS"] {
        let bytes = golden(name)?;
        let msg = QmiMessage::decode(&bytes)?;
        assert_eq!(msg.kind, MessageKind::Indication, "{name}");
        let tlvs = TlvList::parse(msg.tlvs)?;
        assert_eq!(pairs(&tlvs), golden_tlvs(name)?, "{name}");
    }
    Ok(())
}

#[test]
fn every_short_header_is_truncated() -> TestResult {
    let bytes = golden("RESP_DMS_GET_MODEL")?;
    for len in 0..QMI_HEADER_LEN {
        let err = err_of(QmiMessage::decode(&bytes[..len]))?;
        assert!(matches!(err, BridgeError::Truncated { .. }), "len {len}");
    }
    Ok(())
}

#[test]
fn length_field_past_the_datagram_is_truncated() -> TestResult {
    let bytes = golden("RESP_DMS_GET_MODEL")?;
    for cut in 1..=4 {
        let short = &bytes[..bytes.len().saturating_sub(cut)];
        let err = err_of(QmiMessage::decode(short))?;
        assert!(matches!(err, BridgeError::Truncated { .. }), "cut {cut}");
    }
    let huge = [0x02, 0x01, 0x00, 0x22, 0x00, 0xFF, 0xFF, 0x02];
    assert!(matches!(
        QmiMessage::decode(&huge),
        Err(BridgeError::Truncated { .. })
    ));
    Ok(())
}

#[test]
fn unknown_message_type_is_malformed() {
    for kind in [1_u8, 3, 5, 0x80, 0xFF] {
        let bytes = [kind, 0x01, 0x00, 0x22, 0x00, 0x00, 0x00];
        assert!(
            matches!(
                QmiMessage::decode(&bytes),
                Err(BridgeError::Malformed { .. })
            ),
            "type {kind}"
        );
    }
}

#[test]
fn bytes_after_the_tlv_area_are_malformed() -> TestResult {
    let mut bytes = golden("RESP_DMS_GET_MODEL")?;
    let clean_len = bytes.len().saturating_sub(QMI_HEADER_LEN);
    assert_eq!(QmiMessage::decode(&bytes)?.tlvs.len(), clean_len);
    for extra in [&[0x00][..], &[0xDE, 0xAD][..]] {
        let mut longer = bytes.clone();
        longer.extend_from_slice(extra);
        assert!(
            matches!(
                QmiMessage::decode(&longer),
                Err(BridgeError::Malformed { .. })
            ),
            "{} extra bytes",
            extra.len()
        );
    }
    bytes.push(0x00);
    let (transport, shared) = common::FakeTransport::new();
    let mut client = nj_qmi::QmiClient::new(nj_qmi::QmiService::Dms, transport)?;
    common::push(&shared, common::Step::Bytes(bytes));
    assert_eq!(
        client.pump()?,
        nj_qmi::PumpEvent::Dropped(nj_qmi::DropReason::Malformed)
    );
    Ok(())
}

#[test]
fn datagram_longer_than_one_frame_is_refused() {
    let bytes = vec![0_u8; MAX_FRAME_LEN.saturating_add(1)];
    assert!(matches!(
        QmiMessage::decode(&bytes),
        Err(BridgeError::TooLong { .. })
    ));
}

#[test]
fn encoded_messages_decode_back() -> TestResult {
    let frame = encode_message(MessageKind::Indication, 9, 0x0051, &[Tlv::new(0x01, b"x")])?;
    let msg = QmiMessage::decode(frame.bytes())?;
    assert_eq!(msg.kind, MessageKind::Indication);
    assert_eq!(msg.txn, 9);
    assert_eq!(msg.msg_id, 0x0051);
    assert_eq!(TlvList::parse(msg.tlvs)?.get(0x01), Some(&b"x"[..]));
    Ok(())
}

fn fail(e: impl std::fmt::Display) -> TestCaseError {
    TestCaseError::fail(e.to_string())
}

proptest! {
    #[test]
    fn decode_never_panics(bytes in proptest::collection::vec(any::<u8>(), 0..600)) {
        if let Ok(msg) = QmiMessage::decode(&bytes) {
            let _ = TlvList::parse(msg.tlvs);
        }
        let _ = TlvList::parse(&bytes);
    }

    #[test]
    fn tlv_round_trip(
        values in proptest::collection::btree_map(
            any::<u8>(),
            proptest::collection::vec(any::<u8>(), 0..64),
            0..16,
        ),
        txn in any::<u16>(),
        msg_id in any::<u16>(),
    ) {
        let tlvs: Vec<Tlv<'_>> = values.iter().map(|(t, v)| Tlv::new(*t, v)).collect();
        let frame = encode_request(txn, msg_id, &tlvs).map_err(fail)?;
        let msg = QmiMessage::decode(frame.bytes()).map_err(fail)?;
        prop_assert_eq!(msg.kind, MessageKind::Request);
        prop_assert_eq!(msg.txn, txn);
        prop_assert_eq!(msg.msg_id, msg_id);
        let parsed = TlvList::parse(msg.tlvs).map_err(fail)?;
        prop_assert_eq!(parsed.len(), values.len());
        for (t, v) in &values {
            prop_assert_eq!(parsed.get(*t), Some(v.as_slice()));
        }
    }
}
