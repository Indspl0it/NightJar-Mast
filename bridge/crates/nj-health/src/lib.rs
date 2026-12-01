//! Health aggregation.
//!
//! The bridge reports its own state so that the app can show blind spots. Components write what
//! they know into a [`HealthBoard`]: the install level, the log transport, every received frame,
//! the applied log mask set, the DIAG flood counters, the qdb match, the ring buffer, the IPC queue, the
//! SELinux domain, the capability set, the modem state and the boot module. The
//! [`Aggregator`] reads the board and makes a [`HealthReport`] when something changed (a board
//! value, the app connecting, or the silence deadline passing). It has no report timer:
//!
//! * a [`HealthSnapshot`] with every value and the frame rate since the last report;
//! * `diag_silent`: the modem is running, but no DIAG frame came for 60 s;
//!
//! A value that no component reported stays unknown. Unknown never reads as healthy: an unknown
//! modem state or an unknown qdb match is reported as unknown, not as OK.
//!
//! The crate reads no file and opens no socket. Time comes from the caller as monotonic
//! milliseconds, so tests use a fake clock.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

mod aggregate;
mod board;
mod proto;
mod sample;

pub use aggregate::{Aggregator, DIAG_SILENT_AFTER_MS, FlagChange, HealthReport, HealthSnapshot};
pub use board::{HealthBoard, global_board, now_ms};
pub use proto::{pipeline_health, to_proto_health};
pub use sample::{
    DiagFlood, FloodSource, HealthSample, HealthSource, InstallLevel, MAX_CAPABILITIES,
    MAX_FLOOD_SOURCES, MAX_TEXT_LEN, MAX_UNSUPPORTED_REQUESTS, ModemState, ModuleState, QdbMatch,
    bounded_text,
};

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-health");
    }
}
