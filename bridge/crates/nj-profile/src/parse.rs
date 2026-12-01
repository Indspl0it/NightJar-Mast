//! Parses signed profile bytes into the values the bridge uses.
//!
//! Call [`parse_verified`] only after the signature check passed. The input is then trusted to
//! come from the data signing key, but the parser still treats it as untrusted: it never panics
//! and it bounds every list.
//!
//! The signed bytes are one of two JSON forms:
//!
//! * A device profile: an object whose `profile` member is the profile id string.
//! * A profile bundle: an object whose `profile` member is the device profile object and whose
//!   optional `f3_map` member is the F3 map object for that device.
//!
//! Unknown members are ignored in both forms. When a field the bridge uses is missing or has a
//! bad value, the result is the generic profile with writes disabled ([`Origin::Fallback`]). A
//! missing or bad F3 map does not disable the profile. Only F3 decoding then has no map.

use std::collections::{BTreeMap, BTreeSet};

use serde::Deserialize;
use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::model::{
    ActiveProfile, Applies, DciEndpoint, F3Map, GpsConf, GpsConfRole, KNOWN_REQUESTS, LogCodeRange,
    MAX_PROBLEMS, MAX_RECIPE_COLUMNS, MAX_RECIPE_TEXT, MaskSet, MaskSets, ModemClient,
    MtraceClientLevel, NflogGroups, NvEntry, Origin, Profile, ProviderRowRecipe, QdbConfig,
    QdbEntry, QdbRole, QdbSource, QrtrEndpoint, RECIPE_ITEM_PREFIX, Revert, Ssid, SsidRange,
    Transports,
};

/// The profile schema version this bridge reads.
pub const SCHEMA_VERSION: u32 = 1;

/// The F3 map schema version this bridge reads.
pub const F3_MAP_SCHEMA_VERSION: u32 = 1;

/// The most F3 map rules the bridge accepts.
pub const MAX_F3_RULES: usize = 1024;

/// Parses profile bytes whose signature was checked. Never fails: every problem gives the
/// generic profile with writes disabled and a problem list.
pub fn parse_verified(bytes: &[u8]) -> ActiveProfile {
    let source_sha256: [u8; 32] = Sha256::digest(bytes).into();
    let mut problems = Problems::default();
    let parsed = parse_document(bytes, &mut problems);
    match parsed {
        Some(profile) => ActiveProfile {
            profile,
            origin: Origin::Signed,
            source_sha256: Some(source_sha256),
            problems: problems.into_vec(),
        },
        None => ActiveProfile {
            profile: Profile::generic(),
            origin: Origin::Fallback,
            source_sha256: Some(source_sha256),
            problems: problems.into_vec(),
        },
    }
}

/// A bounded problem list. Keeps the first entries and counts the rest.
#[derive(Default)]
struct Problems {
    entries: Vec<String>,
    dropped: usize,
}

impl Problems {
    fn push(&mut self, problem: impl Into<String>) {
        // One slot stays free for the "and n more" entry.
        if self.entries.len() < MAX_PROBLEMS.saturating_sub(1) {
            self.entries.push(problem.into());
        } else {
            self.dropped = self.dropped.saturating_add(1);
        }
    }

    fn into_vec(mut self) -> Vec<String> {
        if self.dropped > 0 {
            self.entries
                .push(format!("and {} more problems", self.dropped));
        }
        self.entries
    }
}

/// A JSON value that refuses a duplicate object member at any depth. `serde_json::Value` keeps
/// the last of two equal members silently, while another parser may keep the first. One signed
/// file must never give two different profiles, so the bridge refuses such a file. The
/// recursion limit of `serde_json` still applies, so deep nesting cannot overflow the stack.
struct StrictValue(Value);

impl<'de> Deserialize<'de> for StrictValue {
    fn deserialize<D: serde::Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        deserializer.deserialize_any(StrictVisitor)
    }
}

struct StrictVisitor;

impl<'de> serde::de::Visitor<'de> for StrictVisitor {
    type Value = StrictValue;

    fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("a JSON value")
    }

    fn visit_bool<E: serde::de::Error>(self, v: bool) -> Result<StrictValue, E> {
        Ok(StrictValue(Value::Bool(v)))
    }

    fn visit_i64<E: serde::de::Error>(self, v: i64) -> Result<StrictValue, E> {
        Ok(StrictValue(Value::from(v)))
    }

    fn visit_u64<E: serde::de::Error>(self, v: u64) -> Result<StrictValue, E> {
        Ok(StrictValue(Value::from(v)))
    }

    fn visit_f64<E: serde::de::Error>(self, v: f64) -> Result<StrictValue, E> {
        // A non-finite number cannot come from JSON text. `Value::from` maps it to null.
        Ok(StrictValue(Value::from(v)))
    }

    fn visit_str<E: serde::de::Error>(self, v: &str) -> Result<StrictValue, E> {
        Ok(StrictValue(Value::String(v.to_owned())))
    }

    fn visit_string<E: serde::de::Error>(self, v: String) -> Result<StrictValue, E> {
        Ok(StrictValue(Value::String(v)))
    }

    fn visit_unit<E: serde::de::Error>(self) -> Result<StrictValue, E> {
        Ok(StrictValue(Value::Null))
    }

    fn visit_none<E: serde::de::Error>(self) -> Result<StrictValue, E> {
        Ok(StrictValue(Value::Null))
    }

    fn visit_seq<A: serde::de::SeqAccess<'de>>(self, mut seq: A) -> Result<StrictValue, A::Error> {
        let mut items = Vec::new();
        while let Some(StrictValue(item)) = seq.next_element::<StrictValue>()? {
            items.push(item);
        }
        Ok(StrictValue(Value::Array(items)))
    }

    fn visit_map<A: serde::de::MapAccess<'de>>(self, mut map: A) -> Result<StrictValue, A::Error> {
        let mut object = serde_json::Map::new();
        while let Some(key) = map.next_key::<String>()? {
            if object.contains_key(&key) {
                return Err(serde::de::Error::custom("duplicate object member"));
            }
            let StrictValue(value) = map.next_value::<StrictValue>()?;
            object.insert(key, value);
        }
        Ok(StrictValue(Value::Object(object)))
    }
}

/// Parses the JSON document. `None` means "use the generic profile".
fn parse_document(bytes: &[u8], problems: &mut Problems) -> Option<Profile> {
    let document: Value = match serde_json::from_slice::<StrictValue>(bytes) {
        Ok(StrictValue(value)) => value,
        Err(err) => {
            problems.push(format!(
                "the profile is not valid JSON or has a duplicate member (line {}, column {})",
                err.line(),
                err.column()
            ));
            return None;
        }
    };
    let Some(object) = document.as_object() else {
        problems.push("the profile is not a JSON object");
        return None;
    };
    let (profile_value, f3_value) = match object.get("profile") {
        Some(inner @ Value::Object(_)) => (inner, object.get("f3_map")),
        _ => (&document, None),
    };
    let raw = match RawProfile::deserialize(profile_value) {
        Ok(raw) => raw,
        Err(_) => {
            // The serde message can quote a field value, so it is not kept.
            problems.push("the profile has a field of the wrong type or a duplicate field");
            return None;
        }
    };
    let mut profile = validate(raw, problems)?;
    profile.f3_map = match f3_value {
        None | Some(Value::Null) => None,
        Some(value) => parse_f3_map(value, profile.qdb.as_ref(), problems),
    };
    Some(profile)
}

// ----- Raw JSON shapes. Every member is optional here, so a missing member is reported by name.

#[derive(Deserialize)]
struct RawProfile {
    #[serde(rename = "schemaVersion")]
    schema_version: Option<u32>,
    profile: Option<String>,
    version: Option<u32>,
    transports: Option<RawTransports>,
    qrtr_services: Option<BTreeMap<String, u32>>,
    qdb: Option<RawQdb>,
    mask_sets: Option<RawMaskSets>,
    nv_allowlist: Option<Vec<RawNvEntry>>,
    backup_partitions: Option<Vec<String>>,
    // Each entry is a path string or an object; see [`parse_gps_conf`].
    gps_conf: Option<Vec<Value>>,
    // Optional: the folders of the carrier configuration images. See [`parse_mcfg_image_roots`].
    mcfg_image_roots: Option<Vec<String>>,
    // Optional: request kinds the firmware refuses. See [`parse_unsupported_requests`].
    unsupported_requests: Option<Vec<String>>,
    // Optional: names from `qrtr_services` that the modem node does not offer.
    qrtr_not_on_modem: Option<Vec<String>>,
    // Optional: the NFLOG groups of Mast. See [`parse_nflog_groups`].
    nflog_groups: Option<RawNflogGroups>,
    // Optional: the modem file system partitions of the backup gate. See
    // [`parse_modem_fs_partitions`].
    modem_fs_partitions: Option<Vec<String>>,
    // Optional: the OEM data blocks, by OEM name. Only the uploader package list is read here.
    oem: Option<BTreeMap<String, Value>>,
}

#[derive(Deserialize)]
struct RawNflogGroups {
    observe: Option<u32>,
    reject: Option<u32>,
}

#[derive(Deserialize)]
struct RawTransports {
    diag: Option<String>,
    diag_cmd: Option<RawEndpoint>,
    log_order: Option<Vec<String>>,
    known_modem_clients: Option<Vec<RawModemClient>>,
    dci: Option<RawDci>,
}

#[derive(Deserialize)]
struct RawEndpoint {
    svc: Option<u32>,
    version: Option<u32>,
    node: Option<u32>,
    port: Option<u32>,
}

#[derive(Deserialize)]
struct RawDci {
    version: Option<u32>,
    port: Option<u32>,
}

#[derive(Deserialize)]
struct RawModemClient {
    name: Option<String>,
    process: Option<String>,
    uid: Option<u32>,
    verified_on: Option<Vec<String>>,
}

#[derive(Deserialize)]
struct RawQdb {
    source: Option<String>,
    path: Option<String>,
    f3_map: Option<String>,
    qdbs: Option<Vec<RawQdbEntry>>,
}

#[derive(Deserialize)]
struct RawQdbEntry {
    guid: Option<String>,
    sha256: Option<String>,
    build_id: Option<String>,
    role: Option<String>,
}

#[derive(Deserialize)]
struct RawMaskSets {
    minimal: Option<RawMaskSet>,
    standard: Option<RawMaskSet>,
    research: Option<RawMaskSet>,
}

#[derive(Deserialize)]
struct RawMaskSet {
    base: Option<String>,
    ssid_ranges: Option<Vec<RawRange>>,
    ssids: Option<Vec<RawSsid>>,
    log_codes: Option<Vec<RawRange>>,
    mtrace_clients: Option<Vec<RawMtraceClient>>,
}

#[derive(Deserialize)]
struct RawMtraceClient {
    client: Option<u16>,
    level_mask: Option<u16>,
}

#[derive(Deserialize)]
struct RawRange {
    first: Option<u16>,
    last: Option<u16>,
    level_mask: Option<u32>,
}

#[derive(Deserialize)]
struct RawSsid {
    ssid: Option<u16>,
    level_mask: Option<u32>,
}

#[derive(Deserialize)]
struct RawNvEntry {
    path: Option<String>,
    encoding: Option<String>,
    max_bytes: Option<u32>,
    writable: Option<bool>,
    applies: Option<String>,
    revert: Option<String>,
}

#[derive(Deserialize)]
struct RawF3Map {
    #[serde(rename = "schemaVersion")]
    schema_version: Option<u32>,
    map: Option<String>,
    version: Option<u32>,
    rules: Option<Vec<Value>>,
}

// ----- Validation. Each step records every problem it finds, then the caller decides.

/// Collects problems while it checks one profile. `ok` turns false on the first problem.
struct Check<'a> {
    problems: &'a mut Problems,
    ok: bool,
}

impl Check<'_> {
    fn fail(&mut self, problem: impl Into<String>) {
        self.problems.push(problem);
        self.ok = false;
    }

    /// The value of a required member, or a "missing" problem.
    fn required<T>(&mut self, value: Option<T>, field: &str) -> Option<T> {
        if value.is_none() {
            self.fail(format!("required field {field} is missing"));
        }
        value
    }

    /// Checks a list against its size limit.
    fn bounded<T>(&mut self, list: Vec<T>, max: usize, field: &str) -> Vec<T> {
        if list.len() > max {
            self.fail(format!(
                "{field} has {} entries, the limit is {max}",
                list.len()
            ));
        }
        list
    }

    fn token(&mut self, value: Option<String>, field: &str) -> Option<String> {
        let value = self.required(value, field)?;
        if is_token(&value) {
            Some(value)
        } else {
            self.fail(format!("{field} is not a lower case token"));
            None
        }
    }

    fn id(&mut self, value: Option<String>, field: &str) -> Option<String> {
        let value = self.required(value, field)?;
        if is_id(&value) {
            Some(value)
        } else {
            self.fail(format!("{field} is not a valid id"));
            None
        }
    }

    fn short_text(&mut self, value: Option<String>, field: &str) -> Option<String> {
        let value = self.required(value, field)?;
        if is_short_text(&value) {
            Some(value)
        } else {
            self.fail(format!("{field} is empty or longer than 256 characters"));
            None
        }
    }

    /// Fails when the list has a duplicate.
    fn unique<'v>(&mut self, values: impl Iterator<Item = &'v str>, field: &str) {
        let mut seen = BTreeSet::new();
        for value in values {
            if !seen.insert(value) {
                self.fail(format!("{field} has a duplicate entry"));
                return;
            }
        }
    }
}

fn validate(raw: RawProfile, problems: &mut Problems) -> Option<Profile> {
    let mut check = Check { problems, ok: true };

    match check.required(raw.schema_version, "schemaVersion") {
        Some(SCHEMA_VERSION) | None => {}
        Some(_) => check.fail(format!(
            "schemaVersion is not {SCHEMA_VERSION}, the version this bridge reads"
        )),
    }
    let id = check.id(raw.profile, "profile");
    let version = check.required(raw.version, "version");
    if let Some(v) = version
        && !(1..=1_000_000).contains(&v)
    {
        check.fail("version is not in 1 to 1000000");
    }
    let transports = check
        .required(raw.transports, "transports")
        .map(|t| validate_transports(t, &mut check));
    let qrtr_services = check
        .required(raw.qrtr_services, "qrtr_services")
        .map(|services| validate_services(services, &mut check));
    let qdb = check
        .required(raw.qdb, "qdb")
        .and_then(|q| validate_qdb(q, &mut check));
    let mask_sets = check
        .required(raw.mask_sets, "mask_sets")
        .and_then(|m| validate_mask_sets(m, &mut check));
    let nv_allowlist = check
        .required(raw.nv_allowlist, "nv_allowlist")
        .map(|list| validate_nv_allowlist(list, &mut check));
    let backup_partitions = check
        .required(raw.backup_partitions, "backup_partitions")
        .map(|list| validate_partitions(list, &mut check));
    // Optional. A bad entry is left out with a problem note; it never rejects the profile.
    let gps_conf = parse_gps_conf(raw.gps_conf.unwrap_or_default(), &mut *check.problems);
    let mcfg_image_roots = parse_mcfg_image_roots(
        raw.mcfg_image_roots.unwrap_or_default(),
        &mut *check.problems,
    );
    let unsupported_requests = parse_unsupported_requests(
        raw.unsupported_requests.unwrap_or_default(),
        &mut *check.problems,
    );
    let nflog_groups = parse_nflog_groups(raw.nflog_groups, &mut *check.problems);
    let provider_row_reverts = parse_provider_row_reverts(raw.oem.as_ref(), &mut *check.problems);
    let log_uploader_packages = parse_log_uploader_packages(raw.oem, &mut *check.problems);
    let qrtr_not_on_modem = parse_qrtr_not_on_modem(
        raw.qrtr_not_on_modem.unwrap_or_default(),
        qrtr_services.as_ref(),
        &mut *check.problems,
    );

    let (
        Some(id),
        Some(version),
        Some(transports),
        Some(qrtr_services),
        Some(qdb),
        Some(mask_sets),
        Some(nv_allowlist),
        Some(backup_partitions),
    ) = (
        id,
        version,
        transports,
        qrtr_services,
        qdb,
        mask_sets,
        nv_allowlist,
        backup_partitions,
    )
    else {
        return None;
    };

    let modem_fs_partitions = parse_modem_fs_partitions(
        raw.modem_fs_partitions.unwrap_or_default(),
        &mut *check.problems,
    );
    if !check.ok {
        return None;
    }
    Some(Profile {
        id,
        version,
        transports,
        qrtr_services,
        qdb: Some(qdb),
        mask_sets: Some(mask_sets),
        nv_allowlist,
        backup_partitions,
        f3_map: None,
        gps_conf,
        mcfg_image_roots,
        unsupported_requests,
        qrtr_not_on_modem,
        nflog_groups,
        log_uploader_packages,
        modem_fs_partitions,
        provider_row_reverts,
    })
}

/// True for a package name or family: dot-separated parts of letters, digits and `_`, at least
/// two parts.
fn is_package_name(text: &str) -> bool {
    text.split('.').count() >= 2
        && text.split('.').all(|part| {
            !part.is_empty() && part.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
        })
}

/// The package names of list `field` without duplicates. A bad entry is left out with a problem
/// note.
fn parse_package_names(raw: Vec<String>, field: &str, problems: &mut Problems) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for (index, name) in raw.into_iter().enumerate() {
        if !is_package_name(&name) {
            problems.push(format!(
                "{field}[{index}] is not a package name and is left out"
            ));
        } else if !out.contains(&name) {
            out.push(name);
        }
    }
    out
}

/// The uploader packages of every OEM block: the strings in `log_upload_packages`.
fn parse_log_uploader_packages(
    oem: Option<BTreeMap<String, Value>>,
    problems: &mut Problems,
) -> Vec<String> {
    let mut raw: Vec<String> = Vec::new();
    for block in oem.unwrap_or_default().values() {
        if let Some(list) = block.get("log_upload_packages").and_then(Value::as_array) {
            raw.extend(list.iter().filter_map(Value::as_str).map(str::to_owned));
        }
    }
    parse_package_names(raw, "log_upload_packages", problems)
}

/// The provider row recipes of every OEM block: each item named `row_revert_<id>` that is a list
/// of `name=value` texts. A recipe that is not complete or not valid is left out with a problem
/// note, and so is a second recipe with the same id.
fn parse_provider_row_reverts(
    oem: Option<&BTreeMap<String, Value>>,
    problems: &mut Problems,
) -> Vec<ProviderRowRecipe> {
    let mut out: Vec<ProviderRowRecipe> = Vec::new();
    let Some(oem) = oem else {
        return out;
    };
    for block in oem.values() {
        let Some(items) = block.as_object() else {
            continue;
        };
        for (name, value) in items {
            let Some(id) = name.strip_prefix(RECIPE_ITEM_PREFIX) else {
                continue;
            };
            let Some(list) = value.as_array() else {
                problems.push(format!("oem {name} is not a list and is left out"));
                continue;
            };
            let texts: Vec<&str> = list.iter().filter_map(Value::as_str).collect();
            let field = |key: &str| {
                texts.iter().find_map(|text| {
                    text.strip_prefix(key)
                        .and_then(|rest| rest.strip_prefix('='))
                })
            };
            let columns: Vec<String> = field("columns")
                .map(|text| text.split(',').map(str::to_owned).collect())
                .unwrap_or_default();
            let (Some(uri), Some(key)) = (field("uri"), field("key")) else {
                problems.push(format!("oem {name} has no uri or key and is left out"));
                continue;
            };
            let id_ok = !id.is_empty()
                && id.len() <= MAX_RECIPE_TEXT
                && id
                    .bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_');
            let sizes_ok = uri.len() <= MAX_RECIPE_TEXT
                && key.len() <= MAX_RECIPE_TEXT
                && !columns.is_empty()
                && columns.len() <= MAX_RECIPE_COLUMNS
                && columns
                    .iter()
                    .all(|c| !c.is_empty() && c.len() <= MAX_RECIPE_TEXT);
            if !id_ok || !sizes_ok {
                problems.push(format!("oem {name} is not valid and is left out"));
                continue;
            }
            if out.iter().any(|recipe| recipe.id == id) {
                problems.push(format!("oem {name} repeats a recipe id and is left out"));
                continue;
            }
            out.push(ProviderRowRecipe {
                id: id.to_owned(),
                uri: uri.to_owned(),
                key_column: key.to_owned(),
                columns,
            });
        }
    }
    out
}

/// The `modem_fs_partitions` entries that are partition names. Others are left out with a
/// problem note. An empty result means the generic default of the consumer.
fn parse_modem_fs_partitions(raw: Vec<String>, problems: &mut Problems) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for (index, name) in raw.into_iter().enumerate() {
        if !is_partition_name(&name) {
            problems.push(format!(
                "modem_fs_partitions[{index}] is not a partition name and is left out"
            ));
        } else if !out.contains(&name) {
            out.push(name);
        }
    }
    out
}

/// Most `unsupported_requests` and `qrtr_not_on_modem` entries kept.
pub const MAX_LISTED_NAMES: usize = 16;

/// The known `unsupported_requests` entries, without duplicates. An unknown entry is left out
/// with a problem note, because the bridge cannot act on a request kind it does not know.
fn parse_unsupported_requests(raw: Vec<String>, problems: &mut Problems) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for (index, name) in raw.into_iter().enumerate() {
        if !KNOWN_REQUESTS.contains(&name.as_str()) {
            problems.push(format!(
                "unsupported_requests[{index}] is not a known request and is left out"
            ));
        } else if !out.contains(&name) {
            out.push(name);
        }
    }
    out
}

/// The `qrtr_not_on_modem` entries that name a service of `qrtr_services`. Others are left out
/// with a problem note.
fn parse_qrtr_not_on_modem(
    raw: Vec<String>,
    services: Option<&BTreeMap<String, u32>>,
    problems: &mut Problems,
) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for (index, name) in raw.into_iter().enumerate() {
        if out.len() >= MAX_LISTED_NAMES {
            problems.push(format!(
                "qrtr_not_on_modem has more than {MAX_LISTED_NAMES} entries"
            ));
            break;
        }
        if !services.is_some_and(|s| s.contains_key(&name)) {
            problems.push(format!(
                "qrtr_not_on_modem[{index}] is not in qrtr_services and is left out"
            ));
        } else if !out.contains(&name) {
            out.push(name);
        }
    }
    out
}

/// The NFLOG groups. Both must be given, in 1 to 65535, and differ. Anything else is left out
/// with a problem note and the generic groups apply.
fn parse_nflog_groups(raw: Option<RawNflogGroups>, problems: &mut Problems) -> Option<NflogGroups> {
    let raw = raw?;
    let group = |value: Option<u32>| {
        value
            .and_then(|v| u16::try_from(v).ok())
            .filter(|v| *v != 0)
    };
    match (group(raw.observe), group(raw.reject)) {
        (Some(observe), Some(reject)) if observe != reject => Some(NflogGroups { observe, reject }),
        _ => {
            problems.push("nflog_groups needs two different groups in 1 to 65535 and is left out");
            None
        }
    }
}

/// Most `mcfg_image_roots` entries kept. Later entries are left out.
pub const MAX_MCFG_IMAGE_ROOTS: usize = 8;

/// Folders that an image root can never be in: the kernel interfaces and the app data.
const BANNED_IMAGE_ROOT_PREFIXES: [&str; 5] = ["/proc", "/sys", "/dev", "/data", "/d"];

/// The valid `mcfg_image_roots` entries, in order. A bad entry is left out with a problem note.
fn parse_mcfg_image_roots(raw: Vec<String>, problems: &mut Problems) -> Vec<String> {
    let mut out = Vec::new();
    for (index, path) in raw.into_iter().enumerate() {
        if out.len() >= MAX_MCFG_IMAGE_ROOTS {
            problems.push(format!(
                "mcfg_image_roots has more than {MAX_MCFG_IMAGE_ROOTS} entries"
            ));
            break;
        }
        let banned = BANNED_IMAGE_ROOT_PREFIXES.iter().any(|prefix| {
            path == *prefix
                || path
                    .strip_prefix(prefix)
                    .is_some_and(|rest| rest.starts_with('/'))
        });
        if valid_gps_conf_path(&path) && !banned {
            out.push(path);
        } else {
            problems.push(format!(
                "mcfg_image_roots[{index}] is not valid and is left out"
            ));
        }
    }
    out
}

/// Most `gps_conf` entries kept. Later entries are left out.
pub const MAX_GPS_CONF: usize = 16;
/// Longest `gps_conf` path.
const MAX_GPS_CONF_PATH: usize = 256;
/// Longest SELinux type in a `gps_conf` label.
const MAX_SELINUX_TYPE: usize = 64;

/// The valid `gps_conf` entries, in order. An entry is a path string (role `hal_gps`, no label)
/// or an object with `path` and the optional `role` (`hal_gps`, `hal_izat`, `framework`;
/// default `hal_gps`) and `selinux_label`. The other members (`verified`, `applies`) are not
/// used here. A bad entry is left out and named in the problems by its index.
fn parse_gps_conf(raw: Vec<Value>, problems: &mut Problems) -> Vec<GpsConf> {
    let mut out = Vec::new();
    for (index, entry) in raw.into_iter().enumerate() {
        if out.len() >= MAX_GPS_CONF {
            problems.push(format!("gps_conf has more than {MAX_GPS_CONF} entries"));
            break;
        }
        match gps_conf_entry(&entry) {
            Some(conf) => out.push(conf),
            None => problems.push(format!("gps_conf[{index}] is not valid and is left out")),
        }
    }
    out
}

fn gps_conf_entry(entry: &Value) -> Option<GpsConf> {
    let (path, role, label) = match entry {
        Value::String(path) => (path.as_str(), GpsConfRole::HalGps, None),
        Value::Object(map) => {
            let path = map.get("path")?.as_str()?;
            let role = match map.get("role") {
                None => GpsConfRole::HalGps,
                Some(value) => match value.as_str()? {
                    "hal_gps" => GpsConfRole::HalGps,
                    "hal_izat" => GpsConfRole::HalIzat,
                    "framework" => GpsConfRole::Framework,
                    _ => return None,
                },
            };
            let label = match map.get("selinux_label") {
                None | Some(Value::Null) => None,
                Some(value) => Some(value.as_str()?),
            };
            (path, role, label)
        }
        _ => return None,
    };
    if !valid_gps_conf_path(path) {
        return None;
    }
    if let Some(label) = label
        && !valid_selinux_file_label(label)
    {
        return None;
    }
    Some(GpsConf {
        path: path.to_owned(),
        role,
        selinux_label: label.map(str::to_owned),
    })
}

/// An absolute path of plain characters, without empty, `.` or `..` parts.
fn valid_gps_conf_path(path: &str) -> bool {
    path.len() <= MAX_GPS_CONF_PATH
        && path.starts_with('/')
        && path.len() > 1
        && path
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'/' | b'.' | b'_' | b'-'))
        && path
            .split('/')
            .skip(1)
            .all(|part| !part.is_empty() && part != "." && part != "..")
}

/// `u:object_r:<type>:s0` with a type of lower-case letters, digits and `_`.
fn valid_selinux_file_label(label: &str) -> bool {
    let Some(kind) = label
        .strip_prefix("u:object_r:")
        .and_then(|rest| rest.strip_suffix(":s0"))
    else {
        return false;
    };
    !kind.is_empty()
        && kind.len() <= MAX_SELINUX_TYPE
        && kind
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
}

fn validate_transports(raw: RawTransports, check: &mut Check<'_>) -> Transports {
    let diag = check.token(raw.diag, "transports.diag");
    let diag_cmd = raw.diag_cmd.and_then(|e| {
        let svc = check.required(e.svc, "transports.diag_cmd.svc");
        let version = check.required(e.version, "transports.diag_cmd.version");
        let node = check.required(e.node, "transports.diag_cmd.node");
        let port = check.required(e.port, "transports.diag_cmd.port");
        Some(QrtrEndpoint {
            svc: svc?,
            version: version?,
            node: node?,
            port: port?,
        })
    });
    let log_order = check.bounded(raw.log_order.unwrap_or_default(), 8, "transports.log_order");
    let log_order: Vec<String> = log_order
        .into_iter()
        .filter_map(|name| check.token(Some(name), "transports.log_order entry"))
        .collect();
    check.unique(log_order.iter().map(String::as_str), "transports.log_order");
    let clients = check.bounded(
        raw.known_modem_clients.unwrap_or_default(),
        64,
        "transports.known_modem_clients",
    );
    let known_modem_clients = clients
        .into_iter()
        .filter_map(|c| {
            let name = check.token(c.name, "transports.known_modem_clients.name");
            let process = check.short_text(c.process, "transports.known_modem_clients.process");
            let verified_on = check.bounded(
                c.verified_on.unwrap_or_default(),
                8,
                "transports.known_modem_clients.verified_on",
            );
            if verified_on.iter().any(|build| !is_short_text(build)) {
                check.fail("transports.known_modem_clients.verified_on has an empty or long entry");
            }
            Some(ModemClient {
                name: name?,
                process: process?,
                uid: c.uid,
                verified_on,
            })
        })
        .collect();
    let dci = raw.dci.and_then(|d| {
        let version = check.required(d.version, "transports.dci.version");
        let port = check.required(d.port, "transports.dci.port");
        Some(DciEndpoint {
            version: version?,
            port: port?,
        })
    });
    Transports {
        diag,
        diag_cmd,
        log_order,
        known_modem_clients,
        dci,
    }
}

fn validate_services(
    services: BTreeMap<String, u32>,
    check: &mut Check<'_>,
) -> BTreeMap<String, u32> {
    if services.len() > 64 {
        check.fail(format!(
            "qrtr_services has {} entries, the limit is 64",
            services.len()
        ));
    }
    if services.keys().any(|name| !is_token(name)) {
        check.fail("qrtr_services has a name that is not a lower case token");
    }
    services
}

fn validate_qdb(raw: RawQdb, check: &mut Check<'_>) -> Option<QdbConfig> {
    let source = match check.required(raw.source, "qdb.source").as_deref() {
        Some("modem_partition") => Some(QdbSource::ModemPartition),
        Some("modem_upload") => Some(QdbSource::ModemUpload),
        Some(_) => {
            check.fail("qdb.source is not modem_partition or modem_upload");
            None
        }
        None => None,
    };
    let path = check.required(raw.path, "qdb.path").and_then(|path| {
        if is_relative_source_path(&path) {
            Some(path)
        } else {
            check.fail("qdb.path is not a safe relative path");
            None
        }
    });
    let f3_map = check.id(raw.f3_map, "qdb.f3_map");
    let entries = check.required(raw.qdbs, "qdb.qdbs");
    if entries.as_ref().is_some_and(Vec::is_empty) {
        check.fail("qdb.qdbs is empty");
    }
    let entries = check.bounded(entries.unwrap_or_default(), 8, "qdb.qdbs");
    let mut qdbs = Vec::with_capacity(entries.len());
    for entry in entries {
        let guid = check
            .required(entry.guid, "qdb.qdbs.guid")
            .and_then(|text| {
                let parsed = parse_hex::<16>(&text);
                if parsed.is_none() {
                    check.fail("qdb.qdbs.guid is not 32 lower case hexadecimal characters");
                }
                parsed
            });
        let sha256 = check
            .required(entry.sha256, "qdb.qdbs.sha256")
            .and_then(|text| {
                let parsed = parse_hex::<32>(&text);
                if parsed.is_none() {
                    check.fail("qdb.qdbs.sha256 is not 64 lower case hexadecimal characters");
                }
                parsed
            });
        let build_id = match entry.build_id {
            None => None,
            some => check.short_text(some, "qdb.qdbs.build_id"),
        };
        let role = match entry.role.as_deref() {
            None => None,
            Some("main") => Some(QdbRole::Main),
            Some("modem_oem") => Some(QdbRole::ModemOem),
            Some(_) => {
                check.fail("qdb.qdbs.role is not main or modem_oem");
                None
            }
        };
        if let (Some(guid), Some(sha256)) = (guid, sha256) {
            qdbs.push(QdbEntry {
                guid,
                sha256,
                build_id,
                role,
            });
        }
    }
    let mut guids = BTreeSet::new();
    if qdbs.iter().any(|entry| !guids.insert(entry.guid)) {
        check.fail("qdb.qdbs has a duplicate GUID");
    }
    let mains = qdbs
        .iter()
        .filter(|entry| entry.role == Some(QdbRole::Main))
        .count();
    if mains > 1 {
        check.fail("qdb.qdbs has more than one main database");
    }
    Some(QdbConfig {
        source: source?,
        path: path?,
        f3_map: f3_map?,
        qdbs,
    })
}

fn validate_mask_sets(raw: RawMaskSets, check: &mut Check<'_>) -> Option<MaskSets> {
    let minimal = check
        .required(raw.minimal, "mask_sets.minimal")
        .and_then(|m| validate_mask_set(m, "mask_sets.minimal", check));
    let standard = check
        .required(raw.standard, "mask_sets.standard")
        .and_then(|m| validate_mask_set(m, "mask_sets.standard", check));
    let research = check
        .required(raw.research, "mask_sets.research")
        .and_then(|m| validate_mask_set(m, "mask_sets.research", check));
    Some(MaskSets {
        minimal: minimal?,
        standard: standard?,
        research: research?,
    })
}

fn validate_mask_set(raw: RawMaskSet, field: &str, check: &mut Check<'_>) -> Option<MaskSet> {
    if raw.base.is_none()
        && raw.ssid_ranges.is_none()
        && raw.ssids.is_none()
        && raw.log_codes.is_none()
        && raw.mtrace_clients.is_none()
    {
        check.fail(format!("{field} is empty"));
        return None;
    }
    let base = match raw.base {
        None => None,
        some => check.token(some, field),
    };
    let ranges = check.bounded(raw.ssid_ranges.unwrap_or_default(), 64, field);
    let mut ssid_ranges = Vec::with_capacity(ranges.len());
    for range in ranges {
        let first = check.required(range.first, "ssid_ranges.first");
        let last = check.required(range.last, "ssid_ranges.last");
        if let (Some(first), Some(last)) = (first, last) {
            if first > last {
                check.fail(format!(
                    "{field} has an SSID range whose first is above its last"
                ));
            }
            ssid_ranges.push(SsidRange {
                first,
                last,
                level_mask: range.level_mask.unwrap_or(u32::MAX),
            });
        }
    }
    let singles = check.bounded(raw.ssids.unwrap_or_default(), 256, field);
    let mut ssids = Vec::with_capacity(singles.len());
    let mut seen = BTreeSet::new();
    for single in singles {
        if let Some(ssid) = check.required(single.ssid, "ssids.ssid") {
            if !seen.insert(ssid) {
                check.fail(format!("{field} has a duplicate SSID"));
            }
            ssids.push(Ssid {
                ssid,
                level_mask: single.level_mask.unwrap_or(u32::MAX),
            });
        }
    }
    let codes = check.bounded(raw.log_codes.unwrap_or_default(), 256, field);
    let mut log_codes = Vec::with_capacity(codes.len());
    for code in codes {
        let first = check.required(code.first, "log_codes.first");
        let last = check.required(code.last, "log_codes.last");
        if let (Some(first), Some(last)) = (first, last) {
            if first > last {
                check.fail(format!(
                    "{field} has a log code range whose first is above its last"
                ));
            }
            log_codes.push(LogCodeRange { first, last });
        }
    }
    let clients = check.bounded(raw.mtrace_clients.unwrap_or_default(), 256, field);
    let mut mtrace_clients = Vec::with_capacity(clients.len());
    let mut seen_clients = BTreeSet::new();
    for entry in clients {
        let client = check.required(entry.client, "mtrace_clients.client");
        let level_mask = check.required(entry.level_mask, "mtrace_clients.level_mask");
        if let (Some(client), Some(level_mask)) = (client, level_mask) {
            if !seen_clients.insert(client) {
                check.fail(format!("{field} has a duplicate Mtrace client"));
            }
            mtrace_clients.push(MtraceClientLevel { client, level_mask });
        }
    }
    Some(MaskSet {
        base,
        ssid_ranges,
        ssids,
        log_codes,
        mtrace_clients,
    })
}

fn validate_nv_allowlist(list: Vec<RawNvEntry>, check: &mut Check<'_>) -> Vec<NvEntry> {
    let list = check.bounded(list, 64, "nv_allowlist");
    let mut entries = Vec::with_capacity(list.len());
    for raw in list {
        let path = check
            .required(raw.path, "nv_allowlist.path")
            .and_then(|path| {
                if is_canonical_efs_path(&path) {
                    Some(path)
                } else {
                    check.fail("nv_allowlist.path is not a canonical EFS path");
                    None
                }
            });
        let encoding = check.token(raw.encoding, "nv_allowlist.encoding");
        let max_bytes = check
            .required(raw.max_bytes, "nv_allowlist.max_bytes")
            .and_then(|max| {
                if (1..=65_536).contains(&max) {
                    Some(max)
                } else {
                    check.fail("nv_allowlist.max_bytes is not in 1 to 65536");
                    None
                }
            });
        let applies = match check
            .required(raw.applies, "nv_allowlist.applies")
            .as_deref()
        {
            Some("live") => Some(Applies::Live),
            Some("on_modem_restart") => Some(Applies::OnModemRestart),
            Some("unknown") => Some(Applies::Unknown),
            Some(_) => {
                check.fail("nv_allowlist.applies is not live, on_modem_restart or unknown");
                None
            }
            None => None,
        };
        let revert = match check.required(raw.revert, "nv_allowlist.revert").as_deref() {
            Some("restore_prev") => Some(Revert::RestorePrev),
            Some("unlink_if_absent") => Some(Revert::UnlinkIfAbsent),
            Some(_) => {
                check.fail("nv_allowlist.revert is not restore_prev or unlink_if_absent");
                None
            }
            None => None,
        };
        if let (Some(path), Some(encoding), Some(max_bytes), Some(applies), Some(revert)) =
            (path, encoding, max_bytes, applies, revert)
        {
            entries.push(NvEntry {
                path,
                encoding,
                max_bytes,
                writable: raw.writable.unwrap_or(true),
                applies,
                revert,
            });
        }
    }
    check.unique(entries.iter().map(|e| e.path.as_str()), "nv_allowlist");
    entries
}

fn validate_partitions(list: Vec<String>, check: &mut Check<'_>) -> Vec<String> {
    let list = check.bounded(list, 32, "backup_partitions");
    if list.iter().any(|name| !is_partition_name(name)) {
        check.fail("backup_partitions has a name that is not a partition name");
    }
    check.unique(list.iter().map(String::as_str), "backup_partitions");
    list
}

fn parse_f3_map(value: &Value, qdb: Option<&QdbConfig>, problems: &mut Problems) -> Option<F3Map> {
    let raw = match RawF3Map::deserialize(value) {
        Ok(raw) => raw,
        Err(_) => {
            problems.push("f3_map is not an F3 map object. F3 decoding has no map");
            return None;
        }
    };
    if raw.schema_version != Some(F3_MAP_SCHEMA_VERSION) {
        problems.push("f3_map.schemaVersion is missing or unknown. F3 decoding has no map");
        return None;
    }
    let Some(id) = raw.map.filter(|id| is_id(id)) else {
        problems.push("f3_map.map is missing or not a valid id. F3 decoding has no map");
        return None;
    };
    if qdb.is_none_or(|qdb| qdb.f3_map != id) {
        problems.push("f3_map.map is not the map that qdb.f3_map names. F3 decoding has no map");
        return None;
    }
    let Some(version) = raw.version.filter(|v| (1..=1_000_000).contains(v)) else {
        problems.push("f3_map.version is missing or out of range. F3 decoding has no map");
        return None;
    };
    match raw.rules {
        Some(rules) if rules.len() <= MAX_F3_RULES => {}
        Some(_) => {
            problems.push("f3_map.rules has more than 1024 rules. F3 decoding has no map");
            return None;
        }
        None => {
            problems.push("f3_map.rules is missing. F3 decoding has no map");
            return None;
        }
    }
    match serde_json::to_vec(value) {
        Ok(json) => Some(F3Map { id, version, json }),
        Err(_) => {
            problems.push("f3_map could not be stored. F3 decoding has no map");
            None
        }
    }
}

// ----- Character-level checks. Each one is the JSON Schema pattern of the field.

/// `^[a-z0-9][a-z0-9._-]{0,63}$`
fn is_id(text: &str) -> bool {
    let mut bytes = text.bytes();
    let Some(first) = bytes.next() else {
        return false;
    };
    text.len() <= 64
        && (first.is_ascii_lowercase() || first.is_ascii_digit())
        && bytes.all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"._-".contains(&b))
}

/// `^[a-z][a-z0-9_]{0,63}$`
fn is_token(text: &str) -> bool {
    let mut bytes = text.bytes();
    let Some(first) = bytes.next() else {
        return false;
    };
    text.len() <= 64
        && first.is_ascii_lowercase()
        && bytes.all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
}

/// 1 to 256 characters.
fn is_short_text(text: &str) -> bool {
    !text.is_empty() && text.chars().count() <= 256
}

/// `^[A-Za-z0-9_-]{1,32}$`
fn is_partition_name(text: &str) -> bool {
    (1..=32).contains(&text.len())
        && text
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// `^(?!.*\.\.)[A-Za-z0-9_./-]+$`, 1 to 256 characters.
fn is_relative_source_path(text: &str) -> bool {
    (1..=256).contains(&text.len())
        && !text.contains("..")
        && text
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_./-".contains(&b))
}

/// `^(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+$`, 2 to 256 characters: absolute, no empty part, no part
/// that starts with a dot (so no `.` or `..` part), no trailing slash.
pub(crate) fn is_canonical_efs_path(text: &str) -> bool {
    if !(2..=256).contains(&text.len()) {
        return false;
    }
    let Some(rest) = text.strip_prefix('/') else {
        return false;
    };
    rest.split('/').all(|part| {
        let mut bytes = part.bytes();
        match bytes.next() {
            Some(first) if first.is_ascii_alphanumeric() || first == b'_' || first == b'-' => {
                bytes.all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
            }
            _ => false,
        }
    })
}

/// Parses exactly `2 * N` lower case hexadecimal characters.
pub(crate) fn parse_hex<const N: usize>(text: &str) -> Option<[u8; N]> {
    let (pairs, rest) = text.as_bytes().as_chunks::<2>();
    if !rest.is_empty() || pairs.len() != N {
        return None;
    }
    let mut out = [0u8; N];
    for (slot, pair) in out.iter_mut().zip(pairs) {
        let [high, low] = *pair;
        *slot = hex_value(high)?.checked_mul(16)? | hex_value(low)?;
    }
    Some(out)
}

fn hex_value(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => byte.checked_sub(b'0'),
        b'a'..=b'f' => byte.checked_sub(b'a').and_then(|v| v.checked_add(10)),
        _ => None,
    }
}

/// Lower case hexadecimal text of `bytes`.
pub(crate) fn to_hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len().saturating_mul(2));
    for byte in bytes {
        for nibble in [byte.wrapping_shr(4), byte & 0x0f] {
            if let Some(digit) = DIGITS.get(usize::from(nibble)) {
                out.push(char::from(*digit));
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hex_round_trip_and_refusals() {
        assert_eq!(parse_hex::<2>("0aff"), Some([0x0a, 0xff]));
        assert_eq!(to_hex(&[0x0a, 0xff]), "0aff");
        assert_eq!(parse_hex::<2>("0AFF"), None);
        assert_eq!(parse_hex::<2>("0af"), None);
        assert_eq!(parse_hex::<2>("0aff00"), None);
        assert_eq!(parse_hex::<2>("0ag0"), None);
        assert_eq!(parse_hex::<1>(""), None);
    }

    #[test]
    fn efs_path_rules_match_the_schema_pattern() {
        assert!(is_canonical_efs_path("/nv/item_files/ims/x"));
        assert!(is_canonical_efs_path("/a.b"));
        assert!(!is_canonical_efs_path("/"));
        assert!(!is_canonical_efs_path("nv/x"));
        assert!(!is_canonical_efs_path("/nv//x"));
        assert!(!is_canonical_efs_path("/nv/x/"));
        assert!(!is_canonical_efs_path("/nv/../x"));
        assert!(!is_canonical_efs_path("/nv/./x"));
        assert!(!is_canonical_efs_path("/nv/.hidden"));
        assert!(!is_canonical_efs_path("/nv/x y"));
    }

    #[test]
    fn token_and_id_rules() {
        assert!(is_token("qrtr"));
        assert!(is_token("a1_b"));
        assert!(!is_token("1a"));
        assert!(!is_token("A"));
        assert!(!is_token(""));
        assert!(!is_token(&"a".repeat(65)));
        assert!(is_id("example-modem-1.0"));
        assert!(!is_id("-x"));
        assert!(!is_id(""));
    }

    #[test]
    fn problem_list_is_bounded() {
        let mut problems = Problems::default();
        for n in 0..40 {
            problems.push(format!("problem {n}"));
        }
        let list = problems.into_vec();
        assert_eq!(list.len(), MAX_PROBLEMS);
        assert_eq!(
            list.last().map(String::as_str),
            Some("and 25 more problems")
        );
    }
}
