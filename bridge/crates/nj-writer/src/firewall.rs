//! The telemetry firewall: owner-uid reject rules in the `njmast_tel` chain.
//!
//! The boot module creates the NightJar chains and keeps them attached. `njmast_tel` is empty there:
//! only the bridge adds rules to it, and only through this executor. Each rule rejects every
//! packet of one app uid, for IPv4 and, when the chain exists for IPv6, for IPv6:
//!
//! ```text
//! -A njmast_tel -m owner --uid-owner <uid> -j REJECT
//! ```
//!
//! Without the boot module the executor makes `njmast_tel` itself at the first replace: `-N njmast_tel`
//! and a jump to it from netd's `oem_out` chain, which the `OUTPUT` chain calls. It writes the
//! families of the chains that it made to [`CHAIN_FILE`] before it makes them. A clear (also on
//! restore-all) removes the jump and the chain of every recorded family. A chain that the module
//! made is never removed. After a netd restart drops the jump, the next replace adds it again.
//!
//! The module sends every core system user (uid 0 to 9999) past `njmast_tel`, and [`AppUid`] refuses
//! any uid that is not an app uid, so no rule here can block phone, IMS or emergency traffic.
//!
//! Record and revert:
//!
//! * Before a change, the executor writes the record file ([`RECORD_FILE`] in the bridge state
//!   folder, synced to disk): every uid that has a rule now or will have one after the change.
//!   A crash in the middle of a change therefore leaves every rule that NightJar added in the
//!   record, and [`TelemetryFirewall::clear`] can remove it.
//! * After the change it reads every rule back and writes the record again with the uids whose
//!   rules are really there.
//! * [`TelemetryFirewall::clear`] removes every recorded rule: it puts back the state from before NightJar changed the firewall. Rules live in the kernel
//!   only, so a reboot also removes them; the next read finds them absent.
//!
//! Every command is a fixed `iptables -w` or `ip6tables -w` argument vector built from typed
//! fields. A change runs only with the writer key of the process.

use std::collections::BTreeSet;
use std::io::{Read as _, Write as _};
use std::path::{Path, PathBuf};

use nj_exec::command::{FixedCommand, IpFamily, IptablesOp};
use nj_exec::fields::{AppUid, FirewallRule, RuleAction, RuleProto};
use nj_exec::runner::ExitState;
use nj_exec::{Clock, ExecBackend, Runner, SystemClock};
use nj_netfilter::rules::{FirewallCommand, ManagedChain, RuleChange};
use nj_qmi::WriterKey;

use crate::system::{PortFailure, writer_key};

/// The record of applied rules, relative to the bridge state folder.
pub const RECORD_FILE: &str = "firewall/tel-uids";

/// The families whose `njmast_tel` chain the bridge made, relative to the bridge state folder.
pub const CHAIN_FILE: &str = "firewall/tel-chain";

/// The first line of the chain file.
const CHAIN_HEADER: &str = "nj-tel-chain 1";

/// The most uids in one replace.
pub const MAX_RULES: usize = 128;

/// The most uids in the record: the rules before a change and the rules after it.
const MAX_RECORD_UIDS: usize = 256;

/// The largest record file that is read, in bytes.
const MAX_RECORD_BYTES: u64 = 8 * 1024;

/// The first line of the record file.
const RECORD_HEADER: &str = "nj-tel-uids 1";

/// The most copies of one jump from `oem_out` that a teardown removes.
pub const MAX_DETACH: usize = 8;

/// The families in the order they are changed.
const FAMILIES: [IpFamily; 2] = [IpFamily::V4, IpFamily::V6];

/// What the executor needs from the device.
pub trait FirewallPort {
    /// Runs one read-only firewall command. `Ok(true)` when it exited with code 0, `Ok(false)`
    /// when it exited with code 1 (iptables: the rule or chain is not there).
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run, timed out or exited with another code.
    fn check(&mut self, command: &FixedCommand) -> Result<bool, PortFailure>;

    /// Runs one firewall command that changes the firewall and waits for it.
    ///
    /// # Errors
    /// A [`PortFailure`] when the command did not run or did not exit with code 0.
    fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure>;
}

/// A runner with the writer key. Only [`TelemetryFirewall::with_runner`] and
/// [`KeyedFirewallRunner::keyed`] make one.
pub struct KeyedFirewallRunner<B: ExecBackend, C: Clock> {
    runner: Runner<B, C>,
    key: &'static WriterKey,
}

impl<B: ExecBackend> KeyedFirewallRunner<B, SystemClock> {
    /// A keyed runner for other NightJar chain commands, for example the clean-up of the chains of
    /// older module versions. `None` when the writer key of the process is not available.
    pub fn keyed(runner: Runner<B, SystemClock>) -> Option<Self> {
        let key = writer_key()?;
        Some(Self { runner, key })
    }
}

impl<B: ExecBackend, C: Clock> FirewallPort for KeyedFirewallRunner<B, C> {
    fn check(&mut self, command: &FixedCommand) -> Result<bool, PortFailure> {
        let output = self
            .runner
            .run(command)
            .map_err(|_| PortFailure("the firewall read did not run"))?;
        if output.timed_out {
            return Err(PortFailure("the firewall read timed out"));
        }
        match output.exit {
            ExitState::Code(0) => Ok(true),
            ExitState::Code(1) => Ok(false),
            _ => Err(PortFailure("the firewall read failed")),
        }
    }

    fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure> {
        match self.runner.run_mutating(command, self.key) {
            Ok(output) if output.succeeded() => Ok(()),
            Ok(_) => Err(PortFailure("the firewall command did not succeed")),
            Err(_) => Err(PortFailure("the firewall command did not run")),
        }
    }
}

/// The telemetry rules in force and whether the NightJar chains are attached.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TelState {
    /// The uids whose reject rule is in every available family, in ascending order.
    pub uids: BTreeSet<u32>,
    /// True when the module jump from `oem_out` to `njmast_out` is in place (IPv4).
    pub attached: bool,
}

/// Why a telemetry firewall request did not complete. The texts hold no uid.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum TelError {
    /// The `njmast_tel` chain is not there and the bridge could not make it.
    #[error("the telemetry chain is not present and cannot be made")]
    NeedsModule,
    /// A requested uid is not an app uid.
    #[error("a requested uid is not an app uid")]
    NotAppUid,
    /// The request names more uids than [`MAX_RULES`].
    #[error("the request names too many uids")]
    TooMany,
    /// The record of applied rules cannot be read. Nothing changed.
    #[error("the record of applied rules cannot be read")]
    RecordUnreadable,
    /// The record of applied rules cannot be written. Nothing changed.
    #[error("the record of applied rules cannot be written")]
    RecordUnwritable,
    /// A firewall command failed.
    #[error("a firewall command failed: {0}")]
    Port(&'static str),
    /// The rules read back after the change are not the requested rules.
    #[error("the rules read back are not the requested rules")]
    Readback,
}

/// Changes the telemetry rules in `njmast_tel`, with a record for revert.
pub struct TelemetryFirewall<P: FirewallPort> {
    port: P,
    record: PathBuf,
    chains: PathBuf,
}

impl<B: ExecBackend> TelemetryFirewall<KeyedFirewallRunner<B, SystemClock>> {
    /// An executor over a real runner, with its record in `state_dir`. It takes the writer key
    /// of the process; `None` when the key is not available, which leaves every change refused.
    pub fn with_runner(runner: Runner<B, SystemClock>, state_dir: &Path) -> Option<Self> {
        let key = writer_key()?;
        Some(Self::new(KeyedFirewallRunner { runner, key }, state_dir))
    }
}

impl<P: FirewallPort> TelemetryFirewall<P> {
    /// An executor over any [`FirewallPort`], with its record in `state_dir`. Only a
    /// [`KeyedFirewallRunner`] can change the device, so this is for tests with a fake firewall.
    pub fn new(port: P, state_dir: &Path) -> Self {
        Self {
            port,
            record: state_dir.join(RECORD_FILE),
            chains: state_dir.join(CHAIN_FILE),
        }
    }

    /// The port, read-only.
    pub fn port(&self) -> &P {
        &self.port
    }

    /// The telemetry rules in force now.
    ///
    /// Without the chain no rule can be in force, so the state is empty: the next replace makes
    /// the chain.
    ///
    /// # Errors
    /// [`TelError::RecordUnreadable`] or [`TelError::Port`] when a read fails.
    pub fn list(&mut self) -> Result<TelState, TelError> {
        let families = self.families();
        if !families.contains(&IpFamily::V4) {
            return Ok(TelState::default());
        }
        let recorded = self.load()?;
        let uids = self.present_in_all(&families, &recorded)?;
        let attached = self.attached();
        Ok(TelState { uids, attached })
    }

    /// Makes the rules in `njmast_tel` the reject rules of exactly `wanted`. A uid in the record that is not in `wanted` loses its rule.
    ///
    /// # Errors
    /// [`TelError::TooMany`], [`TelError::NotAppUid`], [`TelError::NeedsModule`],
    /// [`TelError::RecordUnreadable`] and [`TelError::RecordUnwritable`] change nothing. [`TelError::Port`] and
    /// [`TelError::Readback`] come after a change that did not fully take; the record then
    /// holds every uid whose rule is still there.
    pub fn replace(&mut self, wanted: &BTreeSet<u32>) -> Result<TelState, TelError> {
        if wanted.len() > MAX_RULES {
            return Err(TelError::TooMany);
        }
        if wanted.iter().any(|uid| AppUid::new(*uid).is_err()) {
            return Err(TelError::NotAppUid);
        }
        let recorded = self.load()?;
        let families = self.ensure_chain()?;
        let mut union = recorded.clone();
        union.extend(wanted.iter().copied());
        self.save(&union)?;

        let mut failure = None;
        for uid in recorded.difference(wanted) {
            for family in &families {
                if let Err(err) = self.remove(*family, *uid) {
                    failure = failure.or(Some(err));
                }
            }
        }
        for uid in wanted {
            for family in &families {
                if let Err(err) = self.add(*family, *uid) {
                    failure = failure.or(Some(err));
                }
            }
        }

        let still = self.present_in_any(&families, &union);
        let applied = self.present_in_all(&families, wanted);
        match &still {
            Ok(still) => {
                if let Err(err) = self.save(still) {
                    log::warn!("telemetry firewall: the record was not updated: {err}");
                }
            }
            // The union stays in the record, so a later clear tries every uid.
            Err(err) => log::warn!("telemetry firewall: the rules cannot be read back: {err}"),
        }
        if let Some(err) = failure {
            log::warn!("telemetry firewall: replace did not fully take: {err}");
            return Err(err);
        }
        let (still, applied) = (still?, applied?);
        if still != *wanted || applied != *wanted {
            log::warn!("telemetry firewall: the rules read back are not the requested rules");
            return Err(TelError::Readback);
        }
        log::info!("telemetry firewall: {} rules in force", applied.len());
        Ok(TelState {
            uids: applied,
            attached: self.attached(),
        })
    }

    /// Removes every recorded rule, then the jump and the chain of every family whose chain the
    /// bridge made. Without the chain no rule can be in force,
    /// so the record is emptied and the result is empty.
    ///
    /// # Errors
    /// [`TelError::RecordUnreadable`] changes nothing. [`TelError::Port`] and
    /// [`TelError::Readback`] leave the uids whose rules are still there in the record, and the
    /// families whose chain is still there in the chain file.
    pub fn clear(&mut self) -> Result<TelState, TelError> {
        let rules = self.clear_rules();
        let chains = self.drop_chains();
        let state = rules?;
        chains?;
        Ok(TelState {
            uids: state.uids,
            attached: self.attached(),
        })
    }

    /// Removes every recorded rule.
    fn clear_rules(&mut self) -> Result<TelState, TelError> {
        let recorded = self.load()?;
        if recorded.is_empty() {
            // NightJar added no rule, so there is nothing to put back.
            return Ok(TelState {
                uids: BTreeSet::new(),
                attached: self.attached(),
            });
        }
        let families = self.families();
        if families.is_empty() {
            self.save(&BTreeSet::new())?;
            return Ok(TelState::default());
        }
        let mut failure = None;
        for uid in &recorded {
            for family in &families {
                if let Err(err) = self.remove(*family, *uid) {
                    failure = failure.or(Some(err));
                }
            }
        }
        let still = self.present_in_any(&families, &recorded)?;
        self.save(&still)?;
        if let Some(err) = failure {
            log::warn!("telemetry firewall: clear did not fully take: {err}");
            return Err(err);
        }
        if !still.is_empty() {
            return Err(TelError::Readback);
        }
        log::info!("telemetry firewall: every rule removed");
        Ok(TelState {
            uids: BTreeSet::new(),
            attached: self.attached(),
        })
    }

    /// Removes every NightJar chain ([`ManagedChain::cleanup_chains`]), also the chains of the
    /// boot module and the chains that older module versions made, for IPv4 and IPv6. This is for the clean-up after the app is uninstalled, when the module
    /// is going away too. For each family it removes every jump from `oem_out` to a NightJar
    /// chain (at most [`MAX_DETACH`] copies each), then flushes every chain, then deletes every
    /// chain. Flushing all chains first also removes the jumps between NightJar chains, so the
    /// deletes do not fail on a reference. A chain that is not there is skipped. No other chain
    /// is touched. The record files are emptied.
    ///
    /// # Errors
    /// [`TelError::Port`] for the first command that failed. Every other step still runs.
    pub fn teardown_all(&mut self) -> Result<(), TelError> {
        let mut failure = None;
        for family in FAMILIES {
            let mut present = Vec::new();
            for chain in ManagedChain::cleanup_chains() {
                let list = FixedCommand::Iptables {
                    family,
                    chain: chain.clone(),
                    op: IptablesOp::List,
                };
                if self.port.check(&list).unwrap_or(false) {
                    present.push(chain);
                }
            }
            for chain in &present {
                for _ in 0..MAX_DETACH {
                    let check = FixedCommand::Iptables {
                        family,
                        chain: chain.clone(),
                        op: IptablesOp::CheckAttached,
                    };
                    if !self.port.check(&check).unwrap_or(false) {
                        break;
                    }
                    let detach = FixedCommand::Iptables {
                        family,
                        chain: chain.clone(),
                        op: IptablesOp::DetachFromOemOut,
                    };
                    if let Err(PortFailure(why)) = self.port.run_mutating(&detach) {
                        failure = failure.or(Some(TelError::Port(why)));
                        break;
                    }
                }
            }
            for op in [IptablesOp::Flush, IptablesOp::Delete] {
                for chain in &present {
                    let command = FixedCommand::Iptables {
                        family,
                        chain: chain.clone(),
                        op,
                    };
                    if let Err(PortFailure(why)) = self.port.run_mutating(&command) {
                        failure = failure.or(Some(TelError::Port(why)));
                    }
                }
            }
        }
        let records = [
            self.save(&BTreeSet::new()),
            self.save_chains(&BTreeSet::new()),
        ];
        match failure {
            Some(err) => {
                log::warn!("firewall teardown: not every NightJar chain was removed: {err}");
                Err(err)
            }
            None => {
                if let Some(Err(err)) = records.into_iter().find(Result::is_err) {
                    log::warn!("firewall teardown: the record was not emptied: {err}");
                }
                log::info!("firewall teardown: every NightJar chain removed");
                Ok(())
            }
        }
    }

    /// The families whose `njmast_tel` chain exists. A family whose tool is missing counts as absent.
    fn families(&mut self) -> Vec<IpFamily> {
        let Ok(chain) = ManagedChain::Tel.chain() else {
            return Vec::new();
        };
        FAMILIES
            .into_iter()
            .filter(|family| {
                let list = FixedCommand::Iptables {
                    family: *family,
                    chain: chain.clone(),
                    op: IptablesOp::List,
                };
                self.port.check(&list).unwrap_or(false)
            })
            .collect()
    }

    /// True when the module jump from `oem_out` to `njmast_out`, or the bridge jump from `oem_out`
    /// to `njmast_tel`, is in place, for IPv4.
    fn attached(&mut self) -> bool {
        [ManagedChain::Out, ManagedChain::Tel]
            .into_iter()
            .any(|managed| self.jump_present(managed, IpFamily::V4))
    }

    /// True when `oem_out` jumps to the chain of `managed` in `family`. A failed read is false.
    fn jump_present(&mut self, managed: ManagedChain, family: IpFamily) -> bool {
        let Ok(chain) = managed.chain() else {
            return false;
        };
        let check = FixedCommand::Iptables {
            family,
            chain,
            op: IptablesOp::CheckAttached,
        };
        self.port.check(&check).unwrap_or(false)
    }

    /// One fixed command on `njmast_tel`.
    fn tel_command(family: IpFamily, op: IptablesOp) -> Result<FixedCommand, TelError> {
        let chain = ManagedChain::Tel
            .chain()
            .map_err(|_| TelError::Port("the chain name is not valid"))?;
        Ok(FixedCommand::Iptables { family, chain, op })
    }

    fn run_tel(&mut self, family: IpFamily, op: IptablesOp) -> Result<(), TelError> {
        let command = Self::tel_command(family, op)?;
        self.port
            .run_mutating(&command)
            .map_err(|PortFailure(why)| TelError::Port(why))
    }

    /// The families of `njmast_tel` after it was made where it was missing, with the jump from
    /// `oem_out` in place for every chain that the bridge made.
    ///
    /// The chain file names a family before its chain is made, so a crash leaves it for a clear.
    /// A family whose chain cannot be made or attached is left out; IPv6 is optional.
    ///
    /// # Errors
    /// [`TelError::NeedsModule`] when no IPv4 chain exists or can be made,
    /// [`TelError::RecordUnreadable`] or [`TelError::RecordUnwritable`] for the chain file.
    fn ensure_chain(&mut self) -> Result<Vec<IpFamily>, TelError> {
        let present = self.families();
        let mut owned = self.load_chains()?;
        // With an IPv4 chain in place (the module made it) the chains stay as they are.
        let missing: Vec<IpFamily> = if present.contains(&IpFamily::V4) {
            Vec::new()
        } else {
            FAMILIES
                .into_iter()
                .filter(|family| !present.contains(family))
                .collect()
        };
        if !missing.is_empty() {
            let mut planned = owned.clone();
            planned.extend(missing.iter().map(|family| fam_code(*family)));
            self.save_chains(&planned)?;
            for family in &missing {
                if self.run_tel(*family, IptablesOp::Create).is_err() {
                    // No such tool, or no such table: this family has no chain.
                    continue;
                }
                if let Err(err) = self.run_tel(*family, IptablesOp::AttachToOemOut) {
                    log::warn!("telemetry firewall: the new chain was not attached: {err}");
                    let _ = self.run_tel(*family, IptablesOp::Delete);
                    continue;
                }
                owned.insert(fam_code(*family));
                log::info!("telemetry firewall: made the telemetry chain");
            }
        }
        let families = self.families();
        // Families in the file whose chain is gone (the make failed or a reboot) leave the file.
        let before = self.load_chains()?;
        owned.retain(|code| families.iter().any(|family| fam_code(*family) == *code));
        if owned != before {
            self.save_chains(&owned)?;
        }
        // A netd restart drops the jump from oem_out: add it again to every chain the bridge made.
        for family in &families {
            if !owned.contains(&fam_code(*family)) || self.jump_present(ManagedChain::Tel, *family)
            {
                continue;
            }
            let Err(err) = self.run_tel(*family, IptablesOp::AttachToOemOut) else {
                continue;
            };
            log::warn!("telemetry firewall: the jump was not added again: {err}");
        }
        if families.contains(&IpFamily::V4) {
            Ok(families)
        } else {
            Err(TelError::NeedsModule)
        }
    }

    /// Removes the jump and the chain of every family whose chain the bridge made. A family
    /// whose chain is already gone leaves the chain file. A chain that the module made is never
    /// in the file, so it stays.
    fn drop_chains(&mut self) -> Result<(), TelError> {
        let owned = self.load_chains()?;
        if owned.is_empty() {
            return Ok(());
        }
        let present = self.families();
        let mut failure = None;
        let mut left = BTreeSet::new();
        for family in FAMILIES {
            let code = fam_code(family);
            if !owned.contains(&code) || !present.contains(&family) {
                continue;
            }
            let mut steps = Vec::new();
            if self.jump_present(ManagedChain::Tel, family) {
                steps.push(IptablesOp::DetachFromOemOut);
            }
            steps.push(IptablesOp::Flush);
            steps.push(IptablesOp::Delete);
            for op in steps {
                if let Err(err) = self.run_tel(family, op) {
                    failure = failure.or(Some(err));
                    left.insert(code);
                    break;
                }
            }
        }
        self.save_chains(&left)?;
        match failure {
            Some(err) => {
                log::warn!("telemetry firewall: the telemetry chain was not removed: {err}");
                Err(err)
            }
            None => {
                log::info!("telemetry firewall: removed the telemetry chain");
                Ok(())
            }
        }
    }

    /// The families in the chain file. No file means none.
    fn load_chains(&self) -> Result<BTreeSet<u8>, TelError> {
        Ok(parse_chains(&read_capped(&self.chains)?))
    }

    fn save_chains(&self, codes: &BTreeSet<u8>) -> Result<(), TelError> {
        let lines: Vec<String> = codes.iter().map(u8::to_string).collect();
        write_lines(&self.chains, CHAIN_HEADER, &lines)
    }

    fn present(&mut self, family: IpFamily, uid: u32) -> Result<bool, TelError> {
        let rule = reject_rule(uid)?;
        let chain = ManagedChain::Tel
            .chain()
            .map_err(|_| TelError::Port("the chain name is not valid"))?;
        let check = FixedCommand::Iptables {
            family,
            chain,
            op: IptablesOp::CheckRule { rule },
        };
        self.port
            .check(&check)
            .map_err(|PortFailure(why)| TelError::Port(why))
    }

    fn add(&mut self, family: IpFamily, uid: u32) -> Result<(), TelError> {
        if self.present(family, uid)? {
            return Ok(());
        }
        self.change(family, uid, RuleChange::Add)
    }

    fn remove(&mut self, family: IpFamily, uid: u32) -> Result<(), TelError> {
        if !self.present(family, uid)? {
            return Ok(());
        }
        self.change(family, uid, RuleChange::Remove)
    }

    fn change(&mut self, family: IpFamily, uid: u32, change: RuleChange) -> Result<(), TelError> {
        let command = FirewallCommand {
            chain: ManagedChain::Tel,
            family,
            change,
            rule: reject_rule(uid)?,
        }
        .to_fixed()
        .map_err(|_| TelError::Port("the rule cannot be built"))?;
        self.port
            .run_mutating(&command)
            .map_err(|PortFailure(why)| TelError::Port(why))
    }

    /// The uids of `uids` whose rule is in every family of `families`.
    fn present_in_all(
        &mut self,
        families: &[IpFamily],
        uids: &BTreeSet<u32>,
    ) -> Result<BTreeSet<u32>, TelError> {
        let mut out = BTreeSet::new();
        for uid in uids {
            let mut all = true;
            for family in families {
                all &= self.present(*family, *uid)?;
            }
            if all {
                out.insert(*uid);
            }
        }
        Ok(out)
    }

    /// The uids of `uids` whose rule is in at least one family of `families`.
    fn present_in_any(
        &mut self,
        families: &[IpFamily],
        uids: &BTreeSet<u32>,
    ) -> Result<BTreeSet<u32>, TelError> {
        let mut out = BTreeSet::new();
        for uid in uids {
            for family in families {
                if self.present(*family, *uid)? {
                    out.insert(*uid);
                    break;
                }
            }
        }
        Ok(out)
    }

    /// The recorded uids. No file means no rules. Lines that are not app uids are skipped.
    fn load(&self) -> Result<BTreeSet<u32>, TelError> {
        Ok(parse_record(&read_capped(&self.record)?))
    }

    /// Writes the record: a temporary file, synced, then renamed over the record.
    fn save(&self, uids: &BTreeSet<u32>) -> Result<(), TelError> {
        let lines: Vec<String> = uids.iter().map(u32::to_string).collect();
        write_lines(&self.record, RECORD_HEADER, &lines)
    }
}

/// The text of a state file, at most [`MAX_RECORD_BYTES`]. No file is an empty text.
fn read_capped(path: &Path) -> Result<String, TelError> {
    let file = match std::fs::File::open(path) {
        Ok(file) => file,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(String::new()),
        Err(_) => return Err(TelError::RecordUnreadable),
    };
    let mut text = String::new();
    file.take(MAX_RECORD_BYTES)
        .read_to_string(&mut text)
        .map_err(|_| TelError::RecordUnreadable)?;
    Ok(text)
}

/// Writes a state file: a temporary file, synced, then renamed over the file.
fn write_lines(path: &Path, header: &str, lines: &[String]) -> Result<(), TelError> {
    let parent = path.parent().ok_or(TelError::RecordUnwritable)?;
    std::fs::create_dir_all(parent).map_err(|_| TelError::RecordUnwritable)?;
    let tmp = path.with_extension("tmp");
    let mut text = String::from(header);
    text.push('\n');
    for line in lines {
        text.push_str(line);
        text.push('\n');
    }
    let written = std::fs::File::create(&tmp).and_then(|mut file| {
        file.write_all(text.as_bytes())?;
        file.sync_all()
    });
    if written.is_err() {
        let _ = std::fs::remove_file(&tmp);
        return Err(TelError::RecordUnwritable);
    }
    std::fs::rename(&tmp, path).map_err(|_| TelError::RecordUnwritable)?;
    if let Ok(dir) = std::fs::File::open(parent) {
        let _ = dir.sync_all();
    }
    Ok(())
}

/// The code of a family in the chain file.
const fn fam_code(family: IpFamily) -> u8 {
    match family {
        IpFamily::V4 => 4,
        IpFamily::V6 => 6,
    }
}

/// The family codes in a chain file text: lines `4` or `6` after the header. Other lines are
/// skipped.
pub fn parse_chains(text: &str) -> BTreeSet<u8> {
    text.lines()
        .map(str::trim)
        .filter_map(|line| match line {
            "4" => Some(4),
            "6" => Some(6),
            _ => None,
        })
        .collect()
}

/// The reject rule of one app uid.
fn reject_rule(uid: u32) -> Result<FirewallRule, TelError> {
    let uid = AppUid::new(uid).map_err(|_| TelError::NotAppUid)?;
    FirewallRule::new(Some(uid), RuleProto::Any, None, None, RuleAction::Reject)
        .map_err(|_| TelError::NotAppUid)
}

/// The uids in a record text: one decimal app uid per line after the header. Other lines are
/// skipped, and at most [`MAX_RECORD_UIDS`] uids are taken.
pub fn parse_record(text: &str) -> BTreeSet<u32> {
    text.lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && line.bytes().all(|b| b.is_ascii_digit()))
        .filter_map(|line| line.parse::<u32>().ok())
        .filter(|uid| AppUid::new(*uid).is_ok())
        .take(MAX_RECORD_UIDS)
        .collect()
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    const A: u32 = 10_123;
    const B: u32 = 10_456;
    const WORK_PROFILE: u32 = 1_010_123;

    /// A fake `njmast_tel` for each family, the module jump and a count of changes.
    #[derive(Default)]
    struct FakeTables {
        v4: bool,
        v6: bool,
        attached: bool,
        rules: BTreeSet<(u8, u32)>,
        changes: u32,
        /// A change of this uid fails.
        fail_uid: Option<u32>,
        /// Every read fails.
        reads_fail: bool,
        /// Changes run but have no effect.
        no_effect: bool,
        /// The families whose `oem_out` jumps to `njmast_tel`.
        jumps: BTreeSet<u8>,
        /// Making a chain fails (no such table).
        fail_create: bool,
    }

    fn fam(family: IpFamily) -> u8 {
        match family {
            IpFamily::V4 => 4,
            IpFamily::V6 => 6,
        }
    }

    impl FakeTables {
        fn module() -> Self {
            Self {
                v4: true,
                v6: true,
                attached: true,
                ..Self::default()
            }
        }

        fn set_chain(&mut self, family: IpFamily, present: bool) {
            match family {
                IpFamily::V4 => self.v4 = present,
                IpFamily::V6 => self.v6 = present,
            }
        }

        fn chain_ok(&self, family: IpFamily, chain: &str) -> bool {
            chain == "njmast_tel"
                && match family {
                    IpFamily::V4 => self.v4,
                    IpFamily::V6 => self.v6,
                }
        }
    }

    impl FirewallPort for FakeTables {
        fn check(&mut self, command: &FixedCommand) -> Result<bool, PortFailure> {
            if self.reads_fail {
                return Err(PortFailure("read failed"));
            }
            let FixedCommand::Iptables { family, chain, op } = command else {
                return Err(PortFailure("not a firewall command"));
            };
            match op {
                IptablesOp::List => Ok(self.chain_ok(*family, chain.as_str())),
                IptablesOp::CheckAttached => Ok(match chain.as_str() {
                    "njmast_out" => self.attached,
                    "njmast_tel" => self.jumps.contains(&fam(*family)),
                    _ => false,
                }),
                IptablesOp::CheckRule { rule } => {
                    if !self.chain_ok(*family, chain.as_str()) {
                        return Ok(false);
                    }
                    assert_eq!(rule.action(), RuleAction::Reject);
                    assert_eq!(rule.proto(), RuleProto::Any);
                    let uid = rule.uid().map(AppUid::get).ok_or(PortFailure("no uid"))?;
                    Ok(self.rules.contains(&(fam(*family), uid)))
                }
                _ => Err(PortFailure("not a read")),
            }
        }

        fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure> {
            let FixedCommand::Iptables { family, chain, op } = command else {
                return Err(PortFailure("not a firewall command"));
            };
            assert_eq!(chain.as_str(), "njmast_tel", "only njmast_tel changes");
            let code = fam(*family);
            let (rule, add) = match op {
                IptablesOp::AppendRule { rule } => (rule, true),
                IptablesOp::DeleteRule { rule } => (rule, false),
                IptablesOp::Create => {
                    if self.fail_create || self.chain_ok(*family, "njmast_tel") {
                        return Err(PortFailure("chain not made"));
                    }
                    self.set_chain(*family, true);
                    return Ok(());
                }
                IptablesOp::AttachToOemOut => {
                    if !self.chain_ok(*family, "njmast_tel") {
                        return Err(PortFailure("no chain"));
                    }
                    self.jumps.insert(code);
                    return Ok(());
                }
                IptablesOp::DetachFromOemOut => {
                    if !self.jumps.remove(&code) {
                        return Err(PortFailure("no jump"));
                    }
                    return Ok(());
                }
                IptablesOp::Flush => {
                    self.rules.retain(|(f, _)| *f != code);
                    return Ok(());
                }
                IptablesOp::Delete => {
                    let busy =
                        self.jumps.contains(&code) || self.rules.iter().any(|(f, _)| *f == code);
                    if busy || !self.chain_ok(*family, "njmast_tel") {
                        return Err(PortFailure("chain busy or absent"));
                    }
                    self.set_chain(*family, false);
                    return Ok(());
                }
                _ => return Err(PortFailure("not a rule change")),
            };
            let uid = rule.uid().map(AppUid::get).ok_or(PortFailure("no uid"))?;
            if self.fail_uid == Some(uid) {
                return Err(PortFailure("change failed"));
            }
            self.changes = self.changes.saturating_add(1);
            if self.no_effect {
                return Ok(());
            }
            if add {
                self.rules.insert((fam(*family), uid));
            } else {
                self.rules.remove(&(fam(*family), uid));
            }
            Ok(())
        }
    }

    /// Every NightJar chain of both families, with jump counts from `oem_out`.
    #[derive(Default)]
    struct AllChains {
        chains: BTreeSet<(u8, String)>,
        jumps: std::collections::BTreeMap<(u8, String), u32>,
        /// Chains that are not empty: a delete before a flush fails.
        full: BTreeSet<(u8, String)>,
    }

    impl FirewallPort for AllChains {
        fn check(&mut self, command: &FixedCommand) -> Result<bool, PortFailure> {
            let FixedCommand::Iptables { family, chain, op } = command else {
                return Err(PortFailure("not a firewall command"));
            };
            let key = (fam(*family), chain.as_str().to_owned());
            match op {
                IptablesOp::List => Ok(self.chains.contains(&key)),
                IptablesOp::CheckAttached => Ok(self.jumps.get(&key).copied().unwrap_or(0) > 0),
                _ => Err(PortFailure("not a read")),
            }
        }

        fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure> {
            let FixedCommand::Iptables { family, chain, op } = command else {
                return Err(PortFailure("not a firewall command"));
            };
            let key = (fam(*family), chain.as_str().to_owned());
            match op {
                IptablesOp::DetachFromOemOut => {
                    let count = self.jumps.entry(key).or_insert(0);
                    *count = count.checked_sub(1).ok_or(PortFailure("no jump"))?;
                    Ok(())
                }
                IptablesOp::Flush => {
                    self.full.remove(&key);
                    Ok(())
                }
                IptablesOp::Delete => {
                    let jumps = self.jumps.get(&key).copied().unwrap_or(0);
                    if jumps > 0 || self.full.contains(&key) || !self.chains.remove(&key) {
                        return Err(PortFailure("chain busy or absent"));
                    }
                    Ok(())
                }
                _ => Err(PortFailure("not a teardown step")),
            }
        }
    }

    #[test]
    fn teardown_all_removes_every_nightjar_chain_of_both_families() -> TestResult {
        let mut tables = AllChains::default();
        for code in [4u8, 6] {
            // The chains of this version and the chains that older module versions made.
            for chain in ManagedChain::cleanup_chains() {
                tables.chains.insert((code, chain.as_str().to_owned()));
                tables.full.insert((code, chain.as_str().to_owned()));
            }
            tables.jumps.insert((code, "njmast_out".to_owned()), 2);
        }
        // IPv6 has no njmast_obs here: a missing chain is skipped.
        tables.chains.remove(&(6, "njmast_obs".to_owned()));
        tables.full.remove(&(6, "njmast_obs".to_owned()));
        let dir = state_dir();
        let mut firewall = TelemetryFirewall::new(tables, &dir);
        firewall.teardown_all()?;
        assert!(firewall.port().chains.is_empty());
        assert!(firewall.port().jumps.values().all(|count| *count == 0));
        let _ = std::fs::remove_dir_all(&dir);
        Ok(())
    }

    fn state_dir() -> PathBuf {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let n = NEXT.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("nj-tel-firewall-{}-{n}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    fn set(uids: &[u32]) -> BTreeSet<u32> {
        uids.iter().copied().collect()
    }

    fn record(dir: &Path) -> BTreeSet<u32> {
        std::fs::read_to_string(dir.join(RECORD_FILE))
            .map(|text| parse_record(&text))
            .unwrap_or_default()
    }

    #[test]
    fn replace_adds_one_reject_rule_per_uid_and_family() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);

        let state = fw.replace(&set(&[A, B]))?;

        assert_eq!(state.uids, set(&[A, B]));
        assert!(state.attached);
        assert_eq!(
            fw.port().rules,
            [(4, A), (4, B), (6, A), (6, B)].into_iter().collect()
        );
        assert_eq!(record(&dir), set(&[A, B]));
        Ok(())
    }

    #[test]
    fn replace_removes_the_rules_of_uids_that_are_no_longer_wanted() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        fw.replace(&set(&[A, B]))?;

        let state = fw.replace(&set(&[B]))?;

        assert_eq!(state.uids, set(&[B]));
        assert_eq!(fw.port().rules, [(4, B), (6, B)].into_iter().collect());
        assert_eq!(record(&dir), set(&[B]));
        Ok(())
    }

    #[test]
    fn a_second_identical_replace_changes_nothing() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        fw.replace(&set(&[A]))?;
        let before = fw.port().changes;

        fw.replace(&set(&[A]))?;

        assert_eq!(fw.port().changes, before);
        Ok(())
    }

    #[test]
    fn only_ipv4_is_changed_when_the_module_made_no_ipv6_chain() -> TestResult {
        let dir = state_dir();
        let tables = FakeTables {
            v6: false,
            ..FakeTables::module()
        };
        let mut fw = TelemetryFirewall::new(tables, &dir);

        fw.replace(&set(&[A]))?;

        assert_eq!(fw.port().rules, [(4, A)].into_iter().collect());
        Ok(())
    }

    #[test]
    fn work_profile_uids_are_accepted() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);

        let state = fw.replace(&set(&[WORK_PROFILE]))?;

        assert_eq!(state.uids, set(&[WORK_PROFILE]));
        Ok(())
    }

    #[test]
    fn system_uids_are_refused_and_nothing_changes() {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);

        for uid in [0, 1000, 1001, 1021, 9999, 20_000, u32::MAX] {
            assert_eq!(
                fw.replace(&set(&[A, uid])),
                Err(TelError::NotAppUid),
                "uid {uid}"
            );
        }
        assert_eq!(fw.port().changes, 0);
        assert!(!dir.join(RECORD_FILE).exists());
    }

    #[test]
    fn too_many_uids_are_refused() {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        let many: BTreeSet<u32> = (10_000..10_129).collect();

        assert_eq!(fw.replace(&many), Err(TelError::TooMany));
        assert_eq!(fw.port().changes, 0);
    }

    fn chain_record(dir: &Path) -> BTreeSet<u8> {
        std::fs::read_to_string(dir.join(CHAIN_FILE))
            .map(|text| parse_chains(&text))
            .unwrap_or_default()
    }

    #[test]
    fn without_the_module_replace_makes_the_chain_and_clear_removes_it() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::default(), &dir);
        assert_eq!(fw.list()?, TelState::default());

        let state = fw.replace(&set(&[A]))?;

        assert_eq!(state.uids, set(&[A]));
        assert!(state.attached);
        assert!(fw.port().v4 && fw.port().v6);
        assert_eq!(fw.port().jumps, [4, 6].into_iter().collect());
        assert_eq!(fw.port().rules, [(4, A), (6, A)].into_iter().collect());
        assert_eq!(chain_record(&dir), [4, 6].into_iter().collect());

        let cleared = fw.clear()?;

        assert!(cleared.uids.is_empty());
        assert!(!cleared.attached);
        assert!(!fw.port().v4 && !fw.port().v6);
        assert!(fw.port().jumps.is_empty());
        assert!(fw.port().rules.is_empty());
        assert!(chain_record(&dir).is_empty());
        Ok(())
    }

    #[test]
    fn when_no_chain_can_be_made_replace_refuses_and_list_is_empty() -> TestResult {
        let dir = state_dir();
        let tables = FakeTables {
            fail_create: true,
            ..FakeTables::default()
        };
        let mut fw = TelemetryFirewall::new(tables, &dir);

        assert_eq!(fw.replace(&set(&[A])), Err(TelError::NeedsModule));
        assert_eq!(fw.list()?, TelState::default());
        assert!(chain_record(&dir).is_empty());
        assert_eq!(fw.port().changes, 0);
        Ok(())
    }

    #[test]
    fn a_chain_that_the_module_made_is_never_removed() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        fw.replace(&set(&[A]))?;

        fw.clear()?;

        assert!(fw.port().v4 && fw.port().v6);
        assert!(chain_record(&dir).is_empty());
        Ok(())
    }

    #[test]
    fn a_lost_jump_is_added_again_at_the_next_replace() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::default(), &dir);
        fw.replace(&set(&[A]))?;
        // netd restarted: the chains and rules are there, the jumps are gone.
        let tables = FakeTables {
            v4: true,
            v6: true,
            rules: fw.port().rules.clone(),
            ..FakeTables::default()
        };
        let mut after = TelemetryFirewall::new(tables, &dir);

        let state = after.replace(&set(&[A]))?;

        assert!(state.attached);
        assert_eq!(after.port().jumps, [4, 6].into_iter().collect());
        Ok(())
    }

    #[test]
    fn clear_removes_a_chain_left_by_a_crash() -> TestResult {
        let dir = state_dir();
        std::fs::create_dir_all(dir.join("firewall"))?;
        std::fs::write(dir.join(CHAIN_FILE), "nj-tel-chain 1\n4\n")?;
        let tables = FakeTables {
            v4: true,
            jumps: [4].into_iter().collect(),
            ..FakeTables::default()
        };
        let mut fw = TelemetryFirewall::new(tables, &dir);

        fw.clear()?;

        assert!(!fw.port().v4);
        assert!(fw.port().jumps.is_empty());
        assert!(chain_record(&dir).is_empty());
        Ok(())
    }

    #[test]
    fn parse_chains_takes_only_family_lines_and_never_panics() {
        assert_eq!(
            parse_chains("nj-tel-chain 1\n4\n 6 \n5\n44\nx\n"),
            [4, 6].into_iter().collect()
        );
        let mut seed: u32 = 0x8765_4321;
        for _ in 0..2_000 {
            let mut bytes = Vec::new();
            for _ in 0..32 {
                seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12_345);
                bytes.push(seed.to_le_bytes().get(2).copied().unwrap_or(0));
            }
            let _ = parse_chains(&String::from_utf8_lossy(&bytes));
        }
    }

    #[test]
    fn clear_removes_every_recorded_rule() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        fw.replace(&set(&[A, B]))?;

        let state = fw.clear()?;

        assert!(state.uids.is_empty());
        assert!(fw.port().rules.is_empty());
        assert!(record(&dir).is_empty());
        Ok(())
    }

    #[test]
    fn clear_without_the_chain_empties_the_record() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        fw.replace(&set(&[A]))?;
        let mut gone = TelemetryFirewall::new(FakeTables::default(), &dir);

        let state = gone.clear()?;

        assert!(state.uids.is_empty());
        assert!(record(&dir).is_empty());
        Ok(())
    }

    #[test]
    fn a_failed_add_keeps_every_uid_with_a_rule_in_the_record() -> TestResult {
        let dir = state_dir();
        let tables = FakeTables {
            fail_uid: Some(B),
            ..FakeTables::module()
        };
        let mut fw = TelemetryFirewall::new(tables, &dir);

        let result = fw.replace(&set(&[A, B]));

        assert!(matches!(result, Err(TelError::Port(_))), "{result:?}");
        assert_eq!(record(&dir), set(&[A]));
        // The rule that took is removed by a clear.
        let mut fw = TelemetryFirewall::new(
            FakeTables {
                rules: fw.port().rules.clone(),
                ..FakeTables::module()
            },
            &dir,
        );
        fw.clear()?;
        assert!(fw.port().rules.is_empty());
        Ok(())
    }

    #[test]
    fn a_change_without_effect_is_a_readback_error() {
        let dir = state_dir();
        let tables = FakeTables {
            no_effect: true,
            ..FakeTables::module()
        };
        let mut fw = TelemetryFirewall::new(tables, &dir);

        assert_eq!(fw.replace(&set(&[A])), Err(TelError::Readback));
        assert!(record(&dir).is_empty());
    }

    #[test]
    fn failed_reads_change_nothing_and_never_panic() {
        let dir = state_dir();
        let tables = FakeTables {
            reads_fail: true,
            ..FakeTables::module()
        };
        let mut fw = TelemetryFirewall::new(tables, &dir);

        // Without a working read the chain counts as absent.
        assert_eq!(fw.replace(&set(&[A])), Err(TelError::NeedsModule));
        assert_eq!(fw.port().changes, 0);
    }

    #[test]
    fn list_reports_only_recorded_rules_that_are_in_force() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        fw.replace(&set(&[A, B]))?;
        // After a reboot the kernel has no rules, but the record still names them.
        let mut rebooted = TelemetryFirewall::new(FakeTables::module(), &dir);

        assert_eq!(rebooted.list()?.uids, BTreeSet::new());
        assert_eq!(fw.list()?.uids, set(&[A, B]));
        Ok(())
    }

    #[test]
    fn after_a_reboot_replace_adds_the_rules_again() -> TestResult {
        let dir = state_dir();
        let mut fw = TelemetryFirewall::new(FakeTables::module(), &dir);
        fw.replace(&set(&[A]))?;
        let mut rebooted = TelemetryFirewall::new(FakeTables::module(), &dir);

        let state = rebooted.replace(&set(&[A]))?;

        assert_eq!(state.uids, set(&[A]));
        assert_eq!(
            rebooted.port().rules,
            [(4, A), (6, A)].into_iter().collect()
        );
        Ok(())
    }

    #[test]
    fn parse_record_skips_bad_lines_and_caps_the_count() {
        let text = "nj-tel-uids 1\n10123\n\nabc\n-5\n1000\n99999999999\n 10456 \n";
        assert_eq!(parse_record(text), set(&[A, B]));
        let long: String = (10_000..12_000).map(|uid| format!("{uid}\n")).collect();
        assert_eq!(parse_record(&long).len(), MAX_RECORD_UIDS);
    }

    #[test]
    fn parse_record_never_panics_on_any_bytes() {
        let mut seed: u32 = 0x1234_5678;
        for _ in 0..2_000 {
            let mut bytes = Vec::new();
            for _ in 0..64 {
                seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12_345);
                bytes.push(seed.to_le_bytes().get(2).copied().unwrap_or(0));
            }
            let text = String::from_utf8_lossy(&bytes);
            let _ = parse_record(&text);
        }
    }
}
