//! The orphan logger stop with a fake exec backend, a fake clock and a fake `/proc`.

#![allow(clippy::arithmetic_side_effects)]
#![cfg(unix)]
#![cfg(test)]

use std::fs;
use std::io::ErrorKind;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use nj_exec::{
    Argv, CapturedOutput, Clock, ExecBackend, ExecError, ExitState, OutputCaps, Runner,
    RunningProcess,
};
use nj_mdlog::{OrphanStop, stop_orphan_logger};

const MARKER: &str = "/data/local/tmp/nightjar-mast/mdlog/out";

#[derive(Debug, Default)]
struct Shared {
    spawned: Vec<Vec<String>>,
    /// The fake `/proc` entry that the stop command removes, when the logger obeys.
    obey_dir: Option<PathBuf>,
    spawn_fails: bool,
}

#[derive(Debug, Clone, Default)]
struct FakeBackend(Arc<Mutex<Shared>>);

struct Stopper;

impl RunningProcess for Stopper {
    fn try_wait(&mut self) -> Result<Option<ExitState>, ExecError> {
        Ok(Some(ExitState::Code(0)))
    }

    fn kill(&mut self) -> Result<(), ExecError> {
        Ok(())
    }

    fn finish(self, _grace: Duration) -> CapturedOutput {
        CapturedOutput::default()
    }
}

impl ExecBackend for FakeBackend {
    type Process = Stopper;

    fn spawn(&self, argv: &Argv, _caps: OutputCaps) -> Result<Stopper, ExecError> {
        let mut shared = self.0.lock().unwrap();
        if shared.spawn_fails {
            return Err(ExecError::Spawn(ErrorKind::NotFound));
        }
        shared.spawned.push(argv.args().to_vec());
        if let Some(dir) = shared.obey_dir.take() {
            let _ = fs::remove_dir_all(dir);
        }
        Ok(Stopper)
    }
}

#[derive(Debug, Clone)]
struct FakeClock {
    base: Instant,
    offset: Arc<Mutex<Duration>>,
}

impl Clock for FakeClock {
    fn now(&self) -> Instant {
        self.base + *self.offset.lock().unwrap()
    }

    fn sleep(&self, duration: Duration) {
        *self.offset.lock().unwrap() += duration;
    }
}

fn clock() -> FakeClock {
    FakeClock {
        base: Instant::now(),
        offset: Arc::new(Mutex::new(Duration::ZERO)),
    }
}

fn proc_with(tag: &str, entries: &[(&str, &str, &str)]) -> PathBuf {
    let root = std::env::temp_dir().join(format!("nj-mdlog-orphan-{tag}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    for (pid, stat, cmdline) in entries {
        let dir = root.join(pid);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("stat"), stat).unwrap();
        fs::write(dir.join("cmdline"), cmdline).unwrap();
    }
    fs::create_dir_all(&root).unwrap();
    root
}

const ORPHAN: (&str, &str, &str) = (
    "200",
    "200 (diag_mdlog) S 1 200",
    "/vendor/bin/diag_mdlog\0-o\0/data/local/tmp/nightjar-mast/mdlog/out\0-c\0",
);

#[test]
fn no_orphan_runs_no_command() {
    let root = proc_with("none", &[("1", "1 (init) S 0 1", "init\0")]);
    let backend = FakeBackend::default();
    let c = clock();
    let runner = Runner::with_clock(backend.clone(), c.clone());
    let result = stop_orphan_logger(&runner, &c, &root, 60, MARKER);
    assert_eq!(result, OrphanStop::NoneFound);
    assert!(backend.0.lock().unwrap().spawned.is_empty());
    let _ = fs::remove_dir_all(root);
}

#[test]
fn an_orphan_is_asked_to_stop_and_the_wait_ends_when_it_is_gone() {
    let root = proc_with("stops", &[ORPHAN]);
    let backend = FakeBackend::default();
    backend.0.lock().unwrap().obey_dir = Some(root.join("200"));
    let c = clock();
    let runner = Runner::with_clock(backend.clone(), c.clone());
    let result = stop_orphan_logger(&runner, &c, &root, 60, MARKER);
    assert_eq!(result, OrphanStop::Stopped);
    let spawned = backend.0.lock().unwrap().spawned.clone();
    assert_eq!(spawned.len(), 1);
    assert!(spawned[0].iter().any(|arg| arg == "-k"));
    let _ = fs::remove_dir_all(root);
}

#[test]
fn an_orphan_that_ignores_the_stop_is_left_alone_after_the_wait() {
    let root = proc_with("ignores", &[ORPHAN]);
    let backend = FakeBackend::default();
    let c = clock();
    let runner = Runner::with_clock(backend.clone(), c.clone());
    let result = stop_orphan_logger(&runner, &c, &root, 60, MARKER);
    assert_eq!(result, OrphanStop::StillRunning);
    assert_eq!(backend.0.lock().unwrap().spawned.len(), 1);
    let _ = fs::remove_dir_all(root);
}

#[test]
fn a_logger_of_another_tool_and_a_child_of_the_bridge_are_not_touched() {
    let root = proc_with(
        "others",
        &[
            (
                "300",
                "300 (diag_mdlog) S 1 300",
                "diag_mdlog\0-o\0/sdcard/other\0",
            ),
            (
                "400",
                "400 (diag_mdlog) S 60 400",
                "diag_mdlog\0-o\0/data/local/tmp/nightjar-mast/mdlog/out\0",
            ),
        ],
    );
    let backend = FakeBackend::default();
    let c = clock();
    let runner = Runner::with_clock(backend.clone(), c.clone());
    let result = stop_orphan_logger(&runner, &c, &root, 60, MARKER);
    assert_eq!(result, OrphanStop::NoneFound);
    assert!(backend.0.lock().unwrap().spawned.is_empty());
    let _ = fs::remove_dir_all(root);
}

#[test]
fn a_stop_command_that_does_not_start_still_ends_the_wait() {
    let root = proc_with("nostart", &[ORPHAN]);
    let backend = FakeBackend::default();
    backend.0.lock().unwrap().spawn_fails = true;
    let c = clock();
    let runner = Runner::with_clock(backend, c.clone());
    let result = stop_orphan_logger(&runner, &c, &root, 60, MARKER);
    assert_eq!(result, OrphanStop::StillRunning);
    let _ = fs::remove_dir_all(root);
}
