//! The one process-wide lock of the enforcement journal.
//!
//! The journal has more than one writer in the bridge: the guarded writer appends a `pending`
//! line before each change, and "restore everything" appends closing lines and may compact or
//! quarantine the file. They run on different threads. Without one lock, a restore that
//! renames a rewritten file over the journal can run while a write appends to the old file, and
//! the line of that write is lost.
//!
//! The lock is reentrant for one thread: the IPC server takes it around a whole write or restore,
//! and the journal methods take it again inside. The inner take costs one counter step.
//!
//! A panic while the lock is held leaves the journal files whole, because every rewrite goes to a
//! temporary file that is renamed over the log. So a poisoned lock is taken as it is.

use std::cell::Cell;
use std::sync::{Mutex, MutexGuard, PoisonError};

static JOURNAL: Mutex<()> = Mutex::new(());

thread_local! {
    /// How many guards this thread holds now.
    static DEPTH: Cell<usize> = const { Cell::new(0) };
}

/// Holds the journal lock until it is dropped.
#[derive(Debug)]
pub struct JournalGuard {
    /// The real lock. `None` for a guard taken inside another guard of the same thread.
    outer: Option<MutexGuard<'static, ()>>,
}

/// Takes the journal lock. Waits while another thread holds it. A thread that holds it already
/// gets a nested guard at once.
pub fn lock_journal() -> JournalGuard {
    let nested = DEPTH.with(|depth| depth.get() > 0);
    let outer = if nested {
        None
    } else {
        Some(JOURNAL.lock().unwrap_or_else(PoisonError::into_inner))
    };
    DEPTH.with(|depth| depth.set(depth.get().saturating_add(1)));
    JournalGuard { outer }
}

impl Drop for JournalGuard {
    fn drop(&mut self) {
        DEPTH.with(|depth| depth.set(depth.get().saturating_sub(1)));
        // The outer guard, when there is one, drops with the field.
        let _ = self.outer.take();
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, mpsc};
    use std::thread;
    use std::time::Duration;

    use super::*;

    #[test]
    fn the_same_thread_can_take_the_lock_again() {
        let outer = lock_journal();
        let inner = lock_journal();
        drop(inner);
        drop(outer);
        // Free again for the next take.
        drop(lock_journal());
    }

    #[test]
    fn another_thread_waits_until_the_guard_drops() {
        let guard = lock_journal();
        let got = Arc::new(AtomicBool::new(false));
        let (tx, rx) = mpsc::channel::<()>();
        let seen = Arc::clone(&got);
        let waiter = thread::spawn(move || {
            let _taken = lock_journal();
            seen.store(true, Ordering::SeqCst);
            let _ = tx.send(());
        });
        // The other thread cannot get the lock while this one holds it.
        assert!(rx.recv_timeout(Duration::from_millis(150)).is_err());
        assert!(!got.load(Ordering::SeqCst));
        drop(guard);
        assert!(rx.recv_timeout(Duration::from_secs(5)).is_ok());
        assert!(waiter.join().is_ok());
        assert!(got.load(Ordering::SeqCst));
    }

    #[test]
    fn a_nested_guard_keeps_the_lock_until_the_outer_one_drops() {
        let outer = lock_journal();
        let inner = lock_journal();
        let (tx, rx) = mpsc::channel::<()>();
        let waiter = thread::spawn(move || {
            let _taken = lock_journal();
            let _ = tx.send(());
        });
        drop(inner);
        assert!(rx.recv_timeout(Duration::from_millis(150)).is_err());
        drop(outer);
        assert!(rx.recv_timeout(Duration::from_secs(5)).is_ok());
        assert!(waiter.join().is_ok());
    }
}
