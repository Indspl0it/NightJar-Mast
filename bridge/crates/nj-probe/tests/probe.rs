//! The whole probe over a fake phone tree and a fake modem.
//!
//! The reference fixture copies the probed values of the reference phone (OnePlus CPH2649),
//! and the test checks the draft against the shipped profile on every probed field. Build
//! fingerprint and modem strings are synthetic.

// Marked as test code so the test lint settings (unwrap allowed) also cover the helper
// functions, which are not #[test] functions themselves.
#![cfg(test)]

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use nj_diag::cmd::info::{ExtBuildId, Verno};
use nj_efs2::{DirEntry, DirListing, Efs2Path, EntryType};
use nj_probe::modem::{MAX_EFS_DEPTH, MAX_EFS_ENTRIES};
use nj_probe::parse::OtaCounts;
use nj_probe::{Modem, NoModem, ProbeOptions, RootFs, collect, collect_with_stop, walk_efs};
use nj_qrtr::Server;
use serde_json::Value;

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("nj-probe-{tag}-{}-{n}", std::process::id()));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn put(&self, path: &str, content: &str) {
        let full = self.0.join(path.trim_start_matches('/'));
        fs::create_dir_all(full.parent().unwrap()).unwrap();
        fs::write(full, content).unwrap();
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn entry(name: &str, entry_type: EntryType, size: u32) -> DirEntry {
    DirEntry {
        name: name.to_owned(),
        entry_type,
        mode: 0o644,
        size,
        atime: 0,
        mtime: 0,
        ctime: 0,
    }
}

/// A fake modem with a fixed QRTR map and an EFS tree given as a listing function.
struct FakeModem {
    servers: Vec<Server>,
    counts: Result<OtaCounts, String>,
    efs: fn(&str) -> Result<Vec<DirEntry>, String>,
    listed: Vec<String>,
    sampled: Option<Duration>,
}

impl Modem for FakeModem {
    fn servers(&mut self) -> Result<Vec<Server>, String> {
        Ok(self.servers.clone())
    }

    fn verno(&mut self) -> Result<Verno, String> {
        Ok(Verno {
            comp_date: "Jan 01 2026".to_owned(),
            comp_time: "00:00:00".to_owned(),
            rel_date: "Jan 01 2026".to_owned(),
            rel_time: "00:00:00".to_owned(),
            ver_dir: "testdir".to_owned(),
        })
    }

    fn ext_build_id(&mut self) -> Result<ExtBuildId, String> {
        Err("bad command".to_owned())
    }

    fn list_efs(&mut self, path: &Efs2Path) -> Result<DirListing, String> {
        self.listed.push(path.as_str().to_owned());
        let entries = (self.efs)(path.as_str())?;
        Ok(DirListing {
            entries,
            ..DirListing::default()
        })
    }

    fn ota_sample(&mut self, window: Duration) -> Result<OtaCounts, String> {
        self.sampled = Some(window);
        self.counts.clone()
    }
}

fn server(service: u32, version: u32, node: u32, port: u32) -> Server {
    Server::from_raw(service, version, node, port)
}

fn reference_servers() -> Vec<Server> {
    vec![
        server(4097, 1, 0, 35),
        server(2, 1, 0, 40),
        server(3, 1, 0, 41),
        server(11, 1, 0, 42),
        server(14, 1, 0, 43),
        server(21, 1, 0, 44),
        server(36, 1, 0, 45),
        server(4096, 1, 0, 46),
        server(42, 1, 5, 7),
    ]
}

fn reference_efs(path: &str) -> Result<Vec<DirEntry>, String> {
    match path {
        "/nv/item_files" => Ok(vec![
            entry("modem", EntryType::Directory, 0),
            entry("conf", EntryType::Directory, 0),
        ]),
        "/nv/item_files/modem" => Ok(vec![entry("geran", EntryType::Directory, 0)]),
        "/nv/item_files/modem/geran" => Ok(vec![entry("flag", EntryType::ImmovableFile, 1)]),
        "/nv/item_files/conf" => Err("modem error".to_owned()),
        _ => Ok(Vec::new()),
    }
}

fn reference_tree(tag: &str) -> TempDir {
    let dir = TempDir::new(tag);
    dir.put(
        "/system/build.prop",
        "ro.product.system.manufacturer=OnePlus\nro.build.fingerprint=generic/x/y:16/A/1:user/k\n",
    );
    dir.put(
        "/vendor/build.prop",
        "ro.product.manufacturer=OnePlus\nro.product.brand=OnePlus\nro.product.model=CPH2649\n\
         ro.build.fingerprint=OnePlus/CPH2649IN/TEST:16/TEST.000000.000/1:user/release-keys\n",
    );
    dir.put(
        "/vendor/etc/vintf/manifest.xml",
        "<manifest><hal format=\"aidl\"><name>android.hardware.radio.network</name>\
         <version>3</version></hal></manifest>",
    );
    dir.put(
        "/vendor/etc/vintf/manifest/oplus.xml",
        "<manifest><hal format=\"aidl\"><name>vendor.oplus.hardware.radio</name>\
         <version>1</version></hal></manifest>",
    );
    let partitions = ["modemst1", "modemst2", "fsg", "fsc", "persist", "devinfo"];
    for name in partitions.into_iter().chain(["modem_a", "modem_b"]) {
        dir.put(&format!("/dev/block/by-name/{name}"), "");
    }
    dir.put("/dev/block/by-name/boot_a", "");
    dir.put("/vendor/etc/gps.conf", "x");
    dir.put("/dev/diag", "");
    // A process table and a socket table without the bridge.
    dir.put("/proc/1/comm", "init\n");
    dir.put("/proc/1/cmdline", "/system/bin/init\0second_stage\0");
    dir.put("/proc/self/comm", "nightjar-mast-b\n");
    dir.put(
        "/proc/net/unix",
        &format!("{UNIX_HEADER}0000000000000000: 00000002 00000000 00010000 0001 01 7 @other\n"),
    );
    dir
}

const UNIX_HEADER: &str = "Num       RefCount Protocol Flags    Type St Inode Path\n";

fn reference_modem() -> FakeModem {
    FakeModem {
        servers: reference_servers(),
        counts: Ok(OtaCounts {
            encrypted: 120,
            plaintext: 0,
            other: 900,
        }),
        efs: reference_efs,
        listed: Vec::new(),
        sampled: None,
    }
}

fn shipped_profile() -> Value {
    let path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../../profiles/src/main/assets/devices/oneplus13-cph2649.json");
    serde_json::from_slice(&fs::read(path).unwrap()).unwrap()
}

#[test]
fn draft_matches_the_shipped_reference_profile_on_every_probed_field() {
    let tree = reference_tree("ref");
    let mut modem = reference_modem();
    let report = collect(&RootFs::new(&tree.0), &mut modem, ProbeOptions::default());
    let draft = serde_json::to_value(&report).unwrap()["draft"].clone();
    let shipped = shipped_profile();
    for field in [
        "schemaVersion",
        "match",
        "chipset",
        "backend",
        "qrtr_services",
        "ota_logs",
        "backup_partitions",
        // gps_conf is not compared: the shipped list is curated (the files the location
        // service reads, with roles and labels), and the probe cannot know which file that is.
    ] {
        assert_eq!(draft[field], shipped[field], "field {field}");
    }
    assert_eq!(draft["transports"]["diag"], shipped["transports"]["diag"]);
    assert_eq!(
        draft["transports"]["diag_cmd"],
        shipped["transports"]["diag_cmd"]
    );
    assert_eq!(modem.sampled, Some(Duration::from_secs(60)));
}

#[test]
fn evidence_holds_every_probed_surface() {
    let tree = reference_tree("evidence");
    let mut modem = reference_modem();
    let report = collect(&RootFs::new(&tree.0), &mut modem, ProbeOptions::default());
    let json = serde_json::to_value(&report).unwrap();
    assert_eq!(json["kind"], "nightjar-mast-probe-report");
    let evidence = &json["evidence"];
    assert_eq!(evidence["qrtr"]["nodes"], serde_json::json!([0, 5]));
    assert_eq!(evidence["qrtr"]["servers"].as_array().unwrap().len(), 9);
    assert_eq!(evidence["diag"]["reachable"], true);
    assert_eq!(evidence["diag"]["verno"]["ver_dir"], "testdir");
    assert_eq!(evidence["diag"]["errors"].as_array().unwrap().len(), 1);
    assert_eq!(evidence["ota"]["seconds"], 60);
    assert_eq!(evidence["ota"]["encrypted_ratio"], 1.0);
    assert_eq!(evidence["hal"]["iradio_version"], "aidl:3");
    assert_eq!(
        evidence["hal"]["oem_radio_hals"],
        serde_json::json!(["vendor.oplus.hardware.radio"])
    );
    assert_eq!(evidence["hal"]["manifests"].as_array().unwrap().len(), 2);
    let paths: Vec<&str> = evidence["efs"]["entries"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|e| e["path"].as_str())
        .collect();
    assert_eq!(
        paths,
        vec![
            "/nv/item_files/modem",
            "/nv/item_files/conf",
            "/nv/item_files/modem/geran",
            "/nv/item_files/modem/geran/flag",
        ]
    );
    assert_eq!(evidence["efs"]["failed"], 1);
    assert_eq!(
        evidence["nodes"]["qualcomm"],
        serde_json::json!(["/dev/diag"])
    );
    assert_eq!(evidence["nodes"]["shannon"], serde_json::json!([]));
    assert_eq!(
        json["unprobed"],
        serde_json::json!(["qdb", "mask_sets", "nv_allowlist", "oem", "quirks"])
    );
    // The draft never holds a writable NV item.
    assert_eq!(json["draft"]["nv_allowlist"], serde_json::json!([]));
}

#[test]
fn without_a_modem_every_modem_field_is_unknown() {
    let tree = TempDir::new("nomodem");
    let report = collect(&RootFs::new(&tree.0), &mut NoModem, ProbeOptions::default());
    let json = serde_json::to_value(&report).unwrap();
    let draft = &json["draft"];
    assert_eq!(draft["chipset"], "unknown");
    assert_eq!(draft["ota_logs"], "unknown");
    assert_eq!(draft["transports"]["diag"], "none");
    assert!(draft["transports"].get("diag_cmd").is_none());
    assert_eq!(draft["qrtr_services"], serde_json::json!({}));
    assert_eq!(draft["profile"], "unknown-device");
    assert!(json["evidence"]["qrtr"]["error"].is_string());
    assert_eq!(json["evidence"]["diag"]["reachable"], false);
}

#[test]
fn a_skipped_or_failed_sample_gives_unknown() {
    let tree = reference_tree("skip");
    let mut modem = reference_modem();
    let report = collect(
        &RootFs::new(&tree.0),
        &mut modem,
        ProbeOptions {
            ota_seconds: 0,
            efs_walk: true,
        },
    );
    assert_eq!(report.draft.ota_logs, "unknown");
    assert_eq!(modem.sampled, None);

    let mut failing = reference_modem();
    failing.counts = Err("original masks NOT restored".to_owned());
    let report = collect(&RootFs::new(&tree.0), &mut failing, ProbeOptions::default());
    assert_eq!(report.draft.ota_logs, "unknown");
    assert!(report.evidence.ota.error.unwrap().contains("NOT restored"));
}

#[test]
fn plaintext_ota_frames_give_plaintext() {
    let tree = reference_tree("plain");
    let mut modem = reference_modem();
    modem.counts = Ok(OtaCounts {
        encrypted: 0,
        plaintext: 50,
        other: 3,
    });
    let report = collect(&RootFs::new(&tree.0), &mut modem, ProbeOptions::default());
    assert_eq!(report.draft.ota_logs, "plaintext");
}

/// Runs the probe over `tree` and returns the OTA error text and whether it sampled. It also
/// checks that a refused run locked the masks before the first DIAG request (so no saved
/// masks are restored) and says so in the DIAG evidence.
fn ota_result(tree: &TempDir) -> (Option<String>, bool) {
    let mut modem = reference_modem();
    let report = collect(&RootFs::new(&tree.0), &mut modem, ProbeOptions::default());
    if modem.sampled.is_none() {
        assert_eq!(report.draft.ota_logs, "unknown");
    }
    let skipped = report.evidence.diag.mask_access_skipped.clone();
    if let Some(why) = &skipped {
        assert!(why.contains("no sample"), "{why}");
        assert!(modem.sampled.is_none());
    }
    (report.evidence.ota.error, modem.sampled.is_some())
}

#[test]
fn a_running_bridge_process_refuses_the_sample() {
    let tree = reference_tree("bridgecmd");
    tree.put("/proc/4321/comm", "nightjar-mast-b\n");
    tree.put(
        "/proc/4321/cmdline",
        "/data/adb/nightjar-mast/bin/nightjar-mast-bridge\0daemon\0--level\0l2\0",
    );
    let (error, sampled) = ota_result(&tree);
    assert!(!sampled);
    assert!(error.unwrap().contains("bridge process runs (pid 4321)"));
}

#[test]
fn a_matching_comm_alone_is_not_the_bridge() {
    // The kernel cuts comm to 15 bytes, so the exact path is the only proof.
    let tree = reference_tree("commonly");
    tree.put("/proc/4321/comm", "nightjar-mast-b\n");
    tree.put("/proc/4321/cmdline", "/bin/other\0");
    let (error, sampled) = ota_result(&tree);
    assert!(sampled, "{error:?}");
    assert_eq!(error, None);
}

#[test]
fn an_open_bridge_socket_refuses_the_sample() {
    let tree = reference_tree("bridgesock");
    tree.put(
        "/proc/net/unix",
        &format!(
            "{UNIX_HEADER}0000000000000000: 00000002 00000000 00010000 0001 01 9 @nightjar_mast_bridge\n"
        ),
    );
    let (error, sampled) = ota_result(&tree);
    assert!(!sampled);
    assert!(error.unwrap().contains("bridge socket is open"));
}

#[test]
fn an_unknown_bridge_state_refuses_the_sample() {
    // No socket table: the state is unknown, so the sample does not run.
    let tree = reference_tree("nosockets");
    fs::remove_file(tree.0.join("proc/net/unix")).unwrap();
    let (error, sampled) = ota_result(&tree);
    assert!(!sampled);
    assert!(error.unwrap().contains("bridge state is unknown"));

    // No process folder at all.
    let tree = reference_tree("noproc");
    fs::remove_dir_all(tree.0.join("proc")).unwrap();
    let (error, sampled) = ota_result(&tree);
    assert!(!sampled);
    assert!(error.unwrap().contains("process list"));
}

#[test]
fn a_running_bridge_locks_the_masks_also_without_a_sample() {
    let tree = reference_tree("lockonly");
    tree.put(
        "/proc/4321/cmdline",
        "/data/adb/nightjar-mast/bin/nightjar-mast-bridge\0daemon\0",
    );
    let mut modem = reference_modem();
    let report = collect(
        &RootFs::new(&tree.0),
        &mut modem,
        ProbeOptions {
            ota_seconds: 0,
            efs_walk: true,
        },
    );
    let skipped = report.evidence.diag.mask_access_skipped.unwrap_or_default();
    assert!(skipped.contains("pid 4321"), "{skipped}");
    // The read-only DIAG steps still run.
    assert_eq!(
        report.evidence.diag.verno.map(|v| v.ver_dir).as_deref(),
        Some("testdir")
    );

    // With the bridge stopped, the report has no such field.
    let tree = reference_tree("unlocked");
    let mut modem = reference_modem();
    let report = collect(
        &RootFs::new(&tree.0),
        &mut modem,
        ProbeOptions {
            ota_seconds: 0,
            efs_walk: true,
        },
    );
    let json = serde_json::to_value(&report).unwrap();
    assert!(
        json["evidence"]["diag"]
            .get("mask_access_skipped")
            .is_none()
    );
}

#[test]
fn a_bridge_name_in_a_longer_name_is_not_the_bridge() {
    let tree = reference_tree("lookalike");
    tree.put("/proc/88/comm", "nightjar-mast-b\n");
    tree.put(
        "/proc/88/cmdline",
        "/data/adb/nightjar-mast/bin/nightjar-mast-bridge-test\0",
    );
    // The same file name under another folder is not the bridge either.
    tree.put("/proc/89/cmdline", "/tmp/nightjar-mast-bridge\0");
    let (error, sampled) = ota_result(&tree);
    assert!(sampled, "{error:?}");
    assert_eq!(error, None);
}

#[test]
fn a_stop_request_skips_the_sample_and_the_efs_walk() {
    let tree = reference_tree("stop");
    let mut modem = reference_modem();
    let stop = AtomicBool::new(true);
    let report = collect_with_stop(
        &RootFs::new(&tree.0),
        &mut modem,
        ProbeOptions::default(),
        &stop,
    );
    assert_eq!(modem.sampled, None);
    assert!(modem.listed.is_empty());
    assert_eq!(
        report.evidence.ota.error.as_deref(),
        Some("stopped by a signal")
    );
    assert_eq!(
        report.evidence.efs.errors,
        vec!["stopped by a signal".to_owned()]
    );
    assert_eq!(report.draft.ota_logs, "unknown");
    // The file steps still ran.
    assert_eq!(report.draft.chipset, "qualcomm");
}

#[test]
fn the_efs_walk_can_be_turned_off_while_the_other_steps_run() {
    let tree = reference_tree("no-efs-walk");
    let mut modem = reference_modem();
    let stop = AtomicBool::new(false);
    let report = collect_with_stop(
        &RootFs::new(&tree.0),
        &mut modem,
        ProbeOptions {
            ota_seconds: 0,
            efs_walk: false,
        },
        &stop,
    );
    assert!(modem.listed.is_empty());
    assert_eq!(
        report.evidence.efs.errors,
        vec!["EFS walk not asked for".to_owned()]
    );
    // The read-only file and modem steps still ran.
    assert_eq!(report.draft.chipset, "qualcomm");
    assert!(!report.evidence.qrtr.servers.is_empty());
}

fn deep_efs(path: &str) -> Result<Vec<DirEntry>, String> {
    // Every folder holds one folder `d`, without end.
    let _ = path;
    Ok(vec![entry("d", EntryType::Directory, 0)])
}

#[test]
fn efs_walk_stops_at_depth_eight() {
    let mut modem = reference_modem();
    modem.efs = deep_efs;
    let walk = walk_efs(&mut modem);
    assert!(walk.truncated);
    assert_eq!(walk.listings, MAX_EFS_DEPTH);
    let deepest = walk.nodes.last().unwrap().path.matches("/d").count();
    assert_eq!(u32::try_from(deepest).unwrap(), MAX_EFS_DEPTH);
}

fn wide_efs(path: &str) -> Result<Vec<DirEntry>, String> {
    if path == "/nv/item_files" {
        Ok((0..1000)
            .map(|i| entry(&format!("d{i}"), EntryType::Directory, 0))
            .collect())
    } else {
        Ok((0..100)
            .map(|i| entry(&format!("f{i}"), EntryType::File, 1))
            .collect())
    }
}

#[test]
fn efs_walk_stops_at_the_entry_limit() {
    let mut modem = reference_modem();
    modem.efs = wide_efs;
    let walk = walk_efs(&mut modem);
    assert!(walk.truncated);
    assert_eq!(walk.nodes.len(), MAX_EFS_ENTRIES);
}

fn link_efs(path: &str) -> Result<Vec<DirEntry>, String> {
    if path == "/nv/item_files" {
        Ok(vec![
            entry("ln", EntryType::Link, 0),
            entry("odd", EntryType::Unknown(9), 0),
            entry("bad/name", EntryType::File, 0),
        ])
    } else {
        Err("must not be listed".to_owned())
    }
}

#[test]
fn efs_walk_never_follows_links_or_unknown_types() {
    let mut modem = reference_modem();
    modem.efs = link_efs;
    let walk = walk_efs(&mut modem);
    assert_eq!(modem.listed, vec!["/nv/item_files".to_owned()]);
    let kinds: Vec<&str> = walk.nodes.iter().map(|n| n.kind).collect();
    assert_eq!(kinds, vec!["link", "unknown"]);
    assert_eq!(walk.failed, 1);
}
