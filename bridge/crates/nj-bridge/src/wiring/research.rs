//! The research-mode state that the app pushes with `KIND_RESEARCH_MODE`.
//!
//! The bridge keeps the state in memory only, never on disk. It reads research mode as off:
//!
//! * when no push came since the daemon started ([`RESEARCH`] starts empty), so a restart
//!   gives off;
//! * when the connection of the app ends or a new one starts (the IPC handler calls
//!   [`ResearchMode::reset`]);
//! * when the push is older than its `valid_ms`, which is cut to [`MAX_VALID_MS`], except for
//!   [`UNTIL_SESSION_END`]: that push holds until the connection ends, so the app pushes only on
//!   a change and never on a timer;
//! * when the push stamp is later than the boot clock of the bridge by more than
//!   [`MAX_FUTURE_SKEW_NS`] (the bridge reads the clock from `/proc/uptime`, with 10 ms
//!   steps, so a fresh stamp can be a few ms ahead);
//! * when the boot clock cannot be read;
//! * after a push that is not valid.
//!
//! The IPC handler also reads [`RESEARCH`]: the device probe runs only while research mode is
//! on, and the IPC server sends the research streams of the raw data ring only then.

use std::sync::{Mutex, MutexGuard, PoisonError};

use nj_proto::v1::ResearchModePayload;
use prost::Message;

use super::Registry;

/// The longest validity of one push. A larger `valid_ms` is cut to this one, so a stale "on"
/// ends within this time when the app stops pushing.
pub(crate) const MAX_VALID_MS: u32 = 60_000;

/// The `valid_ms` of a push that holds until the connection of the app ends or the next push.
/// The app sends it, so it pushes only after a connect and after a change. A dead app closes its
/// socket, and the IPC handler then resets the state to off.
pub(crate) const UNTIL_SESSION_END: u32 = u32::MAX;

/// How far a push stamp may be later than the bridge clock and still count. The bridge clock
/// has 10 ms steps.
pub(crate) const MAX_FUTURE_SKEW_NS: i64 = 20_000_000;

/// Largest payload of a push. The message has three small fields.
pub(crate) const MAX_PAYLOAD_BYTES: usize = 64;

const NANOS_PER_MILLI: i64 = 1_000_000;

/// The state of the daemon. The IPC handler writes it and reads it to gate the probe.
pub(crate) static RESEARCH: ResearchMode = ResearchMode::new(super::wiring_ipc::boottime_ns);

/// This file registers no component: the IPC handler uses [`RESEARCH`].
pub(crate) fn register(_registry: &mut Registry) {}

/// One accepted push.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Push {
    /// True when research mode is on.
    pub(crate) on: bool,
    /// Boot clock time of sending, in nanoseconds.
    pub(crate) sent_ns: i64,
    /// Validity after `sent_ns`, in nanoseconds, already cut to [`MAX_VALID_MS`].
    pub(crate) valid_ns: i64,
}

/// Why a push was refused. The state is off after a refused push.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum PushError {
    /// The payload is larger than [`MAX_PAYLOAD_BYTES`].
    TooLarge,
    /// The payload is not a `ResearchModePayload`.
    Invalid,
    /// The stamp is 0 or negative, so it cannot be a boot clock time.
    BadStamp,
}

impl PushError {
    /// The error code of the `CommandResult`.
    pub(crate) fn code(self) -> &'static str {
        match self {
            Self::TooLarge => "payload_too_large",
            Self::Invalid => "payload_invalid",
            Self::BadStamp => "stamp_invalid",
        }
    }
}

/// The research-mode state, in memory only.
#[derive(Debug)]
pub(crate) struct ResearchMode {
    last: Mutex<Option<Push>>,
    clock: fn() -> i64,
}

impl ResearchMode {
    /// An empty state (off) with the boot clock `clock` in nanoseconds. A clock value of 0 or
    /// less means the clock cannot be read.
    pub(crate) const fn new(clock: fn() -> i64) -> Self {
        Self {
            last: Mutex::new(None),
            clock,
        }
    }

    /// Takes one push. Returns whether research mode is on now. A refused push makes the state
    /// off.
    pub(crate) fn push(&self, payload: &[u8]) -> Result<bool, PushError> {
        let parsed = parse(payload);
        let mut last = self.lock();
        match parsed {
            Ok(push) => {
                *last = Some(push);
                drop(last);
                Ok(self.is_on())
            }
            Err(err) => {
                *last = None;
                Err(err)
            }
        }
    }

    /// Forgets the last push, so research mode reads off until the next push.
    pub(crate) fn reset(&self) {
        *self.lock() = None;
    }

    /// How long the last push stays valid from now, while research mode is on. `None` when
    /// research mode is off or when the push holds until the connection ends. The IPC session
    /// sets one deadline from it, because nothing else tells it that a push ran out.
    pub(crate) fn expires_in(&self) -> Option<std::time::Duration> {
        let last = (*self.lock())?;
        let now_ns = (self.clock)();
        if !is_on_at(Some(last), now_ns) || last.valid_ns == i64::MAX {
            return None;
        }
        let end = last.sent_ns.checked_add(last.valid_ns)?;
        let left = end.checked_sub(now_ns)?.max(0);
        Some(std::time::Duration::from_nanos(
            u64::try_from(left).unwrap_or(0),
        ))
    }

    /// True when research mode is on now.
    pub(crate) fn is_on(&self) -> bool {
        let last = *self.lock();
        is_on_at(last, (self.clock)())
    }

    /// The lock. A thread that panicked while it held the lock can only have left a whole
    /// `Option`, so the value stays usable.
    fn lock(&self) -> MutexGuard<'_, Option<Push>> {
        self.last.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

/// Reads one payload.
pub(crate) fn parse(payload: &[u8]) -> Result<Push, PushError> {
    if payload.len() > MAX_PAYLOAD_BYTES {
        return Err(PushError::TooLarge);
    }
    let message = ResearchModePayload::decode(payload).map_err(|_| PushError::Invalid)?;
    if message.sent_elapsed_ns <= 0 {
        return Err(PushError::BadStamp);
    }
    let valid_ns = if message.valid_ms == UNTIL_SESSION_END {
        i64::MAX
    } else {
        i64::from(message.valid_ms.min(MAX_VALID_MS)).saturating_mul(NANOS_PER_MILLI)
    };
    Ok(Push {
        on: message.on,
        sent_ns: message.sent_elapsed_ns,
        valid_ns,
    })
}

/// True when `push` says on and is still valid at the boot clock time `now_ns`.
pub(crate) fn is_on_at(push: Option<Push>, now_ns: i64) -> bool {
    let Some(push) = push else {
        return false;
    };
    if !push.on || now_ns <= 0 || push.valid_ns <= 0 {
        return false;
    }
    if push.sent_ns > now_ns {
        // A stamp from the future: only the clock steps of the bridge may explain it.
        return push
            .sent_ns
            .checked_sub(now_ns)
            .is_some_and(|ahead| ahead <= MAX_FUTURE_SKEW_NS);
    }
    now_ns
        .checked_sub(push.sent_ns)
        .is_some_and(|age| age < push.valid_ns)
}

/// The research-mode input of the guarded writer gate: the same state as the probe reads.
#[allow(
    dead_code,
    reason = "called by the guarded writer gate, which a research write checks first"
)]
pub(crate) fn research_mode_for_writer() -> bool {
    RESEARCH.is_on()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    thread_local! {
        static NOW: Cell<i64> = const { Cell::new(0) };
    }

    fn test_clock() -> i64 {
        NOW.with(Cell::get)
    }

    fn set_now(ns: i64) {
        NOW.with(|now| now.set(ns));
    }

    fn payload(on: bool, sent_elapsed_ns: i64, valid_ms: u32) -> Vec<u8> {
        ResearchModePayload {
            on,
            sent_elapsed_ns,
            valid_ms,
        }
        .encode_to_vec()
    }

    // Times as const items, so the tests hold no run-time arithmetic.
    const SECOND: i64 = 1_000_000_000;
    const T100: i64 = 100 * SECOND;
    const T101: i64 = 101 * SECOND;
    const T129: i64 = 129 * SECOND;
    const T130: i64 = 130 * SECOND;
    const T100_SKEW: i64 = T100 + MAX_FUTURE_SKEW_NS;
    const T100_END: i64 = T100 + MAX_VALID_MS as i64 * NANOS_PER_MILLI;
    const T_DAY: i64 = T100 + 86_400 * SECOND;
    const TOO_LARGE: usize = MAX_PAYLOAD_BYTES + 1;

    #[test]
    fn register_adds_nothing() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.transports().is_empty());
        assert!(registry.errors().is_empty());
    }

    #[test]
    fn the_state_starts_off() {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(!state.is_on());
    }

    #[test]
    fn a_push_turns_it_on_until_it_expires() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(state.push(&payload(true, T100, 30_000))?);
        set_now(T129);
        assert!(state.is_on());
        set_now(T130);
        assert!(!state.is_on(), "a push older than valid_ms reads off");
        Ok(())
    }

    #[test]
    fn the_time_left_counts_down_and_is_none_when_off_or_without_end() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert_eq!(state.expires_in(), None, "no push, so off");
        state.push(&payload(true, T100, 30_000))?;
        assert_eq!(state.expires_in(), Some(std::time::Duration::from_secs(30)));
        set_now(T101);
        assert_eq!(state.expires_in(), Some(std::time::Duration::from_secs(29)));
        set_now(T130);
        assert_eq!(state.expires_in(), None, "an ended push reads off");
        set_now(T100);
        state.push(&payload(true, T100, UNTIL_SESSION_END))?;
        assert_eq!(
            state.expires_in(),
            None,
            "a push to the session end has no deadline"
        );
        state.push(&payload(false, T100, 30_000))?;
        assert_eq!(state.expires_in(), None, "an off push has no deadline");
        Ok(())
    }

    #[test]
    fn an_off_push_turns_it_off() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(state.push(&payload(true, T100, 30_000))?);
        assert!(!state.push(&payload(false, T100, 30_000))?);
        assert!(!state.is_on());
        Ok(())
    }

    #[test]
    fn a_reset_turns_it_off() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(state.push(&payload(true, T100, 30_000))?);
        state.reset();
        assert!(!state.is_on());
        Ok(())
    }

    #[test]
    fn a_stamp_from_the_future_reads_off() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(!state.push(&payload(true, T101, 30_000))?);
        // Within the clock step of the bridge it still counts.
        assert!(state.push(&payload(true, T100_SKEW, 30_000))?);
        Ok(())
    }

    #[test]
    fn an_unreadable_clock_reads_off() -> Result<(), PushError> {
        set_now(0);
        let state = ResearchMode::new(test_clock);
        assert!(!state.push(&payload(true, T100, 30_000))?);
        Ok(())
    }

    #[test]
    fn a_long_validity_is_cut() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(state.push(&payload(true, T100, UNTIL_SESSION_END - 1))?);
        set_now(T100_END);
        assert!(!state.is_on());
        Ok(())
    }

    #[test]
    fn a_push_until_the_session_end_holds_until_a_reset() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(state.push(&payload(true, T100, UNTIL_SESSION_END))?);
        set_now(T_DAY);
        assert!(state.is_on(), "no timer ends it");
        state.reset();
        assert!(!state.is_on());
        Ok(())
    }

    #[test]
    fn zero_validity_reads_off() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(!state.push(&payload(true, T100, 0))?);
        Ok(())
    }

    #[test]
    fn a_refused_push_turns_it_off() -> Result<(), PushError> {
        set_now(T100);
        let state = ResearchMode::new(test_clock);
        assert!(state.push(&payload(true, T100, 30_000))?);
        assert_eq!(state.push(&[0xFF, 0xFF, 0xFF]), Err(PushError::Invalid));
        assert!(!state.is_on());
        assert!(state.push(&payload(true, T100, 30_000))?);
        assert_eq!(state.push(&[0_u8; TOO_LARGE]), Err(PushError::TooLarge));
        assert!(!state.is_on());
        assert_eq!(
            state.push(&payload(true, 0, 30_000)),
            Err(PushError::BadStamp)
        );
        assert_eq!(
            state.push(&payload(true, -5, 30_000)),
            Err(PushError::BadStamp)
        );
        assert!(!state.is_on());
        Ok(())
    }

    #[test]
    fn an_empty_payload_is_a_bad_stamp() {
        let state = ResearchMode::new(test_clock);
        assert_eq!(state.push(&[]), Err(PushError::BadStamp));
        assert_eq!(PushError::BadStamp.code(), "stamp_invalid");
    }

    #[test]
    fn extreme_times_never_overflow() {
        let push = Some(Push {
            on: true,
            sent_ns: 1,
            valid_ns: i64::MAX,
        });
        assert!(is_on_at(push, i64::MAX));
        let future = Some(Push {
            on: true,
            sent_ns: i64::MAX,
            valid_ns: SECOND,
        });
        assert!(!is_on_at(future, 1));
        assert!(!is_on_at(None, SECOND));
    }
}
