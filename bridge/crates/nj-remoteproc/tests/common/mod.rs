//! Test helpers: a fake remoteproc directory tree, a fake clock and a fake notice waiter.

#![allow(
    dead_code,
    reason = "each test file uses a different part of the helpers"
)]

use std::fs::{self, File};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};

use nj_core::{BridgeError, Frame, RemoteprocEvent, Transport};
use nj_remoteproc::wire;
use nj_remoteproc::{Clock, RemoteprocTransport, Waiter, WakeFd, WatcherConfig};

pub type TestResult = Result<(), Box<dyn std::error::Error>>;

/// One second in nanoseconds.
pub const SEC: i64 = 1_000_000_000;

/// One millisecond in nanoseconds.
pub const MS: i64 = 1_000_000;

/// A fake `/sys/class` tree in the cargo test directory, with a `remoteproc` and a
/// `devcoredump` folder. It is removed on drop.
pub struct FakeTree {
    base: PathBuf,
}

impl FakeTree {
    pub fn new(tag: &str) -> io::Result<Self> {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let base = Path::new(env!("CARGO_TARGET_TMPDIR")).join(format!(
            "remoteproc-{tag}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        if base.exists() {
            fs::remove_dir_all(&base)?;
        }
        fs::create_dir_all(base.join("remoteproc"))?;
        Ok(Self { base })
    }

    /// The fake `/sys/class/remoteproc`.
    pub fn root(&self) -> PathBuf {
        self.base.join("remoteproc")
    }

    /// The fake `/sys/class/devcoredump`. It does not exist until the first dump.
    pub fn dumps(&self) -> PathBuf {
        self.base.join("devcoredump")
    }

    /// Adds a processor directory with a `name` and a `state` file. The kernel ends both with
    /// a line break.
    pub fn add(&self, entry: &str, name: &str, state: &str) -> io::Result<()> {
        let dir = self.root().join(entry);
        fs::create_dir_all(&dir)?;
        fs::write(dir.join("name"), format!("{name}\n"))?;
        fs::write(dir.join("state"), format!("{state}\n"))
    }

    pub fn set_state(&self, entry: &str, state: &str) -> io::Result<()> {
        fs::write(self.root().join(entry).join("state"), format!("{state}\n"))
    }

    pub fn write_file(&self, entry: &str, file: &str, text: &str) -> io::Result<()> {
        fs::write(self.root().join(entry).join(file), text)
    }

    pub fn read_file(&self, entry: &str, file: &str) -> io::Result<String> {
        fs::read_to_string(self.root().join(entry).join(file))
    }

    pub fn remove(&self, entry: &str) -> io::Result<()> {
        fs::remove_dir_all(self.root().join(entry))
    }

    /// Adds a device coredump entry, as the kernel does after a crash dump.
    pub fn add_dump(&self, name: &str) -> io::Result<()> {
        fs::create_dir_all(self.dumps().join(name))
    }

    /// The sorted file names in one processor directory.
    pub fn list(&self, entry: &str) -> io::Result<Vec<String>> {
        let mut names = Vec::new();
        for item in fs::read_dir(self.root().join(entry))? {
            names.push(item?.file_name().to_string_lossy().into_owned());
        }
        names.sort();
        Ok(names)
    }
}

impl Drop for FakeTree {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.base);
    }
}

/// A clock that moves only when the test moves it.
#[derive(Clone, Default)]
pub struct FakeClock(Arc<AtomicI64>);

impl FakeClock {
    pub fn at(ns: i64) -> Self {
        Self(Arc::new(AtomicI64::new(ns)))
    }

    pub fn set(&self, ns: i64) {
        self.0.store(ns, Ordering::SeqCst);
    }

    pub fn now(&self) -> i64 {
        self.0.load(Ordering::SeqCst)
    }

    pub fn clock(&self) -> Clock {
        let inner = Arc::clone(&self.0);
        Arc::new(move || inner.load(Ordering::SeqCst))
    }
}

/// The test side of a fake notice waiter. Each wait returns at once: true when a notice was
/// queued, false otherwise. It also records whether the waiter got an open file.
#[derive(Clone, Default)]
pub struct NoticeFeed {
    notices: Arc<AtomicU64>,
    fail_next: Arc<AtomicBool>,
    saw_file: Arc<AtomicBool>,
    waits: Arc<AtomicU64>,
}

impl NoticeFeed {
    pub fn notify(&self) {
        self.notices.fetch_add(1, Ordering::SeqCst);
    }

    pub fn fail_next_wait(&self) {
        self.fail_next.store(true, Ordering::SeqCst);
    }

    pub fn saw_file(&self) -> bool {
        self.saw_file.load(Ordering::SeqCst)
    }

    pub fn waits(&self) -> u64 {
        self.waits.load(Ordering::SeqCst)
    }

    pub fn waiter(&self) -> Waiter {
        let feed = self.clone();
        Arc::new(
            move |file: Option<&File>, _wake: Option<WakeFd<'_>>| -> io::Result<bool> {
                feed.waits.fetch_add(1, Ordering::SeqCst);
                if file.is_some() {
                    feed.saw_file.store(true, Ordering::SeqCst);
                }
                if feed.fail_next.swap(false, Ordering::SeqCst) {
                    return Err(io::Error::other("test wait failure"));
                }
                // Takes one notice when one is waiting; never goes below zero.
                let mut current = feed.notices.load(Ordering::SeqCst);
                let taken = loop {
                    let Some(next) = current.checked_sub(1) else {
                        break false;
                    };
                    match feed.notices.compare_exchange_weak(
                        current,
                        next,
                        Ordering::SeqCst,
                        Ordering::SeqCst,
                    ) {
                        Ok(_) => break true,
                        Err(seen) => current = seen,
                    }
                };
                Ok(taken)
            },
        )
    }
}

/// A watcher setup on the fake tree, the fake clock and the fake waiter.
pub fn config(tree: &FakeTree, clock: &FakeClock, feed: &NoticeFeed) -> WatcherConfig {
    WatcherConfig {
        root: tree.root(),
        devcoredump_root: tree.dumps(),
        clock: clock.clock(),
        waiter: feed.waiter(),
    }
}

/// Reads one frame. Returns the decoded event, or `None` after a quiet round (timeout).
pub fn next_event(
    transport: &mut RemoteprocTransport,
) -> Result<Option<RemoteprocEvent>, BridgeError> {
    let mut frame = Frame::new();
    match transport.read(&mut frame) {
        Ok(()) => Ok(Some(wire::decode(frame.bytes(), frame.received_ns())?)),
        Err(BridgeError::Timeout { .. }) => Ok(None),
        Err(err) => Err(err),
    }
}
