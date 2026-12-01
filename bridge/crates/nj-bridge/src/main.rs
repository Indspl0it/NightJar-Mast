//! Bridge binary: command line, daemon, wiring, threads and panic hook.
//!
//! This file does not change when a component is added. Each component registers through its
//! own file in `src/wiring/`, which `build.rs` finds.
//!
//! Exit codes: 0 success, 1 failure, 2 command line error, 3 the build has no step for the
//! command, 4 another bridge process is running, 101 panic.
//!
//! The bridge runs only on Android (and builds on Linux for tests). On any other host the
//! binary is a stub that refuses to start with exit code 1, so the workspace still builds and
//! tests there.

#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

#[cfg(any(target_os = "linux", target_os = "android"))]
mod backend;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod boot;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod cli;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod restart_record;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod runtime;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod service_wait;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod uevents;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod uninstall;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod wiring;

use std::io::Write;
use std::process::ExitCode;

#[cfg(any(target_os = "linux", target_os = "android"))]
use cli::Command;
#[cfg(any(target_os = "linux", target_os = "android"))]
use runtime::{DaemonReport, HookOutcome, InstanceLock, LockError, ShutdownHandle, StateDir};
#[cfg(any(target_os = "linux", target_os = "android"))]
use wiring::Registry;

/// The command finished without an error.
#[cfg(any(target_os = "linux", target_os = "android"))]
const EXIT_OK: u8 = 0;
/// The command failed.
const EXIT_FAILURE: u8 = 1;
/// The command line is not valid.
#[cfg(any(target_os = "linux", target_os = "android"))]
const EXIT_USAGE: u8 = 2;
/// This build has no step for the command.
#[cfg(any(target_os = "linux", target_os = "android"))]
const EXIT_NOT_AVAILABLE: u8 = 3;
/// Another bridge process holds the instance lock.
#[cfg(any(target_os = "linux", target_os = "android"))]
const EXIT_BUSY: u8 = 4;

/// A host that is not Linux or Android: the bridge needs QRTR, sysfs and Unix sockets, so it
/// refuses to start.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn main() -> ExitCode {
    let _ = writeln!(
        std::io::stderr(),
        "nightjar bridge: this host is not supported, the bridge runs on Android only"
    );
    ExitCode::from(EXIT_FAILURE)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn main() -> ExitCode {
    // Magisk runs the module scripts with umask 0 and the bridge inherits it. Files and folders of
    // the bridge are for root only: any file that another uid must read sets its mode itself
    // (the mdlog folders set `0770` and owner `shell` explicitly). The exec helper and the fixed
    // commands it starts inherit this mask too.
    rustix::process::umask(rustix::fs::Mode::from_bits_truncate(0o077));
    // The exec helper: the daemon starts the bridge program again with this one hidden word,
    // before it installs its seccomp filter. The helper starts the fixed commands for it.
    if std::env::args_os().nth(1).as_deref()
        == Some(std::ffi::OsStr::new(nj_exec::helper::HELPER_WORD))
        && std::env::args_os().nth(2).is_none()
    {
        nj_exec::helper::serve_stdio();
        return ExitCode::from(EXIT_OK);
    }
    let invocation = match cli::parse(std::env::args_os().skip(1)) {
        Ok(invocation) => invocation,
        Err(err) => {
            let _ = writeln!(
                std::io::stderr(),
                "nightjar-mast-bridge: {err}\n\n{}",
                cli::usage_text()
            );
            return ExitCode::from(EXIT_USAGE);
        }
    };

    // Help and version touch no file and need no root.
    if let Some(code) = print_info(invocation.command) {
        return ExitCode::from(code);
    }

    let state = StateDir::new(invocation.state_dir.clone());
    // The panic hook comes first, so that a panic in any later step leaves a crash report.
    runtime::install_panic_hook(state.crash_dir());
    let prepared = state.prepare();
    let log_dir = prepared.is_ok().then(|| state.log_dir());
    let log_error = runtime::init_logging(log_dir.as_deref(), invocation.verbose);
    let code = run(
        invocation.command,
        invocation.daemon,
        &state,
        prepared,
        log_error,
    );
    log::logger().flush();
    ExitCode::from(code)
}

/// Runs a command that needs the state directory and the instance lock.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn run(
    command: Command,
    daemon: cli::DaemonOptions,
    state: &StateDir,
    prepared: std::io::Result<()>,
    log_error: Option<std::io::Error>,
) -> u8 {
    if let Err(err) = prepared {
        log::error!(
            "state directory {} is not usable: {err}",
            state.root().display()
        );
        return EXIT_FAILURE;
    }
    if let Some(err) = log_error {
        log::warn!("log file is not available, logcat only: {err}");
    }
    let _lock = match InstanceLock::acquire(&state.run_dir()) {
        Ok(lock) => lock,
        Err(LockError::Busy) => {
            log::error!(
                "another bridge process is running; {} stops",
                command.word()
            );
            return EXIT_BUSY;
        }
        Err(LockError::Io(err)) => {
            log::error!("instance lock is not available: {err}");
            return EXIT_FAILURE;
        }
    };
    execute(command, daemon, wiring::collect(), state)
}

/// Prints the help or version text. Returns `None` for every other command.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn print_info(command: Command) -> Option<u8> {
    let text = match command {
        Command::Help => cli::usage_text(),
        Command::Version => cli::version_text(),
        Command::Daemon { .. } | Command::RestoreAll => return None,
    };
    match std::io::stdout().write_all(text.as_bytes()) {
        Ok(()) => Some(EXIT_OK),
        Err(_) => Some(EXIT_FAILURE),
    }
}

/// Runs one command with the components that the wiring files registered.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn execute(
    command: Command,
    daemon: cli::DaemonOptions,
    registry: Registry,
    state: &StateDir,
) -> u8 {
    match command {
        Command::Daemon { stop_on_stdin_eof } => {
            log::info!(
                "daemon starts: level {}, boot {}, app uid {}",
                daemon.level.word(),
                daemon.boot,
                if daemon.app_uid.is_some() {
                    "given"
                } else {
                    "not given"
                }
            );
            if let Err(err) = boot::prepare(&daemon, state.root()) {
                log::error!("daemon refused: {err}");
                return EXIT_FAILURE;
            }
            install_socket_filter();
            let shutdown = ShutdownHandle::new();
            // Kept until the process ends, so that a late signal never stops the shutdown steps.
            let _signals = match runtime::watch_signals(shutdown.clone()) {
                Ok(handle) => handle,
                Err(err) => {
                    log::error!("signal watcher did not start: {err}");
                    return EXIT_FAILURE;
                }
            };
            if stop_on_stdin_eof && let Err(err) = runtime::watch_stdin(shutdown.clone()) {
                log::error!("standard input watcher did not start: {err}");
                return EXIT_FAILURE;
            }
            let report = runtime::run_daemon(registry, state, &shutdown);
            // After an app uninstall the clean-up ran; delete the state folder last.
            uninstall::finish(state.root());
            daemon_exit_code(&report)
        }
        Command::RestoreAll => maintenance_exit_code(
            command.word(),
            runtime::run_hooks("restore", registry.restores(), state.root()),
        ),
        Command::Version | Command::Help => print_info(command).unwrap_or(EXIT_OK),
    }
}

/// Starts the exec helper, then puts the seccomp socket filter on every thread of the daemon.
/// The filter refuses every socket family except unix, qrtr and netlink, so the daemon itself
/// can never open a network socket. The helper starts first and has no filter, because
/// `iptables` needs an `AF_INET` raw socket; every fixed command starts there from then on.
/// Without the helper the filter is installed anyway: the daemon never gets a network socket. The
/// commands that need one, the firewall rules, then fail, so the firewall is not available. That
/// is logged once here as an error.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn install_socket_filter() {
    if let Err(err) = nj_exec::helper::start(std::path::Path::new("/proc/self/exe")) {
        log::error!(
            "exec helper did not start ({err}); the firewall is not available, \
             and the socket filter is installed without it"
        );
    }
    match nj_sandbox::seccomp::install_all_threads() {
        Ok(()) => log::info!(
            "socket filter installed: {}",
            nj_sandbox::seccomp::describe()
        ),
        Err(err) => log::warn!("socket filter not installed: {err}"),
    }
}

/// Logs the daemon summary and picks the exit code.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn daemon_exit_code(report: &DaemonReport) -> u8 {
    log::info!(
        "daemon summary: reason {}, start failed {}, threads not stopped {}, \
         transports not closed {:?}, threads panicked {}, {}",
        report.reason.unwrap_or("none"),
        report.start_failed,
        report.leaked_threads,
        report.leaked_transports,
        report.panicked_threads,
        report.stats
    );
    let threads_bad = report.leaked_threads > 0 || report.panicked_threads > 0;
    if report.start_failed || threads_bad {
        EXIT_FAILURE
    } else {
        EXIT_OK
    }
}

/// Reports a maintenance command result on standard output and picks the exit code.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn maintenance_exit_code(word: &str, outcome: HookOutcome) -> u8 {
    let (code, line) = match outcome {
        HookOutcome::NoneRegistered => (
            EXIT_NOT_AVAILABLE,
            format!("{word}: this build has no step for this command"),
        ),
        HookOutcome::Done { ran, failed: 0 } => (EXIT_OK, format!("{word}: {ran} steps done")),
        HookOutcome::Done { ran, failed } => (
            EXIT_FAILURE,
            format!("{word}: {failed} of {ran} steps failed"),
        ),
    };
    if code == EXIT_OK {
        log::info!("{line}");
    } else {
        log::error!("{line}");
    }
    let _ = writeln!(std::io::stdout(), "{line}");
    code
}

#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod tests {
    use super::*;
    use crate::runtime::StatsSnapshot;
    use nj_core::BridgeError;
    use std::path::{Path, PathBuf};

    fn state() -> StateDir {
        StateDir::new(PathBuf::from("/nonexistent/nightjar-test"))
    }

    fn ok_step(_dir: &Path) -> Result<(), BridgeError> {
        Ok(())
    }

    fn failing_step(_dir: &Path) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported { what: "test" })
    }

    fn report() -> DaemonReport {
        DaemonReport {
            reason: Some("test"),
            start_failed: false,
            leaked_threads: 0,
            leaked_transports: Vec::new(),
            panicked_threads: 0,
            stats: StatsSnapshot::default(),
        }
    }

    #[test]
    fn maintenance_commands_without_steps_report_not_available() {
        assert_eq!(
            execute(
                Command::RestoreAll,
                cli::DaemonOptions::default(),
                Registry::default(),
                &state()
            ),
            EXIT_NOT_AVAILABLE
        );
    }

    #[test]
    fn maintenance_commands_run_their_registered_steps() {
        let mut registry = Registry::default();
        registry.add_restore_all("journal", ok_step);
        assert_eq!(
            execute(
                Command::RestoreAll,
                cli::DaemonOptions::default(),
                registry,
                &state()
            ),
            EXIT_OK
        );

        let mut registry = Registry::default();
        registry.add_restore_all("journal", failing_step);
        assert_eq!(
            execute(
                Command::RestoreAll,
                cli::DaemonOptions::default(),
                registry,
                &state()
            ),
            EXIT_FAILURE
        );
    }

    #[test]
    fn version_and_help_succeed() {
        assert_eq!(print_info(Command::Version), Some(EXIT_OK));
        assert_eq!(print_info(Command::Help), Some(EXIT_OK));
        assert_eq!(print_info(Command::RestoreAll), None);
        assert_eq!(
            execute(
                Command::Version,
                cli::DaemonOptions::default(),
                Registry::default(),
                &state()
            ),
            EXIT_OK
        );
    }

    #[test]
    fn clean_daemon_run_exits_zero() {
        assert_eq!(daemon_exit_code(&report()), EXIT_OK);
    }

    #[test]
    fn daemon_problems_exit_with_failure() {
        let mut start = report();
        start.start_failed = true;
        assert_eq!(daemon_exit_code(&start), EXIT_FAILURE);

        let mut leaked = report();
        leaked.leaked_threads = 1;
        assert_eq!(daemon_exit_code(&leaked), EXIT_FAILURE);

        let mut panicked = report();
        panicked.panicked_threads = 1;
        assert_eq!(daemon_exit_code(&panicked), EXIT_FAILURE);
    }

    #[test]
    fn unusable_state_directory_fails_before_the_lock() {
        let err = std::io::Error::from(std::io::ErrorKind::PermissionDenied);
        assert_eq!(
            run(
                Command::RestoreAll,
                cli::DaemonOptions::default(),
                &state(),
                Err(err),
                None
            ),
            EXIT_FAILURE
        );
    }

    #[test]
    fn exit_codes_are_distinct_and_panic_code_is_101() {
        let codes = [
            EXIT_OK,
            EXIT_FAILURE,
            EXIT_USAGE,
            EXIT_NOT_AVAILABLE,
            EXIT_BUSY,
        ];
        for (i, a) in codes.iter().enumerate() {
            for b in codes.iter().skip(i.saturating_add(1)) {
                assert_ne!(a, b);
            }
        }
        assert_eq!(runtime::PANIC_EXIT_CODE, 101);
    }
}
