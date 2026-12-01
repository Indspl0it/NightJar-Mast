//! Restore of all changes from the mutation log.
//!
//! [`restore_all`] reverts every open entry (`pending` or `verified`) of
//! `journal/mutations.jsonl`, newest first. The bridge mutation log is the only input, so the
//! restore works with or without the app. The caller gives a [`Reverter`]: the bridge passes
//! the guarded writer, which puts the prior value back by kind (a modem file by UNLINK or its
//! prior bytes, the QMI network mode by its prior setting, the allowed network types by their
//! prior bitmask) and reads the target back.
//!
//! Rules:
//!
//! - Restoring the values that held before NightJar changed them is always allowed.
//! - An entry whose revert ran and read back the prior value is closed by the reverter with a
//!   `restored` line. An entry whose revert failed stays open with its reason in the report, so
//!   the next restore tries it again. A second restore after a full restore finds no open
//!   entry and changes nothing.
//! - A modem restart leaves no state to put back. Its open entry is closed without a device
//!   action.
//! - A damaged log line could be an open entry whose prior value is lost. The restore reverts
//!   every valid open entry first, and only when all of them are closed moves the damaged lines
//!   to the quarantine file of the log. Otherwise the log stays as it is and the run is not
//!   complete.
//!
//! [`report`] writes the result to `restore/restore-<unix ms>.json` and keeps the reports of
//! restores that ran without the app until the app has read them.

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::panic,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]

mod engine;
mod planned;
pub mod report;
pub mod stock;

pub use engine::{
    EXIT_ALL_REVERTED, EXIT_NOT_ALL_REVERTED, Item, ItemResult, Quarantine, RestoreRun, Reverter,
    restore_all,
};
pub use planned::restore_planned;
pub use stock::plan::{Current, World};
