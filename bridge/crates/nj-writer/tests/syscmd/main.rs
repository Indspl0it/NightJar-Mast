//! Recorded system commands: the prior state is read first, a pending line goes to the mutation
//! log before the change, and a restore puts the prior state back.

use std::cell::Cell;
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use nj_exec::{
    CapturedOutput, CommandOutput, ExitState, FixedCommand, FixedCommandKind, NetworkTypeBitmask,
    PackageAction, SimSlot,
};
use nj_proto::v1::system_command::{self as sc, Command};
use nj_proto::v1::{ExtStatus, SystemCommand};
use nj_writer::efs2::{ExecEnv, RevertOutcome};
use nj_writer::gate::MutationKind;
use nj_writer::log::entry::EntryState;
use nj_writer::log::{JOURNAL_DIR, LOG_FILE, MutationLog};
use nj_writer::system::{ModuleState, PortFailure, SystemExecutor, SystemPort};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const PROP: &str = "persist.nightjar.mast.hook.disabled";
const PACKAGE: &str = "com.example.carrier";

fn temp_state_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR"))
        .join(format!("nj-writer-sys-{tag}-{}-{n}", std::process::id()));
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

struct Env {
    now: Cell<u64>,
}

impl Env {
    fn new() -> Self {
        Self { now: Cell::new(10) }
    }
}

impl ExecEnv for Env {
    fn now_ns(&self) -> u64 {
        let now = self.now.get();
        self.now.set(now.saturating_add(1));
        now
    }
}

/// A phone that keeps the airplane setting, disabled packages, properties and the module.
struct Device {
    airplane: Option<String>,
    disabled: Vec<String>,
    props: BTreeMap<String, String>,
    module: ModuleState,
    /// A mutating command changes the device but exits with code 1 (a crash after the change).
    exit_failure_after_change: bool,
    /// A mutating command changes nothing and exits with code 1.
    refuse_changes: bool,
    /// A read fails.
    unreadable: bool,
    ran: Vec<FixedCommand>,
}

impl Device {
    fn new() -> Self {
        Self {
            airplane: Some("0".to_owned()),
            disabled: Vec::new(),
            props: BTreeMap::new(),
            module: ModuleState::Absent,
            exit_failure_after_change: false,
            refuse_changes: false,
            unreadable: false,
            ran: Vec::new(),
        }
    }

    fn apply(&mut self, command: &FixedCommand) {
        match command {
            FixedCommand::AirplaneMode { on } => {
                self.airplane = Some(if *on { "1" } else { "0" }.to_owned());
            }
            FixedCommand::SettingPut { value, .. } => {
                self.airplane = value.as_ref().map(|v| v.as_str().to_owned());
            }
            FixedCommand::PackageEnable { package, action } => {
                let name = package.as_str().to_owned();
                self.disabled.retain(|p| *p != name);
                if matches!(action, PackageAction::Disable(_)) {
                    self.disabled.push(name);
                }
            }
            FixedCommand::SetNightjarProp { key, value } => {
                if value.as_str().is_empty() {
                    self.props.remove(key.as_str());
                } else {
                    self.props
                        .insert(key.as_str().to_owned(), value.as_str().to_owned());
                }
            }
            FixedCommand::ModuleInstall { .. } => self.module = ModuleState::Present,
            _ => {}
        }
    }

    fn output(exit: i32, stdout: String) -> CommandOutput {
        CommandOutput {
            kind: FixedCommandKind::ListProps,
            exit: ExitState::Code(exit),
            timed_out: false,
            output: CapturedOutput {
                stdout: stdout.into_bytes(),
                stderr: Vec::new(),
                stdout_dropped: 0,
                stderr_dropped: 0,
                complete: true,
            },
            elapsed: Duration::ZERO,
        }
    }
}

impl SystemPort for Device {
    fn module_state(&mut self) -> Option<ModuleState> {
        (!self.unreadable).then_some(self.module)
    }

    fn read_network_types(&mut self, _sub: SimSlot) -> Result<NetworkTypeBitmask, PortFailure> {
        Err(PortFailure("not used"))
    }

    fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure> {
        self.ran.push(command.clone());
        if self.refuse_changes {
            return Err(PortFailure("the command did not succeed"));
        }
        self.apply(command);
        if self.exit_failure_after_change {
            return Err(PortFailure("the command did not succeed"));
        }
        Ok(())
    }

    fn run_for_output(&mut self, command: &FixedCommand) -> Result<CommandOutput, PortFailure> {
        match command {
            FixedCommand::GetSetting { .. }
            | FixedCommand::ListPackages { .. }
            | FixedCommand::ListProps => {
                if self.unreadable {
                    return Ok(Self::output(1, String::new()));
                }
                let text = match command {
                    FixedCommand::GetSetting { .. } => {
                        format!(
                            "{}\n",
                            self.airplane.clone().unwrap_or_else(|| "null".to_owned())
                        )
                    }
                    FixedCommand::ListPackages { .. } => self
                        .disabled
                        .iter()
                        .map(|p| format!("package:{p}\n"))
                        .collect(),
                    _ => self
                        .props
                        .iter()
                        .map(|(k, v)| format!("[{k}]: [{v}]\n"))
                        .collect(),
                };
                Ok(Self::output(0, text))
            }
            _ => {
                self.ran.push(command.clone());
                if self.refuse_changes {
                    return Ok(Self::output(1, String::new()));
                }
                self.apply(command);
                let exit = i32::from(self.exit_failure_after_change);
                Ok(Self::output(exit, String::new()))
            }
        }
    }
}

fn request(txn: u64, command: Command) -> SystemCommand {
    SystemCommand {
        request_id: 7,
        version: 1,
        txn_id: txn,
        command: Some(command),
    }
}

fn airplane(on: bool) -> Command {
    Command::AirplaneMode(sc::AirplaneMode { on })
}

fn disable(package: &str) -> Command {
    Command::PackageEnable(sc::PackageEnable {
        package_name: package.to_owned(),
        action: sc::package_enable::Action::DisableCarrierPrivileged as i32,
    })
}

fn enable(package: &str) -> Command {
    Command::PackageEnable(sc::PackageEnable {
        package_name: package.to_owned(),
        action: sc::package_enable::Action::Enable as i32,
    })
}

fn prop(value: &str) -> Command {
    Command::SetNightjarProp(sc::SetNightjarProp {
        key: PROP.to_owned(),
        value: value.to_owned(),
    })
}

fn module_install() -> Command {
    Command::ModuleInstall(sc::ModuleInstall {
        provider: sc::RootProvider::Magisk as i32,
        staged_zip: "nightjar-mast.zip".to_owned(),
    })
}

fn open_targets(dir: &Path) -> Result<Vec<String>, Box<dyn std::error::Error>> {
    let log = MutationLog::open(dir)?;
    Ok(log
        .scan()?
        .open_entries()
        .into_iter()
        .map(|entry| entry.target)
        .collect())
}

fn all_lines(dir: &Path) -> Result<Vec<String>, Box<dyn std::error::Error>> {
    let text = fs::read_to_string(dir.join(JOURNAL_DIR).join(LOG_FILE))?;
    Ok(text.lines().map(str::to_owned).collect())
}

#[test]
fn airplane_on_records_the_prior_state_and_closes_verified() -> TestResult {
    let dir = temp_state_dir("airplane")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut exec = SystemExecutor::new(Device::new());

    let result = exec.run_recorded_system_command(&request(5, airplane(true)), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Ok as i32);
    assert_eq!(result.prior_state, b"0");
    let lines = all_lines(&dir)?;
    assert_eq!(lines.len(), 2);
    assert!(
        lines
            .first()
            .is_some_and(|l| l.contains("\"pending\"") && l.contains("sys:airplane:mode"))
    );
    assert!(lines.last().is_some_and(|l| l.contains("\"verified\"")));
    // A verified change stays open until the restore puts it back.
    assert_eq!(open_targets(&dir)?, vec!["sys:airplane:mode".to_owned()]);
    let entry = log
        .scan()?
        .open_entries()
        .into_iter()
        .next()
        .ok_or("no entry")?;
    assert_eq!(entry.kind, MutationKind::SystemCommand);
    assert_eq!(entry.state, EntryState::Verified);

    let outcome = exec.revert_system_command(5, "sys:airplane:mode", &mut log, &env);
    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert_eq!(exec.port().airplane.as_deref(), Some("0"));
    assert!(open_targets(&dir)?.is_empty());
    Ok(())
}

#[test]
fn a_change_toward_stock_is_not_recorded() -> TestResult {
    let dir = temp_state_dir("toward-stock")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut device = Device::new();
    device.airplane = Some("1".to_owned());
    device.disabled.push(PACKAGE.to_owned());
    device.props.insert(PROP.to_owned(), "1".to_owned());
    let mut exec = SystemExecutor::new(device);

    let off = exec.run_recorded_system_command(&request(1, airplane(false)), &mut log, &env);
    let back = exec.run_recorded_system_command(&request(2, enable(PACKAGE)), &mut log, &env);
    let clear = exec.run_recorded_system_command(&request(3, prop("")), &mut log, &env);

    assert_eq!(off.prior_state, b"1");
    assert_eq!(back.prior_state, b"disabled");
    assert_eq!(clear.prior_state, b"1");
    assert!(!dir.join(JOURNAL_DIR).join(LOG_FILE).exists());
    assert_eq!(exec.port().airplane.as_deref(), Some("0"));
    assert!(exec.port().disabled.is_empty());
    assert!(exec.port().props.is_empty());
    Ok(())
}

#[test]
fn a_crash_after_the_change_leaves_an_open_entry_that_a_restore_puts_back() -> TestResult {
    let dir = temp_state_dir("crash")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut device = Device::new();
    // The change lands but the command does not report success: the close line is not written.
    device.exit_failure_after_change = true;
    let mut exec = SystemExecutor::new(device);

    let result = exec.run_recorded_system_command(&request(9, disable(PACKAGE)), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Error as i32);
    assert_eq!(exec.port().disabled, vec![PACKAGE.to_owned()]);
    let target = format!("sys:package:{PACKAGE}");
    assert_eq!(open_targets(&dir)?, vec![target.clone()]);

    exec.port_mut_for_test().exit_failure_after_change = false;
    let outcome = exec.revert_system_command(9, &target, &mut log, &env);

    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert!(exec.port().disabled.is_empty());
    assert!(open_targets(&dir)?.is_empty());
    Ok(())
}

#[test]
fn a_failed_command_that_changed_nothing_closes_failed() -> TestResult {
    let dir = temp_state_dir("failed")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut device = Device::new();
    device.refuse_changes = true;
    let mut exec = SystemExecutor::new(device);

    let result = exec.run_recorded_system_command(&request(4, prop("1")), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Error as i32);
    let lines = all_lines(&dir)?;
    assert!(lines.last().is_some_and(|l| l.contains("\"failed\"")));
    assert!(open_targets(&dir)?.is_empty());
    Ok(())
}

#[test]
fn a_property_is_recorded_with_its_prior_value_and_cleared_by_the_restore() -> TestResult {
    let dir = temp_state_dir("prop")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut exec = SystemExecutor::new(Device::new());

    let result = exec.run_recorded_system_command(&request(6, prop("1")), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Ok as i32);
    assert_eq!(result.prior_state, b"");
    let target = format!("sys:prop:{PROP}");
    assert_eq!(open_targets(&dir)?, vec![target.clone()]);
    assert_eq!(
        exec.revert_system_command(6, &target, &mut log, &env),
        RevertOutcome::Reverted { recorded: true }
    );
    assert!(exec.port().props.is_empty());
    Ok(())
}

#[test]
fn a_restore_of_a_value_that_is_already_back_changes_nothing() -> TestResult {
    let dir = temp_state_dir("already")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut exec = SystemExecutor::new(Device::new());
    exec.run_recorded_system_command(&request(6, airplane(true)), &mut log, &env);
    // The user turned airplane mode off again.
    exec.port_mut_for_test().airplane = Some("0".to_owned());
    let before = exec.port().ran.len();

    let outcome = exec.revert_system_command(6, "sys:airplane:mode", &mut log, &env);

    assert_eq!(outcome, RevertOutcome::AlreadyPrior { recorded: true });
    assert_eq!(exec.port().ran.len(), before);
    Ok(())
}

#[test]
fn a_module_install_is_not_recorded_so_a_restore_never_removes_the_module() -> TestResult {
    let dir = temp_state_dir("module")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut exec = SystemExecutor::new(Device::new());

    let result = exec.run_recorded_system_command(&request(8, module_install()), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Ok as i32);
    assert_eq!(result.prior_state, b"absent");
    assert!(!result.old_value_not_saved);
    assert!(open_targets(&dir)?.is_empty());
    assert!(!dir.join(JOURNAL_DIR).join(LOG_FILE).exists());
    let outcome = exec.revert_system_command(8, "sys:module:magisk", &mut log, &env);
    assert!(matches!(
        outcome,
        RevertOutcome::NotOpen | RevertOutcome::Refused(_)
    ));
    assert!(
        !exec
            .port()
            .ran
            .iter()
            .any(|command| matches!(command, FixedCommand::ModuleRemove { .. }))
    );
    Ok(())
}

#[test]
fn a_module_removal_and_a_live_sepolicy_rule_only_report_the_prior_state() -> TestResult {
    let dir = temp_state_dir("unrecorded")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut device = Device::new();
    device.module = ModuleState::Present;
    let mut exec = SystemExecutor::new(device);

    let remove = exec.run_recorded_system_command(
        &request(
            1,
            Command::ModuleRemove(sc::ModuleRemove {
                provider: sc::RootProvider::Magisk as i32,
            }),
        ),
        &mut log,
        &env,
    );
    let sepolicy = exec.run_recorded_system_command(
        &request(
            2,
            Command::SepolicyLive(sc::SepolicyLive {
                provider: sc::RootProvider::Magisk as i32,
                ruleset: "diag_guard".to_owned(),
            }),
        ),
        &mut log,
        &env,
    );

    assert_eq!(remove.prior_state, b"present");
    assert_eq!(sepolicy.prior_state, b"not_loaded");
    assert!(!dir.join(JOURNAL_DIR).join(LOG_FILE).exists());
    Ok(())
}

#[test]
fn a_prior_state_that_cannot_be_read_still_runs_the_command_and_says_so() -> TestResult {
    let dir = temp_state_dir("unreadable")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut device = Device::new();
    device.unreadable = true;
    let mut exec = SystemExecutor::new(device);

    let result = exec.run_recorded_system_command(&request(3, airplane(true)), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Ok as i32);
    assert!(result.old_value_not_saved);
    assert!(result.prior_state.is_empty());
    assert_eq!(exec.port().ran.len(), 1);
    assert_eq!(exec.port().airplane.as_deref(), Some("1"));
    assert!(!dir.join(JOURNAL_DIR).join(LOG_FILE).exists());
    Ok(())
}

#[test]
fn a_log_that_refuses_the_pending_line_still_runs_the_command_and_says_so() -> TestResult {
    let dir = temp_state_dir("log-refuses")?;
    let mut log = MutationLog::open(&dir)?;
    // A folder where the log file belongs makes every append fail.
    fs::create_dir_all(dir.join(JOURNAL_DIR).join(LOG_FILE))?;
    let env = Env::new();
    let mut exec = SystemExecutor::new(Device::new());

    let result = exec.run_recorded_system_command(&request(3, airplane(true)), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Ok as i32);
    assert!(result.old_value_not_saved);
    assert_eq!(result.prior_state, b"0");
    assert_eq!(exec.port().airplane.as_deref(), Some("1"));
    Ok(())
}

#[test]
fn a_request_with_no_transaction_is_refused_before_anything_is_read() -> TestResult {
    let dir = temp_state_dir("no-txn")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut exec = SystemExecutor::new(Device::new());

    let result = exec.run_recorded_system_command(&request(0, airplane(true)), &mut log, &env);

    assert_eq!(result.status, ExtStatus::Refused as i32);
    assert_eq!(result.error_code, "no_txn");
    Ok(())
}

#[test]
fn a_target_that_is_not_a_recorded_system_target_is_refused() -> TestResult {
    let dir = temp_state_dir("foreign")?;
    let mut log = MutationLog::open(&dir)?;
    let env = Env::new();
    let mut exec = SystemExecutor::new(Device::new());

    let outcome = exec.revert_system_command(1, "sys:bogus:x", &mut log, &env);

    assert!(matches!(
        outcome,
        RevertOutcome::NotOpen | RevertOutcome::Refused(_)
    ));
    Ok(())
}
