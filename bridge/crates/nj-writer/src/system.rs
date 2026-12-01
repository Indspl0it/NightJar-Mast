//! The system command executor: allowed network types through the gate.
//!
//! [`SystemExecutor::execute`] takes a raw `WriteRequest`, runs the gate itself
//! ([`gate::check`]) and only then runs a fixed command. One target comes here:
//!
//! * `network_type`: the allowed network types of the user reason of one SIM, set with
//!   `cmd phone set-allowed-network-types-for-users` and read with the matching get command.
//!   Only the user reason exists as a fixed command, so every other reason is refused.
//!
//! The sequence is the same as for a QMI write:
//!
//! 1. Read the prior value. When it cannot be read, the command still runs and the answer says
//!    that the old value is not saved.
//! 2. Compare it with `expect_prev`. A mismatch gives `REFUSED_PREV_MISMATCH`. A request that
//!    names no exact value skips the comparison.
//! 3. Append a `pending` mutation log line (synced to disk). When the line cannot be written,
//!    the command still runs and the answer says that the old value is not saved.
//! 4. Run the fixed command, then read the value back. Equal to the new value: `verified`,
//!    `WRITTEN`. Otherwise answer `IO_ERROR`. A failed change is reported, not repaired: nothing
//!    is set back, and the entry stays `pending` for restore-all.
//!
//! Values in `expect_prev`, the mutation log and the read-back:
//!
//! * network types: the bitmask as 8 bytes, little endian. The new value is the bitmask in the
//!   target; the request `bytes` must be empty.
//!
//! The writer key: [`SystemExecutor::with_runner`] takes the one writer key of the process,
//! which the QMI executor shares ([`writer_key`]). The key never leaves this crate. Without it no
//! command that changes device state can run.

use std::sync::OnceLock;

use nj_exec::{
    Clock, CommandOutput, ContentUpdate, Effect, ExecBackend, ExecError, FixedCommand,
    NetworkTypeBitmask, NightjarPropKey, NightjarPropValue, PackageAction, PackageName,
    RootBinderMessage, Runner, SettingKey, SettingNamespace, SettingValue, SimSlot, SystemClock,
    parse_allowed_network_types,
};
use nj_proto::v1::write_request::network_type_target::Reason;
use nj_proto::v1::write_request::{ExpectPrev, Target};
use nj_proto::v1::write_result::Status;
use nj_proto::v1::{WriteRequest, WriteResult};
use nj_qmi::WriterKey;

use crate::efs2::{ExecEnv, RevertOutcome, close_entry, open_entry, result, unsaved_unless};
use crate::gate::{self, GateContext, MutationKind};
use crate::log::MutationLog;
use crate::log::entry::{Entry, EntryState, Value};

/// The mutation log target prefix of a network type change; the SIM slot follows.
pub const NETWORK_TYPE_TARGET_PREFIX: &str = "network_type:sim";

/// The one writer key of the process, claimed at the first use.
static WRITER_KEY: OnceLock<Option<WriterKey>> = OnceLock::new();

/// The writer key of the process. The QMI executor and the system command executor share it.
/// `None` when it was claimed outside this crate's holder, which leaves every write that needs
/// it refused.
pub(crate) fn writer_key() -> Option<&'static WriterKey> {
    WRITER_KEY
        .get_or_init(crate::gate::key::claim_writer_key)
        .as_ref()
}

/// Why a system command port failed. A fixed text without command output.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PortFailure(pub &'static str);

/// Whether the NightJar boot module is installed, as the device shows it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ModuleState {
    /// The module folder does not exist.
    Absent,
    /// The module folder exists.
    Present,
}

/// What the executor needs from the device.
pub trait SystemPort {
    /// The state of the boot module, or `None` when it cannot be read. The default is for a port
    /// that cannot tell.
    fn module_state(&mut self) -> Option<ModuleState> {
        None
    }

    /// The allowed network types of the user reason of `sub`.
    ///
    /// # Errors
    /// A [`PortFailure`] when the read did not run or its output is not a valid bitmask.
    fn read_network_types(&mut self, sub: SimSlot) -> Result<NetworkTypeBitmask, PortFailure>;

    /// Runs one fixed command that changes device state and waits for it.
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run or did not exit with code 0.
    fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure>;

    /// Runs one fixed command and gives its output: a read-only command through the plain
    /// runner, a command that changes state through the writer key.
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run. The default is for a port that cannot
    /// give output.
    fn run_for_output(&mut self, _command: &FixedCommand) -> Result<CommandOutput, PortFailure> {
        Err(PortFailure("this port gives no command output"))
    }

    /// Clears every hook kill switch property under the hook prefix (the per-hook ones
    /// included) and sends the property change notice after each write.
    ///
    /// # Errors
    /// A [`PortFailure`] when the properties could not be listed, or when one clear failed. The
    /// default is for a port that cannot run commands.
    fn reset_hook_kill_switches(&mut self) -> Result<usize, PortFailure> {
        Err(PortFailure("this port cannot reset the hook kill switches"))
    }
}

/// The device state that the runner cannot read with a fixed command.
pub trait DeviceState {
    /// The state of the boot module, or `None` when it cannot be read.
    fn module_state(&mut self) -> Option<ModuleState> {
        None
    }
}

/// A runner with the writer key. Only [`SystemExecutor::with_runner`] makes one.
pub struct KeyedRunner<B: ExecBackend, C: Clock, S: DeviceState> {
    runner: Runner<B, C>,
    state: S,
    key: &'static WriterKey,
}

impl<B: ExecBackend, C: Clock, S: DeviceState> SystemPort for KeyedRunner<B, C, S> {
    fn module_state(&mut self) -> Option<ModuleState> {
        self.state.module_state()
    }

    fn read_network_types(&mut self, sub: SimSlot) -> Result<NetworkTypeBitmask, PortFailure> {
        let output = self
            .runner
            .run(&FixedCommand::GetAllowedNetworkTypes { sub })
            .map_err(|err| {
                log::warn!("system port: the network type read failed: {err}");
                PortFailure(err.reason())
            })?;
        parse_allowed_network_types(&output)
            .ok_or(PortFailure("the network type read gave no valid bitmask"))
    }

    fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure> {
        let output: Result<CommandOutput, ExecError> = self.runner.run_mutating(command, self.key);
        match output {
            Ok(output) if output.succeeded() => Ok(()),
            Ok(_) => Err(PortFailure("the command did not succeed")),
            Err(err) => {
                log::warn!("system port: the command did not run: {err}");
                Err(PortFailure(err.reason()))
            }
        }
    }

    fn run_for_output(&mut self, command: &FixedCommand) -> Result<CommandOutput, PortFailure> {
        let output = match command.effect() {
            Effect::ReadOnly => self.runner.run(command),
            Effect::Observe | Effect::Mutating => self.runner.run_mutating(command, self.key),
        };
        output.map_err(|err| {
            log::warn!("system port: the command did not run: {err}");
            PortFailure(err.reason())
        })
    }

    fn reset_hook_kill_switches(&mut self) -> Result<usize, PortFailure> {
        let reset = self.runner.reset_hook_kill_switches(self.key);
        if !reset.listed {
            Err(PortFailure("the property list was not read"))
        } else if reset.failed > 0 {
            Err(PortFailure("a kill switch property was not cleared"))
        } else {
            Ok(reset.cleared)
        }
    }
}

/// Runs network type writes through the gate, and reverts them.
pub struct SystemExecutor<P: SystemPort> {
    port: P,
}

impl<B: ExecBackend, S: DeviceState> SystemExecutor<KeyedRunner<B, SystemClock, S>> {
    /// An executor over a real runner. It takes the writer key of the process; `None` when the
    /// key is not available, which leaves every system command write refused.
    pub fn with_runner(runner: Runner<B, SystemClock>, state: S) -> Option<Self> {
        let key = writer_key()?;
        Some(Self {
            port: KeyedRunner { runner, state, key },
        })
    }
}

/// The checked new value of a request: the allowed network types of one SIM.
struct Planned {
    sub: SimSlot,
    bitmask: NetworkTypeBitmask,
}

/// The allowed network types, as a value the executor can set and compare.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Setting(NetworkTypeBitmask);

impl Setting {
    fn value(self) -> Value {
        Value::Bytes(u64::from(self.0.bits()).to_le_bytes().to_vec())
    }
}

fn network_types_from(bytes: &[u8]) -> Option<NetworkTypeBitmask> {
    let raw: [u8; 8] = bytes.try_into().ok()?;
    NetworkTypeBitmask::new(u64::from_le_bytes(raw)).ok()
}

impl<P: SystemPort> SystemExecutor<P> {
    /// An executor over any [`SystemPort`]. Only a [`KeyedRunner`] can change the device, and
    /// only [`SystemExecutor::with_runner`] makes one, so this is for tests with a fake device.
    pub fn new(port: P) -> Self {
        Self { port }
    }

    /// Runs one root binder helper request that puts back a framework setting the app changed,
    /// for the clean-up after the app is uninstalled ([`FixedCommand::RootBinderRevert`]). The
    /// framework revert store is its record, so it writes no mutation log line.
    ///
    /// # Errors
    /// A [`PortFailure`] when the helper did not run or did not exit with code 0.
    pub fn root_binder_revert(&mut self, message: RootBinderMessage) -> Result<(), PortFailure> {
        self.port
            .run_mutating(&FixedCommand::RootBinderRevert { message })
    }

    /// Enables `package` for user 0 again ([`FixedCommand::PackageEnable`]), for the clean-up
    /// after the app is uninstalled: the app disables OEM log upload packages through its root
    /// shell, which the mutation log does not record. Enabling only puts a package back. No
    /// mutation log line is written: the clean-up deletes the log after.
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run or did not exit with code 0.
    pub fn enable_package(&mut self, package: PackageName) -> Result<(), PortFailure> {
        self.port.run_mutating(&FixedCommand::PackageEnable {
            package,
            action: PackageAction::Enable,
        })
    }

    /// Clears the `persist.nightjar.mast.*` property `key` ([`FixedCommand::SetNightjarProp`] with an
    /// empty value), for the clean-up after the app is uninstalled: the kill switches of the hook
    /// stay in the property area after the app is gone. Clearing a property that is not set
    /// changes nothing. No mutation log line is written: the clean-up deletes the log after.
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run or did not exit with code 0.
    pub fn clear_nightjar_prop(&mut self, key: NightjarPropKey) -> Result<(), PortFailure> {
        let empty =
            NightjarPropValue::new("").map_err(|_| PortFailure("the empty value was refused"))?;
        self.port
            .run_mutating(&FixedCommand::SetNightjarProp { key, value: empty })
    }

    /// Clears every hook kill switch property, the per-hook ones included, and sends the
    /// property change notice after each write. Returns how many were set. No mutation log line
    /// is written: a kill switch is not a modem item, and the uninstall clean-up deletes the log.
    ///
    /// # Errors
    /// A [`PortFailure`] when the list was not read or a clear failed.
    pub fn reset_hook_kill_switches(&mut self) -> Result<usize, PortFailure> {
        self.port.reset_hook_kill_switches()
    }

    /// Puts an Android setting back to `value`, or deletes it when `value` is `None`
    /// ([`FixedCommand::SettingPut`]), for the clean-up after the app is uninstalled: the app
    /// changes some settings through its root shell, which the mutation log does not record. No
    /// mutation log line is written: the clean-up deletes the log after.
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run or did not exit with code 0.
    pub fn restore_setting(
        &mut self,
        namespace: SettingNamespace,
        key: SettingKey,
        value: Option<SettingValue>,
    ) -> Result<(), PortFailure> {
        self.port.run_mutating(&FixedCommand::SettingPut {
            namespace,
            key,
            value,
        })
    }

    /// Puts back the integer columns of one row of an OEM provider ([`FixedCommand::ContentUpdate`]),
    /// for the clean-up after the app is uninstalled. No mutation log line is written: the
    /// clean-up deletes the log after.
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run or did not exit with code 0.
    pub fn restore_content(&mut self, update: ContentUpdate) -> Result<(), PortFailure> {
        self.port
            .run_mutating(&FixedCommand::ContentUpdate { update })
    }

    /// The port, read-only.
    pub fn port(&self) -> &P {
        &self.port
    }

    /// The port, for tests in other crates that change the fake device between steps.
    #[doc(hidden)]
    pub fn port_mut_for_test(&mut self) -> &mut P {
        &mut self.port
    }

    /// The port, for the system command request.
    pub(crate) fn port_mut(&mut self) -> &mut P {
        &mut self.port
    }

    /// Runs one write request: the gate, then the sequence in the module comment.
    pub fn execute(
        &mut self,
        request: &WriteRequest,
        ctx: &GateContext<'_>,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> WriteResult {
        let approved = match gate::check(request, ctx) {
            Ok(approved) => approved,
            Err(refusal) => {
                log::info!("system write refused: {}", refusal.reason);
                return result(request, refusal.status, None);
            }
        };
        let Some(Planned { sub, bitmask }) = plan(request, approved.kind) else {
            return result(request, Status::RefusedAllowlist, None);
        };
        let prior = match self.port.read_network_types(sub) {
            Ok(prior) => Some(Setting(prior)),
            Err(PortFailure(why)) => {
                log::warn!(
                    "system write: the prior value cannot be read, the write runs anyway: {why}"
                );
                None
            }
        };
        let new = Setting(bitmask);
        if let Some(prior) = prior {
            if !matches_expected(prior, request.expect_prev.as_ref()) {
                return result(request, Status::RefusedPrevMismatch, None);
            }
            if prior == new {
                return result(request, Status::Written, Some(&prior.value()));
            }
        }
        let new_value = new.value();
        let mut open = None;
        if let Some(prior) = prior {
            let entry = Entry {
                txn: request.txn_id,
                ts: env.now_ns(),
                kind: approved.kind,
                target: approved.target,
                prev: prior.value(),
                new: new_value.clone(),
                state: EntryState::Pending,
            };
            match log.append(&entry) {
                Ok(()) => open = Some(entry),
                Err(err) => log::warn!(
                    "system write runs without a saved old value, the mutation log refused the \
                     entry: {err}"
                ),
            }
        }
        let saved = open.is_some();
        let ran = self.apply(new, sub);
        if ran.is_ok() && self.current(sub) == Some(new) {
            if let Some(entry) = open.as_mut() {
                close_entry(log, entry, EntryState::Verified, env);
            }
            return unsaved_unless(result(request, Status::Written, Some(&new_value)), saved);
        }
        if let Err(PortFailure(why)) = ran {
            log::warn!("system write failed: {why}");
        } else {
            log::warn!("system write read back another value");
        }
        // A failed change is reported, not repaired: nothing is set back. The entry stays open, so
        // Restore everything can still put the prior value back.
        let answer = match self.current(sub) {
            Some(now) => result(request, Status::IoError, Some(&now.value())),
            None => result(request, Status::IoError, None),
        };
        unsaved_unless(answer, saved)
    }

    /// Puts back the prior value of the open mutation log entry of `txn` and `target`.
    pub fn revert(
        &mut self,
        txn: u64,
        target: &str,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> RevertOutcome {
        let sub = if let Some(slot) = target.strip_prefix(NETWORK_TYPE_TARGET_PREFIX) {
            let Some(sub) = slot.parse::<u32>().ok().and_then(|s| SimSlot::new(s).ok()) else {
                return RevertOutcome::Refused("the entry SIM slot is not valid");
            };
            sub
        } else if target.starts_with(crate::syscmd::TARGET_PREFIX) {
            return self.revert_system_command(txn, target, log, env);
        } else {
            return RevertOutcome::Refused("the target is not a system command target");
        };
        let mut entry = match open_entry(log, txn, target, MutationKind::NetworkType) {
            Ok(entry) => entry,
            Err(outcome) => return outcome,
        };
        let Value::Bytes(prev) = &entry.prev else {
            return RevertOutcome::Refused("the prior value is absent");
        };
        let Some(bits) = network_types_from(prev) else {
            return RevertOutcome::Refused("the prior value cannot be set with a fixed command");
        };
        let prior = Setting(self.merged_network_types(&entry, bits, sub));
        if self.current(sub) == Some(prior) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            return RevertOutcome::AlreadyPrior { recorded };
        }
        if let Err(PortFailure(why)) = self.apply(prior, sub) {
            log::warn!("system revert failed: {why}");
        }
        if self.current(sub) == Some(prior) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            RevertOutcome::Reverted { recorded }
        } else {
            RevertOutcome::Failed("the prior value is not in place")
        }
    }

    /// The allowed network types to put back for a verified entry. NightJar added and removed
    /// some bits. The put-back removes exactly the bits that NightJar added and sets exactly the
    /// bits that it removed, and keeps every other bit as it is now, so a change that the user or
    /// the carrier made to another bit stays. When the current value is the new value or the
    /// prior value, or cannot be read, the prior value is used as it is.
    fn merged_network_types(
        &mut self,
        entry: &Entry,
        prev: NetworkTypeBitmask,
        sub: SimSlot,
    ) -> NetworkTypeBitmask {
        if entry.state != EntryState::Verified {
            return prev;
        }
        let Value::Bytes(new_bytes) = &entry.new else {
            return prev;
        };
        let Some(new) = network_types_from(new_bytes) else {
            return prev;
        };
        let Ok(now) = self.port.read_network_types(sub) else {
            return prev;
        };
        if now == new || now == prev {
            return prev;
        }
        let added = new.bits() & !prev.bits();
        let removed = prev.bits() & !new.bits();
        let merged = (now.bits() & !added) | removed;
        NetworkTypeBitmask::new(u64::from(merged)).unwrap_or(prev)
    }

    /// The current value of the target of an open entry, in the log value form, for the restore
    /// plan. `None` when the target is not an allowed network types target or cannot be read: an
    /// empty SIM slot fails its read.
    pub fn current_target_value(&mut self, target: &str) -> Option<Value> {
        let slot = target.strip_prefix(NETWORK_TYPE_TARGET_PREFIX)?;
        let sub = SimSlot::new(slot.parse::<u32>().ok()?).ok()?;
        let bits = self.port.read_network_types(sub).ok()?;
        Some(Setting(bits).value())
    }

    /// True when the allowed network types of SIM slot `slot` can be read. An empty slot fails the
    /// read, so this tells the restore whether a SIM is in the slot. It never writes.
    pub fn network_types_readable(&mut self, slot: u32) -> bool {
        SimSlot::new(slot).is_ok_and(|sub| self.port.read_network_types(sub).is_ok())
    }

    /// Runs the fixed command that sets `setting` for the SIM slot `sub`.
    fn apply(&mut self, setting: Setting, sub: SimSlot) -> Result<(), PortFailure> {
        self.port.run_mutating(&FixedCommand::AllowedNetworkTypes {
            sub,
            bitmask: setting.0,
        })
    }

    /// The current allowed network types of the SIM slot `sub`, or `None` when it cannot be read.
    fn current(&mut self, sub: SimSlot) -> Option<Setting> {
        self.port.read_network_types(sub).ok().map(Setting)
    }
}

/// Checks the request fields that the gate does not check, and builds the new value.
fn plan(request: &WriteRequest, kind: MutationKind) -> Option<Planned> {
    if !request.bytes.is_empty() {
        return None;
    }
    match (&request.target, kind) {
        (Some(Target::NetworkType(net)), MutationKind::NetworkType) => {
            // Only the user reason has a fixed command.
            if Reason::try_from(net.reason).ok()? != Reason::User {
                return None;
            }
            let sub = SimSlot::new(u32::try_from(net.sim).ok()?).ok()?;
            let bitmask = NetworkTypeBitmask::new(net.bitmask).ok()?;
            Some(Planned { sub, bitmask })
        }
        _ => None,
    }
}

/// True when `expect` names exactly `prior`, in the value form of the module comment. A request
/// that names no exact value (nothing, "any", or "absent" set to false) matches any prior value.
fn matches_expected(prior: Setting, expect: Option<&ExpectPrev>) -> bool {
    match expect {
        Some(ExpectPrev::PrevBytes(bytes)) => network_types_from(bytes) == Some(prior.0),
        Some(ExpectPrev::Absent(true)) => false,
        None | Some(ExpectPrev::Any(_) | ExpectPrev::Absent(false)) => true,
    }
}

#[cfg(test)]
mod tests {
    use std::cell::Cell;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use nj_profile::ActiveProfile;
    use nj_proto::v1::write_request::NetworkTypeTarget;

    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    /// GSM (bit 15), UMTS (bit 2), LTE (bit 12) and NR (bit 19).
    const WIDE: u64 = 0x0008_9004;
    /// LTE and NR only.
    const LTE_NR: u64 = 0x0008_1000;

    #[test]
    fn uninstall_reverts_run_one_fixed_command_each() -> TestResult {
        let mut executor = SystemExecutor::new(FakePort::default());
        let package = PackageName::new("com.example.logger")?;
        executor.enable_package(package.clone()).map_err(|e| e.0)?;
        let key = SettingKey::new("assisted_gps_enabled")?;
        executor
            .restore_setting(
                SettingNamespace::Global,
                key.clone(),
                Some(SettingValue::new("1")?),
            )
            .map_err(|e| e.0)?;
        assert_eq!(
            executor.port.commands,
            vec![
                FixedCommand::PackageEnable {
                    package,
                    action: PackageAction::Enable,
                },
                FixedCommand::SettingPut {
                    namespace: SettingNamespace::Global,
                    key,
                    value: Some(SettingValue::new("1")?),
                },
            ]
        );
        Ok(())
    }

    #[test]
    fn uninstall_puts_a_provider_row_back_with_one_fixed_command() -> TestResult {
        use nj_exec::{ContentColumn, ContentUri};
        let mut executor = SystemExecutor::new(FakePort::default());
        let update = ContentUpdate::new(
            ContentUri::new("content://com.example.provider/app_info")?,
            vec![(ContentColumn::new("optimize_value")?, 1)],
            ContentColumn::new("pkg_name")?,
            PackageName::new("com.example.app")?,
        )?;
        executor.restore_content(update.clone()).map_err(|e| e.0)?;
        assert_eq!(
            executor.port.commands,
            vec![FixedCommand::ContentUpdate { update }]
        );
        Ok(())
    }

    #[test]
    fn uninstall_clears_a_kill_switch_property() -> TestResult {
        let mut executor = SystemExecutor::new(FakePort::default());
        let key = NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?;
        executor.clear_nightjar_prop(key.clone()).map_err(|e| e.0)?;
        assert_eq!(
            executor.port.commands,
            vec![FixedCommand::SetNightjarProp {
                key,
                value: NightjarPropValue::new("")?,
            },]
        );
        Ok(())
    }

    struct Env {
        now: Cell<u64>,
    }

    impl ExecEnv for Env {
        fn now_ns(&self) -> u64 {
            let now = self.now.get();
            self.now.set(now.saturating_add(1));
            now
        }
    }

    #[derive(Default)]
    struct FakePort {
        types: Option<u64>,
        /// The next sets that answer success but change nothing.
        ignore_sets: usize,
        commands: Vec<FixedCommand>,
    }

    impl SystemPort for FakePort {
        fn read_network_types(&mut self, _: SimSlot) -> Result<NetworkTypeBitmask, PortFailure> {
            let bits = self.types.ok_or(PortFailure("no value"))?;
            NetworkTypeBitmask::new(bits).map_err(|_| PortFailure("bad value"))
        }

        fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure> {
            self.commands.push(command.clone());
            if self.ignore_sets > 0 {
                self.ignore_sets = self.ignore_sets.saturating_sub(1);
                return Ok(());
            }
            match command {
                FixedCommand::AllowedNetworkTypes { bitmask, .. } => {
                    self.types = Some(u64::from(bitmask.bits()));
                    Ok(())
                }
                // The clean-up commands change nothing the fake reads back.
                FixedCommand::PackageEnable { .. }
                | FixedCommand::SettingPut { .. }
                | FixedCommand::ContentUpdate { .. }
                | FixedCommand::SetNightjarProp { .. } => Ok(()),
                _ => Err(PortFailure("not a fake command")),
            }
        }
    }

    fn state_dir() -> Result<PathBuf, std::io::Error> {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("nj-writer-system-{}-{n}", std::process::id()));
        if dir.exists() {
            std::fs::remove_dir_all(&dir)?;
        }
        std::fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    fn request(target: Target, prev: Vec<u8>) -> WriteRequest {
        WriteRequest {
            txn_id: 7,
            action_id: String::from("test_action"),
            target: Some(target),
            bytes: Vec::new(),
            unlink: false,
            expect_prev: Some(ExpectPrev::PrevBytes(prev)),
            request_id: 42,
        }
    }

    fn net_request(bitmask: u64, prev: u64, reason: Reason) -> WriteRequest {
        let target = Target::NetworkType(NetworkTypeTarget {
            sim: 0,
            bitmask,
            reason: reason as i32,
        });
        request(target, prev.to_le_bytes().to_vec())
    }

    struct Rig {
        executor: SystemExecutor<FakePort>,
        log: MutationLog,
        profile: ActiveProfile,
    }

    impl Rig {
        fn new(port: FakePort) -> Result<Self, Box<dyn std::error::Error>> {
            Ok(Self {
                executor: SystemExecutor::new(port),
                log: MutationLog::open(&state_dir()?)?,
                profile: ActiveProfile::no_profile(Vec::new()),
            })
        }

        fn run(&mut self, request: &WriteRequest, env: &Env) -> Status {
            let ctx = GateContext {
                profile: &self.profile,
                research_on: false,
            };
            self.executor
                .execute(request, &ctx, &mut self.log, env)
                .status()
        }

        fn write(&mut self, request: &WriteRequest) -> Status {
            self.run(request, &normal())
        }

        fn states(&self) -> Result<Vec<EntryState>, Box<dyn std::error::Error>> {
            Ok(self.log.scan()?.entries.iter().map(|e| e.state).collect())
        }
    }

    fn normal() -> Env {
        Env { now: Cell::new(1) }
    }

    fn port_with_types(bits: u64) -> FakePort {
        FakePort {
            types: Some(bits),
            ..FakePort::default()
        }
    }

    #[test]
    fn a_network_type_change_logs_the_prior_value_and_is_verified() -> TestResult {
        let mut rig = Rig::new(port_with_types(WIDE))?;

        let status = rig.write(&net_request(LTE_NR, WIDE, Reason::User));

        assert_eq!(status, Status::Written);
        assert_eq!(rig.executor.port().types, Some(LTE_NR));
        assert_eq!(rig.executor.port().commands.len(), 1);
        assert_eq!(
            rig.states()?,
            vec![EntryState::Pending, EntryState::Verified]
        );
        let scan = rig.log.scan()?;
        let last = scan.entries.last().ok_or("no line")?;
        assert_eq!(last.kind, MutationKind::NetworkType);
        assert_eq!(last.target, "network_type:sim0");
        assert_eq!(last.prev, Value::Bytes(WIDE.to_le_bytes().to_vec()));
        assert_eq!(last.new, Value::Bytes(LTE_NR.to_le_bytes().to_vec()));
        Ok(())
    }

    #[test]
    fn a_wrong_prior_value_or_another_reason_is_refused_before_any_command() -> TestResult {
        let mut rig = Rig::new(port_with_types(WIDE))?;

        let wrong_prev = rig.write(&net_request(LTE_NR, LTE_NR, Reason::User));
        let other_reason = rig.write(&net_request(LTE_NR, WIDE, Reason::Carrier));
        let mut with_bytes = net_request(LTE_NR, WIDE, Reason::User);
        with_bytes.bytes = vec![1];
        let bytes_status = rig.write(&with_bytes);

        assert_eq!(wrong_prev, Status::RefusedPrevMismatch);
        assert_eq!(other_reason, Status::RefusedAllowlist);
        assert_eq!(bytes_status, Status::RefusedAllowlist);
        assert!(rig.executor.port().commands.is_empty());
        assert!(rig.states()?.is_empty());
        Ok(())
    }

    #[test]
    fn an_unreadable_prior_value_still_runs_and_says_the_old_value_is_not_saved() -> TestResult {
        let mut rig = Rig::new(FakePort::default())?;
        let ctx = GateContext {
            profile: &rig.profile,
            research_on: false,
        };
        let answer = rig.executor.execute(
            &net_request(LTE_NR, WIDE, Reason::User),
            &ctx,
            &mut rig.log,
            &normal(),
        );
        assert_eq!(answer.status(), Status::Written);
        assert!(answer.old_value_not_saved);
        assert_eq!(rig.executor.port().types, Some(LTE_NR));
        assert_eq!(rig.executor.port().commands.len(), 1);
        assert!(rig.states()?.is_empty());
        Ok(())
    }

    #[test]
    fn a_bad_read_back_is_reported_and_nothing_is_set_back() -> TestResult {
        let mut port = port_with_types(WIDE);
        port.ignore_sets = 1;
        let mut rig = Rig::new(port)?;

        let status = rig.write(&net_request(LTE_NR, WIDE, Reason::User));

        assert_eq!(status, Status::IoError);
        assert_eq!(rig.executor.port().types, Some(WIDE));
        assert_eq!(rig.executor.port().commands.len(), 1);
        assert_eq!(rig.states()?, vec![EntryState::Pending]);
        Ok(())
    }

    #[test]
    fn a_network_type_revert_sets_the_prior_value() -> TestResult {
        let mut rig = Rig::new(port_with_types(WIDE))?;
        let status = rig.write(&net_request(LTE_NR, WIDE, Reason::User));
        assert_eq!(status, Status::Written);

        let env = normal();
        let outcome = rig
            .executor
            .revert(7, "network_type:sim0", &mut rig.log, &env);

        assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
        assert_eq!(rig.executor.port().types, Some(WIDE));
        let again = rig
            .executor
            .revert(7, "network_type:sim0", &mut rig.log, &env);
        assert_eq!(again, RevertOutcome::NotOpen);
        assert_eq!(
            rig.executor.revert(7, "efs:/nv/x", &mut rig.log, &env),
            RevertOutcome::Refused("the target is not a system command target")
        );
        Ok(())
    }

    #[test]
    fn a_network_type_revert_keeps_a_bit_that_another_party_set() -> TestResult {
        let mut rig = Rig::new(port_with_types(WIDE))?;
        assert_eq!(
            rig.write(&net_request(LTE_NR, WIDE, Reason::User)),
            Status::Written
        );
        // Someone else allowed one more network type after NightJar.
        rig.executor.port_mut().types = Some(LTE_NR | 0x2);
        let outcome = rig
            .executor
            .revert(7, "network_type:sim0", &mut rig.log, &normal());
        assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
        assert_eq!(rig.executor.port().types, Some(WIDE | 0x2));
        Ok(())
    }

    #[test]
    fn the_current_value_of_a_network_type_target_is_read_for_the_plan() -> TestResult {
        let mut executor = SystemExecutor::new(port_with_types(WIDE));
        assert_eq!(
            executor.current_target_value("network_type:sim0"),
            Some(Value::Bytes(WIDE.to_le_bytes().to_vec()))
        );
        executor.port_mut().types = None;
        assert_eq!(executor.current_target_value("network_type:sim0"), None);
        Ok(())
    }

    #[test]
    fn a_request_without_an_exact_expected_value_applies_to_the_current_value() -> TestResult {
        for expect in [
            None,
            Some(ExpectPrev::Any(true)),
            Some(ExpectPrev::Absent(false)),
        ] {
            let mut rig = Rig::new(port_with_types(WIDE))?;
            let mut open = net_request(LTE_NR, 0, Reason::User);
            open.expect_prev = expect;

            let status = rig.write(&open);

            assert_eq!(status, Status::Written);
            assert_eq!(rig.executor.port().types, Some(LTE_NR));
            let scan = rig.log.scan()?;
            let last = scan.entries.last().ok_or("no line")?;
            assert_eq!(last.prev, Value::Bytes(WIDE.to_le_bytes().to_vec()));
        }
        Ok(())
    }

    #[test]
    fn the_same_value_again_runs_nothing() -> TestResult {
        let mut rig = Rig::new(port_with_types(WIDE))?;
        let status = rig.write(&net_request(WIDE, WIDE, Reason::User));
        assert_eq!(status, Status::Written);
        assert!(rig.executor.port().commands.is_empty());
        assert!(rig.states()?.is_empty());
        Ok(())
    }

    #[test]
    fn values_have_the_documented_form() -> Result<(), nj_exec::FieldError> {
        let bits = NetworkTypeBitmask::new(0x0008_9000)?;
        assert_eq!(
            Setting(bits).value(),
            Value::Bytes(vec![0x00, 0x90, 0x08, 0, 0, 0, 0, 0])
        );
        assert_eq!(network_types_from(&[0; 8]), None);
        assert_eq!(network_types_from(&[1; 7]), None);
        Ok(())
    }
}
