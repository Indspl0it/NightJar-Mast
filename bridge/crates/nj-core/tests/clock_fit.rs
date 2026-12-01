//! Clock fit tests: drift correction, window size, restart and edge values.

use nj_core::{ClockFit, FitUpdate, MAX_FIT_PAIRS, REORDER_WINDOW_NS};

/// One modem tick is one microsecond in these tests.
const NOMINAL_NS_PER_TICK: f64 = 1_000.0;
/// Boot time of the first pair: a phone that has run for about 1.4 hours.
const START_NS: f64 = 5.0e12;
/// Modem tick count at the first pair.
const START_TICKS: f64 = 7.0e9;
/// One hour in nanoseconds.
const HOUR_NS: f64 = 3.6e12;
/// The largest error that the fit may have, in nanoseconds (1 ms).
const MAX_ERROR_NS: f64 = 1.0e6;

/// The true boot time for a modem tick count when the modem clock runs fast by `ppm`.
fn true_ns(ticks: f64, ppm: f64) -> f64 {
    START_NS + (ticks - START_TICKS) * NOMINAL_NS_PER_TICK * (1.0 + ppm * 1.0e-6)
}

/// 2 to the power 53, the number of 53-bit values.
const TWO_POW_53: f64 = 9_007_199_254_740_992.0;

/// A small, fixed pseudo-random generator, so that the test is the same on every run.
struct Lcg(u64);

impl Lcg {
    /// A value from 0.0 to 1.0.
    fn next_unit(&mut self) -> f64 {
        self.0 = self
            .0
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1_442_695_040_888_963_407);
        self.0.wrapping_shr(11) as f64 / TWO_POW_53
    }
}

/// Feeds `count` pairs that cover one hour with the given drift and receive delay.
///
/// Returns the tick counts that were fed.
fn feed_hour(fit: &mut ClockFit, count: u32, ppm: f64, max_delay_ns: f64) -> Vec<f64> {
    let mut rng = Lcg(0x5eed);
    let step_ticks = HOUR_NS / NOMINAL_NS_PER_TICK / f64::from(count);
    let mut fed = Vec::new();
    for i in 0..count {
        let ticks = START_TICKS + f64::from(i) * step_ticks;
        // The bridge receives each frame a little after the modem stamps it.
        let received = true_ns(ticks, ppm) + rng.next_unit() * max_delay_ns;
        assert_eq!(
            fit.add_pair(ticks as u64, received as i64),
            FitUpdate::Added
        );
        fed.push(ticks);
    }
    fed
}

/// The absolute fit error in nanoseconds. Infinite when the fit gives no value.
fn error_ns(fit: &ClockFit, ticks: f64, ppm: f64) -> f64 {
    fit.to_boottime_ns(ticks as u64)
        .map_or(f64::INFINITY, |mapped| {
            (mapped as f64 - true_ns(ticks, ppm)).abs()
        })
}

#[test]
fn fit_error_is_at_most_1_ms_with_50_ppm_drift_over_1_hour() {
    let ppm = 50.0;
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    // 256 pairs over one hour, each received up to 500 microseconds late.
    let fed = feed_hour(&mut fit, 256, ppm, 500_000.0);
    assert_eq!(fit.len(), MAX_FIT_PAIRS);

    // The drift is 180 ms over the hour, so the nominal tick length alone is far off.
    let last = *fed.last().unwrap();
    let nominal = START_NS + (last - START_TICKS) * NOMINAL_NS_PER_TICK;
    let nominal_error = nominal - true_ns(last, ppm);
    assert!(
        nominal_error.abs() > 100.0e6,
        "nominal error {nominal_error} ns"
    );

    // At every fed point and halfway between points, the fit is within 1 ms.
    let mut worst = 0.0_f64;
    for pair in fed.windows(2) {
        let (a, b) = (pair[0], pair[1]);
        worst = worst.max(error_ns(&fit, a, ppm));
        worst = worst.max(error_ns(&fit, (a + b) / 2.0, ppm));
    }
    worst = worst.max(error_ns(&fit, last, ppm));
    assert!(worst <= MAX_ERROR_NS, "worst error {worst} ns");

    // The fitted tick length shows the 50 ppm drift.
    let fitted = fit.ns_per_tick().unwrap();
    let fitted_ppm = (fitted / NOMINAL_NS_PER_TICK - 1.0) * 1.0e6;
    assert!(
        (fitted_ppm - ppm).abs() < 1.0,
        "fitted drift {fitted_ppm} ppm"
    );
}

#[test]
fn fit_error_is_at_most_1_ms_with_50_ppm_slow_drift_over_1_hour() {
    let ppm = -50.0;
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    let fed = feed_hour(&mut fit, 256, ppm, 500_000.0);
    for &ticks in &fed {
        let error = error_ns(&fit, ticks, ppm);
        assert!(error <= MAX_ERROR_NS, "error {error} ns at {ticks}");
    }
}

#[test]
fn fit_extrapolates_10_seconds_ahead_within_1_ms() {
    let ppm = 50.0;
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    let fed = feed_hour(&mut fit, 256, ppm, 500_000.0);
    let ahead = fed.last().unwrap() + 10.0e9 / NOMINAL_NS_PER_TICK;
    let error = error_ns(&fit, ahead, ppm);
    assert!(error <= MAX_ERROR_NS, "error {error} ns");
}

#[test]
fn window_keeps_only_the_last_256_pairs() {
    let ppm = 50.0;
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    // 100 old pairs that are 40 ms off. They must leave the window.
    for i in 0..100_u32 {
        let ticks = START_TICKS + f64::from(i) * 1.0e3;
        let received = true_ns(ticks, ppm) + 40.0e6;
        fit.add_pair(ticks as u64, received as i64);
    }
    // 256 exact pairs after them.
    let mut last = 0.0;
    for i in 0..256_u32 {
        let ticks = START_TICKS + 1.0e6 + f64::from(i) * 1.0e6;
        fit.add_pair(ticks as u64, true_ns(ticks, ppm) as i64);
        last = ticks;
    }
    assert_eq!(fit.len(), MAX_FIT_PAIRS);
    let error = error_ns(&fit, last, ppm);
    assert!(
        error <= 1_000.0,
        "error {error} ns, old pairs still in the window"
    );
}

#[test]
fn modem_restart_resets_the_fit() {
    let ppm = 50.0;
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    feed_hour(&mut fit, 64, ppm, 0.0);
    assert_eq!(fit.len(), 64);

    // After a restart the modem counter starts again near zero.
    let restart_ns = 9_000_000_000_000_i64;
    assert_eq!(fit.add_pair(500, restart_ns), FitUpdate::RestartDetected);
    assert_eq!(fit.len(), 1);
    // With one pair the fit uses the nominal tick length.
    assert_eq!(fit.ns_per_tick(), Some(NOMINAL_NS_PER_TICK));
    assert_eq!(fit.to_boottime_ns(1_500), Some(9_000_001_000_000));
}

#[test]
fn reset_removes_all_pairs() {
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    feed_hour(&mut fit, 16, 0.0, 0.0);
    fit.reset();
    assert!(fit.is_empty());
    assert_eq!(fit.ns_per_tick(), None);
    assert_eq!(fit.to_boottime_ns(START_TICKS as u64), None);
}

#[test]
fn empty_fit_maps_nothing() {
    let fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    assert_eq!(fit.to_boottime_ns(0), None);
    assert_eq!(fit.to_boottime_ns(u64::MAX), None);
}

#[test]
fn equal_timestamps_use_the_nominal_tick_length() {
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    fit.add_pair(1_000, 2_000_000);
    fit.add_pair(1_000, 2_000_200);
    assert_eq!(fit.ns_per_tick(), Some(NOMINAL_NS_PER_TICK));
    // The line goes through the mean pair (1 000 ticks, 2 000 100 ns). 1 000 ticks later at the
    // nominal 1 000 ns per tick is 1 000 000 ns later.
    assert_eq!(fit.to_boottime_ns(2_000), Some(3_000_100));
}

#[test]
fn bad_nominal_tick_length_is_refused() {
    assert!(ClockFit::new(0.0).is_err());
    assert!(ClockFit::new(-1.0).is_err());
    assert!(ClockFit::new(f64::NAN).is_err());
    assert!(ClockFit::new(f64::INFINITY).is_err());
}

#[test]
fn extreme_values_never_panic() {
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    fit.add_pair(u64::MAX, i64::MAX);
    assert_eq!(fit.to_boottime_ns(u64::MAX), Some(i64::MAX));
    // Far in the past: the result is negative, so the fit gives no value.
    assert_eq!(fit.to_boottime_ns(0), None);

    // A negative receive time is refused before the tick check.
    assert_eq!(fit.add_pair(0, i64::MIN), FitUpdate::BadReceiveTime);
    assert_eq!(fit.len(), 1);
    // The same receive time with a far smaller tick count is a restart.
    assert_eq!(fit.add_pair(0, i64::MAX), FitUpdate::RestartDetected);
    assert_eq!(fit.to_boottime_ns(0), Some(i64::MAX));
    // Far in the future: the result does not fit in an i64, so the fit gives no value.
    assert_eq!(fit.to_boottime_ns(u64::MAX), None);

    fit.reset();
    fit.add_pair(0, 0);
    fit.add_pair(u64::MAX, i64::MAX);
    // Any input gives a value or None, never a panic.
    for ticks in [0, 1, u64::MAX.wrapping_shr(1), u64::MAX] {
        let _ = fit.to_boottime_ns(ticks);
    }
}

/// A fit with two exact pairs, one modem tick per microsecond.
fn two_pair_fit() -> Result<ClockFit, nj_core::BridgeError> {
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK)?;
    assert_eq!(fit.add_pair(1_000_000, 1_000_000_000), FitUpdate::Added);
    assert_eq!(fit.add_pair(2_000_000, 2_000_000_000), FitUpdate::Added);
    Ok(fit)
}

#[test]
fn small_backward_step_is_dropped_as_out_of_order() {
    let mut fit = two_pair_fit().unwrap();
    let before = fit.to_boottime_ns(3_000_000);
    // 0.5 s back: a reordered frame.
    assert_eq!(
        fit.add_pair(1_500_000, 2_050_000_000),
        FitUpdate::OutOfOrder
    );
    assert_eq!(fit.len(), 2);
    assert_eq!(fit.to_boottime_ns(3_000_000), before);
    assert_eq!(before, Some(3_000_000_000));
}

#[test]
fn backward_step_of_exactly_1_second_is_out_of_order() {
    // REORDER_WINDOW_NS is 1 s: 1,000,000 ticks of 1 microsecond.
    const { assert!(REORDER_WINDOW_NS > 0.0) };
    let mut fit = two_pair_fit().unwrap();
    assert_eq!(
        fit.add_pair(1_000_000, 2_100_000_000),
        FitUpdate::OutOfOrder
    );
    assert_eq!(fit.len(), 2);
}

#[test]
fn backward_step_over_1_second_is_a_modem_restart() {
    let mut fit = two_pair_fit().unwrap();
    // 1 s plus one tick back.
    assert_eq!(
        fit.add_pair(999_999, 2_100_000_000),
        FitUpdate::RestartDetected
    );
    assert_eq!(fit.len(), 1);
    assert_eq!(fit.to_boottime_ns(1_000_999), Some(2_101_000_000));
}

#[test]
fn explicit_reset_then_any_timestamp_is_added() {
    let mut fit = two_pair_fit().unwrap();
    fit.reset();
    // A small backward step after reset is a normal first pair, not out of order.
    assert_eq!(fit.add_pair(1_500_000, 2_200_000_000), FitUpdate::Added);
    assert_eq!(fit.len(), 1);
}

#[test]
fn ticks_before_the_oldest_pair_map_backwards_on_the_line() {
    let fit = two_pair_fit().unwrap();
    // Reordered records can carry ticks older than the window. They still map on the line.
    assert_eq!(fit.to_boottime_ns(500_000), Some(500_000_000));
    assert_eq!(fit.to_boottime_ns(1_000_000), Some(1_000_000_000));
}

#[test]
fn falling_receive_time_is_refused() {
    let mut fit = two_pair_fit().unwrap();
    let before = fit.to_boottime_ns(3_000_000);
    // Ticks go forward but the receive time goes back: bad input.
    assert_eq!(
        fit.add_pair(2_500_000, 1_999_999_999),
        FitUpdate::BadReceiveTime
    );
    // Ticks go back by more than 1 s and the receive time goes back too: still bad input,
    // not a restart, because boot time keeps running over a modem restart.
    assert_eq!(fit.add_pair(0, 1_000), FitUpdate::BadReceiveTime);
    assert_eq!(fit.len(), 2);
    assert_eq!(fit.to_boottime_ns(3_000_000), before);
}

#[test]
fn negative_receive_time_is_refused_on_an_empty_fit() {
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    assert_eq!(fit.add_pair(1_000, -1), FitUpdate::BadReceiveTime);
    assert!(fit.is_empty());
    // Zero is a valid boot time.
    assert_eq!(fit.add_pair(1_000, 0), FitUpdate::Added);
}

#[test]
fn equal_receive_times_are_valid() {
    let mut fit = two_pair_fit().unwrap();
    // One read can deliver several frames with the same receive time.
    assert_eq!(fit.add_pair(2_000_100, 2_000_000_000), FitUpdate::Added);
    assert_eq!(fit.len(), 3);
}

#[test]
fn reset_removes_the_receive_time_check() {
    let mut fit = two_pair_fit().unwrap();
    fit.reset();
    assert_eq!(fit.add_pair(5, 1_000), FitUpdate::Added);
}

#[test]
fn constant_receive_time_gives_the_nominal_tick_length() {
    // A zero slope is not a clock. The fit uses the nominal tick length instead.
    let mut fit = ClockFit::new(NOMINAL_NS_PER_TICK).unwrap();
    fit.add_pair(0, 1_000);
    fit.add_pair(1_000, 1_000);
    assert_eq!(fit.ns_per_tick(), Some(NOMINAL_NS_PER_TICK));
    assert_eq!(fit.to_boottime_ns(2_000), Some(1_501_000));
}

#[test]
fn duplicate_pairs_are_added_and_do_not_break_the_fit() {
    let mut fit = two_pair_fit().unwrap();
    assert_eq!(fit.add_pair(2_000_000, 2_000_000_000), FitUpdate::Added);
    assert_eq!(fit.len(), 3);
    let slope = fit.ns_per_tick().unwrap();
    assert!(
        (slope - NOMINAL_NS_PER_TICK).abs() < 1.0e-9,
        "slope {slope}"
    );
}
