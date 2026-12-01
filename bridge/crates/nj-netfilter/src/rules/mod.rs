//! Commands for NightJar's own firewall chains.
//!
//! The bridge changes only the four NightJar chains in [`ManagedChain`]. A
//! [`FirewallCommand`] adds or removes one typed rule in one of them. It turns
//! into a [`FixedCommand::Iptables`] (`iptables -w` or `ip6tables -w`) with a
//! fixed argument vector, so no caller text ever reaches the command line.
//!
//! The commands change device state, so they run only through a
//! [`FirewallSink`]: the guarded writer implements it, records the prior
//! state and runs the command with the writer key. The firewall chains exist
//! only with the boot module (install level L2). Without the module every
//! command fails with [`RulesError::NeedsModule`] and nothing runs.
//!
//! The downloader exception chain `njmast_app_allow` takes ACCEPT rules only from
//! [`app_allow::AppAllowTable`], which checks the host against the allow-list
//! compiled into the bridge.

pub mod allowlist;
pub mod app_allow;
mod json;

use nj_exec::command::{FixedCommand, IpFamily, IptablesOp};
use nj_exec::error::{ExecError, FieldError};
use nj_exec::fields::{FirewallRule, NjChain, RuleAction};

use crate::nflog::NflogGroups;

/// NFLOG group of the observation rules.
///
/// NFLOG groups are numbers of the whole kernel, shared by every app on the phone. Groups 41
/// and 42 are reserved for NightJar Mast. No other NightJar app may use them. The module
/// (`module/lib/firewall.sh`) uses the same two numbers.
pub const NFLOG_GROUP_OBSERVE: u16 = 41;
/// NFLOG group of the app egress rejects. Reserved for NightJar Mast, see
/// [`NFLOG_GROUP_OBSERVE`].
pub const NFLOG_GROUP_APP_REJECT: u16 = 42;

/// The only firewall chains the bridge changes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ManagedChain {
    /// `njmast_out`: the egress policy of the telemetry and app rules.
    Out,
    /// `njmast_app_allow`: time-limited exceptions for the downloader hosts.
    AppAllow,
    /// `njmast_obs`: observation rules that copy headers to NFLOG.
    Obs,
    /// `njmast_tel`: the telemetry firewall rules.
    Tel,
}

impl ManagedChain {
    /// Every managed chain.
    pub const ALL: [Self; 4] = [Self::Out, Self::AppAllow, Self::Obs, Self::Tel];

    /// The chain name.
    pub const fn name(self) -> &'static str {
        match self {
            Self::Out => "njmast_out",
            Self::AppAllow => "njmast_app_allow",
            Self::Obs => "njmast_obs",
            Self::Tel => "njmast_tel",
        }
    }

    /// The managed chain with this exact name, or `None` for any other chain.
    pub fn from_name(name: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|chain| chain.name() == name)
    }

    /// The checked chain name for the fixed command.
    pub fn chain(self) -> Result<NjChain, FieldError> {
        NjChain::new(self.name())
    }
}

/// Add or remove a rule.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RuleChange {
    /// Append the rule to the chain.
    Add,
    /// Delete the first matching rule from the chain.
    Remove,
}

/// One rule change in one managed chain.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct FirewallCommand {
    /// The chain.
    pub chain: ManagedChain,
    /// `iptables` or `ip6tables`.
    pub family: IpFamily,
    /// Add or remove.
    pub change: RuleChange,
    /// The typed rule.
    pub rule: FirewallRule,
}

impl FirewallCommand {
    /// The fixed command for this change.
    ///
    /// Refuses an NFLOG target outside the two NightJar groups, and a rule
    /// address of the other family.
    pub fn to_fixed(&self) -> Result<FixedCommand, RulesError> {
        self.to_fixed_with(NflogGroups::GENERIC)
    }

    /// [`to_fixed`](Self::to_fixed) for a phone whose profile names the two NFLOG groups.
    pub fn to_fixed_with(&self, groups: NflogGroups) -> Result<FixedCommand, RulesError> {
        if let RuleAction::Nflog { group } = self.rule.action()
            && !groups.contains(group)
        {
            return Err(RulesError::NflogGroupNotAllowed(group));
        }
        if let Some(family) = self.rule.family()
            && family != self.family
        {
            return Err(RulesError::Field(FieldError::AddressFamilyMismatch));
        }
        let rule = self.rule;
        let op = match self.change {
            // A pass rule of njmast_app_allow goes on top: the chain ends with the NFLOG and REJECT
            // tail of the boot module, and an appended rule would never be reached.
            RuleChange::Add
                if self.chain == ManagedChain::AppAllow
                    && matches!(rule.action(), RuleAction::Accept | RuleAction::Return) =>
            {
                IptablesOp::InsertRule { rule }
            }
            RuleChange::Add => IptablesOp::AppendRule { rule },
            RuleChange::Remove => IptablesOp::DeleteRule { rule },
        };
        Ok(FixedCommand::Iptables {
            family: self.family,
            chain: self.chain.chain()?,
            op,
        })
    }
}

/// The guarded writer could not run a firewall command.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum SinkError {
    /// The runner refused or failed to run the command.
    #[error(transparent)]
    Exec(#[from] ExecError),
    /// The command ran and did not exit with code 0.
    #[error("the firewall command did not succeed")]
    CommandFailed,
    /// The guarded writer refused the change, for example while it cannot
    /// record the prior state.
    #[error("the guarded writer refused the firewall change")]
    Refused,
}

/// A firewall command was refused or failed.
///
/// Error text never repeats a host name or other caller text.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum RulesError {
    /// The boot module is not installed, so the NightJar chains do not exist (L2 only).
    #[error("firewall commands need the boot module")]
    NeedsModule,
    /// A typed field rejected its value.
    #[error(transparent)]
    Field(#[from] FieldError),
    /// The NFLOG group is not one of the NightJar groups.
    #[error("NFLOG group {0} is not a NightJar group")]
    NflogGroupNotAllowed(u16),
    /// Pass rules (ACCEPT or RETURN) in `njmast_app_allow` come only from a host grant.
    #[error("pass rules in njmast_app_allow need an allowed host grant")]
    AppAllowNeedsGrant,
    /// The host is not on the downloader allow-list.
    #[error("the host is not on the downloader allow-list")]
    HostNotAllowed,
    /// The grant time is zero or longer than the limit.
    #[error("the grant time must be more than zero and at most one hour")]
    TtlOutOfRange,
    /// The grant names no address.
    #[error("the grant names no address")]
    NoAddresses,
    /// The grant names more addresses than the limit.
    #[error("the grant names {0} addresses, more than the limit")]
    TooManyAddresses(usize),
    /// The address is private, local, multicast or otherwise not a public
    /// server address.
    #[error("the address is not a public unicast address")]
    AddressNotPublic,
    /// The table holds the most grants it accepts.
    #[error("too many active host grants")]
    TooManyGrants,
    /// The guarded writer could not run the command.
    #[error(transparent)]
    Sink(#[from] SinkError),
}

/// Runs state-changing firewall commands. The guarded writer implements it:
/// it records the prior state, runs the command with the writer key and
/// returns an error when the command does not succeed.
pub trait FirewallSink {
    /// Runs one firewall command.
    fn apply(&mut self, command: &FixedCommand) -> Result<(), SinkError>;
}

/// Tells whether the boot module is installed.
pub trait ModuleProbe {
    /// True when the boot module is installed and its chains can exist.
    fn module_present(&self) -> bool;
}

/// Runs [`FirewallCommand`]s through a [`FirewallSink`], only when the boot
/// module is present.
#[derive(Debug)]
pub struct ChainController<S, M> {
    sink: S,
    module: M,
    groups: NflogGroups,
}

impl<S: FirewallSink, M: ModuleProbe> ChainController<S, M> {
    /// Makes a controller.
    pub fn new(sink: S, module: M) -> Self {
        Self {
            sink,
            module,
            groups: NflogGroups::GENERIC,
        }
    }

    /// Sets the NFLOG groups that a rule may log to. The default is [`NflogGroups::GENERIC`].
    pub fn set_groups(&mut self, groups: NflogGroups) {
        self.groups = groups;
    }

    /// The NFLOG groups that a rule may log to.
    pub fn groups(&self) -> NflogGroups {
        self.groups
    }

    /// The sink.
    pub fn sink(&self) -> &S {
        &self.sink
    }

    /// Runs one rule change.
    ///
    /// Fails with [`RulesError::NeedsModule`] without the boot module, and
    /// with [`RulesError::AppAllowNeedsGrant`] for a pass rule added to
    /// `njmast_app_allow` (use [`app_allow::AppAllowTable::allow`]). Nothing runs
    /// then.
    pub fn execute(&mut self, command: &FirewallCommand) -> Result<(), RulesError> {
        self.require_module()?;
        if command.change == RuleChange::Add
            && command.chain == ManagedChain::AppAllow
            && matches!(
                command.rule.action(),
                RuleAction::Accept | RuleAction::Return
            )
        {
            return Err(RulesError::AppAllowNeedsGrant);
        }
        self.apply(command)
    }

    /// Fails with [`RulesError::NeedsModule`] when the boot module is absent.
    pub(crate) fn require_module(&self) -> Result<(), RulesError> {
        if self.module.module_present() {
            Ok(())
        } else {
            log::warn!("refused a firewall command: the boot module is not installed");
            Err(RulesError::NeedsModule)
        }
    }

    /// Builds the fixed command and runs it, with no policy check.
    pub(crate) fn apply(&mut self, command: &FirewallCommand) -> Result<(), RulesError> {
        let fixed = command.to_fixed_with(self.groups)?;
        self.sink.apply(&fixed)?;
        log::info!(
            "firewall {:?} in {} done",
            command.change,
            command.chain.name()
        );
        Ok(())
    }
}
