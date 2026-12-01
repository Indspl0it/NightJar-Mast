//! Wiring of the system command executor of the guarded writer.
//!
//! The executor adds no transport, decoder, normalizer or sink, so [`register`] adds nothing to
//! the registry. The guarded writer ([`super::wiring_writer`]) sends the network type target to
//! the executor that [`open_system`] makes. The fixed commands run through the `nj-exec` runner
//! with the real process backend, with no shell, a 10 s time limit and capped output.
//!
//! The executor takes the one writer key of the process, which it shares with the QMI executor.
//! The key stays inside the guarded writer crate.

use std::path::{Path, PathBuf};

use nj_proto::v1::{ExtStatus, SystemCommand, SystemCommandResult};
#[cfg(unix)]
use nj_writer::system::KeyedRunner;
use nj_writer::efs2::ExecEnv;
use nj_writer::log::MutationLog;
use nj_writer::system::{DeviceState, ModuleState, SystemExecutor};

use super::Registry;
use crate::uninstall::MODULE_DIR;

/// The executor adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// Runs one `SystemCommand` of the app. The request is checked first: a refused request never
/// needs the writer key. With no key or no process backend, a valid request is answered with
/// `error_code` `no_writer_key` and nothing runs.
///
/// A state-changing command is recorded in the mutation log in `state_dir`: the prior state is
/// read first, a pending line is written before the change, and the line closes after the
/// read-back. Switch-off and Restore everything put the prior state back. When the log does not
/// open, the command still runs and the answer says that the old value is not saved.
pub(crate) fn run_system_command(request: &SystemCommand, state_dir: &Path) -> SystemCommandResult {
    let fixed = match nj_writer::syscmd::plan(request) {
        Ok(fixed) => fixed,
        Err(refusal) => return nj_writer::syscmd::refusal_result(request, refusal),
    };
    match open_system() {
        Some(mut executor) => match MutationLog::open(state_dir) {
            Ok(mut log) => executor.run_recorded_system_command(request, &mut log, &BoottimeEnv),
            Err(err) => {
                log::warn!("system command runs without a saved old value, the mutation log did not open: {err}");
                let mut result = executor.run_system_command(request);
                // Only a command that changes something has an old value to save.
                result.old_value_not_saved = matches!(fixed.effect(), nj_exec::Effect::Mutating);
                result
            }
        },
        None => SystemCommandResult {
            request_id: request.request_id,
            version: nj_writer::syscmd::RESULT_VERSION,
            status: ExtStatus::Error as i32,
            error_code: "no_writer_key".to_owned(),
            ..SystemCommandResult::default()
        },
    }
}

/// The clock of the mutation log: `CLOCK_BOOTTIME`.
struct BoottimeEnv;

impl ExecEnv for BoottimeEnv {
    fn now_ns(&self) -> u64 {
        u64::try_from(nj_remoteproc::boottime_ns()).unwrap_or(0)
    }
}

/// The device state of the daemon: the boot module folder.
pub(crate) struct DaemonDeviceState {
    /// The folder of the boot module.
    module_dir: PathBuf,
}

impl DaemonDeviceState {
    /// A state reader over the real device.
    pub(crate) fn new() -> Self {
        Self { module_dir: PathBuf::from(MODULE_DIR) }
    }

    /// A state reader over another module folder (tests).
    #[cfg(test)]
    fn with_dir(module_dir: PathBuf) -> Self {
        Self { module_dir }
    }
}

impl DeviceState for DaemonDeviceState {
    /// A module that is disabled or marked for removal counts as absent, the same as for the
    /// health board ([`super::wiring_module::module_installed`]).
    fn module_state(&mut self) -> Option<ModuleState> {
        match self.module_dir.try_exists() {
            Ok(true) => Some(if super::wiring_module::module_installed(&self.module_dir) {
                ModuleState::Present
            } else {
                ModuleState::Absent
            }),
            Ok(false) => Some(ModuleState::Absent),
            Err(_) => {
                log::warn!("exec: module folder state unreadable");
                None
            }
        }
    }
}

/// The system command port of the daemon.
#[cfg(unix)]
pub(crate) type DaemonSystemPort =
    KeyedRunner<nj_exec::SystemBackend, nj_exec::SystemClock, DaemonDeviceState>;

/// The system command executor of the daemon, or `None` when the writer key is not available.
#[cfg(unix)]
pub(crate) fn open_system() -> Option<SystemExecutor<DaemonSystemPort>> {
    let runner = nj_exec::Runner::new(nj_exec::SystemBackend);
    SystemExecutor::with_runner(runner, DaemonDeviceState::new())
}

/// The system command port on a host without the process backend: every call fails.
#[cfg(not(unix))]
pub(crate) struct DaemonSystemPort;

#[cfg(not(unix))]
impl nj_writer::system::SystemPort for DaemonSystemPort {
    fn read_network_types(
        &mut self,
        _sub: nj_exec::SimSlot,
    ) -> Result<nj_exec::NetworkTypeBitmask, nj_writer::system::PortFailure> {
        Err(nj_writer::system::PortFailure("no process backend on this host"))
    }

    fn run_mutating(
        &mut self,
        _command: &nj_exec::FixedCommand,
    ) -> Result<(), nj_writer::system::PortFailure> {
        Err(nj_writer::system::PortFailure("no process backend on this host"))
    }
}

/// No system command executor on a host without the process backend.
#[cfg(not(unix))]
pub(crate) fn open_system() -> Option<SystemExecutor<DaemonSystemPort>> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn prop_request(txn_id: u64, key: &str) -> SystemCommand {
        use nj_proto::v1::system_command::{Command, SetNightjarProp};
        SystemCommand {
            request_id: 8,
            version: 1,
            txn_id,
            command: Some(Command::SetNightjarProp(SetNightjarProp {
                key: key.to_owned(),
                value: "1".to_owned(),
            })),
        }
    }

    #[test]
    fn a_property_request_without_a_transaction_is_refused_before_the_key_is_needed() {
        let result = run_system_command(
            &prop_request(0, "persist.nightjar.mast.hook.disabled"),
            Path::new("unused"),
        );
        assert_eq!(result.status, ExtStatus::Refused as i32);
        assert_eq!(result.error_code, "no_txn");
        assert_eq!(result.request_id, 8);
    }

    #[test]
    fn a_property_outside_the_allow_list_is_refused() {
        let result = run_system_command(&prop_request(3, "ro.build.fingerprint"), Path::new("unused"));
        assert_eq!(result.status, ExtStatus::Refused as i32);
        assert_eq!(result.error_code, "invalid_property_key");
    }

    #[test]
    fn a_disabled_or_remove_marked_module_counts_as_absent_for_the_executor() {
        let dir = std::env::temp_dir().join(format!("nj-exec-module-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("module.prop"), "id=nightjar_mast
").unwrap();
        let mut state = DaemonDeviceState::with_dir(dir.clone());
        assert_eq!(state.module_state(), Some(ModuleState::Present));
        std::fs::write(dir.join("disable"), "").unwrap();
        assert_eq!(state.module_state(), Some(ModuleState::Absent));
        std::fs::remove_file(dir.join("disable")).unwrap();
        std::fs::write(dir.join("remove"), "").unwrap();
        assert_eq!(state.module_state(), Some(ModuleState::Absent));
        let _ = std::fs::remove_dir_all(&dir);
        assert_eq!(state.module_state(), Some(ModuleState::Absent));
    }

    #[test]
    fn the_executor_adds_no_registry_entry() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty());
        assert!(registry.transports().is_empty());
        assert!(registry.decoders().is_empty());
    }
}
