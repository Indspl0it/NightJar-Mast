//! The QMI client: read requests against recorded frames, transaction matching, indications,
//! time limits, the transaction limit, a service that leaves, and the refusal of mutating
//! messages.

mod common;

use std::sync::{Arc, Mutex};
use std::time::Duration;

use common::{
    FakeTransport, RECEIVED_NS, Shared, Step, TestError, TestResult, TlvPair, echo, err_of, golden,
    golden_tlvs, hold, lock, push, request_msg_id, request_txn, with_txn, writes,
};
use nj_core::{BridgeError, QmiIndication};
use nj_qmi::catalog::{
    DMS_GET_IDS, DMS_GET_MODEL, DMS_GET_MSISDN, NAS_GET_SERVING_SYSTEM, NAS_GET_SYS_SEL_PREF,
    UIM_GET_CARD_STATUS, VOICE_GET_CALL_INFO, VOICE_GET_CONFIG,
};
use nj_qmi::{
    DEFAULT_TXN_TIMEOUT, DropReason, KNOWN_MUTATING, MAX_INDICATION_HANDLERS, MAX_OUTSTANDING,
    MAX_TXN_TIMEOUT, MIN_TXN_TIMEOUT, PumpEvent, QmiClient, QmiError, QmiResponse, QmiResult,
    QmiService, READ_MESSAGES, ReadMsg, Tlv, dms, nas,
};

const SHORT: Duration = Duration::from_millis(50);

type Modem = (QmiClient<FakeTransport>, Arc<Mutex<Shared>>);

fn tlv_pairs(resp: &QmiResponse) -> Vec<TlvPair> {
    resp.tlvs.iter().map(|(t, v)| (t, v.to_vec())).collect()
}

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
fn a_listening_client_reads_with_no_limit_and_a_waiting_request_reads_to_its_deadline() -> TestResult
{
    let (mut client, shared) = quiet(QmiService::Nas)?;
    // Not a listener: a read keeps the limit of the transport (no limit is set).
    client.pump()?;
    assert!(lock(&shared).limits.is_empty());

    client.set_block_idle(true);
    client.pump()?;
    assert_eq!(lock(&shared).limits.last(), Some(&None));

    // A request that waits for its answer bounds the read by its deadline.
    client.send(NAS_GET_SYS_SEL_PREF, &[])?;
    client.pump()?;
    let last = lock(&shared).limits.last().copied().flatten();
    assert!(last.is_some_and(|limit| limit <= DEFAULT_TXN_TIMEOUT));
    Ok(())
}

#[test]
fn dms_get_model_matches_the_reference() -> TestResult {
    let (mut client, shared) = modem(QmiService::Dms, "RESP_DMS_GET_MODEL")?;
    let resp = dms::get_model(&mut client)?;
    assert_eq!(writes(&shared), vec![golden("REQ_DMS_GET_MODEL")?]);
    assert_eq!(resp.result, QmiResult::Ok);
    assert_eq!(tlv_pairs(&resp), golden_tlvs("RESP_DMS_GET_MODEL")?);
    assert_eq!(dms::text_value(&resp)?, "CPH2649");
    assert_eq!(resp.received_ns, RECEIVED_NS);
    assert_eq!(client.outstanding(), 0);
    Ok(())
}

#[test]
fn dms_get_revision_matches_the_reference() -> TestResult {
    let (mut client, shared) = modem(QmiService::Dms, "RESP_DMS_GET_REVISION")?;
    let resp = dms::get_revision(&mut client)?;
    assert_eq!(writes(&shared), vec![golden("REQ_DMS_GET_REVISION")?]);
    assert!(resp.is_ok());
    assert_eq!(tlv_pairs(&resp), golden_tlvs("RESP_DMS_GET_REVISION")?);
    assert_eq!(dms::text_value(&resp)?, "SYNTHETIC.MPSS.REV.1");
    Ok(())
}

#[test]
fn nas_get_serving_system_matches_the_reference() -> TestResult {
    let (mut client, shared) = modem(QmiService::Nas, "RESP_NAS_GET_SERVING_SYSTEM")?;
    let resp = nas::get_serving_system(&mut client)?;
    assert_eq!(writes(&shared), vec![golden("REQ_NAS_GET_SERVING_SYSTEM")?]);
    assert!(resp.is_ok());
    assert_eq!(
        tlv_pairs(&resp),
        golden_tlvs("RESP_NAS_GET_SERVING_SYSTEM")?
    );
    let (ss, plmn) = nas::serving_system(&resp)?;
    assert_eq!(ss.registration_state, 1);
    assert_eq!(ss.selected_network, 2);
    assert_eq!(ss.radio_interfaces, vec![0x08]);
    let plmn = plmn.ok_or("no current plmn")?;
    assert_eq!((plmn.mcc, plmn.mnc), (1, 1));
    assert_eq!(plmn.description, b"Test");
    Ok(())
}

#[test]
fn nas_get_sys_sel_pref_matches_the_reference() -> TestResult {
    let (mut client, shared) = modem(QmiService::Nas, "RESP_NAS_GET_SYS_SEL_PREF")?;
    let resp = nas::get_sys_sel_pref(&mut client)?;
    assert_eq!(writes(&shared), vec![golden("REQ_NAS_GET_SYS_SEL_PREF")?]);
    assert!(resp.is_ok());
    assert_eq!(tlv_pairs(&resp), golden_tlvs("RESP_NAS_GET_SYS_SEL_PREF")?);
    Ok(())
}

#[test]
fn failure_result_is_returned_and_maps_to_failed() -> TestResult {
    let (mut client, _shared) = modem(QmiService::Nas, "RESP_FAILURE")?;
    let resp = client.request(NAS_GET_SERVING_SYSTEM, &[])?;
    assert_eq!(resp.result, QmiResult::Failed { error: 0x0010 });
    assert!(matches!(
        resp.ok(),
        Err(QmiError::Failed {
            service: 3,
            msg_id: 0x0024,
            error: 0x0010
        })
    ));
    assert!(matches!(
        nas::serving_system(&resp),
        Err(QmiError::Failed { .. })
    ));
    Ok(())
}

#[test]
fn transaction_ids_count_up_per_client() -> TestResult {
    let (mut client, shared) = modem(QmiService::Dms, "RESP_DMS_GET_MODEL")?;
    client.request(DMS_GET_MODEL, &[])?;
    client.request(DMS_GET_MODEL, &[])?;
    let txns: Vec<u16> = writes(&shared)
        .iter()
        .filter_map(|w| request_txn(w.as_slice()))
        .collect();
    assert_eq!(txns, vec![1, 2]);
    Ok(())
}

#[test]
fn response_with_another_txn_or_msg_id_is_dropped() -> TestResult {
    let reply = golden("RESP_NAS_GET_SERVING_SYSTEM")?;
    let wrong_msg = golden("RESP_NAS_GET_SYS_SEL_PREF")?;
    let (transport, _shared) = FakeTransport::with_responder(Box::new(move |req: &[u8]| {
        let txn = request_txn(req).unwrap_or(0);
        vec![
            Step::Bytes(with_txn(&reply, txn.wrapping_add(100))),
            Step::Bytes(with_txn(&wrong_msg, txn)),
            Step::Bytes(with_txn(&reply, txn)),
        ]
    }));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    let resp = client.request(NAS_GET_SERVING_SYSTEM, &[])?;
    assert_eq!(resp.msg_id, 0x0024);
    assert_eq!(resp.txn, 1);
    assert_eq!(client.drops().stale, 1);
    assert_eq!(client.drops().mismatched, 1);
    assert_eq!(client.drops().total(), 2);
    Ok(())
}

#[test]
fn pipelined_responses_out_of_order_reach_their_callers() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let a = client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    let b = client.send(NAS_GET_SYS_SEL_PREF, &[])?;
    let c = client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    assert_eq!(client.outstanding(), 3);
    let ss = golden("RESP_NAS_GET_SERVING_SYSTEM")?;
    let pref = golden("RESP_NAS_GET_SYS_SEL_PREF")?;
    push(&shared, Step::Bytes(with_txn(&ss, c)));
    push(&shared, Step::Bytes(with_txn(&ss, a)));
    push(&shared, Step::Bytes(with_txn(&pref, b)));
    assert_eq!(client.wait(b)?.msg_id, 0x0034);
    assert_eq!(client.wait(a)?.txn, a);
    assert_eq!(client.wait(c)?.txn, c);
    assert_eq!(client.outstanding(), 0);
    assert!(matches!(client.wait(a), Err(QmiError::UnknownTxn { .. })));
    Ok(())
}

#[test]
fn duplicate_response_is_dropped() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let txn = client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    let reply = with_txn(&golden("RESP_NAS_GET_SERVING_SYSTEM")?, txn);
    push(&shared, Step::Bytes(reply.clone()));
    push(&shared, Step::Bytes(reply.clone()));
    assert_eq!(
        client.pump()?,
        PumpEvent::Response {
            txn,
            msg_id: 0x0024
        }
    );
    assert_eq!(client.pump()?, PumpEvent::Dropped(DropReason::Duplicate));
    client.wait(txn)?;
    push(&shared, Step::Bytes(reply));
    assert_eq!(client.pump()?, PumpEvent::Dropped(DropReason::Stale));
    Ok(())
}

#[test]
fn malformed_response_for_an_outstanding_txn_fails_the_call() -> TestResult {
    // Header for txn 1, GetServingSystem, with a TLV area that has no result TLV.
    let no_result = vec![
        0x02, 0x01, 0x00, 0x24, 0x00, 0x04, 0x00, 0x01, 0x01, 0x00, 0x00,
    ];
    let (transport, _shared) = FakeTransport::with_responder(echo(no_result));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    let err = err_of(client.request(NAS_GET_SERVING_SYSTEM, &[]))?;
    assert!(matches!(
        err,
        QmiError::Transport(BridgeError::Malformed { .. })
    ));
    assert_eq!(client.drops().malformed, 1);
    assert_eq!(client.outstanding(), 0);
    Ok(())
}

#[test]
fn malformed_and_unexpected_frames_are_dropped_and_counted() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let short = vec![0x02, 0x01];
    let bad_type = vec![0x07, 0x01, 0x00, 0x24, 0x00, 0x00, 0x00];
    let bad_tlv = vec![0x04, 0x01, 0x00, 0x24, 0x00, 0x02, 0x00, 0x01, 0x05];
    push(&shared, Step::Bytes(short));
    push(&shared, Step::Bytes(bad_type));
    push(&shared, Step::Bytes(bad_tlv));
    push(&shared, Step::Bytes(golden("REQ_NAS_GET_SERVING_SYSTEM")?));
    for _ in 0..3 {
        assert_eq!(client.pump()?, PumpEvent::Dropped(DropReason::Malformed));
    }
    assert_eq!(
        client.pump()?,
        PumpEvent::Dropped(DropReason::UnexpectedKind)
    );
    assert_eq!(client.pump()?, PumpEvent::Idle);
    assert_eq!(client.drops().malformed, 3);
    assert_eq!(client.drops().unexpected_kind, 1);
    Ok(())
}

#[test]
fn indication_goes_to_its_handler_and_is_emitted() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let seen: Arc<Mutex<Vec<QmiIndication>>> = Arc::new(Mutex::new(Vec::new()));
    let sink = Arc::clone(&seen);
    client.register_indication(
        nas::IND_SERVING_SYSTEM,
        Box::new(move |ind: &QmiIndication| hold(&sink).push(ind.clone())),
    )?;
    push(&shared, Step::Bytes(golden("IND_NAS_SERVING_SYSTEM")?));
    let PumpEvent::Indication(record) = client.pump()? else {
        return Err("expected an indication".into());
    };
    assert_eq!(record.service, 3);
    assert_eq!(record.message_id, 0x0024);
    assert_eq!(record.txn, 7);
    let tlvs: [u8; 8] = [0x01, 0x05, 0x00, 0x02, 0x00, 0x00, 0x02, 0x00];
    assert_eq!(record.tlvs, tlvs);
    assert_eq!(record.time.received_ns, RECEIVED_NS);
    assert_eq!(record.time.modem_ts, None);
    assert_eq!(hold(&seen).as_slice(), &[record]);
    Ok(())
}

#[test]
fn indication_during_a_wait_reaches_its_handler() -> TestResult {
    let ind = golden("IND_NAS_SERVING_SYSTEM")?;
    let reply = golden("RESP_NAS_GET_SERVING_SYSTEM")?;
    let (transport, _shared) = FakeTransport::with_responder(Box::new(move |req: &[u8]| {
        let txn = request_txn(req).unwrap_or(0);
        vec![Step::Bytes(ind.clone()), Step::Bytes(with_txn(&reply, txn))]
    }));
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    let count = Arc::new(Mutex::new(0_u32));
    let sink = Arc::clone(&count);
    client.register_indication(
        nas::IND_SERVING_SYSTEM,
        Box::new(move |_: &QmiIndication| {
            let mut n = hold(&sink);
            *n = n.saturating_add(1);
        }),
    )?;
    assert!(client.request(NAS_GET_SERVING_SYSTEM, &[])?.is_ok());
    assert_eq!(*hold(&count), 1);
    Ok(())
}

#[test]
fn indication_without_handler_is_dropped() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    push(&shared, Step::Bytes(golden("IND_NAS_SERVING_SYSTEM")?));
    assert_eq!(client.pump()?, PumpEvent::Dropped(DropReason::Unhandled));
    assert_eq!(client.drops().unhandled, 1);
    Ok(())
}

#[test]
fn handlers_replace_unregister_and_are_bounded() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let hits = Arc::new(Mutex::new(Vec::<&'static str>::new()));
    let first = Arc::clone(&hits);
    let second = Arc::clone(&hits);
    client.register_indication(
        0x0024,
        Box::new(move |_: &QmiIndication| hold(&first).push("first")),
    )?;
    client.register_indication(
        0x0024,
        Box::new(move |_: &QmiIndication| hold(&second).push("second")),
    )?;
    push(&shared, Step::Bytes(golden("IND_NAS_SERVING_SYSTEM")?));
    client.pump()?;
    assert_eq!(hold(&hits).as_slice(), &["second"]);

    assert!(client.unregister_indication(0x0024));
    assert!(!client.unregister_indication(0x0024));

    for id in 0..u16::try_from(MAX_INDICATION_HANDLERS)? {
        client.register_indication(id, Box::new(|_: &QmiIndication| {}))?;
    }
    assert!(matches!(
        client.register_indication(0x7000, Box::new(|_: &QmiIndication| {})),
        Err(QmiError::TooManyHandlers { .. })
    ));
    client.register_indication(0, Box::new(|_: &QmiIndication| {}))?;
    Ok(())
}

#[test]
fn no_response_times_out_and_frees_the_slot() -> TestResult {
    let (transport, shared) = FakeTransport::new();
    let mut client = QmiClient::new(QmiService::Dms, transport)?.with_timeout(SHORT);
    let err = err_of(client.request(DMS_GET_MODEL, &[]))?;
    assert!(matches!(
        err,
        QmiError::Timeout {
            service: 2,
            msg_id: 0x0022,
            limit_ms: 50
        }
    ));
    assert_eq!(client.outstanding(), 0);
    let late = with_txn(&golden("RESP_DMS_GET_MODEL")?, 1);
    push(&shared, Step::Bytes(late));
    assert_eq!(client.pump()?, PumpEvent::Dropped(DropReason::Stale));
    Ok(())
}

#[test]
fn default_timeout_is_three_seconds_and_limits_are_kept() -> TestResult {
    const { assert!(DEFAULT_TXN_TIMEOUT.as_secs() == 3) };
    let (client, _shared) = quiet(QmiService::Dms)?;
    assert_eq!(client.timeout(), DEFAULT_TXN_TIMEOUT);
    let client = client.with_timeout(Duration::ZERO);
    assert_eq!(client.timeout(), MIN_TXN_TIMEOUT);
    let client = client.with_timeout(Duration::from_secs(3600));
    assert_eq!(client.timeout(), MAX_TXN_TIMEOUT);
    Ok(())
}

#[test]
fn sixty_four_outstanding_per_service_then_busy() -> TestResult {
    const { assert!(MAX_OUTSTANDING == 64) };
    let (mut client, shared) = quiet(QmiService::Nas)?;
    for _ in 0..MAX_OUTSTANDING {
        client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    }
    assert!(matches!(
        client.send(NAS_GET_SERVING_SYSTEM, &[]),
        Err(QmiError::Busy {
            service: 3,
            limit: 64
        })
    ));
    assert_eq!(writes(&shared).len(), 64);
    let reply = with_txn(&golden("RESP_NAS_GET_SERVING_SYSTEM")?, 1);
    push(&shared, Step::Bytes(reply));
    client.wait(1)?;
    assert!(client.send(NAS_GET_SERVING_SYSTEM, &[]).is_ok());
    Ok(())
}

#[test]
fn timed_out_slots_are_reused_after_expiry() -> TestResult {
    let (transport, _shared) = FakeTransport::new();
    let mut client = QmiClient::new(QmiService::Nas, transport)?.with_timeout(SHORT);
    for _ in 0..MAX_OUTSTANDING {
        client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    }
    std::thread::sleep(SHORT.saturating_mul(2));
    assert!(client.send(NAS_GET_SERVING_SYSTEM, &[]).is_ok());
    assert_eq!(client.outstanding(), 1);
    assert!(matches!(client.wait(1), Err(QmiError::Timeout { .. })));
    Ok(())
}

#[test]
fn service_that_leaves_fails_every_call_and_closes() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let a = client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    let b = client.send(NAS_GET_SYS_SEL_PREF, &[])?;
    push(&shared, Step::Closed);
    assert!(matches!(
        client.wait(a),
        Err(QmiError::Closed { service: 3 })
    ));
    assert!(matches!(client.wait(b), Err(QmiError::Closed { .. })));
    assert!(client.is_closed());
    assert_eq!(client.outstanding(), 0);
    assert_eq!(lock(&shared).closes, 1);
    assert!(matches!(
        client.send(NAS_GET_SERVING_SYSTEM, &[]),
        Err(QmiError::Closed { .. })
    ));
    assert!(matches!(client.pump(), Err(QmiError::Closed { .. })));
    assert_eq!(writes(&shared).len(), 2);
    Ok(())
}

#[test]
fn close_is_safe_to_repeat() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    client.close();
    client.close();
    assert!(client.is_closed());
    assert_eq!(lock(&shared).closes, 2);
    Ok(())
}

#[test]
fn write_failure_frees_the_slot() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    lock(&shared).fail_writes = 1;
    let err = err_of(client.send(NAS_GET_SERVING_SYSTEM, &[]))?;
    assert!(matches!(err, QmiError::Transport(BridgeError::Io { .. })));
    assert_eq!(client.outstanding(), 0);
    assert!(!client.is_closed());
    assert_eq!(client.send(NAS_GET_SERVING_SYSTEM, &[])?, 2);
    Ok(())
}

#[test]
fn read_failure_keeps_the_transaction_until_its_deadline() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let txn = client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    push(&shared, Step::Io);
    assert!(matches!(
        client.wait(txn),
        Err(QmiError::Transport(BridgeError::Io { .. }))
    ));
    assert_eq!(client.outstanding(), 1);
    let reply = with_txn(&golden("RESP_NAS_GET_SERVING_SYSTEM")?, txn);
    push(&shared, Step::Bytes(reply));
    assert!(client.wait(txn)?.is_ok());
    Ok(())
}

#[test]
fn oversized_tlv_request_is_refused_without_a_write() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let big = vec![0_u8; 70_000];
    let err = err_of(client.send(NAS_GET_SERVING_SYSTEM, &[Tlv::new(1, &big)]))?;
    assert!(matches!(
        err,
        QmiError::Transport(BridgeError::TooLong { .. })
    ));
    assert_eq!(client.outstanding(), 0);
    assert!(writes(&shared).is_empty());
    Ok(())
}

#[test]
fn mutating_message_ids_are_refused_on_the_read_path() -> TestResult {
    let cases = [
        (QmiService::Nas, 0x0033_u16),
        (QmiService::Dms, 0x002E),
        (QmiService::Pdc, 0x0023),
        (QmiService::Pdc, 0x0027),
        (QmiService::Uim, 0x0022),
        (QmiService::Voice, 0x0020),
    ];
    for (service, msg_id) in cases {
        let err = err_of(ReadMsg::from_id(service, msg_id))?;
        let QmiError::Refused { reason, .. } = err else {
            return Err(format!("{service:?} {msg_id:#06x}: not refused").into());
        };
        assert!(reason.contains("mutating"), "{service:?} {msg_id:#06x}");
    }
    let err = err_of(ReadMsg::from_id(QmiService::Nas, 0x7777))?;
    let QmiError::Refused { reason, .. } = err else {
        return Err("unknown message not refused".into());
    };
    assert!(reason.contains("read list"));
    assert_eq!(
        ReadMsg::from_id(QmiService::Nas, 0x0024)?,
        NAS_GET_SERVING_SYSTEM
    );
    Ok(())
}

#[test]
fn identity_and_call_reads_are_on_the_read_list_and_send_the_reference_request() -> TestResult {
    let cases = [
        (QmiService::Dms, DMS_GET_MSISDN, "REQ_DMS_GET_MSISDN"),
        (QmiService::Dms, DMS_GET_IDS, "REQ_DMS_GET_IDS"),
        (
            QmiService::Voice,
            VOICE_GET_CALL_INFO,
            "REQ_VOICE_GET_CALL_INFO",
        ),
        (QmiService::Voice, VOICE_GET_CONFIG, "REQ_VOICE_GET_CONFIG"),
    ];
    for (service, msg, name) in cases {
        assert_eq!(ReadMsg::from_id(service, msg.msg_id())?, msg, "{name}");
        let (mut client, shared) = quiet(service)?;
        client.send(msg, &[])?;
        assert_eq!(writes(&shared), vec![golden(name)?], "{name}");
    }
    Ok(())
}

#[test]
fn read_list_holds_no_mutating_message_and_no_duplicate() {
    for (service, msg_id, name) in KNOWN_MUTATING {
        assert!(
            !READ_MESSAGES
                .iter()
                .any(|m| m.service() == *service && m.msg_id() == *msg_id),
            "{name} is on the read list"
        );
    }
    for (i, a) in READ_MESSAGES.iter().enumerate() {
        for b in READ_MESSAGES.iter().skip(i.saturating_add(1)) {
            assert!(
                !(a.service() == b.service() && a.msg_id() == b.msg_id()),
                "{} twice",
                a.name()
            );
        }
    }
}

#[test]
fn message_of_another_service_is_refused_without_a_write() -> TestResult {
    let (mut client, shared) = quiet(QmiService::Nas)?;
    let err = err_of(client.send(UIM_GET_CARD_STATUS, &[]))?;
    assert!(matches!(err, QmiError::Refused { .. }));
    assert!(writes(&shared).is_empty());
    assert_eq!(client.outstanding(), 0);
    Ok(())
}

#[test]
fn every_read_request_carries_its_own_message_id() -> TestResult {
    for msg in READ_MESSAGES {
        let (mut client, shared) = quiet(msg.service())?;
        client.send(*msg, &[])?;
        let sent = writes(&shared);
        assert_eq!(sent.len(), 1);
        let first = sent.first().ok_or("nothing sent")?;
        assert_eq!(request_msg_id(first), Some(msg.msg_id()), "{}", msg.name());
        assert_eq!(first.first(), Some(&0x00), "request type");
    }
    Ok(())
}
