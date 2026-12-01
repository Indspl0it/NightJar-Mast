//! The gate: allow-list, transaction and request shape.

use nj_profile::ActiveProfile;
use nj_proto::v1::WriteRequest;
use nj_proto::v1::write_request::network_type_target::Reason;
use nj_proto::v1::write_request::{ExpectPrev, NetworkTypeTarget, QmiMessage, Target};
use nj_proto::v1::write_result::Status;
use nj_qmi::{KNOWN_MUTATING, QmiService};
use nj_writer::gate::network_bits;
use nj_writer::gate::qmi::{
    CHANGE_DURATION_PERMANENT, CHANGE_DURATION_POWER_CYCLE, MODE_PREF_KNOWN_BITS,
    SYS_SEL_PREF_CHANGE_DURATION_TLV, SYS_SEL_PREF_MODE_PREF_TLV,
};
use nj_writer::gate::{GateContext, MutationKind, check};
use nj_writer::log::entry::MAX_VALUE_BYTES;

use crate::support::{FLAG_PATH, TestResult, ctx, efs_write, profile};

fn status_of(request: &WriteRequest, ctx: &GateContext<'_>) -> Option<Status> {
    check(request, ctx).err().map(|refusal| refusal.status)
}

fn qmi(service: QmiService, name: &str) -> Result<WriteRequest, String> {
    let (_, id, _) = KNOWN_MUTATING
        .iter()
        .find(|(s, _, n)| *s == service && *n == name)
        .ok_or(format!("{name} is not in the catalog"))?;
    Ok(WriteRequest {
        target: Some(Target::QmiMsg(QmiMessage {
            service: Some(service.id()),
            msg_id: Some(u32::from(*id)),
        })),
        bytes: Vec::new(),
        ..efs_write("/unused", &[])
    })
}

/// GSM, UMTS and LTE.
const GSM_UMTS_LTE: u16 = 0x001C;
/// GSM only.
const MODE_PREF_GSM: u16 = 0x0004;
/// 5G NR only.
const MODE_PREF_NR: u16 = 0x0040;
/// Android network type mask bits that no network type uses yet.
const UNKNOWN_BIT_20: u64 = 0x0010_0000;
const UNKNOWN_BIT_63: u64 = 0x8000_0000_0000_0000;

/// A `SetSysSelPref` TLV area: a mode preference and a change duration.
fn sys_sel_pref_tlvs(mode: u16, duration: u8) -> Vec<u8> {
    let mut area = vec![SYS_SEL_PREF_MODE_PREF_TLV, 2, 0];
    area.extend_from_slice(&mode.to_le_bytes());
    area.extend_from_slice(&[SYS_SEL_PREF_CHANGE_DURATION_TLV, 1, 0, duration]);
    area
}

/// A `SetSysSelPref` request with this TLV area.
fn sys_sel_pref_with(area: Vec<u8>) -> Result<WriteRequest, String> {
    let mut request = qmi(QmiService::Nas, "SetSysSelPref")?;
    request.bytes = area;
    Ok(request)
}

/// A valid `SetSysSelPref` request.
fn sys_sel_pref() -> Result<WriteRequest, String> {
    sys_sel_pref_with(sys_sel_pref_tlvs(GSM_UMTS_LTE, CHANGE_DURATION_PERMANENT))
}

// ----- Allowed writes.

#[test]
fn allow_listed_write_passes() -> TestResult {
    let active = profile()?;
    let approved = check(&efs_write(FLAG_PATH, &[1]), &ctx(&active)).map_err(|r| r.reason)?;
    assert_eq!(approved.kind, MutationKind::Efs2);
    assert_eq!(approved.target, format!("efs:{FLAG_PATH}"));
    Ok(())
}

#[test]
fn allow_listed_unlink_passes() -> TestResult {
    let active = profile()?;
    let mut request = efs_write(FLAG_PATH, &[]);
    request.unlink = true;
    assert!(check(&request, &ctx(&active)).is_ok());
    Ok(())
}

#[test]
fn network_type_preference_with_valid_tlvs_passes() -> TestResult {
    let active = profile()?;
    for (mode, duration) in [
        (GSM_UMTS_LTE, CHANGE_DURATION_PERMANENT),
        (GSM_UMTS_LTE, CHANGE_DURATION_POWER_CYCLE),
        (MODE_PREF_GSM, CHANGE_DURATION_PERMANENT),
        (MODE_PREF_NR, CHANGE_DURATION_PERMANENT),
        (0x0001, CHANGE_DURATION_PERMANENT),
        (MODE_PREF_KNOWN_BITS, CHANGE_DURATION_PERMANENT),
    ] {
        let request = sys_sel_pref_with(sys_sel_pref_tlvs(mode, duration))?;
        let approved = check(&request, &ctx(&active)).map_err(|r| r.reason)?;
        assert_eq!(approved.kind, MutationKind::Qmi, "{mode:#06x} {duration}");
    }
    // The TLVs may come in any order.
    let mut reversed = vec![
        SYS_SEL_PREF_CHANGE_DURATION_TLV,
        1,
        0,
        CHANGE_DURATION_PERMANENT,
    ];
    reversed.extend_from_slice(&[SYS_SEL_PREF_MODE_PREF_TLV, 2, 0, 0x1C, 0x00]);
    assert!(check(&sys_sel_pref_with(reversed)?, &ctx(&active)).is_ok());
    Ok(())
}

#[test]
fn network_type_preference_with_bad_tlvs_is_refused() -> TestResult {
    let active = profile()?;
    let valid = sys_sel_pref_tlvs(GSM_UMTS_LTE, CHANGE_DURATION_PERMANENT);
    let mode_only = vec![SYS_SEL_PREF_MODE_PREF_TLV, 2, 0, 0x1C, 0x00];
    let duration_only = vec![
        SYS_SEL_PREF_CHANGE_DURATION_TLV,
        1,
        0,
        CHANGE_DURATION_PERMANENT,
    ];
    let mut with_band = valid.clone();
    with_band.extend_from_slice(&[0x12, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
    let mut duplicate = valid.clone();
    duplicate.extend_from_slice(&mode_only);
    let mut truncated = valid.clone();
    truncated.pop();
    let mut stray = valid;
    stray.push(0x00);
    let short_mode = vec![
        SYS_SEL_PREF_MODE_PREF_TLV,
        1,
        0,
        0x1C,
        SYS_SEL_PREF_CHANGE_DURATION_TLV,
        1,
        0,
        CHANGE_DURATION_PERMANENT,
    ];
    let mut long_duration = mode_only.clone();
    long_duration.extend_from_slice(&[SYS_SEL_PREF_CHANGE_DURATION_TLV, 2, 0, 1, 0]);
    let cases = [
        ("empty area", Vec::new()),
        ("no change duration", mode_only),
        ("no mode preference", duration_only),
        (
            "empty mode preference",
            sys_sel_pref_tlvs(0, CHANGE_DURATION_PERMANENT),
        ),
        (
            "unknown mode bit",
            sys_sel_pref_tlvs(0x0080, CHANGE_DURATION_PERMANENT),
        ),
        (
            "high mode bit",
            sys_sel_pref_tlvs(0x8000 | GSM_UMTS_LTE, CHANGE_DURATION_PERMANENT),
        ),
        (
            "unknown change duration",
            sys_sel_pref_tlvs(GSM_UMTS_LTE, 0x02),
        ),
        ("mode preference of one byte", short_mode),
        ("change duration of two bytes", long_duration),
        ("TLV not on the rule", with_band),
        ("duplicate TLV", duplicate),
        ("truncated TLV", truncated),
        ("stray byte", stray),
    ];
    for (what, area) in cases {
        assert_eq!(
            status_of(&sys_sel_pref_with(area)?, &ctx(&active)),
            Some(Status::RefusedAllowlist),
            "{what}"
        );
    }
    Ok(())
}

#[test]
fn raw_operating_mode_is_refused_in_every_mode() -> TestResult {
    // A modem restart uses the typed modem_reset target. A raw DMS SetOperatingMode is refused
    // for every mode: online, low power, factory test, offline, reset, shutting down,
    // persistent low power and mode-only low power, and also for an unknown mode.
    let active = profile()?;
    for mode in [0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0xFF] {
        let mut request = qmi(QmiService::Dms, "SetOperatingMode")?;
        request.bytes = vec![0x01, 1, 0, mode];
        assert_eq!(
            status_of(&request, &ctx(&active)),
            Some(Status::RefusedAllowlist),
            "{mode:#04x}"
        );
    }
    Ok(())
}

#[test]
fn raw_configuration_activation_and_deactivation_are_refused() -> TestResult {
    // The PDC executor sends the activation itself after a selection. A raw activation,
    // deactivation or removal is never allowed.
    let active = profile()?;
    for name in ["ActivateConfig", "DeactivateConfig", "DeleteConfig"] {
        let mut request = qmi(QmiService::Pdc, name)?;
        request.bytes = vec![0x01, 4, 0, 1, 0, 0, 0];
        assert_eq!(
            status_of(&request, &ctx(&active)),
            Some(Status::RefusedAllowlist),
            "{name}"
        );
    }
    Ok(())
}

/// A `SetSelectedConfig` TLV area: one type-with-ID TLV.
fn select_tlvs(config_type: u32, id: &[u8]) -> Vec<u8> {
    let mut value = config_type.to_le_bytes().to_vec();
    value.push(u8::try_from(id.len()).unwrap_or(0));
    value.extend_from_slice(id);
    let mut area = vec![0x01];
    area.extend_from_slice(&u16::try_from(value.len()).unwrap_or(0).to_le_bytes());
    area.extend_from_slice(&value);
    area
}

#[test]
fn a_software_configuration_selection_passes_the_gate() -> TestResult {
    let active = profile()?;
    let mut request = qmi(QmiService::Pdc, "SetSelectedConfig")?;
    request.bytes = select_tlvs(1, b"cfg-test-001");
    let approved = check(&request, &ctx(&active)).map_err(|refusal| refusal.reason.to_owned())?;
    assert_eq!(approved.kind, MutationKind::Qmi);
    assert_eq!(approved.target, "qmi:36:0x0023");
    Ok(())
}

#[test]
fn a_configuration_selection_outside_the_rule_is_refused() -> TestResult {
    let active = profile()?;
    let mut token = select_tlvs(1, b"cfg");
    token.extend_from_slice(&[0x10, 4, 0, 1, 0, 0, 0]);
    let cases = [
        ("platform type", select_tlvs(0, b"cfg")),
        ("unknown type", select_tlvs(7, b"cfg")),
        ("empty id", select_tlvs(1, b"")),
        ("short id", vec![0x01, 6, 0, 1, 0, 0, 0, 3, b'a']),
        ("token TLV", token),
        ("no TLV", Vec::new()),
    ];
    for (name, area) in cases {
        let mut request = qmi(QmiService::Pdc, "SetSelectedConfig")?;
        request.bytes = area;
        assert_eq!(
            status_of(&request, &ctx(&active)),
            Some(Status::RefusedAllowlist),
            "{name}"
        );
    }
    Ok(())
}

// ----- Value size.

#[test]
fn any_modem_path_passes() -> TestResult {
    let active = profile()?;
    let request = efs_write("/nv/item_files/test/other", &[1]);
    assert!(check(&request, &ctx(&active)).is_ok());
    Ok(())
}

#[test]
fn value_larger_than_a_log_entry_is_refused() -> TestResult {
    let active = profile()?;
    let big = vec![0; MAX_VALUE_BYTES + 1];
    assert_eq!(
        status_of(&efs_write(FLAG_PATH, &big), &ctx(&active)),
        Some(Status::RefusedAllowlist)
    );
    assert!(
        check(
            &efs_write(FLAG_PATH, &vec![0; MAX_VALUE_BYTES]),
            &ctx(&active)
        )
        .is_ok()
    );
    Ok(())
}

#[test]
fn expected_previous_value_larger_than_a_log_entry_is_refused() -> TestResult {
    let active = profile()?;
    let mut request = efs_write(FLAG_PATH, &[1]);
    request.expect_prev = Some(ExpectPrev::PrevBytes(vec![0; MAX_VALUE_BYTES + 1]));
    assert_eq!(
        status_of(&request, &ctx(&active)),
        Some(Status::RefusedAllowlist)
    );
    Ok(())
}

#[test]
fn a_profile_without_writes_does_not_stop_a_write() -> TestResult {
    let no_profile = ActiveProfile::no_profile(Vec::new());
    assert!(!no_profile.writes_enabled());
    assert!(check(&efs_write(FLAG_PATH, &[1]), &ctx(&no_profile)).is_ok());
    assert!(check(&sys_sel_pref()?, &ctx(&no_profile)).is_ok());
    Ok(())
}

#[test]
fn qmi_message_not_on_the_allow_table_is_refused() -> TestResult {
    let active = profile()?;
    for (service, name) in [
        (QmiService::Uim, "WriteTransparent"),
        (QmiService::Voice, "DialCall"),
        (QmiService::Pdc, "DeleteConfig"),
        (QmiService::Nas, "NetworkScan"),
    ] {
        assert_eq!(
            status_of(&qmi(service, name)?, &ctx(&active)),
            Some(Status::RefusedAllowlist),
            "{name}"
        );
    }
    // An unknown message ID, and a known ID on the wrong service.
    let mut request = qmi(QmiService::Nas, "SetSysSelPref")?;
    request.target = Some(Target::QmiMsg(QmiMessage {
        service: Some(QmiService::Nas.id()),
        msg_id: Some(0xFFFF_FFFF),
    }));
    assert_eq!(
        status_of(&request, &ctx(&active)),
        Some(Status::RefusedAllowlist)
    );
    request.target = Some(Target::QmiMsg(QmiMessage {
        service: Some(QmiService::Uim.id()),
        msg_id: Some(0x0033),
    }));
    assert_eq!(
        status_of(&request, &ctx(&active)),
        Some(Status::RefusedAllowlist)
    );
    request.target = Some(Target::QmiMsg(QmiMessage {
        service: None,
        msg_id: Some(0x0033),
    }));
    assert_eq!(
        status_of(&request, &ctx(&active)),
        Some(Status::RefusedAllowlist)
    );
    Ok(())
}

#[test]
fn malformed_requests_are_refused() -> TestResult {
    let active = profile()?;
    let c = ctx(&active);

    let mut no_target = efs_write(FLAG_PATH, &[1]);
    no_target.target = None;
    assert_eq!(status_of(&no_target, &c), Some(Status::RefusedAllowlist));

    let mut unlink_with_value = efs_write(FLAG_PATH, &[1]);
    unlink_with_value.unlink = true;
    assert_eq!(
        status_of(&unlink_with_value, &c),
        Some(Status::RefusedAllowlist)
    );

    let mut unlink_qmi = qmi(QmiService::Nas, "SetSysSelPref")?;
    unlink_qmi.unlink = true;
    assert_eq!(status_of(&unlink_qmi, &c), Some(Status::RefusedAllowlist));

    let mut no_reset = efs_write(FLAG_PATH, &[]);
    no_reset.target = Some(Target::ModemReset(false));
    assert_eq!(status_of(&no_reset, &c), Some(Status::RefusedAllowlist));
    Ok(())
}

#[test]
fn network_type_targets_are_checked() -> TestResult {
    let active = profile()?;
    let c = ctx(&active);
    let net = |sim: i32, bitmask: u64, reason: Reason| {
        let mut request = efs_write(FLAG_PATH, &[]);
        request.target = Some(Target::NetworkType(NetworkTypeTarget {
            sim,
            bitmask,
            reason: reason.into(),
        }));
        request
    };
    assert!(check(&net(0, 0x1F, Reason::Enable2g), &c).is_ok());
    assert_eq!(
        status_of(&net(-1, 0x1F, Reason::User), &c),
        Some(Status::RefusedAllowlist)
    );
    assert_eq!(
        status_of(&net(4, 0x1F, Reason::User), &c),
        Some(Status::RefusedAllowlist)
    );
    assert_eq!(
        status_of(&net(0, 0, Reason::User), &c),
        Some(Status::RefusedAllowlist)
    );
    assert_eq!(
        status_of(&net(0, 0x1F, Reason::Unspecified), &c),
        Some(Status::RefusedAllowlist)
    );
    let mut unknown_reason = net(0, 0x1F, Reason::User);
    if let Some(Target::NetworkType(target)) = unknown_reason.target.as_mut() {
        target.reason = 99;
    }
    assert_eq!(
        status_of(&unknown_reason, &c),
        Some(Status::RefusedAllowlist)
    );
    Ok(())
}

#[test]
fn network_type_mask_needs_known_bits_only() -> TestResult {
    let active = profile()?;
    let c = ctx(&active);
    let net = |bitmask: u64| {
        let mut request = efs_write(FLAG_PATH, &[]);
        request.target = Some(Target::NetworkType(NetworkTypeTarget {
            sim: 0,
            bitmask,
            reason: Reason::User.into(),
        }));
        request
    };
    for good in [
        network_bits::GSM,
        network_bits::UMTS,
        network_bits::LTE,
        network_bits::NR,
        network_bits::LTE | network_bits::NR,
        network_bits::IWLAN,
        network_bits::CDMA | network_bits::EVDO_0,
        network_bits::KNOWN,
    ] {
        assert!(check(&net(good), &c).is_ok(), "{good:#x}");
    }
    for bad in [
        UNKNOWN_BIT_20,
        network_bits::LTE | UNKNOWN_BIT_20,
        network_bits::NR | UNKNOWN_BIT_63,
    ] {
        assert_eq!(
            status_of(&net(bad), &c),
            Some(Status::RefusedAllowlist),
            "{bad:#x}"
        );
    }
    Ok(())
}

#[test]
fn write_that_does_not_name_a_previous_value_is_applied() -> TestResult {
    let active = profile()?;
    let c = ctx(&active);
    let mut any = efs_write(FLAG_PATH, &[1]);
    any.expect_prev = Some(ExpectPrev::Any(true));
    assert!(check(&any, &c).is_ok());
    let mut any_false = efs_write(FLAG_PATH, &[1]);
    any_false.expect_prev = Some(ExpectPrev::Any(false));
    assert!(check(&any_false, &c).is_ok());
    let mut absent_false = efs_write(FLAG_PATH, &[1]);
    absent_false.expect_prev = Some(ExpectPrev::Absent(false));
    assert!(check(&absent_false, &c).is_ok());
    let mut none = efs_write(FLAG_PATH, &[1]);
    none.expect_prev = None;
    assert!(check(&none, &c).is_ok());
    // The rule covers every target, not only modem files.
    let mut qmi_any = sys_sel_pref()?;
    qmi_any.expect_prev = Some(ExpectPrev::Absent(false));
    assert!(check(&qmi_any, &c).is_ok());
    // An exact expectation passes too: previous bytes, or a file that must not exist yet.
    let mut absent = efs_write(FLAG_PATH, &[1]);
    absent.expect_prev = Some(ExpectPrev::Absent(true));
    assert!(check(&absent, &c).is_ok());
    assert!(check(&efs_write(FLAG_PATH, &[1]), &c).is_ok());
    Ok(())
}

// ----- Transaction.

#[test]
fn request_without_transaction_is_refused() -> TestResult {
    let active = profile()?;
    let mut request = efs_write(FLAG_PATH, &[1]);
    request.txn_id = 0;
    assert_eq!(
        status_of(&request, &ctx(&active)),
        Some(Status::RefusedNoTxn)
    );
    Ok(())
}
