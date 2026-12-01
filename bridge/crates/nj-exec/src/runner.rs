//! Runs fixed commands with a timeout and capped output capture.
//!
//! [`Runner::run`] starts only read-only commands and `diag_mdlog -k`. A
//! command that changes device state runs only through
//! [`Runner::run_mutating`], which needs the one writer key. Only the guarded
//! writer holds that key, and it records the prior state first.

use std::time::{Duration, Instant};

use nj_qmi::catalog::WriterKey;

use crate::argv::Argv;
use crate::capture::{CapturedOutput, OutputCaps};
use crate::command::{COMMAND_TIMEOUT, Effect, FixedCommand, FixedCommandKind, MdlogAction};
use crate::error::ExecError;
use crate::fields::MdlogFileSizeMb;

/// Time between two checks of the process state, only for a process that has no exit event
/// (a test fake). A real process blocks on its exit event.
pub const EXIT_POLL_INTERVAL: Duration = Duration::from_millis(20);
/// Time the runner waits for a killed process to end.
pub const KILL_GRACE: Duration = Duration::from_secs(2);
/// Time the runner waits for the output readers after the process ended.
pub const OUTPUT_GRACE: Duration = Duration::from_secs(1);
/// Most state checks in one wait. With a real clock the time limit ends the
/// wait first. The budget stops a wait that a stuck clock would never end.
pub const MAX_WAIT_STEPS: u32 = 8_000;

/// How a process ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ExitState {
    /// The process exited with this code.
    Code(i32),
    /// A signal with this number ended the process.
    Signal(i32),
    /// The runner could not learn how the process ended, for example because
    /// it did not end after the kill signal.
    Unknown,
}

/// Blocks until one process ends, with no timer that checks the process.
pub trait ExitWait: Send {
    /// Blocks until the process ends or until `limit` passes (`None` waits without a limit).
    /// Returns `Some(true)` when the process ended, `Some(false)` at the limit, and `None` when
    /// this kernel gives no way to wait for it with that limit.
    fn wait(&self, limit: Option<Duration>) -> Option<bool>;
}

/// A started process.
pub trait RunningProcess {
    /// Returns how the process ended, or `None` while it still runs.
    fn try_wait(&mut self) -> Result<Option<ExitState>, ExecError>;
    /// Sends the kill signal. Does nothing when the process already ended.
    fn kill(&mut self) -> Result<(), ExecError>;
    /// Collects the captured output. Waits at most `grace` for the readers.
    fn finish(self, grace: Duration) -> CapturedOutput
    where
        Self: Sized;
    /// A handle that blocks until the process ends, for a thread that waits without holding
    /// the process. `None` for a process that has no such handle.
    fn exit_watch(&self) -> Option<Box<dyn ExitWait>> {
        None
    }
    /// Blocks until the process ends or `limit` passes. Returns `Some(true)` when it ended,
    /// `Some(false)` at the limit and `None` when the process cannot wait for an event; the
    /// caller then falls back to its own wait. The default uses [`RunningProcess::exit_watch`].
    fn wait_event(&mut self, limit: Duration) -> Option<bool> {
        self.exit_watch()?.wait(Some(limit))
    }
}

/// Starts processes. The real backend execs the program; tests use a fake.
pub trait ExecBackend {
    /// The started process type.
    type Process: RunningProcess;
    /// Starts `argv` with no shell and captures its output up to `caps`.
    fn spawn(&self, argv: &Argv, caps: OutputCaps) -> Result<Self::Process, ExecError>;
}

/// A monotonic clock, so tests can run timeouts without real waits.
pub trait Clock {
    /// The current time.
    fn now(&self) -> Instant;
    /// Waits for `duration`.
    fn sleep(&self, duration: Duration);
    /// Blocks until every process in `pids` ended or until `limit` passes, with no timer that
    /// checks them. Returns `Some(true)` when all ended, `Some(false)` at the limit, and `None`
    /// when this clock has no way to wait for processes (a test clock); the caller then waits
    /// with [`Clock::sleep`].
    fn wait_processes_end(&self, pids: &[u32], limit: Duration) -> Option<bool> {
        let _ = (pids, limit);
        None
    }
}

/// The real monotonic clock.
#[derive(Debug, Default, Clone, Copy)]
pub struct SystemClock;

impl Clock for SystemClock {
    fn now(&self) -> Instant {
        Instant::now()
    }

    fn sleep(&self, duration: Duration) {
        std::thread::sleep(duration);
    }

    fn wait_processes_end(&self, pids: &[u32], limit: Duration) -> Option<bool> {
        #[cfg(unix)]
        {
            crate::system::wait_pids_end(pids, limit)
        }
        #[cfg(not(unix))]
        {
            let _ = (pids, limit);
            None
        }
    }
}

/// The result of one bounded command.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CommandOutput {
    /// The command that ran.
    pub kind: FixedCommandKind,
    /// How the process ended.
    pub exit: ExitState,
    /// True when the runner killed the process at the timeout.
    pub timed_out: bool,
    /// The captured stdout and stderr.
    pub output: CapturedOutput,
    /// Time from start to end of the run.
    pub elapsed: Duration,
}

impl CommandOutput {
    /// True only when the process exited with code 0 before the timeout.
    pub fn succeeded(&self) -> bool {
        !self.timed_out && self.exit == ExitState::Code(0)
    }
}

/// The result of [`Runner::reset_hook_kill_switches`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HookReset {
    /// False when the property list could not be read. Nothing was cleared then.
    pub listed: bool,
    /// The properties that were set to the empty value.
    pub cleared: usize,
    /// The properties whose clear did not work.
    pub failed: usize,
}

impl HookReset {
    /// True when the list was read and every property was cleared.
    pub const fn complete(&self) -> bool {
        self.listed && self.failed == 0
    }
}

/// A running DIAG logger. Stop it with [`Runner::stop_logger`], so it can
/// clear its log masks. If it is dropped instead, the backend kills it and
/// the masks can stay set.
#[derive(Debug)]
pub struct LoggerProcess<P> {
    process: P,
}

impl<P: RunningProcess> LoggerProcess<P> {
    /// Returns how the logger ended, or `None` while it still runs.
    pub fn check_exited(&mut self) -> Result<Option<ExitState>, ExecError> {
        self.process.try_wait()
    }

    /// A handle that blocks until the logger ends, for a thread that waits without holding the
    /// logger. `None` when the process has no such handle.
    pub fn exit_watch(&self) -> Option<Box<dyn ExitWait>> {
        self.process.exit_watch()
    }
}

/// The result of stopping the DIAG logger.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LoggerStop {
    /// The result of `diag_mdlog -k`. `None` when the logger had already ended.
    pub stop_command: Option<Result<CommandOutput, ExecError>>,
    /// How the logger ended.
    pub exit: ExitState,
    /// True when the logger did not end on request and was killed. Its log
    /// masks can then still be set until the next `diag_mdlog -k`.
    pub forced: bool,
    /// What the logger wrote.
    pub output: CapturedOutput,
}

/// Runs fixed commands through a backend.
#[derive(Debug)]
pub struct Runner<B, C = SystemClock> {
    backend: B,
    clock: C,
}

impl<B: ExecBackend> Runner<B, SystemClock> {
    /// Makes a runner with the real clock.
    pub fn new(backend: B) -> Self {
        Self {
            backend,
            clock: SystemClock,
        }
    }
}

impl<B: ExecBackend, C: Clock> Runner<B, C> {
    /// Makes a runner with the given clock.
    pub fn with_clock(backend: B, clock: C) -> Self {
        Self { backend, clock }
    }

    /// The backend.
    pub fn backend(&self) -> &B {
        &self.backend
    }

    /// Runs a read-only command or `diag_mdlog -k`, kills it at its
    /// [`FixedCommand::timeout`] and returns its exit state and captured output.
    ///
    /// A command that changes device state is refused with
    /// [`ExecError::NeedsWriterGate`] and nothing starts. `diag_mdlog` start is
    /// refused with [`ExecError::LongRunning`]: use [`Runner::start_logger`].
    pub fn run(&self, command: &FixedCommand) -> Result<CommandOutput, ExecError> {
        let kind = command.kind();
        match command.effect() {
            Effect::Mutating => {
                log::warn!("refused {kind}: it changes device state and needs the guarded writer");
                return Err(ExecError::NeedsWriterGate(kind));
            }
            Effect::ReadOnly | Effect::Observe => {}
        }
        if command.is_long_running() {
            return Err(ExecError::LongRunning);
        }
        let argv = command.argv()?;
        self.run_bounded(kind, &argv, command.timeout())
    }

    /// Runs a command that changes device state, with the same timeout and
    /// output capture as [`Runner::run`].
    ///
    /// Only the holder of the writer key can call this, and only the guarded
    /// writer claims that key. The caller must first run
    /// [`FixedCommand::prior_state_query`] and log the prior
    /// value. This crate never claims the key.
    ///
    /// A read-only command or the DIAG logger is refused with
    /// [`ExecError::NotMutating`]. Nothing starts then.
    pub fn run_mutating(
        &self,
        command: &FixedCommand,
        _key: &WriterKey,
    ) -> Result<CommandOutput, ExecError> {
        let kind = command.kind();
        match command.effect() {
            Effect::Mutating => {}
            Effect::ReadOnly | Effect::Observe => return Err(ExecError::NotMutating(kind)),
        }
        let argv = command.argv()?;
        log::info!("running {kind} through the writer path");
        let output = self.run_bounded(kind, &argv, command.timeout())?;
        if !output.succeeded() {
            log::warn!(
                "{kind} through the writer path did not succeed: {:?}",
                output.exit
            );
            // The firewall tool names its cause on stderr (for example a chain that does not exist
            // yet). That line holds no identifier, so the log keeps it.
            if matches!(kind, FixedCommandKind::Iptables) {
                let cause = first_line(&output.output.stderr);
                if !cause.is_empty() {
                    log::warn!("{kind} said: {cause}");
                }
            }
        } else if let Some(follow_up) = command.follow_up() {
            // A property write is followed by the property change notice, so that hooked
            // processes get their change callback at once. The write already worked, so a failed
            // notice is logged and does not change the result.
            match self.run_bounded(kind, &follow_up, command.timeout()) {
                Ok(notice) if notice.succeeded() => {}
                Ok(notice) => {
                    log::warn!(
                        "the property change notice did not succeed: {:?}",
                        notice.exit
                    );
                }
                Err(error) => log::warn!("the property change notice did not run: {error}"),
            }
        }
        Ok(output)
    }

    /// Clears every `persist.nightjar.mast.*` property (the hook kill switches `.hook.disabled`,
    /// `.hook.off` and `.hook.off.<hookId>` among them): it lists the properties
    /// ([`FixedCommand::ListProps`]), keeps those under [`crate::NIGHTJAR_PROP_PREFIX`], and sets
    /// each one to the empty value. A property of another NightJar app has another prefix and stays. Each write sends the property change notice. A failed clear never stops the next
    /// one. Only the holder of the writer key can call this.
    pub fn reset_hook_kill_switches(&self, key: &WriterKey) -> HookReset {
        let listed = match self.run(&FixedCommand::ListProps) {
            Ok(output) if output.succeeded() => output,
            Ok(_) | Err(_) => {
                log::warn!("the kill switch reset could not list the properties");
                return HookReset {
                    listed: false,
                    cleared: 0,
                    failed: 0,
                };
            }
        };
        let mut reset = HookReset {
            listed: true,
            cleared: 0,
            failed: 0,
        };
        let Ok(empty) = crate::fields::NightjarPropValue::new("") else {
            return reset;
        };
        for prop in crate::fields::mast_prop_keys(&listed.output.stdout) {
            let command = FixedCommand::SetNightjarProp {
                key: prop,
                value: empty.clone(),
            };
            match self.run_mutating(&command, key) {
                Ok(output) if output.succeeded() => reset.cleared = reset.cleared.saturating_add(1),
                Ok(_) | Err(_) => reset.failed = reset.failed.saturating_add(1),
            }
        }
        reset
    }

    /// Starts the DIAG logger and returns at once. There is no startup wait: the caller learns
    /// that the logger is ready from its first log file, and that it failed from its exit
    /// event ([`LoggerProcess::exit_watch`]).
    ///
    /// # Errors
    ///
    /// [`ExecError`] when the command line is not valid or the process does not start.
    pub fn start_logger(
        &self,
        file_size_mb: MdlogFileSizeMb,
    ) -> Result<LoggerProcess<B::Process>, ExecError> {
        let command = FixedCommand::DiagMdlog {
            action: MdlogAction::Start { file_size_mb },
        };
        let argv = command.argv()?;
        let process = self.backend.spawn(&argv, OutputCaps::DEFAULT)?;
        log::info!("diag_mdlog started");
        Ok(LoggerProcess { process })
    }

    /// Stops the DIAG logger. It first asks the logger to stop with
    /// `diag_mdlog -k`, so the logger clears its masks, then waits up to
    /// [`COMMAND_TIMEOUT`]. A logger that does not end is killed.
    pub fn stop_logger(&self, logger: LoggerProcess<B::Process>) -> LoggerStop {
        let mut process = logger.process;
        let stop_started = self.clock.now();
        log::info!("diag_mdlog stop begins");
        let already_ended = match process.try_wait() {
            Ok(state) => state,
            Err(error) => {
                log::warn!("could not read the diag_mdlog state before stop: {error}");
                None
            }
        };
        let (stop_command, exit, forced) = match already_ended {
            Some(exit) => (None, exit, false),
            None => {
                let stop = self.run(&FixedCommand::DiagMdlog {
                    action: MdlogAction::Stop,
                });
                let since = self.clock.now();
                match self.wait_for_exit(&mut process, since, COMMAND_TIMEOUT) {
                    Ok(Some(exit)) => (Some(stop), exit, false),
                    Ok(None) | Err(_) => (Some(stop), self.kill_and_reap(&mut process), true),
                }
            }
        };
        if forced {
            log::warn!(
                "diag_mdlog did not stop on request and was killed; its log masks can still be set"
            );
        }
        let output = process.finish(OUTPUT_GRACE);
        log::info!(
            "diag_mdlog stop took {} ms (forced: {forced}, already ended: {})",
            self.clock
                .now()
                .saturating_duration_since(stop_started)
                .as_millis(),
            stop_command.is_none()
        );
        LoggerStop {
            stop_command,
            exit,
            forced,
            output,
        }
    }

    fn run_bounded(
        &self,
        kind: FixedCommandKind,
        argv: &Argv,
        timeout: Duration,
    ) -> Result<CommandOutput, ExecError> {
        let started = self.clock.now();
        let mut process = self.backend.spawn(argv, OutputCaps::DEFAULT)?;
        let (exit, timed_out) = match self.wait_for_exit(&mut process, started, timeout) {
            Ok(Some(exit)) => (exit, false),
            Ok(None) => (self.kill_and_reap(&mut process), true),
            Err(error) => {
                let _exit = self.kill_and_reap(&mut process);
                return Err(error);
            }
        };
        if timed_out {
            log::warn!("{kind} did not end within {timeout:?} and was killed");
        }
        let output = process.finish(OUTPUT_GRACE);
        let elapsed = self.clock.now().saturating_duration_since(started);
        Ok(CommandOutput {
            kind,
            exit,
            timed_out,
            output,
            elapsed,
        })
    }

    /// Sends the kill signal and waits up to [`KILL_GRACE`] for the process
    /// to end. Returns [`ExitState::Unknown`] when it does not end.
    fn kill_and_reap(&self, process: &mut B::Process) -> ExitState {
        if let Err(error) = process.kill() {
            log::warn!("kill failed: {error}");
        }
        let since = self.clock.now();
        match self.wait_for_exit(process, since, KILL_GRACE) {
            Ok(Some(exit)) => exit,
            Ok(None) => {
                log::warn!("process did not end within {KILL_GRACE:?} after the kill signal");
                ExitState::Unknown
            }
            Err(error) => {
                log::warn!("could not read the process state after the kill signal: {error}");
                ExitState::Unknown
            }
        }
    }

    /// Waits until the process ends or `limit` has passed since `since`.
    /// Returns `None` at the limit.
    fn wait_for_exit(
        &self,
        process: &mut B::Process,
        since: Instant,
        limit: Duration,
    ) -> Result<Option<ExitState>, ExecError> {
        for _ in 0..MAX_WAIT_STEPS {
            if let Some(exit) = process.try_wait()? {
                return Ok(Some(exit));
            }
            let waited = self.clock.now().saturating_duration_since(since);
            let Some(left) = limit.checked_sub(waited).filter(|left| !left.is_zero()) else {
                return Ok(None);
            };
            // The process type that has an exit event blocks on it until the process ends or
            // `left` passes. Only a process with no event (a test fake with a fake clock) is
            // checked again after a clock wait.
            if process.wait_event(left).is_none() {
                self.clock.sleep(left.min(EXIT_POLL_INTERVAL));
            }
        }
        Ok(None)
    }
}

/// The first non-empty line of [`bytes`], without control characters and at most
/// [`FIRST_LINE_LIMIT`] characters, for a log line.
fn first_line(bytes: &[u8]) -> String {
    String::from_utf8_lossy(bytes)
        .lines()
        .map(str::trim)
        .find(|line| !line.is_empty())
        .map(|line| {
            line.chars()
                .filter(|c| !c.is_control())
                .take(FIRST_LINE_LIMIT)
                .collect()
        })
        .unwrap_or_default()
}

/// The longest part of a tool message that goes to the log.
const FIRST_LINE_LIMIT: usize = 160;

#[cfg(test)]
mod first_line_tests {
    use super::{FIRST_LINE_LIMIT, first_line};

    #[test]
    fn takes_the_first_non_empty_line_and_drops_control_characters() {
        assert_eq!(
            first_line(b"\n  iptables: No chain/target/match by that name.\x07\nsecond"),
            "iptables: No chain/target/match by that name."
        );
    }

    #[test]
    fn an_empty_or_blank_output_gives_an_empty_line() {
        assert_eq!(first_line(b""), "");
        assert_eq!(first_line(b" \n\t\n"), "");
    }

    #[test]
    fn a_long_line_is_cut() {
        let long = vec![b'a'; FIRST_LINE_LIMIT + 50];
        assert_eq!(first_line(&long).chars().count(), FIRST_LINE_LIMIT);
    }
}
