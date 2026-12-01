//! The profile fields that the bridge uses, after validation.
//!
//! Every value in these types passed the checks in `parse`. A profile that fails any check is
//! never built: the bridge uses [`Profile::generic`] with writes disabled instead.

use std::collections::BTreeMap;

/// The id of the generic profile.
pub const GENERIC_PROFILE_ID: &str = "generic";

/// Why the bridge uses the profile it uses.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Origin {
    /// No profile was ever configured, or the stored one could not be used. Writes are
    /// disabled.
    NoProfile,
    /// A correctly signed profile that passed every check.
    Signed,
    /// A correctly signed profile that missed a required field or had a bad value. The bridge
    /// uses the generic profile with writes disabled.
    Fallback,
    /// An unsigned profile that the user imported in research mode and that passed
    /// `research::check_research_import`. Writes are always disabled. `Configure` never gives
    /// this origin.
    ResearchImport,
}

/// The profile that the bridge uses now, with what it reports about it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ActiveProfile {
    /// The profile values. The generic profile unless `origin` is [`Origin::Signed`].
    pub profile: Profile,
    /// Why this profile is used.
    pub origin: Origin,
    /// SHA-256 of the signed bytes, or `None` for [`Origin::NoProfile`].
    pub source_sha256: Option<[u8; 32]>,
    /// Problems found while parsing, for the bridge log and Health. Field names only, never
    /// field values. At most [`MAX_PROBLEMS`] entries.
    pub problems: Vec<String>,
}

/// The most problems kept for one profile. Later problems are counted in the last entry.
pub const MAX_PROBLEMS: usize = 16;

impl ActiveProfile {
    /// The generic profile used before any profile is configured.
    pub fn no_profile(problems: Vec<String>) -> Self {
        Self {
            profile: Profile::generic(),
            origin: Origin::NoProfile,
            source_sha256: None,
            problems,
        }
    }

    /// True only for a correctly signed profile that passed every check. The guarded writer
    /// refuses every write when this is false, whatever the allow-list says. Unknown never reads
    /// as allowed.
    pub fn writes_enabled(&self) -> bool {
        self.origin == Origin::Signed
    }
}

/// The validated profile values.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Profile {
    /// The profile id.
    pub id: String,
    /// The profile revision. 0 for the generic profile.
    pub version: u32,
    /// DIAG and log transport hints.
    pub transports: Transports,
    /// QRTR service hints: service name to service number. The bridge still confirms each one
    /// with a name service lookup.
    pub qrtr_services: BTreeMap<String, u32>,
    /// Where the message databases come from. `None` in the generic profile.
    pub qdb: Option<QdbConfig>,
    /// The DIAG mask sets. `None` in the generic profile.
    pub mask_sets: Option<MaskSets>,
    /// The only EFS paths the guarded writer may change. Empty in the generic profile.
    pub nv_allowlist: Vec<NvEntry>,
    /// The partitions the backup step copies. Empty in the generic profile.
    pub backup_partitions: Vec<String>,
    /// The F3 map from the profile bundle, when the bundle carried a valid one.
    pub f3_map: Option<F3Map>,
    /// The GNSS configuration files that an overlay can replace, in profile order. Entries of
    /// one role are candidates: the first file that exists on the phone is the target. Empty in
    /// the generic profile and when the profile has no valid entry.
    pub gps_conf: Vec<GpsConf>,
    /// The folders that hold the carrier configuration images (`mcfg_sw.mbn` files) on this
    /// phone. The bridge reads images only below these folders. Empty in the generic profile and
    /// when the profile has no valid entry: the carrier defaults are then not readable.
    pub mcfg_image_roots: Vec<String>,
    /// Request kinds that this phone's firmware refuses (tokens, for example
    /// [`REQUEST_NAS_SUBSCRIPTION_BIND`]). The bridge never sends a listed request and never
    /// repeats one. Empty in the generic profile: the bridge then tries each request once.
    pub unsupported_requests: Vec<String>,
    /// Names from `qrtr_services` that this phone does not offer on the modem node (verified on
    /// the phone). The map drift check does not report them as missing. Empty in the generic
    /// profile.
    pub qrtr_not_on_modem: Vec<String>,
    /// The NFLOG groups this phone uses for Mast. `None` means the generic groups
    /// ([`GENERIC_NFLOG_GROUPS`]).
    pub nflog_groups: Option<NflogGroups>,
    /// The log and crash uploader packages that this phone's OEM data lists, with evidence, for
    /// the log-upload shield. Empty in the generic profile: the shield then has no package to disable.
    pub log_uploader_packages: Vec<String>,
    /// The modem file system partitions that the backup gate needs (the partitions with the
    /// modem's own copy of the EFS). Each is also in `backup_partitions`. Empty means the
    /// consumer's generic default (the generic Qualcomm layout).
    pub modem_fs_partitions: Vec<String>,
    /// How to put back one row of an OEM content provider that the app changed through its root
    /// shell, for the uninstall clean-up. One entry for each recipe of the OEM data. Empty in the
    /// generic profile: a phone without this OEM data has no such revert.
    pub provider_row_reverts: Vec<ProviderRowRecipe>,
}

/// The longest text of a provider recipe field kept.
pub const MAX_RECIPE_TEXT: usize = 160;

/// The most columns of one provider recipe.
pub const MAX_RECIPE_COLUMNS: usize = 8;

/// The prefix of the OEM item that holds one provider row recipe. The rest of the item name is the
/// recipe id. The item is a list of `name=value` texts: `uri=<provider URI>`,
/// `key=<column that holds the package name>` and `columns=<column>,<column>,...`.
pub const RECIPE_ITEM_PREFIX: &str = "row_revert_";

/// One provider row recipe: the stock values of a row are put back with `content update` on `uri`,
/// into `columns` (in this order), for the row whose `key_column` holds the package name. The
/// texts are only checked for length here; the typed command fields of the exec crate check the
/// characters when the recipe is used.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProviderRowRecipe {
    /// The recipe id: the part of the OEM item name after [`RECIPE_ITEM_PREFIX`]. Lower case
    /// letters, digits and `_`.
    pub id: String,
    /// The provider URI.
    pub uri: String,
    /// The column that holds the package name of the row.
    pub key_column: String,
    /// The columns that hold the stock integer values, in the order of the saved value.
    pub columns: Vec<String>,
}

/// The request kind of the NAS subscription binding (QMI NAS message 0x0045).
pub const REQUEST_NAS_SUBSCRIPTION_BIND: &str = "nas_subscription_bind";

/// The request kinds that a profile may list in `unsupported_requests`.
pub const KNOWN_REQUESTS: [&str; 1] = [REQUEST_NAS_SUBSCRIPTION_BIND];

/// The two NFLOG groups of Mast. Kernel-wide numbers, so no other NightJar app may use them.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NflogGroups {
    /// The group of the observation rules.
    pub observe: u16,
    /// The group of the app egress rejects.
    pub reject: u16,
}

/// The groups used when the profile names none: the generic fallback.
pub const GENERIC_NFLOG_GROUPS: NflogGroups = NflogGroups {
    observe: 41,
    reject: 42,
};

impl Profile {
    /// True when this profile lists `request` as refused by the firmware. The answer is advice:
    /// a consumer may still send the request one time and trust a real refusal over this list.
    pub fn is_request_unsupported(&self, request: &str) -> bool {
        self.unsupported_requests.iter().any(|r| r == request)
    }

    /// True when `name` is a service that this phone does not offer on the modem node.
    pub fn qrtr_service_not_on_modem(&self, name: &str) -> bool {
        self.qrtr_not_on_modem.iter().any(|n| n == name)
    }

    /// The NFLOG groups of this profile, or the generic groups.
    pub fn nflog_groups_or_generic(&self) -> NflogGroups {
        self.nflog_groups.unwrap_or(GENERIC_NFLOG_GROUPS)
    }
}

/// The role of a GNSS configuration file.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GpsConfRole {
    /// The `gps.conf` that the chipset location service reads.
    HalGps,
    /// The `izat.conf` that the chipset location service reads.
    HalIzat,
    /// The Android GNSS debug file.
    Framework,
}

/// One GNSS configuration file of the profile.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GpsConf {
    /// The absolute path on the phone.
    pub path: String,
    /// The role.
    pub role: GpsConfRole,
    /// The SELinux label for the overlay file, `u:object_r:<type>:s0`, when the profile names one.
    pub selinux_label: Option<String>,
}

impl Profile {
    /// The generic profile: no hints, no databases, no mask sets and nothing writable.
    pub fn generic() -> Self {
        Self {
            id: GENERIC_PROFILE_ID.to_owned(),
            version: 0,
            transports: Transports::default(),
            qrtr_services: BTreeMap::new(),
            qdb: None,
            mask_sets: None,
            nv_allowlist: Vec::new(),
            backup_partitions: Vec::new(),
            f3_map: None,
            gps_conf: Vec::new(),
            mcfg_image_roots: Vec::new(),
            unsupported_requests: Vec::new(),
            qrtr_not_on_modem: Vec::new(),
            nflog_groups: None,
            log_uploader_packages: Vec::new(),
            modem_fs_partitions: Vec::new(),
            provider_row_reverts: Vec::new(),
        }
    }

    /// The main message database: the entry with role `main`, or the first entry when no entry
    /// has a role. `None` in the generic profile.
    pub fn main_qdb(&self) -> Option<&QdbEntry> {
        let qdb = self.qdb.as_ref()?;
        qdb.qdbs
            .iter()
            .find(|entry| entry.role == Some(QdbRole::Main))
            .or_else(|| qdb.qdbs.first())
    }
}

/// DIAG and log transport hints. Every field is empty in the generic profile.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Transports {
    /// The transport name of the DIAG channel, for example `qrtr`.
    pub diag: Option<String>,
    /// The QRTR endpoint for DIAG commands.
    pub diag_cmd: Option<QrtrEndpoint>,
    /// The order in which the bridge tries log sources. Empty means the bridge default order.
    pub log_order: Vec<String>,
    /// The modem clients this device is known to run.
    pub known_modem_clients: Vec<ModemClient>,
    /// The QRTR endpoint for DCI.
    pub dci: Option<DciEndpoint>,
}

/// A QRTR service endpoint.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct QrtrEndpoint {
    /// The service number.
    pub svc: u32,
    /// The service version.
    pub version: u32,
    /// The node.
    pub node: u32,
    /// The port.
    pub port: u32,
}

/// The DCI endpoint.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DciEndpoint {
    /// The DCI version.
    pub version: u32,
    /// The port.
    pub port: u32,
}

/// A modem client this device is known to run.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ModemClient {
    /// The client name.
    pub name: String,
    /// The full executable path (starts with `/`), or an app process or package name.
    pub process: String,
    /// The UID that the process must run with, when the profile pins it.
    pub uid: Option<u32>,
    /// The builds on which the entry was seen on the device, for the reader.
    pub verified_on: Vec<String>,
}

/// Where the modem message databases come from.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct QdbConfig {
    /// The source of the database file.
    pub source: QdbSource,
    /// The path of the database file on the source. Relative, without `..`.
    pub path: String,
    /// The id of the F3 map that fits this modem.
    pub f3_map: String,
    /// The known databases. At least one, unique GUIDs.
    pub qdbs: Vec<QdbEntry>,
}

/// The source of the message database file.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum QdbSource {
    /// A file on the modem firmware partition.
    ModemPartition,
    /// The modem uploads the database on request.
    ModemUpload,
}

/// One known message database.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct QdbEntry {
    /// The modem image GUID, 16 bytes in text order.
    pub guid: [u8; 16],
    /// SHA-256 of the database file.
    pub sha256: [u8; 32],
    /// The modem firmware build ID that this database belongs to.
    pub build_id: Option<String>,
    /// The role of this database.
    pub role: Option<QdbRole>,
}

/// The role of a message database.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum QdbRole {
    /// The main modem database.
    Main,
    /// The OEM modem database.
    ModemOem,
}

/// The three DIAG mask sets.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MaskSets {
    /// The smallest set.
    pub minimal: MaskSet,
    /// The normal set.
    pub standard: MaskSet,
    /// The research set.
    pub research: MaskSet,
}

/// One DIAG mask set. At least one field is set.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct MaskSet {
    /// The name of a base mask, for example the vendor Diag.cfg subset.
    pub base: Option<String>,
    /// Inclusive SSID ranges.
    pub ssid_ranges: Vec<SsidRange>,
    /// Single SSIDs.
    pub ssids: Vec<Ssid>,
    /// Inclusive DIAG log code ranges.
    pub log_codes: Vec<LogCodeRange>,
    /// The Mtrace client table, in the order that the phone's stock table has. Empty when the
    /// set sends no table. Clients not listed are not changed.
    pub mtrace_clients: Vec<MtraceClientLevel>,
}

/// One entry of the Mtrace client table: a client and its level mask.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MtraceClientLevel {
    /// The Mtrace client id.
    pub client: u16,
    /// The level mask. 0 switches the client off.
    pub level_mask: u16,
}

/// An inclusive SSID range with its log levels.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SsidRange {
    /// The first SSID.
    pub first: u16,
    /// The last SSID, not less than `first`.
    pub last: u16,
    /// The log levels. All levels when the profile does not say.
    pub level_mask: u32,
}

/// A single SSID with its log levels.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Ssid {
    /// The SSID.
    pub ssid: u16,
    /// The log levels. All levels when the profile does not say.
    pub level_mask: u32,
}

/// An inclusive DIAG log code range.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LogCodeRange {
    /// The first log code.
    pub first: u16,
    /// The last log code, not less than `first`.
    pub last: u16,
}

/// One EFS path the guarded writer may change.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NvEntry {
    /// The canonical EFS path.
    pub path: String,
    /// The value encoding name.
    pub encoding: String,
    /// The largest value the guarded writer may write, 1 to 65536 bytes.
    pub max_bytes: u32,
    /// False makes the entry read-only.
    pub writable: bool,
    /// When a change takes effect.
    pub applies: Applies,
    /// How a change is reverted.
    pub revert: Revert,
}

/// When an EFS change takes effect.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Applies {
    /// At once.
    Live,
    /// After the modem restarts.
    OnModemRestart,
    /// Not known.
    Unknown,
}

/// How an EFS change is reverted.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Revert {
    /// Write the previous value back.
    RestorePrev,
    /// Remove the file when it did not exist before.
    UnlinkIfAbsent,
}

/// The F3 map that the profile bundle carries. The bridge checks its id and shape only. The F3
/// map interpreter reads the rules from `json`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct F3Map {
    /// The map id. Equal to the `qdb.f3_map` of the profile.
    pub id: String,
    /// The map revision.
    pub version: u32,
    /// The map as compact JSON.
    pub json: Vec<u8>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generic_profile_allows_nothing() {
        let generic = Profile::generic();
        assert!(generic.nv_allowlist.is_empty());
        assert!(generic.backup_partitions.is_empty());
        assert!(generic.main_qdb().is_none());
        assert!(!ActiveProfile::no_profile(Vec::new()).writes_enabled());
    }
}
