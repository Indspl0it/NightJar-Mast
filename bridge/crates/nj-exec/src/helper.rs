//! The exec helper: a child process that starts the fixed commands for the daemon.
//!
//! The daemon installs a seccomp filter that refuses every socket family except unix, qrtr and
//! netlink. A filter is inherited by every child, and `iptables` needs an `AF_INET` raw socket.
//! So the daemon starts this helper first, before it installs the filter, and from then on every
//! fixed command starts in the helper, which has no filter:
//!
//! * [`start`] starts the helper (the bridge program itself with a fixed hidden word) with piped
//!   standard input and output, and makes it the process-wide helper. From then on
//!   [`crate::SystemBackend`] sends every start to it.
//! * [`serve`] is the helper side. It reads requests from standard input and writes replies to
//!   standard output. It starts each program with the normal process backend, polls it, and
//!   reports its end and its captured output. When its input ends (the daemon ended), it kills
//!   every process that still runs and returns.
//!
//! The helper starts only programs of the fixed list ([`Program`]), found by their index in
//! [`Program::ALL`], with no shell. Only the daemon that started it can write to its input.
//! The argument vectors come from the typed fixed commands of the daemon; the helper checks
//! their count and length again.
//!
//! Frames: a 4-byte little-endian body length, then the body. Requests: `spawn` (1) with the
//! program index, the two output caps and the arguments; `kill` (2). Replies: `started` (1),
//! `failed` (2) with an error kind, `done` (3) with the exit state and the captured output.

use std::collections::HashMap;
use std::io::{self, Read, Write};
use std::path::Path;
use std::process::{Child, ChildStdin, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender, TryRecvError};
use std::sync::{Arc, Condvar, Mutex, OnceLock, PoisonError};
use std::thread;
use std::time::Duration;

use crate::argv::{Argv, Program};
use crate::capture::{CapturedOutput, OutputCaps};
use crate::error::ExecError;
use crate::runner::{ExecBackend, ExitState, ExitWait, RunningProcess};
use crate::system::{SystemBackend, SystemProcess};

/// The hidden program word that makes the bridge program run as the helper.
pub const HELPER_WORD: &str = "exec-helper";

/// The largest frame body, in bytes. The output caps are far below it.
pub const MAX_FRAME: usize = 1_048_576;

/// The most arguments of one command.
pub const MAX_ARGS: usize = 64;

/// The longest argument, in bytes.
pub const MAX_ARG_LEN: usize = 4096;

/// The most processes that run in the helper at the same time.
pub const MAX_RUNNING: usize = 16;

/// The time the helper waits for the output readers after a process ended.
const OUTPUT_GRACE: Duration = Duration::from_secs(2);

/// The longest wait for the `started` or `failed` reply.
const START_WAIT: Duration = Duration::from_secs(5);

const REQ_SPAWN: u8 = 1;
const REQ_KILL: u8 = 2;
const REP_STARTED: u8 = 1;
const REP_FAILED: u8 = 2;
const REP_DONE: u8 = 3;

const EXIT_CODE: u8 = 0;
const EXIT_SIGNAL: u8 = 1;
const EXIT_UNKNOWN: u8 = 2;

/// One request to the helper.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Request {
    /// Start a program.
    Spawn {
        /// The request id, chosen by the daemon.
        id: u64,
        /// The program.
        program: Program,
        /// The arguments.
        args: Vec<String>,
        /// The output caps.
        caps: OutputCaps,
    },
    /// Kill the process of a request.
    Kill {
        /// The request id.
        id: u64,
    },
}

/// One reply of the helper.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Reply {
    /// The process started.
    Started,
    /// The process did not start.
    Failed(io::ErrorKind),
    /// The process ended.
    Done {
        /// How it ended.
        exit: ExitState,
        /// What it wrote.
        output: CapturedOutput,
    },
}

/// A frame that is not valid. Nothing in it is used.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("helper frame not valid: {0}")]
pub struct FrameError(&'static str);

/// Reads values from a frame body.
struct Cursor<'a> {
    rest: &'a [u8],
}

impl<'a> Cursor<'a> {
    fn take(&mut self, len: usize) -> Result<&'a [u8], FrameError> {
        let (head, tail) = self
            .rest
            .split_at_checked(len)
            .ok_or(FrameError("too short"))?;
        self.rest = tail;
        Ok(head)
    }

    fn array<const N: usize>(&mut self) -> Result<[u8; N], FrameError> {
        self.take(N)?
            .try_into()
            .map_err(|_| FrameError("too short"))
    }

    fn u8(&mut self) -> Result<u8, FrameError> {
        Ok(u8::from_le_bytes(self.array()?))
    }

    fn u16(&mut self) -> Result<u16, FrameError> {
        Ok(u16::from_le_bytes(self.array()?))
    }

    fn u32(&mut self) -> Result<u32, FrameError> {
        Ok(u32::from_le_bytes(self.array()?))
    }

    fn i32(&mut self) -> Result<i32, FrameError> {
        Ok(i32::from_le_bytes(self.array()?))
    }

    fn u64(&mut self) -> Result<u64, FrameError> {
        Ok(u64::from_le_bytes(self.array()?))
    }

    fn bytes(&mut self, max: usize) -> Result<Vec<u8>, FrameError> {
        let len = usize::try_from(self.u32()?).map_err(|_| FrameError("length"))?;
        if len > max {
            return Err(FrameError("field too long"));
        }
        Ok(self.take(len)?.to_vec())
    }

    fn end(&self) -> Result<(), FrameError> {
        if self.rest.is_empty() {
            Ok(())
        } else {
            Err(FrameError("trailing bytes"))
        }
    }
}

fn put_bytes(out: &mut Vec<u8>, bytes: &[u8]) {
    let len = u32::try_from(bytes.len()).unwrap_or(u32::MAX);
    out.extend_from_slice(&len.to_le_bytes());
    out.extend_from_slice(
        bytes
            .get(..usize::try_from(len).unwrap_or(0))
            .unwrap_or_default(),
    );
}

fn program_index(program: Program) -> u8 {
    Program::ALL
        .iter()
        .position(|p| *p == program)
        .and_then(|i| u8::try_from(i).ok())
        .unwrap_or(u8::MAX)
}

/// Encodes a request body.
pub fn encode_request(request: &Request) -> Vec<u8> {
    let mut out = Vec::new();
    match request {
        Request::Spawn {
            id,
            program,
            args,
            caps,
        } => {
            out.push(REQ_SPAWN);
            out.extend_from_slice(&id.to_le_bytes());
            out.push(program_index(*program));
            out.extend_from_slice(&u32::try_from(caps.stdout).unwrap_or(u32::MAX).to_le_bytes());
            out.extend_from_slice(&u32::try_from(caps.stderr).unwrap_or(u32::MAX).to_le_bytes());
            out.extend_from_slice(&u16::try_from(args.len()).unwrap_or(u16::MAX).to_le_bytes());
            for arg in args {
                put_bytes(&mut out, arg.as_bytes());
            }
        }
        Request::Kill { id } => {
            out.push(REQ_KILL);
            out.extend_from_slice(&id.to_le_bytes());
        }
    }
    out
}

/// Decodes a request body. The program must be on the fixed list, and the arguments must be
/// within [`MAX_ARGS`] and [`MAX_ARG_LEN`], UTF-8 and free of NUL bytes.
///
/// # Errors
/// A [`FrameError`] for any other body.
pub fn decode_request(body: &[u8]) -> Result<Request, FrameError> {
    let mut cursor = Cursor { rest: body };
    let op = cursor.u8()?;
    let id = cursor.u64()?;
    let request = match op {
        REQ_SPAWN => {
            let index = usize::from(cursor.u8()?);
            let program = *Program::ALL
                .get(index)
                .ok_or(FrameError("unknown program"))?;
            let stdout = usize::try_from(cursor.u32()?).map_err(|_| FrameError("cap"))?;
            let stderr = usize::try_from(cursor.u32()?).map_err(|_| FrameError("cap"))?;
            let caps = OutputCaps {
                stdout: stdout.min(OutputCaps::DEFAULT.stdout),
                stderr: stderr.min(OutputCaps::DEFAULT.stderr),
            };
            let count = usize::from(cursor.u16()?);
            if count > MAX_ARGS {
                return Err(FrameError("too many arguments"));
            }
            let mut args = Vec::with_capacity(count);
            for _ in 0..count {
                let raw = cursor.bytes(MAX_ARG_LEN)?;
                if raw.contains(&0) {
                    return Err(FrameError("NUL in an argument"));
                }
                args.push(String::from_utf8(raw).map_err(|_| FrameError("argument not UTF-8"))?);
            }
            Request::Spawn {
                id,
                program,
                args,
                caps,
            }
        }
        REQ_KILL => Request::Kill { id },
        _ => return Err(FrameError("unknown request")),
    };
    cursor.end()?;
    Ok(request)
}

fn kind_code(kind: io::ErrorKind) -> u8 {
    match kind {
        io::ErrorKind::NotFound => 1,
        io::ErrorKind::PermissionDenied => 2,
        io::ErrorKind::WouldBlock => 3,
        io::ErrorKind::InvalidInput => 4,
        _ => 0,
    }
}

fn code_kind(code: u8) -> io::ErrorKind {
    match code {
        1 => io::ErrorKind::NotFound,
        2 => io::ErrorKind::PermissionDenied,
        3 => io::ErrorKind::WouldBlock,
        4 => io::ErrorKind::InvalidInput,
        _ => io::ErrorKind::Other,
    }
}

/// Encodes a reply body for request `id`.
pub fn encode_reply(id: u64, reply: &Reply) -> Vec<u8> {
    let mut out = Vec::new();
    match reply {
        Reply::Started => {
            out.push(REP_STARTED);
            out.extend_from_slice(&id.to_le_bytes());
        }
        Reply::Failed(kind) => {
            out.push(REP_FAILED);
            out.extend_from_slice(&id.to_le_bytes());
            out.push(kind_code(*kind));
        }
        Reply::Done { exit, output } => {
            out.push(REP_DONE);
            out.extend_from_slice(&id.to_le_bytes());
            let (tag, value) = match exit {
                ExitState::Code(code) => (EXIT_CODE, *code),
                ExitState::Signal(signal) => (EXIT_SIGNAL, *signal),
                ExitState::Unknown => (EXIT_UNKNOWN, 0),
            };
            out.push(tag);
            out.extend_from_slice(&value.to_le_bytes());
            out.push(u8::from(output.complete));
            out.extend_from_slice(&output.stdout_dropped.to_le_bytes());
            out.extend_from_slice(&output.stderr_dropped.to_le_bytes());
            put_bytes(&mut out, &output.stdout);
            put_bytes(&mut out, &output.stderr);
        }
    }
    out
}

/// Decodes a reply body into its request id and reply.
///
/// # Errors
/// A [`FrameError`] for a body that is not a valid reply.
pub fn decode_reply(body: &[u8]) -> Result<(u64, Reply), FrameError> {
    let mut cursor = Cursor { rest: body };
    let op = cursor.u8()?;
    let id = cursor.u64()?;
    let reply = match op {
        REP_STARTED => Reply::Started,
        REP_FAILED => Reply::Failed(code_kind(cursor.u8()?)),
        REP_DONE => {
            let tag = cursor.u8()?;
            let value = cursor.i32()?;
            let exit = match tag {
                EXIT_CODE => ExitState::Code(value),
                EXIT_SIGNAL => ExitState::Signal(value),
                EXIT_UNKNOWN => ExitState::Unknown,
                _ => return Err(FrameError("unknown exit tag")),
            };
            let complete = cursor.u8()? != 0;
            let stdout_dropped = cursor.u64()?;
            let stderr_dropped = cursor.u64()?;
            let stdout = cursor.bytes(OutputCaps::DEFAULT.stdout)?;
            let stderr = cursor.bytes(OutputCaps::DEFAULT.stderr)?;
            Reply::Done {
                exit,
                output: CapturedOutput {
                    stdout,
                    stderr,
                    stdout_dropped,
                    stderr_dropped,
                    complete,
                },
            }
        }
        _ => return Err(FrameError("unknown reply")),
    };
    cursor.end()?;
    Ok((id, reply))
}

/// Writes one frame.
///
/// # Errors
/// The write error, or `InvalidInput` for a body over [`MAX_FRAME`].
pub fn write_frame(out: &mut dyn Write, body: &[u8]) -> io::Result<()> {
    if body.len() > MAX_FRAME {
        return Err(io::Error::from(io::ErrorKind::InvalidInput));
    }
    let len =
        u32::try_from(body.len()).map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
    out.write_all(&len.to_le_bytes())?;
    out.write_all(body)?;
    out.flush()
}

/// Reads one frame. `Ok(None)` at the end of the input before a frame starts.
///
/// # Errors
/// The read error, `UnexpectedEof` inside a frame, or `InvalidData` for a length over
/// [`MAX_FRAME`].
pub fn read_frame(input: &mut dyn Read) -> io::Result<Option<Vec<u8>>> {
    let mut len = [0u8; 4];
    match input.read_exact(&mut len) {
        Ok(()) => {}
        Err(err) if err.kind() == io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(err) => return Err(err),
    }
    let len = usize::try_from(u32::from_le_bytes(len))
        .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))?;
    if len > MAX_FRAME {
        return Err(io::Error::from(io::ErrorKind::InvalidData));
    }
    let mut body = vec![0u8; len];
    input.read_exact(&mut body)?;
    Ok(Some(body))
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

// ---------------------------------------------------------------------------------------------
// Helper side.

type Running = Arc<Mutex<HashMap<u64, SystemProcess>>>;
type Output = Arc<Mutex<Box<dyn Write + Send>>>;

fn send(out: &Output, id: u64, reply: &Reply) {
    let body = encode_reply(id, reply);
    let mut guard = lock(out);
    if let Err(err) = write_frame(&mut **guard, &body) {
        log::debug!("exec helper: a reply was not written: {err}");
    }
}

/// Serves requests from `input` until it ends, with replies to `output`. Kills every process
/// that still runs before it returns.
pub fn serve(mut input: Box<dyn Read + Send>, output: Box<dyn Write + Send>) {
    let running: Running = Arc::new(Mutex::new(HashMap::new()));
    let output: Output = Arc::new(Mutex::new(output));
    loop {
        let body = match read_frame(&mut *input) {
            Ok(Some(body)) => body,
            Ok(None) => break,
            Err(err) => {
                log::warn!("exec helper: input failed: {err}");
                break;
            }
        };
        match decode_request(&body) {
            Ok(Request::Spawn {
                id,
                program,
                args,
                caps,
            }) => spawn_one(&running, &output, id, Argv::new(program, args), caps),
            Ok(Request::Kill { id }) => {
                if let Some(process) = lock(&running).get_mut(&id)
                    && let Err(err) = process.kill()
                {
                    log::debug!("exec helper: kill failed: {err}");
                }
            }
            Err(err) => log::warn!("exec helper: {err}"),
        }
    }
    // The daemon is gone: no process may outlive it. Dropping a process kills its group.
    let left: Vec<SystemProcess> = lock(&running).drain().map(|(_, p)| p).collect();
    drop(left);
}

fn spawn_one(running: &Running, output: &Output, id: u64, argv: Argv, caps: OutputCaps) {
    if lock(running).len() >= MAX_RUNNING {
        send(output, id, &Reply::Failed(io::ErrorKind::WouldBlock));
        return;
    }
    let process = match SystemBackend.spawn(&argv, caps) {
        Ok(process) => process,
        Err(ExecError::Spawn(kind)) => {
            send(output, id, &Reply::Failed(kind));
            return;
        }
        Err(_) => {
            send(output, id, &Reply::Failed(io::ErrorKind::Other));
            return;
        }
    };
    lock(running).insert(id, process);
    send(output, id, &Reply::Started);
    let waiter_running = Arc::clone(running);
    let waiter_output = Arc::clone(output);
    let started = thread::Builder::new()
        .name("nj-exec-wait".to_owned())
        .spawn(move || wait_one(&waiter_running, &waiter_output, id));
    if started.is_err() {
        // No waiter: dropping the process kills its group. Report an unknown end.
        let process = lock(running).remove(&id);
        drop(process);
        send(
            output,
            id,
            &Reply::Done {
                exit: ExitState::Unknown,
                output: CapturedOutput::default(),
            },
        );
    }
}

/// Waits for the process of `id` to end, then sends its end and output. The wait blocks on an
/// exit event of the process (a pidfd, or `waitid`), not on a timer.
fn wait_one(running: &Running, output: &Output, id: u64) {
    loop {
        // Take the exit handle under the lock and wait without it, so that a kill request can
        // still reach the process.
        let watch = {
            let map = lock(running);
            let Some(process) = map.get(&id) else {
                return;
            };
            process.exit_watch()
        };
        let waited = watch.and_then(|watch| watch.wait(None));
        let ended = {
            let mut map = lock(running);
            let Some(process) = map.get_mut(&id) else {
                return;
            };
            match process.try_wait() {
                Ok(Some(exit)) => map.remove(&id).map(|p| (exit, p)),
                // The kernel gave no event to wait for. The process is dropped, which kills it,
                // and its end is reported as unknown. No timer checks it.
                Ok(None) if waited != Some(true) => {
                    map.remove(&id).map(|p| (ExitState::Unknown, p))
                }
                Ok(None) => None,
                Err(_) => map.remove(&id).map(|p| (ExitState::Unknown, p)),
            }
        };
        if let Some((exit, process)) = ended {
            let captured = process.finish(OUTPUT_GRACE);
            send(
                output,
                id,
                &Reply::Done {
                    exit,
                    output: captured,
                },
            );
            return;
        }
    }
}

/// Serves requests on standard input with replies on standard output. The helper process runs
/// this and then exits.
pub fn serve_stdio() {
    serve(Box::new(io::stdin()), Box::new(io::stdout()));
}

// ---------------------------------------------------------------------------------------------
// Daemon side.

/// The daemon's link to the helper.
pub struct HelperClient {
    input: Mutex<Box<dyn Write + Send>>,
    pending: Arc<Mutex<HashMap<u64, Pending>>>,
    next: AtomicU64,
    alive: Arc<AtomicBool>,
    /// The helper process, kept so that it is not reaped by anyone else.
    _child: Option<Mutex<Child>>,
}

impl std::fmt::Debug for HelperClient {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HelperClient")
            .field("alive", &self.alive.load(Ordering::Relaxed))
            .finish()
    }
}

impl HelperClient {
    /// A client over a helper input and output, for example the pipes of the helper process.
    /// A reader thread delivers the replies.
    ///
    /// # Errors
    /// The error of the reader thread start.
    pub fn over(
        input: Box<dyn Write + Send>,
        mut output: Box<dyn Read + Send>,
        child: Option<Child>,
    ) -> io::Result<Self> {
        let pending: Arc<Mutex<HashMap<u64, Pending>>> = Arc::new(Mutex::new(HashMap::new()));
        let alive = Arc::new(AtomicBool::new(true));
        let reader_pending = Arc::clone(&pending);
        let reader_alive = Arc::clone(&alive);
        thread::Builder::new()
            .name("nj-exec-helper".to_owned())
            .spawn(move || {
                while let Ok(Some(body)) = read_frame(&mut *output) {
                    let Ok((id, reply)) = decode_reply(&body) else {
                        log::warn!("exec helper: a reply was not valid");
                        continue;
                    };
                    let done = matches!(reply, Reply::Done { .. } | Reply::Failed(_));
                    let mut map = lock(&reader_pending);
                    let entry = if done {
                        map.remove(&id)
                    } else {
                        map.get(&id).cloned()
                    };
                    drop(map);
                    if let Some(entry) = entry {
                        // The process side may be gone already; a closed channel is fine.
                        let _ = entry.sender.try_send(reply);
                        // After the send, so that a thread that wakes on the exit slot finds the
                        // reply with `try_wait`.
                        if done {
                            entry.exit.mark();
                        }
                    }
                }
                log::warn!("exec helper: the helper ended; commands cannot start any more");
                reader_alive.store(false, Ordering::SeqCst);
                // Dropping the senders ends every wait on the process side. Every exit slot is
                // marked too: no process of this helper can report an end any more.
                let left: Vec<Pending> = lock(&reader_pending).drain().map(|(_, p)| p).collect();
                let slots: Vec<Arc<ExitSlot>> = left.iter().map(|p| Arc::clone(&p.exit)).collect();
                drop(left);
                for slot in slots {
                    slot.mark();
                }
            })?;
        Ok(Self {
            input: Mutex::new(input),
            pending,
            next: AtomicU64::new(1),
            alive,
            _child: child.map(Mutex::new),
        })
    }

    /// True while the helper runs.
    pub fn is_alive(&self) -> bool {
        self.alive.load(Ordering::SeqCst)
    }

    fn send(&self, request: &Request) -> io::Result<()> {
        let body = encode_request(request);
        let mut guard = lock(&self.input);
        write_frame(&mut **guard, &body)
    }

    /// Starts `argv` in the helper and waits for the `started` reply.
    ///
    /// # Errors
    /// [`ExecError::Spawn`] when the helper is gone, the request cannot be sent, the helper
    /// reports a failed start, or no reply comes within the start wait.
    pub fn spawn(&'static self, argv: &Argv, caps: OutputCaps) -> Result<RemoteProcess, ExecError> {
        if !self.is_alive() {
            return Err(ExecError::Spawn(io::ErrorKind::BrokenPipe));
        }
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        // Room for `started` and `done`.
        let (sender, receiver) = mpsc::sync_channel(2);
        let exit = Arc::new(ExitSlot::default());
        lock(&self.pending).insert(
            id,
            Pending {
                sender,
                exit: Arc::clone(&exit),
            },
        );
        let request = Request::Spawn {
            id,
            program: argv.program(),
            args: argv.args().to_vec(),
            caps,
        };
        if let Err(err) = self.send(&request) {
            lock(&self.pending).remove(&id);
            return Err(ExecError::Spawn(err.kind()));
        }
        match receiver.recv_timeout(START_WAIT) {
            Ok(Reply::Started) => Ok(RemoteProcess {
                client: self,
                id,
                receiver,
                done: None,
                exit,
            }),
            Ok(Reply::Failed(kind)) => Err(ExecError::Spawn(kind)),
            Ok(Reply::Done {
                exit: exit_state,
                output,
            }) => Ok(RemoteProcess {
                client: self,
                id,
                receiver,
                done: Some((exit_state, output)),
                exit,
            }),
            Err(_) => {
                lock(&self.pending).remove(&id);
                let _ = self.send(&Request::Kill { id });
                Err(ExecError::Spawn(io::ErrorKind::TimedOut))
            }
        }
    }

    fn kill(&self, id: u64) -> Result<(), ExecError> {
        self.send(&Request::Kill { id })
            .map_err(|err| ExecError::Kill(err.kind()))
    }
}

/// A process that runs in the helper.
#[derive(Debug)]
pub struct RemoteProcess {
    client: &'static HelperClient,
    id: u64,
    receiver: Receiver<Reply>,
    done: Option<(ExitState, CapturedOutput)>,
    /// Marked by the reader thread of the client when the helper reports the end of the process.
    exit: Arc<ExitSlot>,
}

/// What the reader thread of the client keeps for one process that runs in the helper.
#[derive(Debug, Clone)]
struct Pending {
    sender: SyncSender<Reply>,
    exit: Arc<ExitSlot>,
}

/// The end of one remote process, as an event. The reader thread of the client marks it when the
/// `done` reply came (or when the helper ended), and any number of threads block on it.
#[derive(Debug, Default)]
struct ExitSlot {
    ended: Mutex<bool>,
    changed: Condvar,
}

impl ExitSlot {
    fn mark(&self) {
        *lock(&self.ended) = true;
        self.changed.notify_all();
    }

    fn wait(&self, limit: Option<Duration>) -> bool {
        let mut ended = lock(&self.ended);
        match limit {
            None => {
                while !*ended {
                    ended = self
                        .changed
                        .wait(ended)
                        .unwrap_or_else(PoisonError::into_inner);
                }
                true
            }
            Some(limit) => {
                let Some(deadline) = std::time::Instant::now().checked_add(limit) else {
                    return *ended;
                };
                while !*ended {
                    let left = deadline.saturating_duration_since(std::time::Instant::now());
                    if left.is_zero() {
                        return false;
                    }
                    ended = self
                        .changed
                        .wait_timeout(ended, left)
                        .unwrap_or_else(PoisonError::into_inner)
                        .0;
                }
                true
            }
        }
    }
}

/// The exit handle of a remote process.
#[derive(Debug)]
struct RemoteExitWait(Arc<ExitSlot>);

impl ExitWait for RemoteExitWait {
    fn wait(&self, limit: Option<Duration>) -> Option<bool> {
        Some(self.0.wait(limit))
    }
}

impl RemoteProcess {
    fn take_reply(&mut self, reply: Reply) {
        if let Reply::Done { exit, output } = reply {
            self.done = Some((exit, output));
        }
    }

    fn mark_lost(&mut self) {
        self.done = Some((ExitState::Unknown, CapturedOutput::default()));
        self.exit.mark();
    }
}

impl RunningProcess for RemoteProcess {
    fn try_wait(&mut self) -> Result<Option<ExitState>, ExecError> {
        loop {
            if let Some((exit, _)) = &self.done {
                return Ok(Some(*exit));
            }
            match self.receiver.try_recv() {
                Ok(reply) => self.take_reply(reply),
                Err(TryRecvError::Empty) => return Ok(None),
                Err(TryRecvError::Disconnected) => self.mark_lost(),
            }
        }
    }

    fn kill(&mut self) -> Result<(), ExecError> {
        if self.done.is_some() {
            return Ok(());
        }
        self.client.kill(self.id)
    }

    fn finish(mut self, grace: Duration) -> CapturedOutput {
        while self.done.is_none() {
            match self.receiver.recv_timeout(grace) {
                Ok(reply) => self.take_reply(reply),
                Err(RecvTimeoutError::Timeout | RecvTimeoutError::Disconnected) => break,
            }
        }
        match self.done.take() {
            Some((_, output)) => output,
            None => CapturedOutput::default(),
        }
    }

    fn exit_watch(&self) -> Option<Box<dyn ExitWait>> {
        // Already ended in this process object: the slot may not be marked yet (the reply came
        // in `spawn`), so mark it for a waiter that starts late.
        if self.done.is_some() {
            self.exit.mark();
        }
        Some(Box::new(RemoteExitWait(Arc::clone(&self.exit))))
    }

    /// Blocks until the helper reports the end of the process (a reply on the channel) or
    /// `limit` passes.
    fn wait_event(&mut self, limit: Duration) -> Option<bool> {
        if self.done.is_some() {
            return Some(true);
        }
        match self.receiver.recv_timeout(limit) {
            Ok(reply) => {
                self.take_reply(reply);
                Some(self.done.is_some())
            }
            Err(RecvTimeoutError::Timeout) => Some(false),
            Err(RecvTimeoutError::Disconnected) => {
                self.mark_lost();
                Some(true)
            }
        }
    }
}

impl Drop for RemoteProcess {
    fn drop(&mut self) {
        if self.done.is_none() {
            let _ = self.client.kill(self.id);
        }
        lock(&self.client.pending).remove(&self.id);
        // Nothing reports an end after the removal, so a thread that waits on the exit handle
        // must not wait for one.
        self.exit.mark();
    }
}

static HELPER: OnceLock<HelperClient> = OnceLock::new();

/// The process-wide helper, when [`start`] or [`install`] set one and it still runs.
pub fn active() -> Option<&'static HelperClient> {
    HELPER.get().filter(|client| client.is_alive())
}

/// Makes `client` the process-wide helper. False when one is already set.
pub fn install(client: HelperClient) -> bool {
    HELPER.set(client).is_ok()
}

/// Starts `program` with the single argument [`HELPER_WORD`] as the helper process, with piped
/// standard input and output, and makes it the process-wide helper. `program` is the bridge
/// program itself (`/proc/self/exe`).
///
/// # Errors
/// [`ExecError::Spawn`] when the helper does not start, or a helper is already set.
pub fn start(program: &Path) -> Result<(), ExecError> {
    if HELPER.get().is_some() {
        return Err(ExecError::Spawn(io::ErrorKind::AlreadyExists));
    }
    // Command::new is banned in the rest of the bridge. Here it starts the bridge program itself
    // with one fixed word; the helper then starts only fixed commands.
    #[allow(
        clippy::disallowed_methods,
        reason = "nj-exec is the only place that starts processes; this is the bridge itself"
    )]
    let mut command = std::process::Command::new(program);
    command
        .arg(HELPER_WORD)
        .env_clear()
        .env("PATH", crate::system::CHILD_PATH)
        .current_dir("/")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    let mut child = command
        .spawn()
        .map_err(|err| ExecError::Spawn(err.kind()))?;
    let (Some(stdin), Some(stdout)) = (child.stdin.take(), child.stdout.take()) else {
        let _ = child.kill();
        let _ = child.wait();
        return Err(ExecError::Spawn(io::ErrorKind::BrokenPipe));
    };
    let stdin: ChildStdin = stdin;
    let client = match HelperClient::over(Box::new(stdin), Box::new(stdout), None) {
        Ok(client) => client,
        Err(err) => {
            let _ = child.kill();
            let _ = child.wait();
            return Err(ExecError::Spawn(err.kind()));
        }
    };
    let client = HelperClient {
        _child: Some(Mutex::new(child)),
        ..client
    };
    if install(client) {
        log::info!("exec helper started; fixed commands start there");
        Ok(())
    } else {
        Err(ExecError::Spawn(io::ErrorKind::AlreadyExists))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spawn_requests_round_trip() {
        let request = Request::Spawn {
            id: 7,
            program: Program::Iptables,
            args: vec!["-w".to_owned(), "-S".to_owned(), "njmast_out".to_owned()],
            caps: OutputCaps::DEFAULT,
        };
        assert_eq!(decode_request(&encode_request(&request)), Ok(request));
        let kill = Request::Kill { id: 9 };
        assert_eq!(decode_request(&encode_request(&kill)), Ok(kill));
    }

    #[test]
    fn replies_round_trip() {
        let done = Reply::Done {
            exit: ExitState::Code(1),
            output: CapturedOutput {
                stdout: b"out".to_vec(),
                stderr: b"err".to_vec(),
                stdout_dropped: 2,
                stderr_dropped: 0,
                complete: true,
            },
        };
        for reply in [
            Reply::Started,
            Reply::Failed(io::ErrorKind::NotFound),
            done,
            Reply::Done {
                exit: ExitState::Signal(9),
                output: CapturedOutput::default(),
            },
        ] {
            assert_eq!(decode_reply(&encode_reply(3, &reply)), Ok((3, reply)));
        }
    }

    #[test]
    fn bad_requests_are_refused() {
        // Unknown program index.
        let mut body = encode_request(&Request::Spawn {
            id: 1,
            program: Program::Cmd,
            args: Vec::new(),
            caps: OutputCaps::DEFAULT,
        });
        body[9] = 200;
        assert!(decode_request(&body).is_err());
        // NUL in an argument.
        let nul = encode_request(&Request::Spawn {
            id: 1,
            program: Program::Cmd,
            args: vec!["a\0b".to_owned()],
            caps: OutputCaps::DEFAULT,
        });
        assert!(decode_request(&nul).is_err());
        // Trailing bytes, short body, unknown op.
        let mut long = encode_request(&Request::Kill { id: 1 });
        long.push(0);
        assert!(decode_request(&long).is_err());
        assert!(decode_request(&[REQ_KILL, 1]).is_err());
        assert!(decode_request(&[9, 0, 0, 0, 0, 0, 0, 0, 0]).is_err());
    }

    #[test]
    fn too_many_arguments_are_refused() {
        let request = Request::Spawn {
            id: 1,
            program: Program::Cmd,
            args: vec!["x".to_owned(); MAX_ARGS.saturating_add(1)],
            caps: OutputCaps::DEFAULT,
        };
        assert!(decode_request(&encode_request(&request)).is_err());
    }

    #[test]
    fn frames_round_trip_and_end_cleanly() {
        let mut wire = Vec::new();
        write_frame(&mut wire, b"abc").unwrap();
        let mut input: &[u8] = &wire;
        assert_eq!(read_frame(&mut input).unwrap(), Some(b"abc".to_vec()));
        assert_eq!(read_frame(&mut input).unwrap(), None);
        let huge = u32::try_from(MAX_FRAME.saturating_add(1))
            .unwrap()
            .to_le_bytes();
        let mut input: &[u8] = &huge;
        assert!(read_frame(&mut input).is_err());
    }

    /// A reader that blocks until the test sends bytes; a closed sender is the end of input.
    struct ChannelReader {
        receiver: Receiver<Vec<u8>>,
        buffered: Vec<u8>,
    }

    impl Read for ChannelReader {
        fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
            if self.buffered.is_empty() {
                match self.receiver.recv() {
                    Ok(bytes) => self.buffered = bytes,
                    Err(_) => return Ok(0),
                }
            }
            let n = out.len().min(self.buffered.len());
            out[..n].copy_from_slice(&self.buffered[..n]);
            self.buffered.drain(..n);
            Ok(n)
        }
    }

    /// A client over a fake helper. The test sends the reply frames through the returned sender.
    fn fake_client() -> (&'static HelperClient, mpsc::Sender<Vec<u8>>) {
        let (tx, rx) = mpsc::channel();
        let reader = ChannelReader {
            receiver: rx,
            buffered: Vec::new(),
        };
        let client = HelperClient::over(Box::new(io::sink()), Box::new(reader), None).unwrap();
        (Box::leak(Box::new(client)), tx)
    }

    fn reply_frame(id: u64, reply: &Reply) -> Vec<u8> {
        let mut wire = Vec::new();
        write_frame(&mut wire, &encode_reply(id, reply)).unwrap();
        wire
    }

    fn spawn_fake(client: &'static HelperClient, tx: &mpsc::Sender<Vec<u8>>) -> RemoteProcess {
        let id = client.next.load(Ordering::Relaxed);
        tx.send(reply_frame(id, &Reply::Started)).unwrap();
        let argv = Argv::new(Program::Cmd, Vec::new());
        client.spawn(&argv, OutputCaps::DEFAULT).unwrap()
    }

    #[test]
    fn exit_watch_fires_when_the_remote_process_exits() {
        let (client, tx) = fake_client();
        let mut process = spawn_fake(client, &tx);
        let watch = process
            .exit_watch()
            .expect("a remote process has an exit handle");
        assert_eq!(watch.wait(Some(Duration::from_millis(20))), Some(false));
        let id = process.id;
        let waiter = thread::spawn(move || watch.wait(None));
        tx.send(reply_frame(
            id,
            &Reply::Done {
                exit: ExitState::Code(0),
                output: CapturedOutput::default(),
            },
        ))
        .unwrap();
        assert_eq!(waiter.join().unwrap(), Some(true));
        // The reply is there when the waiter wakes.
        assert_eq!(process.try_wait().unwrap(), Some(ExitState::Code(0)));
    }

    #[test]
    fn exit_watch_fires_when_the_helper_ends() {
        let (client, tx) = fake_client();
        let process = spawn_fake(client, &tx);
        let watch = process.exit_watch().unwrap();
        let waiter = thread::spawn(move || watch.wait(None));
        drop(tx);
        assert_eq!(waiter.join().unwrap(), Some(true));
        drop(process);
    }

    #[test]
    fn exit_watch_fires_when_the_process_is_dropped() {
        let (client, tx) = fake_client();
        let process = spawn_fake(client, &tx);
        let watch = process.exit_watch().unwrap();
        drop(process);
        assert_eq!(watch.wait(Some(Duration::from_secs(5))), Some(true));
        drop(tx);
    }
}
