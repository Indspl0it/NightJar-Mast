//! The gate for research writes: research mode, the research QMI table, the TLV structure check
//! and the IMEI check of a PDC `LoadConfig` image.

use nj_proto::v1::WriteRequest;
use nj_proto::v1::write_request::{ExpectPrev, QmiMessage, Target};
use nj_proto::v1::write_result::Status;
use nj_qmi::{KNOWN_MUTATING, MAX_TLV_AREA_LEN, QmiService};
use nj_writer::bans::{self, Ban};
use nj_writer::gate::load_config::LOAD_CONFIG;
use nj_writer::gate::qmi::{RESEARCH_QMI, research_message};
use nj_writer::gate::{MutationKind, RESEARCH_MODE_OFF, Refusal, check};
use nj_writer::log::RESEARCH_ACTION_ID;

use crate::mcfg::{self, Item};
use crate::support::{FLAG_PATH, TestResult, ctx, efs_write, profile, research_ctx};

/// A request with the research action ID for one QMI message.
fn research_qmi(service: u32, msg_id: u32, area: Vec<u8>) -> WriteRequest {
    WriteRequest {
        txn_id: 7,
        action_id: RESEARCH_ACTION_ID.to_owned(),
        target: Some(Target::QmiMsg(QmiMessage {
            service: Some(service),
            msg_id: Some(msg_id),
        })),
        bytes: area,
        unlink: false,
        expect_prev: Some(ExpectPrev::Any(true)),
        request_id: 0,
    }
}

fn dms_set_operating_mode(area: Vec<u8>) -> WriteRequest {
    research_qmi(QmiService::Dms.id(), 0x002E, area)
}

fn load_config(area: Vec<u8>) -> WriteRequest {
    research_qmi(QmiService::Pdc.id(), u32::from(LOAD_CONFIG), area)
}

type Checked<T> = Result<T, Box<dyn std::error::Error>>;

/// The refusal of a request, or `None` when the gate approves it.
fn refusal(request: &WriteRequest, research_on: bool) -> Checked<Option<Refusal>> {
    let active = profile()?;
    let context = if research_on {
        research_ctx(&active)
    } else {
        ctx(&active)
    };
    Ok(check(request, &context).err())
}

fn status(request: &WriteRequest, research_on: bool) -> Checked<Option<Status>> {
    Ok(refusal(request, research_on)?.map(|r| r.status))
}

const SET_MODE_ONLINE: [u8; 4] = [0x01, 1, 0, 0x00];

#[test]
fn a_research_qmi_write_is_refused_while_research_mode_is_off() -> TestResult {
    let request = dms_set_operating_mode(SET_MODE_ONLINE.to_vec());
    let refused = refusal(&request, false)?;
    assert_eq!(refused.map(|r| r.status), Some(Status::RefusedAllowlist));
    assert_eq!(refused.map(|r| r.reason), Some(RESEARCH_MODE_OFF));
    assert_eq!(refused.and_then(|r| r.ban), None);
    Ok(())
}

#[test]
fn a_research_qmi_write_passes_while_research_mode_is_on() -> TestResult {
    let active = profile()?;
    let request = dms_set_operating_mode(SET_MODE_ONLINE.to_vec());
    let approved = check(&request, &research_ctx(&active)).map_err(|r| r.reason)?;
    assert_eq!(approved.kind, MutationKind::Qmi);
    assert_eq!(approved.target, "qmi:2:0x002e");
    Ok(())
}

#[test]
fn the_research_table_holds_every_known_mutating_message() {
    assert_eq!(RESEARCH_QMI.len(), KNOWN_MUTATING.len());
    for entry in KNOWN_MUTATING {
        assert!(RESEARCH_QMI.contains(entry), "{entry:?}");
    }
}

#[test]
fn every_message_of_the_research_table_is_sent_with_research_mode_on() -> TestResult {
    let active = profile()?;
    for (service, msg_id, name) in RESEARCH_QMI {
        let area = if *service == QmiService::Pdc && *msg_id == LOAD_CONFIG {
            mcfg::whole_request(&mcfg::clean_image())
        } else {
            vec![0x10, 2, 0, 0xAA, 0xBB]
        };
        let request = research_qmi(service.id(), u32::from(*msg_id), area);
        let approved =
            check(&request, &research_ctx(&active)).map_err(|r| format!("{name}: {}", r.reason))?;
        assert_eq!(approved.kind, MutationKind::Qmi, "{name}");
        assert_eq!(
            status(&request, false)?,
            Some(Status::RefusedAllowlist),
            "{name} with research mode off"
        );
    }
    Ok(())
}

#[test]
fn a_message_outside_the_research_table_is_refused() -> TestResult {
    // NAS GetSysSelPref is a read message, 0x0099 is no message the bridge knows, and a message
    // ID that does not fit 16 bits is no QMI message.
    for (service, msg_id) in [
        (QmiService::Nas.id(), 0x0034),
        (QmiService::Nas.id(), 0x0099),
        (QmiService::Nas.id(), 0x0001_0021),
        (QmiService::Voice.id(), 0x0024),
        (99, 0x0021),
    ] {
        let request = research_qmi(service, msg_id, Vec::new());
        let refused = refusal(&request, true)?;
        assert_eq!(
            refused.map(|r| r.status),
            Some(Status::RefusedAllowlist),
            "{service} {msg_id:#x}"
        );
        assert_eq!(
            refused.map(|r| r.reason),
            Some("the QMI message is not on the research table")
        );
    }
    assert_eq!(research_message(QmiService::Nas.id(), 0x0001_0021), None);
    assert!(research_message(QmiService::Nas.id(), 0x0021).is_some());
    Ok(())
}

#[test]
fn an_unknown_device_management_message_is_banned_as_a_possible_imei_write() -> TestResult {
    for research_on in [false, true] {
        let request = research_qmi(QmiService::Dms.id(), 0x0001, Vec::new());
        let refused = refusal(&request, research_on)?;
        assert_eq!(refused.map(|r| r.status), Some(Status::RefusedNeverTouch));
        assert_eq!(refused.and_then(|r| r.ban), Some(Ban::ImeiQmi));
        // The same message from a feature, not from research, is banned too.
        let feature = WriteRequest {
            action_id: String::from("feature"),
            ..request
        };
        assert_eq!(
            refusal(&feature, research_on)?.map(|r| r.status),
            Some(Status::RefusedNeverTouch)
        );
    }
    Ok(())
}

#[test]
fn the_qmi_ban_names_only_unknown_device_management_messages() {
    assert_eq!(bans::check_qmi(QmiService::Dms.id(), 0x002E), None);
    assert_eq!(bans::check_qmi(QmiService::Nas.id(), 0x0033), None);
    assert_eq!(bans::check_qmi(QmiService::Nas.id(), 0x0001), None);
    assert_eq!(
        bans::check_qmi(QmiService::Dms.id(), 0x0001),
        Some(Ban::ImeiQmi)
    );
    assert_eq!(
        bans::check_qmi(QmiService::Dms.id(), 0x0001_002E),
        Some(Ban::ImeiQmi)
    );
    assert_eq!(Ban::ImeiQmi.name(), "imei_qmi");
}

#[test]
fn a_research_tlv_area_must_be_whole_tlvs() -> TestResult {
    let over = vec![0_u8; MAX_TLV_AREA_LEN.saturating_add(1)];
    let cases: [(&str, Vec<u8>); 4] = [
        ("truncated value", vec![0x01, 0x05, 0x00, 0xAA]),
        ("stray byte", vec![0x01, 0x01, 0x00, 0x00, 0x09]),
        (
            "duplicate type",
            vec![0x01, 0x01, 0x00, 0x00, 0x01, 0x01, 0x00, 0x01],
        ),
        ("area over the cap", over),
    ];
    for (what, area) in cases {
        assert_eq!(
            status(&dms_set_operating_mode(area), true)?,
            Some(Status::RefusedAllowlist),
            "{what}"
        );
    }
    Ok(())
}

#[test]
fn a_research_write_does_not_check_the_values_of_the_tlvs() -> TestResult {
    // Operating mode 0xFF does not exist. A feature write refuses it. A research write sends it.
    let request = dms_set_operating_mode(vec![0x01, 1, 0, 0xFF]);
    assert_eq!(status(&request, true)?, None);
    let feature = WriteRequest {
        action_id: String::from("feature"),
        ..request
    };
    assert_eq!(
        status(&feature, true)?,
        Some(Status::RefusedAllowlist),
        "research mode does not widen a feature write"
    );
    Ok(())
}

#[test]
fn a_feature_qmi_write_keeps_its_rules_whatever_the_research_state() -> TestResult {
    let load = WriteRequest {
        action_id: String::from("feature"),
        ..load_config(mcfg::whole_request(&mcfg::clean_image()))
    };
    for research_on in [false, true] {
        assert_eq!(
            status(&load, research_on)?,
            Some(Status::RefusedAllowlist),
            "LoadConfig is not a feature message"
        );
    }
    Ok(())
}

#[test]
fn a_research_write_needs_a_transaction() -> TestResult {
    let request = WriteRequest {
        txn_id: 0,
        ..dms_set_operating_mode(SET_MODE_ONLINE.to_vec())
    };
    assert_eq!(status(&request, true)?, Some(Status::RefusedNoTxn));
    Ok(())
}

#[test]
fn a_research_efs_write_needs_research_mode() -> TestResult {
    let request = WriteRequest {
        action_id: RESEARCH_ACTION_ID.to_owned(),
        ..efs_write("/nv/item_files/test/anything", &[1])
    };
    let refused = refusal(&request, false)?;
    assert_eq!(refused.map(|r| r.status), Some(Status::RefusedAllowlist));
    assert_eq!(refused.map(|r| r.reason), Some(RESEARCH_MODE_OFF));
    assert_eq!(status(&request, true)?, None);
    Ok(())
}

#[test]
fn a_feature_efs_write_does_not_need_research_mode() -> TestResult {
    let request = efs_write(FLAG_PATH, &[1]);
    assert_eq!(status(&request, false)?, None);
    assert_eq!(status(&request, true)?, None);
    Ok(())
}

#[test]
fn the_imei_ban_holds_for_a_research_efs_write_with_research_mode_on() -> TestResult {
    let request = WriteRequest {
        action_id: RESEARCH_ACTION_ID.to_owned(),
        ..efs_write("/nv/num/550", &[1])
    };
    for research_on in [false, true] {
        assert_eq!(
            refusal(&request, research_on)?.and_then(|r| r.ban),
            Some(Ban::ImeiNv)
        );
    }
    Ok(())
}

#[test]
fn a_load_with_a_clean_image_passes() -> TestResult {
    let request = load_config(mcfg::whole_request(&mcfg::clean_image()));
    assert_eq!(status(&request, true)?, None);
    Ok(())
}

#[test]
fn a_load_of_an_image_with_the_imei_nv_item_is_banned() -> TestResult {
    let image = mcfg::image(&[
        Item::File("/nv/item_files/modem/test/flag", &[1]),
        Item::Nv(550, &[0; 9]),
    ]);
    let refused = refusal(&load_config(mcfg::whole_request(&image)), true)?;
    assert_eq!(refused.map(|r| r.status), Some(Status::RefusedNeverTouch));
    assert_eq!(refused.and_then(|r| r.ban), Some(Ban::ImeiNv));
    Ok(())
}

#[test]
fn a_load_of_an_image_with_a_banned_path_is_banned() -> TestResult {
    for (path, ban) in [
        ("/nv/num/550", Ban::ImeiNv),
        ("/nvm/num/550", Ban::ImeiNv),
        ("/nvm/context1/550_1", Ban::ImeiNv),
        ("/nv//num/550", Ban::NonCanonicalPath),
    ] {
        let image = mcfg::image(&[Item::File(path, &[1])]);
        let refused = refusal(&load_config(mcfg::whole_request(&image)), true)?;
        assert_eq!(
            refused.map(|r| r.status),
            Some(Status::RefusedNeverTouch),
            "{path}"
        );
        assert_eq!(refused.and_then(|r| r.ban), Some(ban), "{path}");
    }
    Ok(())
}

#[test]
fn an_imei_load_is_refused_while_research_mode_is_off() -> TestResult {
    let image = mcfg::image(&[Item::Nv(550, &[0; 9])]);
    let refused = refusal(&load_config(mcfg::whole_request(&image)), false)?;
    assert_eq!(refused.map(|r| r.status), Some(Status::RefusedAllowlist));
    assert_eq!(refused.map(|r| r.reason), Some(RESEARCH_MODE_OFF));
    Ok(())
}

#[test]
fn a_load_that_the_bridge_cannot_check_is_refused() -> TestResult {
    let clean = mcfg::clean_image();
    let unknown_kind = mcfg::image(&[Item::Nv(1943, &[1]), Item::Other(3, &[0; 6])]);
    let cases: Vec<(&str, Vec<u8>)> = vec![
        ("not an image", mcfg::whole_request(b"this is not an image")),
        (
            "an item of an unknown kind",
            mcfg::whole_request(&unknown_kind),
        ),
        ("no config chunk TLV", vec![0x10, 1, 0, 0]),
        ("an empty area", Vec::new()),
        (
            "a second TLV",
            [mcfg::whole_request(&clean), vec![0x10, 1, 0, 0]].concat(),
        ),
        (
            "an unknown config type",
            mcfg::load_request(5, b"cfg-test", clean.len(), &clean),
        ),
        (
            "an empty ID",
            mcfg::load_request(1, b"", clean.len(), &clean),
        ),
        (
            "a total size of zero",
            mcfg::load_request(1, b"cfg-test", 0, &clean),
        ),
        (
            "a total size over the image limit",
            mcfg::load_request(1, b"cfg-test", 5 * 1024 * 1024, &clean),
        ),
        (
            "a chunk longer than the total size",
            mcfg::load_request(1, b"cfg-test", clean.len().saturating_sub(1), &clean),
        ),
        (
            "an empty chunk",
            mcfg::load_request(1, b"cfg-test", clean.len(), &[]),
        ),
    ];
    for (what, area) in cases {
        assert_eq!(
            status(&load_config(area), true)?,
            Some(Status::RefusedAllowlist),
            "{what}"
        );
    }
    Ok(())
}

#[test]
fn a_chunk_of_a_longer_image_is_decided_by_the_executor_not_the_gate() -> TestResult {
    // The gate has no state. It checks the layout and lets a partial chunk pass.
    let image = mcfg::clean_image();
    let head = image.get(..40).unwrap_or_default();
    let request = load_config(mcfg::load_request(1, b"cfg-test", image.len(), head));
    assert_eq!(status(&request, true)?, None);
    Ok(())
}
