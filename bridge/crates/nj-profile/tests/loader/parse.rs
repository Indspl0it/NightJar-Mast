//! Parsing: every field the bridge uses, unknown fields ignored, missing required fields fall
//! back to the generic profile with writes disabled.

use nj_profile::model::{
    Applies, GENERIC_NFLOG_GROUPS, GENERIC_PROFILE_ID, GpsConf, GpsConfRole, NflogGroups, QdbRole,
    QdbSource, QrtrEndpoint, REQUEST_NAS_SUBSCRIPTION_BIND, Revert, SsidRange,
};
use nj_profile::parse::parse_verified;
use nj_profile::{Origin, Profile};
use serde_json::{Value, json};

use crate::support::{
    MAIN_GUID, MAIN_SHA, OEM_SHA, TestResult, bytes, f3_map_json, profile_json, remove, set,
};

#[test]
fn every_field_the_bridge_uses_is_parsed() -> TestResult {
    let active = parse_verified(&bytes(&profile_json())?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert!(active.writes_enabled());
    assert!(active.problems.is_empty());
    let p = &active.profile;
    assert_eq!(p.id, "test-phone");
    assert_eq!(p.version, 3);
    // QRTR hints and DIAG ports.
    assert_eq!(p.qrtr_services.get("nas"), Some(&3));
    assert_eq!(p.qrtr_services.len(), 3);
    assert_eq!(p.transports.diag.as_deref(), Some("qrtr"));
    assert_eq!(
        p.transports.diag_cmd,
        Some(QrtrEndpoint {
            svc: 4097,
            version: 1,
            node: 0,
            port: 35
        })
    );
    assert_eq!(p.transports.dci.map(|d| d.port), Some(38));
    // Log transport order.
    assert_eq!(p.transports.log_order, ["dci", "diag_router", "mdlog"]);
    // Known modem clients.
    assert_eq!(p.transports.known_modem_clients.len(), 1);
    assert_eq!(
        p.transports
            .known_modem_clients
            .first()
            .map(|c| c.process.as_str()),
        Some("test.process")
    );
    // Mask sets.
    let masks = p.mask_sets.as_ref().ok_or("mask sets")?;
    assert_eq!(masks.standard.base.as_deref(), Some("vendor_diag_cfg"));
    assert_eq!(masks.standard.ssids.len(), 2);
    assert_eq!(
        masks.standard.ssids.first().map(|s| s.level_mask),
        Some(u32::MAX)
    );
    assert_eq!(masks.standard.ssids.get(1).map(|s| s.level_mask), Some(255));
    assert_eq!(
        masks.research.ssid_ranges,
        [SsidRange {
            first: 3000,
            last: 3013,
            level_mask: u32::MAX
        }]
    );
    assert_eq!(
        masks.standard.log_codes.first().map(|r| (r.first, r.last)),
        Some((45056, 45311))
    );
    // qdb sha256 and paths.
    let qdb = p.qdb.as_ref().ok_or("qdb")?;
    assert_eq!(qdb.source, QdbSource::ModemPartition);
    assert_eq!(qdb.path, "image/test/qdsp6m.qdb");
    assert_eq!(qdb.f3_map, "test-modem-1.0");
    let main = p.main_qdb().ok_or("main qdb")?;
    assert_eq!(main.guid, MAIN_GUID);
    assert_eq!(main.sha256, MAIN_SHA);
    assert_eq!(main.role, Some(QdbRole::Main));
    assert_eq!(main.build_id.as_deref(), Some("TEST.MODEM.1.0-00001"));
    assert_eq!(qdb.qdbs.get(1).map(|q| q.sha256), Some(OEM_SHA));
    // nv_allowlist.
    let nv = p.nv_allowlist.first().ok_or("nv entry")?;
    assert_eq!(nv.path, "/nv/item_files/test/feature_flag");
    assert_eq!(nv.max_bytes, 1);
    assert!(nv.writable);
    assert_eq!(nv.applies, Applies::OnModemRestart);
    assert_eq!(nv.revert, Revert::RestorePrev);
    // Partition list.
    assert_eq!(p.backup_partitions, ["modemst1", "modemst2"]);
    // A plain profile carries no F3 map.
    assert!(p.f3_map.is_none());
    assert!(active.source_sha256.is_some());
    Ok(())
}

#[test]
fn unknown_fields_are_ignored_at_every_level() -> TestResult {
    let mut value = profile_json();
    if let Some(top) = value.as_object_mut() {
        top.insert("future_top_level".into(), json!({ "x": [1, 2, 3] }));
    }
    if let Some(transports) = value
        .pointer_mut("/transports")
        .and_then(Value::as_object_mut)
    {
        transports.insert("future_transport".into(), json!("anything"));
    }
    if let Some(entry) = value
        .pointer_mut("/nv_allowlist/0")
        .and_then(Value::as_object_mut)
    {
        entry.insert("future_flag".into(), json!(true));
    }
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile,
        parse_verified(&bytes(&profile_json())?).profile
    );
    Ok(())
}

#[test]
fn gps_conf_entries_are_parsed_in_order() -> TestResult {
    let mut value = profile_json();
    assert!(set(
        &mut value,
        "/gps_conf",
        json!([
            {
                "path": "/odm/etc/gps.conf",
                "verified": true,
                "role": "hal_gps",
                "selinux_label": "u:object_r:vendor_configs_file:s0",
                "applies": "reboot"
            },
            { "path": "/odm/etc/izat.conf", "role": "hal_izat" },
            "/vendor/etc/gps.conf"
        ]),
    ));
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile.gps_conf,
        vec![
            GpsConf {
                path: "/odm/etc/gps.conf".to_owned(),
                role: GpsConfRole::HalGps,
                selinux_label: Some("u:object_r:vendor_configs_file:s0".to_owned()),
            },
            GpsConf {
                path: "/odm/etc/izat.conf".to_owned(),
                role: GpsConfRole::HalIzat,
                selinux_label: None,
            },
            GpsConf {
                path: "/vendor/etc/gps.conf".to_owned(),
                role: GpsConfRole::HalGps,
                selinux_label: None,
            },
        ]
    );
    Ok(())
}

#[test]
fn a_bad_gps_conf_entry_is_left_out_and_the_profile_stays_signed() -> TestResult {
    let mut value = profile_json();
    assert!(set(
        &mut value,
        "/gps_conf",
        json!([
            "relative/gps.conf",
            "/odm/../etc/gps.conf",
            "/odm//etc/gps.conf",
            { "path": "/odm/etc/gps.conf", "role": "modem" },
            { "path": "/odm/etc/gps.conf", "selinux_label": "u:r:magisk:s0" },
            { "role": "hal_gps" },
            42,
            "/system/etc/gps_debug.conf"
        ]),
    ));
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert!(active.writes_enabled());
    assert_eq!(active.profile.gps_conf.len(), 1);
    assert_eq!(
        active.profile.gps_conf.first().map(|c| c.path.as_str()),
        Some("/system/etc/gps_debug.conf")
    );
    assert_eq!(active.problems.len(), 7, "{:?}", active.problems);
    Ok(())
}

#[test]
fn image_roots_are_kept_and_bad_ones_are_left_out() -> TestResult {
    let mut value = profile_json();
    value["mcfg_image_roots"] = json!([
        "/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_sw",
        "relative/path",
        "/vendor/../etc",
        "/data/local/tmp",
        "/proc/self",
        "/sys",
        "/odm/mcfg"
    ]);
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile.mcfg_image_roots,
        vec![
            "/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_sw".to_owned(),
            "/odm/mcfg".to_owned()
        ]
    );
    assert_eq!(active.problems.len(), 5, "{:?}", active.problems);
    Ok(())
}

#[test]
fn a_profile_without_image_roots_has_none() -> TestResult {
    let active = parse_verified(&bytes(&profile_json())?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert!(active.profile.mcfg_image_roots.is_empty());
    Ok(())
}

#[test]
fn fields_the_bridge_does_not_use_may_be_missing() -> TestResult {
    let mut value = profile_json();
    for pointer in [
        "/match",
        "/chipset",
        "/backend",
        "/ota_logs",
        "/gps_conf",
        "/oem",
        "/quirks",
    ] {
        assert!(remove(&mut value, pointer), "{pointer}");
    }
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    Ok(())
}

fn assert_generic_fallback(value: &Value, label: &str) -> TestResult {
    let active = parse_verified(&bytes(value)?);
    assert_eq!(active.origin, Origin::Fallback, "{label}");
    assert!(!active.writes_enabled(), "{label}");
    assert_eq!(active.profile, Profile::generic(), "{label}");
    assert_eq!(active.profile.id, GENERIC_PROFILE_ID);
    assert!(active.profile.nv_allowlist.is_empty(), "{label}");
    assert!(!active.problems.is_empty(), "{label}");
    Ok(())
}

#[test]
fn each_missing_required_field_falls_back_to_generic_with_writes_disabled() -> TestResult {
    let required = [
        "/schemaVersion",
        "/profile",
        "/version",
        "/transports",
        "/transports/diag",
        "/transports/diag_cmd/port",
        "/transports/dci/version",
        "/transports/known_modem_clients/0/process",
        "/qrtr_services",
        "/qdb",
        "/qdb/source",
        "/qdb/path",
        "/qdb/f3_map",
        "/qdb/qdbs",
        "/qdb/qdbs/0/guid",
        "/qdb/qdbs/0/sha256",
        "/mask_sets",
        "/mask_sets/minimal",
        "/mask_sets/standard",
        "/mask_sets/research",
        "/mask_sets/research/ssid_ranges/0/last",
        "/nv_allowlist",
        "/nv_allowlist/0/path",
        "/nv_allowlist/0/encoding",
        "/nv_allowlist/0/max_bytes",
        "/nv_allowlist/0/applies",
        "/nv_allowlist/0/revert",
        "/backup_partitions",
    ];
    for pointer in required {
        let mut value = profile_json();
        assert!(remove(&mut value, pointer), "{pointer}");
        assert_generic_fallback(&value, pointer)?;
    }
    Ok(())
}

#[test]
fn missing_field_problem_names_the_field() -> TestResult {
    let mut value = profile_json();
    assert!(remove(&mut value, "/qdb/path"));
    let active = parse_verified(&bytes(&value)?);
    assert!(
        active.problems.iter().any(|p| p.contains("qdb.path")),
        "{:?}",
        active.problems
    );
    Ok(())
}

#[test]
fn bad_values_fall_back_to_generic() -> TestResult {
    let cases: [(&str, Value); 25] = [
        ("/schemaVersion", json!(2)),
        ("/profile", json!("Bad Id")),
        ("/version", json!(0)),
        ("/version", json!(-1)),
        ("/transports/diag", json!("QRTR")),
        ("/transports/diag_cmd/port", json!(4_294_967_296_u64)),
        ("/transports/log_order", json!(["dci", "dci"])),
        (
            "/transports/log_order",
            json!(["a", "b", "c", "d", "e", "f", "g", "h", "i"]),
        ),
        ("/qrtr_services", json!({ "Bad": 1 })),
        ("/qdb/source", json!("network")),
        ("/qdb/path", json!("../etc/passwd")),
        ("/qdb/qdbs", json!([])),
        (
            "/qdb/qdbs/0/guid",
            json!("01010101-0101-0101-0101-010101010101"),
        ),
        ("/qdb/qdbs/0/sha256", json!("11")),
        (
            "/qdb/qdbs/1/guid",
            json!("01010101010101010101010101010101"),
        ),
        ("/qdb/qdbs/1/role", json!("main")),
        ("/mask_sets/minimal", json!({})),
        ("/mask_sets/research/ssid_ranges/0/first", json!(4000)),
        ("/mask_sets/minimal/ssids/0/ssid", json!(70000)),
        ("/nv_allowlist/0/path", json!("/nv/../x")),
        ("/nv_allowlist/0/max_bytes", json!(65537)),
        ("/nv_allowlist/0/applies", json!("sometime")),
        ("/backup_partitions", json!(["modemst1", "modemst1"])),
        ("/backup_partitions", json!(["bad/name"])),
        ("/transports", json!("qrtr")),
    ];
    for (pointer, new) in cases {
        let mut value = profile_json();
        assert!(set(&mut value, pointer, new.clone()), "{pointer}");
        assert_generic_fallback(&value, &format!("{pointer} = {new}"))?;
    }
    Ok(())
}

#[test]
fn the_mtrace_client_table_is_parsed_in_order() -> TestResult {
    let active = parse_verified(&bytes(&profile_json())?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    let masks = active.profile.mask_sets.as_ref().ok_or("mask sets")?;
    let table: Vec<(u16, u16)> = masks
        .research
        .mtrace_clients
        .iter()
        .map(|e| (e.client, e.level_mask))
        .collect();
    assert_eq!(table, [(13, 3), (47, 7), (83, 0)]);
    // A set without the field has no table.
    assert!(masks.standard.mtrace_clients.is_empty());
    assert!(masks.minimal.mtrace_clients.is_empty());
    Ok(())
}

#[test]
fn a_set_with_only_a_client_table_is_not_empty() -> TestResult {
    let mut value = profile_json();
    assert!(set(
        &mut value,
        "/mask_sets/minimal",
        json!({ "mtrace_clients": [{ "client": 1, "level_mask": 1 }] })
    ));
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    Ok(())
}

#[test]
fn a_bad_mtrace_client_table_falls_back_to_generic() -> TestResult {
    let cases: [(&str, Value); 5] = [
        (
            "/mask_sets/research/mtrace_clients",
            json!([{ "client": 13, "level_mask": 3 }, { "client": 13, "level_mask": 1 }]),
        ),
        (
            "/mask_sets/research/mtrace_clients",
            json!([{ "level_mask": 3 }]),
        ),
        (
            "/mask_sets/research/mtrace_clients",
            json!([{ "client": 13 }]),
        ),
        (
            "/mask_sets/research/mtrace_clients",
            json!([{ "client": 70000, "level_mask": 3 }]),
        ),
        (
            "/mask_sets/research/mtrace_clients",
            json!([{ "client": 13, "level_mask": 65536 }]),
        ),
    ];
    for (pointer, new) in cases {
        let mut value = profile_json();
        assert!(set(&mut value, pointer, new.clone()), "{pointer}");
        assert_generic_fallback(&value, &format!("{pointer} = {new}"))?;
    }
    // More than 256 entries.
    let many: Vec<Value> = (0..257)
        .map(|client| json!({ "client": client, "level_mask": 1 }))
        .collect();
    let mut value = profile_json();
    assert!(set(
        &mut value,
        "/mask_sets/research/mtrace_clients",
        Value::Array(many)
    ));
    assert_generic_fallback(&value, "257 Mtrace clients")
}

#[test]
fn bad_documents_fall_back_to_generic() -> TestResult {
    for text in ["", "not json", "[]", "null", "42", "{", "{\"profile\": 7}"] {
        let active = parse_verified(text.as_bytes());
        assert_eq!(active.origin, Origin::Fallback, "{text:?}");
        assert!(!active.writes_enabled());
        assert_eq!(active.profile, Profile::generic());
    }
    Ok(())
}

#[test]
fn deeply_nested_json_does_not_crash() -> TestResult {
    let deep = format!("{}{}", "[".repeat(100_000), "]".repeat(100_000));
    let active = parse_verified(deep.as_bytes());
    assert_eq!(active.origin, Origin::Fallback);
    Ok(())
}

#[test]
fn duplicate_member_falls_back_to_generic() -> TestResult {
    let text = String::from_utf8(bytes(&profile_json())?)?;
    // The app parser and the bridge must never read two different values from one file.
    let doubled = text.replacen(
        "\"profile\":\"test-phone\"",
        "\"profile\":\"test-phone\",\"profile\":\"other-phone\"",
        1,
    );
    assert_ne!(doubled, text);
    let active = parse_verified(doubled.as_bytes());
    assert_eq!(active.origin, Origin::Fallback);
    // A duplicate deep inside the document counts too.
    let nested = text.replacen("\"port\":38", "\"port\":38,\"port\":39", 1);
    assert_ne!(nested, text);
    assert_eq!(parse_verified(nested.as_bytes()).origin, Origin::Fallback);
    Ok(())
}

#[test]
fn writable_defaults_to_true_and_false_is_kept() -> TestResult {
    let mut value = profile_json();
    if let Some(entry) = value
        .pointer_mut("/nv_allowlist/0")
        .and_then(Value::as_object_mut)
    {
        entry.insert("writable".into(), json!(false));
    }
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(
        active.profile.nv_allowlist.first().map(|e| e.writable),
        Some(false)
    );
    Ok(())
}

#[test]
fn main_qdb_is_the_first_entry_when_no_role_is_given() -> TestResult {
    let mut value = profile_json();
    assert!(remove(&mut value, "/qdb/qdbs/0/role"));
    assert!(remove(&mut value, "/qdb/qdbs/1/role"));
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.profile.main_qdb().map(|q| q.sha256), Some(MAIN_SHA));
    Ok(())
}

#[test]
fn bundle_carries_the_f3_map() -> TestResult {
    let bundle = json!({ "profile": profile_json(), "f3_map": f3_map_json(), "future": 1 });
    let active = parse_verified(&bytes(&bundle)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    let map = active.profile.f3_map.as_ref().ok_or("f3 map")?;
    assert_eq!(map.id, "test-modem-1.0");
    assert_eq!(map.version, 2);
    let round_trip: Value = serde_json::from_slice(&map.json)?;
    assert_eq!(round_trip, f3_map_json());
    Ok(())
}

#[test]
fn bundle_without_f3_map_is_valid() -> TestResult {
    let bundle = json!({ "profile": profile_json() });
    let active = parse_verified(&bytes(&bundle)?);
    assert_eq!(active.origin, Origin::Signed);
    assert!(active.profile.f3_map.is_none());
    Ok(())
}

#[test]
fn bad_f3_map_keeps_the_profile_and_drops_the_map() -> TestResult {
    let mut wrong_id = f3_map_json();
    assert!(set(&mut wrong_id, "/map", json!("other-modem")));
    let mut no_rules = f3_map_json();
    assert!(remove(&mut no_rules, "/rules"));
    let mut bad_version = f3_map_json();
    assert!(set(&mut bad_version, "/schemaVersion", json!(9)));
    let mut too_many = f3_map_json();
    assert!(set(
        &mut too_many,
        "/rules",
        Value::Array(vec![json!({}); 1025])
    ));
    for map in [wrong_id, no_rules, bad_version, too_many, json!("text")] {
        let bundle = json!({ "profile": profile_json(), "f3_map": map });
        let active = parse_verified(&bytes(&bundle)?);
        assert_eq!(active.origin, Origin::Signed, "{map}");
        assert!(active.writes_enabled());
        assert!(active.profile.f3_map.is_none(), "{map}");
        assert!(!active.problems.is_empty(), "{map}");
    }
    Ok(())
}

#[test]
fn bundle_with_a_broken_profile_falls_back_to_generic() -> TestResult {
    let mut profile = profile_json();
    assert!(remove(&mut profile, "/nv_allowlist"));
    let bundle = json!({ "profile": profile, "f3_map": f3_map_json() });
    assert_generic_fallback(&bundle, "bundle")
}

#[test]
fn problem_list_never_grows_past_its_limit() -> TestResult {
    let mut value = profile_json();
    let many: Vec<Value> = (0..64)
        .map(|n| {
            json!({
                "path": format!("/nv/bad//{n}"),
                "encoding": "u8_bool",
                "max_bytes": 1,
                "applies": "live",
                "revert": "restore_prev",
                "verified_on": []
            })
        })
        .collect();
    assert!(set(&mut value, "/nv_allowlist", Value::Array(many)));
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Fallback);
    assert_eq!(active.problems.len(), nj_profile::model::MAX_PROBLEMS);
    Ok(())
}

#[test]
fn a_profile_without_device_lists_uses_the_generic_values() -> TestResult {
    let active = parse_verified(&bytes(&profile_json())?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    let p = &active.profile;
    assert!(p.unsupported_requests.is_empty());
    assert!(!p.is_request_unsupported(REQUEST_NAS_SUBSCRIPTION_BIND));
    assert!(p.qrtr_not_on_modem.is_empty());
    assert_eq!(p.nflog_groups, None);
    assert_eq!(p.nflog_groups_or_generic(), GENERIC_NFLOG_GROUPS);
    assert_eq!(GENERIC_NFLOG_GROUPS.observe, 41);
    assert_eq!(GENERIC_NFLOG_GROUPS.reject, 42);
    Ok(())
}

#[test]
fn unsupported_requests_keep_known_kinds_once_and_drop_the_rest() -> TestResult {
    let mut value = profile_json();
    value["unsupported_requests"] = json!([
        "nas_subscription_bind",
        "nas_subscription_bind",
        "something_else"
    ]);
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile.unsupported_requests,
        vec![REQUEST_NAS_SUBSCRIPTION_BIND.to_owned()]
    );
    assert!(
        active
            .profile
            .is_request_unsupported(REQUEST_NAS_SUBSCRIPTION_BIND)
    );
    assert_eq!(active.problems.len(), 1, "{:?}", active.problems);
    Ok(())
}

#[test]
fn qrtr_not_on_modem_keeps_only_listed_services() -> TestResult {
    let mut value = profile_json();
    value["qrtr_not_on_modem"] = json!(["uim", "uim", "tftp"]);
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(active.profile.qrtr_not_on_modem, vec!["uim".to_owned()]);
    assert!(active.profile.qrtr_service_not_on_modem("uim"));
    assert!(!active.profile.qrtr_service_not_on_modem("nas"));
    assert_eq!(active.problems.len(), 1, "{:?}", active.problems);
    Ok(())
}

#[test]
fn nflog_groups_are_read_and_bad_pairs_fall_back() -> TestResult {
    let mut value = profile_json();
    value["nflog_groups"] = json!({ "observe": 51, "reject": 52 });
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile.nflog_groups_or_generic(),
        NflogGroups {
            observe: 51,
            reject: 52
        }
    );
    for bad in [
        json!({ "observe": 51 }),
        json!({ "observe": 7, "reject": 7 }),
        json!({ "observe": 0, "reject": 9 }),
        json!({ "observe": 70000, "reject": 9 }),
    ] {
        let mut value = profile_json();
        value["nflog_groups"] = bad;
        let active = parse_verified(&bytes(&value)?);
        assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
        assert_eq!(active.profile.nflog_groups, None);
        assert_eq!(
            active.profile.nflog_groups_or_generic(),
            GENERIC_NFLOG_GROUPS
        );
        assert_eq!(active.problems.len(), 1, "{:?}", active.problems);
    }
    Ok(())
}

#[test]
fn the_generic_profile_and_a_plain_profile_list_no_uploader_package() -> TestResult {
    let generic = Profile::generic();
    assert!(generic.log_uploader_packages.is_empty());
    assert!(generic.modem_fs_partitions.is_empty());
    let active = parse_verified(&bytes(&profile_json())?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert!(active.profile.log_uploader_packages.is_empty());
    assert!(active.profile.modem_fs_partitions.is_empty());
    Ok(())
}

#[test]
fn uploader_packages_come_from_the_oem_blocks() -> TestResult {
    let mut value = profile_json();
    value["oem"] = json!({
        "vendor": {
            "keylog_types": { "x": 1 },
            "log_upload_packages": ["com.vendor.statistics", "bad name", "com.vendor.statistics"]
        },
        "other": { "unrelated": ["a"] }
    });
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile.log_uploader_packages,
        vec!["com.vendor.statistics".to_owned()]
    );
    assert_eq!(active.problems.len(), 1, "{:?}", active.problems);
    Ok(())
}

#[test]
fn provider_row_recipes_come_from_the_oem_blocks() -> TestResult {
    let mut value = profile_json();
    value["oem"] = json!({
        "vendor": {
            "row_revert_freezer": [
                "uri=content://com.vendor.provider/app_info",
                "key=pkg_name",
                "columns=optimize_value,background_value"
            ],
            "row_revert_nokey": ["uri=content://com.vendor.provider/x", "columns=a"],
            "row_revert_nocolumns": ["uri=content://com.vendor.provider/x", "key=k"],
            "row_revert_Bad": ["uri=content://a", "key=k", "columns=a"],
            "row_revert_notalist": { "uri": "x" },
            "unrelated": ["a"]
        },
        "zother": {
            "row_revert_freezer": ["uri=content://other/x", "key=k", "columns=a"]
        }
    });
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile.provider_row_reverts,
        vec![nj_profile::ProviderRowRecipe {
            id: "freezer".to_owned(),
            uri: "content://com.vendor.provider/app_info".to_owned(),
            key_column: "pkg_name".to_owned(),
            columns: vec!["optimize_value".to_owned(), "background_value".to_owned()],
        }]
    );
    // nokey, nocolumns, Bad, notalist and the repeated id are each left out with a note.
    assert_eq!(active.problems.len(), 5, "{:?}", active.problems);
    assert!(
        nj_profile::ActiveProfile::no_profile(Vec::new())
            .profile
            .provider_row_reverts
            .is_empty()
    );
    Ok(())
}

#[test]
fn modem_fs_partitions_keep_only_partition_names() -> TestResult {
    let mut value = profile_json();
    value["modem_fs_partitions"] = json!(["modemst2", "bad/name", "modemst2"]);
    let active = parse_verified(&bytes(&value)?);
    assert_eq!(active.origin, Origin::Signed, "{:?}", active.problems);
    assert_eq!(
        active.profile.modem_fs_partitions,
        vec!["modemst2".to_owned()]
    );
    assert_eq!(active.problems.len(), 1, "{:?}", active.problems);
    Ok(())
}
