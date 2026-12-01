//! A change signal: threads block on it and wake when something changes.
//!
//! The bridge does not poll and does not retry on a timer. A thread that needs something that is
//! not there yet blocks on a [`ChangeHub`]. A source of events (a kernel uevent, a QRTR
//! new-server notice, a sysfs attribute) calls [`ChangeHub::notify`] and every waiting thread
//! tries again once. A hub that is closed wakes every waiter at once, for the shutdown.

use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

/// A wait that a transport with nothing to read makes instead of a timed read: it blocks until
/// the bridge shuts down (the bridge closes the hub that the wait is built on). It has no timer.
pub type IdleWait = std::sync::Arc<dyn Fn() + Send + Sync>;

/// How a wait on a [`ChangeHub`] ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Wait {
    /// A notice came. The value is the new epoch: pass it to the next wait.
    Changed(u64),
    /// The hub is closed. No notice will come.
    Closed,
    /// The limit passed with no notice.
    TimedOut,
}

#[derive(Debug, Default)]
struct HubState {
    epoch: u64,
    closed: bool,
}

/// A counter of changes with a condition variable. Waiters pass the epoch they last saw, so a
/// notice that comes between two waits is never lost.
#[derive(Debug, Default)]
pub struct ChangeHub {
    state: Mutex<HubState>,
    wake: Condvar,
    /// Hubs that get every notice and the close of this hub too.
    links: Mutex<Vec<Arc<ChangeHub>>>,
}

fn lock(mutex: &Mutex<HubState>) -> MutexGuard<'_, HubState> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl ChangeHub {
    /// Makes an open hub at epoch 0.
    pub fn new() -> Self {
        Self::default()
    }

    /// The current epoch. Read it before the step that may need a change, then wait after it.
    pub fn epoch(&self) -> u64 {
        lock(&self.state).epoch
    }

    /// True after [`ChangeHub::close`].
    pub fn is_closed(&self) -> bool {
        lock(&self.state).closed
    }

    /// Makes `other` get every notice and the close of this hub as well, so that one thread can
    /// block on `other` and wake for several sources. A link does not forward notices of `other`
    /// back. Never link two hubs in a ring.
    pub fn link(&self, other: Arc<ChangeHub>) {
        self.links
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(other);
    }

    fn linked(&self) -> Vec<Arc<ChangeHub>> {
        self.links
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// Records one change and wakes every waiter.
    pub fn notify(&self) {
        {
            let mut state = lock(&self.state);
            state.epoch = state.epoch.saturating_add(1);
        }
        self.wake.notify_all();
        for hub in self.linked() {
            hub.notify();
        }
    }

    /// Closes the hub and wakes every waiter. Later waits end at once with [`Wait::Closed`].
    pub fn close(&self) {
        lock(&self.state).closed = true;
        self.wake.notify_all();
        for hub in self.linked() {
            hub.close();
        }
    }

    /// Blocks until the epoch is not `seen`, the hub closes, or `limit` passes.
    ///
    /// `limit` is `None` for no time limit: the wait then ends only on a notice or on close. A
    /// limit is for one bounded request, for example a transport read, not for a retry timer.
    pub fn wait_after(&self, seen: u64, limit: Option<Duration>) -> Wait {
        let deadline = limit.and_then(|limit| Instant::now().checked_add(limit));
        let mut state = lock(&self.state);
        loop {
            if state.closed {
                return Wait::Closed;
            }
            if state.epoch != seen {
                return Wait::Changed(state.epoch);
            }
            state = match (limit, deadline) {
                (None, _) => self
                    .wake
                    .wait(state)
                    .unwrap_or_else(PoisonError::into_inner),
                (Some(_), Some(at)) => {
                    let left = at.saturating_duration_since(Instant::now());
                    if left.is_zero() {
                        return Wait::TimedOut;
                    }
                    self.wake
                        .wait_timeout(state, left)
                        .unwrap_or_else(PoisonError::into_inner)
                        .0
                }
                // The limit is too large to add to the clock: wait without a limit.
                (Some(_), None) => self
                    .wake
                    .wait(state)
                    .unwrap_or_else(PoisonError::into_inner),
            };
        }
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::thread;

    use super::*;

    #[test]
    fn a_linked_hub_gets_the_notices_and_the_close() {
        let source = ChangeHub::new();
        let target = Arc::new(ChangeHub::new());
        source.link(Arc::clone(&target));
        let seen = target.epoch();

        source.notify();
        assert_eq!(target.wait_after(seen, None), Wait::Changed(1));
        // The link goes one way only.
        target.notify();
        assert_eq!(source.epoch(), 1);

        source.close();
        assert_eq!(target.wait_after(2, None), Wait::Closed);
    }

    #[test]
    fn a_notice_before_the_wait_is_not_lost() {
        let hub = ChangeHub::new();
        let seen = hub.epoch();
        hub.notify();
        assert_eq!(hub.wait_after(seen, None), Wait::Changed(1));
    }

    #[test]
    fn a_wait_with_no_notice_times_out() {
        let hub = ChangeHub::new();
        let seen = hub.epoch();
        assert_eq!(
            hub.wait_after(seen, Some(Duration::from_millis(20))),
            Wait::TimedOut
        );
    }

    #[test]
    fn a_notice_wakes_a_blocked_waiter() {
        let hub = Arc::new(ChangeHub::new());
        let waiter = {
            let hub = Arc::clone(&hub);
            thread::spawn(move || hub.wait_after(0, None))
        };
        // The notice comes whether the waiter is already blocked or not yet started.
        hub.notify();
        assert_eq!(waiter.join().ok(), Some(Wait::Changed(1)));
    }

    #[test]
    fn close_wakes_every_waiter_and_stays_closed() {
        let hub = Arc::new(ChangeHub::new());
        let waiters: Vec<_> = (0..3)
            .map(|_| {
                let hub = Arc::clone(&hub);
                thread::spawn(move || hub.wait_after(0, None))
            })
            .collect();
        hub.close();
        for waiter in waiters {
            assert_eq!(waiter.join().ok(), Some(Wait::Closed));
        }
        assert!(hub.is_closed());
        assert_eq!(hub.wait_after(0, Some(Duration::ZERO)), Wait::Closed);
    }

    #[test]
    fn the_epoch_grows_with_each_notice() {
        let hub = ChangeHub::new();
        hub.notify();
        hub.notify();
        assert_eq!(hub.epoch(), 2);
        assert_eq!(hub.wait_after(1, None), Wait::Changed(2));
    }
}
