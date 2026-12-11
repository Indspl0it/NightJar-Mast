//! Cross-language golden test, Rust side.
//!
//! Each file in `contract/golden/events` holds the bytes that Wire writes for one sample event
//! (Kotlin side: `GoldenRoundTripTest`). Prost must decode each file into the body type that the
//! file name gives, and must write the same fields again. Wire writes the body after all other
//! fields and Prost writes every field in number order, so the two byte orders can differ. The
//! check is thus on the length of the Prost bytes and on the message that they decode to.

use std::collections::BTreeSet;
use std::error::Error;
use std::ffi::OsStr;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use nj_golden_check::v1;
use prost::Message;

use v1::normalized_event::Body;

/// Proto names of all members of the `body` oneof, in field-number order.
const BODY_NAMES: [&str; 45] = [
    "cell_observed",
    "net_type_changed",
    "identity_requested",
    "security_mode_observed",
    "reject_received",
    "redirect_observed",
    "paging_observed",
    "registration_state",
    "location_request",
    "forwarding_state",
    "sim_changed",
    "modem_crash",
    "process_crash",
    "fake_bs_blocked",
    "encrypted_log_meta",
    "nssai_observed",
    "ursp_updated",
    "modem_client_seen",
    "nas_procedure_observed",
    "rrc_event_observed",
    "system_info_observed",
    "call_state_changed",
    "sim_file_changed",
    "suci_provisioning",
    "network_time_observed",
    "disallowed_net_type_hint",
    "sensing_config",
    "ai_model_activation",
    "ntn_cell",
    "sidelink_l2_id",
    "ims_status",
    "ike_observed",
    "carrier_privilege_observed",
    "carrier_mgmt_session",
    "throughput_observed",
    "position_observed",
    "pipeline_health",
    "modem_build_info",
    "enforcement_event",
    "context_note",
    "monitoring_gap",
    "decoder_stats",
    "radio_power_changed",
    "device_activity_changed",
    "generic_event",
];

/// Proto name of a body member. The match has no wildcard arm, so a new body type fails to
/// compile until it is named here.
fn body_name(body: &Body) -> &'static str {
    match body {
        Body::CellObserved(_) => "cell_observed",
        Body::NetTypeChanged(_) => "net_type_changed",
        Body::IdentityRequested(_) => "identity_requested",
        Body::SecurityModeObserved(_) => "security_mode_observed",
        Body::RejectReceived(_) => "reject_received",
        Body::RedirectObserved(_) => "redirect_observed",
        Body::PagingObserved(_) => "paging_observed",
        Body::RegistrationState(_) => "registration_state",
        Body::LocationRequest(_) => "location_request",
        Body::ForwardingState(_) => "forwarding_state",
        Body::SimChanged(_) => "sim_changed",
        Body::ModemCrash(_) => "modem_crash",
        Body::ProcessCrash(_) => "process_crash",
        Body::FakeBsBlocked(_) => "fake_bs_blocked",
        Body::EncryptedLogMeta(_) => "encrypted_log_meta",
        Body::NssaiObserved(_) => "nssai_observed",
        Body::UrspUpdated(_) => "ursp_updated",
        Body::ModemClientSeen(_) => "modem_client_seen",
        Body::NasProcedureObserved(_) => "nas_procedure_observed",
        Body::RrcEventObserved(_) => "rrc_event_observed",
        Body::SystemInfoObserved(_) => "system_info_observed",
        Body::CallStateChanged(_) => "call_state_changed",
        Body::SimFileChanged(_) => "sim_file_changed",
        Body::SuciProvisioning(_) => "suci_provisioning",
        Body::NetworkTimeObserved(_) => "network_time_observed",
        Body::DisallowedNetTypeHint(_) => "disallowed_net_type_hint",
        Body::SensingConfig(_) => "sensing_config",
        Body::AiModelActivation(_) => "ai_model_activation",
        Body::NtnCell(_) => "ntn_cell",
        Body::SidelinkL2Id(_) => "sidelink_l2_id",
        Body::ImsStatus(_) => "ims_status",
        Body::IkeObserved(_) => "ike_observed",
        Body::CarrierPrivilegeObserved(_) => "carrier_privilege_observed",
        Body::CarrierMgmtSession(_) => "carrier_mgmt_session",
        Body::ThroughputObserved(_) => "throughput_observed",
        Body::PositionObserved(_) => "position_observed",
        Body::PipelineHealth(_) => "pipeline_health",
        Body::ModemBuildInfo(_) => "modem_build_info",
        Body::EnforcementEvent(_) => "enforcement_event",
        Body::ContextNote(_) => "context_note",
        Body::MonitoringGap(_) => "monitoring_gap",
        Body::DecoderStats(_) => "decoder_stats",
        Body::RadioPowerChanged(_) => "radio_power_changed",
        Body::DeviceActivityChanged(_) => "device_activity_changed",
        Body::GenericEvent(_) => "generic_event",
    }
}

fn golden_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../events")
}

/// All golden files as (file stem, bytes), sorted by name.
fn golden_files() -> io::Result<Vec<(String, Vec<u8>)>> {
    let mut files = Vec::new();
    for entry in fs::read_dir(golden_dir())? {
        let path = entry?.path();
        if path.extension() != Some(OsStr::new("bin")) {
            continue;
        }
        let Some(stem) = path.file_stem().and_then(OsStr::to_str) else {
            continue;
        };
        files.push((stem.to_owned(), fs::read(&path)?));
    }
    files.sort();
    Ok(files)
}

#[test]
fn there_is_one_golden_file_per_body_type() -> Result<(), Box<dyn Error>> {
    let files = golden_files()?;
    let found: BTreeSet<&str> = files.iter().map(|(stem, _)| stem.as_str()).collect();
    let expected: BTreeSet<&str> = BODY_NAMES.into_iter().collect();
    assert_eq!(found, expected);
    Ok(())
}

#[test]
fn golden_files_round_trip_to_the_same_message() -> Result<(), Box<dyn Error>> {
    let files = golden_files()?;
    assert!(!files.is_empty(), "no golden files");
    for (stem, bytes) in &files {
        let decoded = v1::NormalizedEvent::decode(bytes.as_slice());
        let event = decoded.map_err(|err| format!("{stem}: {err}"))?;
        let body = event.body.as_ref().map(body_name);
        assert_eq!(body, Some(stem.as_str()), "{stem}: body type");
        assert!(event.seq > 0, "{stem}: seq");
        assert!(!event.backend.is_empty(), "{stem}: backend");
        let written = event.encode_to_vec();
        assert_eq!(written.len(), bytes.len(), "{stem}: length of the bytes");
        let again = v1::NormalizedEvent::decode(written.as_slice());
        let again = again.map_err(|err| format!("{stem}: second decode: {err}"))?;
        assert_eq!(again, event, "{stem}: message after the second decode");
    }
    Ok(())
}
