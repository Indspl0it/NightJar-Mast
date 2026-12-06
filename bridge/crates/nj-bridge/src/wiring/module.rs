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
//! * `ENDPOINT_ACTION` with the name `system_update` reports the system update that the boot
//!   module found (the `ota-detected` file: old and new build fingerprint). The value
//!   `checked=yes` removes the file after the app checked its settings again.
//!
//! Any other endpoint number, also the number of the removed firewall endpoint, gets the answer
//! `unknown_endpoint`. The app has no download grant and no traffic log: the boot module holds
//! the chains `njmast_out` and `njmast_tel` only.
//!
//! At start, [`daemon_service`] flushes the chains of older module versions where it finds them
//! ([`flush_legacy_chains`]), so that a phone that still has an older module does not lock the app
//! out. The module itself deletes those chains at its next install or check.
//!
//! The firewall command of the start-up flush runs with a fixed argument vector through the
//! guarded runner and the writer key. Nothing here opens a socket.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use nj_exec::command::FixedCommand;
use nj_ipc::session::EXT_RESULT_VERSION;
use nj_netfilter::rules::ManagedChain;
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

/// The name of the system update action.
pub(crate) const SYSTEM_UPDATE: &str = "system_update";

/// What the IPC handler needs from the module endpoints.
pub(crate) trait ModuleService: Send {
    /// Serves one module request. The writer call gives the state folder, the profile and the
    /// clock.
    fn serve(&mut self, request: &ModuleRequest, call: &WriteCall<'_>) -> ModuleResult;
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

/// The module endpoints of the daemon.
pub(crate) struct DaemonModule {
    /// The boot module folder.
    module_dir: PathBuf,
}

impl DaemonModule {
    pub(crate) fn new(module_dir: PathBuf) -> Self {
        Self { module_dir }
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
            Endpoint::Action => self.action(request, call.state_dir),
            Endpoint::Unspecified => result(
                request,
                ExtStatus::Unsupported,
                "unknown_endpoint",
                module_installed(&self.module_dir),
            ),
        }
    }
}

/// The module service of the daemon: the real boot module folder. At start it flushes the chains
/// of older module versions, where the writer key is available.
#[cfg(unix)]
pub(crate) fn daemon_service() -> Box<dyn ModuleService> {
    let runner = nj_exec::Runner::new(nj_exec::SystemBackend);
    match nj_writer::firewall::KeyedFirewallRunner::keyed(runner) {
        Some(mut port) => flush_legacy_chains(&mut port),
        None => log::warn!("chains of older module versions are not looked up: no writer key"),
    }
    Box::new(DaemonModule::new(PathBuf::from(MODULE_DIR)))
}

/// Flushes the chains of older module versions ([`ManagedChain::LEGACY_NAMES`]) in both IP
/// families. An older module made a lock chain for the app and a traffic log chain. Flushing the
/// lock chain removes the rejects that it holds, so an app of this version is not locked out by an
/// older module. The chains stay until the module deletes them. A chain that is not there is
/// skipped. Each failure is logged and does not stop the next chain.
#[cfg_attr(not(unix), allow(dead_code))]
pub(crate) fn flush_legacy_chains<P: FirewallPort>(port: &mut P) {
    use nj_exec::command::{IpFamily, IptablesOp};
    use nj_exec::fields::NjChain;

    for family in [IpFamily::V4, IpFamily::V6] {
        for name in ManagedChain::LEGACY_NAMES {
            let Ok(chain) = NjChain::new(name) else {
                continue;
            };
            let command = |op| FixedCommand::Iptables {
                family,
                chain: chain.clone(),
                op,
            };
            match port.check(&command(IptablesOp::List)) {
                Ok(true) => {}
                Ok(false) => continue,
                Err(err) => {
                    log::warn!("a chain of an older module version was not looked up: {}", err.0);
                    continue;
                }
            }
            match port.run_mutating(&command(IptablesOp::Flush)) {
                Ok(()) => log::info!("a chain of an older module version flushed ({family:?})"),
                Err(err) => {
                    log::warn!("a chain of an older module version was not flushed: {}", err.0)
                }
            }
        }
    }
}

/// A host without the process backend: overlays and the action still work.
#[cfg(not(unix))]
pub(crate) fn daemon_service() -> Box<dyn ModuleService> {
    Box::new(DaemonModule::new(PathBuf::from(MODULE_DIR)))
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

    use nj_exec::command::{IpFamily, IptablesOp};
    use nj_profile::ActiveProfile;

    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    /// A port that lists a chain as present for the (family, chain name) pairs in `present`, and
    /// records every flush.
    struct LegacyPort {
        present: Vec<(IpFamily, &'static str)>,
        flushed: Vec<(IpFamily, String)>,
        fail_check: bool,
        fail_flush: bool,
    }

    impl LegacyPort {
        fn new(present: Vec<(IpFamily, &'static str)>) -> Self {
            Self {
                present,
                flushed: Vec::new(),
                fail_check: false,
                fail_flush: false,
            }
        }
    }

    impl FirewallPort for LegacyPort {
        fn check(&mut self, command: &FixedCommand) -> Result<bool, nj_writer::system::PortFailure> {
            if self.fail_check {
                return Err(nj_writer::system::PortFailure("the check failed"));
            }
            match command {
                FixedCommand::Iptables { family, chain, .. } => Ok(self
                    .present
                    .iter()
                    .any(|(f, name)| f == family && *name == chain.as_str())),
                _ => Ok(false),
            }
        }

        fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), nj_writer::system::PortFailure> {
            if self.fail_flush {
                return Err(nj_writer::system::PortFailure("the flush failed"));
            }
            if let FixedCommand::Iptables { family, chain, op } = command {
                assert_eq!(*op, IptablesOp::Flush, "only a flush may run");
                self.flushed.push((*family, chain.as_str().to_owned()));
            }
            Ok(())
        }
    }

    #[test]
    fn chains_of_older_versions_are_flushed_where_they_exist() {
        let mut port = LegacyPort::new(vec![
            (IpFamily::V4, "njmast_app_allow"),
            (IpFamily::V4, "njmast_obs"),
            (IpFamily::V6, "njmast_obs"),
            // A chain of this version is never flushed here.
            (IpFamily::V4, "njmast_tel"),
        ]);

        flush_legacy_chains(&mut port);

        assert_eq!(
            port.flushed,
            vec![
                (IpFamily::V4, "njmast_app_allow".to_owned()),
                (IpFamily::V4, "njmast_obs".to_owned()),
                (IpFamily::V6, "njmast_obs".to_owned()),
            ]
        );
    }

    #[test]
    fn a_phone_without_older_chains_runs_no_command() {
        let mut port = LegacyPort::new(Vec::new());

        flush_legacy_chains(&mut port);

        assert!(port.flushed.is_empty());
    }

    #[test]
    fn a_failed_look_up_or_flush_does_not_stop_the_start() {
        let mut port = LegacyPort::new(vec![(IpFamily::V4, "njmast_obs")]);
        port.fail_check = true;
        flush_legacy_chains(&mut port);
        assert!(port.flushed.is_empty());

        let mut port = LegacyPort::new(vec![(IpFamily::V4, "njmast_obs"), (IpFamily::V6, "njmast_obs")]);
        port.fail_flush = true;
        flush_legacy_chains(&mut port);
        assert!(port.flushed.is_empty());
    }

    fn temp_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let n = NEXT.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("nj-module-{tag}-{}-{n}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    fn request(endpoint: i32, name: &str, values: &[(&str, &str)]) -> ModuleRequest {
        ModuleRequest {
            request_id: 9,
            version: 1,
            txn_id: 3,
            endpoint,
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

    #[test]
    fn the_removed_firewall_endpoint_and_other_numbers_are_unknown_endpoints() -> TestResult {
        let dir = temp_dir("endpoint")?;
        let mut svc = DaemonModule::new(dir.join("no-module"));
        // 2 was the number of the download grant endpoint.
        for number in [0, 2, 4, -1, i32::MAX] {
            let result = serve(&mut svc, &dir, &request(number, "download_allow", &[]));
            assert_eq!(result.status(), ExtStatus::Unsupported, "endpoint {number}");
            assert_eq!(result.error_code, "unknown_endpoint", "endpoint {number}");
            assert!(!result.module_present);
            assert_eq!(result.request_id, 9);
        }
        Ok(())
    }

    #[test]
    fn an_overlay_without_the_boot_module_writes_nothing() -> TestResult {
        let dir = temp_dir("overlay")?;
        let mut svc = DaemonModule::new(dir.join("no-module"));
        let req = request(Endpoint::Overlay as i32, "gps_conf", &[("SUPL_HOST", "")]);

        let result = serve(&mut svc, &dir, &req);

        assert_eq!(result.status(), ExtStatus::Unsupported);
        assert_eq!(result.error_code, "no_module");
        assert!(!dir.join("overlay").exists());
        Ok(())
    }

    #[test]
    fn the_system_update_action_reports_and_clears_the_flag() -> TestResult {
        let dir = temp_dir("update")?;
        let mut svc = DaemonModule::new(dir.join("no-module"));
        let flag = dir.join(SYSTEM_UPDATE_FILE);
        let action = Endpoint::Action as i32;

        let none = serve(&mut svc, &dir, &request(action, SYSTEM_UPDATE, &[]));
        assert_eq!(none.readback.get("pending").map(String::as_str), Some("no"));

        std::fs::write(&flag, "old=a/b:1\nnew=a/b:2\ndetected_at=17\nother=x\n")?;
        let pending = serve(&mut svc, &dir, &request(action, SYSTEM_UPDATE, &[]));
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
            &request(action, SYSTEM_UPDATE, &[("checked", "no")]),
        );
        assert_eq!(bad.error_code, "bad_value");
        assert!(flag.exists());

        let checked = serve(
            &mut svc,
            &dir,
            &request(action, SYSTEM_UPDATE, &[("checked", "yes")]),
        );
        assert_eq!(checked.status(), ExtStatus::Ok);
        assert_eq!(
            checked.readback.get("pending").map(String::as_str),
            Some("no")
        );
        assert!(!flag.exists());

        let other = serve(&mut svc, &dir, &request(action, "reboot", &[]));
        assert_eq!(other.error_code, "unknown_name");
        Ok(())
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
