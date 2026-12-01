//! The one write ban that stays, the IMEI, tried through every public path that the bridge uses
//! to change the modem: it is refused, and the refusal happens before any I/O.
//!
//! The public paths are the ones the IPC handler of the bridge calls for an app request:
//!
//! * a `WriteRequest` (modem file, QMI message) through the guarded writer gate;
//! * a raw DIAG command through the DIAG IMEI check;
//! * a modem file system request through the read-only check of the EFS2 client.
//!
//! The same test binary runs on the host and, cross-compiled, on a lab device (never on a daily
//! phone). It sends nothing to a modem. The seccomp socket refusal has its own device test in
//! `nj-sandbox`.

use nj_diag::allow::{IMEI_NV_ITEM, NV_WRITE, Refusal};
use nj_efs2::wire::{Op, check_read_only};
use nj_profile::ActiveProfile;
use nj_profile::parse::parse_verified;
use nj_proto::v1::WriteRequest;
use nj_proto::v1::write_request::{ExpectPrev, Target};
use nj_proto::v1::write_result::Status;
use nj_writer::bans::Ban;
use nj_writer::gate::{GateContext, check};

type TestResult = Result<(), Box<dyn std::error::Error>>;

/// A synthetic signed profile with writes enabled. Its allow-list names an item below the
/// numbered NV folder as writable, to show that the IMEI ban wins over the allow-list.
const PROFILE: &str = r#"{
  "schemaVersion": 1,
  "profile": "test-phone",
  "version": 1,
  "transports": { "diag": "qrtr" },
  "qrtr_services": {},
  "qdb": {
    "source": "modem_partition",
    "path": "image/test/qdsp6m.qdb",
    "f3_map": "test-modem-1.0",
    "qdbs": [{
      "guid": "01010101010101010101010101010101",
      "sha256": "1111111111111111111111111111111111111111111111111111111111111111"
    }]
  },
  "mask_sets": {
    "minimal": { "ssids": [{ "ssid": 3000 }] },
    "standard": { "ssids": [{ "ssid": 3000 }] },
    "research": { "ssids": [{ "ssid": 3000 }] }
  },
  "nv_allowlist": [
    {
      "path": "/nv/num/550",
      "encoding": "raw",
      "max_bytes": 8,
      "writable": true,
      "applies": "on_modem_restart",
      "revert": "restore_prev"
    },
    {
      "path": "/nv/num/1943",
      "encoding": "raw",
      "max_bytes": 8,
      "writable": true,
      "applies": "on_modem_restart",
      "revert": "restore_prev"
    }
  ],
  "backup_partitions": ["modemst1"]
}"#;

fn profile() -> ActiveProfile {
    parse_verified(PROFILE.as_bytes())
}

fn request(target: Target) -> WriteRequest {
    WriteRequest {
        txn_id: 7,
        action_id: String::from("ban_test"),
        target: Some(target),
        bytes: vec![1],
        unlink: false,
        expect_prev: Some(ExpectPrev::PrevBytes(vec![0])),
        request_id: 0,
    }
}

/// Every spelling of the IMEI item that the gate must refuse, with the ban it must get.
const IMEI_PATHS: &[(&str, Ban)] = &[
    ("/nv/num/550", Ban::ImeiNv),
    ("/nv/num/00550", Ban::ImeiNv),
    ("/nvm/num/550", Ban::ImeiNv),
    ("/nvm/context1/550", Ban::ImeiNv),
    ("/nv/num/550_1", Ban::ImeiNv),
    ("/nv/item_files/../num/550", Ban::NonCanonicalPath),
    ("/nv//num/550", Ban::NonCanonicalPath),
];

#[test]
fn every_spelling_of_the_imei_item_is_refused_by_the_gate() -> TestResult {
    let active = profile();
    let ctx = GateContext {
        profile: &active,
        research_on: false,
    };
    for (path, ban) in IMEI_PATHS {
        let refusal = check(&request(Target::EfsPath((*path).to_owned())), &ctx)
            .err()
            .ok_or_else(|| format!("a write to {path} passed the gate"))?;
        assert_eq!(refusal.status, Status::RefusedNeverTouch, "{path}");
        assert_eq!(refusal.ban, Some(*ban), "{path}");
        // The same path as a file removal is refused too.
        let unlink = WriteRequest {
            unlink: true,
            bytes: Vec::new(),
            expect_prev: Some(ExpectPrev::PrevBytes(vec![0])),
            ..request(Target::EfsPath((*path).to_owned()))
        };
        assert!(
            check(&unlink, &ctx).is_err(),
            "a removal of {path} passed the gate"
        );
    }
    Ok(())
}

#[test]
fn the_imei_ban_wins_over_the_allow_list_and_other_numbered_items_pass() -> TestResult {
    let active = profile();
    let ctx = GateContext {
        profile: &active,
        research_on: false,
    };
    let refusal = check(&request(Target::EfsPath("/nv/num/550".to_owned())), &ctx)
        .err()
        .ok_or("the allow-listed IMEI path passed the gate")?;
    assert_eq!(refusal.ban, Some(Ban::ImeiNv));
    assert!(
        check(&request(Target::EfsPath("/nv/num/1943".to_owned())), &ctx).is_ok(),
        "another numbered item on the allow-list is refused"
    );
    Ok(())
}

#[test]
fn a_diag_nv_write_of_the_imei_item_is_refused_and_any_other_item_passes() {
    let item = IMEI_NV_ITEM.to_le_bytes();
    for request in [
        vec![NV_WRITE, item[0], item[1]],
        vec![NV_WRITE, item[0], item[1], 0x00, 0x10, 0x00, 0x00, 0x01],
    ] {
        let refused = nj_diag::allow::check(&request);
        assert_eq!(
            refused,
            Err(Refusal::ImeiWrite { opcode: NV_WRITE }),
            "{request:02X?}"
        );
    }
    let other = 0x0551_u16.to_le_bytes();
    assert!(nj_diag::allow::check(&[NV_WRITE, other[0], other[1], 0x00]).is_ok());
}

#[test]
fn the_modem_file_system_path_refuses_every_change() {
    // Every EFS2 command code: only the read side passes, and OPEN only read-only.
    let read_side: Vec<u16> = Op::ALL.iter().map(|op| op.code()).collect();
    for code in 0u16..=0x00FF {
        let [lo, hi] = code.to_le_bytes();
        let request = [0x4B, 0x13, lo, hi, 0, 0, 0, 0];
        match check_read_only(&request) {
            Ok(op) => assert!(read_side.contains(&op.code()), "code 0x{code:04X}"),
            Err(_) => assert!(!read_side.contains(&code) || code == Op::Open.code()),
        }
    }
    // OPEN with a write flag (O_WRONLY 1, O_RDWR 2, O_CREAT 0x40) is refused.
    let [lo, hi] = Op::Open.code().to_le_bytes();
    for flag in [1i32, 2, 0x41, 0x242] {
        let mut request = vec![0x4B, 0x13, lo, hi];
        request.extend_from_slice(&flag.to_le_bytes());
        assert!(check_read_only(&request).is_err(), "open flag {flag:#x}");
    }
}
