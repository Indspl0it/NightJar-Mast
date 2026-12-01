//! The fixed system command request of the app (`SystemCommand`).
//!
//! [`plan`] turns the typed request into one [`FixedCommand`] of the `nj-exec` command list. It
//! checks every typed value and the journal transaction rule, and it runs nothing. The caller
//! gives the planned command to [`SystemExecutor::run_system_command`], which runs it through the
//! writer key and answers with a `SystemCommandResult`.
//!
//! The rules:
//!
//! 1. The request carries typed values only. A bad value is refused, never repaired.
//! 2. A command that changes device state needs a `txn_id` that is not 0. The writer gate keeps
//!    the full journal rule for modem, NV and EFS writes in [`crate::gate::check`]; the system
//!    commands that run here change no modem item. A property of the hook kill switch
//!    ([`SetNightjarProp`](nj_proto::v1::system_command::SetNightjarProp)) has no journal record:
//!    any `txn_id` that is not 0 is enough, and only a key that `NightjarPropKey` accepts is
//!    allowed.
//! 3. A read-only command needs no transaction.
//! 4. Three kinds have a dedicated request with its own journal and supervisor. They are refused
//!    here with a code that names the dedicated request: the allowed network types
//!    (`WriteRequest`), the firewall chains (`FirewallCommand`) and the modem logger (the mdlog
//!    service).
//! 5. After a successful `SetNightjarProp` the runner sends the fixed property change notice.

use nj_exec::{
    CommandOutput, Effect, ExitState, FixedCommand, NightjarPropKey, NightjarPropValue,
    PackageAction, PackageName, RootProvider, SepolicyRulesetId, SettingKey, SettingNamespace,
    SimSlot, StagedZip,
};
use nj_proto::v1::system_command::{self as sc, Command};
use nj_proto::v1::{ExtStatus, SystemCommand, SystemCommandResult};

use crate::efs2::{ExecEnv, RevertOutcome, close_entry, open_entry};
use crate::gate::MutationKind;
use crate::log::MutationLog;
use crate::log::entry::{Entry, EntryState, Value};
use crate::system::{PortFailure, SystemExecutor, SystemPort};

/// The version of the `SystemCommand` and `SystemCommandResult` messages.
pub const RESULT_VERSION: u32 = 1;

/// A refused request: nothing ran.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Refused {
    /// The status for the answer.
    pub status: ExtStatus,
    /// A short code without request data.
    pub code: &'static str,
}

const fn refused(code: &'static str) -> Refused {
    Refused {
        status: ExtStatus::Refused,
        code,
    }
}

const fn unsupported(code: &'static str) -> Refused {
    Refused {
        status: ExtStatus::Unsupported,
        code,
    }
}

fn provider(raw: i32) -> Result<RootProvider, Refused> {
    match sc::RootProvider::try_from(raw) {
        Ok(sc::RootProvider::Magisk) => Ok(RootProvider::Magisk),
        Ok(sc::RootProvider::KernelSu) => Ok(RootProvider::KernelSu),
        Ok(sc::RootProvider::Apatch) => Ok(RootProvider::APatch),
        Ok(sc::RootProvider::Unspecified) | Err(_) => Err(refused("invalid_provider")),
    }
}

/// Checks one request and gives the fixed command to run. Runs nothing.
///
/// # Errors
/// A [`Refused`] when the request has no command, a typed value is not valid, the command needs
/// a transaction and has none, or the command has a dedicated request.
pub fn plan(request: &SystemCommand) -> Result<FixedCommand, Refused> {
    let Some(command) = &request.command else {
        return Err(unsupported("unknown_command"));
    };
    let fixed = match command {
        Command::GetAllowedNetworkTypes(get) => {
            let sub = u32::try_from(get.sim)
                .ok()
                .and_then(|index| SimSlot::new(index).ok())
                .ok_or(refused("invalid_sim"))?;
            FixedCommand::GetAllowedNetworkTypes { sub }
        }
        Command::AirplaneMode(mode) => FixedCommand::AirplaneMode { on: mode.on },
        Command::PackageEnable(package) => {
            let name =
                PackageName::new(&package.package_name).map_err(|_| refused("invalid_package"))?;
            let action = match sc::package_enable::Action::try_from(package.action) {
                Ok(sc::package_enable::Action::Enable) => PackageAction::Enable,
                Ok(sc::package_enable::Action::DisableLogUploader) => {
                    PackageAction::Disable(nj_exec::DisableReason::LogUploader)
                }
                Ok(sc::package_enable::Action::DisableCarrierPrivileged) => {
                    PackageAction::Disable(nj_exec::DisableReason::CarrierPrivileged)
                }
                Ok(sc::package_enable::Action::Unspecified) | Err(_) => {
                    return Err(refused("invalid_action"));
                }
            };
            FixedCommand::PackageEnable {
                package: name,
                action,
            }
        }
        Command::SetNightjarProp(prop) => FixedCommand::SetNightjarProp {
            key: NightjarPropKey::new(&prop.key).map_err(|_| refused("invalid_property_key"))?,
            value: NightjarPropValue::new(&prop.value)
                .map_err(|_| refused("invalid_property_value"))?,
        },
        Command::SepolicyLive(live) => FixedCommand::SepolicyLive {
            provider: provider(live.provider)?,
            ruleset: SepolicyRulesetId::new(&live.ruleset)
                .map_err(|_| refused("invalid_ruleset"))?,
        },
        Command::ModuleInstall(install) => FixedCommand::ModuleInstall {
            provider: provider(install.provider)?,
            zip: StagedZip::new(&install.staged_zip).map_err(|_| refused("invalid_staged_zip"))?,
        },
        Command::ModuleRemove(remove) => FixedCommand::ModuleRemove {
            provider: provider(remove.provider)?,
        },
        // These three have a dedicated request with its own journal or supervisor.
        Command::AllowedNetworkTypes(_) => return Err(unsupported("use_write_request")),
        Command::Iptables(_) => return Err(unsupported("use_firewall_command")),
        Command::DiagMdlog(_) => return Err(unsupported("use_mdlog_service")),
    };
    if matches!(fixed.effect(), Effect::Mutating) && request.txn_id == 0 {
        return Err(refused("no_txn"));
    }
    Ok(fixed)
}

/// The answer for a refused request.
pub fn refusal_result(request: &SystemCommand, refusal: Refused) -> SystemCommandResult {
    SystemCommandResult {
        request_id: request.request_id,
        version: RESULT_VERSION,
        status: refusal.status as i32,
        error_code: refusal.code.to_owned(),
        ..SystemCommandResult::default()
    }
}

fn exit_code(exit: ExitState) -> Option<i32> {
    match exit {
        ExitState::Code(code) => Some(code),
        ExitState::Signal(_) | ExitState::Unknown => None,
    }
}

fn output_result(request: &SystemCommand, output: CommandOutput) -> SystemCommandResult {
    let (status, code) = if output.timed_out {
        (ExtStatus::Timeout, "timeout")
    } else if output.succeeded() {
        (ExtStatus::Ok, "")
    } else {
        (ExtStatus::Error, "command_failed")
    };
    let truncated = output.output.stdout_dropped > 0 || output.output.stderr_dropped > 0;
    SystemCommandResult {
        request_id: request.request_id,
        version: RESULT_VERSION,
        status: status as i32,
        error_code: code.to_owned(),
        exit_code: exit_code(output.exit),
        stdout: output.output.stdout,
        stderr: output.output.stderr,
        truncated,
        prior_state: Vec::new(),
        old_value_not_saved: false,
    }
}

impl<P: SystemPort> SystemExecutor<P> {
    /// Checks one `SystemCommand` ([`plan`]), runs the command it names through the port, and
    /// answers. Nothing runs when the request is refused.
    pub fn run_system_command(&mut self, request: &SystemCommand) -> SystemCommandResult {
        let fixed = match plan(request) {
            Ok(fixed) => fixed,
            Err(refusal) => {
                log::info!("system command refused: {}", refusal.code);
                return refusal_result(request, refusal);
            }
        };
        match self.port_mut().run_for_output(&fixed) {
            Ok(output) => output_result(request, output),
            Err(PortFailure(why)) => {
                log::warn!("system command did not run: {why}");
                SystemCommandResult {
                    request_id: request.request_id,
                    version: RESULT_VERSION,
                    status: ExtStatus::Error as i32,
                    error_code: "did_not_run".to_owned(),
                    ..SystemCommandResult::default()
                }
            }
        }
    }
}

/// The prefix of the mutation log target of a recorded system command.
pub const TARGET_PREFIX: &str = "sys:";

/// The target of a recorded airplane mode change.
const AIRPLANE_TARGET: &str = "sys:airplane:mode";

/// The settings key of the airplane mode.
const AIRPLANE_KEY: &str = "airplane_mode_on";

/// The start of the target of a recorded package disable. The package name follows.
const PACKAGE_TARGET_PREFIX: &str = "sys:package:";

/// The start of the target of a recorded property change. The property key follows.
const PROP_TARGET_PREFIX: &str = "sys:prop:";

/// What the guarded writer read before a state-changing system command, and what it records.
struct Prior {
    /// The prior state as text, for the answer. Empty when the command has nothing to read.
    text: String,
    /// The journal entry to write before the command runs, or `None` when the command is not
    /// recorded.
    recorded: Option<Recorded>,
}

/// The journal side of one recorded command.
struct Recorded {
    target: String,
    prev: Value,
    new: Value,
    /// What the device reads after a good change.
    expected: String,
    /// What the device reads when nothing changed.
    before: String,
}

/// One thing the device can be asked about after a system command.
enum Probe<'a> {
    Airplane,
    Package(&'a PackageName),
    Prop(&'a NightjarPropKey),
    Module,
}

/// The value of the property `key` in the output of `getprop`, or an empty text when it is not set.
fn prop_from_list(stdout: &[u8], key: &str) -> String {
    let text = String::from_utf8_lossy(stdout);
    let head = format!("[{key}]: [");
    text.lines()
        .find_map(|line| line.strip_prefix(head.as_str())?.strip_suffix(']'))
        .unwrap_or_default()
        .to_owned()
}

/// True when the package list names `package`.
fn lists_package(stdout: &[u8], package: &PackageName) -> bool {
    let text = String::from_utf8_lossy(stdout);
    let wanted = format!("package:{}", package.as_str());
    text.lines().any(|line| line.trim() == wanted)
}

/// The text of a recorded value. An absent value reads as `absent_text`.
fn value_text(value: &Value, absent_text: &str) -> String {
    match value {
        Value::Bytes(bytes) => String::from_utf8_lossy(bytes).into_owned(),
        Value::Absent => absent_text.to_owned(),
    }
}

impl<P: SystemPort> SystemExecutor<P> {
    /// Runs a read-only fixed command and gives its output when it ran and exited with code 0.
    fn read_output(&mut self, command: &FixedCommand) -> Result<CommandOutput, &'static str> {
        match self.port_mut().run_for_output(command) {
            Ok(output) if output.succeeded() => Ok(output),
            _ => Err("prior_unreadable"),
        }
    }

    /// Reads one state of the device as text.
    fn read_state(&mut self, probe: &Probe<'_>) -> Result<String, &'static str> {
        match probe {
            Probe::Airplane => {
                let key = SettingKey::new(AIRPLANE_KEY).map_err(|_| "prior_unreadable")?;
                let output = self.read_output(&FixedCommand::GetSetting {
                    namespace: SettingNamespace::Global,
                    key,
                })?;
                let text = String::from_utf8_lossy(&output.output.stdout)
                    .trim()
                    .to_owned();
                match text.as_str() {
                    "0" | "1" => Ok(text),
                    // The setting does not exist.
                    "" | "null" => Ok("null".to_owned()),
                    _ => Err("prior_unreadable"),
                }
            }
            Probe::Package(package) => {
                let output = self.read_output(&FixedCommand::ListPackages {
                    disabled_only: true,
                })?;
                let state = if lists_package(&output.output.stdout, package) {
                    "disabled"
                } else {
                    "enabled"
                };
                Ok(state.to_owned())
            }
            Probe::Prop(key) => {
                let output = self.read_output(&FixedCommand::ListProps)?;
                Ok(prop_from_list(&output.output.stdout, key.as_str()))
            }
            Probe::Module => match self.port_mut().module_state() {
                Some(crate::system::ModuleState::Present) => Ok("present".to_owned()),
                Some(crate::system::ModuleState::Absent) => Ok("absent".to_owned()),
                None => Err("prior_unreadable"),
            },
        }
    }

    /// Reads the state that `fixed` replaces. Only the direction that moves the phone away from
    /// stock is recorded for a revert: airplane mode on, a package disabled, a property set. The
    /// other direction puts something back, so it has no entry (a restore must never undo it). A
    /// live sepolicy rule is not recorded: it ends at the next restart and no fixed command
    /// unloads it. A module install or removal is not recorded: a restore never removes the
    /// module.
    fn read_prior(&mut self, fixed: &FixedCommand) -> Result<Prior, &'static str> {
        match fixed {
            FixedCommand::AirplaneMode { on } => {
                let before = self.read_state(&Probe::Airplane)?;
                let recorded = (*on && before != "1").then(|| Recorded {
                    target: AIRPLANE_TARGET.to_owned(),
                    prev: match before.as_str() {
                        "null" => Value::Absent,
                        other => Value::Bytes(other.as_bytes().to_vec()),
                    },
                    new: Value::Bytes(b"1".to_vec()),
                    expected: "1".to_owned(),
                    before: before.clone(),
                });
                Ok(Prior {
                    text: before,
                    recorded,
                })
            }
            FixedCommand::PackageEnable { package, action } => {
                let before = self.read_state(&Probe::Package(package))?;
                let recorded = (matches!(action, PackageAction::Disable(_)) && before == "enabled")
                    .then(|| Recorded {
                        target: format!("{PACKAGE_TARGET_PREFIX}{}", package.as_str()),
                        prev: Value::Bytes(b"enabled".to_vec()),
                        new: Value::Bytes(b"disabled".to_vec()),
                        expected: "disabled".to_owned(),
                        before: before.clone(),
                    });
                Ok(Prior {
                    text: before,
                    recorded,
                })
            }
            FixedCommand::SetNightjarProp { key, value } => {
                let before = self.read_state(&Probe::Prop(key))?;
                let recorded =
                    (!value.as_str().is_empty() && before != value.as_str()).then(|| Recorded {
                        target: format!("{PROP_TARGET_PREFIX}{}", key.as_str()),
                        prev: if before.is_empty() {
                            Value::Absent
                        } else {
                            Value::Bytes(before.as_bytes().to_vec())
                        },
                        new: Value::Bytes(value.as_str().as_bytes().to_vec()),
                        expected: value.as_str().to_owned(),
                        before: before.clone(),
                    });
                Ok(Prior {
                    text: before,
                    recorded,
                })
            }
            FixedCommand::SepolicyLive { .. } => Ok(Prior {
                text: "not_loaded".to_owned(),
                recorded: None,
            }),
            FixedCommand::ModuleInstall { .. } | FixedCommand::ModuleRemove { .. } => Ok(Prior {
                text: self.read_state(&Probe::Module)?,
                recorded: None,
            }),
            _ => Ok(Prior {
                text: String::new(),
                recorded: None,
            }),
        }
    }

    /// The state that follows `fixed` when it worked, read from the device. `None` for a command
    /// that has nothing to read back (the live sepolicy rule).
    fn read_back(&mut self, fixed: &FixedCommand) -> Option<Result<String, &'static str>> {
        match fixed {
            FixedCommand::AirplaneMode { .. } => Some(self.read_state(&Probe::Airplane)),
            FixedCommand::PackageEnable { package, .. } => {
                Some(self.read_state(&Probe::Package(package)))
            }
            FixedCommand::SetNightjarProp { key, .. } => Some(self.read_state(&Probe::Prop(key))),
            FixedCommand::ModuleInstall { .. } | FixedCommand::ModuleRemove { .. } => {
                Some(self.read_state(&Probe::Module))
            }
            _ => None,
        }
    }

    /// Runs one `SystemCommand` like [`Self::run_system_command`], and records the state it
    /// replaces. For a state-changing command:
    ///
    /// 1. the prior state is read first; when it cannot be read, the command still runs and the
    ///    answer has `old_value_not_saved` set;
    /// 2. for a change away from stock, a synced `pending` line with the prior value goes to the
    ///    mutation log before the command runs; when the line cannot be written, the command
    ///    still runs and the answer has `old_value_not_saved` set;
    /// 3. the command runs and the state is read back;
    /// 4. a verified change closes the line as `verified`; a failed command that changed nothing
    ///    closes it as `failed`; any other end leaves the line open for the restore.
    ///
    /// The answer carries the prior state as text in `prior_state`. A read-only command is not
    /// recorded.
    pub fn run_recorded_system_command(
        &mut self,
        request: &SystemCommand,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> SystemCommandResult {
        let fixed = match plan(request) {
            Ok(fixed) => fixed,
            Err(refusal) => {
                log::info!("system command refused: {}", refusal.code);
                return refusal_result(request, refusal);
            }
        };
        if !matches!(fixed.effect(), Effect::Mutating) {
            return self.run_system_command(request);
        }
        let mut old_value_not_saved = false;
        let prior = match self.read_prior(&fixed) {
            Ok(prior) => prior,
            Err(code) => {
                log::warn!("system command runs without a saved old value: {code}");
                old_value_not_saved = true;
                Prior {
                    text: String::new(),
                    recorded: None,
                }
            }
        };
        let mut open = None;
        if let Some(recorded) = &prior.recorded {
            let entry = Entry {
                txn: request.txn_id,
                ts: env.now_ns(),
                kind: MutationKind::SystemCommand,
                target: recorded.target.clone(),
                prev: recorded.prev.clone(),
                new: recorded.new.clone(),
                state: EntryState::Pending,
            };
            match log.append(&entry) {
                Ok(()) => open = Some(entry),
                Err(err) => {
                    log::warn!(
                        "system command runs without a saved old value, the mutation log refused \
                         the entry: {err}"
                    );
                    old_value_not_saved = true;
                }
            }
        }
        let mut result = self.run_system_command(request);
        result.prior_state = prior.text.clone().into_bytes();
        result.old_value_not_saved = old_value_not_saved;
        let (Some(mut entry), Some(recorded)) = (open, &prior.recorded) else {
            return result;
        };
        let now = self.read_back(&fixed);
        let landed = matches!(&now, Some(Ok(state)) if *state == recorded.expected);
        let unchanged = matches!(&now, Some(Ok(state)) if *state == recorded.before);
        if result.status == ExtStatus::Ok as i32 && landed {
            close_entry(log, &mut entry, EntryState::Verified, env);
        } else if unchanged {
            // The command failed and changed nothing: no restore is needed.
            close_entry(log, &mut entry, EntryState::Failed, env);
        }
        // Any other end leaves the line open, and the restore checks it.
        result
    }

    /// Puts back the prior value of the open entry of `txn` and `target`, for a target that
    /// starts with [`TARGET_PREFIX`]. A revert runs at once and is never refused by a guard.
    pub fn revert_system_command(
        &mut self,
        txn: u64,
        target: &str,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> RevertOutcome {
        let mut entry = match open_entry(log, txn, target, MutationKind::SystemCommand) {
            Ok(entry) => entry,
            Err(outcome) => return outcome,
        };
        let Some(rp) = revert_plan(target, &entry.prev) else {
            return RevertOutcome::Refused("the prior value cannot be set with a fixed command");
        };
        if matches!(self.read_state(&rp.probe.as_probe()), Ok(now) if now == rp.state) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            return RevertOutcome::AlreadyPrior { recorded };
        }
        let ran = self.port_mut().run_mutating(&rp.command);
        if let Err(PortFailure(why)) = &ran {
            log::warn!("system revert failed: {why}");
        }
        if matches!(self.read_state(&rp.probe.as_probe()), Ok(now) if now == rp.state) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            RevertOutcome::Reverted { recorded }
        } else {
            RevertOutcome::Failed("the prior value is not in place")
        }
    }
}

/// What a revert of one recorded target does.
struct RevertPlan {
    /// The fixed command that puts the prior value back.
    command: FixedCommand,
    /// What to read back.
    probe: OwnedProbe,
    /// The state that the read-back must show.
    state: String,
}

enum OwnedProbe {
    Airplane,
    Package(PackageName),
    Prop(NightjarPropKey),
}

impl OwnedProbe {
    fn as_probe(&self) -> Probe<'_> {
        match self {
            Self::Airplane => Probe::Airplane,
            Self::Package(package) => Probe::Package(package),
            Self::Prop(key) => Probe::Prop(key),
        }
    }
}

fn revert_plan(target: &str, prev: &Value) -> Option<RevertPlan> {
    if target == AIRPLANE_TARGET {
        let (command, state) = match prev {
            Value::Bytes(bytes) if bytes.as_slice() == b"1" => {
                (FixedCommand::AirplaneMode { on: true }, "1")
            }
            Value::Bytes(bytes) if bytes.as_slice() == b"0" => {
                (FixedCommand::AirplaneMode { on: false }, "0")
            }
            // The setting did not exist before: delete it.
            Value::Absent => (
                FixedCommand::SettingPut {
                    namespace: SettingNamespace::Global,
                    key: SettingKey::new(AIRPLANE_KEY).ok()?,
                    value: None,
                },
                "null",
            ),
            Value::Bytes(_) => return None,
        };
        return Some(RevertPlan {
            command,
            probe: OwnedProbe::Airplane,
            state: state.to_owned(),
        });
    }
    if let Some(name) = target.strip_prefix(PACKAGE_TARGET_PREFIX) {
        let package = PackageName::new(name).ok()?;
        let (action, state) = match value_text(prev, "enabled").as_str() {
            "enabled" => (PackageAction::Enable, "enabled"),
            "disabled" => (
                PackageAction::Disable(nj_exec::DisableReason::CarrierPrivileged),
                "disabled",
            ),
            _ => return None,
        };
        return Some(RevertPlan {
            command: FixedCommand::PackageEnable {
                package: package.clone(),
                action,
            },
            probe: OwnedProbe::Package(package),
            state: state.to_owned(),
        });
    }
    if let Some(key) = target.strip_prefix(PROP_TARGET_PREFIX) {
        let key = NightjarPropKey::new(key).ok()?;
        let text = value_text(prev, "");
        let value = NightjarPropValue::new(&text).ok()?;
        return Some(RevertPlan {
            command: FixedCommand::SetNightjarProp {
                key: key.clone(),
                value,
            },
            probe: OwnedProbe::Prop(key),
            state: text,
        });
    }
    None
}

#[cfg(test)]
mod tests {
    use nj_exec::{CapturedOutput, FixedCommandKind};

    use super::*;

    fn request(txn_id: u64, command: Command) -> SystemCommand {
        SystemCommand {
            request_id: 5,
            version: RESULT_VERSION,
            txn_id,
            command: Some(command),
        }
    }

    fn prop(key: &str, value: &str) -> Command {
        Command::SetNightjarProp(sc::SetNightjarProp {
            key: key.to_owned(),
            value: value.to_owned(),
        })
    }

    #[test]
    fn a_kill_switch_property_needs_only_a_transaction_that_is_not_zero() {
        let command = prop("persist.nightjar.mast.hook.disabled", "1");
        let fixed = plan(&request(77, command.clone()));
        assert_eq!(
            fixed.map(|c| c.kind()),
            Ok(FixedCommandKind::SetNightjarProp)
        );
        assert_eq!(plan(&request(0, command)), Err(refused("no_txn")));
    }

    #[test]
    fn a_property_outside_the_allow_list_is_refused() {
        // The old shared name of the other NightJar app is outside the list too.
        for key in [
            "ro.build.fingerprint",
            "persist.sys.timezone",
            "",
            "persist.nightjar.",
            "persist.nightjar.hook.disabled",
        ] {
            let result = plan(&request(1, prop(key, "1")));
            assert_eq!(result, Err(refused("invalid_property_key")), "key {key:?}");
        }
        let bad_value = plan(&request(
            1,
            prop("persist.nightjar.mast.hook.disabled", "a b; c"),
        ));
        assert_eq!(bad_value, Err(refused("invalid_property_value")));
    }

    #[test]
    fn a_read_needs_no_transaction_and_a_bad_slot_is_refused() {
        let read = Command::GetAllowedNetworkTypes(sc::GetAllowedNetworkTypes { sim: 0 });
        assert!(plan(&request(0, read)).is_ok());
        let bad = Command::GetAllowedNetworkTypes(sc::GetAllowedNetworkTypes { sim: -1 });
        assert_eq!(plan(&request(0, bad)), Err(refused("invalid_sim")));
    }

    #[test]
    fn airplane_mode_and_packages_need_a_transaction() {
        let airplane = Command::AirplaneMode(sc::AirplaneMode { on: true });
        assert_eq!(plan(&request(0, airplane.clone())), Err(refused("no_txn")));
        assert!(plan(&request(3, airplane)).is_ok());
        let package = Command::PackageEnable(sc::PackageEnable {
            package_name: "com.example.uploader".to_owned(),
            action: sc::package_enable::Action::Enable as i32,
        });
        assert_eq!(plan(&request(0, package.clone())), Err(refused("no_txn")));
        assert!(plan(&request(3, package)).is_ok());
        let unknown_action = Command::PackageEnable(sc::PackageEnable {
            package_name: "com.example.uploader".to_owned(),
            action: 0,
        });
        assert_eq!(
            plan(&request(3, unknown_action)),
            Err(refused("invalid_action"))
        );
    }

    #[test]
    fn a_carrier_privileged_disable_needs_only_a_valid_package() {
        let disable = Command::PackageEnable(sc::PackageEnable {
            package_name: "com.example.hub".to_owned(),
            action: sc::package_enable::Action::DisableCarrierPrivileged as i32,
        });
        assert!(plan(&request(3, disable)).is_ok());
    }

    #[test]
    fn module_commands_need_a_provider() {
        let none = Command::ModuleRemove(sc::ModuleRemove { provider: 0 });
        assert_eq!(plan(&request(3, none)), Err(refused("invalid_provider")));
        let ok = Command::ModuleRemove(sc::ModuleRemove {
            provider: sc::RootProvider::Magisk as i32,
        });
        assert!(plan(&request(3, ok)).is_ok());
        let path = Command::ModuleInstall(sc::ModuleInstall {
            provider: sc::RootProvider::Magisk as i32,
            staged_zip: "../module.zip".to_owned(),
        });
        assert_eq!(plan(&request(3, path)), Err(refused("invalid_staged_zip")));
    }

    #[test]
    fn the_kinds_with_a_dedicated_request_are_not_run_here() {
        let kinds = [
            (
                Command::AllowedNetworkTypes(sc::AllowedNetworkTypes { sim: 0, bitmask: 1 }),
                "use_write_request",
            ),
            (
                Command::Iptables(sc::Iptables::default()),
                "use_firewall_command",
            ),
            (
                Command::DiagMdlog(sc::DiagMdlog::default()),
                "use_mdlog_service",
            ),
        ];
        for (command, code) in kinds {
            assert_eq!(plan(&request(9, command)), Err(unsupported(code)));
        }
    }

    #[test]
    fn a_request_without_a_command_is_unsupported() {
        let empty = SystemCommand {
            request_id: 5,
            version: RESULT_VERSION,
            txn_id: 1,
            command: None,
        };
        assert_eq!(plan(&empty), Err(unsupported("unknown_command")));
    }

    /// A port that records the commands and answers with a set outcome.
    struct FakePort {
        ran: Vec<FixedCommand>,
        outcome: Option<Result<CommandOutput, PortFailure>>,
    }

    impl SystemPort for FakePort {
        fn read_network_types(
            &mut self,
            _sub: SimSlot,
        ) -> Result<nj_exec::NetworkTypeBitmask, PortFailure> {
            Err(PortFailure("not used"))
        }

        fn run_mutating(&mut self, _command: &FixedCommand) -> Result<(), PortFailure> {
            Err(PortFailure("not used"))
        }

        fn run_for_output(&mut self, command: &FixedCommand) -> Result<CommandOutput, PortFailure> {
            self.ran.push(command.clone());
            self.outcome
                .take()
                .unwrap_or(Err(PortFailure("no outcome set")))
        }
    }

    fn output(exit: ExitState, timed_out: bool, stdout: &[u8], dropped: u64) -> CommandOutput {
        CommandOutput {
            kind: FixedCommandKind::SetNightjarProp,
            exit,
            timed_out,
            output: CapturedOutput {
                stdout: stdout.to_vec(),
                stderr: Vec::new(),
                stdout_dropped: dropped,
                stderr_dropped: 0,
                complete: true,
            },
            elapsed: std::time::Duration::ZERO,
        }
    }

    fn executor(outcome: Result<CommandOutput, PortFailure>) -> SystemExecutor<FakePort> {
        SystemExecutor::new(FakePort {
            ran: Vec::new(),
            outcome: Some(outcome),
        })
    }

    #[test]
    fn an_accepted_property_runs_once_and_answers_ok() {
        let mut exec = executor(Ok(output(ExitState::Code(0), false, b"", 0)));
        let result = exec.run_system_command(&request(
            4,
            prop("persist.nightjar.mast.hook.disabled", "1"),
        ));
        assert_eq!(result.status, ExtStatus::Ok as i32);
        assert_eq!(result.request_id, 5);
        assert_eq!(result.exit_code, Some(0));
        assert_eq!(exec.port().ran.len(), 1);
    }

    #[test]
    fn a_refused_request_runs_nothing() {
        let mut exec = executor(Ok(output(ExitState::Code(0), false, b"", 0)));
        let result = exec.run_system_command(&request(
            0,
            prop("persist.nightjar.mast.hook.disabled", "1"),
        ));
        assert_eq!(result.status, ExtStatus::Refused as i32);
        assert_eq!(result.error_code, "no_txn");
        assert!(exec.port().ran.is_empty());
    }

    #[test]
    fn failures_map_to_a_status() {
        let command = prop("persist.nightjar.mast.hook.disabled", "1");
        let mut failed = executor(Ok(output(ExitState::Code(1), false, b"", 0)));
        let r = failed.run_system_command(&request(4, command.clone()));
        assert_eq!(
            (r.status, r.error_code.as_str()),
            (ExtStatus::Error as i32, "command_failed")
        );
        assert_eq!(r.exit_code, Some(1));

        let mut slow = executor(Ok(output(ExitState::Unknown, true, b"", 0)));
        let r = slow.run_system_command(&request(4, command.clone()));
        assert_eq!(r.status, ExtStatus::Timeout as i32);
        assert_eq!(r.exit_code, None);

        let mut gone = executor(Err(PortFailure("no key")));
        let r = gone.run_system_command(&request(4, command));
        assert_eq!(
            (r.status, r.error_code.as_str()),
            (ExtStatus::Error as i32, "did_not_run")
        );
    }

    #[test]
    fn a_read_returns_its_output_and_marks_a_cut() {
        let mut exec = executor(Ok(output(ExitState::Code(0), false, b"0x2ff", 12)));
        let read = Command::GetAllowedNetworkTypes(sc::GetAllowedNetworkTypes { sim: 0 });
        let result = exec.run_system_command(&request(0, read));
        assert_eq!(result.status, ExtStatus::Ok as i32);
        assert_eq!(result.stdout, b"0x2ff");
        assert!(result.truncated);
    }
}
