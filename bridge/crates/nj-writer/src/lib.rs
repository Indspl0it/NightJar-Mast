//! Guarded writer and mutation log.
//!
//! Every modem, framework, firewall, overlay or property mutation passes one gate
//! ([`gate::check`]) before it runs. The gate checks the compiled-in ban table ([`bans`]),
//! the journal transaction, the signed profile's allow-list and the backup.
//! Every mutation that runs is recorded in the durable mutation log ([`log`]) before and after
//! it runs, so restore-all can undo it. A research write is the exception: it is not recorded, and
//! a research QMI message is sent by [`research_qmi`].
//!
//! Without a backup reader, no backup is present and every modem mutation is refused. The gate
//! never assumes a backup.

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::panic,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]

pub mod bans;
pub mod efs2;
pub mod firewall;
pub mod gate;
pub mod log;
pub mod overlay;
pub mod pdc;
pub mod qmi;
pub mod research_qmi;
pub mod syscmd;
pub mod system;
