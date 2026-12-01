//! The probe report: a draft device profile, the evidence behind it, and the profile fields
//! that the probe cannot fill.
//!
//! `draft` uses the device profile schema names. It leaves out the required fields that no
//! read-only probe can know (the modem database, the mask sets); `unprobed` names them, so the
//! profile linter fails until a person fills them. Fields with a safe empty value (no NV item
//! the writer may change, no quirk, no OEM data) are present but empty and also named in
//! `unprobed`, because they need a person to review them.

use std::collections::BTreeMap;

use serde::Serialize;

/// The value of `kind` in every report.
pub const REPORT_KIND: &str = "nightjar-mast-probe-report";

/// The report layout version.
pub const REPORT_VERSION: u32 = 1;

/// The whole report.
#[derive(Debug, Clone, Serialize)]
pub struct Report {
    /// Always [`REPORT_KIND`].
    pub kind: &'static str,
    /// Always [`REPORT_VERSION`].
    pub report_version: u32,
    /// The draft device profile.
    pub draft: Draft,
    /// What the probe saw.
    pub evidence: Evidence,
    /// Profile fields that a person must fill or review.
    pub unprobed: Vec<&'static str>,
}

/// The draft device profile, in the profile schema names.
#[derive(Debug, Clone, Serialize)]
pub struct Draft {
    /// Schema version, 1.
    #[serde(rename = "schemaVersion")]
    pub schema_version: u32,
    /// Profile id from the manufacturer and the model.
    pub profile: String,
    /// Profile revision, 1.
    pub version: u32,
    /// How the phone selects the profile.
    #[serde(rename = "match")]
    pub match_rule: MatchRule,
    /// `qualcomm`, `shannon`, `mediatek` or `unknown`.
    pub chipset: &'static str,
    /// The same value as `chipset`.
    pub backend: &'static str,
    /// The DIAG transport and endpoint.
    pub transports: Transports,
    /// Known QMI service names to the QRTR service numbers seen.
    pub qrtr_services: BTreeMap<&'static str, u32>,
    /// `encrypted`, `plaintext` or `unknown`.
    pub ota_logs: &'static str,
    /// Empty: no NV item may change until a person adds and checks it.
    pub nv_allowlist: Vec<String>,
    /// The known modem partitions that exist on the phone.
    pub backup_partitions: Vec<&'static str>,
    /// The GNSS configuration files that exist, not verified.
    pub gps_conf: Vec<GpsConf>,
    /// Empty: OEM data needs a person.
    pub oem: BTreeMap<String, String>,
    /// Empty: quirks need a person.
    pub quirks: Vec<String>,
}

/// The `match` block.
#[derive(Debug, Clone, Serialize)]
pub struct MatchRule {
    /// `ro.product.manufacturer`.
    pub manufacturer: String,
    /// `ro.product.model`.
    pub model: Vec<String>,
    /// The fingerprint prefix that names the model.
    pub fingerprint_prefix: Vec<String>,
}

/// The `transports` block.
#[derive(Debug, Clone, Serialize)]
pub struct Transports {
    /// `qrtr` when the DIAG command service answers on QRTR, else `none`.
    pub diag: &'static str,
    /// The DIAG command endpoint, when found.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub diag_cmd: Option<Endpoint>,
}

/// A QRTR endpoint.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct Endpoint {
    /// Service number.
    pub svc: u32,
    /// Service version.
    pub version: u32,
    /// Node.
    pub node: u32,
    /// Port.
    pub port: u32,
}

/// One `gps_conf` entry.
#[derive(Debug, Clone, Serialize)]
pub struct GpsConf {
    /// The file path.
    pub path: &'static str,
    /// Always false: a person checks the file.
    pub verified: bool,
}

/// What the probe saw.
#[derive(Debug, Clone, Default, Serialize)]
pub struct Evidence {
    /// The build properties used for `match`.
    pub build: BuildEvidence,
    /// The QRTR map.
    pub qrtr: QrtrEvidence,
    /// DIAG reachability.
    pub diag: DiagEvidence,
    /// The OTA sample.
    pub ota: OtaEvidence,
    /// VINTF manifests and radio HALs.
    pub hal: HalEvidence,
    /// The EFS tree below `/nv/item_files`.
    pub efs: EfsEvidence,
    /// Modem device nodes per chipset family.
    pub nodes: NodeEvidence,
}

/// Build properties.
#[derive(Debug, Clone, Default, Serialize)]
pub struct BuildEvidence {
    /// Manufacturer.
    pub manufacturer: Option<String>,
    /// Brand.
    pub brand: Option<String>,
    /// Model.
    pub model: Option<String>,
    /// Build fingerprint.
    pub fingerprint: Option<String>,
    /// The property files that could be read.
    pub files_read: Vec<&'static str>,
}

/// One QRTR server.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct ServerEvidence {
    /// Service number.
    pub service: u32,
    /// Version.
    pub version: u32,
    /// Instance.
    pub instance: u32,
    /// Node.
    pub node: u32,
    /// Port.
    pub port: u32,
}

/// The QRTR map.
#[derive(Debug, Clone, Default, Serialize)]
pub struct QrtrEvidence {
    /// The node ids that host a server, sorted.
    pub nodes: Vec<u32>,
    /// Every server, sorted by service, node and port.
    pub servers: Vec<ServerEvidence>,
    /// Why the lookup failed.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// DIAG reachability.
#[derive(Debug, Clone, Default, Serialize)]
pub struct DiagEvidence {
    /// True when VERNO or EXT_BUILD_ID got a response.
    pub reachable: bool,
    /// The VERNO version directory and dates.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub verno: Option<VernoEvidence>,
    /// The EXT_BUILD_ID content.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ext_build_id: Option<BuildIdEvidence>,
    /// Request errors.
    pub errors: Vec<String>,
    /// Why the probe did not sample in this run: the bridge can own the log. `None` when the
    /// bridge was stopped.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mask_access_skipped: Option<String>,
}

/// VERNO content.
#[derive(Debug, Clone, Serialize)]
pub struct VernoEvidence {
    /// Compile date.
    pub comp_date: String,
    /// Compile time.
    pub comp_time: String,
    /// Release date.
    pub rel_date: String,
    /// Release time.
    pub rel_time: String,
    /// Version directory.
    pub ver_dir: String,
}

/// EXT_BUILD_ID content.
#[derive(Debug, Clone, Serialize)]
pub struct BuildIdEvidence {
    /// Response format version.
    pub version: u8,
    /// MSM hardware version word.
    pub msm_hw_version: u32,
    /// Mobile model word.
    pub mobile_model: u32,
    /// Modem build string.
    pub build_id: String,
    /// Model string, when sent.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
}

/// The OTA sample.
#[derive(Debug, Clone, Default, Serialize)]
pub struct OtaEvidence {
    /// Sample length in seconds; 0 when skipped.
    pub seconds: u64,
    /// Encrypted (`0x9E`) frames.
    pub encrypted: u64,
    /// Plaintext OTA log packets.
    pub plaintext: u64,
    /// Other frames.
    pub other: u64,
    /// Encrypted share of the OTA frames.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub encrypted_ratio: Option<f64>,
    /// Why the sample failed or was skipped.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// VINTF manifests and radio HALs.
#[derive(Debug, Clone, Default, Serialize)]
pub struct HalEvidence {
    /// Manifest files read.
    pub manifests: Vec<String>,
    /// The radio HAL version: `1.6` (HIDL) or `aidl:2`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub iradio_version: Option<String>,
    /// OEM radio HAL names.
    pub oem_radio_hals: Vec<String>,
}

/// One EFS entry.
#[derive(Debug, Clone, Serialize)]
pub struct EfsEntryEvidence {
    /// The full path.
    pub path: String,
    /// `file`, `dir`, `link`, `item` or `unknown`.
    pub kind: &'static str,
    /// Size in bytes.
    pub size: u32,
}

/// The EFS tree.
#[derive(Debug, Clone, Default, Serialize)]
pub struct EfsEvidence {
    /// The walk root.
    pub root: &'static str,
    /// The deepest level listed.
    pub max_depth: u32,
    /// The entries.
    pub entries: Vec<EfsEntryEvidence>,
    /// Listings sent.
    pub listings: u32,
    /// Listings that failed.
    pub failed: u32,
    /// The first error texts.
    pub errors: Vec<String>,
    /// True when a bound cut the walk.
    pub truncated: bool,
}

/// Modem device nodes that exist, per chipset family.
#[derive(Debug, Clone, Default, Serialize)]
pub struct NodeEvidence {
    /// Qualcomm nodes.
    pub qualcomm: Vec<&'static str>,
    /// Samsung Shannon nodes.
    pub shannon: Vec<&'static str>,
    /// MediaTek nodes.
    pub mediatek: Vec<&'static str>,
}
