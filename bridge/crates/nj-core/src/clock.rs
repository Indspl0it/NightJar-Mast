//! Maps modem timestamps to `CLOCK_BOOTTIME` nanoseconds.
//!
//! The bridge records pairs of (modem timestamp, `CLOCK_BOOTTIME` at receive). [`ClockFit`]
//! keeps the most recent [`MAX_FIT_PAIRS`] pairs and fits a line through them with least
//! squares. The line corrects the drift of the modem clock against the phone clock.
//!
//! The fit works on offsets from the oldest pair in the window, so that the sums stay small and
//! exact enough in `f64`. All conversions are checked: a value that the fit cannot map gives
//! `None`, never a panic.

use std::collections::VecDeque;

use crate::error::BridgeError;

/// The number of recent pairs that the fit keeps.
pub const MAX_FIT_PAIRS: usize = 256;

/// The largest offset, in nanoseconds, that the fit converts back to an integer.
const MAX_OFFSET_NS: f64 = 9.0e18;

/// The largest backward step of the modem timestamp, in nanoseconds of nominal ticks, that
/// counts as reordered frames. A larger backward step means that the modem restarted.
pub const REORDER_WINDOW_NS: f64 = 1.0e9;

/// What [`ClockFit::add_pair`] did with a pair.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FitUpdate {
    /// The pair was added to the window.
    Added,
    /// The modem timestamp went back by at most [`REORDER_WINDOW_NS`]. The frames arrived out
    /// of order. The fit dropped the pair and did not change.
    OutOfOrder,
    /// The modem timestamp went back by more than [`REORDER_WINDOW_NS`], which means that the
    /// modem restarted. The fit removed all old pairs and started again from this pair.
    RestartDetected,
    /// The receive time is negative, or earlier than the receive time of the newest pair.
    /// `CLOCK_BOOTTIME` never does either, so the pair is bad input. The fit dropped the pair
    /// and did not change.
    BadReceiveTime,
}

/// The fitted line, relative to a reference pair.
#[derive(Debug, Clone, Copy, PartialEq)]
struct Line {
    /// The modem timestamp of the oldest pair in the window.
    ref_ticks: u64,
    /// The boot time of the oldest pair in the window.
    ref_ns: i64,
    /// The mean tick offset from the reference.
    mean_dx: f64,
    /// The mean nanosecond offset from the reference.
    mean_dy: f64,
    /// Nanoseconds per modem tick.
    slope: f64,
}

/// A running least-squares fit from modem ticks to `CLOCK_BOOTTIME` nanoseconds.
#[derive(Debug, Clone)]
pub struct ClockFit {
    nominal_ns_per_tick: f64,
    pairs: VecDeque<(u64, i64)>,
    line: Option<Line>,
}

impl ClockFit {
    /// Makes an empty fit.
    ///
    /// `nominal_ns_per_tick` is the length of one modem tick in nanoseconds from the modem
    /// documentation. The fit uses it while it has fewer than two distinct pairs. It must be a
    /// finite number greater than zero.
    pub fn new(nominal_ns_per_tick: f64) -> Result<Self, BridgeError> {
        if !nominal_ns_per_tick.is_finite() || nominal_ns_per_tick <= 0.0 {
            return Err(BridgeError::Unsupported {
                what: "clock fit tick length that is not a positive finite number",
            });
        }
        Ok(Self {
            nominal_ns_per_tick,
            pairs: VecDeque::with_capacity(MAX_FIT_PAIRS),
            line: None,
        })
    }

    /// Adds one pair of (modem ticks, `CLOCK_BOOTTIME` ns at receive) and updates the fit.
    ///
    /// When the window is full, the oldest pair goes out. When `modem_ticks` is less than the
    /// ticks of the newest pair:
    /// - by at most [`REORDER_WINDOW_NS`] of nominal ticks, the frame arrived out of order. The
    ///   fit drops the pair and returns [`FitUpdate::OutOfOrder`].
    /// - by more, the modem restarted. The fit resets, starts from this pair and returns
    ///   [`FitUpdate::RestartDetected`].
    ///
    /// The receive time comes from `CLOCK_BOOTTIME`, which is never negative and never goes
    /// back, also over a modem restart. The fit checks this first. A negative receive time, or
    /// one earlier than the newest pair's, returns [`FitUpdate::BadReceiveTime`] and the fit
    /// drops the pair. An equal receive time is valid: one read can deliver several frames.
    /// Only [`ClockFit::reset`] removes the newest pair, and with it this check.
    pub fn add_pair(&mut self, modem_ticks: u64, boottime_ns: i64) -> FitUpdate {
        let receive_went_back = self
            .pairs
            .back()
            .is_some_and(|&(_, last_ns)| boottime_ns < last_ns);
        if boottime_ns < 0 || receive_went_back {
            return FitUpdate::BadReceiveTime;
        }
        let back_ticks = match self.pairs.back() {
            Some(&(last_ticks, _)) if modem_ticks < last_ticks => {
                // No underflow: modem_ticks is less than last_ticks.
                Some(last_ticks.wrapping_sub(modem_ticks))
            }
            _ => None,
        };
        let update = match back_ticks {
            None => FitUpdate::Added,
            Some(ticks) if ticks as f64 * self.nominal_ns_per_tick <= REORDER_WINDOW_NS => {
                return FitUpdate::OutOfOrder;
            }
            Some(_) => {
                self.pairs.clear();
                FitUpdate::RestartDetected
            }
        };
        while self.pairs.len() >= MAX_FIT_PAIRS {
            self.pairs.pop_front();
        }
        self.pairs.push_back((modem_ticks, boottime_ns));
        self.line = self.fit();
        update
    }

    /// Removes all pairs. The bridge calls it when the remoteproc watcher reports a modem
    /// restart.
    pub fn reset(&mut self) {
        self.pairs.clear();
        self.line = None;
    }

    /// The number of pairs in the window.
    pub fn len(&self) -> usize {
        self.pairs.len()
    }

    /// True when the fit has no pairs.
    pub fn is_empty(&self) -> bool {
        self.pairs.is_empty()
    }

    /// The fitted length of one modem tick in nanoseconds, or `None` when the fit has no pairs.
    pub fn ns_per_tick(&self) -> Option<f64> {
        self.line.map(|line| line.slope)
    }

    /// Maps a modem timestamp to `CLOCK_BOOTTIME` nanoseconds.
    ///
    /// Returns `None` when the fit has no pairs, or when the result is negative or does not fit
    /// in an `i64`.
    pub fn to_boottime_ns(&self, modem_ticks: u64) -> Option<i64> {
        let line = self.line?;
        let dx = signed_offset(modem_ticks, line.ref_ticks);
        let offset = line.mean_dy + line.slope * (dx - line.mean_dx);
        let offset = offset.round();
        if !offset.is_finite() || offset.abs() > MAX_OFFSET_NS {
            return None;
        }
        // The range check above keeps the value inside i64, so this cast is exact.
        let offset = offset as i64;
        let ns = line.ref_ns.checked_add(offset)?;
        (ns >= 0).then_some(ns)
    }

    /// Fits a line through the pairs in the window.
    fn fit(&self) -> Option<Line> {
        let &(ref_ticks, ref_ns) = self.pairs.front()?;
        let count = self.pairs.len() as f64;

        let mut sum_dx = 0.0_f64;
        let mut sum_dy = 0.0_f64;
        for &(ticks, ns) in &self.pairs {
            sum_dx += signed_offset(ticks, ref_ticks);
            sum_dy += signed_offset_ns(ns, ref_ns);
        }
        let mean_dx = sum_dx / count;
        let mean_dy = sum_dy / count;

        let mut sxx = 0.0_f64;
        let mut sxy = 0.0_f64;
        for &(ticks, ns) in &self.pairs {
            let cx = signed_offset(ticks, ref_ticks) - mean_dx;
            let cy = signed_offset_ns(ns, ref_ns) - mean_dy;
            sxx += cx * cx;
            sxy += cx * cy;
        }

        let fitted = if sxx > 0.0 { sxy / sxx } else { f64::NAN };
        // A slope that is not positive is not a clock. Use the nominal tick length then.
        let slope = if fitted.is_finite() && fitted > 0.0 {
            fitted
        } else {
            self.nominal_ns_per_tick
        };

        Some(Line {
            ref_ticks,
            ref_ns,
            mean_dx,
            mean_dy,
            slope,
        })
    }
}

/// `value - reference` for modem ticks, as `f64`. Exact in `i128`, so it never overflows.
fn signed_offset(value: u64, reference: u64) -> f64 {
    i128::from(value).wrapping_sub(i128::from(reference)) as f64
}

/// `value - reference` for nanoseconds, as `f64`. Exact in `i128`, so it never overflows.
fn signed_offset_ns(value: i64, reference: i64) -> f64 {
    i128::from(value).wrapping_sub(i128::from(reference)) as f64
}
