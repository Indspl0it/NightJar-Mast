//! The shared board that components write their health values into.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::Instant;

use nj_core::ChangeHub;

use crate::aggregate::{Aggregator, HealthReport, HealthSnapshot};
use crate::sample::{
    DiagFlood, HealthSample, HealthSource, InstallLevel, MAX_CAPABILITIES,
    MAX_UNSUPPORTED_REQUESTS, ModemState, ModuleState, QdbMatch, bounded_text,
};

/// The start of the health clock. Set by the first call of [`now_ms`].
static CLOCK_START: OnceLock<Instant> = OnceLock::new();

/// Milliseconds on the health clock: a monotonic clock that starts at the first call. Every part
/// of the bridge that writes a frame time or asks for a report uses it, so the times agree.
pub fn now_ms() -> u64 {
    let start = CLOCK_START.get_or_init(Instant::now);
    u64::try_from(start.elapsed().as_millis()).unwrap_or(u64::MAX)
}

/// A function that tells another component that a value of the board changed.
type Waker = Arc<dyn Fn() + Send + Sync>;

/// The slot for the waker of the app link. Set once; a change of a value calls it.
#[derive(Default)]
struct WakerSlot(Mutex<Option<Waker>>);

impl std::fmt::Debug for WakerSlot {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("WakerSlot")
    }
}

/// Reads the flood counters when a sample is made.
type FloodReader = Arc<dyn Fn() -> DiagFlood + Send + Sync>;

/// The slot for the flood counter reader. The log stream sets it once. A read takes the counters
/// at the moment of the sample, so the frame path never writes to the board for them and no
/// timer is needed.
#[derive(Default)]
struct FloodSlot(Mutex<Option<FloodReader>>);

impl std::fmt::Debug for FloodSlot {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("FloodSlot")
    }
}

/// Thread-safe health values.
///
/// The frame counter and the last frame time are atomics, because the reader thread updates
/// them for every frame. Everything else changes rarely and sits behind one mutex. A poisoned
/// mutex still gives its data: health values have no invariant that a panic can break.
///
/// The board also carries the latest aggregator snapshot (for the IPC `Health` message).
#[derive(Debug, Default)]
pub struct HealthBoard {
    frames_total: AtomicU64,
    /// The last frame time plus one. Zero means no frame yet.
    last_frame_plus_one: AtomicU64,
    rest: Mutex<HealthSample>,
    flood: FloodSlot,
    latest: Mutex<Option<HealthSnapshot>>,
    /// Makes the reports. Made at the first report.
    aggregator: Mutex<Option<Aggregator>>,
    /// Called when a value that the app sees changed.
    waker: WakerSlot,
    /// Notified when a reported value changed. The reporter blocks on it: nothing reads the
    /// board on a timer. A frame is not a change: it only counts.
    changes: ChangeHub,
}

static GLOBAL: OnceLock<Arc<HealthBoard>> = OnceLock::new();

/// The board of this bridge process. Every component writes into the same board.
pub fn global_board() -> Arc<HealthBoard> {
    Arc::clone(GLOBAL.get_or_init(|| {
        // Start the health clock with the board, so that the uptime counts from the start.
        let _ = now_ms();
        Arc::new(HealthBoard::new())
    }))
}

/// Adds one to `counter` and stops at `u64::MAX`.
fn saturating_increment(counter: &AtomicU64) {
    let mut current = counter.load(Ordering::Relaxed);
    while current != u64::MAX {
        match counter.compare_exchange_weak(
            current,
            current.saturating_add(1),
            Ordering::Relaxed,
            Ordering::Relaxed,
        ) {
            Ok(_) => return,
            Err(actual) => current = actual,
        }
    }
}

/// Sets `slot` to `value` when `value` is larger. Times from two threads can come out of order;
/// the board keeps the newest.
fn store_max(slot: &AtomicU64, value: u64) {
    let mut current = slot.load(Ordering::Relaxed);
    while value > current {
        match slot.compare_exchange_weak(current, value, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => return,
            Err(actual) => current = actual,
        }
    }
}

impl HealthBoard {
    /// Makes an empty board: every value unknown.
    pub fn new() -> Self {
        Self::default()
    }

    fn rest(&self) -> MutexGuard<'_, HealthSample> {
        self.rest.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Runs `change` on the values and notifies [`HealthBoard::changes`] only when a value
    /// changed.
    fn modify(&self, change: impl FnOnce(&mut HealthSample)) {
        let differs = {
            let mut rest = self.rest();
            let before = rest.clone();
            change(&mut rest);
            *rest != before
        };
        if differs {
            self.changes.notify();
            self.wake_app();
        }
    }

    /// Runs `change` on the values and wakes nothing. For values that the IPC session writes
    /// while it builds a `Health` message: a wake would only make the session look again.
    fn modify_quiet(&self, change: impl FnOnce(&mut HealthSample)) {
        change(&mut self.rest());
    }

    /// Calls the waker, when one is set. The slot lock is released before the call.
    fn wake_app(&self) {
        let waker = self
            .waker
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone();
        if let Some(wake) = waker {
            wake();
        }
    }

    /// Tells the reporter and the app link that the values changed, for a change that is not a
    /// board value (for example the flood counters, which start again with a new stream).
    pub fn notify_changed(&self) {
        self.changes.notify();
        self.wake_app();
    }

    /// Removes the function that [`HealthBoard::set_waker`] set.
    pub fn clear_waker(&self) {
        *self.waker.0.lock().unwrap_or_else(PoisonError::into_inner) = None;
    }

    /// Sets the function that is called when a value changes. The IPC server uses it to send a
    /// new `Health` message. The function must not block and must not call the board.
    pub fn set_waker(&self, wake: impl Fn() + Send + Sync + 'static) {
        *self.waker.0.lock().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(wake));
    }

    /// Makes a report now, from the values on the board, and publishes it: the latest snapshot
    /// and the requests. The silence of the DIAG stream is judged at this moment, so the app sees
    /// it at the time it reads the health, and no timer runs for it. The reporter thread calls
    /// this after a change; the IPC server calls it when it builds a `Health` message.
    pub fn report(&self) -> HealthReport {
        let report = {
            let mut guard = self
                .aggregator
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            guard
                .get_or_insert_with(|| Aggregator::new(0))
                .report_now(now_ms(), self)
        };
        self.publish(&report);
        report
    }

    /// The hub that is notified when a reported value changes. The reporter blocks on it.
    pub fn changes(&self) -> &ChangeHub {
        &self.changes
    }

    /// Counts one DIAG frame received at `now_ms`.
    pub fn record_frame(&self, now_ms: u64) {
        saturating_increment(&self.frames_total);
        store_max(&self.last_frame_plus_one, now_ms.saturating_add(1));
    }

    /// Sets the install level.
    pub fn set_level(&self, level: InstallLevel) {
        self.modify(|rest| rest.level = level);
    }

    /// Sets the active log transport. `None` when no transport is open.
    pub fn set_transport(&self, name: Option<&str>) {
        self.modify(|rest| rest.transport = name.map(bounded_text));
    }

    /// Clears the active log transport only when it is `name`. A transport that closes does
    /// not clear the name of another transport that opened after it.
    pub fn clear_transport(&self, name: &str) {
        let name = bounded_text(name);
        self.modify(|rest| {
            if rest.transport.as_deref() == Some(name.as_str()) {
                rest.transport = None;
            }
        });
    }

    /// Sets the applied log mask set. `None` when the bridge applied no mask.
    pub fn set_masks_applied(&self, name: Option<&str>) {
        self.modify(|rest| rest.masks_applied = name.map(bounded_text));
    }

    /// Sets the reader of the flood counters. A later call replaces the reader. The reader runs
    /// for every sample, so it must be quick and must not block.
    pub fn set_flood_reader(&self, reader: impl Fn() -> DiagFlood + Send + Sync + 'static) {
        *self.flood.0.lock().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(reader));
    }

    /// Sets whether another tool holds the modem logs.
    pub fn set_log_source_busy(&self, busy: bool) {
        self.modify(|rest| rest.log_source_busy = busy);
    }

    /// Sets the qdb match.
    pub fn set_qdb(&self, state: QdbMatch) {
        self.modify(|rest| rest.qdb = state);
    }

    /// Sets the ring buffer fill (values above 100 read as 100) and its drop counter. The IPC
    /// session writes it when it builds a `Health` message, so it wakes nothing.
    pub fn set_ring(&self, fill_pct: u8, drops: u64) {
        self.modify_quiet(|rest| {
            rest.ring_fill_pct = Some(fill_pct.min(100));
            rest.ring_drops = rest.ring_drops.max(drops);
        });
    }

    /// Sets the IPC queue depth. Like [`HealthBoard::set_ring`], it wakes nothing.
    pub fn set_ipc_queue_depth(&self, depth: u32) {
        self.modify_quiet(|rest| rest.ipc_queue_depth = Some(depth));
    }

    /// Sets the SELinux domain of the bridge process.
    pub fn set_selinux_domain(&self, domain: &str) {
        self.modify(|rest| rest.selinux_domain = Some(bounded_text(domain)));
    }

    /// Sets the capability IDs. The board sorts them, drops duplicates and empty IDs, and keeps
    /// at most [`MAX_CAPABILITIES`]. It counts the IDs it drops because the list is full.
    pub fn set_capabilities<'a>(&self, ids: impl IntoIterator<Item = &'a str>) {
        let mut list: Vec<String> = ids
            .into_iter()
            .map(bounded_text)
            .filter(|id| !id.is_empty())
            .collect();
        list.sort();
        list.dedup();
        let dropped = list.len().saturating_sub(MAX_CAPABILITIES);
        list.truncate(MAX_CAPABILITIES);
        self.modify(|rest| {
            rest.capabilities = list;
            rest.capabilities_dropped = u32::try_from(dropped).unwrap_or(u32::MAX);
        });
    }

    /// Records a request that this phone or firmware does not support, so the bridge left it
    /// out. The text is cut to the text limit. Returns true when the entry is new, so the caller
    /// logs it once. A repeat, an empty text and an entry past [`MAX_UNSUPPORTED_REQUESTS`]
    /// change nothing and give false.
    pub fn add_unsupported_request(&self, what: &str) -> bool {
        let what = bounded_text(what);
        if what.is_empty() {
            return false;
        }
        let mut added = false;
        self.modify(|rest| {
            if rest.unsupported_requests.len() < MAX_UNSUPPORTED_REQUESTS
                && !rest.unsupported_requests.contains(&what)
            {
                rest.unsupported_requests.push(what);
                added = true;
            }
        });
        added
    }

    /// Takes back a request that [`Self::add_unsupported_request`] listed, because the request
    /// later worked or was found to be a bridge fault and not a refusal. Returns true when the
    /// entry was there, so the caller logs it once. An unknown or empty text changes nothing.
    pub fn remove_unsupported_request(&self, what: &str) -> bool {
        let what = bounded_text(what);
        if what.is_empty() {
            return false;
        }
        let mut removed = false;
        self.modify(|rest| {
            let before = rest.unsupported_requests.len();
            rest.unsupported_requests.retain(|entry| *entry != what);
            removed = rest.unsupported_requests.len() != before;
        });
        removed
    }

    /// Sets the modem state.
    pub fn set_modem(&self, state: ModemState) {
        self.modify(|rest| rest.modem = state);
    }

    /// Sets the boot module state. A version is cut to the text limit.
    pub fn set_module(&self, state: ModuleState) {
        let state = match state {
            ModuleState::Present { version } => ModuleState::Present {
                version: bounded_text(&version),
            },
            other => other,
        };
        self.modify(|rest| rest.module = state);
    }

    /// Stores the snapshot of `report` as the latest.
    pub fn publish(&self, report: &HealthReport) {
        *self.latest.lock().unwrap_or_else(PoisonError::into_inner) = Some(report.snapshot.clone());
    }

    /// The latest published snapshot. `None` before the first report.
    pub fn latest(&self) -> Option<HealthSnapshot> {
        self.latest
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }
}

impl HealthSource for HealthBoard {
    fn sample(&self) -> HealthSample {
        let mut sample = self.rest().clone();
        sample.frames_total = self.frames_total.load(Ordering::Relaxed);
        sample.last_frame_at_ms = self
            .last_frame_plus_one
            .load(Ordering::Relaxed)
            .checked_sub(1);
        // Clone the reader and call it after the lock is released.
        let reader = self
            .flood
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone();
        sample.diag_flood = reader.map(|read| read());
        sample
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_board_reports_unknown() {
        let sample = HealthBoard::new().sample();
        assert_eq!(sample, HealthSample::default());
        assert_eq!(sample.last_frame_at_ms, None);
    }

    #[test]
    fn the_flood_counters_are_read_when_a_sample_is_made() {
        let board = HealthBoard::new();
        assert_eq!(board.sample().diag_flood, None);
        let frames = Arc::new(AtomicU64::new(0));
        let seen = Arc::clone(&frames);
        board.set_flood_reader(move || DiagFlood {
            frames_total: seen.load(Ordering::Relaxed),
            ..DiagFlood::default()
        });
        assert_eq!(board.sample().diag_flood.map(|f| f.frames_total), Some(0));
        frames.store(77, Ordering::Relaxed);
        assert_eq!(board.sample().diag_flood.map(|f| f.frames_total), Some(77));
        // Reading the counters does not notify the reporter.
        let epoch = board.changes().epoch();
        let _ = board.sample();
        assert_eq!(board.changes().epoch(), epoch);
    }

    #[test]
    fn the_log_source_busy_flag_is_set_and_cleared() {
        let board = HealthBoard::new();
        board.set_log_source_busy(true);
        assert!(board.sample().log_source_busy);
        board.set_log_source_busy(false);
        assert!(!board.sample().log_source_busy);
    }

    #[test]
    fn frames_count_and_keep_the_newest_time() {
        let board = HealthBoard::new();
        board.record_frame(0);
        board.record_frame(500);
        board.record_frame(200);
        let sample = board.sample();
        assert_eq!(sample.frames_total, 3);
        assert_eq!(sample.last_frame_at_ms, Some(500));
    }

    #[test]
    fn frame_counter_saturates() {
        let counter = AtomicU64::new(u64::MAX);
        saturating_increment(&counter);
        assert_eq!(counter.load(Ordering::Relaxed), u64::MAX);
        let time = AtomicU64::new(0);
        store_max(&time, u64::MAX);
        assert_eq!(time.load(Ordering::Relaxed), u64::MAX);
    }

    #[test]
    fn capabilities_are_sorted_unique_and_bounded() {
        let board = HealthBoard::new();
        board.set_capabilities(["obs.f3", "bridge.running", "obs.f3", ""]);
        assert_eq!(
            board.sample().capabilities,
            vec!["bridge.running", "obs.f3"]
        );
        let many: Vec<String> = (0..100).map(|i| format!("cap.n{i:03}")).collect();
        board.set_capabilities(many.iter().map(String::as_str));
        let sample = board.sample();
        assert_eq!(sample.capabilities.len(), MAX_CAPABILITIES);
        assert_eq!(sample.capabilities_dropped, 36);
    }

    #[test]
    fn a_listed_unsupported_request_can_be_taken_back() {
        let board = HealthBoard::new();
        assert!(!board.remove_unsupported_request("nas_subscription_bind"));
        assert!(board.add_unsupported_request("nas_subscription_bind"));
        assert!(board.add_unsupported_request("other_request"));
        assert!(!board.remove_unsupported_request(""));
        assert!(board.remove_unsupported_request("nas_subscription_bind"));
        assert!(!board.remove_unsupported_request("nas_subscription_bind"));
        assert_eq!(
            board.sample().unsupported_requests,
            vec!["other_request".to_owned()]
        );
        // The request can be listed again after it was taken back.
        assert!(board.add_unsupported_request("nas_subscription_bind"));
    }

    #[test]
    fn an_unsupported_request_is_listed_once_and_the_list_is_bounded() {
        let board = HealthBoard::new();
        assert!(board.sample().unsupported_requests.is_empty());
        assert!(board.add_unsupported_request("nas_subscription_bind"));
        assert!(!board.add_unsupported_request("nas_subscription_bind"));
        assert!(!board.add_unsupported_request(""));
        assert!(board.add_unsupported_request("a\nb"));
        assert_eq!(
            board.sample().unsupported_requests,
            vec!["nas_subscription_bind", "a?b"]
        );
        for i in 0..40 {
            board.add_unsupported_request(&format!("request_{i}"));
        }
        assert_eq!(
            board.sample().unsupported_requests.len(),
            MAX_UNSUPPORTED_REQUESTS
        );
        assert!(!board.add_unsupported_request("one_more"));
    }

    #[test]
    fn ring_values_are_clamped_and_drops_never_go_back() {
        let board = HealthBoard::new();
        board.set_ring(250, 10);
        board.set_ring(40, 3);
        let sample = board.sample();
        assert_eq!(sample.ring_fill_pct, Some(40));
        assert_eq!(sample.ring_drops, 10);
    }

    #[test]
    fn clear_transport_clears_only_its_own_name() {
        let board = HealthBoard::new();
        board.set_transport(Some("mdlog"));
        board.clear_transport("diag");
        assert_eq!(board.sample().transport.as_deref(), Some("mdlog"));
        board.clear_transport("mdlog");
        assert_eq!(board.sample().transport, None);
        board.clear_transport("mdlog");
        assert_eq!(board.sample().transport, None);
    }

    #[test]
    fn text_values_are_bounded() {
        let board = HealthBoard::new();
        board.set_selinux_domain(&"x".repeat(500));
        board.set_module(ModuleState::Present {
            version: "v".repeat(500),
        });
        let sample = board.sample();
        assert_eq!(sample.selinux_domain.map(|d| d.len()), Some(64));
        assert!(matches!(sample.module, ModuleState::Present { version } if version.len() == 64));
    }

    #[test]
    fn the_latest_published_snapshot_is_kept() {
        use crate::aggregate::Aggregator;

        let board = HealthBoard::new();
        assert!(board.latest().is_none());
        board.set_masks_applied(Some("m"));
        let mut agg = Aggregator::new(0);
        let report = agg.report_now(20, &board);
        board.publish(&report);
        assert_eq!(board.latest().map(|s| s.at_ms), Some(20));
    }

    #[test]
    fn a_changed_value_notifies_and_the_same_value_does_not() {
        let board = HealthBoard::new();
        let start = board.changes().epoch();

        board.set_modem(ModemState::Running);
        let after_change = board.changes().epoch();
        board.set_modem(ModemState::Running);

        assert_ne!(start, after_change);
        assert_eq!(
            board.changes().epoch(),
            after_change,
            "no change, no notice"
        );
    }

    #[test]
    fn a_frame_is_not_a_change() {
        let board = HealthBoard::new();
        let start = board.changes().epoch();
        board.record_frame(1);
        board.record_frame(2);
        assert_eq!(board.changes().epoch(), start, "a frame only counts");
    }

    #[test]
    fn a_report_is_made_at_the_read_and_a_fresh_frame_is_not_silent() {
        let board = HealthBoard::new();
        board.set_modem(ModemState::Running);
        let now = now_ms();
        // The last frame came longer ago than the limit, on the health clock.
        board.record_frame(now.saturating_sub(crate::DIAG_SILENT_AFTER_MS.saturating_mul(2)));
        let first = board.report();
        let again = board.report();
        // The run began at the first report, so a stale frame does not make it silent yet.
        assert!(!first.snapshot.diag_silent);
        assert!(!again.snapshot.diag_silent);
        board.record_frame(now_ms());
        assert!(!board.report().snapshot.diag_silent);
        assert_eq!(board.latest().map(|s| s.diag_silent), Some(false));
    }

    #[test]
    fn a_change_calls_the_waker_and_a_frame_does_not() {
        let board = HealthBoard::new();
        let calls = Arc::new(AtomicU64::new(0));
        let seen = Arc::clone(&calls);
        board.set_waker(move || {
            seen.fetch_add(1, Ordering::Relaxed);
        });
        board.record_frame(1);
        assert_eq!(calls.load(Ordering::Relaxed), 0);
        board.set_modem(ModemState::Running);
        assert_eq!(calls.load(Ordering::Relaxed), 1);
        board.set_modem(ModemState::Running);
        assert_eq!(calls.load(Ordering::Relaxed), 1, "no change, no call");
    }

    #[test]
    fn global_board_is_shared() {
        global_board().set_level(InstallLevel::L2);
        assert_eq!(global_board().sample().level, InstallLevel::L2);
    }
}
