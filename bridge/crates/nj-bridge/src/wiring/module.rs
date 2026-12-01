//! Wiring of the boot module endpoints.
//!
//! The module endpoints add no transport, decoder, normalizer or sink, so [`register`] adds
//! nothing to the registry. The IPC handler ([`super::wiring_ipc`]) gives each `ModuleRequest`
//! to the [`ModuleService`] that [`daemon_service`] makes:
//!
//! * `ENDPOINT_OVERLAY` sets or clears a GNSS configuration overlay through
//!   [`OverlayWriter`], with the `gps_conf` files of the active profile. The writer writes the
//!   mutation log and never changes a phone file; the boot module binds the
//!   overlay at the next boot.
//! * `ENDPOINT_FIREWALL` with the name `download_allow` opens TCP 443 from the app user to the
//!   addresses of one host of the downloader allow-list, for a limited time. The values are
//!   `host`, `addresses` (IP addresses separated by commas, as the app resolved them) and
//!   `ttl_s` (1 to 3600, default 600). The name `download_revoke` closes every grant. Each
//!   address gets one RETURN rule at the top of `njmast_app_allow`, before the NFLOG and REJECT tail
//!   of the boot module. The grants live in memory and in the kernel only: they end at the end of
//!   the connection, at "restore everything", when their time is over (checked at each module
//!   request) and at a reboot.
//! * `ENDPOINT_ACTION` with the name `system_update` reports the system update that the boot
//!   module found (the `ota-detected` file: old and new build fingerprint). The value
//!   `checked=yes` removes the file after the app checked its settings again.
//!
//! The firewall commands run with fixed argument vectors through the guarded runner and the
//! writer key. Nothing here opens a socket.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::time::Duration;

use nj_exec::command::FixedCommand;
use nj_exec::fields::{AppUid, IpAddress};
use nj_exec::runner::Clock;
use nj_ipc::session::EXT_RESULT_VERSION;
use nj_netfilter::rules::app_allow::{
    AllowAppDest, AppAllowTable, MAX_ADDRESSES_PER_GRANT, MAX_TTL,
};
use nj_netfilter::rules::{ChainController, FirewallSink, ModuleProbe, RulesError, SinkError};
use nj_profile::model::{GpsConf, GpsConfRole};
use nj_proto::v1::module_request::Endpoint;
use nj_proto::v1::{ExtStatus, ModuleRequest, ModuleResult};
use nj_writer::firewall::FirewallPort;
use nj_writer::log::MutationLog;
use nj_writer::overlay::{ConfFile, ConfRole, OverlayContext, OverlayWriter};

use super::Registry;
use super::wiring_writer::WriteCall;

/// The module endpoints add no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// The folder of the installed boot module. One constant for the whole bridge.
pub(crate) use crate::uninstall::MODULE_DIR;
/// The file the boot module writes after a system update, in the state folder.
pub(crate) const SYSTEM_UPDATE_FILE: &str = "ota-detected";
/// The largest `ota-detected` file that is read, in bytes.
const MAX_SYSTEM_UPDATE_BYTES: u64 = 2048;

/// The name of the grant request.
pub(crate) const DOWNLOAD_ALLOW: &str = "download_allow";
/// The name of the request that closes every grant.
pub(crate) const DOWNLOAD_REVOKE: &str = "download_revoke";
/// The name of the system update action.
pub(crate) const SYSTEM_UPDATE: &str = "system_update";
/// The grant time when the request names none.
const DEFAULT_TTL: Duration = Duration::from_secs(600);
/// The longest `addresses` value.
const MAX_ADDRESSES_TEXT: usize = 1024;

/// What the IPC handler needs from the module endpoints.
pub(crate) trait ModuleService: Send {
    /// Serves one module request. The writer call gives the state folder, the profile and the
    /// clock.
    fn serve(&mut self, request: &ModuleRequest, call: &WriteCall<'_>) -> ModuleResult;

    /// Closes every downloader grant: at the end of a connection and at "restore everything".
    fn revoke_all(&mut self);
}

/// True when the boot module in `dir` is installed and not marked as disabled or for removal.
pub(crate) fn module_installed(dir: &Path) -> bool {
    dir.join("module.prop").is_file()
        && !dir.join("disable").exists()
        && !dir.join("remove").exists()
}

/// The longest part of `module.prop` that is read. The file is small; the limit keeps a bad file
/// from filling memory.
const MODULE_PROP_LIMIT: u64 = 8 * 1024;

/// The boot module state for the health board: absent, or present with the `version` of its
/// `module.prop`. A module that is disabled or marked for removal counts as absent.
pub(crate) fn module_state(dir: &Path) -> nj_health::ModuleState {
    use std::io::Read;

    if !module_installed(dir) {
        return nj_health::ModuleState::Absent;
    }
    let mut text = String::new();
    if let Ok(file) = std::fs::File::open(dir.join("module.prop")) {
        let _ = file.take(MODULE_PROP_LIMIT).read_to_string(&mut text);
    }
    let version = text
        .lines()
        .find_map(|line| line.strip_prefix("version="))
        .unwrap_or_default()
        .trim()
        .to_owned();
    nj_health::ModuleState::Present { version }
}

/// The boot module probe for the grant table.
#[cfg_attr(not(unix), allow(dead_code))]
pub(crate) struct ModuleFolder(pub PathBuf);

impl ModuleProbe for ModuleFolder {
    fn module_present(&self) -> bool {
        module_installed(&self.0)
    }
}

/// A firewall sink over a keyed [`FirewallPort`].
#[cfg_attr(not(unix), allow(dead_code))]
pub(crate) struct PortSink<P: FirewallPort>(pub P);

impl<P: FirewallPort> FirewallSink for PortSink<P> {
    fn apply(&mut self, command: &FixedCommand) -> Result<(), SinkError> {
        self.0.run_mutating(command).map_err(|failure| {
            log::warn!("downloader grant command failed: {}", failure.0);
            SinkError::CommandFailed
        })
    }
}

/// The downloader grants of the app user.
pub(crate) struct Grants<S: FirewallSink, M: ModuleProbe, C: Clock> {
    table: AppAllowTable<C>,
    controller: ChainController<S, M>,
}

impl<S: FirewallSink, M: ModuleProbe, C: Clock> Grants<S, M, C> {
    pub(crate) fn new(table: AppAllowTable<C>, controller: ChainController<S, M>) -> Self {
        Self { table, controller }
    }

    fn expire(&mut self) {
        if self.table.next_expiry().is_none() {
            return;
        }
        self.controller.set_groups(profile_nflog_groups());
        if let Err(err) = self.table.expire(&mut self.controller) {
            log::warn!("downloader grants not expired: {err}");
        }
    }

    fn allow(&mut self, request: &AllowAppDest) -> Result<BTreeMap<String, String>, RulesError> {
        self.controller.set_groups(profile_nflog_groups());
        let outcome = self.table.allow(&mut self.controller, request)?;
        let mut readback = BTreeMap::new();
        readback.insert("added".to_owned(), outcome.added.to_string());
        readback.insert("extended".to_owned(), outcome.extended.to_string());
        readback.insert("ttl_s".to_owned(), request.ttl.as_secs().to_string());
        readback.insert("active".to_owned(), self.table.grants().len().to_string());
        Ok(readback)
    }

    fn revoke(&mut self) -> Result<BTreeMap<String, String>, RulesError> {
        let report = self.table.revoke_all(&mut self.controller)?;
        let mut readback = BTreeMap::new();
        readback.insert("removed".to_owned(), report.removed.to_string());
        readback.insert("failed".to_owned(), report.failed.to_string());
        Ok(readback)
    }

    fn is_empty(&self) -> bool {
        self.table.grants().is_empty()
    }
}

/// The grant part of the service, so tests can use a fake sink and clock.
pub(crate) trait GrantTable: Send {
    fn expire(&mut self);
    fn allow(&mut self, request: &AllowAppDest) -> Result<BTreeMap<String, String>, RulesError>;
    fn revoke(&mut self) -> Result<BTreeMap<String, String>, RulesError>;
    fn is_empty(&self) -> bool;
}

impl<S, M, C> GrantTable for Grants<S, M, C>
where
    S: FirewallSink + Send,
    M: ModuleProbe + Send,
    C: Clock + Send,
{
    fn expire(&mut self) {
        Grants::expire(self);
    }
    fn allow(&mut self, request: &AllowAppDest) -> Result<BTreeMap<String, String>, RulesError> {
        Grants::allow(self, request)
    }
    fn revoke(&mut self) -> Result<BTreeMap<String, String>, RulesError> {
        Grants::revoke(self)
    }
    fn is_empty(&self) -> bool {
        Grants::is_empty(self)
    }
}

/// Builds the grant table for one app UID.
pub(crate) type GrantBuilder = Box<dyn Fn(u32) -> Option<Box<dyn GrantTable>> + Send>;

/// Follows the app UID of the daemon. A reinstall gives the app a new UID: the grants of the old
/// UID would open the firewall for a UID that no longer exists, and the new app would stay shut.
struct UidSource {
    live: nj_peerauth::SharedUid,
    built_for: u32,
    build: GrantBuilder,
}

/// The module endpoints of the daemon.
pub(crate) struct DaemonModule {
    /// The boot module folder.
    module_dir: PathBuf,
    /// The downloader grants. `None` when the app user or the writer key is not known: every
    /// grant is then refused.
    grants: Option<Box<dyn GrantTable>>,
    /// The live app UID, and how to build the grants again for a new one.
    uid_source: Option<UidSource>,
}

impl DaemonModule {
    pub(crate) fn new(module_dir: PathBuf, grants: Option<Box<dyn GrantTable>>) -> Self {
        Self {
            module_dir,
            grants,
            uid_source: None,
        }
    }

    /// Makes the grants follow `live`: when the app UID changes, the old grants are closed and
    /// new ones are built for the new UID. `built_for` is the UID the current grants serve.
    pub(crate) fn follow_uid(
        mut self,
        live: nj_peerauth::SharedUid,
        built_for: u32,
        build: GrantBuilder,
    ) -> Self {
        self.uid_source = Some(UidSource {
            live,
            built_for,
            build,
        });
        self
    }

    /// Rebuilds the grants when the app UID changed since they were built.
    fn refresh_grants(&mut self) {
        let Some(source) = self.uid_source.as_mut() else {
            return;
        };
        let now = source.live.get();
        if now == source.built_for {
            return;
        }
        if let Some(old) = self.grants.as_mut() {
            match old.revoke() {
                Ok(readback) => {
                    log::info!("downloader grants of the old app UID closed: {readback:?}")
                }
                Err(err) => log::warn!("downloader grants of the old app UID not closed: {err}"),
            }
        }
        source.built_for = now;
        self.grants = (source.build)(now);
        log::info!("downloader grants follow the new app UID");
    }

    fn overlay(&mut self, request: &ModuleRequest, call: &WriteCall<'_>) -> ModuleResult {
        let files = conf_files(&call.profile.profile.gps_conf);
        let ctx = OverlayContext {
            files: &files,
            module_present: module_installed(&self.module_dir),
        };
        // A log that cannot be used does not stop the change: it runs and the answer says that
        // the old value was not saved.
        let mut log = MutationLog::open(call.state_dir).unwrap_or_else(|err| {
            log::warn!("overlay request: the mutation log cannot be read, the change runs without it: {err}");
            MutationLog::unscanned(call.state_dir)
        });
        OverlayWriter::for_device(call.state_dir).execute(request, &ctx, &mut log, call)
    }

    fn firewall(&mut self, request: &ModuleRequest) -> ModuleResult {
        self.refresh_grants();
        let present = module_installed(&self.module_dir);
        let Some(grants) = self.grants.as_mut() else {
            return result(request, ExtStatus::Unsupported, "no_app_user", present);
        };
        grants.expire();
        let outcome = match request.name.as_str() {
            DOWNLOAD_ALLOW => match grant_of(request) {
                Ok(grant) => grants.allow(&grant),
                Err(code) => return result(request, ExtStatus::Refused, code, present),
            },
            DOWNLOAD_REVOKE => grants.revoke(),
            _ => return result(request, ExtStatus::Refused, "unknown_name", present),
        };
        match outcome {
            Ok(readback) => ModuleResult {
                readback,
                ..result(request, ExtStatus::Ok, "", present)
            },
            Err(err) => {
                let (status, code) = rules_status(&err);
                log::warn!("downloader grant request refused: {code}");
                result(request, status, code, present)
            }
        }
    }

    fn action(&mut self, request: &ModuleRequest, state_dir: &Path) -> ModuleResult {
        let present = module_installed(&self.module_dir);
        if request.name != SYSTEM_UPDATE {
            return result(request, ExtStatus::Refused, "unknown_name", present);
        }
        let file = state_dir.join(SYSTEM_UPDATE_FILE);
        match request.values.get("checked").map(String::as_str) {
            None if request.values.is_empty() => {}
            Some("yes") if request.values.len() == 1 => {
                if let Err(err) = std::fs::remove_file(&file)
                    && err.kind() != std::io::ErrorKind::NotFound
                {
                    log::warn!("the system update flag cannot be removed: {err}");
                    return result(request, ExtStatus::Error, "flag_not_removed", present);
                }
                log::info!("the app checked its settings after the system update");
            }
            _ => return result(request, ExtStatus::Refused, "bad_value", present),
        }
        ModuleResult {
            readback: system_update_readback(read_system_update(&file)),
            ..result(request, ExtStatus::Ok, "", present)
        }
    }
}

impl ModuleService for DaemonModule {
    fn serve(&mut self, request: &ModuleRequest, call: &WriteCall<'_>) -> ModuleResult {
        match Endpoint::try_from(request.endpoint).unwrap_or_default() {
            Endpoint::Overlay => self.overlay(request, call),
            Endpoint::Firewall => self.firewall(request),
            Endpoint::Action => self.action(request, call.state_dir),
            Endpoint::Unspecified => result(
                request,
                ExtStatus::Unsupported,
                "unknown_endpoint",
                module_installed(&self.module_dir),
            ),
        }
    }

    fn revoke_all(&mut self) {
        let Some(grants) = self.grants.as_mut() else {
            return;
        };
        if grants.is_empty() {
            return;
        }
        match grants.revoke() {
            Ok(readback) => log::info!("downloader grants closed: {readback:?}"),
            Err(err) => log::warn!("downloader grants not closed: {err}"),
        }
    }
}

/// The module service of the daemon: the real boot module folder and, with a known app user
/// and the writer key, the downloader grants over the real runner.
#[cfg(unix)]
pub(crate) fn daemon_service(live: nj_peerauth::SharedUid) -> Box<dyn ModuleService> {
    let module_dir = PathBuf::from(MODULE_DIR);
    let build_dir = module_dir.clone();
    let build: GrantBuilder = Box::new(move |app_uid| real_grants(app_uid, &build_dir));
    let built_for = live.get();
    let grants = real_grants(built_for, &module_dir);
    if grants.is_none() {
        log::warn!("downloader grants are off: no app user or no writer key");
    }
    Box::new(DaemonModule::new(module_dir, grants).follow_uid(live, built_for, build))
}

/// The downloader grants of one app UID over the real runner. `None` without an app user UID or
/// the writer key.
#[cfg(unix)]
fn real_grants(app_uid: u32, module_dir: &Path) -> Option<Box<dyn GrantTable>> {
    let uid = AppUid::new(app_uid).ok()?;
    let runner = nj_exec::Runner::new(nj_exec::SystemBackend);
    let mut port = nj_writer::firewall::KeyedFirewallRunner::keyed(runner)?;
    // The table starts empty, so a grant that an earlier bridge run left in the kernel would stay
    // open with no expiry. Close every one now.
    flush_stale_grants(&mut port);
    let mut controller =
        ChainController::new(PortSink(port), ModuleFolder(module_dir.to_path_buf()));
    controller.set_groups(profile_nflog_groups());
    let table = AppAllowTable::new(uid, nj_exec::SystemClock);
    Some(Box::new(Grants::new(table, controller)) as Box<dyn GrantTable>)
}

/// Flushes the downloader grant chain of both IP families, so no grant outlives the bridge run
/// that made it. A chain that is not there (no boot module, no grant ever) is skipped. Each
/// failure is logged and does not stop the other family.
#[cfg_attr(not(unix), allow(dead_code))]
pub(crate) fn flush_stale_grants<P: FirewallPort>(port: &mut P) {
    use nj_exec::command::{IpFamily, IptablesOp};
    use nj_netfilter::rules::ManagedChain;

    let Ok(chain) = ManagedChain::AppAllow.chain() else {
        return;
    };
    for family in [IpFamily::V4, IpFamily::V6] {
        let command = |op| FixedCommand::Iptables {
            family,
            chain: chain.clone(),
            op,
        };
        match port.check(&command(IptablesOp::List)) {
            Ok(true) => {}
            Ok(false) => continue,
            Err(err) => {
                log::warn!("downloader grants: the chain was not looked up: {}", err.0);
                continue;
            }
        }
        match port.run_mutating(&command(IptablesOp::Flush)) {
            Ok(()) => log::info!("downloader grants of an earlier run closed ({family:?})"),
            Err(err) => log::warn!("downloader grants of an earlier run not closed: {}", err.0),
        }
    }
}

/// No grants on a host without the process backend; overlays and the action still work.
#[cfg(not(unix))]
pub(crate) fn daemon_service(_live: nj_peerauth::SharedUid) -> Box<dyn ModuleService> {
    Box::new(DaemonModule::new(PathBuf::from(MODULE_DIR), None))
}

/// The file in the `firewall` folder of the state folder that holds the two NFLOG groups for the
/// boot module: `<observe> <reject>`.
pub(crate) const NFLOG_GROUPS_FILE: &str = "nflog-groups";

/// The NFLOG groups of the active device profile, or the generic groups.
pub(crate) fn profile_nflog_groups() -> nj_netfilter::nflog::NflogGroups {
    let groups = super::wiring_profile::PROFILE
        .active()
        .profile
        .nflog_groups_or_generic();
    nj_netfilter::nflog::NflogGroups {
        observe: groups.observe,
        reject: groups.reject,
    }
}

/// Writes the NFLOG groups for the boot module, whole or not at all: a partial file is never
/// seen. The module watch reads the file at its next check and also wakes on a write to it.
pub(crate) fn write_nflog_groups(
    state_dir: &Path,
    groups: nj_netfilter::nflog::NflogGroups,
) -> std::io::Result<()> {
    let dir = state_dir.join("firewall");
    std::fs::create_dir_all(&dir)?;
    let partial = dir.join(format!("{NFLOG_GROUPS_FILE}.partial"));
    std::fs::write(&partial, format!("{} {}\n", groups.observe, groups.reject))?;
    std::fs::rename(&partial, dir.join(NFLOG_GROUPS_FILE))
}

/// Gives the boot module the NFLOG groups of the active profile. A failure is logged: the module
/// then keeps the groups it has, or the generic ones.
pub(crate) fn publish_nflog_groups(state_dir: &Path) {
    if let Err(err) = write_nflog_groups(state_dir, profile_nflog_groups()) {
        log::warn!("the NFLOG groups were not written for the boot module: {err}");
    }
}

/// Logs a system update that the boot module found, once at daemon start.
pub(crate) fn log_system_update(state_dir: &Path) {
    if let Some(update) = read_system_update(&state_dir.join(SYSTEM_UPDATE_FILE)) {
        log::warn!(
            "system update found by the boot module (detected at {}); the app checks its settings again",
            update
                .get("detected_at")
                .map_or("an unknown time", String::as_str)
        );
    }
}

/// The key=value lines of the `ota-detected` file, or `None` when there is no readable file.
/// Only the keys `old`, `new` and `detected_at` are kept.
fn read_system_update(file: &Path) -> Option<BTreeMap<String, String>> {
    let meta = std::fs::metadata(file).ok()?;
    if !meta.is_file() || meta.len() > MAX_SYSTEM_UPDATE_BYTES {
        return None;
    }
    let text = std::fs::read_to_string(file).ok()?;
    let values: BTreeMap<String, String> = text
        .lines()
        .filter_map(|line| line.split_once('='))
        .filter(|(key, _)| matches!(*key, "old" | "new" | "detected_at"))
        .map(|(key, value)| (key.to_owned(), value.trim().to_owned()))
        .collect();
    Some(values)
}

fn system_update_readback(update: Option<BTreeMap<String, String>>) -> BTreeMap<String, String> {
    match update {
        Some(mut values) => {
            values.insert("pending".to_owned(), "yes".to_owned());
            values
        }
        None => BTreeMap::from([("pending".to_owned(), "no".to_owned())]),
    }
}

/// The overlay file entries of the profile `gps_conf` list.
fn conf_files(entries: &[GpsConf]) -> Vec<ConfFile> {
    entries
        .iter()
        .map(|entry| ConfFile {
            path: entry.path.clone(),
            role: match entry.role {
                GpsConfRole::HalGps => ConfRole::HalGps,
                GpsConfRole::HalIzat => ConfRole::HalIzat,
                GpsConfRole::Framework => ConfRole::Framework,
            },
            selinux_label: entry.selinux_label.clone(),
        })
        .collect()
}

/// The grant of a `download_allow` request, or the refusal code.
fn grant_of(request: &ModuleRequest) -> Result<AllowAppDest, &'static str> {
    if request
        .values
        .keys()
        .any(|key| !matches!(key.as_str(), "host" | "addresses" | "ttl_s"))
    {
        return Err("key_not_allowed");
    }
    let host = request.values.get("host").ok_or("no_host")?;
    if host.is_empty() || host.len() > 253 {
        return Err("no_host");
    }
    let text = request.values.get("addresses").ok_or("no_addresses")?;
    if text.len() > MAX_ADDRESSES_TEXT {
        return Err("too_many_addresses");
    }
    let mut ips = Vec::new();
    for part in text
        .split(',')
        .map(str::trim)
        .filter(|part| !part.is_empty())
    {
        if ips.len() >= MAX_ADDRESSES_PER_GRANT {
            return Err("too_many_addresses");
        }
        ips.push(parse_ip(part).ok_or("bad_address")?);
    }
    if ips.is_empty() {
        return Err("no_addresses");
    }
    let ttl = match request.values.get("ttl_s") {
        None => DEFAULT_TTL,
        Some(text) => {
            let secs: u64 = text.parse().map_err(|_| "bad_ttl")?;
            let ttl = Duration::from_secs(secs);
            if secs == 0 || ttl > MAX_TTL {
                return Err("bad_ttl");
            }
            ttl
        }
    };
    Ok(AllowAppDest {
        host: host.to_ascii_lowercase(),
        ips,
        ttl,
    })
}

/// An IPv4 address in dotted form or an IPv6 address in colon form (with at most one `::`).
/// The bridge bans the std socket address types, so this small parser stands in for them.
fn parse_ip(text: &str) -> Option<IpAddress> {
    if text.contains(':') {
        parse_ipv6(text).map(IpAddress::V6)
    } else {
        parse_ipv4(text).map(IpAddress::V4)
    }
}

fn parse_ipv4(text: &str) -> Option<[u8; 4]> {
    let mut out = [0_u8; 4];
    let mut parts = text.split('.');
    for slot in &mut out {
        let part = parts.next()?;
        // One to three digits, and no leading zero: "010" is not a plain address.
        if part.is_empty() || part.len() > 3 || !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        if part.len() > 1 && part.starts_with('0') {
            return None;
        }
        *slot = part.parse().ok()?;
    }
    if parts.next().is_some() {
        return None;
    }
    Some(out)
}

fn parse_ipv6(text: &str) -> Option<[u16; 8]> {
    fn groups(part: &str) -> Option<Vec<u16>> {
        if part.is_empty() {
            return Some(Vec::new());
        }
        part.split(':')
            .map(|group| {
                if group.is_empty() || group.len() > 4 {
                    return None;
                }
                u16::from_str_radix(group, 16).ok()
            })
            .collect()
    }
    let (head, tail) = match text.split_once("::") {
        Some((head, tail)) => {
            if tail.contains("::") {
                return None;
            }
            (groups(head)?, Some(groups(tail)?))
        }
        None => (groups(text)?, None),
    };
    let tail_len = tail.as_ref().map_or(0, Vec::len);
    let used = head.len().checked_add(tail_len)?;
    let zeros = match tail {
        // "::" stands for at least one zero group.
        Some(_) if used < 8 => 8_usize.checked_sub(used)?,
        Some(_) => return None,
        None if used == 8 => 0,
        None => return None,
    };
    let mut out = [0_u16; 8];
    let all = head
        .into_iter()
        .chain(std::iter::repeat_n(0, zeros))
        .chain(tail.unwrap_or_default());
    for (slot, group) in out.iter_mut().zip(all) {
        *slot = group;
    }
    Some(out)
}

/// The result status and code of a refused or failed grant. The codes hold no host name.
fn rules_status(err: &RulesError) -> (ExtStatus, &'static str) {
    match err {
        RulesError::NeedsModule => (ExtStatus::Unsupported, "no_module"),
        RulesError::HostNotAllowed => (ExtStatus::Refused, "host_not_allowed"),
        RulesError::TtlOutOfRange => (ExtStatus::Refused, "bad_ttl"),
        RulesError::NoAddresses => (ExtStatus::Refused, "no_addresses"),
        RulesError::TooManyAddresses(_) => (ExtStatus::Refused, "too_many_addresses"),
        RulesError::AddressNotPublic => (ExtStatus::Refused, "address_not_public"),
        RulesError::TooManyGrants => (ExtStatus::Busy, "too_many_grants"),
        _ => (ExtStatus::Error, "firewall_failed"),
    }
}

/// A `ModuleResult` without read-back values.
fn result(request: &ModuleRequest, status: ExtStatus, code: &str, present: bool) -> ModuleResult {
    ModuleResult {
        request_id: request.request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: code.to_owned(),
        module_present: present,
        readback: BTreeMap::new(),
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::{Arc, Mutex};
    use std::time::Instant;

    use nj_profile::ActiveProfile;

    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    /// A port that lists the grant chain as present in the families of `present`.
    struct StalePort {
        present: Vec<nj_exec::command::IpFamily>,
        flushed: Vec<nj_exec::command::IpFamily>,
    }

    impl FirewallPort for StalePort {
        fn check(&mut self, command: &FixedCommand) -> Result<bool, nj_writer::system::PortFailure> {
            match command {
                FixedCommand::Iptables { family, .. } => Ok(self.present.contains(family)),
                _ => Ok(false),
            }
        }

        fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), nj_writer::system::PortFailure> {
            if let FixedCommand::Iptables { family, op, .. } = command {
                assert_eq!(*op, nj_exec::command::IptablesOp::Flush);
                self.flushed.push(*family);
            }
            Ok(())
        }
    }

    #[test]
    fn stale_grants_of_an_earlier_run_are_flushed_where_the_chain_exists() {
        use nj_exec::command::IpFamily;
        let mut port = StalePort {
            present: vec![IpFamily::V6],
            flushed: Vec::new(),
        };
        flush_stale_grants(&mut port);
        assert_eq!(port.flushed, vec![IpFamily::V6]);
    }

    #[derive(Clone, Default)]
    struct Applied(Arc<Mutex<Vec<FixedCommand>>>);

    impl Applied {
        fn count(&self) -> usize {
            self.0.lock().map(|list| list.len()).unwrap_or(0)
        }
    }

    struct FakeSink(Applied);

    impl FirewallSink for FakeSink {
        fn apply(&mut self, command: &FixedCommand) -> Result<(), SinkError> {
            if let Ok(mut list) = self.0.0.lock() {
                list.push(command.clone());
            }
            Ok(())
        }
    }

    struct Present(bool);

    impl ModuleProbe for Present {
        fn module_present(&self) -> bool {
            self.0
        }
    }

    #[derive(Clone, Copy)]
    struct FixedClock(Instant);

    impl Clock for FixedClock {
        fn now(&self) -> Instant {
            self.0
        }
        fn sleep(&self, _duration: Duration) {}
    }

    fn temp_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let n = NEXT.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("nj-module-{tag}-{}-{n}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    #[test]
    fn the_nflog_groups_file_is_whole_and_replaced_on_a_change() -> Result<(), std::io::Error> {
        let dir = temp_dir("groups")?;
        let file = dir.join("firewall").join(NFLOG_GROUPS_FILE);

        write_nflog_groups(&dir, nj_netfilter::nflog::NflogGroups::GENERIC)?;
        assert_eq!(
            std::fs::read_to_string(&file)?,
            "41 42
"
        );

        write_nflog_groups(
            &dir,
            nj_netfilter::nflog::NflogGroups {
                observe: 51,
                reject: 52,
            },
        )?;
        assert_eq!(
            std::fs::read_to_string(&file)?,
            "51 52
"
        );
        // No partial file stays behind.
        assert!(!dir.join("firewall").join("nflog-groups.partial").exists());
        Ok(())
    }

    #[test]
    fn publishing_without_a_profile_writes_the_generic_groups() -> Result<(), std::io::Error> {
        let dir = temp_dir("groups-generic")?;
        publish_nflog_groups(&dir);
        assert_eq!(
            std::fs::read_to_string(dir.join("firewall").join(NFLOG_GROUPS_FILE))?,
            "41 42
"
        );
        Ok(())
    }

    fn service(module_dir: &Path, present: bool, applied: &Applied) -> DaemonModule {
        let uid = AppUid::new(10_439).ok();
        let grants = uid.map(|uid| {
            let controller = ChainController::new(FakeSink(applied.clone()), Present(present));
            let table = AppAllowTable::new(uid, FixedClock(Instant::now()));
            Box::new(Grants::new(table, controller)) as Box<dyn GrantTable>
        });
        DaemonModule::new(module_dir.to_path_buf(), grants)
    }

    fn request(endpoint: Endpoint, name: &str, values: &[(&str, &str)]) -> ModuleRequest {
        ModuleRequest {
            request_id: 9,
            version: 1,
            txn_id: 3,
            endpoint: endpoint as i32,
            name: name.to_owned(),
            values: values
                .iter()
                .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
                .collect(),
        }
    }

    fn serve(svc: &mut DaemonModule, dir: &Path, req: &ModuleRequest) -> ModuleResult {
        let profile = ActiveProfile::no_profile(Vec::new());
        let now = || 1_u64;
        let call = WriteCall {
            state_dir: dir,
            profile: &profile,
            now_ns: &now,
        };
        svc.serve(req, &call)
    }

    fn host() -> String {
        nj_netfilter::rules::allowlist::AllowList::compiled()
            .hosts()
            .first()
            .cloned()
            .unwrap_or_default()
    }

    #[test]
    fn a_grant_for_an_allow_listed_host_adds_one_rule_per_address() -> TestResult {
        let dir = temp_dir("grant")?;
        let applied = Applied::default();
        let mut svc = service(&dir, true, &applied);
        let host = host();
        let h = host.as_str();
        let req = request(
            Endpoint::Firewall,
            DOWNLOAD_ALLOW,
            &[
                ("host", h),
                ("addresses", "93.184.216.34, 2606:2800:220:1::1"),
                ("ttl_s", "120"),
            ],
        );

        let result = serve(&mut svc, &dir, &req);

        assert_eq!(result.status(), ExtStatus::Ok, "{}", result.error_code);
        assert_eq!(result.readback.get("added").map(String::as_str), Some("2"));
        assert_eq!(applied.count(), 2);

        svc.revoke_all();
        assert_eq!(
            applied.count(),
            4,
            "the end of the connection removes both rules"
        );
        Ok(())
    }

    #[test]
    fn bad_grant_requests_are_refused_and_add_no_rule() -> TestResult {
        let dir = temp_dir("bad")?;
        let applied = Applied::default();
        let mut svc = service(&dir, true, &applied);
        let host = host();
        let h = host.as_str();
        let cases: Vec<(Vec<(&str, &str)>, &str)> = vec![
            (
                vec![("host", "example.com"), ("addresses", "93.184.216.34")],
                "host_not_allowed",
            ),
            (
                vec![("host", h), ("addresses", "10.0.0.1")],
                "address_not_public",
            ),
            (vec![("host", h), ("addresses", "not-an-ip")], "bad_address"),
            (vec![("host", h), ("addresses", " , ")], "no_addresses"),
            (vec![("host", h)], "no_addresses"),
            (vec![("addresses", "93.184.216.34")], "no_host"),
            (
                vec![("host", h), ("addresses", "93.184.216.34"), ("ttl_s", "0")],
                "bad_ttl",
            ),
            (
                vec![
                    ("host", h),
                    ("addresses", "93.184.216.34"),
                    ("ttl_s", "3601"),
                ],
                "bad_ttl",
            ),
            (
                vec![("host", h), ("addresses", "93.184.216.34"), ("port", "80")],
                "key_not_allowed",
            ),
        ];
        for (values, code) in cases {
            let result = serve(
                &mut svc,
                &dir,
                &request(Endpoint::Firewall, DOWNLOAD_ALLOW, &values),
            );
            assert_eq!(result.error_code, code, "{values:?}");
            assert_ne!(result.status(), ExtStatus::Ok);
        }
        let unknown = serve(
            &mut svc,
            &dir,
            &request(Endpoint::Firewall, "open_all", &[]),
        );
        assert_eq!(unknown.error_code, "unknown_name");
        assert_eq!(applied.count(), 0);
        Ok(())
    }

    #[test]
    fn without_the_boot_module_a_grant_is_unsupported() -> TestResult {
        let dir = temp_dir("nomodule")?;
        let applied = Applied::default();
        let mut svc = service(&dir, false, &applied);
        let host = host();
        let h = host.as_str();
        let req = request(
            Endpoint::Firewall,
            DOWNLOAD_ALLOW,
            &[("host", h), ("addresses", "93.184.216.34")],
        );

        let result = serve(&mut svc, &dir, &req);

        assert_eq!(result.status(), ExtStatus::Unsupported);
        assert_eq!(result.error_code, "no_module");
        assert_eq!(applied.count(), 0);
        Ok(())
    }

    #[test]
    fn without_an_app_user_every_grant_is_refused() -> TestResult {
        let dir = temp_dir("nouser")?;
        let mut svc = DaemonModule::new(dir.clone(), None);
        let req = request(Endpoint::Firewall, DOWNLOAD_REVOKE, &[]);

        let result = serve(&mut svc, &dir, &req);

        assert_eq!(result.error_code, "no_app_user");
        svc.revoke_all();
        Ok(())
    }

    #[test]
    fn an_overlay_without_the_boot_module_writes_nothing() -> TestResult {
        let dir = temp_dir("overlay")?;
        let mut svc = DaemonModule::new(dir.join("no-module"), None);
        let req = request(Endpoint::Overlay, "gps_conf", &[("SUPL_HOST", "")]);

        let result = serve(&mut svc, &dir, &req);

        assert_eq!(result.status(), ExtStatus::Unsupported);
        assert_eq!(result.error_code, "no_module");
        assert!(!dir.join("overlay").exists());
        Ok(())
    }

    #[test]
    fn the_system_update_action_reports_and_clears_the_flag() -> TestResult {
        let dir = temp_dir("update")?;
        let mut svc = DaemonModule::new(dir.join("no-module"), None);
        let flag = dir.join(SYSTEM_UPDATE_FILE);

        let none = serve(
            &mut svc,
            &dir,
            &request(Endpoint::Action, SYSTEM_UPDATE, &[]),
        );
        assert_eq!(none.readback.get("pending").map(String::as_str), Some("no"));

        std::fs::write(&flag, "old=a/b:1\nnew=a/b:2\ndetected_at=17\nother=x\n")?;
        let pending = serve(
            &mut svc,
            &dir,
            &request(Endpoint::Action, SYSTEM_UPDATE, &[]),
        );
        assert_eq!(
            pending.readback.get("pending").map(String::as_str),
            Some("yes")
        );
        assert_eq!(
            pending.readback.get("old").map(String::as_str),
            Some("a/b:1")
        );
        assert_eq!(
            pending.readback.get("new").map(String::as_str),
            Some("a/b:2")
        );
        assert!(!pending.readback.contains_key("other"));

        let bad = serve(
            &mut svc,
            &dir,
            &request(Endpoint::Action, SYSTEM_UPDATE, &[("checked", "no")]),
        );
        assert_eq!(bad.error_code, "bad_value");
        assert!(flag.exists());

        let checked = serve(
            &mut svc,
            &dir,
            &request(Endpoint::Action, SYSTEM_UPDATE, &[("checked", "yes")]),
        );
        assert_eq!(checked.status(), ExtStatus::Ok);
        assert_eq!(
            checked.readback.get("pending").map(String::as_str),
            Some("no")
        );
        assert!(!flag.exists());

        let other = serve(&mut svc, &dir, &request(Endpoint::Action, "reboot", &[]));
        assert_eq!(other.error_code, "unknown_name");
        Ok(())
    }

    #[test]
    fn addresses_parse_like_the_standard_forms() {
        assert_eq!(
            parse_ip("93.184.216.34"),
            Some(IpAddress::V4([93, 184, 216, 34]))
        );
        assert_eq!(
            parse_ip("2606:2800:220:1:0:0:0:1"),
            Some(IpAddress::V6([0x2606, 0x2800, 0x220, 1, 0, 0, 0, 1]))
        );
        assert_eq!(
            parse_ip("2606:2800:220:1::1"),
            Some(IpAddress::V6([0x2606, 0x2800, 0x220, 1, 0, 0, 0, 1]))
        );
        assert_eq!(
            parse_ip("::1"),
            Some(IpAddress::V6([0, 0, 0, 0, 0, 0, 0, 1]))
        );
        assert_eq!(
            parse_ip("fe80::"),
            Some(IpAddress::V6([0xfe80, 0, 0, 0, 0, 0, 0, 0]))
        );
        for bad in [
            "",
            "1.2.3",
            "1.2.3.4.5",
            "256.1.1.1",
            "01.2.3.4",
            "1.2.3.-4",
            "1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8:9",
            "1::2::3",
            "1:2:3:4:5:6:7:8::",
            "12345::1",
            "g::1",
            "fe80::1%wlan0",
        ] {
            assert_eq!(parse_ip(bad), None, "{bad}");
        }
    }

    #[test]
    fn profile_gps_conf_entries_become_overlay_files_in_order() {
        let files = conf_files(&[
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
        ]);
        assert_eq!(files.len(), 2);
        assert_eq!(files.first().map(|f| f.role), Some(ConfRole::HalGps));
        assert_eq!(
            files.get(1).map(|f| f.path.as_str()),
            Some("/odm/etc/izat.conf")
        );
    }
}
