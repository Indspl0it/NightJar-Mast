//! Errors of the fixed command runner.
//!
//! Error text never repeats a rejected input string. A rejected value can come
//! from the IPC socket, and log lines must not carry caller text.

use std::io;

use crate::command::{DisableReason, FixedCommandKind};

/// A typed argument field rejected its value.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum FieldError {
    /// The SIM slot index is above the highest slot the runner accepts.
    #[error("SIM slot {0} is out of range")]
    SimSlotOutOfRange(u32),
    /// A bitmask with no network type would leave the SIM with no radio.
    #[error("network type bitmask is empty")]
    EmptyNetworkTypeBitmask,
    /// The bitmask sets bits above the highest known network type.
    #[error("network type bitmask {0:#x} has bits outside the known network types")]
    NetworkTypeBitmaskOutOfRange(u64),
    /// The text is not a string of binary digits.
    #[error("network type bitmask is not a binary digit string")]
    InvalidBinaryBitmask,
    /// The diag_mdlog file size is outside the accepted range.
    #[error("diag_mdlog file size {0} MB is out of range")]
    MdlogFileSizeOutOfRange(u32),
    /// The chain name is not a NightJar chain name.
    #[error("chain name is not a NightJar chain")]
    InvalidChainName,
    /// The uid is not an Android app uid.
    #[error("uid {0} is not an app uid")]
    NotAnAppUid(u32),
    /// The package name does not follow the Android package name rules.
    #[error("package name is not valid")]
    InvalidPackageName,
    /// The property key is not a `persist.nightjar.mast.` key with a strict name.
    #[error("property key is not a NightJar property")]
    InvalidPropKey,
    /// The property value is too long or has a character outside the strict set.
    #[error("property value is not valid")]
    InvalidPropValue,
    /// The Android setting key does not follow the key rules.
    #[error("setting key is not valid")]
    InvalidSettingKey,
    /// The Android setting value is too long or has a control character.
    #[error("setting value is not valid")]
    InvalidSettingValue,
    /// A provider URI is empty, too long, or not `content://` and plain characters.
    #[error("not a valid provider URI")]
    InvalidContentUri,
    /// A provider column name is empty, too long, or has a character outside `a-z 0-9 _`.
    #[error("not a valid provider column name")]
    InvalidContentColumn,
    /// A provider update has no value to bind, or too many.
    #[error("a provider update needs between one and eight values")]
    InvalidContentBindCount,
    /// The SELinux ruleset id does not follow the id rules.
    #[error("sepolicy ruleset id is not valid")]
    InvalidRulesetId,
    /// The module zip file name does not follow the staged file name rules.
    #[error("module zip name is not valid")]
    InvalidZipName,
    /// A root binder request message is empty or too long.
    #[error("root binder message is not valid")]
    InvalidRootBinderMessage,
    /// The prefix length is longer than the address family allows.
    #[error("prefix length {prefix} is longer than {max} for this address family")]
    PrefixTooLong {
        /// The rejected prefix length.
        prefix: u8,
        /// The longest prefix length of the address family.
        max: u8,
    },
    /// No packet goes to port 0.
    #[error("destination port 0 is not valid")]
    PortZero,
    /// A destination port matches only with TCP or UDP.
    #[error("a destination port needs the TCP or UDP protocol")]
    PortWithoutProtocol,
    /// The rule address is IPv4 and the program is ip6tables, or the reverse.
    #[error("the rule address family does not match the firewall program family")]
    AddressFamilyMismatch,
}

/// The runner refused or failed to run a fixed command.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum ExecError {
    /// A typed field rejected its value.
    #[error(transparent)]
    Field(#[from] FieldError),
    /// The command changes device state. Only the guarded writer path may run it.
    #[error("{0} changes device state and must go through the guarded writer")]
    NeedsWriterGate(FixedCommandKind),
    /// `diag_mdlog` start runs until it is stopped. Use the logger calls for it.
    #[error("diag_mdlog start runs until it is stopped and needs the logger calls")]
    LongRunning,
    /// The writer path runs only state-changing commands. A read-only command
    /// or the DIAG logger goes through the plain run or the logger calls.
    #[error("{0} does not change device state and does not use the writer path")]
    NotMutating(FixedCommandKind),
    /// The disable reason does not allow this package.
    #[error("disabling this package is not allowed for {0:?}")]
    PackageNotAllowed(DisableReason),
    /// The process did not start.
    #[error("could not start the command: {0:?}")]
    Spawn(io::ErrorKind),
    /// The process state could not be read.
    #[error("could not read the command state: {0:?}")]
    Wait(io::ErrorKind),
    /// The kill signal could not be sent.
    #[error("could not stop the command: {0:?}")]
    Kill(io::ErrorKind),
}

impl ExecError {
    /// A fixed text for this error: it names the cause and never carries command text or output,
    /// so a caller can keep it in a `&'static str` failure and in logs.
    #[must_use]
    pub const fn reason(&self) -> &'static str {
        match self {
            Self::Field(_) => "a command field was not valid",
            Self::NeedsWriterGate(_) => "the command needs the guarded writer",
            Self::LongRunning => "the command runs until it is stopped",
            Self::NotMutating(_) => "the command does not change device state",
            Self::PackageNotAllowed(_) => "the package is not allowed for this reason",
            Self::Spawn(_) => "the process did not start",
            Self::Wait(_) => "the process state could not be read",
            Self::Kill(_) => "the process could not be stopped",
        }
    }
}

#[cfg(test)]
mod reason_tests {
    use super::*;

    #[test]
    fn every_cause_has_its_own_fixed_text() {
        let spawn = ExecError::Spawn(io::ErrorKind::NotFound);
        let wait = ExecError::Wait(io::ErrorKind::Other);
        let kill = ExecError::Kill(io::ErrorKind::Other);
        assert_eq!(spawn.reason(), "the process did not start");
        assert_ne!(spawn.reason(), wait.reason());
        assert_ne!(wait.reason(), kill.reason());
        assert_eq!(
            ExecError::LongRunning.reason(),
            "the command runs until it is stopped"
        );
    }
}
