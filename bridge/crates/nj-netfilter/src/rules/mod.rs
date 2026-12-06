//! Commands for NightJar's own firewall chains.
//!
//! The bridge changes only the two NightJar chains in [`ManagedChain`]. A
//! [`FirewallCommand`] adds or removes one typed rule in one of them. It turns
//! into a [`FixedCommand::Iptables`] (`iptables -w` or `ip6tables -w`) with a
//! fixed argument vector, so no caller text ever reaches the command line.
//!
//! The commands change device state, so they run only through the guarded
//! writer, which records the prior state and runs the command with the writer
//! key. This module only builds the fixed commands.
//!
//! Older boot modules also made the chains `njmast_obs` (traffic log) and
//! `njmast_app_allow` (downloader exceptions). No code of this version adds a
//! rule to them. They are listed in [`ManagedChain::LEGACY_NAMES`] so that the
//! clean-up of the NightJar chains still removes them from a phone that has them.

use nj_exec::command::{FixedCommand, IpFamily, IptablesOp};
use nj_exec::error::FieldError;
use nj_exec::fields::{FirewallRule, NjChain};

/// The only firewall chains the bridge adds rules to.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ManagedChain {
    /// `njmast_out`: the entry chain of the boot module. `oem_out` jumps to it.
    Out,
    /// `njmast_tel`: the telemetry firewall rules.
    Tel,
}

impl ManagedChain {
    /// Every managed chain.
    pub const ALL: [Self; 2] = [Self::Out, Self::Tel];

    /// Names of chains that older boot modules made and that this version never uses.
    /// The clean-up removes them. No rule is added to them.
    pub const LEGACY_NAMES: [&'static str; 2] = ["njmast_app_allow", "njmast_obs"];

    /// The chain name.
    pub const fn name(self) -> &'static str {
        match self {
            Self::Out => "njmast_out",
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

    /// Every NightJar chain that the clean-up removes: the managed chains first, then the
    /// chains of older boot modules ([`Self::LEGACY_NAMES`]).
    pub fn cleanup_chains() -> Vec<NjChain> {
        Self::ALL
            .into_iter()
            .map(Self::name)
            .chain(Self::LEGACY_NAMES)
            .filter_map(|name| NjChain::new(name).ok())
            .collect()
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
    /// Refuses a rule address of the other family.
    pub fn to_fixed(&self) -> Result<FixedCommand, RulesError> {
        if let Some(family) = self.rule.family()
            && family != self.family
        {
            return Err(RulesError::Field(FieldError::AddressFamilyMismatch));
        }
        let rule = self.rule;
        let op = match self.change {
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

/// A firewall command was refused.
///
/// Error text never repeats caller text.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum RulesError {
    /// A typed field rejected its value.
    #[error(transparent)]
    Field(#[from] FieldError),
}
