//! The real process backend.
//!
//! It starts a fixed program by its absolute path. The standard library execs
//! that file directly: no shell parses the arguments and no `PATH` search
//! happens. The child gets an empty environment except a fixed `PATH`, `/` as
//! its working folder, no stdin, and two piped outputs. A reader thread per
//! pipe keeps draining after its cap, so the child never blocks on output.
//!
//! Each child leads its own process group. A kill goes to the whole group, so
//! a helper process that the command started cannot outlive the timeout.

use std::io::{self, Read};
use std::os::fd::OwnedFd;
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::process::{Child, Command, ExitStatus, Stdio};
use std::sync::mpsc::{self, Receiver};
use std::thread;
use std::time::{Duration, Instant};

use rustix::event::{PollFd, PollFlags, Timespec, poll};
use rustix::io::Errno;
use rustix::process::{Pid, Signal, WaitId, WaitIdOptions, kill_process_group, waitid};

use crate::argv::Argv;
use crate::capture::{CappedBuffer, CapturedOutput, OutputCaps};
use crate::error::ExecError;
use crate::helper::RemoteProcess;
use crate::runner::{ExecBackend, ExitState, ExitWait, RunningProcess};

/// The only environment value a child gets.
pub const CHILD_PATH: &str = "/system/bin:/vendor/bin";
const READ_CHUNK_BYTES: usize = 4096;
/// The longest wait for a killed process to end when it is dropped before it ended.
const DROP_REAP_WINDOW: Duration = Duration::from_millis(500);

/// Starts fixed commands as real processes.
#[derive(Debug, Default, Clone, Copy)]
pub struct SystemBackend;

/// A started process: a local child, or a process in the exec helper
/// ([`crate::helper`]) when the daemon started one. Dropping it before it
/// ended kills it.
#[derive(Debug)]
pub struct SystemProcess {
    inner: Inner,
}

#[derive(Debug)]
enum Inner {
    Local(LocalProcess),
    Remote(RemoteProcess),
}

/// A real started child. Dropping it before it ended kills its process
/// group and waits a short, bounded time to reap it.
#[derive(Debug)]
struct LocalProcess {
    child: Child,
    group: Pid,
    /// A descriptor that becomes readable when the child ends. `None` when the kernel has no
    /// `pidfd_open` (before Linux 5.3).
    pidfd: Option<OwnedFd>,
    reaped: bool,
    stdout: Option<Receiver<CappedBuffer>>,
    stderr: Option<Receiver<CappedBuffer>>,
}

impl ExecBackend for SystemBackend {
    type Process = SystemProcess;

    fn spawn(&self, argv: &Argv, caps: OutputCaps) -> Result<SystemProcess, ExecError> {
        // After the daemon started the exec helper (before its seccomp filter), every
        // program starts there, so the child gets no filter.
        if let Some(helper) = crate::helper::active() {
            return helper.spawn(argv, caps).map(|process| SystemProcess {
                inner: Inner::Remote(process),
            });
        }
        // Command::new is banned in the rest of the bridge. Here it gets only a
        // fixed absolute program path, and the arguments come from checked,
        // typed fields of a fixed command.
        #[allow(
            clippy::disallowed_methods,
            reason = "nj-exec is the only place that starts processes, and only fixed commands"
        )]
        let mut command = Command::new(argv.resolved_path());
        command
            .args(argv.args())
            .env_clear()
            .env("PATH", CHILD_PATH)
            .current_dir("/")
            .process_group(0)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        let mut child = command
            .spawn()
            .map_err(|error| ExecError::Spawn(error.kind()))?;
        // process_group(0) makes the child the leader of a new group whose id
        // is the child pid.
        let group = Pid::from_child(&child);
        let pidfd = open_pidfd(group);
        let stdout = child
            .stdout
            .take()
            .and_then(|pipe| spawn_reader(pipe, caps.stdout));
        let stderr = child
            .stderr
            .take()
            .and_then(|pipe| spawn_reader(pipe, caps.stderr));
        Ok(SystemProcess {
            inner: Inner::Local(LocalProcess {
                child,
                group,
                pidfd,
                reaped: false,
                stdout,
                stderr,
            }),
        })
    }
}

impl RunningProcess for SystemProcess {
    fn try_wait(&mut self) -> Result<Option<ExitState>, ExecError> {
        match &mut self.inner {
            Inner::Local(process) => process.try_wait(),
            Inner::Remote(process) => process.try_wait(),
        }
    }

    fn kill(&mut self) -> Result<(), ExecError> {
        match &mut self.inner {
            Inner::Local(process) => process.kill(),
            Inner::Remote(process) => process.kill(),
        }
    }

    fn finish(self, grace: Duration) -> CapturedOutput {
        match self.inner {
            Inner::Local(process) => process.finish(grace),
            Inner::Remote(process) => process.finish(grace),
        }
    }

    fn exit_watch(&self) -> Option<Box<dyn ExitWait>> {
        match &self.inner {
            Inner::Local(process) => process.exit_watch(),
            Inner::Remote(process) => process.exit_watch(),
        }
    }

    fn wait_event(&mut self, limit: Duration) -> Option<bool> {
        match &mut self.inner {
            Inner::Local(process) => process.wait_event(limit),
            Inner::Remote(process) => process.wait_event(limit),
        }
    }
}

impl RunningProcess for LocalProcess {
    fn try_wait(&mut self) -> Result<Option<ExitState>, ExecError> {
        match self.child.try_wait() {
            Ok(Some(status)) => {
                self.reaped = true;
                Ok(Some(exit_state(status)))
            }
            Ok(None) => Ok(None),
            Err(error) => Err(ExecError::Wait(error.kind())),
        }
    }

    fn kill(&mut self) -> Result<(), ExecError> {
        // After the reap the group id can belong to a new process, so a reaped
        // child is never signalled. Before the reap the zombie or live leader
        // keeps the group id reserved.
        if self.reaped {
            return Ok(());
        }
        match kill_process_group(self.group, Signal::KILL) {
            Ok(()) => Ok(()),
            Err(group_error) => {
                log::warn!("could not kill the process group: {group_error}");
                // Fall back to the leader alone.
                self.child
                    .kill()
                    .map_err(|error| ExecError::Kill(error.kind()))
            }
        }
    }

    fn finish(mut self, grace: Duration) -> CapturedOutput {
        let deadline = Instant::now().checked_add(grace);
        let stdout = collect(self.stdout.take(), deadline);
        let stderr = collect(self.stderr.take(), deadline);
        CapturedOutput::from_buffers(stdout, stderr)
    }

    fn exit_watch(&self) -> Option<Box<dyn ExitWait>> {
        Some(Box::new(PidWait {
            pid: self.group,
            pidfd: self.pidfd.as_ref().and_then(|fd| fd.try_clone().ok()),
        }))
    }
}

/// Blocks until a child ends. With a pidfd it waits in `poll`, with a time limit. Without one it
/// waits in `waitid` and leaves the child for its owner to reap, which has no time limit.
#[derive(Debug)]
struct PidWait {
    pid: Pid,
    pidfd: Option<OwnedFd>,
}

impl ExitWait for PidWait {
    fn wait(&self, limit: Option<Duration>) -> Option<bool> {
        if let Some(fd) = &self.pidfd {
            let timeout = limit.map(|limit| Timespec {
                tv_sec: i64::try_from(limit.as_secs()).unwrap_or(i64::MAX),
                tv_nsec: i64::from(limit.subsec_nanos()),
            });
            let mut fds = [PollFd::new(fd, PollFlags::IN)];
            loop {
                match poll(&mut fds, timeout.as_ref()) {
                    Ok(0) => return Some(false),
                    Ok(_) => return Some(true),
                    Err(Errno::INTR) => {}
                    Err(_) => return None,
                }
            }
        }
        if limit.is_some() {
            return None;
        }
        loop {
            match waitid(
                WaitId::Pid(self.pid),
                WaitIdOptions::EXITED | WaitIdOptions::NOWAIT,
            ) {
                Ok(_) => return Some(true),
                Err(Errno::INTR) => {}
                // Already reaped: it ended.
                Err(Errno::CHILD) => return Some(true),
                Err(_) => return None,
            }
        }
    }
}

/// Blocks until every process of `pids` ended or `limit` passes. A process that is not there
/// counts as ended. Any process can be watched, not only a child. `None` when the kernel has no
/// `pidfd_open`.
pub fn wait_pids_end(pids: &[u32], limit: Duration) -> Option<bool> {
    let mut fds: Vec<OwnedFd> = Vec::with_capacity(pids.len());
    for raw in pids {
        let Some(pid) = i32::try_from(*raw).ok().and_then(Pid::from_raw) else {
            continue;
        };
        match open_pidfd_checked(pid) {
            Ok(fd) => fds.push(fd),
            Err(Errno::SRCH) => {}
            Err(_) => return None,
        }
    }
    let deadline = Instant::now().checked_add(limit);
    while !fds.is_empty() {
        let left = deadline.map_or(limit, |at| at.saturating_duration_since(Instant::now()));
        let timeout = Timespec {
            tv_sec: i64::try_from(left.as_secs()).unwrap_or(i64::MAX),
            tv_nsec: i64::from(left.subsec_nanos()),
        };
        let mut set: Vec<PollFd<'_>> = fds
            .iter()
            .map(|fd| PollFd::new(fd, PollFlags::IN))
            .collect();
        match poll(&mut set, Some(&timeout)) {
            Ok(0) => return Some(false),
            Ok(_) => {}
            Err(Errno::INTR) => continue,
            Err(_) => return None,
        }
        let ended: Vec<bool> = set
            .iter()
            .map(|entry| {
                entry
                    .revents()
                    .intersects(PollFlags::IN | PollFlags::HUP | PollFlags::ERR)
            })
            .collect();
        drop(set);
        let mut flags = ended.into_iter();
        fds.retain(|_| !flags.next().unwrap_or(false));
    }
    Some(true)
}

/// [`open_pidfd`] with the error, for a process that may not exist.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn open_pidfd_checked(pid: Pid) -> Result<OwnedFd, Errno> {
    nj_qrtr::sys::pidfd_open(pid.as_raw_nonzero().get())
        .map_err(|e| Errno::from_io_error(&e).unwrap_or(Errno::IO))
}

/// A host without `pidfd_open`.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn open_pidfd_checked(_pid: Pid) -> Result<OwnedFd, Errno> {
    Err(Errno::NOSYS)
}

/// Opens a descriptor that becomes readable when the child `pid` ends.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn open_pidfd(pid: Pid) -> Option<OwnedFd> {
    open_pidfd_checked(pid).ok()
}

/// A host without `pidfd_open`: the waits use `waitid` and the fallback.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn open_pidfd(_pid: Pid) -> Option<OwnedFd> {
    None
}

impl Drop for LocalProcess {
    fn drop(&mut self) {
        if self.reaped {
            return;
        }
        if RunningProcess::kill(self).is_err() {
            log::warn!("could not kill a dropped process");
        }
        let deadline = Instant::now().checked_add(DROP_REAP_WINDOW);
        loop {
            match self.child.try_wait() {
                Ok(Some(_)) => {
                    self.reaped = true;
                    return;
                }
                Ok(None) => {}
                Err(_) => return,
            }
            let left = deadline.map_or(Duration::ZERO, |at| {
                at.saturating_duration_since(Instant::now())
            });
            if left.is_zero() {
                break;
            }
            // Block until the killed child ends. A process with no exit event is left to end
            // by itself: it was killed, and no timer checks it.
            if self.wait_event(left) != Some(true) {
                break;
            }
        }
        log::warn!("a dropped process did not end within the reap window");
    }
}

fn exit_state(status: ExitStatus) -> ExitState {
    status
        .code()
        .map(ExitState::Code)
        .or_else(|| status.signal().map(ExitState::Signal))
        .unwrap_or(ExitState::Unknown)
}

/// Starts a thread that reads `pipe` to end of file into a capped buffer and
/// sends the buffer once. Returns `None` when the thread cannot start; the
/// output is then reported as not complete.
fn spawn_reader<R: Read + Send + 'static>(
    mut pipe: R,
    cap: usize,
) -> Option<Receiver<CappedBuffer>> {
    let (sender, receiver) = mpsc::sync_channel(1);
    let started = thread::Builder::new()
        .name("nj-exec-pipe".to_owned())
        .spawn(move || {
            let mut buffer = CappedBuffer::new(cap);
            let mut chunk = [0u8; READ_CHUNK_BYTES];
            loop {
                match pipe.read(&mut chunk) {
                    Ok(0) => break,
                    Ok(read) => buffer.push(chunk.get(..read).unwrap_or_default()),
                    Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
                    Err(_) => {
                        buffer.mark_read_error();
                        break;
                    }
                }
            }
            // The runner can stop waiting before the pipe closes. A send to a
            // closed channel is then expected and harmless.
            let _ = sender.send(buffer);
        });
    match started {
        Ok(_) => Some(receiver),
        Err(error) => {
            log::warn!("could not start an output reader: {error}");
            None
        }
    }
}

/// Waits until `deadline` for the reader result. `None` when the reader did
/// not finish in time, for example when a grandchild still holds the pipe.
fn collect(
    receiver: Option<Receiver<CappedBuffer>>,
    deadline: Option<Instant>,
) -> Option<CappedBuffer> {
    let receiver = receiver?;
    let wait = deadline.map_or(Duration::ZERO, |deadline| {
        deadline.saturating_duration_since(Instant::now())
    });
    receiver.recv_timeout(wait).ok()
}
