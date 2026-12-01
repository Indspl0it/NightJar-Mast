//! Time-limited downloader exceptions in `njmast_app_allow`.
//!
//! An [`AllowAppDest`] grant opens TCP port 443 from the app uid to each
//! address of one allow-listed host, for at most one hour. Each address gets
//! one RETURN rule at the top of `njmast_app_allow`, before the NFLOG and REJECT
//! tail of the boot module. The table keeps
//! every active grant with its expiry time and removes the rules when they
//! expire. Hosts that are not on the compiled allow-list are refused.

use std::time::{Duration, Instant};

use nj_exec::fields::{AppUid, DestNet, DestPort, FirewallRule, IpAddress, RuleAction, RuleProto};
use nj_exec::runner::Clock;

use super::allowlist::AllowList;
use super::{
    ChainController, FirewallCommand, FirewallSink, ManagedChain, ModuleProbe, RuleChange,
    RulesError,
};

/// Longest time one grant stays open.
pub const MAX_TTL: Duration = Duration::from_secs(3_600);
/// The only port a grant opens.
pub const APP_ALLOW_PORT: u16 = 443;
/// Most addresses in one grant.
pub const MAX_ADDRESSES_PER_GRANT: usize = 16;
/// Most active addresses in the table.
pub const MAX_GRANTS: usize = 64;

/// Open TCP 443 from the app to the addresses of one downloader host.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AllowAppDest {
    /// The host name. It must be on the downloader allow-list.
    pub host: String,
    /// The addresses the app resolved for the host.
    pub ips: Vec<IpAddress>,
    /// How long the exception stays open: more than zero, at most [`MAX_TTL`].
    pub ttl: Duration,
}

/// The result of one grant.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct AllowOutcome {
    /// Addresses that got a new RETURN rule.
    pub added: usize,
    /// Addresses that had a rule already. Their expiry moved to the later time.
    pub extended: usize,
}

/// The result of removing grants.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct RemoveReport {
    /// Rules removed.
    pub removed: usize,
    /// Rules the sink did not remove. Their grants stay in the table, so the
    /// next call tries again.
    pub failed: usize,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Grant {
    addr: IpAddress,
    expires_at: Instant,
}

/// The active downloader exceptions.
#[derive(Debug)]
pub struct AppAllowTable<C> {
    app_uid: AppUid,
    allow: AllowList,
    clock: C,
    grants: Vec<Grant>,
}

impl<C: Clock> AppAllowTable<C> {
    /// A table for the app uid, with the allow-list compiled into the bridge.
    pub fn new(app_uid: AppUid, clock: C) -> Self {
        Self::with_allow_list(app_uid, AllowList::compiled(), clock)
    }

    /// A table with the given allow-list.
    pub fn with_allow_list(app_uid: AppUid, allow: AllowList, clock: C) -> Self {
        Self {
            app_uid,
            allow,
            clock,
            grants: Vec::new(),
        }
    }

    /// Opens TCP 443 from the app to each address until `ttl` has passed.
    ///
    /// The request is checked first: the module is present, the host is on
    /// the allow-list, the time is in range, and every address is a public
    /// unicast address. Then each new address gets one RETURN rule. When a
    /// rule fails, the rules added by this call are removed again and the
    /// table does not change.
    pub fn allow<S: FirewallSink, M: ModuleProbe>(
        &mut self,
        controller: &mut ChainController<S, M>,
        request: &AllowAppDest,
    ) -> Result<AllowOutcome, RulesError> {
        controller.require_module()?;
        if !self.allow.contains(&request.host) {
            log::warn!("refused a downloader exception for a host that is not allow-listed");
            return Err(RulesError::HostNotAllowed);
        }
        if request.ttl.is_zero() || request.ttl > MAX_TTL {
            return Err(RulesError::TtlOutOfRange);
        }
        if request.ips.is_empty() {
            return Err(RulesError::NoAddresses);
        }
        if request.ips.len() > MAX_ADDRESSES_PER_GRANT {
            return Err(RulesError::TooManyAddresses(request.ips.len()));
        }
        let mut addrs: Vec<IpAddress> = Vec::with_capacity(request.ips.len());
        for addr in &request.ips {
            if !is_public_unicast(*addr) {
                return Err(RulesError::AddressNotPublic);
            }
            if !addrs.contains(addr) {
                addrs.push(*addr);
            }
        }
        let expires_at = self
            .clock
            .now()
            .checked_add(request.ttl)
            .ok_or(RulesError::TtlOutOfRange)?;
        let (known, new): (Vec<IpAddress>, Vec<IpAddress>) = addrs
            .into_iter()
            .partition(|addr| self.position(*addr).is_some());
        if self.grants.len().saturating_add(new.len()) > MAX_GRANTS {
            return Err(RulesError::TooManyGrants);
        }

        let mut added: Vec<IpAddress> = Vec::with_capacity(new.len());
        for addr in &new {
            match controller.apply(&self.command(*addr, RuleChange::Add)?) {
                Ok(()) => added.push(*addr),
                Err(error) => {
                    self.roll_back(controller, &added);
                    return Err(error);
                }
            }
        }

        for addr in &known {
            if let Some(grant) = self.grants.iter_mut().find(|grant| grant.addr == *addr)
                && grant.expires_at < expires_at
            {
                grant.expires_at = expires_at;
            }
        }
        for addr in &added {
            self.grants.push(Grant {
                addr: *addr,
                expires_at,
            });
        }
        log::info!(
            "downloader exception: {} new and {} extended addresses",
            added.len(),
            known.len()
        );
        Ok(AllowOutcome {
            added: added.len(),
            extended: known.len(),
        })
    }

    /// Removes the rules of every grant whose time has passed.
    pub fn expire<S: FirewallSink, M: ModuleProbe>(
        &mut self,
        controller: &mut ChainController<S, M>,
    ) -> Result<RemoveReport, RulesError> {
        let now = self.clock.now();
        self.remove_where(controller, |grant| grant.expires_at <= now)
    }

    /// Removes the rules of every grant, for example when the downloader stops.
    pub fn revoke_all<S: FirewallSink, M: ModuleProbe>(
        &mut self,
        controller: &mut ChainController<S, M>,
    ) -> Result<RemoveReport, RulesError> {
        self.remove_where(controller, |_| true)
    }

    /// The earliest expiry time, or `None` when no grant is active. The
    /// caller runs [`AppAllowTable::expire`] at that time.
    pub fn next_expiry(&self) -> Option<Instant> {
        self.grants.iter().map(|grant| grant.expires_at).min()
    }

    /// The active addresses and their expiry times.
    pub fn grants(&self) -> Vec<(IpAddress, Instant)> {
        self.grants
            .iter()
            .map(|grant| (grant.addr, grant.expires_at))
            .collect()
    }

    fn position(&self, addr: IpAddress) -> Option<usize> {
        self.grants.iter().position(|grant| grant.addr == addr)
    }

    fn rule(&self, addr: IpAddress) -> Result<FirewallRule, RulesError> {
        let port = DestPort::new(APP_ALLOW_PORT)?;
        let rule = FirewallRule::new(
            Some(self.app_uid),
            RuleProto::Tcp,
            Some(DestNet::host(addr)),
            Some(port),
            // RETURN, never ACCEPT: oem_out comes before the netd accounting and firewall
            // chains, and an ACCEPT here would skip them.
            RuleAction::Return,
        )?;
        Ok(rule)
    }

    fn command(&self, addr: IpAddress, change: RuleChange) -> Result<FirewallCommand, RulesError> {
        Ok(FirewallCommand {
            chain: ManagedChain::AppAllow,
            family: addr.family(),
            change,
            rule: self.rule(addr)?,
        })
    }

    /// Removes the rules added by a failed grant. A rule that cannot be
    /// removed is logged; the restore-all run flushes the chain.
    fn roll_back<S: FirewallSink, M: ModuleProbe>(
        &self,
        controller: &mut ChainController<S, M>,
        added: &[IpAddress],
    ) {
        for addr in added.iter().rev() {
            let removed = self
                .command(*addr, RuleChange::Remove)
                .and_then(|command| controller.apply(&command));
            if let Err(error) = removed {
                log::error!("could not undo a downloader exception of a failed grant: {error}");
            }
        }
    }

    fn remove_where<S: FirewallSink, M: ModuleProbe>(
        &mut self,
        controller: &mut ChainController<S, M>,
        due: impl Fn(&Grant) -> bool,
    ) -> Result<RemoveReport, RulesError> {
        controller.require_module()?;
        let mut report = RemoveReport::default();
        let mut kept: Vec<Grant> = Vec::with_capacity(self.grants.len());
        for grant in std::mem::take(&mut self.grants) {
            if !due(&grant) {
                kept.push(grant);
                continue;
            }
            let removed = self
                .command(grant.addr, RuleChange::Remove)
                .and_then(|command| controller.apply(&command));
            match removed {
                Ok(()) => report.removed = report.removed.saturating_add(1),
                Err(error) => {
                    log::warn!("could not remove a downloader exception, will retry: {error}");
                    report.failed = report.failed.saturating_add(1);
                    kept.push(grant);
                }
            }
        }
        self.grants = kept;
        Ok(report)
    }
}

/// True for an address a public server can have. Refuses unspecified,
/// loopback, private, shared, link-local, multicast and reserved IPv4
/// ranges, and the unspecified, loopback, IPv4-mapped, unique local,
/// link-local and multicast IPv6 ranges.
pub fn is_public_unicast(addr: IpAddress) -> bool {
    match addr {
        IpAddress::V4([a, b, _, _]) => {
            !(a == 0
                || a == 10
                || a == 127
                || a >= 224
                || (a == 169 && b == 254)
                || (a == 172 && (16..=31).contains(&b))
                || (a == 192 && b == 168)
                || (a == 100 && (64..=127).contains(&b)))
        }
        IpAddress::V6([g0, g1, g2, g3, g4, g5, g6, g7]) => {
            let leading_zero = g0 == 0 && g1 == 0 && g2 == 0 && g3 == 0 && g4 == 0;
            let unspecified_or_loopback = leading_zero && g5 == 0 && g6 == 0 && g7 <= 1;
            let v4_mapped = leading_zero && g5 == 0xffff;
            let unique_local = (g0 & 0xfe00) == 0xfc00;
            let link_local = (g0 & 0xffc0) == 0xfe80;
            let multicast = (g0 & 0xff00) == 0xff00;
            !(unspecified_or_loopback || v4_mapped || unique_local || link_local || multicast)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn public_addresses_pass_and_local_ones_do_not() {
        for good in [
            IpAddress::V4([8, 8, 8, 8]),
            IpAddress::V4([192, 0, 2, 1]),
            IpAddress::V4([172, 32, 0, 1]),
            IpAddress::V4([100, 128, 0, 1]),
            IpAddress::V6([0x2001, 0xdb8, 0, 0, 0, 0, 0, 1]),
        ] {
            assert!(is_public_unicast(good), "{good}");
        }
        for bad in [
            IpAddress::V4([0, 0, 0, 0]),
            IpAddress::V4([10, 1, 2, 3]),
            IpAddress::V4([127, 0, 0, 1]),
            IpAddress::V4([169, 254, 1, 1]),
            IpAddress::V4([172, 16, 0, 1]),
            IpAddress::V4([172, 31, 255, 255]),
            IpAddress::V4([192, 168, 1, 1]),
            IpAddress::V4([100, 64, 0, 1]),
            IpAddress::V4([224, 0, 0, 1]),
            IpAddress::V4([255, 255, 255, 255]),
            IpAddress::V6([0, 0, 0, 0, 0, 0, 0, 0]),
            IpAddress::V6([0, 0, 0, 0, 0, 0, 0, 1]),
            IpAddress::V6([0, 0, 0, 0, 0, 0xffff, 0x0808, 0x0808]),
            IpAddress::V6([0xfd00, 0, 0, 0, 0, 0, 0, 1]),
            IpAddress::V6([0xfe80, 0, 0, 0, 0, 0, 0, 1]),
            IpAddress::V6([0xff02, 0, 0, 0, 0, 0, 0, 1]),
        ] {
            assert!(!is_public_unicast(bad), "{bad}");
        }
    }
}
