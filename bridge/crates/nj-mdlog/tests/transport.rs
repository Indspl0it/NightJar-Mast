//! The mdlog transport with a fake exec backend and a fake clock. No process starts.

// Test code: an overflow panic here fails the test, which is wanted.
#![allow(clippy::arithmetic_side_effects)]
#![cfg(unix)]
// Marked as test code so the test lint settings (unwrap allowed) also cover the helper
// functions, which are not #[test] functions themselves.
#![cfg(test)]

use std::fs;
use std::io::ErrorKind;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use nj_core::{BridgeError, Frame, Transport};
use nj_core::{ChangeHub, Wait};
use nj_diag::mask::command::{LogMask, MaskCommand, MtraceClient, MtraceTable};
use nj_diag::mask::{MaskFile, MaskSet, MaskSetName};
use nj_exec::command::{MDLOG_MASK_FILE, MDLOG_OUTPUT_DIR};
use nj_exec::{
    Argv, CapturedOutput, Clock, ExecBackend, ExecError, ExitState, ExitWait, MdlogFileSizeMb,
    OutputCaps, Runner, RunningProcess,
};
use nj_hdlc::encode;
use nj_mdlog::{IdleMode, MdlogConfig, MdlogPaths, MdlogTransport, RestartCause, TRANSPORT_NAME};

// ---- fakes ----

#[derive(Debug, Default)]
struct Shared {
    spawned: Vec<Vec<String>>,
    stop_requested: bool,
    logger_ends_by_itself: bool,
    logger_ignores_stop: bool,
    spawn_fails: bool,
    /// A file to read at the moment the logger starts, and what it held then.
    mask_watch: Option<PathBuf>,
    mask_seen_at_start: Option<Vec<u8>>,
    /// True: the logger process gives an exit handle that blocks until `exit_signal` is set.
    exit_watchable: bool,
    exit_signal: Arc<(Mutex<bool>, Condvar)>,
}

#[derive(Debug, Clone, Default)]
struct FakeBackend(Arc<Mutex<Shared>>);

impl FakeBackend {
    fn spawned(&self) -> Vec<Vec<String>> {
        self.0.lock().unwrap().spawned.clone()
    }

    /// The logger ends by itself, and an exit handle (when the fake gives one) wakes.
    fn end_logger_by_itself(&self) {
        let signal = {
            let mut s = self.0.lock().unwrap();
            s.logger_ends_by_itself = true;
            Arc::clone(&s.exit_signal)
        };
        *signal.0.lock().unwrap() = true;
        signal.1.notify_all();
    }

    fn set(&self, change: impl FnOnce(&mut Shared)) {
        change(&mut self.0.lock().unwrap());
    }
}

#[derive(Debug)]
enum FakeProcess {
    Logger {
        shared: Arc<Mutex<Shared>>,
        killed: bool,
    },
    Stopper,
}

impl RunningProcess for FakeProcess {
    fn try_wait(&mut self) -> Result<Option<ExitState>, ExecError> {
        match self {
            Self::Stopper => Ok(Some(ExitState::Code(0))),
            Self::Logger { shared, killed } => {
                if *killed {
                    return Ok(Some(ExitState::Signal(9)));
                }
                let s = shared.lock().unwrap();
                let stopped = s.stop_requested && !s.logger_ignores_stop;
                Ok((stopped || s.logger_ends_by_itself).then_some(ExitState::Code(0)))
            }
        }
    }

    fn kill(&mut self) -> Result<(), ExecError> {
        if let Self::Logger { killed, .. } = self {
            *killed = true;
        }
        Ok(())
    }

    fn finish(self, _grace: Duration) -> CapturedOutput {
        CapturedOutput::default()
    }

    fn exit_watch(&self) -> Option<Box<dyn ExitWait>> {
        match self {
            Self::Logger { shared, .. } => {
                let s = shared.lock().unwrap();
                s.exit_watchable.then(|| {
                    Box::new(FakeExitWait(Arc::clone(&s.exit_signal))) as Box<dyn ExitWait>
                })
            }
            Self::Stopper => None,
        }
    }
}

struct FakeExitWait(Arc<(Mutex<bool>, Condvar)>);

impl ExitWait for FakeExitWait {
    fn wait(&self, limit: Option<Duration>) -> Option<bool> {
        let mut ended = self.0.0.lock().unwrap();
        match limit {
            None => {
                while !*ended {
                    ended = self.0.1.wait(ended).unwrap();
                }
                Some(true)
            }
            Some(limit) => {
                if !*ended {
                    ended = self.0.1.wait_timeout(ended, limit).unwrap().0;
                }
                Some(*ended)
            }
        }
    }
}

impl ExecBackend for FakeBackend {
    type Process = FakeProcess;

    fn spawn(&self, argv: &Argv, _caps: OutputCaps) -> Result<FakeProcess, ExecError> {
        let mut s = self.0.lock().unwrap();
        if s.spawn_fails {
            return Err(ExecError::Spawn(ErrorKind::NotFound));
        }
        let args = argv.args().to_vec();
        s.spawned.push(args.clone());
        if args.iter().any(|a| a == "-k") {
            s.stop_requested = true;
            return Ok(FakeProcess::Stopper);
        }
        s.stop_requested = false;
        if let Some(path) = s.mask_watch.clone() {
            s.mask_seen_at_start = fs::read(path).ok();
        }
        Ok(FakeProcess::Logger {
            shared: Arc::clone(&self.0),
            killed: false,
        })
    }
}

/// A clock that moves only when the runner sleeps.
#[derive(Debug, Clone)]
struct FakeClock {
    base: Instant,
    offset: Arc<Mutex<Duration>>,
}

impl FakeClock {
    fn new() -> Self {
        Self {
            base: Instant::now(),
            offset: Arc::new(Mutex::new(Duration::ZERO)),
        }
    }
}

impl Clock for FakeClock {
    fn now(&self) -> Instant {
        self.base + *self.offset.lock().unwrap()
    }

    fn sleep(&self, duration: Duration) {
        *self.offset.lock().unwrap() += duration;
    }
}

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("nj-mdlog-{tag}-{}-{n}", std::process::id()));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).unwrap();
        Self(path)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

// ---- helpers ----

fn mask_set() -> MaskSet {
    let command = MaskCommand::LogSet(LogMask::new(11, 8, vec![0xFF]).unwrap());
    let bytes = encode(&command.encode());
    MaskSet::from_mask_file(MaskSetName::Standard, &bytes).unwrap()
}

fn fixed_ns() -> i64 {
    42
}

fn transport(
    dir: &TempDir,
) -> (
    MdlogTransport<FakeBackend, FakeClock>,
    FakeBackend,
    MdlogPaths,
) {
    let backend = FakeBackend::default();
    let paths = MdlogPaths::under(&dir.0.join("mdlog"));
    let config = MdlogConfig {
        idle: IdleMode::Return,
        paths: paths.clone(),
        out_in_memory: false,
        restart: Arc::new(AtomicU64::new(0)),
        restart_cause: Arc::new(AtomicU8::new(0)),
        file_size_mb: MdlogFileSizeMb::DEFAULT,
        label: None,
        mask: mask_set(),
        clock_ns: fixed_ns,
    };
    let runner = Runner::with_clock(backend.clone(), FakeClock::new());
    (MdlogTransport::new(config, runner), backend, paths)
}

fn qmdl(payloads: &[&[u8]]) -> Vec<u8> {
    payloads.iter().flat_map(|p| encode(p)).collect()
}

fn qmdl_files(dir: &Path) -> Vec<PathBuf> {
    let mut files: Vec<PathBuf> = fs::read_dir(dir)
        .map(|it| it.filter_map(Result::ok).map(|e| e.path()).collect())
        .unwrap_or_default();
    files.retain(|p| p.extension().is_some_and(|e| e == "qmdl"));
    files.sort();
    files
}

fn read_frame(t: &mut MdlogTransport<FakeBackend, FakeClock>) -> Result<Vec<u8>, BridgeError> {
    let mut frame = Frame::default();
    t.read(&mut frame)?;
    Ok(frame.bytes().to_vec())
}

// ---- tests ----

#[test]
fn open_prepares_folders_and_mask_and_runs_the_fixed_command() {
    let dir = TempDir::new("open");
    let (mut t, backend, paths) = transport(&dir);
    fs::create_dir_all(&paths.out_dir).unwrap();
    fs::write(paths.out_dir.join("diag_log_old.qmdl"), b"stale").unwrap();
    t.open().unwrap();

    for folder in [&paths.root, &paths.out_dir] {
        let mode = fs::metadata(folder).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o770, "{}", folder.display());
    }
    assert!(
        qmdl_files(&paths.out_dir).is_empty(),
        "left-over files are deleted"
    );
    let mask = fs::read(&paths.mask_file).unwrap();
    let parsed = MaskFile::parse(&mask).unwrap();
    assert_eq!(parsed.frames().len(), 1);

    let spawned = backend.spawned();
    assert_eq!(
        spawned,
        vec![vec![
            "-f".to_owned(),
            MDLOG_MASK_FILE.to_owned(),
            "-o".to_owned(),
            MDLOG_OUTPUT_DIR.to_owned(),
            "-c".to_owned(),
            "-s".to_owned(),
            "50".to_owned(),
        ]]
    );
    assert!(t.is_open());
    assert_eq!(t.name(), TRANSPORT_NAME);
    // A second open starts no second logger.
    t.open().unwrap();
    assert_eq!(backend.spawned().len(), 1);
}

#[test]
fn frames_come_in_order_and_finished_files_are_deleted() {
    let dir = TempDir::new("tail");
    let (mut t, _backend, paths) = transport(&dir);
    t.open().unwrap();
    let first = paths.out_dir.join("diag_log_0001.qmdl");
    fs::write(&first, qmdl(&[b"\x10one", b"\x10two"])).unwrap();

    assert_eq!(read_frame(&mut t).unwrap(), b"\x10one");
    assert_eq!(read_frame(&mut t).unwrap(), b"\x10two");
    // No more bytes and no newer file: the logger may still write, so the file stays.
    assert!(read_frame(&mut t).unwrap().is_empty());
    assert!(first.exists());

    // The logger writes more into the same file.
    let mut more = fs::read(&first).unwrap();
    more.extend(qmdl(&[b"\x10three"]));
    fs::write(&first, more).unwrap();
    assert_eq!(read_frame(&mut t).unwrap(), b"\x10three");

    // A newer file means the first one is complete.
    let second = paths.out_dir.join("diag_log_0002.qmdl");
    fs::write(&second, qmdl(&[b"\x10four"])).unwrap();
    assert_eq!(read_frame(&mut t).unwrap(), b"\x10four");
    assert!(!first.exists());
    assert!(second.exists());
    assert_eq!(t.stats().frames, 4);
}

#[test]
fn a_frame_split_over_two_writes_is_joined() {
    let dir = TempDir::new("split");
    let (mut t, _backend, paths) = transport(&dir);
    t.open().unwrap();
    let wire = qmdl(&[b"\x10split-frame"]);
    let (head, tail) = wire.split_at(5);
    let file = paths.out_dir.join("diag_log_0001.qmdl");
    fs::write(&file, head).unwrap();
    assert!(read_frame(&mut t).unwrap().is_empty());
    let mut all = head.to_vec();
    all.extend_from_slice(tail);
    fs::write(&file, all).unwrap();
    assert_eq!(read_frame(&mut t).unwrap(), b"\x10split-frame");
}

#[test]
fn close_stops_the_logger_and_leaves_no_qmdl_file() {
    let dir = TempDir::new("close");
    let (mut t, backend, paths) = transport(&dir);
    t.open().unwrap();
    fs::write(paths.out_dir.join("diag_log_0001.qmdl"), qmdl(&[b"\x10a"])).unwrap();
    fs::write(paths.out_dir.join("diag_log_0002.qmdl"), qmdl(&[b"\x10b"])).unwrap();
    assert_eq!(read_frame(&mut t).unwrap(), b"\x10a");
    t.close().unwrap();
    assert!(!t.is_open());
    assert!(qmdl_files(&paths.out_dir).is_empty());
    let spawned = backend.spawned();
    assert_eq!(spawned.last().unwrap(), &vec!["-k".to_owned()]);
    assert_eq!(t.stats().forced_stops, 0);
    // Read after close.
    assert!(matches!(
        read_frame(&mut t),
        Err(BridgeError::NotOpen { .. })
    ));
}

#[test]
fn drop_stops_the_logger_and_cleans_up() {
    let dir = TempDir::new("drop");
    let (mut t, backend, paths) = transport(&dir);
    t.open().unwrap();
    fs::write(paths.out_dir.join("diag_log_0001.qmdl"), qmdl(&[b"\x10a"])).unwrap();
    drop(t);
    assert!(qmdl_files(&paths.out_dir).is_empty());
    assert_eq!(backend.spawned().last().unwrap(), &vec!["-k".to_owned()]);
}

#[test]
fn a_logger_that_ignores_stop_is_killed_and_counted() {
    let dir = TempDir::new("forced");
    let (mut t, backend, paths) = transport(&dir);
    t.open().unwrap();
    backend.set(|s| s.logger_ignores_stop = true);
    t.close().unwrap();
    assert_eq!(t.stats().forced_stops, 1);
    assert!(qmdl_files(&paths.out_dir).is_empty());
}

#[test]
fn a_logger_that_ends_by_itself_closes_the_transport() {
    let dir = TempDir::new("exit");
    let (mut t, backend, _paths) = transport(&dir);
    t.open().unwrap();
    backend.set(|s| s.logger_ends_by_itself = true);
    assert!(matches!(
        read_frame(&mut t),
        Err(BridgeError::Closed { .. })
    ));
    assert_eq!(t.stats().logger_exits, 1);
}

#[test]
fn a_restart_request_ends_the_session_and_a_new_open_starts_a_new_logger() {
    let dir = TempDir::new("restart");
    let restart = Arc::new(AtomicU64::new(0));
    let cause = Arc::new(AtomicU8::new(0));
    let backend = FakeBackend::default();
    let paths = MdlogPaths::under(&dir.0.join("mdlog"));
    let config = MdlogConfig {
        idle: IdleMode::Return,
        paths: paths.clone(),
        out_in_memory: false,
        restart: Arc::clone(&restart),
        restart_cause: Arc::clone(&cause),
        file_size_mb: MdlogFileSizeMb::DEFAULT,
        label: None,
        mask: mask_set(),
        clock_ns: fixed_ns,
    };
    let mut t = MdlogTransport::new(
        config,
        Runner::with_clock(backend.clone(), FakeClock::new()),
    );
    t.open().unwrap();
    assert!(read_frame(&mut t).unwrap().is_empty());

    cause.store(RestartCause::MaskChange.code(), Ordering::Release);
    restart.fetch_add(1, Ordering::AcqRel);

    // A planned restart is its own error, with the cause, and not a closed peer.
    match read_frame(&mut t) {
        Err(BridgeError::Restart { name, cause }) => {
            assert_eq!(name, "mdlog");
            assert_eq!(cause, "mask change");
        }
        other => panic!("expected a planned restart, got {other:?}"),
    }
    assert_eq!(
        t.stats().logger_exits,
        0,
        "a planned restart is not a logger exit"
    );
    t.close().unwrap();

    // The next session is a new transport. It counts from the value of the counter then.
    let config = MdlogConfig {
        idle: IdleMode::Return,
        paths,
        out_in_memory: false,
        restart: Arc::clone(&restart),
        restart_cause: Arc::new(AtomicU8::new(0)),
        file_size_mb: MdlogFileSizeMb::DEFAULT,
        label: None,
        mask: mask_set(),
        clock_ns: fixed_ns,
    };
    let mut next = MdlogTransport::new(config, Runner::with_clock(backend, FakeClock::new()));
    next.open().unwrap();
    assert!(
        read_frame(&mut next).unwrap().is_empty(),
        "the new session sees no new request"
    );
    // A baseline that is older than the counter ends the session at once.
    next.set_restart_baseline(0);
    assert!(
        matches!(
            read_frame(&mut next),
            Err(BridgeError::Restart {
                cause: "restart request",
                ..
            })
        ),
        "the second config has its own cause slot, which holds no cause"
    );
}

#[test]
fn a_modem_restart_request_names_its_cause() {
    let dir = TempDir::new("restart-modem");
    let restart = Arc::new(AtomicU64::new(0));
    let cause = Arc::new(AtomicU8::new(0));
    let config = MdlogConfig {
        idle: IdleMode::Return,
        paths: MdlogPaths::under(&dir.0.join("mdlog")),
        out_in_memory: false,
        restart: Arc::clone(&restart),
        restart_cause: Arc::clone(&cause),
        file_size_mb: MdlogFileSizeMb::DEFAULT,
        label: None,
        mask: mask_set(),
        clock_ns: fixed_ns,
    };
    let mut t = MdlogTransport::new(
        config,
        Runner::with_clock(FakeBackend::default(), FakeClock::new()),
    );
    t.open().unwrap();
    cause.store(RestartCause::ModemRestart.code(), Ordering::Release);
    restart.fetch_add(1, Ordering::AcqRel);
    assert!(matches!(
        read_frame(&mut t),
        Err(BridgeError::Restart {
            cause: "modem restart",
            ..
        })
    ));
    t.close().unwrap();
}

#[test]
fn a_logger_exit_wakes_the_reader_at_once_when_the_process_has_an_exit_handle() {
    let dir = TempDir::new("exit-watch");
    let hub = Arc::new(ChangeHub::new());
    let backend = FakeBackend::default();
    backend.set(|s| s.exit_watchable = true);
    let config = MdlogConfig {
        idle: IdleMode::Block(Arc::clone(&hub)),
        paths: MdlogPaths::under(&dir.0.join("mdlog")),
        out_in_memory: false,
        restart: Arc::new(AtomicU64::new(0)),
        restart_cause: Arc::new(AtomicU8::new(0)),
        file_size_mb: MdlogFileSizeMb::DEFAULT,
        label: None,
        mask: mask_set(),
        clock_ns: fixed_ns,
    };
    let mut t = MdlogTransport::new(
        config,
        Runner::with_clock(backend.clone(), FakeClock::new()),
    );
    t.open().unwrap();
    let seen = hub.epoch();
    backend.end_logger_by_itself();
    // No folder change happens. The exit event alone wakes the hub.
    assert!(matches!(
        hub.wait_after(seen, Some(Duration::from_secs(5))),
        Wait::Changed(_)
    ));
    assert!(matches!(
        read_frame(&mut t),
        Err(BridgeError::Closed { .. })
    ));
    assert_eq!(t.stats().logger_exits, 1);
    t.close().unwrap();
}

/// A transport in the blocking mode over a real folder watch.
fn blocking_transport(
    dir: &TempDir,
    hub: &Arc<ChangeHub>,
) -> (MdlogTransport<FakeBackend, FakeClock>, MdlogPaths) {
    let paths = MdlogPaths::under(&dir.0.join("mdlog"));
    let config = MdlogConfig {
        idle: IdleMode::Block(Arc::clone(hub)),
        paths: paths.clone(),
        out_in_memory: false,
        restart: Arc::new(AtomicU64::new(0)),
        restart_cause: Arc::new(AtomicU8::new(0)),
        file_size_mb: MdlogFileSizeMb::DEFAULT,
        label: None,
        mask: mask_set(),
        clock_ns: fixed_ns,
    };
    let runner = Runner::with_clock(FakeBackend::default(), FakeClock::new());
    (MdlogTransport::new(config, runner), paths)
}

#[test]
fn a_read_with_no_byte_blocks_until_the_logger_writes_a_file() {
    let dir = TempDir::new("block");
    let hub = Arc::new(ChangeHub::new());
    let (mut t, paths) = blocking_transport(&dir, &hub);
    t.open().unwrap();
    let out_dir = paths.out_dir.clone();
    // The read blocks. The writer thread sends the bytes that the logger would write.
    let writer = std::thread::spawn(move || {
        fs::write(out_dir.join("diag_logs_0.qmdl"), qmdl(&[b"\x10\x00\x01"])).unwrap();
    });

    // The first read ends when the folder changes. Reads after it give the frame.
    let mut got = Vec::new();
    for _ in 0..4 {
        got = read_frame(&mut t).unwrap();
        if !got.is_empty() {
            break;
        }
    }
    writer.join().unwrap();

    assert_eq!(got, b"\x10\x00\x01");
}

#[test]
fn the_close_of_the_hub_ends_a_blocked_read_with_closed() {
    let dir = TempDir::new("hubclose");
    let hub = Arc::new(ChangeHub::new());
    let (mut t, _paths) = blocking_transport(&dir, &hub);
    t.open().unwrap();
    let closer = {
        let hub = Arc::clone(&hub);
        std::thread::spawn(move || hub.close())
    };

    let result = loop {
        match read_frame(&mut t) {
            Ok(frame) if frame.is_empty() => {}
            other => break other,
        }
    };
    closer.join().unwrap();

    assert!(matches!(result, Err(BridgeError::Closed { .. })));
}

/// A mask set that has a log mask and the Mtrace client table of the lab phone.
fn mask_set_with_mtrace_table() -> MaskSet {
    let log = MaskCommand::LogSet(LogMask::new(11, 8, vec![0xFF]).unwrap());
    let table = MaskCommand::MtraceClients(
        MtraceTable::new(
            [(13_u16, 3_u16), (47, 7), (83, 0), (87, 3)]
                .iter()
                .map(|&(client, level_mask)| MtraceClient { client, level_mask })
                .collect(),
        )
        .unwrap(),
    );
    let mut bytes = encode(&log.encode());
    bytes.extend(encode(&table.encode()));
    MaskSet::from_mask_file(MaskSetName::Standard, &bytes).unwrap()
}

#[test]
fn the_mask_file_is_staged_before_the_logger_starts_and_holds_the_mtrace_table() {
    let dir = TempDir::new("stage");
    let backend = FakeBackend::default();
    let paths = MdlogPaths::under(&dir.0.join("mdlog"));
    backend.set(|s| s.mask_watch = Some(paths.mask_file.clone()));
    let config = MdlogConfig {
        idle: IdleMode::Return,
        paths: paths.clone(),
        out_in_memory: false,
        restart: Arc::new(AtomicU64::new(0)),
        restart_cause: Arc::new(AtomicU8::new(0)),
        file_size_mb: MdlogFileSizeMb::DEFAULT,
        label: None,
        mask: mask_set_with_mtrace_table(),
        clock_ns: fixed_ns,
    };
    let mut t = MdlogTransport::new(
        config,
        Runner::with_clock(backend.clone(), FakeClock::new()),
    );
    t.open().unwrap();

    // The file that the logger would read was complete when the logger started.
    let seen = backend.0.lock().unwrap().mask_seen_at_start.clone();
    assert!(
        seen.is_some(),
        "the mask file did not exist when the logger started"
    );
    let seen = seen.unwrap();
    assert_eq!(seen, fs::read(&paths.mask_file).unwrap());
    let parsed = MaskFile::parse(&seen).unwrap();
    assert_eq!(parsed.frames().len(), 2);
    assert!(
        parsed
            .frames()
            .iter()
            .any(|f| f.starts_with(&[0x4B, 0x44, 0x01, 0x90])),
        "the Mtrace client table is in the mask file"
    );
    // No temporary file is left next to the mask file.
    assert!(!paths.root.join(".mask.cfg.tmp").exists());
    // The only cleanup is the logger stop: `diag_mdlog -k` clears every mask it set.
    t.close().unwrap();
    let spawned = backend.spawned();
    assert_eq!(spawned.last().unwrap(), &vec!["-k".to_owned()]);
}

#[test]
fn a_failed_start_leaves_no_file_and_no_logger() {
    let dir = TempDir::new("fail");
    let (mut t, backend, paths) = transport(&dir);
    backend.set(|s| s.spawn_fails = true);
    fs::create_dir_all(&paths.out_dir).unwrap();
    fs::write(paths.out_dir.join("diag_log_x.qmdl"), b"x").unwrap();
    assert!(t.open().is_err());
    assert!(!t.is_open());
    assert!(qmdl_files(&paths.out_dir).is_empty());
}

#[test]
fn a_file_in_place_of_the_folder_is_refused() {
    let dir = TempDir::new("planted");
    let (mut t, backend, paths) = transport(&dir);
    fs::create_dir_all(&paths.root).unwrap();
    fs::write(&paths.out_dir, b"not a folder").unwrap();
    assert!(t.open().is_err());
    assert!(backend.spawned().is_empty());
}

#[test]
fn a_link_in_place_of_the_temporary_mask_file_is_refused() {
    let dir = TempDir::new("masklink");
    let (mut t, backend, paths) = transport(&dir);
    fs::create_dir_all(&paths.root).unwrap();
    let victim = dir.0.join("victim");
    fs::write(&victim, b"keep").unwrap();
    std::os::unix::fs::symlink(&victim, paths.root.join(".mask.cfg.tmp")).unwrap();
    assert!(t.open().is_err());
    assert_eq!(fs::read(&victim).unwrap(), b"keep");
    assert!(!paths.mask_file.exists());
    assert!(backend.spawned().is_empty());
}

#[test]
fn the_transport_never_writes() {
    let dir = TempDir::new("write");
    let (mut t, _backend, _paths) = transport(&dir);
    let frame = Frame::default();
    assert!(matches!(
        t.write(&frame),
        Err(BridgeError::Unsupported { .. })
    ));
}

#[test]
fn broken_frames_are_dropped_and_good_ones_still_come() {
    let dir = TempDir::new("broken");
    let (mut t, _backend, paths) = transport(&dir);
    t.open().unwrap();
    let mut bytes = qmdl(&[b"\x10good1"]);
    bytes.extend_from_slice(b"\x01\x02\x03\x7e");
    bytes.extend(qmdl(&[b"\x10good2"]));
    fs::write(paths.out_dir.join("diag_log_0001.qmdl"), bytes).unwrap();
    assert_eq!(read_frame(&mut t).unwrap(), b"\x10good1");
    assert_eq!(read_frame(&mut t).unwrap(), b"\x10good2");
}

// ---- golden QMDL file ----
//
// `golden/synthetic.qmdl.hex` is a QMDL file that a Python script made with its own HDLC encoder
// (CRC-16/X.25, 0x7E flag, 0x7D escape), apart from the Rust code. `golden/synthetic.frames.hex`
// lists the payloads that the reader must give. The third frame of the file has a broken CRC and
// must be dropped.

const GOLDEN_QMDL: &str = include_str!("golden/synthetic.qmdl.hex");
const GOLDEN_FRAMES: &str = include_str!("golden/synthetic.frames.hex");

fn golden_hex(text: &str) -> Vec<Vec<u8>> {
    text.lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .map(|line| {
            let (_name, hex) = line.split_once(' ').unwrap();
            let digits: Vec<u8> = hex.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
            digits
                .chunks(2)
                .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
                .collect()
        })
        .collect()
}

fn golden_file() -> Vec<u8> {
    golden_hex(GOLDEN_QMDL).into_iter().next().unwrap()
}

#[test]
fn the_golden_qmdl_file_gives_the_golden_payloads() {
    let dir = TempDir::new("golden");
    let (mut t, _backend, paths) = transport(&dir);
    t.open().unwrap();
    fs::write(paths.out_dir.join("diag_log_0001.qmdl"), golden_file()).unwrap();

    let mut frames = Vec::new();
    loop {
        let frame = read_frame(&mut t).unwrap();
        if frame.is_empty() {
            break;
        }
        frames.push(frame);
    }

    assert_eq!(frames, golden_hex(GOLDEN_FRAMES));
    assert_eq!(t.stats().frames, 4);
}
