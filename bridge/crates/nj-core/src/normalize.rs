//! The trait that turns internal records into normalized events.

use crate::clock::ClockFit;
use crate::error::BridgeError;
use crate::record::{Record, RecordTime};

/// What a normalizer needs from the bridge runtime.
#[derive(Debug, Clone, Copy)]
pub struct NormalizeContext<'a> {
    /// The current fit from modem time to `CLOCK_BOOTTIME`.
    pub clock: &'a ClockFit,
}

impl<'a> NormalizeContext<'a> {
    /// Makes a context.
    pub fn new(clock: &'a ClockFit) -> Self {
        Self { clock }
    }

    /// The `CLOCK_BOOTTIME` time in nanoseconds for a record.
    ///
    /// Uses the clock fit when the record has a modem timestamp and the fit can map it.
    /// Otherwise uses the receive time.
    pub fn elapsed_ns(&self, time: &RecordTime) -> i64 {
        time.modem_ts
            .and_then(|ts| self.clock.to_boottime_ns(ts))
            .unwrap_or(time.received_ns)
    }
}

/// Turns internal records into normalized events of type `E`.
///
/// Each decoder crate implements this trait for its own records. In the bridge, `E` is the
/// `NormalizedEvent` message of the IPC contract. A normalizer ignores record kinds that it
/// does not handle: it appends nothing and returns `Ok(0)`.
pub trait Normalize<E>: Send {
    /// Appends the events for `record` to `out`. Returns the number of events appended.
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<E>,
    ) -> Result<usize, BridgeError>;
}
