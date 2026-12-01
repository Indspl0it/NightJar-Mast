//! The framework settings that the app changed through its root binder helper.
//!
//! The app changes some settings through the phone service (allowed network types of a reason,
//! null ciphering, transparency notifications, 5G standalone, IMS settings) with its uid-0 root
//! binder helper, not through the guarded writer. After an uninstall the app is gone, so the
//! bridge must put those settings back itself. The parts:
//!
//! * [`sync`] serves `KIND_JOURNAL_SYNC`. Each `JournalMirror` entry names one setting
//!   (`rootbinder:<setting>`) and carries, in `prev_bytes`, the encoded helper request that sets
//!   the value from before the app changed it. The bridge keeps the first request it gets for each
//!   setting (that is the stock value) in [`STORE`]; a `PHASE_REVERTED` entry removes the setting.
//!   Then it keeps a copy of the app package at [`ROOTBINDER_APK`], so that the helper can still
//!   run after the uninstall. The copy is made again only when the installed package changed.
//! * [`revert_all`] runs during the uninstall clean-up: each kept request runs once through the
//!   fixed command `RootBinderRevert` (`app_process` with the kept copy). The helper accepts only
//!   its fixed calls, so a request can only set one of those settings.
//!
//! The app also changes a few things through its root shell (the OEM log upload packages and
//! settings, the A-GPS setting). It mirrors those the same way, with two more target kinds:
//!
//! * `package:<package>`: the app disabled the package; the revert enables it again
//!   (`PackageEnable`). `prev_bytes` is not used.
//! * `setting:<global|secure|system>:<key>`: the app changed the setting; `prev_bytes` holds the
//!   value from before, or `prev_absent` says the setting did not exist. The revert puts the value
//!   back or deletes the setting (`SettingPut`).
//!
//! Next to the store, `journal/framework-meta` keeps for each setting what the plan needs
//! ([`Meta`]): the key of the SIM that it belongs to and the modem build. The restore reads it
//! before each revert ([`pre_check`]): a setting of a SIM that is not in the phone is skipped (it
//! stays open and shows in the restore report as skipped), and a setting from another modem
//! firmware is left alone, closed and reported. A store without a meta line for a setting (an
//! older store) puts that setting back as before. A later change by somebody else is not checked:
//! the root binder requests are opaque to the bridge and no fixed command reads a setting or a
//! package state, so there is nothing to compare with.
//!
//! A row of an OEM content provider that the app changed through its root shell (for example a
//! freezer exemption) uses a third kind, `oem:<recipe id>:<package>`. `prev_bytes` holds the stock
//! integer values joined with `_`, in the column order of the recipe. The recipe (provider URI,
//! the column that holds the package name, the value columns) is device data in the OEM section of the
//! profile (`row_revert_<recipe id>`), never in this code. The revert is one typed fixed command
//! (`ContentUpdate`). A phone whose profile has no such recipe skips the entry and logs it.
//!
//! In the store a package entry holds the byte [`PACKAGE_MARK`]; a setting entry holds
//! [`SETTING_PUT`] and the value, or [`SETTING_DELETE`].

use std::collections::BTreeMap;
use std::fs;
use std::io::Write as _;
use std::path::{Path, PathBuf};

use log::{info, warn};
use nj_exec::fields::{MAX_ROOTBINDER_MESSAGE, MAX_SETTING_VALUE_LEN, ROOTBINDER_APK};
use nj_exec::{
    ContentColumn, ContentUpdate, ContentUri, NightjarPropKey, PackageName, RootBinderMessage,
    SettingKey, SettingNamespace, SettingValue,
};
use nj_profile::ProviderRowRecipe;
use nj_proto::v1::JournalMirror;
use nj_proto::v1::enforcement_event::Phase;
use nj_restore::World;
use nj_restore::stock::hmac::is_sim_key;
use nj_restore::stock::notes::Notes;
use prost::Message as _;

use nj_writer::system::{SystemExecutor, SystemPort};

use super::Registry;
use super::wiring_exec::open_system;

/// The framework parts add no registry entry.
pub(crate) fn register(_registry: &mut Registry) {}

/// The kept revert requests, relative to the bridge state folder.
pub(crate) const STORE: &str = "journal/framework-reverts";

/// The first line of the store file.
const STORE_HEADER: &str = "nj-framework-reverts 1";

/// The prefix of every setting name.
const TARGET_PREFIX: &str = "rootbinder:";

/// The longest setting name.
const MAX_TARGET_LEN: usize = 96;

/// The most kept settings.
const MAX_ENTRIES: usize = 64;

/// The folder of installed app packages.
const APP_DIR: &str = "/data/app";

/// The folder name start of the app package folder.
const APP_DIR_PREFIX: &str = "dev.nightjar.mast-";

/// The most folder entries read while the app package is searched.
const MAX_DIR_ENTRIES: usize = 4096;

/// The record of the package that the copy came from, next to the copy.
const STAMP_NAME: &str = "source.stamp";

/// The prefix of a package that the app disabled through its root shell.
const PACKAGE_PREFIX: &str = "package:";

/// The prefix of a provider row that the app changed through its root shell.
const OEM_PREFIX: &str = "oem:";

/// The longest recipe id in a target.
const MAX_RECIPE_ID_LEN: usize = 48;

/// The most stock values of one provider row, and the longest saved value text.
const MAX_ROW_VALUES: usize = 8;
const MAX_ROW_VALUE_BYTES: usize = 96;

/// The prefix of a setting that the app changed through its root shell.
const SETTING_PREFIX: &str = "setting:";

/// The stored byte of a package entry.
const PACKAGE_MARK: u8 = 1;

/// The first stored byte of a setting entry whose value is put back; the value follows.
const SETTING_PUT: u8 = 1;

/// The stored byte of a setting entry that is deleted (it did not exist before).
const SETTING_DELETE: u8 = 0;

/// The most bytes of one stored entry.
const MAX_STORED_BYTES: usize = if MAX_ROOTBINDER_MESSAGE > MAX_SETTING_VALUE_LEN.saturating_add(1) {
    MAX_ROOTBINDER_MESSAGE
} else {
    MAX_SETTING_VALUE_LEN.saturating_add(1)
};

/// One kept revert.
#[derive(Debug, Clone, PartialEq, Eq)]
enum Revert {
    /// A root binder helper request.
    RootBinder(RootBinderMessage),
    /// Enable this package again.
    Package(PackageName),
    /// Put this setting back, or delete it when the value is `None`.
    Setting(SettingNamespace, SettingKey, Option<SettingValue>),
    /// Put the stock integer values back into the provider row of this package. The first part is
    /// the recipe id.
    ProviderRow(String, PackageName, Vec<i64>),
}

/// True for a root binder setting name the bridge accepts: the prefix, then lower case letters,
/// digits, `:`, `_` and `-`.
fn valid_rootbinder_target(target: &str) -> bool {
    target.len() <= MAX_TARGET_LEN
        && target.strip_prefix(TARGET_PREFIX).is_some_and(|rest| {
            !rest.is_empty()
                && rest.bytes().all(|b| {
                    b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b':' | b'_' | b'-')
                })
        })
}

/// The recipe id and the package of an `oem:<recipe id>:<package>` target.
fn oem_target(target: &str) -> Option<(String, PackageName)> {
    let rest = target.strip_prefix(OEM_PREFIX)?;
    let (id, package) = rest.split_once(':')?;
    let id_ok = !id.is_empty()
        && id.len() <= MAX_RECIPE_ID_LEN
        && id
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_');
    if !id_ok {
        return None;
    }
    Some((id.to_owned(), PackageName::new(package).ok()?))
}

/// The integer values of a saved provider row: integers joined with `_`. An integer is ASCII
/// digits with an optional leading `-`, so a stock value below zero comes back too. A value that
/// does not fit `i64` is refused.
fn row_values(bytes: &[u8]) -> Option<Vec<i64>> {
    if bytes.is_empty() || bytes.len() > MAX_ROW_VALUE_BYTES {
        return None;
    }
    let text = std::str::from_utf8(bytes).ok()?;
    let mut values = Vec::new();
    for part in text.split('_') {
        let digits = part.strip_prefix('-').unwrap_or(part);
        if digits.is_empty() || part.len() > 12 || !digits.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        values.push(part.parse::<i64>().ok()?);
    }
    (values.len() <= MAX_ROW_VALUES).then_some(values)
}

/// The typed update that puts `values` back into the row of `package`, from the recipe `id` of
/// the profile. The refusal code is a fixed text: `no_recipe` (this phone has no such recipe),
/// `recipe_mismatch` (the saved values do not fit the columns of the recipe) or `recipe_invalid`
/// (the recipe has text that the command fields refuse).
fn provider_row_update(
    recipes: &[ProviderRowRecipe],
    id: &str,
    package: PackageName,
    values: &[i64],
) -> Result<ContentUpdate, &'static str> {
    let recipe = recipes
        .iter()
        .find(|recipe| recipe.id == id)
        .ok_or("no_recipe")?;
    if recipe.columns.len() != values.len() {
        return Err("recipe_mismatch");
    }
    let uri = ContentUri::new(&recipe.uri).map_err(|_| "recipe_invalid")?;
    let key = ContentColumn::new(&recipe.key_column).map_err(|_| "recipe_invalid")?;
    let mut binds = Vec::with_capacity(values.len());
    for (column, value) in recipe.columns.iter().zip(values) {
        binds.push((
            ContentColumn::new(column).map_err(|_| "recipe_invalid")?,
            *value,
        ));
    }
    ContentUpdate::new(uri, binds, key, package).map_err(|_| "recipe_invalid")
}

/// The table and key of a `setting:<namespace>:<key>` target.
fn setting_target(target: &str) -> Option<(SettingNamespace, SettingKey)> {
    let rest = target.strip_prefix(SETTING_PREFIX)?;
    let (namespace, key) = rest.split_once(':')?;
    Some((SettingNamespace::parse(namespace)?, SettingKey::new(key).ok()?))
}

/// The package of a `package:<package>` target.
fn package_target(target: &str) -> Option<PackageName> {
    PackageName::new(target.strip_prefix(PACKAGE_PREFIX)?).ok()
}

/// True when `target` names a root binder setting.
fn is_rootbinder(target: &str) -> bool {
    target.starts_with(TARGET_PREFIX)
}

/// The revert that the stored `bytes` of `target` hold, or `None` when they are not valid.
fn decode(target: &str, bytes: &[u8]) -> Option<Revert> {
    if is_rootbinder(target) {
        if !valid_rootbinder_target(target) {
            return None;
        }
        return RootBinderMessage::new(bytes).ok().map(Revert::RootBinder);
    }
    if let Some(package) = package_target(target) {
        return (bytes == [PACKAGE_MARK]).then_some(Revert::Package(package));
    }
    if target.starts_with(OEM_PREFIX) {
        let (id, package) = oem_target(target)?;
        return Some(Revert::ProviderRow(id, package, row_values(bytes)?));
    }
    let (namespace, key) = setting_target(target)?;
    match bytes.split_first() {
        Some((&SETTING_DELETE, [])) => Some(Revert::Setting(namespace, key, None)),
        Some((&SETTING_PUT, value)) => {
            let value = SettingValue::new(std::str::from_utf8(value).ok()?).ok()?;
            Some(Revert::Setting(namespace, key, Some(value)))
        }
        _ => None,
    }
}

/// The bytes to store for one applied mirror entry, or `None` when the entry is not valid.
fn stored(target: &str, prev_bytes: &[u8], prev_absent: bool) -> Option<Vec<u8>> {
    let bytes = if is_rootbinder(target) {
        prev_bytes.to_vec()
    } else if target.starts_with(PACKAGE_PREFIX) {
        vec![PACKAGE_MARK]
    } else if target.starts_with(OEM_PREFIX) {
        // A row that did not exist before has nothing to put back: refused.
        if prev_absent {
            return None;
        }
        prev_bytes.to_vec()
    } else if prev_absent {
        vec![SETTING_DELETE]
    } else {
        let mut bytes = Vec::with_capacity(prev_bytes.len().saturating_add(1));
        bytes.push(SETTING_PUT);
        bytes.extend_from_slice(prev_bytes);
        bytes
    };
    decode(target, &bytes).map(|_| bytes)
}

/// True for a target name the bridge accepts, of any kind.
fn valid_target(target: &str) -> bool {
    valid_rootbinder_target(target)
        || package_target(target).is_some()
        || oem_target(target).is_some()
        || setting_target(target).is_some()
}

/// Reads the kept requests. A missing file is empty; a damaged line is skipped.
pub(crate) fn load(state_dir: &Path) -> BTreeMap<String, Vec<u8>> {
    let mut map = BTreeMap::new();
    let Ok(text) = fs::read_to_string(state_dir.join(STORE)) else {
        return map;
    };
    let mut lines = text.lines();
    if lines.next() != Some(STORE_HEADER) {
        warn!("framework reverts: the store has an unknown header; it is ignored");
        return map;
    }
    for line in lines {
        let Some((target, hex)) = line.split_once(' ') else {
            continue;
        };
        if let Some(bytes) = from_hex(hex)
            && decode(target, &bytes).is_some()
        {
            map.insert(target.to_owned(), bytes);
        }
    }
    map
}

fn save(state_dir: &Path, map: &BTreeMap<String, Vec<u8>>) -> std::io::Result<()> {
    let path = state_dir.join(STORE);
    let parent = path.parent().unwrap_or(state_dir);
    fs::create_dir_all(parent)?;
    let mut text = String::from(STORE_HEADER);
    text.push('\n');
    for (target, bytes) in map {
        text.push_str(target);
        text.push(' ');
        text.push_str(&to_hex(bytes));
        text.push('\n');
    }
    let tmp = path.with_extension("tmp");
    {
        let mut file = fs::File::create(&tmp)?;
        file.write_all(text.as_bytes())?;
        file.sync_all()?;
    }
    fs::rename(&tmp, &path)
}

/// The kept facts of one setting, for the restore plan.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub(crate) struct Meta {
    /// The key of the SIM that the setting belongs to. Empty for a setting that is not tied to a SIM.
    pub(crate) sim_key: String,
    /// The modem build at the time of the change. Empty for a setting that does not depend on it.
    pub(crate) build: String,
}

/// The kept facts, relative to the bridge state folder.
pub(crate) const META_STORE: &str = "journal/framework-meta";

/// The first line of the meta file.
const META_HEADER: &str = "nj-framework-meta 2";

/// The longest modem build text kept.
const MAX_BUILD_LEN: usize = 128;

/// The SIM slot of a root binder target that ends in a slot (`rootbinder:nettype:0:1`,
/// `rootbinder:gpslock:0`), or `None` for a target for all slots or one without a slot.
fn slot_of_target(target: &str) -> Option<u32> {
    if !is_rootbinder(target) {
        return None;
    }
    target.rsplit(':').next()?.parse::<u32>().ok()
}

/// A text as hex, or `-` for the empty text.
fn text_field(text: &str) -> String {
    if text.is_empty() {
        "-".to_owned()
    } else {
        to_hex(text.as_bytes())
    }
}

/// The text of a [`text_field`], or `None` when it is not valid.
fn parse_text_field(field: &str) -> Option<String> {
    if field == "-" {
        return Some(String::new());
    }
    String::from_utf8(from_hex(field)?).ok()
}

/// Reads the meta file. A missing file is empty. A damaged or unknown line is skipped, so the
/// setting of that line keeps the old behaviour.
pub(crate) fn load_meta(state_dir: &Path) -> BTreeMap<String, Meta> {
    let mut map = BTreeMap::new();
    let Ok(text) = fs::read_to_string(state_dir.join(META_STORE)) else {
        return map;
    };
    let mut lines = text.lines();
    if lines.next() != Some(META_HEADER) {
        return map;
    }
    for line in lines {
        let fields: Vec<&str> = line.split(' ').collect();
        let [target, sim_key, build] = fields.as_slice() else {
            continue;
        };
        if !valid_target(target) {
            continue;
        }
        let (Some(sim_key), Some(build)) = (parse_text_field(sim_key), parse_text_field(build))
        else {
            continue;
        };
        if (!sim_key.is_empty() && !is_sim_key(&sim_key)) || build.len() > MAX_BUILD_LEN {
            continue;
        }
        map.insert((*target).to_owned(), Meta { sim_key, build });
    }
    map
}

fn save_meta(state_dir: &Path, map: &BTreeMap<String, Meta>) -> std::io::Result<()> {
    let path = state_dir.join(META_STORE);
    let parent = path.parent().unwrap_or(state_dir);
    fs::create_dir_all(parent)?;
    let mut text = String::from(META_HEADER);
    text.push('\n');
    for (target, meta) in map {
        text.push_str(&format!(
            "{target} {} {}\n",
            text_field(&meta.sim_key),
            text_field(&meta.build),
        ));
    }
    let tmp = path.with_extension("tmp");
    {
        let mut file = fs::File::create(&tmp)?;
        file.write_all(text.as_bytes())?;
        file.sync_all()?;
    }
    fs::rename(&tmp, &path)
}

/// Adds the meta of each mirror entry whose setting is new to the store (`before` is the store
/// before the merge). The first entry of a setting holds the facts of the stock change, like the
/// prior value. A setting that the mirror reverts loses its meta. `slot_key` gives the SIM key
/// that the bridge learned for a slot; it ties a setting of a slot to its SIM when the app sent no
/// key.
pub(crate) fn merge_meta(
    meta: &mut BTreeMap<String, Meta>,
    before: &BTreeMap<String, Vec<u8>>,
    mirror: &JournalMirror,
    slot_key: &dyn Fn(u32) -> Option<String>,
) {
    for entry in &mirror.entries {
        if entry.state == Phase::Reverted as i32 {
            meta.remove(&entry.target);
            continue;
        }
        if before.contains_key(&entry.target) || meta.contains_key(&entry.target) {
            continue;
        }
        let sim_key = if is_sim_key(&entry.sim_key) {
            entry.sim_key.clone()
        } else {
            slot_of_target(&entry.target)
                .and_then(slot_key)
                .unwrap_or_default()
        };
        let build = if entry.build.len() <= MAX_BUILD_LEN {
            entry.build.clone()
        } else {
            String::new()
        };
        meta.insert(entry.target.clone(), Meta { sim_key, build });
    }
}

/// What the phone shows about the SIM of one setting now.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum SimNow {
    /// The key of the SIM in the slot now.
    Key(String),
    /// No SIM is in the slot.
    Absent,
    /// The bridge cannot tell.
    Unknown,
}

/// What the restore does with one kept setting.
///
/// A later change by somebody else is not checked here: the framework settings have no read that
/// the bridge can compare with (the root binder requests are opaque to the bridge, and the fixed
/// commands have no read of a setting or a package state). The journal entries of the modem layer
/// have that check in the planner of `nj-restore`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum PreCheck {
    /// Put the stock value back.
    Run,
    /// Do not put it back now. The setting stays open. The reason is a fixed text.
    Skip(&'static str),
    /// The modem firmware changed. The value stays and the entry closes.
    FirmwareChanged,
}

/// Decides the first step for one setting. A pure function of its facts.
pub(crate) fn pre_check(meta: Option<&Meta>, sim: &SimNow, build_now: Option<&str>) -> PreCheck {
    // A store without meta for the setting: the old behaviour, a plain put-back.
    let Some(meta) = meta else {
        return PreCheck::Run;
    };
    if !meta.build.is_empty()
        && let Some(now) = build_now
        && now != meta.build
    {
        return PreCheck::FirmwareChanged;
    }
    if !meta.sim_key.is_empty() {
        match sim {
            SimNow::Absent => return PreCheck::Skip("sim_not_present"),
            SimNow::Key(key) if *key != meta.sim_key => return PreCheck::Skip("other_sim"),
            SimNow::Key(_) | SimNow::Unknown => {}
        }
    }
    PreCheck::Run
}

/// The SIM of `target` now. A setting without a slot has none. The world holds the keys that were
/// read; for an allowed network types setting the bridge also reads the slot, because an empty
/// slot fails that read.
fn sim_now<P: SystemPort>(system: &mut SystemExecutor<P>, world: &World, target: &str) -> SimNow {
    let Some(slot) = slot_of_target(target) else {
        return SimNow::Unknown;
    };
    if let Some(key) = world.sim_keys.get(&slot) {
        return SimNow::Key(key.clone());
    }
    if !world.sim_keys.is_empty() {
        return SimNow::Absent;
    }
    if target.starts_with("rootbinder:nettype:") && !system.network_types_readable(slot) {
        return SimNow::Absent;
    }
    SimNow::Unknown
}

/// Lower case hexadecimal of any stored bytes. A stored setting is its value plus one marker
/// byte, so it can be longer than a root binder message: the length rules of that type must not
/// apply here, or the line would be written empty and the revert lost at the next load.
fn to_hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len().saturating_mul(2));
    for byte in bytes {
        for nibble in [byte.checked_shr(4).unwrap_or(0), byte & 0x0F] {
            let digit = DIGITS.get(usize::from(nibble)).copied().unwrap_or(b'0');
            out.push(char::from(digit));
        }
    }
    out
}

fn from_hex(text: &str) -> Option<Vec<u8>> {
    if text.is_empty() || text.len() > MAX_STORED_BYTES.saturating_mul(2) {
        return None;
    }
    let digit = |b: u8| match b {
        b'0'..=b'9' => b.checked_sub(b'0'),
        b'a'..=b'f' => b.checked_sub(b'a').and_then(|v| v.checked_add(10)),
        _ => None,
    };
    let (pairs, rest) = text.as_bytes().as_chunks::<2>();
    if !rest.is_empty() {
        return None;
    }
    pairs
        .iter()
        .map(|[hi, lo]| {
            let hi = digit(*hi)?;
            let lo = digit(*lo)?;
            hi.checked_mul(16).and_then(|v| v.checked_add(lo))
        })
        .collect()
}

/// The longest list of rejected targets that the bridge sends back.
const MAX_REJECTED_REPORTED: usize = 16;

/// What one merge did with the entries that it did not keep.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub(crate) struct Merged {
    /// The entries that were skipped, each with a fixed refusal code, in request order. A skipped
    /// entry never stops the entries after it.
    pub(crate) rejected: Vec<(String, &'static str)>,
}

impl Merged {
    /// The reply text for the app: one rejected target for each line, at most
    /// [`MAX_REJECTED_REPORTED`]. Empty when every entry was kept.
    pub(crate) fn reply(&self) -> String {
        let mut out = String::new();
        for (target, _) in self.rejected.iter().take(MAX_REJECTED_REPORTED) {
            out.push_str(target);
            out.push('\n');
        }
        out
    }
}

/// A target name that is safe to log and to send back: a bounded length of printable ASCII.
fn loggable(target: &str) -> String {
    target
        .chars()
        .take(MAX_TARGET_LEN)
        .map(|c| if c.is_ascii_graphic() { c } else { '?' })
        .collect()
}

/// Merges `mirror` into `map`. An entry that is not valid is skipped and logged, and the entries
/// after it are still kept; the skipped entries are in the returned [`Merged`]. One bad entry
/// must not cost the app the other reverts of the same sync. Returns the refusal code
/// `too_many` when the kept settings would pass [`MAX_ENTRIES`]; then nothing is merged.
pub(crate) fn merge(
    map: &mut BTreeMap<String, Vec<u8>>,
    mirror: &JournalMirror,
) -> Result<Merged, &'static str> {
    let mut next = map.clone();
    let mut merged = Merged::default();
    for entry in &mirror.entries {
        if !valid_target(&entry.target) {
            warn!(
                "framework reverts: entry skipped, target_invalid: {}",
                loggable(&entry.target)
            );
            merged.rejected.push((loggable(&entry.target), "target_invalid"));
            continue;
        }
        if entry.state == Phase::Reverted as i32 {
            next.remove(&entry.target);
            continue;
        }
        let Some(bytes) = stored(&entry.target, &entry.prev_bytes, entry.prev_absent) else {
            warn!(
                "framework reverts: entry skipped, revert_invalid: {}",
                loggable(&entry.target)
            );
            merged.rejected.push((loggable(&entry.target), "revert_invalid"));
            continue;
        };
        // The first request for a setting holds the stock value: a later one never replaces it.
        next.entry(entry.target.clone()).or_insert(bytes);
    }
    if next.len() > MAX_ENTRIES {
        return Err("too_many");
    }
    *map = next;
    Ok(merged)
}

/// What a journal sync did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct SyncOutcome {
    /// The number of settings that the store holds now.
    pub(crate) kept: usize,
    /// The entries that were skipped.
    pub(crate) merged: Merged,
}

/// Serves `KIND_JOURNAL_SYNC`: merges the payload into the store and keeps the package copy.
/// Returns what was kept and what was skipped, or the refusal code.
pub(crate) fn sync(state_dir: &Path, payload: &[u8]) -> Result<SyncOutcome, &'static str> {
    let mirror = JournalMirror::decode(payload).map_err(|_| "payload_invalid")?;
    let mut map = load(state_dir);
    let before = map.clone();
    let merged = merge(&mut map, &mirror)?;
    let mut meta = load_meta(state_dir);
    let notes = Notes::load(state_dir);
    merge_meta(&mut meta, &before, &mirror, &|slot| {
        notes.slot_key(slot).map(str::to_owned)
    });
    meta.retain(|target, _| map.contains_key(target));
    if let Err(err) = save(state_dir, &map) {
        warn!("framework reverts: the store was not written: {err}");
        return Err("store_failed");
    }
    if let Err(err) = save_meta(state_dir, &meta) {
        // The settings are kept. Without their meta they are put back as before.
        warn!("framework reverts: the meta file was not written: {err}");
    }
    // Only the root binder reverts need the package copy: they run the helper from it.
    if map.keys().any(|target| is_rootbinder(target)) && !keep_package_copy() {
        return Err("package_not_kept");
    }
    Ok(SyncOutcome {
        kept: map.len(),
        merged,
    })
}

/// The installed app package: `/data/app/<folder>/base.apk` or
/// `/data/app/<random>/<folder>/base.apk`, where the folder name starts with the package name.
pub(crate) fn installed_package() -> Option<PathBuf> {
    let package_in = |dir: &Path| -> Option<PathBuf> {
        fs::read_dir(dir)
            .ok()?
            .take(MAX_DIR_ENTRIES)
            .filter_map(Result::ok)
            .find(|entry| {
                entry
                    .file_name()
                    .to_str()
                    .is_some_and(|name| name.starts_with(APP_DIR_PREFIX))
            })
            .map(|entry| entry.path().join("base.apk"))
            .filter(|apk| apk.is_file())
    };
    let root = Path::new(APP_DIR);
    if let Some(apk) = package_in(root) {
        return Some(apk);
    }
    fs::read_dir(root)
        .ok()?
        .take(MAX_DIR_ENTRIES)
        .filter_map(Result::ok)
        .filter(|entry| entry.file_type().is_ok_and(|kind| kind.is_dir()))
        .find_map(|entry| package_in(&entry.path()))
}

/// Keeps a copy of the installed app package at [`ROOTBINDER_APK`]. The copy is made only when
/// the package changed since the last copy (path, size or change time). True when a current copy
/// is there.
fn keep_package_copy() -> bool {
    let Some(source) = installed_package() else {
        warn!("framework reverts: the app package was not found; no copy is kept");
        return Path::new(ROOTBINDER_APK).is_file();
    };
    let copy = Path::new(ROOTBINDER_APK);
    let Some(dir) = copy.parent() else {
        return false;
    };
    let stamp = match fs::metadata(&source) {
        Ok(meta) => {
            let changed = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map_or(0, |d| d.as_secs());
            format!("{} {} {changed}", source.display(), meta.len())
        }
        Err(err) => {
            warn!("framework reverts: the app package cannot be read: {err}");
            return copy.is_file();
        }
    };
    let stamp_path = dir.join(STAMP_NAME);
    if copy.is_file() && fs::read_to_string(&stamp_path).is_ok_and(|old| old == stamp) {
        return true;
    }
    let tmp = dir.join("base.apk.tmp");
    let result = fs::create_dir_all(dir)
        .and_then(|()| fs::copy(&source, &tmp))
        .and_then(|_| fs::rename(&tmp, copy))
        .and_then(|()| fs::write(&stamp_path, &stamp));
    match result {
        Ok(()) => {
            info!("framework reverts: a copy of the app package is kept for the revert");
            true
        }
        Err(err) => {
            warn!("framework reverts: the app package copy failed: {err}");
            let _ = fs::remove_file(&tmp);
            false
        }
    }
}

/// The `persist.nightjar.mast.*` properties that the hook kill switch reads. They stay in the property
/// area after the app is gone, so the clean-up clears them.
const KILL_SWITCH_PROPS: [&str; 3] = [
    "persist.nightjar.mast.hook.disabled",
    "persist.nightjar.mast.hook.off",
    "persist.nightjar.mast.hook.empty",
];

/// What the restore did with one kept framework setting.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum FrameworkResult {
    /// The stock value is back. The setting left the store.
    PutBack,
    /// The put-back failed. The setting stays. The reason is a fixed text.
    Failed(&'static str),
    /// The setting was not put back now and stays open. The reason is a fixed text.
    Skipped(&'static str),
    /// The modem firmware changed. The value stays and the setting left the store.
    FirmwareChanged,
}

/// The result of [`revert_all`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct FrameworkRun {
    /// One entry for each kept setting: the target, the stored prior value and the result.
    pub(crate) items: Vec<(String, Vec<u8>, FrameworkResult)>,
    /// True when every `persist.nightjar.mast.*` property is cleared.
    pub(crate) props_cleared: bool,
}

impl FrameworkRun {
    /// A run with nothing kept and nothing to clear.
    #[cfg(test)]
    pub(crate) fn none() -> Self {
        Self {
            items: Vec::new(),
            props_cleared: true,
        }
    }

    /// True when every setting is put back or closed and the properties are clear.
    #[cfg(test)]
    pub(crate) fn complete(&self) -> bool {
        self.props_cleared
            && self.items.iter().all(|(_, _, result)| {
                matches!(
                    result,
                    FrameworkResult::PutBack | FrameworkResult::FirmwareChanged
                )
            })
    }
}

/// Runs every kept request once and clears the `persist.nightjar.mast.*` properties, for the
/// restore and the uninstall clean-up. The plan checks come first ([`pre_check`]): a setting of a
/// SIM that is not in the phone is skipped and stays open; a setting that belongs to another modem
/// firmware is left alone and closed.
pub(crate) fn revert_all(state_dir: &Path, world: &World) -> FrameworkRun {
    let map = load(state_dir);
    let mut meta = load_meta(state_dir);
    let Some(mut system) = open_system() else {
        warn!(
            "framework reverts: no writer key; {} settings stay",
            map.len()
        );
        return FrameworkRun {
            items: map
                .into_iter()
                .map(|(target, bytes)| (target, bytes, FrameworkResult::Failed("no_writer_key")))
                .collect(),
            props_cleared: false,
        };
    };
    let have_copy = Path::new(ROOTBINDER_APK).is_file();
    let mut run = BTreeMap::new();
    let mut items: Vec<(String, Vec<u8>, FrameworkResult)> = Vec::new();
    for (target, bytes) in &map {
        let sim = sim_now(&mut system, world, target);
        match pre_check(meta.get(target), &sim, world.modem_build.as_deref()) {
            PreCheck::Run => {
                run.insert(target.clone(), bytes.clone());
            }
            PreCheck::Skip(reason) => {
                warn!("framework reverts: {target} skipped: {reason}");
                items.push((target.clone(), bytes.clone(), FrameworkResult::Skipped(reason)));
            }
            PreCheck::FirmwareChanged => {
                warn!("framework reverts: {target} is from another modem firmware; it stays");
                items.push((target.clone(), bytes.clone(), FrameworkResult::FirmwareChanged));
            }
        }
    }
    for (target, result) in run_reverts_each(&mut system, &run, have_copy) {
        let bytes = run.get(&target).cloned().unwrap_or_default();
        let result = match result {
            Ok(()) => FrameworkResult::PutBack,
            Err(reason) => FrameworkResult::Failed(reason),
        };
        items.push((target, bytes, result));
    }
    // A setting that was put back, or closed, leaves the store, so that a later run (the module
    // restore after the app restore, or a second uninstall pass) never puts a stale stock value on
    // top of a change that the user made since. A setting that was not put back stays.
    let done: Vec<&String> = items
        .iter()
        .filter(|(_, _, result)| {
            matches!(
                result,
                FrameworkResult::PutBack | FrameworkResult::FirmwareChanged
            )
        })
        .map(|(target, _, _)| target)
        .collect();
    if !done.is_empty() {
        let mut left = map.clone();
        for target in done {
            left.remove(target);
            meta.remove(target);
        }
        if let Err(err) = save(state_dir, &left) {
            warn!("framework reverts: the store was not updated after the reverts: {err}");
        }
        meta.retain(|target, _| left.contains_key(target));
        if let Err(err) = save_meta(state_dir, &meta) {
            warn!("framework reverts: the meta file was not updated: {err}");
        }
    }
    let props_cleared = clear_kill_switches(&mut system);
    FrameworkRun {
        items,
        props_cleared,
    }
}

/// Clears each kill switch property once. A failed clear never stops the next one. True when every
/// one ran.
fn clear_kill_switches<P: SystemPort>(system: &mut SystemExecutor<P>) -> bool {
    let mut all = true;
    // Every property under the exact prefix `persist.nightjar.mast.`, the hook ones included. A
    // property of another NightJar app has another prefix and stays.
    match system.reset_hook_kill_switches() {
        Ok(count) => info!("framework reverts: {count} NightJar Mast properties cleared"),
        Err(err) => {
            warn!("framework reverts: the property clean-up failed: {}", err.0);
            all = false;
        }
    }
    for name in KILL_SWITCH_PROPS {
        let result = match NightjarPropKey::new(name) {
            Ok(key) => system.clear_nightjar_prop(key).map_err(|err| err.0),
            Err(_) => Err("the property name is not valid"),
        };
        if let Err(reason) = result {
            warn!("framework reverts: {name} not cleared: {reason}");
            all = false;
        }
    }
    all
}

/// Runs each kept revert of `map` once through `system`. The root binder reverts run only when
/// the package copy is there (`have_copy`); the package and setting reverts never need it. A
/// failed revert never stops the next one. True when every one ran.
#[cfg(test)]
fn run_reverts<P: SystemPort>(
    system: &mut SystemExecutor<P>,
    map: &BTreeMap<String, Vec<u8>>,
    have_copy: bool,
) -> bool {
    run_reverts_each(system, map, have_copy)
        .iter()
        .all(|(_, result)| result.is_ok())
}

/// Runs each kept revert once and gives the result of each target, in the order of the store. The
/// provider row recipes come from the active device profile.
fn run_reverts_each<P: SystemPort>(
    system: &mut SystemExecutor<P>,
    map: &BTreeMap<String, Vec<u8>>,
    have_copy: bool,
) -> Vec<(String, Result<(), &'static str>)> {
    let recipes = super::wiring_profile::PROFILE
        .active()
        .profile
        .provider_row_reverts
        .clone();
    run_reverts_with(system, map, have_copy, &recipes)
}

/// [`run_reverts_each`] with the provider row recipes given.
fn run_reverts_with<P: SystemPort>(
    system: &mut SystemExecutor<P>,
    map: &BTreeMap<String, Vec<u8>>,
    have_copy: bool,
    recipes: &[ProviderRowRecipe],
) -> Vec<(String, Result<(), &'static str>)> {
    let mut results = Vec::with_capacity(map.len());
    for (target, bytes) in map {
        let result = match decode(target, bytes) {
            None => Err("the kept revert is not valid"),
            Some(Revert::RootBinder(_)) if !have_copy => Err("no package copy"),
            Some(Revert::RootBinder(message)) => {
                system.root_binder_revert(message).map_err(|err| err.0)
            }
            Some(Revert::Package(package)) => system.enable_package(package).map_err(|err| err.0),
            Some(Revert::Setting(namespace, key, value)) => system
                .restore_setting(namespace, key, value)
                .map_err(|err| err.0),
            Some(Revert::ProviderRow(id, package, values)) => {
                match provider_row_update(recipes, &id, package, &values) {
                    Ok(update) => system.restore_content(update).map_err(|err| err.0),
                    Err(code) => Err(code),
                }
            }
        };
        match result {
            Ok(()) => info!("framework reverts: {target} put back"),
            Err(reason) => warn!("framework reverts: {target} not put back: {reason}"),
        }
        results.push((target.clone(), result));
    }
    results
}

#[cfg(test)]
mod tests {
    use nj_proto::v1::journal_mirror::Entry;

    use super::*;

    fn entry(target: &str, prev: &[u8], phase: Phase) -> Entry {
        Entry {
            txn_id: 1,
            action_id: "test".to_owned(),
            target: target.to_owned(),
            prev_bytes: prev.to_vec(),
            prev_absent: false,
            state: phase as i32,
            ..Entry::default()
        }
    }

    #[test]
    fn the_first_request_of_a_setting_is_kept() {
        let mut map = BTreeMap::new();
        let first = JournalMirror {
            entries: vec![entry("rootbinder:toggle:1", &[1, 2], Phase::Applied)],
        };
        let second = JournalMirror {
            entries: vec![entry("rootbinder:toggle:1", &[9, 9], Phase::Applied)],
        };
        merge(&mut map, &first).unwrap();
        merge(&mut map, &second).unwrap();
        assert_eq!(map.get("rootbinder:toggle:1"), Some(&vec![1, 2]));
        let reverted = JournalMirror {
            entries: vec![entry("rootbinder:toggle:1", &[], Phase::Reverted)],
        };
        merge(&mut map, &reverted).unwrap();
        assert!(map.is_empty());
    }

    fn freezer_recipe() -> ProviderRowRecipe {
        ProviderRowRecipe {
            id: "freezer".to_owned(),
            uri: "content://com.example.provider/app_info".to_owned(),
            key_column: "pkg_name".to_owned(),
            columns: vec!["optimize_value".to_owned(), "background_value".to_owned()],
        }
    }

    #[test]
    fn an_oem_provider_row_target_is_kept_with_its_stock_values() {
        let mut map = BTreeMap::new();
        let mirror = JournalMirror {
            entries: vec![entry("oem:freezer:dev.nightjar.mast", b"0_2", Phase::Applied)],
        };
        let merged = merge(&mut map, &mirror).unwrap();
        assert!(merged.rejected.is_empty());
        assert_eq!(map.get("oem:freezer:dev.nightjar.mast"), Some(&b"0_2".to_vec()));
        // The first values stay, and a revert entry removes the target.
        let later = JournalMirror {
            entries: vec![entry("oem:freezer:dev.nightjar.mast", b"9_9", Phase::Applied)],
        };
        merge(&mut map, &later).unwrap();
        assert_eq!(map.get("oem:freezer:dev.nightjar.mast"), Some(&b"0_2".to_vec()));
        let reverted = JournalMirror {
            entries: vec![entry("oem:freezer:dev.nightjar.mast", &[], Phase::Reverted)],
        };
        merge(&mut map, &reverted).unwrap();
        assert!(map.is_empty());
    }

    #[test]
    fn row_values_accept_negative_integers_in_range() {
        assert_eq!(row_values(b"-1_2"), Some(vec![-1, 2]));
        assert_eq!(row_values(b"0_-2147483648"), Some(vec![0, -2_147_483_648]));
        assert_eq!(row_values(b"-5"), Some(vec![-5]));
        // A value that does not fit the length cap or the integer type is refused.
        assert_eq!(row_values(b"-99999999999999999999"), None);
        assert_eq!(row_values(b"1_-x"), None);
    }

    #[test]
    fn a_negative_stock_value_is_kept_in_the_journal_target() {
        let mut map = BTreeMap::new();
        let mirror = JournalMirror {
            entries: vec![entry("oem:freezer:dev.nightjar.mast", b"-1_2", Phase::Applied)],
        };
        let merged = merge(&mut map, &mirror).unwrap();
        assert!(merged.rejected.is_empty());
        assert_eq!(map.get("oem:freezer:dev.nightjar.mast"), Some(&b"-1_2".to_vec()));
    }

    #[test]
    fn bad_oem_provider_row_entries_are_skipped() {
        for bad in [
            entry("oem:Freezer:dev.nightjar.mast", b"1_2", Phase::Applied),
            entry("oem::dev.nightjar.mast", b"1_2", Phase::Applied),
            entry("oem:freezer:not a package", b"1_2", Phase::Applied),
            entry("oem:freezer", b"1_2", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"1_x", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"1__2", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"-", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"--1", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"1_-", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"+1_2", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"1-2", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", b"-9999999999999", Phase::Applied),
            entry("oem:freezer:dev.nightjar.mast", &[0xFF], Phase::Applied),
        ] {
            let mut map = BTreeMap::new();
            let merged = merge(&mut map, &JournalMirror { entries: vec![bad] }).unwrap();
            assert_eq!(merged.rejected.len(), 1);
            assert!(map.is_empty());
        }
        let mut absent = entry("oem:freezer:dev.nightjar.mast", b"", Phase::Applied);
        absent.prev_absent = true;
        let mut map = BTreeMap::new();
        let merged = merge(&mut map, &JournalMirror { entries: vec![absent] }).unwrap();
        assert_eq!(merged.rejected.len(), 1);
    }

    #[test]
    fn the_recipe_of_the_profile_makes_the_typed_update() {
        let package = PackageName::new("dev.nightjar.mast").unwrap();
        let update =
            provider_row_update(&[freezer_recipe()], "freezer", package.clone(), &[0, 2]).unwrap();
        let expected = ContentUpdate::new(
            ContentUri::new("content://com.example.provider/app_info").unwrap(),
            vec![
                (ContentColumn::new("optimize_value").unwrap(), 0),
                (ContentColumn::new("background_value").unwrap(), 2),
            ],
            ContentColumn::new("pkg_name").unwrap(),
            package.clone(),
        )
        .unwrap();
        assert_eq!(update, expected);
        // No recipe: a phone without this OEM data.
        assert_eq!(
            provider_row_update(&[], "freezer", package.clone(), &[0, 2]),
            Err("no_recipe")
        );
        assert_eq!(
            provider_row_update(&[freezer_recipe()], "other", package.clone(), &[0, 2]),
            Err("no_recipe")
        );
        // The saved values do not fit the columns.
        assert_eq!(
            provider_row_update(&[freezer_recipe()], "freezer", package.clone(), &[0]),
            Err("recipe_mismatch")
        );
        // A recipe with text that the command fields refuse.
        let mut bad = freezer_recipe();
        bad.uri = "file:///data".to_owned();
        assert_eq!(
            provider_row_update(&[bad], "freezer", package, &[0, 2]),
            Err("recipe_invalid")
        );
    }

    #[test]
    fn the_uninstall_revert_runs_one_content_update_and_skips_a_phone_without_a_recipe() {
        let mut map = BTreeMap::new();
        map.insert("oem:freezer:dev.nightjar.mast".to_owned(), b"0_2".to_vec());
        let mut system = SystemExecutor::new(RecordingPort::default());
        let results = run_reverts_with(&mut system, &map, false, &[freezer_recipe()]);
        assert_eq!(results.len(), 1);
        assert!(results[0].1.is_ok());
        let kinds: Vec<_> = system.port().commands.iter().map(|c| c.kind().name()).collect();
        assert_eq!(kinds, ["ContentUpdate"]);

        let mut system = SystemExecutor::new(RecordingPort::default());
        let results = run_reverts_with(&mut system, &map, false, &[]);
        assert_eq!(results[0].1, Err("no_recipe"));
        assert!(system.port().commands.is_empty());
    }

    #[test]
    fn a_bad_entry_is_skipped_and_the_good_entries_are_kept() {
        for bad in [
            entry("toggle:1", &[1], Phase::Applied),
            entry("rootbinder:Toggle", &[1], Phase::Applied),
            entry("rootbinder:a b", &[1], Phase::Applied),
            entry("rootbinder:toggle:1", &[], Phase::Applied),
            entry("rootbinder:toggle:1", &[0; 257], Phase::Applied),
        ] {
            let mut map = BTreeMap::new();
            let target = bad.target.clone();
            let mirror = JournalMirror {
                entries: vec![
                    entry("rootbinder:first", &[1], Phase::Applied),
                    bad,
                    entry("rootbinder:last", &[2], Phase::Applied),
                ],
            };
            let merged = merge(&mut map, &mirror).unwrap();
            assert_eq!(map.keys().collect::<Vec<_>>(), ["rootbinder:first", "rootbinder:last"]);
            assert_eq!(merged.rejected.len(), 1);
            assert_eq!(merged.rejected[0].0, loggable(&target));
        }
    }

    #[test]
    fn an_oem_target_without_a_known_family_is_skipped_and_named_in_the_reply() {
        let mut map = BTreeMap::new();
        let mirror = JournalMirror {
            entries: vec![
                entry("oplus_freezer:dev.nightjar.mast", b"1_2", Phase::Applied),
                entry("package:com.example.logger", &[], Phase::Applied),
            ],
        };
        let merged = merge(&mut map, &mirror).unwrap();
        assert_eq!(map.keys().collect::<Vec<_>>(), ["package:com.example.logger"]);
        assert_eq!(
            merged.rejected,
            vec![("oplus_freezer:dev.nightjar.mast".to_owned(), "target_invalid")]
        );
        assert_eq!(merged.reply(), "oplus_freezer:dev.nightjar.mast\n");
    }

    #[test]
    fn the_reply_is_empty_when_every_entry_is_kept_and_cut_when_many_are_skipped() {
        let mut map = BTreeMap::new();
        let ok = JournalMirror {
            entries: vec![entry("rootbinder:ok", &[1], Phase::Applied)],
        };
        assert_eq!(merge(&mut map, &ok).unwrap().reply(), "");
        let many = JournalMirror {
            entries: (0..40)
                .map(|n| entry(&format!("bad{n}"), &[1], Phase::Applied))
                .collect(),
        };
        let merged = merge(&mut map, &many).unwrap();
        assert_eq!(merged.rejected.len(), 40);
        assert_eq!(merged.reply().lines().count(), MAX_REJECTED_REPORTED);
    }

    #[test]
    fn a_target_with_control_characters_is_masked_in_the_reply() {
        assert_eq!(loggable("a\nb\u{7f}c"), "a?b?c");
    }

    #[test]
    fn the_longest_setting_value_survives_the_store() {
        let dir = std::env::temp_dir().join(format!("nj-framework-long-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let value = "v".repeat(256);
        let mut map = BTreeMap::new();
        let mirror = JournalMirror {
            entries: vec![entry_absent("setting:global:long.value", value.as_bytes(), false)],
        };
        merge(&mut map, &mirror).unwrap();
        save(&dir, &map).unwrap();
        let loaded = load(&dir);
        assert_eq!(loaded, map);
        assert_eq!(
            decode("setting:global:long.value", &loaded["setting:global:long.value"]),
            Some(Revert::Setting(
                SettingNamespace::Global,
                SettingKey::new("long.value").unwrap(),
                Some(SettingValue::new(&value).unwrap()),
            ))
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_store_round_trips() {
        let dir = std::env::temp_dir().join(format!("nj-framework-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let mut map = BTreeMap::new();
        map.insert("rootbinder:nettype:3:0".to_owned(), vec![0x08, 0xAB]);
        save(&dir, &map).unwrap();
        assert_eq!(load(&dir), map);
        let _ = fs::remove_dir_all(&dir);
    }

    fn entry_absent(target: &str, prev: &[u8], prev_absent: bool) -> Entry {
        Entry {
            prev_absent,
            ..entry(target, prev, Phase::Applied)
        }
    }

    #[test]
    fn package_and_setting_entries_are_kept_and_decoded() {
        let mut map = BTreeMap::new();
        let mirror = JournalMirror {
            entries: vec![
                entry_absent("package:com.example.logger", &[], false),
                entry_absent("setting:global:assisted_gps_enabled", b"1", false),
                entry_absent("setting:secure:upload.flag", &[], true),
            ],
        };
        merge(&mut map, &mirror).unwrap();
        assert_eq!(map.get("package:com.example.logger"), Some(&vec![PACKAGE_MARK]));
        assert_eq!(
            decode("setting:global:assisted_gps_enabled", &map["setting:global:assisted_gps_enabled"]),
            Some(Revert::Setting(
                SettingNamespace::Global,
                SettingKey::new("assisted_gps_enabled").unwrap(),
                Some(SettingValue::new("1").unwrap()),
            ))
        );
        assert_eq!(
            decode("setting:secure:upload.flag", &map["setting:secure:upload.flag"]),
            Some(Revert::Setting(
                SettingNamespace::Secure,
                SettingKey::new("upload.flag").unwrap(),
                None,
            ))
        );
        // A later change of the same setting keeps the stock value.
        let later = JournalMirror {
            entries: vec![entry_absent("setting:global:assisted_gps_enabled", b"0", false)],
        };
        merge(&mut map, &later).unwrap();
        assert_eq!(map["setting:global:assisted_gps_enabled"], b"\x011".to_vec());
        let reverted = JournalMirror {
            entries: vec![entry("package:com.example.logger", &[], Phase::Reverted)],
        };
        merge(&mut map, &reverted).unwrap();
        assert!(!map.contains_key("package:com.example.logger"));
    }

    #[test]
    fn bad_package_and_setting_entries_are_refused() {
        for bad in [
            entry_absent("package:not a package", &[], false),
            entry_absent("package:android", &[], false),
            entry_absent("setting:vendor:key", b"1", false),
            entry_absent("setting:global:", b"1", false),
            entry_absent("setting:global:a;b", b"1", false),
            entry_absent("setting:global:key", b"line\nbreak", false),
            entry_absent("setting:global:key", &[0xFF], false),
        ] {
            let mut map = BTreeMap::new();
            let mirror = JournalMirror { entries: vec![bad] };
            let merged = merge(&mut map, &mirror).unwrap();
            assert_eq!(merged.rejected.len(), 1);
            assert!(map.is_empty());
        }
    }

    #[test]
    fn every_kind_round_trips_through_the_store() {
        let dir = std::env::temp_dir().join(format!("nj-framework-kinds-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let mut map = BTreeMap::new();
        map.insert("rootbinder:nettype:3:0".to_owned(), vec![0x08, 0xAB]);
        map.insert("package:com.example.logger".to_owned(), vec![PACKAGE_MARK]);
        map.insert("setting:global:assisted_gps_enabled".to_owned(), b"\x011".to_vec());
        map.insert("setting:system:gone".to_owned(), vec![SETTING_DELETE]);
        save(&dir, &map).unwrap();
        assert_eq!(load(&dir), map);
        let _ = fs::remove_dir_all(&dir);
    }

    #[derive(Default)]
    struct RecordingPort {
        commands: Vec<nj_exec::FixedCommand>,
        resets: usize,
        reset_fails: bool,
    }

    impl SystemPort for RecordingPort {
        fn read_network_types(
            &mut self,
            _: nj_exec::SimSlot,
        ) -> Result<nj_exec::NetworkTypeBitmask, nj_writer::system::PortFailure> {
            Err(nj_writer::system::PortFailure("not used"))
        }

        fn run_mutating(
            &mut self,
            command: &nj_exec::FixedCommand,
        ) -> Result<(), nj_writer::system::PortFailure> {
            self.commands.push(command.clone());
            Ok(())
        }

        fn reset_hook_kill_switches(&mut self) -> Result<usize, nj_writer::system::PortFailure> {
            self.resets = self.resets.saturating_add(1);
            if self.reset_fails {
                Err(nj_writer::system::PortFailure("fake failure"))
            } else {
                Ok(2)
            }
        }
    }

    #[test]
    fn the_clean_up_resets_the_hook_prefix_and_clears_the_named_properties() {
        let mut system = SystemExecutor::new(RecordingPort::default());
        assert!(clear_kill_switches(&mut system));
        assert_eq!(system.port().resets, 1);
        assert_eq!(system.port().commands.len(), KILL_SWITCH_PROPS.len());

        let failing = RecordingPort {
            reset_fails: true,
            ..RecordingPort::default()
        };
        let mut system = SystemExecutor::new(failing);
        assert!(!clear_kill_switches(&mut system), "a failed reset is reported");
        assert_eq!(
            system.port().commands.len(),
            KILL_SWITCH_PROPS.len(),
            "the named properties are still cleared"
        );
    }

    #[test]
    fn package_and_setting_reverts_run_without_the_package_copy() {
        let mut map = BTreeMap::new();
        map.insert("rootbinder:nettype:3:0".to_owned(), vec![0x08, 0xAB]);
        map.insert("package:com.example.logger".to_owned(), vec![PACKAGE_MARK]);
        map.insert("setting:global:assisted_gps_enabled".to_owned(), b"\x011".to_vec());
        let mut system = SystemExecutor::new(RecordingPort::default());
        // No copy: the root binder revert fails, the other two still run.
        assert!(!run_reverts(&mut system, &map, false));
        let kinds: Vec<_> = system.port().commands.iter().map(|c| c.kind().name()).collect();
        assert_eq!(kinds, ["PackageEnable", "SettingPut"]);
        let mut system = SystemExecutor::new(RecordingPort::default());
        assert!(run_reverts(&mut system, &map, true));
        assert_eq!(system.port().commands.len(), 3);
    }

    #[test]
    fn hex_reads_only_lower_case_whole_bytes() {
        assert_eq!(from_hex("08ab"), Some(vec![0x08, 0xAB]));
        assert_eq!(from_hex("08AB"), None);
        assert_eq!(from_hex("08a"), None);
        assert_eq!(from_hex(""), None);
    }

    fn sim_key(n: u8) -> String {
        format!("{n:02x}").repeat(16)
    }

    fn meta(sim: &str, build: &str) -> Meta {
        Meta {
            sim_key: sim.to_owned(),
            build: build.to_owned(),
        }
    }

    #[test]
    fn a_setting_without_meta_is_put_back_as_before() {
        assert_eq!(pre_check(None, &SimNow::Absent, Some("b2")), PreCheck::Run);
    }

    #[test]
    fn a_setting_of_a_sim_that_is_not_in_the_phone_is_skipped() {
        let m = meta(&sim_key(1), "");
        assert_eq!(
            pre_check(Some(&m), &SimNow::Absent, None),
            PreCheck::Skip("sim_not_present")
        );
        assert_eq!(
            pre_check(Some(&m), &SimNow::Key(sim_key(2)), None),
            PreCheck::Skip("other_sim")
        );
        assert_eq!(
            pre_check(Some(&m), &SimNow::Key(sim_key(1)), None),
            PreCheck::Run
        );
        // A SIM that cannot be told is not a reason to skip.
        assert_eq!(pre_check(Some(&m), &SimNow::Unknown, None), PreCheck::Run);
    }

    #[test]
    fn a_setting_for_no_sim_ignores_the_sim() {
        let m = meta("", "");
        assert_eq!(pre_check(Some(&m), &SimNow::Absent, None), PreCheck::Run);
    }

    #[test]
    fn a_firmware_change_is_left_closed_and_reported() {
        let m = meta("", "build-a");
        assert_eq!(
            pre_check(Some(&m), &SimNow::Unknown, Some("build-b")),
            PreCheck::FirmwareChanged
        );
        assert_eq!(
            pre_check(Some(&m), &SimNow::Unknown, Some("build-a")),
            PreCheck::Run
        );
        // The build now is unknown: not a reason to leave the value.
        assert_eq!(pre_check(Some(&m), &SimNow::Unknown, None), PreCheck::Run);
    }

    fn meta_entry(target: &str, key: &str, build: &str) -> Entry {
        Entry {
            sim_key: key.to_owned(),
            build: build.to_owned(),
            ..entry(target, &[1], Phase::Applied)
        }
    }

    #[test]
    fn a_slot_target_takes_the_sim_key_that_the_bridge_learned() {
        let learned = sim_key(7);
        let mirror = JournalMirror {
            entries: vec![
                meta_entry("rootbinder:nettype:3:1", "", ""),
                meta_entry("rootbinder:toggle:2:all", "", ""),
                meta_entry("rootbinder:gpslock:0", &sim_key(9), "fw1"),
            ],
        };
        let mut map = BTreeMap::new();
        let mut meta_map = BTreeMap::new();
        merge(&mut map, &mirror).unwrap();
        merge_meta(&mut meta_map, &BTreeMap::new(), &mirror, &|slot| {
            (slot == 1).then(|| learned.clone())
        });
        assert_eq!(meta_map["rootbinder:nettype:3:1"].sim_key, sim_key(7));
        // A target for all slots is not tied to a SIM.
        assert_eq!(meta_map["rootbinder:toggle:2:all"].sim_key, "");
        // A key that the app sent wins, and the build is kept.
        assert_eq!(meta_map["rootbinder:gpslock:0"].sim_key, sim_key(9));
        assert_eq!(meta_map["rootbinder:gpslock:0"].build, "fw1");
    }

    #[test]
    fn the_first_meta_of_a_setting_is_kept_and_a_revert_removes_it() {
        let first = JournalMirror {
            entries: vec![meta_entry("rootbinder:toggle:1", "", "fw1")],
        };
        let later = JournalMirror {
            entries: vec![meta_entry("rootbinder:toggle:1", "", "fw2")],
        };
        let mut map = BTreeMap::new();
        let mut meta_map = BTreeMap::new();
        for mirror in [&first, &later] {
            let before = map.clone();
            merge(&mut map, mirror).unwrap();
            merge_meta(&mut meta_map, &before, mirror, &|_| None);
        }
        assert_eq!(meta_map["rootbinder:toggle:1"].build, "fw1");
        let reverted = JournalMirror {
            entries: vec![entry("rootbinder:toggle:1", &[], Phase::Reverted)],
        };
        merge_meta(&mut meta_map, &map, &reverted, &|_| None);
        assert!(meta_map.is_empty());
    }

    #[test]
    fn the_meta_file_round_trips_and_a_bad_line_is_skipped() {
        let dir = std::env::temp_dir().join(format!("nj-framework-meta-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let mut map = BTreeMap::new();
        map.insert(
            "rootbinder:nettype:0:1".to_owned(),
            meta(&sim_key(4), "MPSS.HI.4.0"),
        );
        map.insert("setting:global:airplane_mode_on".to_owned(), meta("", ""));
        save_meta(&dir, &map).unwrap();
        assert_eq!(load_meta(&dir), map);
        let path = dir.join(META_STORE);
        let mut text = fs::read_to_string(&path).unwrap();
        text.push_str("garbage\nrootbinder:x zz -\npackage:com.example.x xx -\n");
        fs::write(&path, text).unwrap();
        assert_eq!(load_meta(&dir), map);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_missing_or_foreign_meta_file_is_empty() {
        let dir = std::env::temp_dir().join(format!("nj-framework-nometa-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        assert!(load_meta(&dir).is_empty());
        fs::create_dir_all(dir.join("journal")).unwrap();
        fs::write(dir.join(META_STORE), "unknown header\nrootbinder:a - -\n").unwrap();
        assert!(load_meta(&dir).is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_slot_is_read_from_the_end_of_a_root_binder_target() {
        assert_eq!(slot_of_target("rootbinder:nettype:3:1"), Some(1));
        assert_eq!(slot_of_target("rootbinder:gpslock:0"), Some(0));
        assert_eq!(slot_of_target("rootbinder:toggle:2:all"), None);
        assert_eq!(slot_of_target("package:com.example.app"), None);
        assert_eq!(slot_of_target("setting:global:x1"), None);
    }

    #[test]
    fn a_run_is_complete_only_when_nothing_is_skipped_or_failed() {
        let done = |result| FrameworkRun {
            items: vec![("rootbinder:a".to_owned(), vec![1], result)],
            props_cleared: true,
        };
        assert!(FrameworkRun::none().complete());
        assert!(done(FrameworkResult::PutBack).complete());
        assert!(done(FrameworkResult::FirmwareChanged).complete());
        assert!(!done(FrameworkResult::Skipped("sim_not_present")).complete());
        assert!(!done(FrameworkResult::Failed("x")).complete());
        let mut open_props = FrameworkRun::none();
        open_props.props_cleared = false;
        assert!(!open_props.complete());
    }
}
