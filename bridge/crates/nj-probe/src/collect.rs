//! Runs every probe step and builds the report.
//!
//! Each step is independent: a failed step leaves its evidence empty with an error text, and
//! the draft gets the safe value (`unknown`, `none`, empty). A failure never stops the probe.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use nj_diag::cmd::{DIAG_CMD_VERSION, DIAG_SERVICE};
use nj_efs2::path::ITEM_FILES_ROOT;
use nj_qrtr::Server;

use crate::bridge_check::bridge_state;
use crate::fs::Fs;
use crate::modem::{MAX_EFS_DEPTH, Modem, walk_efs};
use crate::parse::{
    HalEntry, MAX_HALS, MAX_TEXT_FILE, OtaCounts, bounded, iradio_version, manifest_hals,
    oem_radio_hals, prop_value,
};
use crate::report::{
    BuildEvidence, BuildIdEvidence, DiagEvidence, Draft, EfsEntryEvidence, EfsEvidence, Endpoint,
    Evidence, GpsConf, HalEvidence, MatchRule, NodeEvidence, OtaEvidence, QrtrEvidence,
    REPORT_KIND, REPORT_VERSION, Report, ServerEvidence, Transports, VernoEvidence,
};
use crate::stop::stop_flag;

/// Default OTA sample length.
pub const DEFAULT_OTA_SECONDS: u64 = 60;

/// Longest OTA sample.
pub const MAX_OTA_SECONDS: u64 = 600;

/// What to run.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ProbeOptions {
    /// OTA sample length in seconds, at most [`MAX_OTA_SECONDS`]. 0 skips the sample.
    pub ota_seconds: u64,
    /// True walks the modem file system tree. False skips the walk; its evidence then says
    /// [`EFS_WALK_SKIPPED`].
    pub efs_walk: bool,
}

impl Default for ProbeOptions {
    fn default() -> Self {
        Self {
            ota_seconds: DEFAULT_OTA_SECONDS,
            efs_walk: true,
        }
    }
}

/// The error text of an EFS walk that the options turned off.
pub const EFS_WALK_SKIPPED: &str = "EFS walk not asked for";

/// Build property files, in the order the property service loads them. A later file wins.
pub const PROP_FILES: [&str; 6] = [
    "/system/build.prop",
    "/system_ext/etc/build.prop",
    "/vendor/build.prop",
    "/odm/etc/build.prop",
    "/product/etc/build.prop",
    "/vendor/odm/etc/build.prop",
];

/// VINTF manifest files and folders.
pub const VINTF_FILES: [&str; 4] = [
    "/vendor/etc/vintf/manifest.xml",
    "/odm/etc/vintf/manifest.xml",
    "/system/etc/vintf/manifest.xml",
    "/vendor/manifest.xml",
];

/// VINTF manifest fragment folders.
pub const VINTF_DIRS: [&str; 4] = [
    "/vendor/etc/vintf/manifest",
    "/odm/etc/vintf/manifest",
    "/system/etc/vintf/manifest",
    "/system_ext/etc/vintf/manifest",
];

/// Most manifest files read.
pub const MAX_MANIFESTS: usize = 128;

/// QMI service names that a profile may list, with their QRTR service numbers.
pub const KNOWN_SERVICES: [(&str, u32); 7] = [
    ("dms", 2),
    ("nas", 3),
    ("uim", 11),
    ("rmtfs", 14),
    ("efs", 21),
    ("pdc", 36),
    ("tftp", 4096),
];

/// Partitions that a profile backs up, in profile order.
pub const KNOWN_PARTITIONS: [&str; 9] = [
    "modemst1", "modemst2", "fsg", "fsc", "persist", "devinfo", "modem_a", "modem_b", "modem",
];

/// Folders of named partition links.
pub const BY_NAME_DIRS: [&str; 2] = ["/dev/block/by-name", "/dev/block/bootdevice/by-name"];

/// GNSS configuration files.
pub const GPS_CONF_FILES: [&str; 3] = [
    "/vendor/etc/gps.conf",
    "/system/etc/gps.conf",
    "/odm/etc/gps.conf",
];

/// Qualcomm modem nodes.
pub const QUALCOMM_NODES: [&str; 3] = ["/dev/diag", "/sys/bus/rpmsg", "/sys/class/remoteproc"];

/// Samsung Shannon modem nodes.
pub const SHANNON_NODES: [&str; 4] = [
    "/dev/umts_ipc0",
    "/dev/umts_boot0",
    "/dev/umts_router",
    "/dev/nr_ipc0",
];

/// MediaTek modem nodes.
pub const MEDIATEK_NODES: [&str; 4] = [
    "/dev/ccci_ioctl0",
    "/dev/ccci_md1_sta",
    "/dev/ccci_monitor",
    "/proc/ccci_md_info",
];

/// Fields that the probe never fills. `qdb` and `mask_sets` are required and left out; the
/// others hold a safe empty value that a person must review.
pub const UNPROBED: [&str; 5] = ["qdb", "mask_sets", "nv_allowlist", "oem", "quirks"];

/// The error text of a step that a stop request skipped.
pub const STOPPED: &str = "stopped by a signal";

/// Runs every step and builds the report. The process-wide stop flag
/// ([`crate::stop::stop_flag`]) ends the modem steps early.
pub fn collect(fs: &dyn Fs, modem: &mut dyn Modem, options: ProbeOptions) -> Report {
    collect_with_stop(fs, modem, options, &stop_flag())
}

/// [`collect`] with the stop flag `stop`. When `stop` is set, the OTA sample and the EFS walk
/// are skipped and their evidence says [`STOPPED`]. The file steps still run, because they
/// only read files and end fast.
pub fn collect_with_stop(
    fs: &dyn Fs,
    modem: &mut dyn Modem,
    options: ProbeOptions,
    stop: &AtomicBool,
) -> Report {
    let build = build_evidence(fs);
    let qrtr = qrtr_evidence(modem);
    let diag_server = qrtr
        .servers
        .iter()
        .find(|s| s.service == DIAG_SERVICE && s.version == DIAG_CMD_VERSION)
        .copied();
    let (diag, ota, efs) = if diag_server.is_some() {
        // Checked before the first DIAG request. While the bridge can own the log, the probe
        // takes no sample.
        let mask_refusal = bridge_state(fs).sample_refusal();
        let mut diag = diag_evidence(modem);
        diag.mask_access_skipped = mask_refusal
            .as_deref()
            .map(|why| bounded(&format!("{why}; no sample")));
        let ota = ota_evidence(fs, modem, options, stop, mask_refusal.as_deref());
        let efs = if stop.load(Ordering::SeqCst) {
            EfsEvidence {
                root: ITEM_FILES_ROOT,
                max_depth: MAX_EFS_DEPTH,
                errors: vec![STOPPED.to_owned()],
                ..EfsEvidence::default()
            }
        } else if !options.efs_walk {
            EfsEvidence {
                root: ITEM_FILES_ROOT,
                max_depth: MAX_EFS_DEPTH,
                errors: vec![EFS_WALK_SKIPPED.to_owned()],
                ..EfsEvidence::default()
            }
        } else {
            efs_evidence(modem)
        };
        (diag, ota, efs)
    } else {
        let skipped = Some("no DIAG command service on QRTR".to_owned());
        let ota = OtaEvidence {
            error: skipped.clone(),
            ..OtaEvidence::default()
        };
        let efs = EfsEvidence {
            root: ITEM_FILES_ROOT,
            max_depth: MAX_EFS_DEPTH,
            errors: skipped.iter().cloned().collect(),
            ..EfsEvidence::default()
        };
        (DiagEvidence::default(), ota, efs)
    };
    let hal = hal_evidence(fs);
    let nodes = node_evidence(fs);
    let draft = draft(fs, &build, &qrtr, diag_server, &ota, &nodes);
    Report {
        kind: REPORT_KIND,
        report_version: REPORT_VERSION,
        draft,
        evidence: Evidence {
            build,
            qrtr,
            diag,
            ota,
            hal,
            efs,
            nodes,
        },
        unprobed: UNPROBED.to_vec(),
    }
}

fn text(fs: &dyn Fs, path: &str) -> Option<String> {
    fs.read(path, MAX_TEXT_FILE)
        .map(|bytes| String::from_utf8_lossy(&bytes).into_owned())
}

/// The last value of the first key in `keys` that any file sets, keys tried in order.
/// The phone model from the live property service. Only Android has it.
#[cfg(target_os = "android")]
fn live_model() -> Option<String> {
    nj_qrtr::props::system_property("ro.product.model")
}

#[cfg(not(target_os = "android"))]
fn live_model() -> Option<String> {
    None
}

fn prop(texts: &[String], keys: &[&str]) -> Option<String> {
    keys.iter()
        .find_map(|key| texts.iter().rev().find_map(|t| prop_value(t, key)))
}

fn build_evidence(fs: &dyn Fs) -> BuildEvidence {
    let mut evidence = BuildEvidence::default();
    let mut texts = Vec::new();
    for path in PROP_FILES {
        if let Some(t) = text(fs, path) {
            evidence.files_read.push(path);
            texts.push(t);
        }
    }
    evidence.manufacturer = prop(
        &texts,
        &[
            "ro.product.manufacturer",
            "ro.product.system.manufacturer",
            "ro.product.vendor.manufacturer",
        ],
    );
    evidence.brand = prop(
        &texts,
        &[
            "ro.product.brand",
            "ro.product.system.brand",
            "ro.product.vendor.brand",
        ],
    );
    // The live property service sees every partition, also OEM ones that the file list misses.
    evidence.model = live_model().or_else(|| {
        prop(
            &texts,
            &[
                "ro.product.model",
                "ro.product.system.model",
                "ro.product.vendor.model",
            ],
        )
    });
    evidence.fingerprint = prop(
        &texts,
        &[
            "ro.build.fingerprint",
            "ro.system.build.fingerprint",
            "ro.vendor.build.fingerprint",
        ],
    );
    evidence
}

fn server_evidence(s: &Server) -> ServerEvidence {
    ServerEvidence {
        service: s.service,
        version: s.version,
        instance: s.instance,
        node: s.node,
        port: s.port,
    }
}

fn qrtr_evidence(modem: &mut dyn Modem) -> QrtrEvidence {
    match modem.servers() {
        Ok(servers) => {
            let mut list: Vec<ServerEvidence> = servers.iter().map(server_evidence).collect();
            list.sort_by_key(|s| (s.service, s.node, s.port, s.version, s.instance));
            list.dedup();
            let nodes: BTreeSet<u32> = list.iter().map(|s| s.node).collect();
            QrtrEvidence {
                nodes: nodes.into_iter().collect(),
                servers: list,
                error: None,
            }
        }
        Err(e) => QrtrEvidence {
            error: Some(bounded(&e)),
            ..QrtrEvidence::default()
        },
    }
}

fn diag_evidence(modem: &mut dyn Modem) -> DiagEvidence {
    let mut evidence = DiagEvidence::default();
    match modem.verno() {
        Ok(v) => {
            evidence.verno = Some(VernoEvidence {
                comp_date: bounded(&v.comp_date),
                comp_time: bounded(&v.comp_time),
                rel_date: bounded(&v.rel_date),
                rel_time: bounded(&v.rel_time),
                ver_dir: bounded(&v.ver_dir),
            });
        }
        Err(e) => evidence.errors.push(bounded(&format!("VERNO: {e}"))),
    }
    match modem.ext_build_id() {
        Ok(b) => {
            evidence.ext_build_id = Some(BuildIdEvidence {
                version: b.version,
                msm_hw_version: b.msm_hw_version,
                mobile_model: b.mobile_model,
                build_id: bounded(&b.build_id),
                model: b.model.as_deref().map(bounded),
            });
        }
        Err(e) => evidence.errors.push(bounded(&format!("EXT_BUILD_ID: {e}"))),
    }
    evidence.reachable = evidence.verno.is_some() || evidence.ext_build_id.is_some();
    evidence
}

fn ota_evidence(
    fs: &dyn Fs,
    modem: &mut dyn Modem,
    options: ProbeOptions,
    stop: &AtomicBool,
    mask_refusal: Option<&str>,
) -> OtaEvidence {
    let seconds = options.ota_seconds.min(MAX_OTA_SECONDS);
    let skipped = |why: String| OtaEvidence {
        error: Some(bounded(&why)),
        ..OtaEvidence::default()
    };
    if seconds == 0 {
        return skipped("skipped".to_owned());
    }
    if stop.load(Ordering::SeqCst) {
        return skipped(STOPPED.to_owned());
    }
    if let Some(refusal) = mask_refusal {
        return skipped(format!("{refusal}; sample skipped"));
    }
    // Checked again just before the sample, so a bridge that started during the earlier
    // steps is found too.
    if let Some(refusal) = bridge_state(fs).sample_refusal() {
        return skipped(format!("{refusal}; sample skipped"));
    }
    match modem.ota_sample(Duration::from_secs(seconds)) {
        Ok(counts) => OtaEvidence {
            seconds,
            encrypted: counts.encrypted,
            plaintext: counts.plaintext,
            other: counts.other,
            encrypted_ratio: counts.encrypted_ratio(),
            error: None,
        },
        Err(e) => OtaEvidence {
            seconds,
            error: Some(bounded(&e)),
            ..OtaEvidence::default()
        },
    }
}

fn efs_evidence(modem: &mut dyn Modem) -> EfsEvidence {
    let walk = walk_efs(modem);
    EfsEvidence {
        root: ITEM_FILES_ROOT,
        max_depth: MAX_EFS_DEPTH,
        entries: walk
            .nodes
            .into_iter()
            .map(|n| EfsEntryEvidence {
                path: n.path,
                kind: n.kind,
                size: n.size,
            })
            .collect(),
        listings: walk.listings,
        failed: walk.failed,
        errors: walk.errors,
        truncated: walk.truncated,
    }
}

fn manifest_paths(fs: &dyn Fs) -> Vec<String> {
    let mut paths: Vec<String> = VINTF_FILES.iter().map(|p| (*p).to_owned()).collect();
    for dir in VINTF_DIRS {
        for name in fs.list(dir, MAX_MANIFESTS) {
            if name.ends_with(".xml") {
                paths.push(format!("{dir}/{name}"));
            }
        }
    }
    paths.truncate(MAX_MANIFESTS);
    paths
}

fn hal_evidence(fs: &dyn Fs) -> HalEvidence {
    let mut evidence = HalEvidence::default();
    let mut hals: Vec<HalEntry> = Vec::new();
    for path in manifest_paths(fs) {
        let Some(xml) = text(fs, &path) else { continue };
        evidence.manifests.push(path);
        for hal in manifest_hals(&xml) {
            if hals.len() >= MAX_HALS {
                break;
            }
            hals.push(hal);
        }
    }
    evidence.iradio_version = iradio_version(&hals);
    evidence.oem_radio_hals = oem_radio_hals(&hals);
    evidence
}

fn present(fs: &dyn Fs, paths: &[&'static str]) -> Vec<&'static str> {
    paths.iter().copied().filter(|p| fs.exists(p)).collect()
}

fn node_evidence(fs: &dyn Fs) -> NodeEvidence {
    NodeEvidence {
        qualcomm: present(fs, &QUALCOMM_NODES),
        shannon: present(fs, &SHANNON_NODES),
        mediatek: present(fs, &MEDIATEK_NODES),
    }
}

/// Lower case words of `parts` joined by hyphens, at most 64 letters and digits:
/// `["OnePlus", "CPH2649"]` gives `oneplus-cph2649`.
pub fn profile_id(parts: &[&str]) -> String {
    let mut id = String::new();
    for part in parts {
        for c in part.chars() {
            if c.is_ascii_alphanumeric() {
                if id.len() >= 64 {
                    return id;
                }
                id.push(c.to_ascii_lowercase());
            } else if !id.is_empty() && !id.ends_with('-') {
                id.push('-');
            }
        }
        if !id.is_empty() && !id.ends_with('-') {
            id.push('-');
        }
    }
    while id.ends_with('-') {
        id.pop();
    }
    if id.is_empty() {
        "unknown-device".to_owned()
    } else {
        id
    }
}

/// The fingerprint prefix that names the model: `<brand>/<model>` when the fingerprint
/// starts with it, else the first two parts of the fingerprint. `None` without a
/// fingerprint.
pub fn fingerprint_prefix(
    fingerprint: &str,
    brand: Option<&str>,
    model: Option<&str>,
) -> Option<String> {
    if let (Some(brand), Some(model)) = (brand, model) {
        let wanted = format!("{brand}/{model}");
        if fingerprint.starts_with(&wanted) {
            return Some(bounded(&wanted));
        }
    }
    let mut parts = fingerprint.splitn(3, '/');
    let first = parts.next().filter(|p| !p.is_empty())?;
    let second = parts.next().filter(|p| !p.is_empty())?;
    Some(bounded(&format!("{first}/{second}")))
}

/// The chipset family: Qualcomm when QRTR or a Qualcomm node answers, then Shannon, then
/// MediaTek.
fn chipset(qrtr: &QrtrEvidence, nodes: &NodeEvidence) -> &'static str {
    if !qrtr.servers.is_empty() || nodes.qualcomm.contains(&"/dev/diag") {
        "qualcomm"
    } else if !nodes.shannon.is_empty() {
        "shannon"
    } else if !nodes.mediatek.is_empty() {
        "mediatek"
    } else {
        "unknown"
    }
}

fn ota_status(ota: &OtaEvidence) -> &'static str {
    if ota.error.is_some() {
        return "unknown";
    }
    OtaCounts {
        encrypted: ota.encrypted,
        plaintext: ota.plaintext,
        other: ota.other,
    }
    .status()
}

fn partitions(fs: &dyn Fs) -> Vec<&'static str> {
    KNOWN_PARTITIONS
        .iter()
        .copied()
        .filter(|name| {
            BY_NAME_DIRS
                .iter()
                .any(|dir| fs.exists(&format!("{dir}/{name}")))
        })
        .collect()
}

fn draft(
    fs: &dyn Fs,
    build: &BuildEvidence,
    qrtr: &QrtrEvidence,
    diag_server: Option<ServerEvidence>,
    ota: &OtaEvidence,
    nodes: &NodeEvidence,
) -> Draft {
    let manufacturer = build.manufacturer.clone().unwrap_or_default();
    let model = build.model.clone().unwrap_or_default();
    let prefix = build
        .fingerprint
        .as_deref()
        .and_then(|f| fingerprint_prefix(f, build.brand.as_deref(), build.model.as_deref()));
    let mut services = BTreeMap::new();
    for (name, number) in KNOWN_SERVICES {
        if qrtr.servers.iter().any(|s| s.service == number) {
            services.insert(name, number);
        }
    }
    let chipset = chipset(qrtr, nodes);
    Draft {
        schema_version: 1,
        profile: profile_id(&[manufacturer.as_str(), model.as_str()]),
        version: 1,
        match_rule: MatchRule {
            manufacturer,
            model: build.model.iter().cloned().collect(),
            fingerprint_prefix: prefix.into_iter().collect(),
        },
        chipset,
        backend: chipset,
        transports: Transports {
            diag: if diag_server.is_some() {
                "qrtr"
            } else {
                "none"
            },
            diag_cmd: diag_server.map(|s| Endpoint {
                svc: s.service,
                version: s.version,
                node: s.node,
                port: s.port,
            }),
        },
        qrtr_services: services,
        ota_logs: ota_status(ota),
        nv_allowlist: Vec::new(),
        backup_partitions: partitions(fs),
        gps_conf: GPS_CONF_FILES
            .iter()
            .copied()
            .filter(|p| fs.exists(p))
            .map(|path| GpsConf {
                path,
                verified: false,
            })
            .collect(),
        oem: BTreeMap::new(),
        quirks: Vec::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn profile_ids_are_lower_case_words() {
        assert_eq!(profile_id(&["OnePlus", "CPH2649"]), "oneplus-cph2649");
        assert_eq!(profile_id(&["Some Brand!", " X 1 "]), "some-brand-x-1");
        assert_eq!(profile_id(&["", ""]), "unknown-device");
        assert!(profile_id(&["a".repeat(200).as_str()]).len() <= 64);
    }

    #[test]
    fn fingerprint_prefix_prefers_brand_and_model() {
        let fp = "OnePlus/CPH2649IN/OP5D0DL1:16/BP2A.250605.015/X:user/release-keys";
        assert_eq!(
            fingerprint_prefix(fp, Some("OnePlus"), Some("CPH2649")).as_deref(),
            Some("OnePlus/CPH2649")
        );
        assert_eq!(
            fingerprint_prefix(fp, Some("Other"), Some("CPH2649")).as_deref(),
            Some("OnePlus/CPH2649IN")
        );
        assert_eq!(fingerprint_prefix("", None, None), None);
        assert_eq!(fingerprint_prefix("one", None, None), None);
    }
}
