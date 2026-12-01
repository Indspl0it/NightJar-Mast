//! Read-only porting probe: dumps the modem surface of a new phone into a draft device profile.
//!
//! The probe reads; it never writes to the modem, to NV items or to EFS. Its dependency graph
//! holds no writer crate (`bridge/ci/probe-deps-check.sh` checks that in CI). It sends no mask
//! command over QRTR: the DIAG router owns the log masks. The OTA sample runs one `diag_mdlog`
//! session through `nj-mdlog` (the fixed logger command only) and ends it with `diag_mdlog -k`.
//!
//! * [`fs`]: file reads below a root folder, bounded.
//! * [`parse`]: build properties, VINTF manifests and the OTA frame classes.
//! * [`modem`]: the [`modem::Modem`] trait and the bounded EFS tree walk.
//! * [`collect`]: runs every probe step and builds the [`report::Report`].
//! * [`report`]: the JSON report: the draft profile, the evidence and the list of unprobed
//!   profile fields.
//! * `qualcomm` (Linux and Android): the real modem over QRTR and the DIAG command port.
//! * `ota_sample` (Linux and Android): the logger session that counts encrypted and plain frames.
//! * [`bridge_check`]: refuses the OTA sample while the bridge runs.
//! * [`stop`]: the stop flag that SIGINT, SIGTERM and SIGHUP set.

#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

pub mod bridge_check;
pub mod collect;
pub mod fs;
pub mod modem;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod ota_sample;
pub mod parse;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod qualcomm;
pub mod report;
pub mod stop;

pub use collect::{ProbeOptions, collect, collect_with_stop};
pub use fs::{Fs, RootFs};
pub use modem::{EfsWalk, Modem, NoModem, walk_efs};
pub use report::Report;
