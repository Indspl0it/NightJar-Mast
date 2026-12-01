//! The health report with fake sources: the fields, DIAG silence and the flag changes.
//!
//! The aggregator has no timer. Each test calls `report_now` at the moments that a change or a
//! read of the health would call it. Silence is judged at that moment, from the last frame time.

use std::cell::RefCell;

use nj_health::{
    Aggregator, DIAG_SILENT_AFTER_MS, FlagChange, HealthBoard, HealthSample, HealthSource,
    InstallLevel, ModemState,
};

/// A source whose values the test sets directly.
#[derive(Default)]
struct FakeSource(RefCell<HealthSample>);

impl FakeSource {
    fn set(&self, change: impl FnOnce(&mut HealthSample)) {
        change(&mut self.0.borrow_mut());
    }
}

impl HealthSource for FakeSource {
    fn sample(&self) -> HealthSample {
        self.0.borrow().clone()
    }
}

#[test]
fn a_report_has_every_field() {
    let board = HealthBoard::new();
    board.set_level(InstallLevel::L1);
    board.set_modem(ModemState::Running);
    let mut agg = Aggregator::new(0);

    let report = agg.report_now(7_000, &board);

    assert_eq!(report.snapshot.at_ms, 7_000);
    assert_eq!(report.snapshot.uptime_ms, 7_000);
    assert_eq!(report.snapshot.sample.level, InstallLevel::L1);
    assert_eq!(report.snapshot.sample.modem, ModemState::Running);
}

#[test]
fn silence_counts_from_the_later_of_the_last_frame_and_the_start_of_the_run_when_read() {
    let source = FakeSource::default();
    source.set(|s| {
        s.modem = ModemState::Running;
        s.last_frame_at_ms = Some(10_000);
        s.frames_total = 1;
    });
    let mut agg = Aggregator::new(0);

    // The run began at the first report (12 s), after the last frame (10 s).
    let first = agg.report_now(12_000, &source);
    assert!(!first.snapshot.diag_silent);
    let before = agg.report_now(12_000 + DIAG_SILENT_AFTER_MS - 1, &source);
    assert!(!before.snapshot.diag_silent);
    let at = agg.report_now(12_000 + DIAG_SILENT_AFTER_MS, &source);
    assert!(
        at.snapshot.diag_silent,
        "silent at the first read after the limit"
    );

    // A later frame moves the start of the count.
    source.set(|s| s.last_frame_at_ms = Some(80_000));
    let frame = agg.report_now(81_000, &source);
    assert!(!frame.snapshot.diag_silent);
}

#[test]
fn sixty_seconds_without_a_frame_while_running_sets_diag_silent_and_a_frame_clears_it() {
    let source = FakeSource::default();
    source.set(|s| {
        s.modem = ModemState::Running;
        s.last_frame_at_ms = Some(0);
        s.frames_total = 1;
    });
    let mut agg = Aggregator::new(0);
    agg.report_now(0, &source);
    let early = agg.report_now(55_000, &source);
    assert!(!early.snapshot.diag_silent);

    let at_limit = agg.report_now(DIAG_SILENT_AFTER_MS, &source);

    assert!(at_limit.snapshot.diag_silent);
    assert_eq!(at_limit.changes, vec![FlagChange::DiagSilentSet]);

    // A new frame clears it at the next report, which the board calls for at once.
    source.set(|s| {
        s.last_frame_at_ms = Some(64_000);
        s.frames_total = 2;
    });
    let next = agg.report_now(65_000, &source);
    assert!(!next.snapshot.diag_silent);
    assert_eq!(next.changes, vec![FlagChange::DiagSilentCleared]);
}

#[test]
fn no_frame_ever_counts_from_the_start_of_the_running_period() {
    let source = FakeSource::default();
    source.set(|s| s.modem = ModemState::Offline);
    let mut agg = Aggregator::new(0);
    // Offline for 100 s: never silent, the modem does not run.
    let offline = agg.report_now(100_000, &source);
    assert!(!offline.snapshot.diag_silent);

    source.set(|s| s.modem = ModemState::Running);
    let start = agg.report_now(105_000, &source);
    assert!(!start.snapshot.diag_silent);
    let early = agg.report_now(160_000, &source);
    assert!(!early.snapshot.diag_silent);
    let late = agg.report_now(165_000, &source);
    assert!(late.snapshot.diag_silent);
}

#[test]
fn an_old_frame_from_before_a_modem_restart_does_not_make_the_new_run_silent() {
    let source = FakeSource::default();
    source.set(|s| {
        s.modem = ModemState::Running;
        s.last_frame_at_ms = Some(0);
    });
    let mut agg = Aggregator::new(0);
    agg.report_now(50_000, &source);
    source.set(|s| s.modem = ModemState::Restarting);
    let restarting = agg.report_now(100_000, &source);
    assert!(!restarting.snapshot.diag_silent);
    source.set(|s| s.modem = ModemState::Running);

    let after = agg.report_now(105_000, &source);

    assert!(!after.snapshot.diag_silent);
}

#[test]
fn unknown_modem_state_never_sets_diag_silent() {
    let source = FakeSource::default();
    let mut agg = Aggregator::new(0);

    let report = agg.report_now(300_000, &source);

    assert!(!report.snapshot.diag_silent);
    assert_eq!(report.snapshot.sample.modem, ModemState::Unknown);
}
