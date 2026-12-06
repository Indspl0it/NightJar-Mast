//! The SIM facts that the identity concealment read needs: the service table, the scheme that
//! the phone uses, the card status "ready" key and the two requests of the read path.

mod common;

use common::{FakeTransport, TestError, TestResult, echo, golden, golden_tlvs, hex, writes};
use nj_qmi::uim::{
    self, APP_STATE_READY, APP_TYPE_USIM, CardStatus, SUCI_NULL_SCHEME, SuciEffective,
    UST_SERVICE_SUCI_ON_USIM, UST_SERVICE_SUCI_PRIVACY, UimSession, decode_suci_calc_info,
    ust_service_available,
};
use nj_qmi::{QmiClient, QmiService};

#[test]
fn service_numbers_map_to_bits_from_one() {
    // Service 1 is the lowest bit of the first byte, service 8 the highest.
    assert!(ust_service_available(&[0x01], 1));
    assert!(!ust_service_available(&[0x01], 2));
    assert!(ust_service_available(&[0x80], 8));
    // Service 9 is the lowest bit of the second byte.
    assert!(ust_service_available(&[0x00, 0x01], 9));
    assert!(!ust_service_available(&[0x01, 0x00], 9));
}

#[test]
fn the_suci_services_are_bits_three_and_four_of_byte_sixteen() {
    let mut table = [0_u8; 16];
    assert!(!ust_service_available(&table, UST_SERVICE_SUCI_PRIVACY));
    assert!(!ust_service_available(&table, UST_SERVICE_SUCI_ON_USIM));
    if let Some(last) = table.last_mut() {
        *last = 0x08;
    }
    assert!(ust_service_available(&table, UST_SERVICE_SUCI_PRIVACY));
    assert!(!ust_service_available(&table, UST_SERVICE_SUCI_ON_USIM));
    if let Some(last) = table.last_mut() {
        *last = 0x10;
    }
    assert!(!ust_service_available(&table, UST_SERVICE_SUCI_PRIVACY));
    assert!(ust_service_available(&table, UST_SERVICE_SUCI_ON_USIM));
}

#[test]
fn a_service_past_the_end_of_the_table_is_not_available() {
    assert!(!ust_service_available(&[], 1));
    assert!(!ust_service_available(
        &[0xFF; 15],
        UST_SERVICE_SUCI_PRIVACY
    ));
    assert!(!ust_service_available(&[0xFF; 16], 129));
    assert!(!ust_service_available(&[0xFF; 16], u16::MAX));
}

#[test]
fn service_zero_is_never_available() {
    assert!(!ust_service_available(&[0xFF; 32], 0));
}

#[test]
fn the_service_table_file_is_6f38_in_the_usim_directory() {
    let file = uim::ef_ust();
    assert_eq!(file.file_id, 0x6F38);
    assert_eq!(file.path(), &[0x3F00, 0x7FFF]);
}

#[test]
fn the_service_table_read_matches_the_golden_request() -> TestResult {
    let (transport, shared) = FakeTransport::with_responder(echo(golden("RESP_UIM_READ_SUCI")?));
    let mut client = QmiClient::new(QmiService::Uim, transport)?;
    uim::read_transparent(&mut client, UimSession::PrimaryGw, &uim::ef_ust(), 0, 0)?;
    assert_eq!(writes(&shared), vec![golden("REQ_UIM_READ_UST")?]);
    Ok(())
}

#[test]
fn the_card_status_selection_matches_the_golden_request() -> TestResult {
    let ok = hex("0201002e00070002040000000000").ok_or("bad hex")?;
    let (transport, shared) = FakeTransport::with_responder(echo(ok));
    let mut client = QmiClient::new(QmiService::Uim, transport)?;
    let resp = uim::register_card_status(&mut client)?;
    assert!(resp.is_ok());
    assert_eq!(writes(&shared), vec![golden("REQ_UIM_REGISTER_EVENTS")?]);
    Ok(())
}

#[test]
fn a_refused_card_status_selection_is_returned_as_a_failed_response() -> TestResult {
    // Result 1 (failure), error 0x0011.
    let refused = hex("0201002e00070002040001001100").ok_or("bad hex")?;
    let (transport, _shared) = FakeTransport::with_responder(echo(refused));
    let mut client = QmiClient::new(QmiService::Uim, transport)?;
    let resp = uim::register_card_status(&mut client)?;
    assert!(!resp.is_ok());
    Ok(())
}

/// Decodes a settings file.
fn info(bytes: &[u8]) -> Result<uim::SuciCalcInfo, TestError> {
    Ok(decode_suci_calc_info(bytes)?)
}

#[test]
fn the_null_scheme_first_is_the_scheme_in_use() -> TestResult {
    let got = info(&[0xA0, 0x04, 0x00, 0x00, 0x01, 0x01])?.effective();
    assert_eq!(
        got,
        Some(SuciEffective {
            scheme_id: SUCI_NULL_SCHEME,
            key_index: 0,
            key_present: false,
        })
    );
    Ok(())
}

#[test]
fn a_scheme_with_its_key_is_the_scheme_in_use() -> TestResult {
    // Profile A (1) with key index 1, and key 1 of 3 bytes (synthetic).
    let file = [
        0xA0, 0x04, 0x01, 0x01, 0x00, 0x00, 0xA1, 0x08, 0x80, 0x01, 0x01, 0x81, 0x03, 1, 2, 3,
    ];
    let got = info(&file)?.effective();
    assert_eq!(
        got,
        Some(SuciEffective {
            scheme_id: 1,
            key_index: 1,
            key_present: true,
        })
    );
    Ok(())
}

#[test]
fn the_golden_settings_file_gives_profile_a() -> TestResult {
    let tlvs = golden_tlvs("RESP_UIM_READ_SUCI")?;
    let value = tlvs
        .iter()
        .find(|(ty, _)| *ty == uim::READ_RESULT_TLV)
        .map(|(_, v)| v.clone())
        .ok_or("no read result tlv")?;
    // The read result TLV starts with a 16-bit length.
    let data = value.get(2..).ok_or("short read result")?;
    let got = info(data)?.effective();
    assert_eq!(got.map(|e| (e.scheme_id, e.key_present)), Some((1, true)));
    Ok(())
}

#[test]
fn a_scheme_without_a_key_is_skipped() -> TestResult {
    // Profile A first with no key list, then the null scheme.
    let got = info(&[0xA0, 0x04, 0x01, 0x01, 0x00, 0x00])?.effective();
    assert_eq!(got.map(|e| e.scheme_id), Some(SUCI_NULL_SCHEME));
    // Index 3 reaches no position (only one key) and no key has identifier 3: no key serves it.
    let other_index = [
        0xA0, 0x02, 0x01, 0x03, 0xA1, 0x08, 0x80, 0x01, 0x02, 0x81, 0x03, 1, 2, 3,
    ];
    assert_eq!(info(&other_index)?.effective(), None);
    // An empty key does not serve the scheme.
    let empty_key = [
        0xA0, 0x02, 0x01, 0x01, 0xA1, 0x05, 0x80, 0x01, 0x01, 0x81, 0x00,
    ];
    assert_eq!(info(&empty_key)?.effective(), None);
    Ok(())
}

#[test]
fn the_key_index_is_the_position_in_the_key_list_not_the_key_identifier() -> TestResult {
    // Profile A with key index 1. The only key has identifier 7 (synthetic): the identifier
    // differs from the position. The scheme is in use, and the null scheme behind it is not.
    let file = [
        0xA0, 0x04, 0x01, 0x01, 0x00, 0x00, 0xA1, 0x08, 0x80, 0x01, 0x07, 0x81, 0x03, 1, 2, 3,
    ];
    let got = info(&file)?.effective();
    assert_eq!(
        got,
        Some(SuciEffective {
            scheme_id: 1,
            key_index: 1,
            key_present: true,
        })
    );
    // Index 2 reaches the second key by position, although no key has identifier 2.
    let second = [
        0xA0, 0x04, 0x02, 0x02, 0x00, 0x00, 0xA1, 0x0E, 0x80, 0x01, 0x07, 0x81, 0x03, 1, 2, 3,
        0x80, 0x01, 0x09, 0x81, 0x01, 0x44,
    ];
    let got = info(&second)?.effective();
    assert_eq!(got.map(|e| (e.scheme_id, e.key_present)), Some((2, true)));
    Ok(())
}

#[test]
fn a_key_that_the_position_does_not_reach_is_found_by_identifier() -> TestResult {
    // Index 9 is past the one key, and the key has identifier 9.
    let file = [
        0xA0, 0x02, 0x02, 0x09, 0xA1, 0x06, 0x80, 0x01, 0x09, 0x81, 0x01, 0x42,
    ];
    let got = info(&file)?.effective();
    assert_eq!(got.map(|e| (e.scheme_id, e.key_present)), Some((2, true)));
    Ok(())
}

#[test]
fn a_key_index_of_zero_reaches_no_position() -> TestResult {
    // Index 0 has no position. No key has identifier 0, so the scheme has no key.
    let file = [
        0xA0, 0x04, 0x01, 0x00, 0x00, 0x00, 0xA1, 0x06, 0x80, 0x01, 0x01, 0x81, 0x01, 0x42,
    ];
    let got = info(&file)?.effective();
    assert_eq!(got.map(|e| e.scheme_id), Some(SUCI_NULL_SCHEME));
    Ok(())
}

#[test]
fn an_empty_key_at_the_position_falls_back_to_a_key_with_that_identifier() -> TestResult {
    // Position 1 holds an empty key. The second key has identifier 1 and is not empty.
    let file = [
        0xA0, 0x02, 0x01, 0x01, 0xA1, 0x0B, 0x80, 0x01, 0x05, 0x81, 0x00, 0x80, 0x01, 0x01, 0x81,
        0x01, 0x42,
    ];
    let got = info(&file)?.effective();
    assert_eq!(got.map(|e| (e.scheme_id, e.key_present)), Some((1, true)));
    Ok(())
}

#[test]
fn an_operator_scheme_with_a_key_counts() -> TestResult {
    let file = [
        0xA0, 0x02, 0x0C, 0x05, 0xA1, 0x06, 0x80, 0x01, 0x05, 0x81, 0x01, 0x42,
    ];
    let got = info(&file)?.effective();
    assert_eq!(got.map(|e| (e.scheme_id, e.key_index)), Some((0x0C, 5)));
    Ok(())
}

#[test]
fn an_empty_or_padded_file_has_no_scheme_in_use() -> TestResult {
    for file in [&[][..], &[0xFF, 0xFF][..], &[0xA0, 0x00][..]] {
        let parsed = info(file)?;
        assert_eq!(parsed.effective(), None);
        // The older helper keeps its meaning: an empty list allows no protection.
        assert!(parsed.null_scheme_only());
    }
    Ok(())
}

/// The value of the golden card status TLV.
fn golden_status_value() -> Result<Vec<u8>, TestError> {
    golden_tlvs("RESP_UIM_CARD_STATUS")?
        .into_iter()
        .find(|(ty, _)| *ty == uim::CARD_STATUS_TLV)
        .map(|(_, v)| v)
        .ok_or_else(|| "no card status tlv".into())
}

#[test]
fn only_the_first_subscription_has_a_session_in_the_golden_status() -> TestResult {
    let status = CardStatus::decode(&golden_status_value()?)?;
    assert_eq!(status.session_index(0), Some(0));
    assert_eq!(status.session_index(1), None);
    assert_eq!(status.session_index(2), None);
    Ok(())
}

#[test]
fn a_ready_usim_gives_a_key_with_the_session_card_and_application_id() -> TestResult {
    let status = CardStatus::decode(&golden_status_value()?)?;
    let key = status.usim_ready_key(0).ok_or("no key")?;
    // Session index 0, card 0, then the 7 bytes of the application ID.
    assert_eq!(
        key,
        vec![0x00, 0x00, 0x00, 0xA0, 0x00, 0x00, 0x00, 0x87, 0x10, 0x02]
    );
    // The second subscription has no session, so no key, although a USIM is ready.
    assert_eq!(status.usim_ready_key(1), None);
    assert_eq!(status.usim_ready_key(7), None);
    Ok(())
}

#[test]
fn an_application_that_is_not_ready_or_not_a_usim_gives_no_key() -> TestResult {
    // Header: four indexes (8 bytes) and the card count (1), then the card (5 bytes) and the
    // application count (1). The application type and state follow.
    const TYPE_AT: usize = 15;
    const STATE_AT: usize = 16;
    let mut not_ready = golden_status_value()?;
    *not_ready.get_mut(STATE_AT).ok_or("short status")? = APP_STATE_READY.wrapping_sub(4);
    assert_eq!(CardStatus::decode(&not_ready)?.usim_ready_key(0), None);
    let mut other_type = golden_status_value()?;
    *other_type.get_mut(TYPE_AT).ok_or("short status")? = APP_TYPE_USIM.wrapping_add(2);
    assert_eq!(CardStatus::decode(&other_type)?.usim_ready_key(0), None);
    Ok(())
}

/// One synthetic application: type, state, perso state, 2 perso counters, unblock counter, then
/// the application ID, the "replaces PIN1" byte, the PIN1 state and 5 PIN bytes.
fn app_bytes(app_type: u8, app_state: u8, aid: &[u8]) -> Vec<u8> {
    let mut out = vec![
        app_type,
        app_state,
        0,
        0,
        0,
        0,
        u8::try_from(aid.len()).unwrap_or(0),
    ];
    out.extend_from_slice(aid);
    out.extend_from_slice(&[0, 0, 0, 0, 0, 0, 0]);
    out
}

/// A synthetic card status: `(primary index, secondary index)` and the cards, each a list of
/// applications.
fn status_bytes(primary: u16, secondary: u16, cards: &[Vec<Vec<u8>>]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&primary.to_le_bytes());
    out.extend_from_slice(&[0xFF, 0xFF]);
    out.extend_from_slice(&secondary.to_le_bytes());
    out.extend_from_slice(&[0xFF, 0xFF]);
    out.push(u8::try_from(cards.len()).unwrap_or(0));
    for apps in cards {
        out.extend_from_slice(&[1, 0, 0, 0, 0]);
        out.push(u8::try_from(apps.len()).unwrap_or(0));
        for app in apps {
            out.extend_from_slice(app);
        }
    }
    out
}

#[test]
fn the_key_follows_the_application_that_the_session_index_points_to() -> TestResult {
    let usim_a = app_bytes(APP_TYPE_USIM, APP_STATE_READY, &[0xA0, 0x01]);
    let usim_b = app_bytes(APP_TYPE_USIM, APP_STATE_READY, &[0xA0, 0x02]);
    // Subscription 0 points to card 0 application 0, subscription 1 to card 1 application 0.
    let status = CardStatus::decode(&status_bytes(
        0x0000,
        0x0100,
        &[vec![usim_a.clone()], vec![usim_b.clone()]],
    ))?;
    assert_eq!(
        status.usim_ready_key(0),
        Some(vec![0x00, 0x00, 0x00, 0xA0, 0x01])
    );
    assert_eq!(
        status.usim_ready_key(1),
        Some(vec![0x00, 0x01, 0x01, 0xA0, 0x02])
    );
    // A SIM change on card 1 (another application ID) leaves the key of subscription 0 as it was.
    let usim_c = app_bytes(APP_TYPE_USIM, APP_STATE_READY, &[0xA0, 0x03]);
    let changed = CardStatus::decode(&status_bytes(0x0000, 0x0100, &[vec![usim_a], vec![usim_c]]))?;
    assert_eq!(changed.usim_ready_key(0), status.usim_ready_key(0));
    assert_ne!(changed.usim_ready_key(1), status.usim_ready_key(1));
    Ok(())
}

#[test]
fn an_application_of_another_subscription_does_not_make_this_one_ready() -> TestResult {
    let usim = app_bytes(APP_TYPE_USIM, APP_STATE_READY, &[0xA0, 0x01]);
    let detected = app_bytes(
        APP_TYPE_USIM,
        APP_STATE_READY.wrapping_sub(4),
        &[0xA0, 0x02],
    );
    // Subscription 0 points to the second application of card 0, which is not ready. The first
    // application is a ready USIM that belongs to nobody here.
    let status = CardStatus::decode(&status_bytes(0x0001, 0xFFFF, &[vec![usim, detected]]))?;
    assert_eq!(status.usim_ready_key(0), None);
    Ok(())
}

#[test]
fn a_session_index_that_points_to_no_card_or_application_gives_no_key() -> TestResult {
    let usim = app_bytes(APP_TYPE_USIM, APP_STATE_READY, &[0xA0, 0x01]);
    let status = CardStatus::decode(&status_bytes(0x0200, 0x0005, &[vec![usim]]))?;
    assert_eq!(status.usim_ready_key(0), None);
    assert_eq!(status.usim_ready_key(1), None);
    Ok(())
}

#[test]
fn a_card_status_with_no_card_gives_no_key() -> TestResult {
    let mut value = vec![0_u8; 2];
    value.extend_from_slice(&[0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF]);
    value.push(0);
    let status = CardStatus::decode(&value)?;
    assert_eq!(status.usim_ready_key(0), None);
    assert!(status.session_index(0).is_some());
    Ok(())
}
