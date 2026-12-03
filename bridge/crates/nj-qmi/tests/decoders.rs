//! UIM file reads and card status, VOICE call states, PDC read requests and the NAS decoders,
//! against recorded frames and broken input.

mod common;

use std::sync::{Arc, Mutex};

use common::{
    FakeTransport, Shared, Step, TestError, TestResult, echo, err_of, golden, golden_tlvs, hold,
    push, request_msg_id, request_txn, with_txn, writes,
};
use nj_core::{BridgeError, QmiIndication, RecordTime};
use nj_qmi::catalog::UIM_READ_TRANSPARENT;
use nj_qmi::uim::{
    self, CardStatus, ReadResult, UimFile, UimSession, decode_hplmn_wact, decode_plmn,
    decode_suci_calc_info,
};
use nj_qmi::voice::CallState;
use nj_qmi::{PumpEvent, QmiClient, QmiError, QmiService, nas, pdc, voice};
use proptest::prelude::*;

type Modem = (QmiClient<FakeTransport>, Arc<Mutex<Shared>>);

/// A client whose fake modem answers every request with golden frame `reply`.
fn modem(service: QmiService, reply: &str) -> Result<Modem, TestError> {
    let (transport, shared) = FakeTransport::with_responder(echo(golden(reply)?));
    Ok((QmiClient::new(service, transport)?, shared))
}

/// A client whose fake modem sends only what the test queues.
fn quiet(service: QmiService) -> Result<Modem, TestError> {
    let (transport, shared) = FakeTransport::new();
    Ok((QmiClient::new(service, transport)?, shared))
}

#[test]
fn home_plmn_file_read_and_decode() -> TestResult {
    let (mut client, shared) = modem(QmiService::Uim, "RESP_UIM_READ_HPLMN")?;
    let file = uim::ef_hplmn_wact();
    let resp = uim::read_transparent(&mut client, UimSession::PrimaryGw, &file, 0, 0)?;
    assert_eq!(writes(&shared), vec![golden("REQ_UIM_READ_HPLMN")?]);
    let read = ReadResult::from_response(&resp)?;
    assert_eq!(read.status_words, Some((0x90, 0x00)));
    let list = decode_hplmn_wact(&read.data)?;
    assert_eq!(list.invalid, 0);
    assert_eq!(list.entries.len(), 1);
    let home = list.entries.first().ok_or("no entry")?;
    assert_eq!((home.mcc, home.mnc, home.mnc_digits), (1, 1, 2));
    assert_eq!(home.act, 0x4880);
    assert!(home.has_eutran());
    assert!(home.has_ngran());
    assert!(home.has_gsm());
    assert!(!home.has_utran());
    Ok(())
}

#[test]
fn record_read_request_matches_the_reference() -> TestResult {
    // The golden set has no READ_RECORD response. The fake modem answers with the read
    // response body (same TLVs: result, status words, read result) under the message ID and
    // transaction ID of the request. A reply with the READ_TRANSPARENT ID (0x20) is not an
    // answer to READ_RECORD (0x21), so the client would wait until its timeout.
    let reply = golden("RESP_UIM_READ_HPLMN")?;
    let (transport, shared) = FakeTransport::with_responder(Box::new(move |req: &[u8]| {
        match (request_txn(req), request_msg_id(req)) {
            (Some(txn), Some(msg_id)) => {
                let mut frame = with_txn(&reply, txn);
                let [lo, hi] = msg_id.to_le_bytes();
                if let Some(byte) = frame.get_mut(3) {
                    *byte = lo;
                }
                if let Some(byte) = frame.get_mut(4) {
                    *byte = hi;
                }
                vec![Step::Bytes(frame)]
            }
            _ => Vec::new(),
        }
    }));
    let mut client = QmiClient::new(QmiService::Uim, transport)?;
    let file = uim::ef_hplmn_wact();
    let resp = uim::read_record(&mut client, UimSession::PrimaryGw, &file, 2, 0)?;
    assert_eq!(writes(&shared), vec![golden("REQ_UIM_READ_RECORD")?]);
    let read = ReadResult::from_response(&resp)?;
    assert_eq!(read.status_words, Some((0x90, 0x00)));
    Ok(())
}

#[test]
fn suci_file_read_and_decode() -> TestResult {
    let (mut client, shared) = modem(QmiService::Uim, "RESP_UIM_READ_SUCI")?;
    let file = uim::ef_suci_calc_info();
    let resp = uim::read_transparent(&mut client, UimSession::PrimaryGw, &file, 0, 0)?;
    assert_eq!(writes(&shared), vec![golden("REQ_UIM_READ_SUCI")?]);
    let read = ReadResult::from_response(&resp)?;
    let info = decode_suci_calc_info(&read.data)?;
    assert_eq!(info.schemes, vec![(1, 1), (0, 0)]);
    assert_eq!(info.keys, vec![(1, vec![0x11; 32])]);
    assert!(!info.null_scheme_only());
    Ok(())
}

#[test]
fn suci_null_scheme_only_cases() -> TestResult {
    assert!(decode_suci_calc_info(&[])?.null_scheme_only());
    assert!(decode_suci_calc_info(&[0xA0, 0x02, 0x00, 0x00])?.null_scheme_only());
    assert!(decode_suci_calc_info(&[0xFF, 0xFF, 0xFF])?.null_scheme_only());
    assert!(!decode_suci_calc_info(&[0xA0, 0x02, 0x02, 0x01])?.null_scheme_only());
    Ok(())
}

#[test]
fn suci_long_length_forms_and_unknown_tags() -> TestResult {
    // Unknown tag 0x99 with a 0x81 length, then the scheme list with a 0x82 length.
    let data = [0x99, 0x81, 0x01, 0xEE, 0xA0, 0x82, 0x00, 0x02, 0x01, 0x03];
    let info = decode_suci_calc_info(&data)?;
    assert_eq!(info.schemes, vec![(1, 3)]);
    Ok(())
}

#[test]
fn suci_broken_input_is_refused() {
    let cases: [&[u8]; 6] = [
        // Odd scheme list.
        &[0xA0, 0x03, 0x01, 0x00, 0x00],
        // Length past the end.
        &[0xA0, 0x05, 0x01, 0x00],
        // No length.
        &[0xA0],
        // Unsupported length form.
        &[0xA0, 0x83, 0x00, 0x00, 0x02],
        // Key without identifier.
        &[0xA1, 0x03, 0x81, 0x01, 0xAA],
        // Identifier longer than 1 byte.
        &[0xA1, 0x05, 0x80, 0x02, 0x01, 0x02, 0x00],
    ];
    for data in cases {
        let refused = decode_suci_calc_info(data).is_err_and(|e| e.is_input_error());
        assert!(refused, "{data:02x?}");
    }
}

#[test]
fn plmn_digits_decode() {
    assert_eq!(decode_plmn([0x00, 0xF1, 0x10]), Some((1, 1, 2)));
    assert_eq!(decode_plmn([0x00, 0x11, 0x00]), Some((1, 1, 3)));
    assert_eq!(decode_plmn([0x0A, 0xF1, 0x10]), None);
    assert_eq!(decode_plmn([0x00, 0xE1, 0x10]), None);
    assert_eq!(decode_plmn([0x00, 0xF1, 0xF0]), None);
}

#[test]
fn home_plmn_file_edge_cases() -> TestResult {
    assert!(decode_hplmn_wact(&[])?.entries.is_empty());
    assert!(matches!(
        decode_hplmn_wact(&[0x00, 0xF1, 0x10, 0x40]),
        Err(BridgeError::Malformed { .. })
    ));
    // An unused entry, an entry with a bad digit, then 001-001 with GSM.
    let data = [
        0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x0A, 0xF1, 0x10, 0x40, 0x00, 0x00, 0x11, 0x00, 0x00, 0x80,
    ];
    let list = decode_hplmn_wact(&data)?;
    assert_eq!(list.invalid, 1);
    assert_eq!(list.entries.len(), 1);
    let entry = list.entries.first().ok_or("no entry")?;
    assert_eq!(entry.mnc_digits, 3);
    assert!(entry.has_gsm());
    Ok(())
}

#[test]
fn read_result_edge_cases() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Uim)?;
    let cases: [(&[u8], bool); 4] = [
        // Length field 4, only 2 bytes.
        (&[0x11, 0x04, 0x00, 0x04, 0x00, 0xAA, 0xBB], false),
        // Bytes after the data.
        (&[0x11, 0x04, 0x00, 0x01, 0x00, 0xAA, 0xBB], false),
        // Card result of 1 byte.
        (
            &[0x11, 0x02, 0x00, 0x00, 0x00, 0x10, 0x01, 0x00, 0x90],
            false,
        ),
        // Empty read without card result.
        (&[0x11, 0x02, 0x00, 0x00, 0x00], true),
    ];
    for (i, (extra, ok)) in cases.iter().enumerate() {
        let txn = client.send(UIM_READ_TRANSPARENT, &[])?;
        let mut area = vec![0x02, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00];
        area.extend_from_slice(extra);
        let mut frame = vec![0x02];
        frame.extend_from_slice(&txn.to_le_bytes());
        frame.extend_from_slice(&0x0020_u16.to_le_bytes());
        frame.extend_from_slice(&u16::try_from(area.len())?.to_le_bytes());
        frame.extend_from_slice(&area);
        push(&shared, Step::Bytes(frame));
        let resp = client.wait(txn)?;
        let read = ReadResult::from_response(&resp);
        assert_eq!(read.is_ok(), *ok, "case {i}");
        if let Ok(read) = read {
            assert!(read.data.is_empty());
            assert_eq!(read.status_words, None);
        }
    }
    Ok(())
}

#[test]
fn card_status_decode() -> TestResult {
    let (mut client, _shared) = modem(QmiService::Uim, "RESP_UIM_CARD_STATUS")?;
    let resp = uim::get_card_status(&mut client)?;
    let status = CardStatus::from_response(&resp)?;
    assert_eq!(status.index_gw_primary, 0x0000);
    assert_eq!(status.index_gw_secondary, 0xFFFF);
    assert_eq!(status.cards.len(), 1);
    let card = status.cards.first().ok_or("no card")?;
    assert_eq!(card.card_state, 1);
    assert_eq!(card.apps.len(), 1);
    let app = card.apps.first().ok_or("no app")?;
    assert_eq!(app.app_type, 2);
    assert_eq!(app.app_state, 7);
    assert_eq!(app.aid, vec![0xA0, 0x00, 0x00, 0x00, 0x87, 0x10, 0x02]);
    assert_eq!(app.pin1_state, 2);
    Ok(())
}

#[test]
fn card_status_every_prefix_is_refused_without_panic() -> TestResult {
    let tlvs = golden_tlvs("RESP_UIM_CARD_STATUS")?;
    let (_, value) = tlvs
        .iter()
        .find(|(t, _)| *t == 0x10)
        .ok_or("no card status tlv")?;
    assert!(CardStatus::decode(value).is_ok());
    for len in 0..value.len() {
        assert!(CardStatus::decode(&value[..len]).is_err(), "len {len}");
    }
    Ok(())
}

#[test]
fn card_status_counts_over_the_limit_are_refused() {
    let mut value = vec![0_u8; 8];
    value.push(200);
    assert!(matches!(
        CardStatus::decode(&value),
        Err(BridgeError::TooLong { .. })
    ));
}

#[test]
fn file_path_and_application_id_limits() -> TestResult {
    assert!(UimFile::new(0x6F07, &[0x3F00; 9]).is_err());
    let file = UimFile::new(0x6F07, &[0x3F00, 0x7FFF])?;
    assert_eq!(file.path(), &[0x3F00, 0x7FFF]);
    let value: [u8; 7] = [0x07, 0x6F, 0x04, 0x00, 0x3F, 0xFF, 0x7F];
    assert_eq!(file.tlv_value(), value);
    assert_eq!(
        UimFile::new(0x2FE2, &[])?.tlv_value(),
        vec![0xE2, 0x2F, 0x00]
    );
    assert!(uim::session_tlv_value(UimSession::CardSlot1, &[0; 17]).is_err());
    assert_eq!(
        uim::session_tlv_value(UimSession::SecondaryGw, &[0xA0, 0x01])?,
        vec![0x02, 0x02, 0xA0, 0x01]
    );
    Ok(())
}

#[test]
fn call_states_from_the_response() -> TestResult {
    let (mut client, shared) = modem(QmiService::Voice, "RESP_VOICE_ALL_CALL_INFO")?;
    let resp = voice::get_all_call_info(&mut client)?;
    let sent = writes(&shared);
    let first = sent.first().ok_or("nothing sent")?;
    assert_eq!(request_msg_id(first), Some(0x002F));
    let calls = voice::call_states(&resp)?;
    assert_eq!(calls.len(), 1);
    let call = calls.first().ok_or("no call")?;
    assert_eq!(call.call_id, 1);
    assert_eq!(call.state, 3);
    assert_eq!(call.direction, 1);
    assert!(call.is_emergency());
    assert!(!call.multiparty);
    Ok(())
}

#[test]
fn call_states_from_the_indication() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Voice)?;
    let seen: Arc<Mutex<Vec<Vec<CallState>>>> = Arc::new(Mutex::new(Vec::new()));
    let sink = Arc::clone(&seen);
    client.register_indication(
        voice::IND_ALL_CALL_STATUS,
        Box::new(move |ind: &QmiIndication| {
            if let Ok(calls) = voice::call_states_from_indication(ind) {
                hold(&sink).push(calls);
            }
        }),
    )?;
    push(&shared, Step::Bytes(golden("IND_VOICE_ALL_CALL_STATUS")?));
    let PumpEvent::Indication(record) = client.pump()? else {
        return Err("expected an indication".into());
    };
    assert_eq!(record.service, 9);
    let seen = hold(&seen).clone();
    assert_eq!(seen.len(), 1);
    let calls = seen.first().ok_or("no call list")?;
    assert_eq!(calls.len(), 1);
    assert!(calls.first().is_some_and(CallState::is_emergency));
    Ok(())
}

#[test]
fn call_info_edge_cases() -> TestResult {
    assert!(voice::decode_call_info(&[0x00])?.is_empty());
    assert!(voice::decode_call_info(&[]).is_err());
    assert!(matches!(
        voice::decode_call_info(&[0x02, 1, 3, 0, 1, 4, 0, 0]),
        Err(BridgeError::Truncated { .. })
    ));
    assert!(matches!(
        voice::decode_call_info(&[0x01, 1, 3, 0, 1, 4, 0, 0, 0xFF]),
        Err(BridgeError::Malformed { .. })
    ));
    let mut other = QmiIndication::new(RecordTime::received(0));
    other.message_id = 0x0099;
    assert!(matches!(
        voice::call_states_from_indication(&other),
        Err(BridgeError::Unsupported { .. })
    ));
    let mut empty = QmiIndication::new(RecordTime::received(0));
    empty.message_id = voice::IND_ALL_CALL_STATUS;
    assert!(voice::call_states_from_indication(&empty).is_err());
    Ok(())
}

#[test]
fn failed_voice_response_is_an_error() -> TestResult {
    let mut failure = golden("RESP_FAILURE")?;
    // Give the failure frame the GetAllCallInfo message ID.
    if let Some(b) = failure.get_mut(3) {
        *b = 0x2F;
    }
    if let Some(b) = failure.get_mut(4) {
        *b = 0x00;
    }
    let (transport, _shared) = FakeTransport::with_responder(echo(failure));
    let mut client = QmiClient::new(QmiService::Voice, transport)?;
    let resp = voice::get_all_call_info(&mut client)?;
    assert!(matches!(
        voice::call_states(&resp),
        Err(QmiError::Failed {
            service: 9,
            msg_id: 0x002F,
            error: 0x0010
        })
    ));
    Ok(())
}

#[test]
fn pdc_read_requests_carry_the_config_type() -> TestResult {
    let (transport, shared) = FakeTransport::new();
    let mut client = QmiClient::new(QmiService::Pdc, transport)?
        .with_timeout(std::time::Duration::from_millis(5));
    // No answer comes, so both calls time out. Only the written requests matter here.
    let _ = pdc::get_selected_config(&mut client, pdc::ConfigType::Software);
    let _ = pdc::list_configs(&mut client, pdc::ConfigType::Platform);
    let sent = writes(&shared);
    // Type 0, txn 1, GetSelectedConfig, TLV area of 7 bytes: TLV 0x01 = software (1, u32).
    let selected: [u8; 14] = [
        0x00, 0x01, 0x00, 0x22, 0x00, 0x07, 0x00, 0x01, 0x04, 0x00, 0x01, 0x00, 0x00, 0x00,
    ];
    // Type 0, txn 2, ListConfigs, TLV area of 7 bytes: TLV 0x11 = platform (0, u32).
    let list: [u8; 14] = [
        0x00, 0x02, 0x00, 0x24, 0x00, 0x07, 0x00, 0x11, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00,
    ];
    assert_eq!(sent.first().map(Vec::as_slice), Some(&selected[..]));
    assert_eq!(sent.get(1).map(Vec::as_slice), Some(&list[..]));
    Ok(())
}

/// A QMI frame: kind (2 response, 4 indication), transaction, message ID and TLV area.
fn pdc_frame(kind: u8, txn: u16, msg_id: u16, area: &[u8]) -> Vec<u8> {
    let mut out = vec![kind];
    out.extend_from_slice(&txn.to_le_bytes());
    out.extend_from_slice(&msg_id.to_le_bytes());
    out.extend_from_slice(&u16::try_from(area.len()).unwrap_or(0).to_le_bytes());
    out.extend_from_slice(area);
    out
}

/// A fake modem that answers a PDC request with a success response, then an indication with
/// `ind_area` and the same message ID.
fn pdc_modem(ind_area: Vec<u8>) -> Result<Modem, TestError> {
    let (transport, shared) = FakeTransport::with_responder(Box::new(move |req: &[u8]| {
        let txn = request_txn(req).unwrap_or(0);
        let msg_id = request_msg_id(req).unwrap_or(0);
        vec![
            Step::Bytes(pdc_frame(2, txn, msg_id, &[0x02, 4, 0, 0, 0, 0, 0])),
            Step::Bytes(pdc_frame(4, txn, msg_id, &ind_area)),
        ]
    }));
    Ok((QmiClient::new(QmiService::Pdc, transport)?, shared))
}

#[test]
fn pdc_selected_config_waits_for_the_indication() -> TestResult {
    let (mut client, _shared) = pdc_modem(vec![0x01, 2, 0, 0, 0, 0x11, 3, 0, 2, b'a', b'b'])?;
    let selected = pdc::selected_config(&mut client, pdc::ConfigType::Software)?;
    assert_eq!(selected.active, Some(b"ab".to_vec()));
    assert_eq!(selected.pending, None);
    Ok(())
}

#[test]
fn pdc_config_list_waits_for_the_indication() -> TestResult {
    let (mut client, _shared) =
        pdc_modem(vec![0x01, 2, 0, 0, 0, 0x11, 7, 0, 1, 1, 0, 0, 0, 1, b'z'])?;
    let configs = pdc::configs(&mut client, pdc::ConfigType::Software)?;
    assert_eq!(configs.len(), 1);
    assert_eq!(configs.first().map(|c| c.id.clone()), Some(b"z".to_vec()));
    Ok(())
}

#[test]
fn pdc_indication_failure_is_an_error() -> TestResult {
    // Indication result 0x0031 (an example failure code).
    let (mut client, _shared) = pdc_modem(vec![0x01, 2, 0, 0x31, 0x00])?;
    let err = err_of(pdc::selected_config(&mut client, pdc::ConfigType::Software))?;
    assert!(matches!(
        err,
        QmiError::Failed {
            service: 36,
            msg_id: 0x0022,
            error: 0x0031
        }
    ));
    Ok(())
}

#[test]
fn pdc_missing_indication_times_out() -> TestResult {
    let (transport, _shared) = FakeTransport::with_responder(Box::new(move |req: &[u8]| {
        let txn = request_txn(req).unwrap_or(0);
        vec![Step::Bytes(pdc_frame(
            2,
            txn,
            0x0022,
            &[0x02, 4, 0, 0, 0, 0, 0],
        ))]
    }));
    let mut client = QmiClient::new(QmiService::Pdc, transport)?
        .with_timeout(std::time::Duration::from_millis(5));
    let err = err_of(pdc::selected_config(&mut client, pdc::ConfigType::Software))?;
    assert!(matches!(err, QmiError::Timeout { .. }), "{err:?}");
    Ok(())
}

#[test]
fn nas_decoders_refuse_short_values() -> TestResult {
    assert!(nas::ServingSystem::decode(&[1, 1, 1, 2]).is_err());
    assert!(nas::ServingSystem::decode(&[1, 1, 1, 2, 3, 8]).is_err());
    let ss = nas::ServingSystem::decode(&[1, 1, 1, 2, 0])?;
    assert!(ss.radio_interfaces.is_empty());
    assert!(nas::CurrentPlmn::decode(&[1, 0, 1, 0, 5, b'a']).is_err());
    let plmn = nas::CurrentPlmn::decode(&[1, 0, 1, 0, 0])?;
    assert!(plmn.description.is_empty());
    Ok(())
}

proptest! {
    #[test]
    fn decoders_never_panic(bytes in proptest::collection::vec(any::<u8>(), 0..300)) {
        let _ = decode_hplmn_wact(&bytes);
        let _ = decode_suci_calc_info(&bytes);
        let _ = CardStatus::decode(&bytes);
        let _ = voice::decode_call_info(&bytes);
        let _ = nas::ServingSystem::decode(&bytes);
        let _ = nas::CurrentPlmn::decode(&bytes);
        if let Ok(reject) = nas::NetworkReject::decode(&bytes) {
            let counted = reject.unknown_tlvs.saturating_add(reject.malformed_optional);
            prop_assert!(counted <= bytes.len().div_ceil(3));
        }
    }
}

/// An OK response to `msg_id` with only the result TLV.
fn ok_response(msg_id: u16) -> Vec<u8> {
    let [lo, hi] = msg_id.to_le_bytes();
    vec![
        0x02, 0x01, 0x00, lo, hi, 0x07, 0x00, 0x02, 0x04, 0x00, 0, 0, 0, 0,
    ]
}

/// The TLV area of golden frame `name`: the bytes after the 7-byte QMI header.
fn tlv_area(name: &str) -> Result<Vec<u8>, TestError> {
    let frame = golden(name)?;
    Ok(frame.get(7..).ok_or("short golden frame")?.to_vec())
}

#[test]
fn network_reject_registration_sends_the_selection_tlv() -> TestResult {
    let (transport, shared) = FakeTransport::with_responder(echo(ok_response(0x0003)));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    let resp = nas::register_network_reject(&mut client)?;
    assert!(resp.is_ok());
    assert_eq!(
        writes(&shared),
        vec![golden("REQ_NAS_REGISTER_NETWORK_REJECT")?]
    );
    Ok(())
}

#[test]
fn bind_subscription_sends_the_subscription() -> TestResult {
    let (transport, shared) = FakeTransport::with_responder(echo(ok_response(0x0045)));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    assert!(nas::bind_subscription(&mut client, 1)?.is_ok());
    assert_eq!(
        writes(&shared),
        vec![golden("REQ_NAS_BIND_SUBSCRIPTION_SECONDARY")?]
    );
    Ok(())
}

#[test]
fn bind_subscription_for_the_primary_sends_message_0x0045_not_0x0044() -> TestResult {
    let (transport, shared) = FakeTransport::with_responder(echo(ok_response(0x0045)));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    assert!(nas::bind_subscription(&mut client, 0)?.is_ok());
    assert_eq!(
        writes(&shared),
        vec![golden("REQ_NAS_BIND_SUBSCRIPTION_PRIMARY")?]
    );
    // Message 0x0044 is GetPlmnName: it must never carry the binding.
    assert_eq!(nas_bind_message_id(), 0x0045);
    Ok(())
}

fn nas_bind_message_id() -> u16 {
    nj_qmi::catalog::NAS_BIND_SUBSCRIPTION.msg_id()
}

#[test]
fn failure_codes_are_sorted_into_refusal_bug_and_other() {
    use nj_qmi::{FailureKind, classify_failure};
    let table = [
        (0x0047, FailureKind::FirmwareRefuses),
        (0x005E, FailureKind::FirmwareRefuses),
        (0x0001, FailureKind::BridgeBug),
        (0x0011, FailureKind::Other),
        (0x0030, FailureKind::Other),
        (0x0000, FailureKind::Other),
        (0xFFFF, FailureKind::Other),
    ];
    for (code, kind) in table {
        assert_eq!(classify_failure(code), kind, "error code {code:#06x}");
    }
}

#[test]
fn network_reject_registration_failure_is_returned_not_an_error() -> TestResult {
    // A firmware without the indication: result 1, error 0x0011 (missing argument).
    let reply = vec![
        0x02, 0x01, 0x00, 0x03, 0x00, 0x07, 0x00, 0x02, 0x04, 0x00, 1, 0, 0x11, 0,
    ];
    let (transport, _shared) = FakeTransport::with_responder(echo(reply));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    let resp = nas::register_network_reject(&mut client)?;
    assert!(!resp.is_ok());
    assert!(resp.ok().is_err());
    Ok(())
}

#[test]
fn network_reject_indication_golden_frame() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    client.register_indication(nas::IND_NETWORK_REJECT, Box::new(|_: &QmiIndication| {}))?;
    push(&shared, Step::Bytes(golden("IND_NAS_NETWORK_REJECT")?));
    let PumpEvent::Indication(record) = client.pump()? else {
        return Err("expected an indication".into());
    };
    assert_eq!(record.service, 3);
    assert_eq!(record.message_id, nas::IND_NETWORK_REJECT);
    let expected: Vec<u8> = golden_tlvs("IND_NAS_NETWORK_REJECT")?
        .into_iter()
        .flat_map(|(ty, value)| {
            let mut tlv = vec![ty];
            tlv.extend_from_slice(&u16::try_from(value.len()).unwrap_or(0).to_le_bytes());
            tlv.extend(value);
            tlv
        })
        .collect();
    assert_eq!(record.tlvs, expected);
    let reject = nas::NetworkReject::decode(&record.tlvs)?;
    assert_eq!(reject.radio_interface, nas::RadioInterface::Nr5g);
    assert_eq!(reject.service_domain, 2);
    assert_eq!(reject.cause, 15);
    assert_eq!(
        reject.plmn,
        Some(nas::RejectPlmn {
            mcc: 1,
            mnc: 1,
            mnc_three_digits: false
        })
    );
    assert_eq!(reject.csg_id, None);
    assert_eq!(reject.unknown_tlvs, 0);
    assert_eq!(reject.malformed_optional, 0);
    Ok(())
}

#[test]
fn network_reject_skips_and_counts_unknown_tlvs() -> TestResult {
    let reject = nas::NetworkReject::decode(&tlv_area("IND_NAS_NETWORK_REJECT_EXTENDED")?)?;
    assert_eq!(reject.radio_interface, nas::RadioInterface::Lte);
    assert_eq!(reject.service_domain, 3);
    assert_eq!(reject.cause, 7);
    // The PLMN value has one byte more than its fields: the first five bytes decode.
    assert_eq!(
        reject.plmn,
        Some(nas::RejectPlmn {
            mcc: 1,
            mnc: 1,
            mnc_three_digits: true
        })
    );
    assert_eq!(reject.csg_id, Some(0x1234));
    assert_eq!(reject.unknown_tlvs, 1);
    assert_eq!(reject.malformed_optional, 0);
    Ok(())
}

#[test]
fn network_reject_edge_cases() -> TestResult {
    let mandatory = [1u8, 1, 0, 0x08, 2, 1, 0, 2, 3, 1, 0, 9];
    // Only the required TLVs.
    let reject = nas::NetworkReject::decode(&mandatory)?;
    assert_eq!(reject.cause, 9);
    assert_eq!(reject.plmn, None);
    // An unknown radio interface code is kept as Other, never a known type.
    let mut odd = mandatory;
    if let Some(b) = odd.get_mut(3) {
        *b = 0x0D;
    }
    assert_eq!(
        nas::NetworkReject::decode(&odd)?.radio_interface,
        nas::RadioInterface::Other(0x0D)
    );
    // A missing required TLV is an error.
    assert!(matches!(
        nas::NetworkReject::decode(mandatory.get(..8).ok_or("slice")?),
        Err(QmiError::Transport(BridgeError::Malformed { .. }))
    ));
    // A required TLV with two bytes is an error.
    let long_cause = [1u8, 1, 0, 0x08, 2, 1, 0, 2, 3, 2, 0, 9, 9];
    assert!(nas::NetworkReject::decode(&long_cause).is_err());
    // Short optional TLVs are left out and counted.
    let mut short_optional = mandatory.to_vec();
    short_optional.extend_from_slice(&[0x10, 2, 0, 1, 0, 0x11, 3, 0, 1, 2, 3]);
    let reject = nas::NetworkReject::decode(&short_optional)?;
    assert_eq!((reject.plmn, reject.csg_id), (None, None));
    assert_eq!(reject.malformed_optional, 2);
    // A truncated TLV area and a duplicate TLV are errors.
    assert!(nas::NetworkReject::decode(mandatory.get(..11).ok_or("slice")?).is_err());
    let mut duplicate = mandatory.to_vec();
    duplicate.extend_from_slice(&[3, 1, 0, 9]);
    assert!(nas::NetworkReject::decode(&duplicate).is_err());
    assert!(nas::NetworkReject::decode(&[]).is_err());
    Ok(())
}

#[test]
fn system_info_registration_and_read_send_the_reference_requests() -> TestResult {
    let (transport, shared) = FakeTransport::with_responder(echo(ok_response(0x0003)));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    assert!(nas::register_system_info(&mut client)?.is_ok());
    assert_eq!(
        writes(&shared),
        vec![golden("REQ_NAS_REGISTER_SYSTEM_INFO")?]
    );

    let (mut client, shared) = modem(QmiService::Nas, "RESP_NAS_GET_SYSTEM_INFO_GSM")?;
    let resp = nas::get_system_info(&mut client)?;
    assert!(resp.is_ok());
    assert_eq!(writes(&shared), vec![golden("REQ_NAS_GET_SYSTEM_INFO")?]);
    assert_eq!(nas::MSG_GET_SYSTEM_INFO, 0x004D);
    Ok(())
}

#[test]
fn system_info_response_gives_the_2g_cipher_domain() -> TestResult {
    let info = nas::SystemInfoCipher::decode(&tlv_area("RESP_NAS_GET_SYSTEM_INFO_GSM")?)?;
    let gsm = info.gsm.ok_or("no GSM state")?;
    assert_eq!(gsm.service_status, nas::SERVICE_STATUS_AVAILABLE);
    assert_eq!(gsm.registered_domain, Some(nas::SERVICE_DOMAIN_CS_PS));
    assert_eq!(gsm.cipher_domain, Some(nas::SERVICE_DOMAIN_PS));
    assert_eq!(info.wcdma, None);
    // The result TLV is known, not counted.
    assert_eq!(info.unknown_tlvs, 0);
    assert_eq!(info.malformed_optional, 0);
    Ok(())
}

#[test]
fn system_info_indications_golden_frames() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    client.register_indication(nas::IND_SYSTEM_INFO, Box::new(|_: &QmiIndication| {}))?;
    push(
        &shared,
        Step::Bytes(golden("IND_NAS_SYSTEM_INFO_GSM_UNCIPHERED")?),
    );
    let PumpEvent::Indication(record) = client.pump()? else {
        return Err("expected an indication".into());
    };
    assert_eq!(record.message_id, nas::IND_SYSTEM_INFO);
    let expected: Vec<u8> = golden_tlvs("IND_NAS_SYSTEM_INFO_GSM_UNCIPHERED")?
        .into_iter()
        .flat_map(|(ty, value)| {
            let mut tlv = vec![ty];
            tlv.extend_from_slice(&u16::try_from(value.len()).unwrap_or(0).to_le_bytes());
            tlv.extend(value);
            tlv
        })
        .collect();
    assert_eq!(record.tlvs, expected);
    let info = nas::SystemInfoCipher::decode(&record.tlvs)?;
    let gsm = info.gsm.ok_or("no GSM state")?;
    assert_eq!(gsm.registered_domain, Some(nas::SERVICE_DOMAIN_CS_PS));
    assert_eq!(gsm.cipher_domain, Some(nas::SERVICE_DOMAIN_NONE));
    assert_eq!(info.unknown_tlvs, 1, "TLV 0x1C is skipped and counted");

    let wcdma = nas::SystemInfoCipher::decode(&tlv_area("IND_NAS_SYSTEM_INFO_WCDMA")?)?;
    assert_eq!(wcdma.gsm, None);
    let w = wcdma.wcdma.ok_or("no WCDMA state")?;
    assert_eq!(w.registered_domain, Some(nas::SERVICE_DOMAIN_PS));
    assert_eq!(w.cipher_domain, Some(nas::SERVICE_DOMAIN_CS_PS));

    let lte = nas::SystemInfoCipher::decode(&tlv_area("IND_NAS_SYSTEM_INFO_LTE")?)?;
    assert_eq!((lte.gsm, lte.wcdma), (None, None));
    assert_eq!(lte.unknown_tlvs, 1);
    Ok(())
}

#[test]
fn system_info_cipher_edge_cases() -> TestResult {
    // A cipher domain without a service status is not used.
    let only_cipher = [0x22u8, 1, 0, 3];
    assert_eq!(nas::SystemInfoCipher::decode(&only_cipher)?.gsm, None);
    // Empty values are left out and counted; the radio without a status byte is absent.
    let empty = [0x12u8, 0, 0, 0x17, 1, 0, 1, 0x22, 0, 0];
    let info = nas::SystemInfoCipher::decode(&empty)?;
    assert_eq!(info.gsm, None);
    assert_eq!(info.malformed_optional, 3);
    // A domain marked not valid reads as no registered domain.
    let invalid = [0x13u8, 1, 0, 2, 0x18, 2, 0, 0, 2, 0x23, 1, 0, 0];
    let w = nas::SystemInfoCipher::decode(&invalid)?
        .wcdma
        .ok_or("no WCDMA")?;
    assert_eq!(w.registered_domain, None);
    assert_eq!(w.cipher_domain, Some(0));
    // A truncated area and a duplicate TLV are errors.
    assert!(nas::SystemInfoCipher::decode(&[0x22, 5, 0, 1]).is_err());
    assert!(nas::SystemInfoCipher::decode(&[0x22, 1, 0, 1, 0x22, 1, 0, 2]).is_err());
    assert_eq!(
        nas::SystemInfoCipher::decode(&[])?,
        nas::SystemInfoCipher::default()
    );
    // Domain helpers.
    assert!(nas::domain_has_cs(1) && nas::domain_has_cs(3) && !nas::domain_has_cs(2));
    assert!(nas::domain_has_ps(2) && nas::domain_has_ps(3) && !nas::domain_has_ps(1));
    assert!(!nas::domain_has_cs(4) && !nas::domain_has_ps(4) && !nas::domain_has_ps(0));
    Ok(())
}

proptest! {
    #[test]
    fn system_info_cipher_never_panics(area in proptest::collection::vec(any::<u8>(), 0..256)) {
        if let Ok(info) = nas::SystemInfoCipher::decode(&area) {
            prop_assert!(
                info.unknown_tlvs.saturating_add(info.malformed_optional) <= area.len() / 3
            );
        }
    }
}
