//! The health report and the DIAG silence check.
//!
//! A report is made when something changed (the caller decides: a board value changed, the app
//! connected, the app reads the health). There is no report timer and no silence timer: silence is judged from the last frame time at the moment of each report.

use crate::sample::{HealthSample, HealthSource, ModemState};

/// Time without a DIAG frame, while the modem runs, after which the stream counts as silent.
pub const DIAG_SILENT_AFTER_MS: u64 = 60_000;

/// A change of a health flag since the last report.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FlagChange {
    /// No DIAG frame came for 60 s while the modem runs.
    DiagSilentSet,
    /// Frames come again, or the modem no longer runs.
    DiagSilentCleared,
}

/// All health values at one report.
#[derive(Debug, Clone, PartialEq)]
pub struct HealthSnapshot {
    /// When the report was made.
    pub at_ms: u64,
    /// Time since the aggregator started.
    pub uptime_ms: u64,
    /// The reported values.
    pub sample: HealthSample,
    /// DIAG frames per second since the last report. `None` for the first report and when the
    /// frame counter went back (a new board).
    pub frames_per_s: Option<f64>,
    /// Time since the last DIAG frame. `None` when no frame came yet.
    pub last_frame_age_ms: Option<u64>,
    /// The modem runs, but no DIAG frame came for 60 s.
    pub diag_silent: bool,
}

/// One report.
#[derive(Debug, Clone, PartialEq)]
pub struct HealthReport {
    /// The values.
    pub snapshot: HealthSnapshot,
    /// The flags that changed since the last report.
    pub changes: Vec<FlagChange>,
}

/// Makes reports from a [`HealthSource`].
///
/// Call [`Aggregator::report_now`] when something changed and when the health is read. Time must
/// come from a monotonic clock. A time that goes back is treated as no
/// time passed.
#[derive(Debug, Clone)]
pub struct Aggregator {
    started_ms: u64,
    last_report_ms: Option<u64>,
    /// Frame counter and time of the last report, for the frame rate.
    last_frames: Option<(u64, u64)>,
    /// Since when the modem runs without a break, as far as the reports saw.
    running_since_ms: Option<u64>,
    diag_silent: bool,
}

impl Aggregator {
    /// Makes an aggregator that started at `now_ms`.
    pub fn new(now_ms: u64) -> Self {
        Self {
            started_ms: now_ms,
            last_report_ms: None,
            last_frames: None,
            running_since_ms: None,
            diag_silent: false,
        }
    }

    /// True when the last report set `diag_silent`.
    pub fn diag_silent(&self) -> bool {
        self.diag_silent
    }

    /// Makes a report at `now_ms` from the values of `source`.
    pub fn report_now(&mut self, now_ms: u64, source: &dyn HealthSource) -> HealthReport {
        self.report(now_ms, source.sample())
    }

    fn report(&mut self, now_ms: u64, sample: HealthSample) -> HealthReport {
        let mut changes = Vec::new();

        let frames_per_s = self.frame_rate(now_ms, sample.frames_total);
        let last_frame_age_ms = sample.last_frame_at_ms.map(|at| now_ms.saturating_sub(at));

        // Silence: only while the modem runs. The 60 s count from the later of the last frame
        // and the start of the current running period, so a modem that just started is not
        // silent yet.
        self.running_since_ms = match sample.modem {
            ModemState::Running => Some(self.running_since_ms.unwrap_or(now_ms)),
            _ => None,
        };
        let silent = match self.running_since_ms {
            Some(since) => {
                let base = sample.last_frame_at_ms.map_or(since, |at| at.max(since));
                now_ms.saturating_sub(base) >= DIAG_SILENT_AFTER_MS
            }
            None => false,
        };
        if silent != self.diag_silent {
            changes.push(if silent {
                FlagChange::DiagSilentSet
            } else {
                FlagChange::DiagSilentCleared
            });
            self.diag_silent = silent;
        }

        self.last_report_ms = Some(now_ms);
        HealthReport {
            snapshot: HealthSnapshot {
                at_ms: now_ms,
                uptime_ms: now_ms.saturating_sub(self.started_ms),
                sample,
                frames_per_s,
                last_frame_age_ms,
                diag_silent: self.diag_silent,
            },
            changes,
        }
    }

    fn frame_rate(&mut self, now_ms: u64, frames: u64) -> Option<f64> {
        let previous = self.last_frames.replace((frames, now_ms));
        let (old_frames, old_ms) = previous?;
        let delta_frames = frames.checked_sub(old_frames)?;
        let delta_ms = now_ms.checked_sub(old_ms).filter(|ms| *ms > 0)?;
        // Both values fit an f64 well enough for a rate shown to a person.
        #[allow(clippy::cast_precision_loss, reason = "a rate for display")]
        let rate = delta_frames as f64 * 1_000.0 / delta_ms as f64;
        Some(rate)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::board::HealthBoard;
    use crate::sample::{InstallLevel, ModuleState, QdbMatch};

    #[test]
    fn a_report_comes_at_each_call_and_a_clock_that_goes_back_does_not_panic() {
        let board = HealthBoard::new();
        let mut agg = Aggregator::new(1_000);
        assert_eq!(agg.report_now(1_000, &board).snapshot.at_ms, 1_000);
        assert_eq!(agg.report_now(1_001, &board).snapshot.at_ms, 1_001);
        assert_eq!(agg.report_now(10, &board).snapshot.uptime_ms, 0);
    }

    #[test]
    fn frame_rate_and_age() {
        let board = HealthBoard::new();
        let mut agg = Aggregator::new(0);
        board.record_frame(0);
        let first = Some(agg.report_now(0, &board).snapshot);
        assert_eq!(first.as_ref().and_then(|s| s.frames_per_s), None);
        for t in 1..=100u64 {
            board.record_frame(t.saturating_mul(40));
        }
        let second = Some(agg.report_now(5_000, &board).snapshot);
        assert_eq!(second.as_ref().and_then(|s| s.frames_per_s), Some(20.0));
        assert_eq!(
            second.as_ref().and_then(|s| s.last_frame_age_ms),
            Some(1_000)
        );
        assert_eq!(second.map(|s| s.uptime_ms), Some(5_000));
    }

    #[test]
    fn snapshot_carries_every_reported_value() {
        let board = HealthBoard::new();
        board.set_level(InstallLevel::L2);
        board.set_transport(Some("mdlog"));
        board.set_masks_applied(Some("nightjar_default"));
        board.set_qdb(QdbMatch::Matched);
        board.set_ring(12, 3);
        board.set_ipc_queue_depth(7);
        board.set_selinux_domain("magisk");
        board.set_capabilities(["bridge.running"]);
        board.set_modem(ModemState::Running);
        board.set_module(ModuleState::Present {
            version: "1.0".to_owned(),
        });
        let mut agg = Aggregator::new(0);
        let snap = Some(agg.report_now(0, &board).snapshot.sample);
        let Some(s) = snap else {
            panic!("no report");
        };
        assert_eq!(s.level, InstallLevel::L2);
        assert_eq!(s.transport.as_deref(), Some("mdlog"));
        assert_eq!(s.masks_applied.as_deref(), Some("nightjar_default"));
        assert_eq!(s.qdb, QdbMatch::Matched);
        assert_eq!(s.ring_fill_pct, Some(12));
        assert_eq!(s.ring_drops, 3);
        assert_eq!(s.ipc_queue_depth, Some(7));
        assert_eq!(s.selinux_domain.as_deref(), Some("magisk"));
        assert_eq!(s.capabilities, vec!["bridge.running"]);
        assert_eq!(s.modem, ModemState::Running);
        assert!(matches!(s.module, ModuleState::Present { .. }));
    }
}
