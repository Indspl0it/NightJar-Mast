//! GNSS configuration overlays: the files that the boot module binds over the phone's GNSS
//! configuration at the next boot.
//!
//! The app asks for an overlay with a `ModuleRequest` of the overlay endpoint. Its name selects
//! the file, and its values are the edits (for example a blank `SUPL_HOST` and `SUPL_MODE=0`).
//! An empty value map clears the overlay. The bridge never changes a phone file: it writes the
//! overlay files in its state folder, and the boot module binds them at the post-fs-data stage.
//! So every change takes effect after the next reboot.
//!
//! The files in `<state>/overlay/` (the boot module reads the same layout):
//!
//! * `<file>`: the overlay content, for example `gps.conf`.
//! * `<file>.target`: line 1 is the absolute path of the phone file that the overlay covers,
//!   line 2 is the SELinux label for the overlay file (empty when the profile gives none).
//! * `<file>.stock`: the phone file as it was when it was not covered, the base of the overlay.
//! * `<file>.enabled`: the flag of this overlay.
//! * `enabled`: the flag of all overlays. Restore removes it and every `*.enabled` flag.
//!
//! The target comes from the device profile: the caller gives the profile's GNSS file entries,
//! and the first file of the overlay's role that exists on the phone is the target.
//!
//! A set:
//!
//! 1. The gate ([`check`]): the overlay endpoint, a known name, at most [`MAX_EDITS`] edits,
//!    each key on [`EDIT_KEYS`], each value one line of plain characters, a journal transaction,
//!    and a target from the profile.
//! 2. The stock file: read from the target when the target is not covered now, and saved as
//!    `<file>.stock`. When the target is covered (an overlay from an earlier boot), the saved
//!    stock file is the base. When the mount state is not known, nothing runs.
//! 3. The new content: the stock file with each edited key set to its new value. A key that the
//!    stock file does not have is added at the end.
//! 4. A `pending` mutation log line with the prior state (the overlay content when the overlay
//!    is on, else absent). When the line cannot be written, the change still runs and the answer
//!    says that the old value is not saved.
//! 5. The content, the target file and the two flags, each written through a synced temporary
//!    file. Then a read-back: equal gives `verified`. Otherwise the change is reported as failed
//!    and nothing is written back; the line stays `pending` for restore-all.
//!
//! A clear removes `<file>.enabled`, and `enabled` when no other overlay flag is left. It puts
//! back the stock state. The overlay files stay, so a later set can use the saved stock file.

use std::collections::BTreeMap;
use std::io::{Read as _, Write as _};
use std::path::{Path, PathBuf};

use nj_proto::v1::module_request::Endpoint;
use nj_proto::v1::{ExtStatus, ModuleRequest, ModuleResult};

use crate::efs2::{ExecEnv, RevertOutcome, close_entry, open_entry};
use crate::gate::MutationKind;
use crate::log::MutationLog;
use crate::log::entry::{Entry, EntryState, MAX_VALUE_BYTES, Value};

/// The overlay folder, relative to the bridge state folder.
pub const OVERLAY_DIR: &str = "overlay";

/// The flag of all overlays, inside [`OVERLAY_DIR`].
pub const MASTER_FLAG: &str = "enabled";

/// The suffix of the flag of one overlay.
pub const FLAG_SUFFIX: &str = ".enabled";

/// The suffix of the target file of one overlay.
pub const TARGET_SUFFIX: &str = ".target";

/// The suffix of the saved stock file of one overlay.
pub const STOCK_SUFFIX: &str = ".stock";

/// The prefix of an overlay target in the mutation log; the overlay file name follows.
pub const TARGET_PREFIX: &str = "overlay:";

/// The largest stock file and overlay, in bytes: the largest value of a mutation log entry.
pub const MAX_OVERLAY_BYTES: usize = MAX_VALUE_BYTES;

/// The most edits in one request.
pub const MAX_EDITS: usize = 16;

/// The longest edit value, in bytes.
pub const MAX_EDIT_VALUE_LEN: usize = 255;

/// The longest target path, in bytes.
pub const MAX_TARGET_PATH_LEN: usize = 256;

/// The keys that a request may set: the SUPL server and mode, the XTRA servers and the NTP
/// server of the AOSP and chipset GNSS configuration. Every other key is refused.
pub const EDIT_KEYS: &[&str] = &[
    "SUPL_HOST",
    "SUPL_PORT",
    "SUPL_MODE",
    "SUPL_VER",
    "XTRA_SERVER_1",
    "XTRA_SERVER_2",
    "XTRA_SERVER_3",
    "NTP_SERVER",
];

/// The role of a GNSS configuration file in the device profile.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ConfRole {
    /// The `gps.conf` that the chipset location service reads.
    HalGps,
    /// The `izat.conf` that the chipset location service reads.
    HalIzat,
    /// The Android GNSS debug file, read after the carrier values.
    Framework,
}

/// One GNSS file entry of the device profile.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ConfFile {
    /// The absolute path on the phone.
    pub path: String,
    /// The role.
    pub role: ConfRole,
    /// The SELinux label for the overlay file, `u:object_r:<type>:s0`, or `None`.
    pub selinux_label: Option<String>,
}

/// An overlay the bridge can write.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OverlayName {
    /// `gps.conf`, request name `gps_conf`.
    GpsConf,
    /// `izat.conf`, request name `izat_conf`.
    IzatConf,
    /// `gps_debug.conf`, request name `gps_debug_conf`.
    GpsDebugConf,
}

impl OverlayName {
    /// The overlay of a request name, or `None` for any other name.
    pub fn from_request(name: &str) -> Option<Self> {
        match name {
            "gps_conf" => Some(Self::GpsConf),
            "izat_conf" => Some(Self::IzatConf),
            "gps_debug_conf" => Some(Self::GpsDebugConf),
            _ => None,
        }
    }

    /// The overlay file name, which is also the name of the phone file it covers.
    pub const fn file_name(self) -> &'static str {
        match self {
            Self::GpsConf => "gps.conf",
            Self::IzatConf => "izat.conf",
            Self::GpsDebugConf => "gps_debug.conf",
        }
    }

    /// The profile role of the files this overlay covers.
    pub const fn role(self) -> ConfRole {
        match self {
            Self::GpsConf => ConfRole::HalGps,
            Self::IzatConf => ConfRole::HalIzat,
            Self::GpsDebugConf => ConfRole::Framework,
        }
    }

    /// The mutation log target.
    pub fn log_target(self) -> String {
        format!("{TARGET_PREFIX}{}", self.file_name())
    }

    fn from_log_target(target: &str) -> Option<Self> {
        let file = target.strip_prefix(TARGET_PREFIX)?;
        [Self::GpsConf, Self::IzatConf, Self::GpsDebugConf]
            .into_iter()
            .find(|name| name.file_name() == file)
    }
}

/// Why a port read failed. A fixed text without file data.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StockFailure {
    /// The file is larger than the limit.
    TooLarge,
    /// The file cannot be read.
    Unreadable,
}

/// What the writer needs from the phone outside its state folder. It only reads.
pub trait OverlayPort {
    /// True when `path` is a regular file (not a link and not a folder).
    fn is_file(&mut self, path: &str) -> bool;

    /// The bytes of `path`, at most `max` bytes.
    ///
    /// # Errors
    /// [`StockFailure::TooLarge`] when the file is longer than `max`, else
    /// [`StockFailure::Unreadable`] when it cannot be read.
    fn read(&mut self, path: &str, max: usize) -> Result<Vec<u8>, StockFailure>;

    /// True when something is mounted on `path` now, `None` when the mount table cannot be read.
    fn is_mounted(&mut self, path: &str) -> Option<bool>;
}

/// The real port: the file system and `/proc/self/mountinfo`.
#[derive(Clone, Copy, Debug, Default)]
pub struct DevicePort;

/// The mount table of the bridge process.
const MOUNTINFO: &str = "/proc/self/mountinfo";

/// The largest mount table that is read, in bytes.
const MAX_MOUNTINFO_BYTES: usize = 4 * 1024 * 1024;

impl OverlayPort for DevicePort {
    fn is_file(&mut self, path: &str) -> bool {
        std::fs::symlink_metadata(path).is_ok_and(|meta| meta.file_type().is_file())
    }

    fn read(&mut self, path: &str, max: usize) -> Result<Vec<u8>, StockFailure> {
        read_capped(Path::new(path), max).and_then(|bytes| bytes.ok_or(StockFailure::Unreadable))
    }

    fn is_mounted(&mut self, path: &str) -> Option<bool> {
        let bytes = read_capped(Path::new(MOUNTINFO), MAX_MOUNTINFO_BYTES)
            .ok()
            .flatten()?;
        let text = std::str::from_utf8(&bytes).ok()?;
        Some(mountinfo_has(text, path))
    }
}

/// True when a line of the mount table text has `path` as its mount point (the fifth field,
/// with the octal escapes of the kernel decoded).
pub fn mountinfo_has(text: &str, path: &str) -> bool {
    text.lines()
        .filter_map(|line| line.split(' ').nth(4))
        .any(|point| unescape_mount(point).as_deref() == Some(path))
}

/// Decodes the `\ooo` escapes of a mount table field. `None` for a broken escape.
fn unescape_mount(field: &str) -> Option<String> {
    let bytes = field.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut iter = bytes.iter().copied();
    while let Some(byte) = iter.next() {
        if byte != b'\\' {
            out.push(byte);
            continue;
        }
        let mut code: u8 = 0;
        for _ in 0..3 {
            let digit = iter.next()?;
            if !(b'0'..=b'7').contains(&digit) {
                return None;
            }
            code = code.checked_mul(8)?.checked_add(digit.checked_sub(b'0')?)?;
        }
        out.push(code);
    }
    String::from_utf8(out).ok()
}

/// Everything the gate needs besides the request.
pub struct OverlayContext<'a> {
    /// The GNSS file entries of the active device profile, in profile order.
    pub files: &'a [ConfFile],
    /// True when the boot module is installed. Without it nothing binds an overlay.
    pub module_present: bool,
}

/// A refused or failed request. The code is the `ModuleResult` error code.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct OverlayError {
    /// The result status.
    pub status: ExtStatus,
    /// A short machine-readable code.
    pub code: &'static str,
}

impl OverlayError {
    const fn new(status: ExtStatus, code: &'static str) -> Self {
        Self { status, code }
    }

    const fn refused(code: &'static str) -> Self {
        Self::new(ExtStatus::Refused, code)
    }

    const fn error(code: &'static str) -> Self {
        Self::new(ExtStatus::Error, code)
    }
}

/// What a request asks for, after the gate.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Planned {
    /// Write the overlay with these edits over this target.
    Set {
        /// The overlay.
        name: OverlayName,
        /// The phone file to cover.
        target: ConfFile,
        /// The edits, key to value.
        edits: BTreeMap<String, String>,
    },
    /// Remove the flag of the overlay.
    Clear {
        /// The overlay.
        name: OverlayName,
    },
}

/// Decides one request. It reads no file of the state folder and writes nothing.
///
/// # Errors
/// An [`OverlayError`] with the first check that failed, in the order of the module comment.
pub fn check(
    request: &ModuleRequest,
    ctx: &OverlayContext<'_>,
    port: &mut dyn OverlayPort,
) -> Result<Planned, OverlayError> {
    if !matches!(Endpoint::try_from(request.endpoint), Ok(Endpoint::Overlay)) {
        return Err(OverlayError::refused("not_overlay"));
    }
    if !ctx.module_present {
        return Err(OverlayError::new(ExtStatus::Unsupported, "no_module"));
    }
    let name =
        OverlayName::from_request(&request.name).ok_or(OverlayError::refused("unknown_overlay"))?;
    if request.values.is_empty() {
        // A clear puts back the stock state.
        if request.txn_id == 0 {
            return Err(OverlayError::refused("no_txn"));
        }
        return Ok(Planned::Clear { name });
    }
    if request.values.len() > MAX_EDITS {
        return Err(OverlayError::refused("too_many_values"));
    }
    for (key, value) in &request.values {
        if !EDIT_KEYS.contains(&key.as_str()) {
            return Err(OverlayError::refused("key_not_allowed"));
        }
        if !valid_value(value) {
            return Err(OverlayError::refused("bad_value"));
        }
    }
    if request.txn_id == 0 {
        return Err(OverlayError::refused("no_txn"));
    }
    let target = resolve_target(name, ctx.files, port)?;
    Ok(Planned::Set {
        name,
        target,
        edits: request.values.clone(),
    })
}

/// An edit value: at most [`MAX_EDIT_VALUE_LEN`] bytes of printable ASCII, without `=` and `#`.
/// Empty is allowed: it blanks the key.
fn valid_value(value: &str) -> bool {
    value.len() <= MAX_EDIT_VALUE_LEN
        && value
            .bytes()
            .all(|b| (b' '..=b'~').contains(&b) && b != b'=' && b != b'#')
}

/// The first profile file of the overlay's role that exists on the phone.
fn resolve_target(
    name: OverlayName,
    files: &[ConfFile],
    port: &mut dyn OverlayPort,
) -> Result<ConfFile, OverlayError> {
    let mut saw_bad = false;
    for file in files.iter().filter(|f| f.role == name.role()) {
        if !valid_target(name, file) {
            saw_bad = true;
            continue;
        }
        if port.is_file(&file.path) {
            return Ok(file.clone());
        }
    }
    Err(if saw_bad {
        OverlayError::refused("bad_target")
    } else {
        OverlayError::new(ExtStatus::NotFound, "target_not_found")
    })
}

/// A target path is absolute, made of plain characters, has no `..` or empty part, and ends in
/// the overlay file name. A label has the form `u:object_r:<type>:s0`.
pub fn valid_target(name: OverlayName, file: &ConfFile) -> bool {
    let path = file.path.as_str();
    let path_ok = path.len() <= MAX_TARGET_PATH_LEN
        && path.starts_with('/')
        && path
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'/' | b'.' | b'_' | b'-'))
        && path
            .split('/')
            .skip(1)
            .all(|part| !part.is_empty() && part != "." && part != "..")
        && path.rsplit('/').next() == Some(name.file_name());
    path_ok && file.selinux_label.as_deref().is_none_or(valid_label)
}

fn valid_label(label: &str) -> bool {
    let Some(kind) = label
        .strip_prefix("u:object_r:")
        .and_then(|rest| rest.strip_suffix(":s0"))
    else {
        return false;
    };
    (1..=64).contains(&kind.len())
        && kind
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
}

/// Builds the overlay from the stock file and the edits. Each line `KEY=VALUE` (spaces or tabs
/// around the key allowed) whose key is edited becomes `KEY=<new value>`; every other line is
/// copied byte for byte, also its carriage return. An edited key that the stock file does not
/// have is added at the end, in key order. The last line always ends with a line feed, so an added
/// key starts on its own line.
///
/// The builder works on bytes, not on UTF-8 text: OEM configuration files often hold Latin-1 or
/// Windows-1252 bytes in their comments (for example 0x92, a right single quote). Keys are matched
/// as ASCII. A file is text ([`is_text`]) unless it holds a NUL byte or an ASCII control byte
/// other than tab, line feed, vertical tab, form feed and carriage return.
///
/// # Errors
/// `not_text` when the stock file is binary by that rule, `too_large` when the overlay is larger
/// than [`MAX_OVERLAY_BYTES`].
pub fn build_overlay(
    stock: &[u8],
    edits: &BTreeMap<String, String>,
) -> Result<Vec<u8>, &'static str> {
    if !is_text(stock) {
        return Err("not_text");
    }
    let mut out: Vec<u8> = Vec::with_capacity(stock.len().saturating_add(256));
    let mut seen: Vec<&str> = Vec::new();
    for line in stock_lines(stock) {
        match line_key(line).filter(|key| edits.contains_key(*key)) {
            Some(key) => {
                if !seen.contains(&key) {
                    seen.push(key);
                }
                out.extend_from_slice(key.as_bytes());
                out.push(b'=');
                out.extend_from_slice(edits.get(key).map_or("", String::as_str).as_bytes());
                if line.last() == Some(&b'\r') {
                    out.push(b'\r');
                }
            }
            None => out.extend_from_slice(line),
        }
        out.push(b'\n');
        // Stop early: a stock file near the cap never grows a second large buffer.
        if out.len() > MAX_OVERLAY_BYTES {
            return Err("too_large");
        }
    }
    for (key, value) in edits {
        if !seen.contains(&key.as_str()) {
            out.extend_from_slice(key.as_bytes());
            out.push(b'=');
            out.extend_from_slice(value.as_bytes());
            out.push(b'\n');
        }
    }
    if out.len() > MAX_OVERLAY_BYTES {
        return Err("too_large");
    }
    Ok(out)
}

/// True when `bytes` is a text file for the overlay: no NUL byte and no ASCII control byte other
/// than tab, line feed, vertical tab, form feed and carriage return. Bytes 0x80 to 0xFF (UTF-8,
/// Latin-1, Windows-1252) are text.
pub fn is_text(bytes: &[u8]) -> bool {
    bytes
        .iter()
        .all(|&b| !b.is_ascii_control() || matches!(b, b'\t' | b'\n' | 0x0B | 0x0C | b'\r'))
}

/// The lines of a stock file without their line feeds. A last line feed ends the last line and
/// gives no empty line after it; an empty file has no line.
fn stock_lines(stock: &[u8]) -> impl Iterator<Item = &[u8]> {
    let body = stock.strip_suffix(b"\n").unwrap_or(stock);
    body.split(|&b| b == b'\n')
        .filter(move |_| !stock.is_empty())
}

/// The key of a `KEY=VALUE` line, or `None` for a comment, a blank line or another line. The key
/// is ASCII letters, digits and `_`; the rest of the line can hold any byte.
fn line_key(line: &[u8]) -> Option<&str> {
    let start = line.iter().position(|&b| b != b' ' && b != b'\t')?;
    let trimmed = line.get(start..)?;
    if trimmed.first() == Some(&b'#') {
        return None;
    }
    let eq = trimmed.iter().position(|&b| b == b'=')?;
    let key = trimmed.get(..eq)?;
    let end = key
        .iter()
        .rposition(|&b| b != b' ' && b != b'\t')
        .map_or(0, |last| last.saturating_add(1));
    let key = key.get(..end)?;
    if key.is_empty() || !key.iter().all(|&b| b.is_ascii_alphanumeric() || b == b'_') {
        return None;
    }
    std::str::from_utf8(key).ok()
}

/// The value of a `KEY=VALUE` line: the bytes after the first `=`, without a last carriage
/// return, as text (bytes that are not UTF-8 show as the replacement character).
fn line_value(line: &[u8]) -> Option<String> {
    let eq = line.iter().position(|&b| b == b'=')?;
    let value = line.get(eq.saturating_add(1)..)?;
    let value = value.strip_suffix(b"\r").unwrap_or(value);
    Some(String::from_utf8_lossy(value).into_owned())
}

/// The overlay state as the files show it now.
#[derive(Clone, Debug, PartialEq, Eq)]
struct Current {
    /// The content when the overlay is on, else absent.
    value: Value,
}

/// Why the state folder could not be read or changed. A fixed text without file data.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct StateFailure(&'static str);

impl StateFailure {
    /// Logs the failure. The change still runs, and the answer says that the old state was not
    /// saved.
    fn log_unreadable(self) {
        log::warn!(
            "overlay state cannot be read, the change runs anyway: {}",
            self.0
        );
    }
}

/// Writes, clears and reverts the overlays in one bridge state folder.
pub struct OverlayWriter<P: OverlayPort> {
    port: P,
    dir: PathBuf,
}

impl OverlayWriter<DevicePort> {
    /// A writer over the real phone files.
    pub fn for_device(state_dir: &Path) -> Self {
        Self::new(DevicePort, state_dir)
    }
}

impl<P: OverlayPort> OverlayWriter<P> {
    /// A writer over any port, for tests with a fake phone.
    pub fn new(port: P, state_dir: &Path) -> Self {
        Self {
            port,
            dir: state_dir.join(OVERLAY_DIR),
        }
    }

    /// The port, for tests.
    pub fn port(&self) -> &P {
        &self.port
    }

    /// Runs one request: the gate, then the set or clear sequence of the module comment.
    pub fn execute(
        &mut self,
        request: &ModuleRequest,
        ctx: &OverlayContext<'_>,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> ModuleResult {
        let planned = match check(request, ctx, &mut self.port) {
            Ok(planned) => planned,
            Err(err) => {
                log::warn!("overlay request refused: {}", err.code);
                return answer(request, ctx.module_present, Err(err));
            }
        };
        let outcome = match planned {
            Planned::Set {
                name,
                target,
                edits,
            } => self.set(request.txn_id, name, &target, &edits, log, env),
            Planned::Clear { name } => self.clear(request.txn_id, name, log, env),
        };
        answer(request, ctx.module_present, outcome)
    }

    fn set(
        &mut self,
        txn: u64,
        name: OverlayName,
        target: &ConfFile,
        edits: &BTreeMap<String, String>,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> Result<BTreeMap<String, String>, OverlayError> {
        let stock = self.stock(name, target)?;
        let content = build_overlay(&stock, edits).map_err(|code| match code {
            "too_large" => OverlayError::new(ExtStatus::TooLarge, code),
            _ => OverlayError::refused(code),
        })?;
        // A state that cannot be read gives no old value: the change runs and is reported as
        // not saved.
        let prior = match self.current(name) {
            Ok(current) => Some(current),
            Err(failure) => {
                failure.log_unreadable();
                None
            }
        };
        let new = Value::Bytes(content.clone());
        let target_text = target_file_text(target);
        if let Some(prior) = &prior
            && prior.value == new
            && self.target_matches(name, &target_text)
        {
            return Ok(readback_map(&content, edits, true));
        }
        let mut entry = prior.as_ref().map(|prior| Entry {
            txn,
            ts: env.now_ns(),
            kind: MutationKind::Overlay,
            target: name.log_target(),
            prev: prior.value.clone(),
            new: new.clone(),
            state: EntryState::Pending,
        });
        let saved = entry
            .as_ref()
            .is_some_and(|entry| append_or_warn(log, entry, "written"));
        let written = self.write_on(name, &content, Some(&target_text));
        if written.is_ok() && self.current(name).map(|c| c.value) == Ok(new) {
            if saved && let Some(entry) = entry.as_mut() {
                close_entry(log, entry, EntryState::Verified, env);
            }
            return Ok(unsaved_unless(readback_map(&content, edits, true), saved));
        }
        log::warn!("overlay write not verified; the change is reported as failed");
        Err(OverlayError::error("write_failed"))
    }

    fn clear(
        &mut self,
        txn: u64,
        name: OverlayName,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> Result<BTreeMap<String, String>, OverlayError> {
        let prior = match self.current(name) {
            Ok(current) => Some(current),
            Err(failure) => {
                failure.log_unreadable();
                None
            }
        };
        if prior
            .as_ref()
            .is_some_and(|prior| prior.value == Value::Absent)
        {
            return Ok(off_map());
        }
        let mut entry = prior.as_ref().map(|prior| Entry {
            txn,
            ts: env.now_ns(),
            kind: MutationKind::Overlay,
            target: name.log_target(),
            prev: prior.value.clone(),
            new: Value::Absent,
            state: EntryState::Pending,
        });
        let saved = entry
            .as_ref()
            .is_some_and(|entry| append_or_warn(log, entry, "cleared"));
        if self.apply(name, &Value::Absent).is_ok()
            && self.current(name).map(|c| c.value) == Ok(Value::Absent)
        {
            if saved && let Some(entry) = entry.as_mut() {
                close_entry(log, entry, EntryState::Verified, env);
            }
            return Ok(unsaved_unless(off_map(), saved));
        }
        Err(OverlayError::error("write_failed"))
    }

    /// Puts back the prior state of the open mutation log entry of `txn` and `target`: the stock
    /// state or an earlier overlay.
    pub fn revert(
        &mut self,
        txn: u64,
        target: &str,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> RevertOutcome {
        let Some(name) = OverlayName::from_log_target(target) else {
            return RevertOutcome::Refused("not an overlay target");
        };
        let mut entry = match open_entry(log, txn, target, MutationKind::Overlay) {
            Ok(entry) => entry,
            Err(outcome) => return outcome,
        };
        let prior = Current {
            value: entry.prev.clone(),
        };
        if self.current(name).as_ref() == Ok(&prior) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            return RevertOutcome::AlreadyPrior { recorded };
        }
        if let Value::Bytes(_) = prior.value
            && !self.has_target(name)
        {
            return RevertOutcome::Failed("the overlay target file is missing");
        }
        if self.apply(name, &prior.value).is_err() || self.current(name) != Ok(prior) {
            return RevertOutcome::Failed("the prior overlay state is not in place");
        }
        let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
        RevertOutcome::Reverted { recorded }
    }

    /// The base of the overlay. See step 2 of the module comment.
    fn stock(&mut self, name: OverlayName, target: &ConfFile) -> Result<Vec<u8>, OverlayError> {
        let saved = self.path(name, STOCK_SUFFIX);
        match self.port.is_mounted(&target.path) {
            Some(false) => {
                let stock = self
                    .port
                    .read(&target.path, MAX_OVERLAY_BYTES)
                    .map_err(|failure| match failure {
                        StockFailure::TooLarge => {
                            OverlayError::new(ExtStatus::TooLarge, "too_large")
                        }
                        StockFailure::Unreadable => OverlayError::error("stock_unreadable"),
                    })?;
                write_atomic(&saved, &stock).map_err(|_| OverlayError::error("write_failed"))?;
                Ok(stock)
            }
            Some(true) => match read_capped(&saved, MAX_OVERLAY_BYTES) {
                Ok(Some(stock)) => Ok(stock),
                _ => Err(OverlayError::error("stock_unknown")),
            },
            None => Err(OverlayError::error("mount_state_unknown")),
        }
    }

    fn path(&self, name: OverlayName, suffix: &str) -> PathBuf {
        self.dir.join(format!("{}{suffix}", name.file_name()))
    }

    /// The state the files show: the content when both flags exist, else absent.
    fn current(&self, name: OverlayName) -> Result<Current, StateFailure> {
        let on = exists(&self.dir.join(MASTER_FLAG))? && exists(&self.path(name, FLAG_SUFFIX))?;
        if !on {
            return Ok(Current {
                value: Value::Absent,
            });
        }
        match read_capped(&self.path(name, ""), MAX_OVERLAY_BYTES) {
            Ok(Some(bytes)) => Ok(Current {
                value: Value::Bytes(bytes),
            }),
            // A flag without its content: the module binds nothing, but the state is damaged.
            _ => Err(StateFailure("the overlay content cannot be read")),
        }
    }

    fn has_target(&self, name: OverlayName) -> bool {
        read_capped(&self.path(name, TARGET_SUFFIX), MAX_TARGET_FILE_BYTES)
            .ok()
            .flatten()
            .is_some_and(|bytes| !bytes.is_empty())
    }

    fn target_matches(&self, name: OverlayName, text: &str) -> bool {
        read_capped(&self.path(name, TARGET_SUFFIX), MAX_TARGET_FILE_BYTES)
            .ok()
            .flatten()
            .is_some_and(|bytes| bytes == text.as_bytes())
    }

    /// Makes the files show `value`: absent removes the flag, bytes write the content and set
    /// both flags (the target file must already exist).
    fn apply(&self, name: OverlayName, value: &Value) -> Result<(), StateFailure> {
        match value {
            Value::Absent => self.remove_flag(name),
            Value::Bytes(content) => self.write_on(name, content, None),
        }
    }

    /// Writes the content, the target file when given, and both flags.
    fn write_on(
        &self,
        name: OverlayName,
        content: &[u8],
        target: Option<&str>,
    ) -> Result<(), StateFailure> {
        std::fs::create_dir_all(&self.dir).map_err(|_| StateFailure("no overlay folder"))?;
        write_atomic(&self.path(name, ""), content)?;
        if let Some(target) = target {
            write_atomic(&self.path(name, TARGET_SUFFIX), target.as_bytes())?;
        } else if !self.has_target(name) {
            return Err(StateFailure("the overlay target file is missing"));
        }
        write_atomic(&self.path(name, FLAG_SUFFIX), b"")?;
        write_atomic(&self.dir.join(MASTER_FLAG), b"")
    }

    /// Removes the flag of the overlay, and the flag of all overlays when no other is on.
    fn remove_flag(&self, name: OverlayName) -> Result<(), StateFailure> {
        remove_if_present(&self.path(name, FLAG_SUFFIX))?;
        let others = [
            OverlayName::GpsConf,
            OverlayName::IzatConf,
            OverlayName::GpsDebugConf,
        ]
        .into_iter()
        .filter(|other| *other != name)
        .map(|other| exists(&self.path(other, FLAG_SUFFIX)))
        .collect::<Result<Vec<bool>, StateFailure>>()?;
        if !others.contains(&true) {
            remove_if_present(&self.dir.join(MASTER_FLAG))?;
        }
        sync_dir(&self.dir);
        Ok(())
    }
}

/// The largest target file that is read, in bytes.
const MAX_TARGET_FILE_BYTES: usize = 512;

/// The target file text: the path and the label, one per line.
fn target_file_text(target: &ConfFile) -> String {
    format!(
        "{}\n{}\n",
        target.path,
        target.selinux_label.as_deref().unwrap_or("")
    )
}

/// The read-back of a set: each edited key with its value in the overlay, the overlay state and
/// when the change takes effect.
fn readback_map(
    content: &[u8],
    edits: &BTreeMap<String, String>,
    on: bool,
) -> BTreeMap<String, String> {
    let mut map = BTreeMap::new();
    for line in stock_lines(content) {
        if let Some(key) = line_key(line).filter(|key| edits.contains_key(*key))
            && let Some(value) = line_value(line)
        {
            map.insert(key.to_owned(), value);
        }
    }
    map.insert("enabled".to_owned(), on.to_string());
    map.insert("applies".to_owned(), "reboot".to_owned());
    map
}

fn off_map() -> BTreeMap<String, String> {
    readback_map(&[], &BTreeMap::new(), false)
}

/// Appends `entry`. False when the log refused it: the change then runs without a saved prior.
fn append_or_warn(log: &mut MutationLog, entry: &Entry, what: &str) -> bool {
    match log.append(entry) {
        Ok(()) => true,
        Err(err) => {
            log::warn!("overlay {what} without a log entry, the mutation log refused it: {err}");
            false
        }
    }
}

/// Adds the read-back key `old_value_not_saved` when the prior state was not logged.
fn unsaved_unless(mut map: BTreeMap<String, String>, saved: bool) -> BTreeMap<String, String> {
    if !saved {
        map.insert("old_value_not_saved".to_owned(), "yes".to_owned());
    }
    map
}

/// The `ModuleResult` of a request.
fn answer(
    request: &ModuleRequest,
    module_present: bool,
    outcome: Result<BTreeMap<String, String>, OverlayError>,
) -> ModuleResult {
    let (status, error_code, readback) = match outcome {
        Ok(readback) => (ExtStatus::Ok, String::new(), readback),
        Err(err) => (err.status, err.code.to_owned(), BTreeMap::new()),
    };
    ModuleResult {
        request_id: request.request_id,
        version: request.version,
        status: status as i32,
        error_code,
        module_present,
        readback,
    }
}

fn exists(path: &Path) -> Result<bool, StateFailure> {
    match std::fs::symlink_metadata(path) {
        Ok(meta) => Ok(meta.file_type().is_file()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(_) => Err(StateFailure("an overlay file cannot be checked")),
    }
}

fn remove_if_present(path: &Path) -> Result<(), StateFailure> {
    match std::fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(_) => Err(StateFailure("an overlay flag cannot be removed")),
    }
}

/// The bytes of a file, at most `max`. `Ok(None)` when the file does not exist.
fn read_capped(path: &Path, max: usize) -> Result<Option<Vec<u8>>, StockFailure> {
    let file = match std::fs::File::open(path) {
        Ok(file) => file,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(_) => return Err(StockFailure::Unreadable),
    };
    let limit = u64::try_from(max).unwrap_or(u64::MAX).saturating_add(1);
    let mut bytes = Vec::new();
    file.take(limit)
        .read_to_end(&mut bytes)
        .map_err(|_| StockFailure::Unreadable)?;
    if bytes.len() > max {
        return Err(StockFailure::TooLarge);
    }
    Ok(Some(bytes))
}

/// Writes a file through a synced temporary file and a rename, then syncs the folder.
fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), StateFailure> {
    let parent = path.parent().ok_or(StateFailure("no overlay folder"))?;
    std::fs::create_dir_all(parent).map_err(|_| StateFailure("no overlay folder"))?;
    let mut tmp_name = path.as_os_str().to_owned();
    tmp_name.push(".tmp");
    let tmp = PathBuf::from(tmp_name);
    let written = std::fs::File::create(&tmp).and_then(|mut file| {
        file.write_all(bytes)?;
        file.sync_all()
    });
    if written.is_err() {
        let _ = std::fs::remove_file(&tmp);
        return Err(StateFailure("an overlay file cannot be written"));
    }
    if std::fs::rename(&tmp, path).is_err() {
        let _ = std::fs::remove_file(&tmp);
        return Err(StateFailure("an overlay file cannot be placed"));
    }
    sync_dir(parent);
    Ok(())
}

/// Syncs a folder so a rename or a removal in it survives a power loss. Only on Unix: the
/// bridge runs on Android, and Windows cannot open a folder as a file.
fn sync_dir(dir: &Path) {
    #[cfg(unix)]
    if let Ok(handle) = std::fs::File::open(dir) {
        let _ = handle.sync_all();
    }
    #[cfg(not(unix))]
    let _ = dir;
}

#[cfg(test)]
mod tests {
    use super::*;

    fn edits(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
        pairs
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect()
    }

    #[test]
    fn mount_points_with_escapes_are_found() {
        let text = "36 25 0:1 / /odm/etc/gps.conf rw - ext4 /dev/x rw\n\
                    37 25 0:1 / /my\\040dir/gps.conf rw - ext4 /dev/x rw\n";
        assert!(mountinfo_has(text, "/odm/etc/gps.conf"));
        assert!(mountinfo_has(text, "/my dir/gps.conf"));
        assert!(!mountinfo_has(text, "/odm/etc"));
        assert!(!mountinfo_has("broken", "/odm/etc/gps.conf"));
        assert_eq!(unescape_mount("a\\04"), None);
        assert_eq!(unescape_mount("a\\09x"), None);
    }

    #[test]
    fn edits_replace_keys_and_keep_comments_and_other_lines() -> Result<(), &'static str> {
        let stock = b"# comment\nSUPL_HOST=supl.example\n SUPL_MODE = 3\nSUPL_ES=1\n\
                      USE_EMERGENCY_PDN_FOR_EMERGENCY_SUPL=1\nSUPL_HOST=again\n";
        let out = build_overlay(stock, &edits(&[("SUPL_HOST", ""), ("SUPL_MODE", "0")]))?;
        assert_eq!(
            String::from_utf8_lossy(&out),
            "# comment\nSUPL_HOST=\nSUPL_MODE=0\nSUPL_ES=1\n\
             USE_EMERGENCY_PDN_FOR_EMERGENCY_SUPL=1\nSUPL_HOST=\n"
        );
        Ok(())
    }

    #[test]
    fn a_missing_key_is_added_and_a_file_without_a_last_line_break_gets_one()
    -> Result<(), &'static str> {
        let out = build_overlay(b"SUPL_ES=0", &edits(&[("NTP_SERVER", "")]))?;
        assert_eq!(String::from_utf8_lossy(&out), "SUPL_ES=0\nNTP_SERVER=\n");
        let empty = build_overlay(b"", &edits(&[("SUPL_MODE", "0")]))?;
        assert_eq!(String::from_utf8_lossy(&empty), "SUPL_MODE=0\n");
        Ok(())
    }

    /// The comment line of the stock `/odm/etc/gps.conf` of the reference phone, with its one
    /// Windows-1252 byte (0x92, a right single quote), and keys around it.
    const ODM_GPS_EXCERPT: &[u8] = b"NTP_SERVER=time.xtracloud.net\n\
        # This setting enables GPS engine to estimate clock\n\
        # bias and drift when the signal from at least 1\n\
        # SV is available and the UE\x92s position is known by\n\
        # other position engines.\n\
        #POSITION_ASSISTED_CLOCK_ESTIMATOR_ENABLED = 0\n\
        SUPL_VER=0x10000\n";

    #[test]
    fn an_oem_file_with_a_windows_1252_byte_in_a_comment_keeps_every_byte()
    -> Result<(), &'static str> {
        let out = build_overlay(
            ODM_GPS_EXCERPT,
            &edits(&[("NTP_SERVER", ""), ("SUPL_MODE", "0")]),
        )?;
        let mut expected = ODM_GPS_EXCERPT.to_vec();
        let replaced = b"NTP_SERVER=time.xtracloud.net\n";
        expected.splice(..replaced.len(), b"NTP_SERVER=\n".iter().copied());
        expected.extend_from_slice(b"SUPL_MODE=0\n");
        assert_eq!(out, expected);
        assert!(
            out.windows(4).any(|w| w == b"UE\x92s"),
            "the 0x92 byte is copied as it is"
        );
        let read = readback_map(
            &out,
            &edits(&[("NTP_SERVER", ""), ("SUPL_MODE", "0")]),
            true,
        );
        assert_eq!(read.get("NTP_SERVER").map(String::as_str), Some(""));
        assert_eq!(read.get("SUPL_MODE").map(String::as_str), Some("0"));
        Ok(())
    }

    #[test]
    fn carriage_returns_and_tabs_are_kept_and_keys_are_matched_as_ascii() -> Result<(), &'static str>
    {
        let stock = b"# caf\xe9\r\n\tSUPL_MODE\t= 3\r\nSUPL_ES=1\r\n\xc3\xa9KEY=1\n";
        let out = build_overlay(stock, &edits(&[("SUPL_MODE", "0")]))?;
        assert_eq!(
            out,
            b"# caf\xe9\r\nSUPL_MODE=0\r\nSUPL_ES=1\r\n\xc3\xa9KEY=1\n".to_vec()
        );
        Ok(())
    }

    #[test]
    fn a_stock_file_that_is_not_text_or_too_large_is_refused() {
        // A NUL byte or another control byte marks a binary file; high bytes alone do not.
        for binary in [
            &b"SUPL_MODE=1\0\n"[..],
            &b"\x7fELF\x02\x01"[..],
            &b"A=1\x1b[0m\n"[..],
        ] {
            assert_eq!(
                build_overlay(binary, &edits(&[("SUPL_MODE", "0")])),
                Err("not_text")
            );
        }
        assert!(build_overlay(&[0xFF, 0xFE], &edits(&[("SUPL_MODE", "0")])).is_ok());
        assert!(is_text(b"\t\x0b\x0c\r\n\x80\xff text"));
        let big = "#".repeat(MAX_OVERLAY_BYTES);
        assert_eq!(
            build_overlay(big.as_bytes(), &edits(&[("SUPL_MODE", "0")])),
            Err("too_large")
        );
    }

    #[test]
    fn values_and_targets_are_checked() {
        assert!(valid_value(""));
        assert!(valid_value("supl.example.org"));
        assert!(!valid_value("a=b"));
        assert!(!valid_value("a#b"));
        assert!(!valid_value("a\nb"));
        assert!(!valid_value(
            &"a".repeat(MAX_EDIT_VALUE_LEN.saturating_add(1))
        ));
        let file = |path: &str, label: Option<&str>| ConfFile {
            path: path.to_owned(),
            role: ConfRole::HalGps,
            selinux_label: label.map(str::to_owned),
        };
        let gps = OverlayName::GpsConf;
        assert!(valid_target(gps, &file("/odm/etc/gps.conf", None)));
        assert!(valid_target(
            gps,
            &file(
                "/odm/etc/gps.conf",
                Some("u:object_r:vendor_configs_file:s0")
            )
        ));
        assert!(!valid_target(gps, &file("/odm/etc/izat.conf", None)));
        assert!(!valid_target(gps, &file("odm/etc/gps.conf", None)));
        assert!(!valid_target(gps, &file("/odm/../etc/gps.conf", None)));
        assert!(!valid_target(gps, &file("/odm//gps.conf", None)));
        assert!(!valid_target(
            gps,
            &file("/odm/etc/gps.conf", Some("u:r:su:s0"))
        ));
        assert!(!valid_target(gps, &file("/odm/e tc/gps.conf", None)));
    }

    #[test]
    fn names_and_log_targets_round_trip() {
        for name in [
            OverlayName::GpsConf,
            OverlayName::IzatConf,
            OverlayName::GpsDebugConf,
        ] {
            assert_eq!(OverlayName::from_log_target(&name.log_target()), Some(name));
        }
        assert_eq!(OverlayName::from_request("gps.conf"), None);
        assert_eq!(OverlayName::from_log_target("efs:/x"), None);
    }
}
