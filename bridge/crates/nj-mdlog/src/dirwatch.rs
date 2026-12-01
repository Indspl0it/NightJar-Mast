//! A kernel watch on the log folder. A file that the logger writes there notifies a
//! [`ChangeHub`]; a file that is created or moved in also raises a flag, so that the tailer lists
//! the folder only then. The transport blocks on the hub instead of reading the folder in a loop.
//!
//! The watch uses two inotify instances: one for the writes (a wake to read new bytes) and one
//! for new files (a wake and the flag). Nothing here parses an inotify event: the descriptor that
//! is readable says what happened.

use std::io;
use std::io::Write;
use std::os::fd::OwnedFd;
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread::JoinHandle;

use nj_core::ChangeHub;
use rustix::event::{PollFd, PollFlags, poll};
use rustix::fs::inotify::{self, CreateFlags, WatchFlags};
use rustix::io::Errno;

/// The size of the buffer that empties an inotify queue.
const DRAIN_BUF_LEN: usize = 4096;

/// Watches one folder on its own thread. [`DirWatch::stop`] (and drop) ends the thread.
#[derive(Debug)]
pub struct DirWatch {
    stop: UnixStream,
    thread: Option<JoinHandle<()>>,
}

impl DirWatch {
    /// Starts the watch. A write in `dir` notifies `hub`. A file that is created or moved into
    /// `dir` sets `created` (when it is `Some`) and then notifies `hub`.
    ///
    /// # Errors
    /// An I/O error when inotify, the folder watch, the stop pipe or the thread cannot start.
    pub fn start(
        dir: &Path,
        hub: Arc<ChangeHub>,
        created: Option<Arc<AtomicBool>>,
    ) -> io::Result<Self> {
        let writes = inotify::init(CreateFlags::CLOEXEC | CreateFlags::NONBLOCK)?;
        inotify::add_watch(&writes, dir, WatchFlags::MODIFY | WatchFlags::CLOSE_WRITE)?;
        let new_files = inotify::init(CreateFlags::CLOEXEC | CreateFlags::NONBLOCK)?;
        inotify::add_watch(&new_files, dir, WatchFlags::CREATE | WatchFlags::MOVED_TO)?;
        let (stop_rx, stop_tx) = UnixStream::pair()?;
        let thread = std::thread::Builder::new()
            .name("nj-mdlog-watch".to_owned())
            .spawn(move || run(&writes, &new_files, &stop_rx, &hub, created.as_deref()))?;
        Ok(Self {
            stop: stop_tx,
            thread: Some(thread),
        })
    }

    /// Ends the thread and waits for it. Safe to call more than one time.
    pub fn stop(&mut self) {
        // A byte on the pipe, or the close of the pipe at drop, ends the poll.
        let _ = (&self.stop).write(&[1]);
        if let Some(thread) = self.thread.take()
            && thread.join().is_err()
        {
            log::warn!("mdlog: the folder watch thread ended with a panic");
        }
    }
}

impl Drop for DirWatch {
    fn drop(&mut self) {
        self.stop();
    }
}

/// Empties the inotify queue of `fd`.
fn drain(fd: &OwnedFd, buf: &mut [u8]) {
    loop {
        match rustix::io::read(fd, &mut *buf) {
            Ok(0) => break,
            Ok(_) => {}
            Err(Errno::INTR) => {}
            Err(_) => break,
        }
    }
}

fn run(
    writes: &OwnedFd,
    new_files: &OwnedFd,
    stop: &UnixStream,
    hub: &ChangeHub,
    created: Option<&AtomicBool>,
) {
    let mut buf = [0_u8; DRAIN_BUF_LEN];
    loop {
        let mut fds = [
            PollFd::new(writes, PollFlags::IN),
            PollFd::new(new_files, PollFlags::IN),
            PollFd::new(stop, PollFlags::IN | PollFlags::HUP),
        ];
        match poll(&mut fds, None) {
            Ok(_) => {}
            Err(Errno::INTR) => continue,
            Err(err) => {
                log::warn!("mdlog: the folder watch poll failed ({err}); the watch ends");
                hub.notify();
                return;
            }
        }
        let [write_ready, new_ready, end] = fds;
        if !end.revents().is_empty() {
            return;
        }
        let mut notify = false;
        if !new_ready.revents().is_empty() {
            drain(new_files, &mut buf);
            // Raise the flag before the notice, so a reader that wakes sees it.
            if let Some(flag) = created {
                flag.store(true, Ordering::Release);
            }
            notify = true;
        }
        if !write_ready.revents().is_empty() {
            drain(writes, &mut buf);
            notify = true;
        }
        if notify {
            hub.notify();
        }
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use nj_core::Wait;

    use super::*;

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("nj-mdlog-watch-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap_or_default();
        dir
    }

    #[test]
    fn a_file_written_in_the_folder_wakes_the_hub_and_stop_ends_the_thread() {
        let dir = temp_dir("write");
        let hub = Arc::new(ChangeHub::new());
        let seen = hub.epoch();
        let mut watch = DirWatch::start(&dir, Arc::clone(&hub), None).unwrap();

        std::fs::write(dir.join("a.qmdl"), b"x").unwrap();

        let waited = hub.wait_after(seen, Some(Duration::from_secs(10)));
        assert!(matches!(waited, Wait::Changed(_)), "got {waited:?}");
        watch.stop();
        watch.stop();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_new_file_raises_the_flag_and_a_later_write_does_not() {
        let dir = temp_dir("flag");
        let hub = Arc::new(ChangeHub::new());
        let flag = Arc::new(AtomicBool::new(false));
        let mut watch = DirWatch::start(&dir, Arc::clone(&hub), Some(Arc::clone(&flag))).unwrap();

        let seen = hub.epoch();
        std::fs::write(dir.join("a.qmdl"), b"x").unwrap();
        let waited = hub.wait_after(seen, Some(Duration::from_secs(10)));
        assert!(matches!(waited, Wait::Changed(_)), "got {waited:?}");
        // The flag is raised before the notice.
        assert!(flag.swap(false, Ordering::AcqRel));

        // A write into the same file wakes the hub and leaves the flag down.
        let seen = hub.epoch();
        std::fs::write(dir.join("a.qmdl"), b"xy").unwrap();
        let waited = hub.wait_after(seen, Some(Duration::from_secs(10)));
        assert!(matches!(waited, Wait::Changed(_)), "got {waited:?}");
        assert!(!flag.load(Ordering::Acquire));
        watch.stop();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_folder_that_does_not_exist_is_refused() {
        let hub = Arc::new(ChangeHub::new());
        assert!(DirWatch::start(Path::new("/nonexistent/nj-mdlog"), hub, None).is_err());
    }
}
