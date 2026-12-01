//! The state machine of the watcher: from state readings and link signals to events and
//! restarts.
//!
//! [`Core`] holds no file. The transport feeds it with readings, crash dump notices and the
//! current `CLOCK_BOOTTIME` time, and the QRTR side feeds it with link signals, so the logic
//! is tested without a device.
//!
//! Rules:
//!
//! - Each change of the read state is one [`RemoteprocEvent`] `{from, to}` at the time of the
//!   reading.
//! - The first reading after the bridge starts is not a change. It sets the start state.
//! - A modem restart is a reading of `running` after the watcher saw a state other than
//!   `running` (crashed, offline, or unknown because the state could not be read). Also a start
//!   state other than `running` that later becomes `running` counts, because no channel to the
//!   modem could be set up before.
//! - Missed transitions: the kernel exposes no crash count or state sequence number, so the
//!   watcher counts what it can prove. A jump from `crashed` to `running` missed `offline`
//!   (one state). A modem link that went down and came back on the QRTR side, while every
//!   reading said `running`, missed two states. That is still a restart. The event then has
//!   `from = unknown`, because the watcher does not know which state came before. It never
//!   makes up the missed states.
//! - A new device coredump sets the `devcoredump_seen` flag of the next event that comes
//!   within [`DEVCOREDUMP_WINDOW_NS`].
//! - At most [`MAX_PENDING`] events wait for the reader. When the queue is full, the oldest
//!   event is dropped and counted.

use std::collections::VecDeque;

use nj_core::{RecordTime, RemoteprocEvent, RemoteprocState};

use crate::state::{is_running, skipped_states};

/// The most events that wait for the reader.
pub const MAX_PENDING: usize = 32;

/// How long after a new device coredump the next event still gets the flag, in nanoseconds.
pub const DEVCOREDUMP_WINDOW_NS: i64 = 60_000_000_000;

/// The number of states missed by a stop and start seen only on the QRTR link.
const MISSED_IN_HIDDEN_CYCLE: u64 = 2;

/// What one reading changed.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Observation {
    /// True when the reading was a change and an event was queued.
    pub changed: bool,
    /// True when the reading completed a modem restart.
    pub restarted: bool,
}

/// The counters of the watcher.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Counters {
    /// Modem restarts.
    pub restarts: u64,
    /// States that happened but that no reading saw.
    pub missed_transitions: u64,
    /// New device coredumps.
    pub devcoredumps: u64,
    /// Events dropped because the queue was full.
    pub events_dropped: u64,
    /// Failed reads of the `state` attribute.
    pub read_errors: u64,
    /// Modem link losses reported by the QRTR side.
    pub link_losses: u64,
}

/// The watcher state. See the module documentation for the rules.
#[derive(Debug, Default)]
pub struct Core {
    /// The selected processor entry, for example `remoteproc1`. Empty when none is selected.
    entry: String,
    /// The processor name, for example `mss`. It goes into each event.
    name: String,
    /// The last state read.
    last: RemoteprocState,
    /// True after the first reading.
    observed: bool,
    /// True when a state other than `running` was seen since the last `running`.
    down: bool,
    /// True when the QRTR link went down since the last reading that was not `running`.
    link_down: bool,
    /// True when the QRTR link went down and came back since the last reading.
    hidden_cycle: bool,
    /// The time until which the next event gets the `devcoredump` flag.
    devcoredump_until_ns: Option<i64>,
    /// The time of the last change.
    last_change_ns: Option<i64>,
    /// Events that wait for the reader.
    pending: VecDeque<RemoteprocEvent>,
    /// The counters.
    counters: Counters,
    /// True after a restart until the health report takes it.
    restart_flag: bool,
}

impl Core {
    /// Makes an empty state machine.
    pub fn new() -> Self {
        Self::default()
    }

    /// Sets the selected processor. A new entry clears the link evidence of the old one.
    pub fn select(&mut self, entry: &str, name: &str) {
        if self.entry != entry {
            self.clear_link_evidence();
        }
        entry.clone_into(&mut self.entry);
        name.clone_into(&mut self.name);
    }

    /// The selected processor entry. Empty when none is selected.
    pub fn entry(&self) -> &str {
        &self.entry
    }

    /// The processor name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// The last state read. [`RemoteprocState::Unknown`] before the first reading.
    pub fn state(&self) -> RemoteprocState {
        self.last
    }

    /// The counters.
    pub fn counters(&self) -> Counters {
        self.counters
    }

    /// The time of the last change.
    pub fn last_change_ns(&self) -> Option<i64> {
        self.last_change_ns
    }

    /// The number of events that wait for the reader.
    pub fn pending_len(&self) -> usize {
        self.pending.len()
    }

    /// Takes the restart flag for the health report. True once after each restart (or after
    /// several restarts that came before the report).
    pub fn take_restart_flag(&mut self) -> bool {
        std::mem::take(&mut self.restart_flag)
    }

    /// Counts a failed read of the `state` attribute.
    pub fn count_read_error(&mut self) {
        self.counters.read_errors = self.counters.read_errors.saturating_add(1);
    }

    /// Records a new device coredump at `now_ns`.
    ///
    /// The watcher only lists the device coredump class, so it counts a dump of any device,
    /// not only of the modem (for example a Wi-Fi or GPU dump). The flag on the next event
    /// therefore means "a dump appeared near this change", not "the modem dumped". A check of
    /// the dump's failing device can make it exact later.
    pub fn note_devcoredump(&mut self, now_ns: i64) {
        self.counters.devcoredumps = self.counters.devcoredumps.saturating_add(1);
        self.devcoredump_until_ns = Some(now_ns.saturating_add(DEVCOREDUMP_WINDOW_NS));
    }

    /// Records that the QRTR side lost the modem link, for example every modem server left
    /// or the socket reported a network reset.
    pub fn on_link_down(&mut self) {
        self.counters.link_losses = self.counters.link_losses.saturating_add(1);
        self.link_down = true;
    }

    /// Records that the QRTR side sees the modem again. After a loss, this is evidence of a
    /// full stop and start.
    pub fn on_link_up(&mut self) {
        if self.link_down {
            self.link_down = false;
            self.hidden_cycle = true;
        }
    }

    /// Takes the oldest waiting event.
    pub fn take_event(&mut self) -> Option<RemoteprocEvent> {
        self.pending.pop_front()
    }

    /// Handles one reading of the state at `now_ns`.
    ///
    /// `None` means the state could not be read. It becomes `unknown`, which is weak evidence:
    /// a failed read is not a crash. Consumers, for example the modem-crash detector, must not
    /// treat a change to or from `unknown` as a confirmed crash or restart of the modem. The
    /// modem clients still set up their channels again after `unknown` then `running`, because
    /// that costs nothing when the modem did not restart.
    pub fn observe(&mut self, reading: Option<RemoteprocState>, now_ns: i64) -> Observation {
        let state = reading.unwrap_or(RemoteprocState::Unknown);
        self.expire_devcoredump(now_ns);

        if !self.observed {
            self.observed = true;
            self.last = state;
            self.down = !is_running(state);
            self.clear_link_evidence();
            return Observation::default();
        }

        if state == self.last {
            let mut result = Observation::default();
            if is_running(state) && self.hidden_cycle {
                self.counters.missed_transitions = self
                    .counters
                    .missed_transitions
                    .saturating_add(MISSED_IN_HIDDEN_CYCLE);
                self.queue(RemoteprocState::Unknown, state, now_ns);
                self.mark_restart();
                result = Observation {
                    changed: true,
                    restarted: true,
                };
            }
            if is_running(state) {
                // A completed cycle is used up. A link loss without its return stays, because
                // the state may change soon.
                self.hidden_cycle = false;
            } else {
                self.clear_link_evidence();
            }
            return result;
        }

        self.counters.missed_transitions = self
            .counters
            .missed_transitions
            .saturating_add(skipped_states(self.last, state));
        self.queue(self.last, state, now_ns);
        let mut result = Observation {
            changed: true,
            restarted: false,
        };
        if is_running(state) {
            if self.down {
                self.mark_restart();
                result.restarted = true;
            }
            self.down = false;
            // The restart is counted here. A link loss from before it belongs to the same
            // restart, so its later return must not count a second one.
            self.clear_link_evidence();
        } else {
            self.down = true;
            self.clear_link_evidence();
        }
        self.last = state;
        result
    }

    fn clear_link_evidence(&mut self) {
        self.link_down = false;
        self.hidden_cycle = false;
    }

    fn expire_devcoredump(&mut self, now_ns: i64) {
        if self
            .devcoredump_until_ns
            .is_some_and(|until| now_ns > until)
        {
            self.devcoredump_until_ns = None;
        }
    }

    fn mark_restart(&mut self) {
        self.counters.restarts = self.counters.restarts.saturating_add(1);
        self.restart_flag = true;
    }

    fn queue(&mut self, from: RemoteprocState, to: RemoteprocState, now_ns: i64) {
        let mut event = RemoteprocEvent::new(RecordTime::received(now_ns));
        event.name.clone_from(&self.name);
        event.from = from;
        event.to = to;
        event.devcoredump_seen = self.devcoredump_until_ns.take().is_some();
        if self.pending.len() >= MAX_PENDING {
            self.pending.pop_front();
            self.counters.events_dropped = self.counters.events_dropped.saturating_add(1);
        }
        self.pending.push_back(event);
        self.last_change_ns = Some(now_ns);
    }
}
