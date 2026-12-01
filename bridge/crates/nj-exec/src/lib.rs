//! Runner for the fixed command list.
//!
//! The bridge runs no generic command. No IPC message carries a command
//! string or an argument vector. The bridge can start only the variants of
//! [`FixedCommand`]:
//!
//! - every variant builds its argument vector from typed fields that check
//!   their values when they are built
//! - every program has a fixed absolute path and starts without a shell
//! - a bounded run is killed after [`COMMAND_TIMEOUT`] ([`MODULE_COMMAND_TIMEOUT`]
//!   for module install and remove), and stdout and stderr
//!   are captured up to a byte cap
//!
//! [`Runner::run`] runs only read-only commands and stops the DIAG logger. It
//! refuses a command that changes device state with
//! [`ExecError::NeedsWriterGate`]. Such commands run only through
//! [`Runner::run_mutating`], which needs the one writer key
//! (`nj_qmi::catalog::WriterKey`). Only the guarded writer claims that key. It
//! records the prior state first.

#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

pub mod allowed_types;
pub mod argv;
pub mod capture;
pub mod command;
pub mod error;
pub mod fields;
#[cfg(unix)]
pub mod helper;
pub mod runner;
#[cfg(unix)]
pub mod system;

pub use allowed_types::parse_allowed_network_types;
pub use argv::{Argv, Program};
pub use capture::{CappedBuffer, CapturedOutput, OutputCaps};
pub use command::{
    COMMAND_TIMEOUT, DisableReason, Effect, FixedCommand, FixedCommandKind, IpFamily, IptablesOp,
    MODULE_COMMAND_TIMEOUT, MdlogAction, PackageAction, PackagePolicy, RootProvider, check_disable,
    check_disable_with, set_package_policy,
};
pub use error::{ExecError, FieldError};
pub use fields::{
    AppUid, ContentColumn, ContentUpdate, ContentUri, HOOK_KILL_SWITCH_PREFIX, MdlogFileSizeMb,
    NetworkTypeBitmask, NightjarPropKey, NightjarPropValue, NjChain, PackageName,
    RootBinderMessage, SepolicyRulesetId, SettingKey, SettingNamespace, SettingValue, SimSlot,
    StagedZip, hook_kill_switch_keys, mast_prop_keys,
};
pub use runner::{
    Clock, CommandOutput, ExecBackend, ExitState, ExitWait, HookReset, LoggerProcess, LoggerStop,
    Runner, RunningProcess, SystemClock,
};
#[cfg(unix)]
pub use system::{SystemBackend, SystemProcess};
