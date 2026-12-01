//! Fake exec backend and fake clock. Nothing here starts a real process.

#![allow(dead_code, reason = "each test file uses a different part of the fake")]

use std::cell::{Cell, RefCell};
use std::collections::VecDeque;
use std::io::ErrorKind;
use std::rc::Rc;
use std::time::{Duration, Instant};

use nj_exec::{
    Argv, CapturedOutput, Clock, ExecBackend, ExecError, ExitState, OutputCaps, RunningProcess,
};

/// Signal number the fake reports for a killed process.
pub const SIGKILL: i32 = 9;

#[derive(Debug)]
struct FakeTime {
    base: Instant,
    offset: Cell<Duration>,
}

/// A clock that moves only when the runner sleeps or a test advances it.
#[derive(Debug, Clone)]
pub struct FakeClock(Rc<FakeTime>);

impl FakeClock {
    pub fn new() -> Self {
        Self(Rc::new(FakeTime {
            base: Instant::now(),
            offset: Cell::new(Duration::ZERO),
        }))
    }

    pub fn advance(&self, duration: Duration) {
        let offset = self.0.offset.get().saturating_add(duration);
        self.0.offset.set(offset);
    }

    pub fn elapsed(&self) -> Duration {
        self.0.offset.get()
    }
}

impl Default for FakeClock {
    fn default() -> Self {
        Self::new()
    }
}

impl Clock for FakeClock {
    fn now(&self) -> Instant {
        self.0
            .base
            .checked_add(self.0.offset.get())
            .unwrap_or(self.0.base)
    }

    fn sleep(&self, duration: Duration) {
        self.advance(duration);
    }
}

/// How one fake process behaves.
#[derive(Debug, Clone)]
pub struct Script {
    /// Time after start at which the process ends by itself. `None` = never.
    pub ends_after: Option<Duration>,
    /// Exit state when it ends by itself.
    pub exit: ExitState,
    /// True when the kill signal ends it.
    pub ends_on_kill: bool,
    /// Output the backend returns.
    pub output: CapturedOutput,
    /// Spawn fails with this error kind.
    pub spawn_error: Option<ErrorKind>,
    /// Every state check fails.
    pub wait_error: bool,
}

impl Script {
    pub fn exits(code: i32, stdout: &[u8], stderr: &[u8]) -> Self {
        Self::ends_after(Duration::ZERO, code, stdout, stderr)
    }

    pub fn ends_after(after: Duration, code: i32, stdout: &[u8], stderr: &[u8]) -> Self {
        Self {
            ends_after: Some(after),
            exit: ExitState::Code(code),
            ends_on_kill: true,
            output: CapturedOutput {
                stdout: stdout.to_vec(),
                stderr: stderr.to_vec(),
                stdout_dropped: 0,
                stderr_dropped: 0,
                complete: true,
            },
            spawn_error: None,
            wait_error: false,
        }
    }

    pub fn hangs() -> Self {
        Self {
            ends_after: None,
            ..Self::exits(0, b"", b"")
        }
    }

    pub fn ignores_kill() -> Self {
        Self {
            ends_on_kill: false,
            ..Self::hangs()
        }
    }

    pub fn spawn_fails(kind: ErrorKind) -> Self {
        Self {
            spawn_error: Some(kind),
            ..Self::exits(0, b"", b"")
        }
    }

    pub fn wait_fails() -> Self {
        Self {
            wait_error: true,
            ..Self::hangs()
        }
    }
}

/// One spawn the runner asked for.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Spawned {
    pub path: String,
    pub args: Vec<String>,
    pub caps: OutputCaps,
}

impl Spawned {
    pub fn line(&self) -> String {
        let mut words = vec![self.path.clone()];
        words.extend(self.args.iter().cloned());
        words.join(" ")
    }
}

/// Plays scripted processes in order and records every spawn.
#[derive(Debug)]
pub struct FakeBackend {
    clock: FakeClock,
    scripts: RefCell<VecDeque<Script>>,
    spawned: RefCell<Vec<Spawned>>,
    kills: Rc<Cell<u32>>,
}

impl FakeBackend {
    pub fn new(clock: &FakeClock, scripts: Vec<Script>) -> Self {
        Self {
            clock: clock.clone(),
            scripts: RefCell::new(scripts.into()),
            spawned: RefCell::new(Vec::new()),
            kills: Rc::new(Cell::new(0)),
        }
    }

    pub fn spawned(&self) -> Vec<Spawned> {
        self.spawned.borrow().clone()
    }

    pub fn lines(&self) -> Vec<String> {
        self.spawned.borrow().iter().map(Spawned::line).collect()
    }

    pub fn kills(&self) -> u32 {
        self.kills.get()
    }
}

impl ExecBackend for FakeBackend {
    type Process = FakeProcess;

    fn spawn(&self, argv: &Argv, caps: OutputCaps) -> Result<FakeProcess, ExecError> {
        self.spawned.borrow_mut().push(Spawned {
            path: argv.path().to_owned(),
            args: argv.args().to_vec(),
            caps,
        });
        let script = self
            .scripts
            .borrow_mut()
            .pop_front()
            .ok_or(ExecError::Spawn(ErrorKind::NotFound))?;
        if let Some(kind) = script.spawn_error {
            return Err(ExecError::Spawn(kind));
        }
        Ok(FakeProcess {
            started: self.clock.now(),
            clock: self.clock.clone(),
            script,
            killed: false,
            kills: Rc::clone(&self.kills),
        })
    }
}

/// A scripted process.
#[derive(Debug)]
pub struct FakeProcess {
    started: Instant,
    clock: FakeClock,
    script: Script,
    killed: bool,
    kills: Rc<Cell<u32>>,
}

impl RunningProcess for FakeProcess {
    fn try_wait(&mut self) -> Result<Option<ExitState>, ExecError> {
        if self.script.wait_error {
            return Err(ExecError::Wait(ErrorKind::Other));
        }
        if self.killed && self.script.ends_on_kill {
            return Ok(Some(ExitState::Signal(SIGKILL)));
        }
        let running_for = self.clock.now().saturating_duration_since(self.started);
        match self.script.ends_after {
            Some(after) if running_for >= after => Ok(Some(self.script.exit)),
            _ => Ok(None),
        }
    }

    fn kill(&mut self) -> Result<(), ExecError> {
        self.killed = true;
        self.kills.set(self.kills.get().saturating_add(1));
        Ok(())
    }

    fn finish(self, _grace: Duration) -> CapturedOutput {
        self.script.output
    }
}
