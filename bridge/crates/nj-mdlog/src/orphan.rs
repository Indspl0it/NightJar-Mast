//! A `diag_mdlog` that an earlier run of the bridge left behind.
//!
//! The bridge starts `diag_mdlog` in its own process group. When the bridge is killed (the
//! system kills it for memory, a crash, an update), the logger keeps running with its masks set
//! and its parent gone. The next bridge then sees a logger that is not its child, takes it for
//! the tool of another user and leaves the modem logs alone: the live log stream would stay off
//! until the phone restarts, and the old logger would keep filling the output folder.
//!
//! [`stop_orphan_logger`] finds such a logger by its own output folder in its command line (no
//! other tool writes there) and asks it to stop with the fixed `diag_mdlog -k` command, so it
//! clears its masks. It never kills a process and never touches a logger with another output
//! folder: that one belongs to another tool.

use std::path::Path;
use std::time::Duration;

use nj_diag::stream::others::find_orphan_loggers;
use nj_exec::{Clock, ExecBackend, FixedCommand, MdlogAction, Runner};

/// How long the bridge waits for the orphan to end after the stop command.
pub const ORPHAN_STOP_WAIT: Duration = Duration::from_secs(5);

/// What [`stop_orphan_logger`] did.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OrphanStop {
    /// No orphan logger was found. Nothing ran.
    NoneFound,
    /// The orphan was asked to stop and ended.
    Stopped,
    /// The orphan was asked to stop and still runs after [`ORPHAN_STOP_WAIT`], the stop command
    /// did not run, or the system cannot wait for a process to end. It is left as it is.
    StillRunning,
}

/// Asks an orphan logger of the bridge to stop, and waits until it ends.
///
/// `marker` is the output folder of the bridge logger (`diag_mdlog -o`). `own_pid` is the bridge
/// process: its own children are not orphans.
pub fn stop_orphan_logger<B: ExecBackend, C: Clock>(
    runner: &Runner<B, C>,
    clock: &C,
    proc_root: &Path,
    own_pid: u32,
    marker: &str,
) -> OrphanStop {
    let orphans = find_orphan_loggers(proc_root, own_pid, marker);
    if orphans.is_empty() {
        return OrphanStop::NoneFound;
    }
    log::warn!(
        "mdlog: a logger of an earlier bridge run still runs ({} process); asking it to stop",
        orphans.len()
    );
    let stop = runner.run(&FixedCommand::DiagMdlog {
        action: MdlogAction::Stop,
    });
    match stop {
        Ok(output) if output.succeeded() => {}
        Ok(output) => log::warn!(
            "mdlog: the stop command for the old logger ended with {:?}",
            output.exit
        ),
        Err(err) => log::warn!("mdlog: the stop command for the old logger did not run: {err}"),
    }
    let start = clock.now();
    loop {
        let remaining = find_orphan_loggers(proc_root, own_pid, marker);
        if remaining.is_empty() {
            log::info!("mdlog: the old logger has ended");
            return OrphanStop::Stopped;
        }
        let left = ORPHAN_STOP_WAIT.saturating_sub(clock.now().saturating_duration_since(start));
        if left.is_zero() {
            log::warn!("mdlog: the old logger still runs; it is left as it is");
            return OrphanStop::StillRunning;
        }
        // Block until the logger processes end or the wait limit passes. When the clock cannot
        // wait for processes (the kernel has no pidfd), the check above was the one check: no
        // timer loop. The orphan is reported as still running and left as it is.
        let pids: Vec<u32> = remaining.iter().map(|logger| logger.pid).collect();
        match clock.wait_processes_end(&pids, left) {
            Some(true) => {
                log::info!("mdlog: the old logger has ended");
                return OrphanStop::Stopped;
            }
            Some(false) => {}
            None => {
                log::warn!(
                    "mdlog: the end of the old logger cannot be awaited here; it is left as it is"
                );
                return OrphanStop::StillRunning;
            }
        }
    }
}
