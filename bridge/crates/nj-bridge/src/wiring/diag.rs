//! Wiring of the log transport selection and the DIAG flood counters.
//!
//! The component adds one start step, `diag`, and no transport. It is used through
//! [`admit_mdlog`] and [`FloodTap`], which the `mdlog` wiring calls.
//!
//! * Selection: the profile field `transports.log_order` names the log transports, best first
//!   (see [`nj_diag::stream::select`]). An empty order means `mdlog`. `router_md` and
//!   `router_dci` are known but not built yet, so they are skipped with a log line. A profile
//!   with `transports.diag` = `none` gets no log transport.
//! * Mask: the DIAG router keeps the masks of the `diag_mdlog` session. The mask is the cfg file
//!   that the transport writes, and the bridge sends no mask command of its own (see
//!   [`super::wiring_mask`]). The set that the app chose replaces the set that the profile
//!   selects.
//! * Another tool: before each open, [`admit_mdlog`] looks for a `diag_mdlog` process that the
//!   bridge did not start. When it finds one, the open is refused with "logging is in use by
//!   another tool", Health reports `log_in_use_by_other_tool`, and the reader thread tries
//!   again when that tool ends (a process end event). The bridge never stops or signals that process.
//! * Boot: a daemon started at boot without a usable stored signed profile opens the log
//!   transport with the `minimal` set only ([`crate::boot::minimal_mask_only`]).
//! * Flood counters: [`FloodTap`] counts the frames and bytes of the open stream, with the
//!   source of each frame (SSID, Mtrace client id, log code). Health carries the counters. They
//!   only count: nothing changes the mask, ends the stream or runs on a timer. The old frames
//!   that the modem sends right after a stream opens count apart as the open burst. The bridge
//!   log names the top sources once, when the stream ends.

use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use log::{info, warn};
use nj_core::{BridgeError, Frame, Transport};
use nj_exec::{Clock, SystemClock};
use nj_diag::flood::{FloodCounters, FloodSnapshot, describe_sources};
use nj_diag::mask::{MaskSet, MaskSetName};
use nj_diag::stream::others::{OtherLogger, find_other_loggers};
use nj_diag::stream::{CompactResolver, LogTransportKind, Selection, select, source_of_with};
use nj_health::{
    DiagFlood, FloodSource, HealthBoard, MAX_FLOOD_SOURCES, global_board,
};
use nj_profile::{Origin, Profile};

use super::wiring_profile::PROFILE;
use super::{Registry, SinkContext};

/// The process directory that the other-logger scan reads.
const PROC_ROOT: &str = "/proc";

/// The refusal while another tool holds the modem logs.
pub(crate) const IN_USE_BY_OTHER_TOOL: &str = "logging is in use by another tool";

/// The refusal while `mdlog` is not the selected transport.
pub(crate) const NOT_SELECTED: &str = "mdlog is not the selected log transport";

/// Registers the start step.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_start("diag", start);
}

/// Selects the log transport from the active profile and gives Health the reader of the flood
/// counters.
fn start(_ctx: &SinkContext) -> Result<(), BridgeError> {
    let selection = apply_selection(&PROFILE.active().profile, true);
    match selection.chosen {
        Some(kind) => info!("log transport: {} selected", kind.name()),
        None => warn!("log transport: none can be used; the bridge gets no live log stream"),
    }
    DIAG.publish_to(&global_board());
    Ok(())
}

/// Selects the log transport for `profile`, sets the mdlog flag, and writes the skipped names to
/// the log when `log_skipped` is true.
fn apply_selection(profile: &Profile, log_skipped: bool) -> Selection {
    let t = &profile.transports;
    let selection = select(t.diag.as_deref(), &t.log_order);
    if log_skipped {
        for skipped in &selection.skipped {
            info!(
                "log transport {:?}: {}",
                skipped.name,
                skipped.reason.text()
            );
        }
        if selection.no_diag {
            info!("log transport: the profile says this phone has no DIAG");
        }
    }
    let mdlog = selection.chosen == Some(LogTransportKind::Mdlog);
    nj_mdlog::set_fallback_selected(mdlog);
    selection
}

/// Decides whether the mdlog transport may open now, and with which mask set.
///
/// # Errors
/// [`BridgeError::Unsupported`] when the active profile does not select `mdlog`, or when
/// another tool runs `diag_mdlog`. The reader thread tries again
/// when that tool ends: a process end event wakes it.
pub(crate) fn admit_mdlog() -> Result<MaskSetName, BridgeError> {
    let active = PROFILE.active();
    let wanted = admit(
        &active.profile,
        Path::new(PROC_ROOT),
        std::process::id(),
        &DIAG,
        &global_board(),
    )?;
    // At boot without a usable stored signed profile, the bridge logs with the minimal mask only.
    if crate::boot::minimal_mask_only(active.origin == Origin::Signed) {
        return Ok(MaskSetName::Minimal);
    }
    // The set that the app chose replaces the set that the profile selects.
    Ok(super::wiring_mask::wanted_set().unwrap_or(wanted))
}

fn admit(
    profile: &Profile,
    proc_root: &Path,
    own_pid: u32,
    control: &DiagControl,
    board: &HealthBoard,
) -> Result<MaskSetName, BridgeError> {
    let selection = apply_selection(profile, false);
    if selection.chosen != Some(LogTransportKind::Mdlog) {
        return Err(BridgeError::Unsupported { what: NOT_SELECTED });
    }
    let others = find_other_loggers(proc_root, own_pid);
    control.note_other_loggers(&others, board);
    if !others.is_empty() {
        wake_when_loggers_end(&others);
        return Err(BridgeError::Unsupported {
            what: IN_USE_BY_OTHER_TOOL,
        });
    }
    Ok(MaskSetName::Standard)
}

/// True while a thread waits for another logger to end. One waiter is enough.
static WAITING_FOR_OTHER_LOGGER: AtomicBool = AtomicBool::new(false);

/// How long the end wait may last. The wait ends at the process end event; this only bounds the
/// system call and is never a retry interval.
const OTHER_LOGGER_WAIT_LIMIT: Duration = Duration::from_secs(4_294_967_295);

/// Starts one thread that blocks until the other loggers end, then wakes the mdlog reader. A
/// kernel without a process end handle gives no wake: the reader then waits for the next device
/// event.
fn wake_when_loggers_end(others: &[OtherLogger]) {
    if WAITING_FOR_OTHER_LOGGER.swap(true, Ordering::AcqRel) {
        return;
    }
    let pids: Vec<u32> = others.iter().map(|other| other.pid).collect();
    let spawned = std::thread::Builder::new()
        .name("nj-mdlog-other-end".to_owned())
        .spawn(move || {
            // Notify only when the wait was real. `None` (no pidfd) would spin: refuse, spawn, return.
            let ended = SystemClock.wait_processes_end(&pids, OTHER_LOGGER_WAIT_LIMIT);
            WAITING_FOR_OTHER_LOGGER.store(false, Ordering::Release);
            if ended.is_some() {
                crate::uevents::notify_daemon_change();
            }
        });
    if spawned.is_err() {
        WAITING_FOR_OTHER_LOGGER.store(false, Ordering::Release);
    }
}

/// The mask set `name` of `profile`, with its Mtrace client table when it has one.
///
/// # Errors
/// [`BridgeError::Unsupported`] when the profile has no mask sets or the set cannot be used.
pub(crate) fn profile_mask(profile: &Profile, name: MaskSetName) -> Result<MaskSet, BridgeError> {
    let sets = profile
        .mask_sets
        .as_ref()
        .ok_or(BridgeError::Unsupported {
            what: "the profile has no mask sets",
        })?;
    let set = match name {
        MaskSetName::Minimal => &sets.minimal,
        MaskSetName::Standard => &sets.standard,
        MaskSetName::Research => &sets.research,
    };
    super::wiring_mask::diag_mask_set(name, set).map_err(|err| {
        warn!("the profile {name} mask set cannot be used: {err}");
        BridgeError::Unsupported {
            what: "the profile mask set cannot be used",
        }
    })
}

/// The mask set `name` of the active profile.
///
/// # Errors
/// See [`profile_mask`].
pub(crate) fn active_mask(name: MaskSetName) -> Result<MaskSet, BridgeError> {
    profile_mask(&PROFILE.active().profile, name)
}

// ---------------------------------------------------------------------------------------------
// Shared state.

/// The daemon state of the selection and the flood counters.
pub(crate) static DIAG: LazyLock<DiagControl> = LazyLock::new(DiagControl::new);

#[derive(Debug)]
struct ControlState {
    other_loggers: Vec<OtherLogger>,
}

/// The flood counters and the other-logger state, shared by every open of the stream.
#[derive(Debug)]
pub(crate) struct DiagControl {
    /// The flood counters are atomics: counting a frame takes no lock.
    counters: FloodCounters,
    state: Mutex<ControlState>,
}

/// Finds the SSID of a compact `0x99` frame in the installed message databases.
struct InstalledQdb;

impl CompactResolver for InstalledQdb {
    fn ssid_of(&self, hash: u32, selector: [u8; 2]) -> Option<u16> {
        super::wiring_f3::compact_ssid(selector, hash)
    }
}

impl DiagControl {
    pub(crate) fn new() -> Self {
        Self {
            counters: FloodCounters::new(),
            state: Mutex::new(ControlState {
                other_loggers: Vec::new(),
            }),
        }
    }

    fn lock(&self) -> MutexGuard<'_, ControlState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Gives `board` the reader of the flood counters. Every sample of the board then holds the
    /// counters of that moment. Nothing writes to the board for them.
    pub(crate) fn publish_to(&'static self, board: &HealthBoard) {
        board.set_flood_reader(move || self.flood());
    }

    /// The flood counters as Health values.
    pub(crate) fn flood(&self) -> DiagFlood {
        health_flood(&self.counters.snapshot())
    }

    /// Records the other-logger scan. Logs and sets Health only when the state changes.
    fn note_other_loggers(&self, found: &[OtherLogger], board: &HealthBoard) {
        let mut state = self.lock();
        let was_busy = !state.other_loggers.is_empty();
        let busy = !found.is_empty();
        if busy && !was_busy {
            let pids: Vec<String> = found.iter().map(|o| o.pid.to_string()).collect();
            warn!(
                "{IN_USE_BY_OTHER_TOOL} (diag_mdlog, process {}); the bridge leaves the modem \
                 logs to it and tries again later",
                pids.join(", ")
            );
        } else if was_busy && !busy {
            info!("the other DIAG logger ended; the bridge starts its own logger");
        }
        state.other_loggers = found.to_vec();
        board.set_log_source_busy(busy);
    }

    fn stream_opened(&self, board: &HealthBoard, set: MaskSetName, now_ms: u64) {
        self.counters.stream_opened(now_ms);
        board.set_masks_applied(Some(set.as_str()));
        // The counters start again, so the reporter takes a new sample.
        board.notify_changed();
    }

    fn observe(&self, now_ms: u64, frame: &[u8]) {
        let source = source_of_with(frame, Some(&InstalledQdb));
        self.counters.observe(now_ms, frame.len(), source);
    }

    /// Writes one log line for the stream that ends now, and asks the reporter to take a
    /// sample, so that Health holds the final counters of the stream.
    fn stream_closed(&self, board: &HealthBoard) {
        let snapshot = self.counters.snapshot();
        info!(
            "log stream ended: {} frames, {} KiB, at most {} frames/s and {} KiB/s after the \
             first seconds, {} frames in the open burst. Top sources: {}",
            snapshot.frames_total,
            snapshot.bytes_total / 1_024,
            snapshot.peak_frames_per_s,
            u64::from(snapshot.peak_bytes_per_s) / 1_024,
            snapshot.open_burst_frames,
            describe_sources(&snapshot.top_sources)
        );
        board.notify_changed();
    }
}

/// The Health form of a counter snapshot.
fn health_flood(snapshot: &FloodSnapshot) -> DiagFlood {
    DiagFlood {
        frames_total: snapshot.frames_total,
        bytes_total: snapshot.bytes_total,
        peak_frames_per_s: snapshot.peak_frames_per_s,
        peak_bytes_per_s: snapshot.peak_bytes_per_s,
        open_burst_frames: snapshot.open_burst_frames,
        streams_opened: snapshot.streams_opened,
        top_sources: snapshot
            .top_sources
            .iter()
            .take(MAX_FLOOD_SOURCES)
            .map(|s| FloodSource {
                source_id: s.source.wire_id(),
                frames: s.frames,
                bytes: s.bytes,
            })
            .collect(),
    }
}

// ---------------------------------------------------------------------------------------------
// The flood tap.

/// Monotonic milliseconds on the health clock, which the board and its reports also use.
fn monotonic_ms() -> u64 {
    nj_health::now_ms()
}

/// Wraps the log transport and feeds every frame to the flood counters.
///
/// The tap never changes a frame and never ends a read: it only counts. The time of a frame
/// comes from the clock of the tap, so the counters need no timer. Each frame also goes to the
/// health board ([`HealthBoard::record_frame`]), which gives the frame rate and the silence check.
pub(crate) struct FloodTap<T: Transport> {
    inner: T,
    control: &'static DiagControl,
    board: Arc<HealthBoard>,
    clock: fn() -> u64,
    /// The mask set that the transport applies, for Health.
    set: MaskSetName,
    open: bool,
}

impl<T: Transport> FloodTap<T> {
    /// Wraps `inner` with the daemon state, board and clock. `set` is the mask set that the
    /// transport was made with.
    pub(crate) fn daemon(inner: T, set: MaskSetName) -> Self {
        Self::new(inner, &DIAG, global_board(), monotonic_ms, set)
    }

    pub(crate) fn new(
        inner: T,
        control: &'static DiagControl,
        board: Arc<HealthBoard>,
        clock: fn() -> u64,
        set: MaskSetName,
    ) -> Self {
        Self {
            inner,
            control,
            board,
            clock,
            set,
            open: false,
        }
    }

    fn end_stream(&mut self) {
        if self.open {
            self.open = false;
            self.control.stream_closed(&self.board);
        }
    }
}

impl<T: Transport> Transport for FloodTap<T> {
    fn name(&self) -> &'static str {
        self.inner.name()
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        self.inner.open()?;
        self.open = true;
        self.control
            .stream_opened(&self.board, self.set, (self.clock)());
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        let result = self.inner.read(frame);
        match &result {
            Ok(()) if !frame.is_empty() => {
                let now = (self.clock)();
                self.board.record_frame(now);
                self.control.observe(now, frame.bytes());
            }
            Ok(()) => {}
            // The logger ended by itself: the stream is over, the reader closes next.
            Err(BridgeError::Closed { .. }) => self.end_stream(),
            Err(_) => {}
        }
        result
    }

    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        self.inner.write(frame)
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        self.end_stream();
        self.inner.close()
    }
}

impl<T: Transport> Drop for FloodTap<T> {
    fn drop(&mut self) {
        self.end_stream();
    }
}

#[cfg(test)]
mod tests {
    use std::collections::VecDeque;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use nj_diag::flood::OPEN_BURST_MS;
    use nj_health::HealthSource;

    use super::*;

    #[test]
    fn register_adds_the_diag_start_step_only() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.starts().iter().any(|step| step.name == "diag"));
        assert!(registry.transports().is_empty());
        assert!(registry.errors().is_empty());
    }

    fn proc_dir(name: &str, entries: &[(&str, &str)]) -> PathBuf {
        let root = std::env::temp_dir()
            .join("nj-bridge-diag")
            .join(format!("{name}-{}", std::process::id()));
        if root.exists() {
            let _ = std::fs::remove_dir_all(&root);
        }
        assert!(std::fs::create_dir_all(&root).is_ok());
        for (dir, stat) in entries {
            let path = root.join(dir);
            assert!(std::fs::create_dir_all(&path).is_ok());
            assert!(std::fs::write(path.join("stat"), stat).is_ok());
        }
        root
    }

    fn leaked_control() -> &'static DiagControl {
        Box::leak(Box::new(DiagControl::new()))
    }

    #[test]
    fn the_generic_profile_admits_mdlog_with_the_standard_set() {
        let _flag = super::super::MDLOG_FLAG_LOCK.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let control = leaked_control();
        let board = HealthBoard::new();
        let root = proc_dir("free", &[("1", "1 (init) S 0 1")]);
        let got = admit(&Profile::generic(), &root, 99, control, &board);
        assert!(matches!(got, Ok(MaskSetName::Standard)), "{got:?}");
        assert!(!board.sample().log_source_busy);
        let mut no_diag = Profile::generic();
        no_diag.transports.diag = Some("none".to_owned());
        assert!(admit(&no_diag, &root, 99, control, &board).is_err());
    }

    #[test]
    fn another_tools_logger_refuses_the_open_and_marks_health_busy() {
        let _flag = super::super::MDLOG_FLAG_LOCK.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let control = leaked_control();
        let board = HealthBoard::new();
        let busy = proc_dir(
            "busy",
            &[("1", "1 (init) S 0 1"), ("50", "50 (diag_mdlog) S 1 50")],
        );
        let got = admit(&Profile::generic(), &busy, 99, control, &board);
        assert!(
            matches!(got, Err(BridgeError::Unsupported { what }) if what == IN_USE_BY_OTHER_TOOL),
            "{got:?}"
        );
        assert!(board.sample().log_source_busy);
        // The other logger is never touched: its entry is still there.
        assert!(busy.join("50").join("stat").exists());
        // Our own child is not another tool.
        let own = proc_dir("own", &[("60", "60 (diag_mdlog) S 99 60")]);
        let got = admit(&Profile::generic(), &own, 99, control, &board);
        assert!(got.is_ok(), "{got:?}");
        assert!(!board.sample().log_source_busy);
    }

    #[test]
    fn a_profile_without_diag_or_with_only_unbuilt_transports_is_refused() {
        let _flag = super::super::MDLOG_FLAG_LOCK.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let control = leaked_control();
        let board = HealthBoard::new();
        let root = proc_dir("none", &[]);
        let mut profile = Profile::generic();
        profile.transports.diag = Some("none".to_owned());
        let got = admit(&profile, &root, 99, control, &board);
        assert!(matches!(got, Err(BridgeError::Unsupported { what }) if what == NOT_SELECTED));
        profile.transports.diag = Some("qrtr".to_owned());
        profile.transports.log_order = vec!["router_md".to_owned(), "router_dci".to_owned()];
        let got = admit(&profile, &root, 99, control, &board);
        assert!(matches!(got, Err(BridgeError::Unsupported { what }) if what == NOT_SELECTED));
        profile.transports.log_order = vec!["router_md".to_owned(), "mdlog".to_owned()];
        assert!(admit(&profile, &root, 99, control, &board).is_ok());
    }

    #[test]
    fn the_generic_profile_has_a_usable_mask_only_when_it_has_mask_sets() {
        for name in [MaskSetName::Minimal, MaskSetName::Standard] {
            let got = profile_mask(&Profile::generic(), name);
            assert!(matches!(got, Err(BridgeError::Unsupported { .. })), "{got:?}");
        }
    }

    /// A transport that gives queued frames, then empty reads.
    struct Script {
        frames: VecDeque<Vec<u8>>,
        opens: u32,
    }

    impl Transport for Script {
        fn name(&self) -> &'static str {
            "mdlog"
        }

        fn open(&mut self) -> Result<(), BridgeError> {
            self.opens = self.opens.saturating_add(1);
            Ok(())
        }

        fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
            frame.clear();
            if let Some(next) = self.frames.pop_front() {
                frame.extend(&next)?;
            }
            Ok(())
        }

        fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
            Ok(())
        }

        fn close(&mut self) -> Result<(), BridgeError> {
            Ok(())
        }
    }

    static NOW: AtomicU64 = AtomicU64::new(0);

    fn test_clock() -> u64 {
        NOW.load(Ordering::SeqCst)
    }

    /// An extended message of SSID 3007.
    fn ssid_frame() -> Vec<u8> {
        let mut msg = vec![0u8; 20];
        msg[0] = 0x79;
        msg[14] = 0xBF;
        msg[15] = 0x0B;
        msg
    }

    /// An Mtrace text frame of client 83, as the lab phone sends it.
    fn mtrace_frame() -> Vec<u8> {
        let mut msg = vec![0u8; 16];
        msg[0] = 0x9D;
        msg[1] = 0xE5;
        // Client 83 is 0x14C0 in bytes 2 and 3 (client << 6).
        msg[2..4].copy_from_slice(&0x14C0u16.to_le_bytes());
        msg[4] = 0x13;
        msg
    }

    /// The tests share the static clock, so they run one after the other.
    static CLOCK_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn the_tap_only_counts_a_flood_and_never_ends_the_stream_or_changes_the_set() {
        let _clock = CLOCK_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        let control = leaked_control();
        let board = Arc::new(HealthBoard::new());
        control.publish_to(&board);
        let script = Script {
            frames: VecDeque::new(),
            opens: 0,
        };
        let mut tap = FloodTap::new(
            script,
            control,
            Arc::clone(&board),
            test_clock,
            MaskSetName::Standard,
        );
        NOW.store(1_000, Ordering::SeqCst);
        assert!(tap.open().is_ok());
        assert_eq!(board.sample().masks_applied.as_deref(), Some("standard"));

        // 20 000 old buffered frames in the first second, then 60 000 frames in one second
        // far above the old limit of 5 000 frames per second, for 12 seconds.
        let mut frame = Frame::new();
        let mut sent = 0u64;
        for sec in 0..13u64 {
            let (count, source) = if sec == 0 {
                (20_000usize, ssid_frame())
            } else {
                (60_000usize, mtrace_frame())
            };
            NOW.store(1_000u64.saturating_add(sec.saturating_mul(1_000)), Ordering::SeqCst);
            tap.inner.frames = std::iter::repeat_n(source, count).collect();
            for _ in 0..count {
                assert!(tap.read(&mut frame).is_ok(), "the tap never ends a read");
                assert!(!frame.is_empty(), "every frame is delivered");
                sent = sent.saturating_add(1);
            }
        }
        // Every read worked and the set did not change.
        assert_eq!(board.sample().masks_applied.as_deref(), Some("standard"));
        assert_eq!(tap.inner.opens, 1, "no second open was asked for");

        let flood = board.sample().diag_flood.expect("counters in the sample");
        assert_eq!(flood.frames_total, sent);
        assert_eq!(flood.streams_opened, 1);
        // The frames of the first 10 seconds are the open burst: second 0 to second 9, that is
        // 20 000 + 9 x 60 000 frames.
        assert_eq!(OPEN_BURST_MS, 10_000);
        assert_eq!(flood.open_burst_frames, 560_000);
        // The peak counts only after the burst: 60 000 frames in one second.
        assert_eq!(flood.peak_frames_per_s, 60_000);
        // Client 83 is the top source, with its own wire id.
        let top = flood.top_sources.first().map(|s| s.source_id);
        assert_eq!(top, Some(0x2_0053));
    }

    #[test]
    fn a_second_stream_starts_the_counts_again_and_close_does_not_reset_the_stream_number() {
        let _clock = CLOCK_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        let control = leaked_control();
        let board = Arc::new(HealthBoard::new());
        control.publish_to(&board);
        let script = Script {
            frames: VecDeque::new(),
            opens: 0,
        };
        let mut tap = FloodTap::new(
            script,
            control,
            Arc::clone(&board),
            test_clock,
            MaskSetName::Minimal,
        );
        NOW.store(0, Ordering::SeqCst);
        assert!(tap.open().is_ok());
        assert_eq!(board.sample().masks_applied.as_deref(), Some("minimal"));
        tap.inner.frames = std::iter::repeat_n(ssid_frame(), 3).collect();
        let mut frame = Frame::new();
        for _ in 0..3 {
            assert!(tap.read(&mut frame).is_ok());
        }
        assert!(tap.close().is_ok());
        // The counters of the ended stream stay readable until the next open.
        assert_eq!(board.sample().diag_flood.map(|f| f.frames_total), Some(3));
        assert!(tap.open().is_ok());
        let flood = board.sample().diag_flood.expect("counters in the sample");
        assert_eq!(flood.frames_total, 0);
        assert_eq!(flood.streams_opened, 2);
    }

    #[test]
    fn the_end_of_a_stream_and_the_open_ask_the_reporter_for_a_new_sample() {
        let _clock = CLOCK_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
        let control = leaked_control();
        let board = Arc::new(HealthBoard::new());
        let script = Script {
            frames: VecDeque::new(),
            opens: 0,
        };
        let mut tap = FloodTap::new(
            script,
            control,
            Arc::clone(&board),
            test_clock,
            MaskSetName::Standard,
        );
        let before = board.changes().epoch();
        assert!(tap.open().is_ok());
        let opened = board.changes().epoch();
        assert!(opened > before);
        // A frame does not notify: the counters are read when a sample is made.
        tap.inner.frames = std::iter::repeat_n(ssid_frame(), 1).collect();
        let mut frame = Frame::new();
        assert!(tap.read(&mut frame).is_ok());
        assert_eq!(board.changes().epoch(), opened);
        assert!(tap.close().is_ok());
        assert!(board.changes().epoch() > opened);
    }
}
