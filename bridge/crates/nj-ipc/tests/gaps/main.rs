//! Round trips and wire bytes of the contract fields that close the review gaps.
//!
//! Each test checks three things for one new field: the field encodes with the expected field
//! number, it decodes back to the same value, and bytes from an older peer (without the field)
//! decode to the value that means "unknown" or "not set".

use nj_proto::v1::{
    Command, CommandResult, DeviceActivityChanged, Health, HelloAck, MaskPayload, ModemCrash,
    ModemRestartEntry, ModemRestartRecord, NetTypeChanged, NormalizedEvent, PayloadChunk,
    RejectReceived, SimFileChanged, Subscribe, WriteRequest, WriteResult, command, command_result,
    device_activity_changed, hello_ack, net_type_changed, normalized_event, reject_received,
    sim_file_changed,
};
use prost::Message;

type TestResult = Result<(), Box<dyn std::error::Error>>;

/// The bytes of a message in which no field is set.
const EMPTY: &[u8] = &[];

/// Encodes `message`, checks the bytes against `expected`, and decodes them again.
fn round_trip<M: Message + Default + PartialEq + std::fmt::Debug>(
    message: &M,
    expected: &[u8],
) -> TestResult {
    let bytes = message.encode_to_vec();
    assert_eq!(bytes.as_slice(), expected, "wire bytes of {message:?}");
    let decoded = M::decode(bytes.as_slice())?;
    assert_eq!(&decoded, message);
    Ok(())
}

#[test]
fn hello_ack_ring_epoch_uses_field_nine() -> TestResult {
    let ack = HelloAck {
        ring_epoch: 7,
        ..Default::default()
    };
    round_trip(&ack, &[0x48, 0x07])
}

#[test]
fn hello_ack_previous_session_end_uses_field_eleven() -> TestResult {
    let ack = HelloAck {
        previous_session_end: hello_ack::SessionEnd::ClientStalled as i32,
        ..Default::default()
    };
    round_trip(&ack, &[0x58, 0x02])?;
    // An older bridge sends no field 11: the app reads "unspecified", never a stall.
    let older = HelloAck::decode([0x28_u8, 0x05].as_slice())?;
    assert_eq!(
        older.previous_session_end(),
        hello_ack::SessionEnd::Unspecified
    );
    Ok(())
}

#[test]
fn hello_ack_from_an_older_peer_has_epoch_zero() -> TestResult {
    // session_id = 5, the only field an older bridge sets in this sample.
    let ack = HelloAck::decode([0x28_u8, 0x05].as_slice())?;
    assert_eq!(ack.session_id, 5);
    assert_eq!(ack.ring_epoch, 0);
    Ok(())
}

#[test]
fn hello_ack_large_epoch_round_trips() -> TestResult {
    let ack = HelloAck {
        ring_epoch: u64::MAX,
        ..Default::default()
    };
    let decoded = HelloAck::decode(ack.encode_to_vec().as_slice())?;
    assert_eq!(decoded.ring_epoch, u64::MAX);
    Ok(())
}

#[test]
fn subscribe_mask_budget_keeps_presence() -> TestResult {
    let set = Subscribe {
        mask_budget_bytes_per_s: Some(300),
        ..Default::default()
    };
    round_trip(&set, &[0x28, 0xAC, 0x02])?;

    // An explicit 0 is present on the wire, so the bridge can see it and use its default.
    let zero = Subscribe {
        mask_budget_bytes_per_s: Some(0),
        ..Default::default()
    };
    round_trip(&zero, &[0x28, 0x00])?;

    let absent = Subscribe::decode(EMPTY)?;
    assert_eq!(absent.mask_budget_bytes_per_s, None);
    Ok(())
}

#[test]
fn mask_payload_budget_uses_field_three() -> TestResult {
    let payload = MaskPayload {
        mask_budget_bytes_per_s: Some(1),
        ..Default::default()
    };
    round_trip(&payload, &[0x18, 0x01])?;
    assert_eq!(MaskPayload::decode(EMPTY)?.mask_budget_bytes_per_s, None);
    Ok(())
}

#[test]
fn health_counts_mask_budget_fallbacks() -> TestResult {
    let health = Health {
        mask_budget_fallbacks: 2,
        ..Default::default()
    };
    round_trip(&health, &[0x48, 0x02])?;
    assert_eq!(Health::decode(EMPTY)?.mask_budget_fallbacks, 0);
    Ok(())
}

fn last_chunk() -> PayloadChunk {
    PayloadChunk {
        index: 1,
        last: true,
        total_bytes: 3,
        sha256: vec![0xAB, 0xCD],
    }
}

#[test]
fn payload_chunk_fields_use_their_numbers() -> TestResult {
    round_trip(
        &last_chunk(),
        &[0x08, 0x01, 0x10, 0x01, 0x18, 0x03, 0x22, 0x02, 0xAB, 0xCD],
    )
}

#[test]
fn command_chunk_uses_field_six() -> TestResult {
    let part = Command {
        id: 4,
        kind: command::Kind::JournalSync.into(),
        chunk: Some(PayloadChunk {
            index: 0,
            last: false,
            total_bytes: 0,
            sha256: Vec::new(),
        }),
        ..Default::default()
    };
    // id 4, kind 19, then an empty chunk message: a first part has only default values.
    round_trip(&part, &[0x08, 0x04, 0x10, 0x13, 0x32, 0x00])?;

    let whole = Command::decode([0x08_u8, 0x04].as_slice())?;
    assert_eq!(whole.chunk, None, "a payload without a chunk is whole");
    Ok(())
}

#[test]
fn command_result_chunk_uses_field_five() -> TestResult {
    let result = CommandResult {
        id: 4,
        status: command_result::Status::Ok.into(),
        payload: vec![0x01],
        chunk: Some(last_chunk()),
        ..Default::default()
    };
    round_trip(
        &result,
        &[
            0x08, 0x04, 0x10, 0x01, 0x22, 0x01, 0x01, 0x2A, 0x0A, 0x08, 0x01, 0x10, 0x01, 0x18,
            0x03, 0x22, 0x02, 0xAB, 0xCD,
        ],
    )?;
    assert_eq!(CommandResult::decode(EMPTY)?.chunk, None);
    Ok(())
}

#[test]
fn write_request_and_result_carry_request_id() -> TestResult {
    let request = WriteRequest {
        request_id: 9,
        ..Default::default()
    };
    // Field 15 has the one-byte tag 0x78.
    round_trip(&request, &[0x78, 0x09])?;

    let result = WriteResult {
        request_id: 9,
        ..Default::default()
    };
    round_trip(&result, &[0x28, 0x09])?;

    // An older peer sends no request_id: 0 tells the app to match by txn_id.
    assert_eq!(
        WriteRequest::decode([0x08_u8, 0x01].as_slice())?.request_id,
        0
    );
    assert_eq!(
        WriteResult::decode([0x08_u8, 0x01].as_slice())?.request_id,
        0
    );
    Ok(())
}

#[test]
fn reject_protection_round_trips_each_value() -> TestResult {
    let protected = RejectReceived {
        protection: reject_received::Protection::Protected.into(),
        ..Default::default()
    };
    round_trip(&protected, &[0x38, 0x01])?;

    let unprotected = RejectReceived {
        protection: reject_received::Protection::Unprotected.into(),
        ..Default::default()
    };
    round_trip(&unprotected, &[0x38, 0x02])?;
    Ok(())
}

#[test]
fn reject_without_protection_is_unknown() -> TestResult {
    // cause 11 only, as an older producer sends it.
    let reject = RejectReceived::decode([0x10_u8, 0x0B].as_slice())?;
    assert_eq!(
        reject.protection(),
        reject_received::Protection::Unspecified
    );
    assert!(!reject.protected);
    assert_eq!(reject.cause, 11);
    Ok(())
}

#[test]
fn reject_with_an_unknown_protection_value_reads_as_unknown() -> TestResult {
    // A newer producer could add a value 3. prost keeps the number, and the typed getter falls
    // back to the zero value, which means unknown.
    let reject = RejectReceived::decode([0x38_u8, 0x03].as_slice())?;
    assert_eq!(reject.protection, 3);
    assert_eq!(
        reject.protection(),
        reject_received::Protection::Unspecified
    );
    Ok(())
}

#[test]
fn sim_file_ef_has_the_user_preferred_list() -> TestResult {
    let change = SimFileChanged {
        ef: sim_file_changed::Ef::Plmnwact.into(),
        ..Default::default()
    };
    round_trip(&change, &[0x08, 0x0A])?;
    assert_eq!(
        sim_file_changed::Ef::from_str_name("EF_PLMNWACT"),
        Some(sim_file_changed::Ef::Plmnwact)
    );
    Ok(())
}

#[test]
fn device_activity_body_uses_number_sixty_three() -> TestResult {
    let event = NormalizedEvent {
        body: Some(normalized_event::Body::DeviceActivityChanged(
            DeviceActivityChanged {
                screen: device_activity_changed::Screen::Off.into(),
                data_activity: device_activity_changed::DataActivity::Idle.into(),
            },
        )),
        ..Default::default()
    };
    // Tag of field 63 with wire type 2 is the varint 506: 0xFA 0x03.
    round_trip(&event, &[0xFA, 0x03, 0x04, 0x08, 0x02, 0x10, 0x02])
}

#[test]
fn device_activity_values_round_trip() -> TestResult {
    let screens = [
        device_activity_changed::Screen::Unspecified,
        device_activity_changed::Screen::On,
        device_activity_changed::Screen::Off,
        device_activity_changed::Screen::Doze,
    ];
    let activities = [
        device_activity_changed::DataActivity::Unspecified,
        device_activity_changed::DataActivity::NoSession,
        device_activity_changed::DataActivity::Idle,
        device_activity_changed::DataActivity::In,
        device_activity_changed::DataActivity::Out,
        device_activity_changed::DataActivity::InOut,
        device_activity_changed::DataActivity::Dormant,
    ];
    for screen in screens {
        for activity in activities {
            let body = DeviceActivityChanged {
                screen: screen.into(),
                data_activity: activity.into(),
            };
            let decoded = DeviceActivityChanged::decode(body.encode_to_vec().as_slice())?;
            assert_eq!(decoded.screen(), screen);
            assert_eq!(decoded.data_activity(), activity);
        }
    }
    Ok(())
}

#[test]
fn device_activity_without_values_is_unknown() -> TestResult {
    let body = DeviceActivityChanged::decode(EMPTY)?;
    assert_eq!(body.screen(), device_activity_changed::Screen::Unspecified);
    assert_eq!(
        body.data_activity(),
        device_activity_changed::DataActivity::Unspecified
    );
    Ok(())
}

#[test]
fn net_type_reason_zero_is_unspecified() -> TestResult {
    // The producer rule: an unset reason means "cause unknown".
    let change = NetTypeChanged::decode(EMPTY)?;
    assert_eq!(change.reason(), net_type_changed::Reason::Unspecified);
    let known = NetTypeChanged {
        reason: net_type_changed::Reason::NightjarAction.into(),
        ..Default::default()
    };
    round_trip(&known, &[0x18, 0x05])
}

#[test]
fn hello_ack_modem_restarts_use_field_ten() -> TestResult {
    let ack = HelloAck {
        modem_restarts: Some(ModemRestartRecord {
            generation: 1,
            count: 2,
            recent: vec![ModemRestartEntry {
                elapsed_ns: 3,
                wall_ms: 4,
                crash_ts_elapsed_ns: 5,
                after_crash: true,
                devcoredump: false,
                ..Default::default()
            }],
        }),
        ..Default::default()
    };
    round_trip(
        &ack,
        &[
            0x52, 0x0E, 0x08, 0x01, 0x10, 0x02, 0x1A, 0x08, 0x08, 0x03, 0x10, 0x04, 0x18, 0x05,
            0x20, 0x01,
        ],
    )
}

#[test]
fn hello_ack_from_an_older_bridge_has_no_modem_restarts() -> TestResult {
    let ack = HelloAck::decode([0x28_u8, 0x05].as_slice())?;
    assert_eq!(ack.modem_restarts, None);
    Ok(())
}

#[test]
fn modem_crash_restart_number_uses_fields_seven_and_eight() -> TestResult {
    let crash = ModemCrash {
        restart_generation: 9,
        restart_count: 4,
        ..Default::default()
    };
    round_trip(&crash, &[0x38, 0x09, 0x40, 0x04])
}

#[test]
fn modem_crash_from_an_older_bridge_has_no_restart_number() -> TestResult {
    let crash = ModemCrash::decode(EMPTY)?;
    assert_eq!((crash.restart_generation, crash.restart_count), (0, 0));
    Ok(())
}

#[test]
fn modem_restart_record_largest_numbers_round_trip() -> TestResult {
    let record = ModemRestartRecord {
        generation: u64::MAX,
        count: u64::MAX,
        recent: Vec::new(),
    };
    let decoded = ModemRestartRecord::decode(record.encode_to_vec().as_slice())?;
    assert_eq!(decoded, record);
    Ok(())
}

#[test]
fn modem_restart_entry_marker_and_subsystem_use_fields_six_and_seven() -> TestResult {
    let entry = ModemRestartEntry {
        crash_marker_seq: 5,
        subsystem: "ab".to_owned(),
        ..Default::default()
    };
    round_trip(&entry, &[0x30, 0x05, 0x3A, 0x02, 0x61, 0x62])
}

#[test]
fn modem_crash_unseen_restarts_use_field_nine() -> TestResult {
    let crash = ModemCrash {
        unseen_restarts: 3,
        ..Default::default()
    };
    round_trip(&crash, &[0x48, 0x03])
}
