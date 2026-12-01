//! Round trip of every message of the IPC extension schema (`ipc_ext.proto`): each message alone,
//! and each one inside a `Frame` through the real length-prefixed framing.
//!
//! The Kotlin test of the contract module checks the same samples and the same golden bytes, so
//! both sides agree on the wire form.

use std::collections::{BTreeMap, BTreeSet};

use nj_ipc::{FrameDecoder, decode_body, encode_frame};
use nj_proto::v1::{
    BackupRequest, BackupResult, DecoderStats, ExtAck, ExtStatus, FileRead, FileReadResult,
    FirewallCommand, FirewallResult, FirewallRule, Frame, ModuleRequest, ModuleResult,
    NormalizedEvent, OfflineDecodeRequest, OfflineDecodeResult, ProbeRequest, ProbeResult,
    QmdlChunk, QmdlWindowRequest, RawFrameRead, RawFrameReadResult, RawSource, RingClear,
    RingDrain, RingEvents, RingReplay, SystemCommand, SystemCommandResult, backup_result,
    firewall_command, firewall_rule, frame, module_request, offline_decode_request,
    raw_frame_read_result, system_command,
};
use prost::Message;

type TestResult = Result<(), Box<dyn std::error::Error>>;

/// The first and last `Frame` body numbers of the extension messages.
const FIRST_EXT_TAG: u32 = 18;
const LAST_EXT_TAG: u32 = 42;
/// The body numbers that were removed. They stay reserved and no sample uses them.
const REMOVED_EXT_TAGS: [u32; 2] = [39, 40];

fn ok() -> i32 {
    ExtStatus::Ok as i32
}

fn event(seq: u64) -> NormalizedEvent {
    NormalizedEvent {
        seq,
        ts_elapsed_ns: 1_000,
        sim: 0,
        ts_wall_ms: 1_700_000_000_000,
        schema_minor: 1,
        ..Default::default()
    }
}

fn map(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
    pairs
        .iter()
        .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
        .collect()
}

fn system_command(request_id: u64, command: system_command::Command) -> SystemCommand {
    SystemCommand {
        request_id,
        version: 1,
        txn_id: 77,
        command: Some(command),
    }
}

/// Every system command variant, each with values that are not the defaults.
fn system_commands() -> Vec<SystemCommand> {
    use system_command::Command as C;
    vec![
        system_command(
            1,
            C::AllowedNetworkTypes(system_command::AllowedNetworkTypes {
                sim: 1,
                bitmask: 0b1_0110,
            }),
        ),
        system_command(
            2,
            C::GetAllowedNetworkTypes(system_command::GetAllowedNetworkTypes { sim: 0 }),
        ),
        system_command(
            3,
            C::AirplaneMode(system_command::AirplaneMode { on: true }),
        ),
        system_command(
            4,
            C::DiagMdlog(system_command::DiagMdlog {
                action: system_command::diag_mdlog::Action::Start as i32,
                file_size_mb: 64,
            }),
        ),
        system_command(
            5,
            C::Iptables(system_command::Iptables {
                family: system_command::iptables::Family::V6 as i32,
                chain: "njmast_out".to_owned(),
                op: system_command::iptables::Op::AppendRejectUid as i32,
                nflog_group: 3,
                uid: 10_123,
            }),
        ),
        system_command(
            7,
            C::PackageEnable(system_command::PackageEnable {
                package_name: "com.example.uploader".to_owned(),
                action: system_command::package_enable::Action::DisableLogUploader as i32,
            }),
        ),
        system_command(
            8,
            C::SetNightjarProp(system_command::SetNightjarProp {
                key: "persist.nightjar.mast.level".to_owned(),
                value: "l2".to_owned(),
            }),
        ),
        system_command(
            9,
            C::SepolicyLive(system_command::SepolicyLive {
                provider: system_command::RootProvider::Magisk as i32,
                ruleset: "allow nj_bridge self:qipcrtr_socket read".to_owned(),
            }),
        ),
        system_command(
            10,
            C::ModuleInstall(system_command::ModuleInstall {
                provider: system_command::RootProvider::KernelSu as i32,
                staged_zip: "/data/local/tmp/nj-module.zip".to_owned(),
            }),
        ),
        system_command(
            11,
            C::ModuleRemove(system_command::ModuleRemove {
                provider: system_command::RootProvider::Apatch as i32,
            }),
        ),
    ]
}

/// One sample of every extension message, as a `Frame` body.
fn ext_bodies() -> Vec<frame::Body> {
    use frame::Body as B;
    let mut bodies: Vec<B> = system_commands()
        .into_iter()
        .map(B::SystemCommand)
        .collect();
    bodies.extend([
        B::SystemCommandResult(SystemCommandResult {
            request_id: u64::MAX,
            version: 1,
            status: ExtStatus::Refused as i32,
            error_code: "refused".to_owned(),
            exit_code: Some(-1),
            stdout: b"line one\n".to_vec(),
            stderr: vec![0, 255, 7],
            truncated: true,
            prior_state: vec![1, 2, 3],
            old_value_not_saved: false,
        }),
        B::BackupRequest(BackupRequest {
            request_id: 20,
            version: 1,
            partitions: vec!["modemst1".to_owned(), "modemst2".to_owned()],
        }),
        B::BackupResult(BackupResult {
            request_id: 20,
            version: 1,
            status: ok(),
            error_code: String::new(),
            items: vec![backup_result::Item {
                partition: "modemst1".to_owned(),
                status: ok(),
                error_code: String::new(),
                sha256: vec![0xAB; 32],
                size_bytes: 2_097_152,
                location: "backups/modemst1.img".to_owned(),
            }],
        }),
        B::FirewallCommand(FirewallCommand {
            request_id: 22,
            version: 1,
            txn_id: 78,
            op: firewall_command::Op::Replace as i32,
            rules: vec![FirewallRule {
                uid: 10_200,
                network: firewall_rule::Network::Mobile as i32,
                action: firewall_rule::Action::Block as i32,
            }],
        }),
        B::FirewallResult(FirewallResult {
            request_id: 22,
            version: 1,
            status: ok(),
            error_code: String::new(),
            rules: vec![FirewallRule {
                uid: 10_201,
                network: firewall_rule::Network::Wifi as i32,
                action: firewall_rule::Action::Allow as i32,
            }],
            attached: true,
        }),
        B::ProbeRequest(ProbeRequest {
            request_id: 24,
            version: 1,
            timeout_ms: 5_000,
        }),
        B::ProbeResult(ProbeResult {
            request_id: 24,
            version: 1,
            status: ExtStatus::Timeout as i32,
            error_code: "probe_timeout".to_owned(),
            report: b"{\"tier\":\"T1\"}".to_vec(),
        }),
        B::RingDrain(RingDrain {
            request_id: 26,
            version: 1,
            from_seq: 100,
            max_events: 500,
        }),
        B::RingReplay(RingReplay {
            request_id: 27,
            version: 1,
            from_seq: 100,
            to_seq: 200,
            max_events: 50,
        }),
        B::RingEvents(RingEvents {
            request_id: 27,
            version: 1,
            status: ok(),
            error_code: String::new(),
            events: vec![event(100), event(101)],
            missing: 3,
            last: true,
        }),
        B::RingClear(RingClear {
            request_id: 29,
            version: 1,
            up_to_seq: 99,
        }),
        B::ExtAck(ExtAck {
            request_id: 29,
            version: 1,
            status: ExtStatus::Busy as i32,
            error_code: "ring_busy".to_owned(),
        }),
        B::RawFrameRead(RawFrameRead {
            request_id: 31,
            version: 1,
            boot_id: "boot-0001".to_owned(),
            raw_refs: vec![0, 1, u64::MAX],
        }),
        B::RawFrameReadResult(RawFrameReadResult {
            request_id: 31,
            version: 1,
            status: ok(),
            error_code: String::new(),
            items: vec![
                raw_frame_read_result::Item {
                    raw_ref: 1,
                    status: ok(),
                    source: RawSource::F3 as i32,
                    data: vec![0x7E, 0x10, 0x7D, 0x5E],
                },
                raw_frame_read_result::Item {
                    raw_ref: 2,
                    status: ExtStatus::NotFound as i32,
                    source: RawSource::Unspecified as i32,
                    data: Vec::new(),
                },
            ],
        }),
        B::QmdlWindowRequest(QmdlWindowRequest {
            request_id: 33,
            version: 1,
            from_elapsed_ns: i64::MIN,
            to_elapsed_ns: i64::MAX,
            max_bytes: 8_388_608,
        }),
        B::QmdlChunk(QmdlChunk {
            request_id: 33,
            version: 1,
            status: ok(),
            error_code: String::new(),
            index: 4,
            data: vec![1; 300],
            last: false,
            total_bytes: 1_200,
        }),
        B::FileRead(FileRead {
            request_id: 35,
            version: 1,
            path: "/vendor/etc/gps.conf".to_owned(),
            offset: 4_096,
            max_bytes: 65_536,
        }),
        B::FileReadResult(FileReadResult {
            request_id: 35,
            version: 1,
            status: ExtStatus::TooLarge as i32,
            error_code: "too_large".to_owned(),
            data: Vec::new(),
            file_size: 9_000_000,
            eof: false,
        }),
        B::OfflineDecodeRequest(OfflineDecodeRequest {
            request_id: 37,
            version: 1,
            format: offline_decode_request::Format::Qmdl2 as i32,
            index: 0,
            data: vec![0x10, 0x00, 0x7E],
            last: true,
        }),
        B::OfflineDecodeResult(OfflineDecodeResult {
            request_id: 37,
            version: 1,
            status: ok(),
            error_code: String::new(),
            events: vec![event(1)],
            stats: Some(DecoderStats {
                window_ms: 1_000,
                f3_total: 10,
                f3_unmatched: 2,
                f3_stripped: 1,
                meta_total: 5,
            }),
            last: true,
        }),
        B::ModuleRequest(ModuleRequest {
            request_id: 41,
            version: 1,
            txn_id: 80,
            endpoint: module_request::Endpoint::Overlay as i32,
            name: "gps_conf".to_owned(),
            values: map(&[("SUPL_HOST", "supl.example"), ("SUPL_PORT", "7275")]),
        }),
        B::ModuleResult(ModuleResult {
            request_id: 41,
            version: 1,
            status: ExtStatus::Unsupported as i32,
            error_code: "no_module".to_owned(),
            module_present: false,
            readback: map(&[("état", "ünïcode ✓")]),
        }),
    ]);
    bodies
}

fn round_trip<M: Message + Default + PartialEq + std::fmt::Debug>(message: &M) -> TestResult {
    let bytes = message.encode_to_vec();
    let back = M::decode(bytes.as_slice())?;
    assert_eq!(&back, message);
    Ok(())
}

/// Round-trips the message inside [body] on its own.
fn round_trip_inner(body: &frame::Body) -> TestResult {
    use frame::Body as B;
    match body {
        B::SystemCommand(m) => round_trip(m),
        B::SystemCommandResult(m) => round_trip(m),
        B::BackupRequest(m) => round_trip(m),
        B::BackupResult(m) => round_trip(m),
        B::FirewallCommand(m) => round_trip(m),
        B::FirewallResult(m) => round_trip(m),
        B::ProbeRequest(m) => round_trip(m),
        B::ProbeResult(m) => round_trip(m),
        B::RingDrain(m) => round_trip(m),
        B::RingReplay(m) => round_trip(m),
        B::RingEvents(m) => round_trip(m),
        B::RingClear(m) => round_trip(m),
        B::ExtAck(m) => round_trip(m),
        B::RawFrameRead(m) => round_trip(m),
        B::RawFrameReadResult(m) => round_trip(m),
        B::QmdlWindowRequest(m) => round_trip(m),
        B::QmdlChunk(m) => round_trip(m),
        B::FileRead(m) => round_trip(m),
        B::FileReadResult(m) => round_trip(m),
        B::OfflineDecodeRequest(m) => round_trip(m),
        B::OfflineDecodeResult(m) => round_trip(m),
        B::ModuleRequest(m) => round_trip(m),
        B::ModuleResult(m) => round_trip(m),
        other => Err(format!("not an extension body: {other:?}").into()),
    }
}

/// The `Frame` body number of the encoded frame [bytes]: the field number of its first key.
fn body_tag(bytes: &[u8]) -> Result<u32, Box<dyn std::error::Error>> {
    let mut input = bytes;
    let (tag, _wire_type) = prost::encoding::decode_key(&mut input)?;
    Ok(tag)
}

#[test]
fn every_extension_message_round_trips_alone() -> TestResult {
    for body in ext_bodies() {
        round_trip_inner(&body)?;
    }
    Ok(())
}

#[test]
fn every_system_command_variant_round_trips() -> TestResult {
    let commands = system_commands();
    assert_eq!(commands.len(), 10, "one sample per command variant");
    for command in &commands {
        round_trip(command)?;
    }
    Ok(())
}

#[test]
fn every_extension_message_round_trips_inside_a_frame() -> TestResult {
    for body in ext_bodies() {
        let frame = Frame { body: Some(body) };
        let bytes = encode_frame(&frame)?;
        let mut decoder = FrameDecoder::new();
        let mut input = bytes.as_slice();
        let decoded = decoder.next_body(&mut input)?.ok_or("no complete frame")?;
        assert!(input.is_empty(), "the frame left bytes behind");
        assert_eq!(decode_body(&decoded)?, frame);
    }
    Ok(())
}

#[test]
fn the_samples_cover_every_extension_body_number() -> TestResult {
    let mut tags = BTreeSet::new();
    for body in ext_bodies() {
        let frame = Frame { body: Some(body) };
        tags.insert(body_tag(&frame.encode_to_vec())?);
    }
    let expected: BTreeSet<u32> = (FIRST_EXT_TAG..=LAST_EXT_TAG)
        .filter(|tag| !REMOVED_EXT_TAGS.contains(tag))
        .collect();
    assert_eq!(tags, expected);
    Ok(())
}

#[test]
fn default_messages_round_trip_as_empty_bytes() -> TestResult {
    assert!(ExtAck::default().encode_to_vec().is_empty());
    round_trip(&SystemCommand::default())?;
    round_trip(&ModuleResult::default())?;
    round_trip(&OfflineDecodeResult::default())?;
    Ok(())
}

#[test]
fn ext_ack_has_the_shared_golden_bytes() -> TestResult {
    let ack = ExtAck {
        request_id: 1,
        version: 1,
        status: ok(),
        error_code: "x".to_owned(),
    };
    let golden: [u8; 9] = [0x08, 0x01, 0x10, 0x01, 0x18, 0x01, 0x22, 0x01, 0x78];
    assert_eq!(ack.encode_to_vec(), golden.to_vec());
    assert_eq!(ExtAck::decode(golden.as_slice())?, ack);
    Ok(())
}

#[test]
fn an_unknown_status_value_survives_a_round_trip() -> TestResult {
    // A newer peer can send a status this build does not know. prost keeps the number.
    let ack = ExtAck {
        request_id: 2,
        version: 1,
        status: 99,
        error_code: String::new(),
    };
    let back = ExtAck::decode(ack.encode_to_vec().as_slice())?;
    assert_eq!(back.status, 99);
    assert!(ExtStatus::try_from(back.status).is_err());
    Ok(())
}
