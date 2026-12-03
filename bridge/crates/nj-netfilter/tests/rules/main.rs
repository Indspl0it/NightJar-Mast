//! The chain command builder with a fake guarded writer.
//!
//! The fake sink records every fixed command instead of running it, and can
//! fail a chosen command. The fake module probe says whether the boot module
//! is installed.

use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::{Duration, Instant};

use nj_exec::command::{FixedCommand, IpFamily, IptablesOp};
use nj_exec::error::FieldError;
use nj_exec::fields::{
    AppUid, DestNet, DestPort, FirewallRule, IpAddress, NjChain, RuleAction, RuleProto,
};
use nj_exec::runner::Clock;
use nj_netfilter::nflog::NflogGroups;
use nj_netfilter::rules::allowlist::{AllowList, AllowListError};
use nj_netfilter::rules::app_allow::{
    AllowAppDest, AllowOutcome, AppAllowTable, MAX_ADDRESSES_PER_GRANT, MAX_TTL, RemoveReport,
};
use nj_netfilter::rules::{
    ChainController, FirewallCommand, FirewallSink, ManagedChain, ModuleProbe,
    NFLOG_GROUP_APP_REJECT, NFLOG_GROUP_OBSERVE, RuleChange, RulesError, SinkError,
};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const TILES: &str = "regions.nightjar-mast.invalid";
const APP_UID: u32 = 10_321;

#[derive(Default)]
struct FakeSink {
    applied: Rc<RefCell<Vec<FixedCommand>>>,
    /// Calls (counted from 0) that fail.
    fail_calls: Vec<usize>,
    calls: usize,
}

impl FirewallSink for FakeSink {
    fn apply(&mut self, command: &FixedCommand) -> Result<(), SinkError> {
        let call = self.calls;
        self.calls = self.calls.saturating_add(1);
        if self.fail_calls.contains(&call) {
            return Err(SinkError::CommandFailed);
        }
        self.applied.borrow_mut().push(command.clone());
        Ok(())
    }
}

struct Module(bool);

impl ModuleProbe for Module {
    fn module_present(&self) -> bool {
        self.0
    }
}

#[derive(Clone)]
struct FakeClock {
    start: Instant,
    offset: Rc<Cell<Duration>>,
}

impl FakeClock {
    fn new() -> Self {
        Self {
            start: Instant::now(),
            offset: Rc::new(Cell::new(Duration::ZERO)),
        }
    }

    fn advance(&self, by: Duration) {
        self.offset.set(self.offset.get().saturating_add(by));
    }
}

impl Clock for FakeClock {
    fn now(&self) -> Instant {
        self.start
            .checked_add(self.offset.get())
            .unwrap_or(self.start)
    }

    fn sleep(&self, duration: Duration) {
        self.advance(duration);
    }
}

fn controller(
    module: bool,
    fail_calls: Vec<usize>,
) -> (
    ChainController<FakeSink, Module>,
    Rc<RefCell<Vec<FixedCommand>>>,
) {
    let applied = Rc::new(RefCell::new(Vec::new()));
    let sink = FakeSink {
        applied: Rc::clone(&applied),
        fail_calls,
        calls: 0,
    };
    (ChainController::new(sink, Module(module)), applied)
}

fn app_uid() -> Result<AppUid, FieldError> {
    AppUid::new(APP_UID)
}

fn https_rule(addr: IpAddress, action: RuleAction) -> Result<FirewallRule, FieldError> {
    FirewallRule::new(
        Some(app_uid()?),
        RuleProto::Tcp,
        Some(DestNet::host(addr)),
        Some(DestPort::new(443)?),
        action,
    )
}

/// The rule of a downloader grant: RETURN, so the packet still passes the netd chains.
fn https_pass(addr: IpAddress) -> Result<FirewallRule, FieldError> {
    https_rule(addr, RuleAction::Return)
}

fn app_allow(family: IpFamily, op: IptablesOp) -> Result<FixedCommand, FieldError> {
    Ok(FixedCommand::Iptables {
        family,
        chain: NjChain::new("njmast_app_allow")?,
        op,
    })
}

const V4_A: IpAddress = IpAddress::V4([192, 0, 2, 10]);
const V4_B: IpAddress = IpAddress::V4([198, 51, 100, 20]);
const V6_A: IpAddress = IpAddress::V6([0x2001, 0xdb8, 0, 0, 0, 0, 0, 0x30]);

fn grant(host: &str, ips: Vec<IpAddress>, ttl: Duration) -> AllowAppDest {
    AllowAppDest {
        host: host.to_owned(),
        ips,
        ttl,
    }
}

// Rule changes only in the four NightJar chains, through `iptables -w` and `ip6tables -w`.

#[test]
fn only_the_four_nightjar_chains_are_managed() -> TestResult {
    let names: Vec<&str> = ManagedChain::ALL.iter().map(|chain| chain.name()).collect();
    assert_eq!(
        names,
        ["njmast_out", "njmast_app_allow", "njmast_obs", "njmast_tel"]
    );
    for chain in ManagedChain::ALL {
        assert_eq!(ManagedChain::from_name(chain.name()), Some(chain));
        assert_eq!(chain.chain()?.as_str(), chain.name());
    }
    for other in ["oem_out", "OUTPUT", "nj_other", "fw_OUTPUT", "", "NJ_OUT"] {
        assert_eq!(ManagedChain::from_name(other), None, "{other}");
    }
    Ok(())
}

#[test]
fn add_and_remove_build_append_and_delete_commands() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let reject = FirewallRule::new(
        Some(app_uid()?),
        RuleProto::Udp,
        Some(DestNet::new(V4_A, 24)?),
        Some(DestPort::new(53)?),
        RuleAction::Reject,
    )?;
    let v6_drop = FirewallRule::new(
        None,
        RuleProto::Tcp,
        Some(DestNet::new(V6_A, 64)?),
        Some(DestPort::new(8443)?),
        RuleAction::Drop,
    )?;
    let commands = [
        FirewallCommand {
            chain: ManagedChain::Tel,
            family: IpFamily::V4,
            change: RuleChange::Add,
            rule: reject,
        },
        FirewallCommand {
            chain: ManagedChain::Out,
            family: IpFamily::V6,
            change: RuleChange::Add,
            rule: v6_drop,
        },
        FirewallCommand {
            chain: ManagedChain::Tel,
            family: IpFamily::V4,
            change: RuleChange::Remove,
            rule: reject,
        },
    ];
    for command in &commands {
        controller.execute(command)?;
    }
    let expected = vec![
        FixedCommand::Iptables {
            family: IpFamily::V4,
            chain: NjChain::new("njmast_tel")?,
            op: IptablesOp::AppendRule { rule: reject },
        },
        FixedCommand::Iptables {
            family: IpFamily::V6,
            chain: NjChain::new("njmast_out")?,
            op: IptablesOp::AppendRule { rule: v6_drop },
        },
        FixedCommand::Iptables {
            family: IpFamily::V4,
            chain: NjChain::new("njmast_tel")?,
            op: IptablesOp::DeleteRule { rule: reject },
        },
    ];
    assert_eq!(*applied.borrow(), expected);
    // Every command changes device state, so only the writer path runs it.
    for command in applied.borrow().iter() {
        assert_eq!(command.effect(), nj_exec::command::Effect::Mutating);
    }
    Ok(())
}

#[test]
fn nflog_targets_use_only_the_nightjar_groups() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    for group in [NFLOG_GROUP_OBSERVE, NFLOG_GROUP_APP_REJECT] {
        let rule = FirewallRule::new(
            None,
            RuleProto::Any,
            None,
            None,
            RuleAction::Nflog { group },
        )?;
        controller.execute(&FirewallCommand {
            chain: ManagedChain::Obs,
            family: IpFamily::V4,
            change: RuleChange::Add,
            rule,
        })?;
    }
    for group in [0, 40, 43, u16::MAX] {
        let rule = FirewallRule::new(
            None,
            RuleProto::Any,
            None,
            None,
            RuleAction::Nflog { group },
        )?;
        let result = controller.execute(&FirewallCommand {
            chain: ManagedChain::Obs,
            family: IpFamily::V4,
            change: RuleChange::Add,
            rule,
        });
        assert_eq!(result, Err(RulesError::NflogGroupNotAllowed(group)));
    }
    assert_eq!(applied.borrow().len(), 2);
    Ok(())
}

#[test]
fn nflog_targets_follow_the_groups_of_the_profile() -> TestResult {
    let groups = NflogGroups {
        observe: 51,
        reject: 52,
    };
    let command = |group| -> Result<FirewallCommand, Box<dyn std::error::Error>> {
        Ok(FirewallCommand {
            chain: ManagedChain::Obs,
            family: IpFamily::V4,
            change: RuleChange::Add,
            rule: FirewallRule::new(
                None,
                RuleProto::Any,
                None,
                None,
                RuleAction::Nflog { group },
            )?,
        })
    };
    for group in [51, 52] {
        assert!(command(group)?.to_fixed_with(groups).is_ok());
    }
    // The generic groups are refused when the profile names others, and the reverse.
    for group in [NFLOG_GROUP_OBSERVE, NFLOG_GROUP_APP_REJECT] {
        assert_eq!(
            command(group)?.to_fixed_with(groups),
            Err(RulesError::NflogGroupNotAllowed(group))
        );
    }
    assert_eq!(
        command(51)?.to_fixed(),
        Err(RulesError::NflogGroupNotAllowed(51))
    );
    Ok(())
}

#[test]
fn the_controller_follows_the_groups_it_is_given() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    controller.set_groups(NflogGroups {
        observe: 51,
        reject: 52,
    });
    let nflog = |group| -> Result<FirewallCommand, Box<dyn std::error::Error>> {
        Ok(FirewallCommand {
            chain: ManagedChain::Obs,
            family: IpFamily::V4,
            change: RuleChange::Add,
            rule: FirewallRule::new(
                None,
                RuleProto::Any,
                None,
                None,
                RuleAction::Nflog { group },
            )?,
        })
    };
    controller.execute(&nflog(51)?)?;
    assert_eq!(
        controller.execute(&nflog(NFLOG_GROUP_OBSERVE)?),
        Err(RulesError::NflogGroupNotAllowed(NFLOG_GROUP_OBSERVE))
    );
    assert_eq!(applied.borrow().len(), 1);
    Ok(())
}

#[test]
fn a_rule_address_of_the_other_family_is_refused() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let rule = FirewallRule::new(
        None,
        RuleProto::Any,
        Some(DestNet::host(V4_A)),
        None,
        RuleAction::Drop,
    )?;
    let result = controller.execute(&FirewallCommand {
        chain: ManagedChain::Out,
        family: IpFamily::V6,
        change: RuleChange::Add,
        rule,
    });
    assert_eq!(
        result,
        Err(RulesError::Field(FieldError::AddressFamilyMismatch))
    );
    assert!(applied.borrow().is_empty());
    Ok(())
}

#[test]
fn pass_rules_in_the_downloader_chain_need_a_host_grant() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    for action in [RuleAction::Accept, RuleAction::Return] {
        let add = FirewallCommand {
            chain: ManagedChain::AppAllow,
            family: IpFamily::V4,
            change: RuleChange::Add,
            rule: https_rule(V4_A, action)?,
        };
        assert_eq!(
            controller.execute(&add),
            Err(RulesError::AppAllowNeedsGrant)
        );
    }
    let rule = https_pass(V4_A)?;
    assert!(applied.borrow().is_empty());
    // Removing a rule from the chain is always allowed.
    controller.execute(&FirewallCommand {
        chain: ManagedChain::AppAllow,
        family: IpFamily::V4,
        change: RuleChange::Remove,
        rule,
    })?;
    assert_eq!(applied.borrow().len(), 1);
    Ok(())
}

#[test]
fn a_sink_failure_comes_back_as_an_error() -> TestResult {
    let (mut controller, applied) = controller(true, vec![0]);
    let rule = FirewallRule::new(None, RuleProto::Any, None, None, RuleAction::Reject)?;
    let result = controller.execute(&FirewallCommand {
        chain: ManagedChain::Out,
        family: IpFamily::V4,
        change: RuleChange::Add,
        rule,
    });
    assert_eq!(result, Err(RulesError::Sink(SinkError::CommandFailed)));
    assert!(applied.borrow().is_empty());
    Ok(())
}

// Downloader exceptions: per-address RETURN on top of the chain for TCP 443, only for allow-listed hosts, at most 1 h.

#[test]
fn an_allowed_host_gets_one_pass_rule_per_address_on_top_of_the_chain() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let clock = FakeClock::new();
    let mut table = AppAllowTable::new(app_uid()?, clock.clone());
    let outcome = table.allow(
        &mut controller,
        &grant(TILES, vec![V4_A, V6_A, V4_A], Duration::from_secs(600)),
    )?;
    assert_eq!(
        outcome,
        AllowOutcome {
            added: 2,
            extended: 0
        }
    );
    assert_eq!(
        *applied.borrow(),
        vec![
            app_allow(
                IpFamily::V4,
                IptablesOp::InsertRule {
                    rule: https_pass(V4_A)?
                }
            )?,
            app_allow(
                IpFamily::V6,
                IptablesOp::InsertRule {
                    rule: https_pass(V6_A)?
                }
            )?,
        ]
    );
    let expires = clock
        .now()
        .checked_add(Duration::from_secs(600))
        .ok_or("time")?;
    assert_eq!(table.grants(), vec![(V4_A, expires), (V6_A, expires)]);
    assert_eq!(table.next_expiry(), Some(expires));
    Ok(())
}

#[test]
fn hosts_off_the_allow_list_are_refused() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let mut table = AppAllowTable::new(app_uid()?, FakeClock::new());
    for host in [
        "evil.example",
        "cdn.regions.nightjar-mast.invalid",
        "regions.nightjar-mast.invalid.example",
        "regions.nightjar-mast",
        "tiles.openfreemap.org",
        "packs.nightjar-data.invalid",
        "",
    ] {
        assert_eq!(
            table.allow(&mut controller, &grant(host, vec![V4_A], MAX_TTL)),
            Err(RulesError::HostNotAllowed),
            "{host}"
        );
    }
    assert!(applied.borrow().is_empty());
    // Case and one trailing dot do not matter.
    table.allow(
        &mut controller,
        &grant("REGIONS.NightJar-Mast.invalid.", vec![V4_A], MAX_TTL),
    )?;
    assert_eq!(applied.borrow().len(), 1);
    Ok(())
}

#[test]
fn the_grant_time_is_more_than_zero_and_at_most_one_hour() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let mut table = AppAllowTable::new(app_uid()?, FakeClock::new());
    for ttl in [
        Duration::ZERO,
        MAX_TTL.saturating_add(Duration::from_nanos(1)),
        Duration::from_secs(86_400),
    ] {
        assert_eq!(
            table.allow(&mut controller, &grant(TILES, vec![V4_A], ttl)),
            Err(RulesError::TtlOutOfRange)
        );
    }
    assert!(applied.borrow().is_empty());
    assert_eq!(MAX_TTL, Duration::from_secs(3_600));
    table.allow(&mut controller, &grant(TILES, vec![V4_A], MAX_TTL))?;
    table.allow(
        &mut controller,
        &grant(TILES, vec![V4_B], Duration::from_nanos(1)),
    )?;
    assert_eq!(applied.borrow().len(), 2);
    Ok(())
}

#[test]
fn bad_address_lists_are_refused() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let mut table = AppAllowTable::new(app_uid()?, FakeClock::new());
    assert_eq!(
        table.allow(&mut controller, &grant(TILES, vec![], MAX_TTL)),
        Err(RulesError::NoAddresses)
    );
    let too_many: Vec<IpAddress> = (0..=MAX_ADDRESSES_PER_GRANT)
        .filter_map(|n| u8::try_from(n).ok())
        .map(|n| IpAddress::V4([192, 0, 2, n]))
        .collect();
    let count = too_many.len();
    assert_eq!(
        table.allow(&mut controller, &grant(TILES, too_many, MAX_TTL)),
        Err(RulesError::TooManyAddresses(count))
    );
    for local in [
        IpAddress::V4([10, 0, 0, 1]),
        IpAddress::V4([127, 0, 0, 1]),
        IpAddress::V4([192, 168, 1, 1]),
        IpAddress::V6([0xfe80, 0, 0, 0, 0, 0, 0, 1]),
    ] {
        // One local address refuses the whole grant.
        assert_eq!(
            table.allow(&mut controller, &grant(TILES, vec![V4_A, local], MAX_TTL)),
            Err(RulesError::AddressNotPublic)
        );
    }
    assert!(applied.borrow().is_empty());
    assert!(table.grants().is_empty());
    Ok(())
}

#[test]
fn rules_are_removed_when_their_time_has_passed() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let clock = FakeClock::new();
    let mut table = AppAllowTable::new(app_uid()?, clock.clone());
    table.allow(
        &mut controller,
        &grant(TILES, vec![V4_A], Duration::from_secs(60)),
    )?;
    table.allow(
        &mut controller,
        &grant(TILES, vec![V4_B], Duration::from_secs(120)),
    )?;
    applied.borrow_mut().clear();

    clock.advance(Duration::from_secs(59));
    assert_eq!(table.expire(&mut controller)?, RemoveReport::default());
    assert!(applied.borrow().is_empty());

    clock.advance(Duration::from_secs(1));
    assert_eq!(
        table.expire(&mut controller)?,
        RemoveReport {
            removed: 1,
            failed: 0
        }
    );
    assert_eq!(
        *applied.borrow(),
        vec![app_allow(
            IpFamily::V4,
            IptablesOp::DeleteRule {
                rule: https_pass(V4_A)?
            }
        )?]
    );
    assert_eq!(table.grants().len(), 1);

    clock.advance(Duration::from_secs(60));
    assert_eq!(table.expire(&mut controller)?.removed, 1);
    assert!(table.grants().is_empty());
    assert_eq!(table.next_expiry(), None);
    Ok(())
}

#[test]
fn a_repeated_grant_extends_the_time_without_a_second_rule() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let clock = FakeClock::new();
    let mut table = AppAllowTable::new(app_uid()?, clock.clone());
    table.allow(
        &mut controller,
        &grant(TILES, vec![V4_A], Duration::from_secs(60)),
    )?;
    clock.advance(Duration::from_secs(30));
    let outcome = table.allow(
        &mut controller,
        &grant(TILES, vec![V4_A, V4_B], Duration::from_secs(60)),
    )?;
    assert_eq!(
        outcome,
        AllowOutcome {
            added: 1,
            extended: 1
        }
    );
    assert_eq!(applied.borrow().len(), 2);
    // A shorter repeated grant does not cut the earlier time.
    table.allow(
        &mut controller,
        &grant(TILES, vec![V4_A], Duration::from_secs(1)),
    )?;
    clock.advance(Duration::from_secs(59));
    assert_eq!(table.expire(&mut controller)?.removed, 0);
    clock.advance(Duration::from_secs(1));
    assert_eq!(table.expire(&mut controller)?.removed, 2);
    Ok(())
}

#[test]
fn a_failed_rule_rolls_back_the_rules_of_the_same_grant() -> TestResult {
    // Call 0 adds V4_A, call 1 (V4_B) fails, call 2 removes V4_A again.
    let (mut controller, applied) = controller(true, vec![1]);
    let mut table = AppAllowTable::new(app_uid()?, FakeClock::new());
    let result = table.allow(&mut controller, &grant(TILES, vec![V4_A, V4_B], MAX_TTL));
    assert_eq!(result, Err(RulesError::Sink(SinkError::CommandFailed)));
    assert_eq!(
        *applied.borrow(),
        vec![
            app_allow(
                IpFamily::V4,
                IptablesOp::InsertRule {
                    rule: https_pass(V4_A)?
                }
            )?,
            app_allow(
                IpFamily::V4,
                IptablesOp::DeleteRule {
                    rule: https_pass(V4_A)?
                }
            )?,
        ]
    );
    assert!(table.grants().is_empty());
    Ok(())
}

#[test]
fn a_failed_removal_stays_for_the_next_try() -> TestResult {
    // Call 0 adds, call 1 (the first removal) fails, call 2 removes.
    let (mut controller, _applied) = controller(true, vec![1]);
    let clock = FakeClock::new();
    let mut table = AppAllowTable::new(app_uid()?, clock.clone());
    table.allow(
        &mut controller,
        &grant(TILES, vec![V4_A], Duration::from_secs(5)),
    )?;
    clock.advance(Duration::from_secs(5));
    assert_eq!(
        table.expire(&mut controller)?,
        RemoveReport {
            removed: 0,
            failed: 1
        }
    );
    assert_eq!(table.grants().len(), 1);
    assert_eq!(table.expire(&mut controller)?.removed, 1);
    assert!(table.grants().is_empty());
    Ok(())
}

#[test]
fn revoke_all_removes_every_grant() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let mut table = AppAllowTable::new(app_uid()?, FakeClock::new());
    table.allow(&mut controller, &grant(TILES, vec![V4_A, V6_A], MAX_TTL))?;
    assert_eq!(table.revoke_all(&mut controller)?.removed, 2);
    assert_eq!(applied.borrow().len(), 4);
    assert!(table.grants().is_empty());
    Ok(())
}

// Without the boot module every firewall command fails with NeedsModule.

#[test]
fn without_the_module_every_command_fails_with_needs_module() -> TestResult {
    let (mut controller, applied) = controller(false, vec![]);
    let rule = FirewallRule::new(None, RuleProto::Any, None, None, RuleAction::Reject)?;
    for chain in ManagedChain::ALL {
        for change in [RuleChange::Add, RuleChange::Remove] {
            let result = controller.execute(&FirewallCommand {
                chain,
                family: IpFamily::V4,
                change,
                rule,
            });
            assert_eq!(result, Err(RulesError::NeedsModule));
        }
    }
    let mut table = AppAllowTable::new(app_uid()?, FakeClock::new());
    assert_eq!(
        table.allow(&mut controller, &grant(TILES, vec![V4_A], MAX_TTL)),
        Err(RulesError::NeedsModule)
    );
    assert_eq!(table.expire(&mut controller), Err(RulesError::NeedsModule));
    assert_eq!(
        table.revoke_all(&mut controller),
        Err(RulesError::NeedsModule)
    );
    assert!(applied.borrow().is_empty());
    Ok(())
}

// The allow-list compiled into the bridge.

#[test]
fn the_compiled_allow_list_holds_only_the_map_hosts() {
    let list = AllowList::compiled();
    assert!(list.contains("regions.nightjar-mast.invalid"));
    // The tile host of the old map download is gone.
    assert!(!list.contains("tiles.openfreemap.org"));
    // City packs are removed: no pack host.
    assert!(!list.contains("packs.nightjar-data.invalid"));
    assert_eq!(list.hosts().len(), 1);
    assert!(nj_netfilter::rules::allowlist::ALLOWLIST_JSON.contains("\"hosts\""));
}

#[test]
fn a_bad_allow_list_file_is_refused() {
    let cases = [
        ("not json", AllowListError::Json),
        (r#"{"hosts": [{"host": "a.b"}]}"#, AllowListError::Schema),
        (
            r#"{"schema": 2, "hosts": [{"host": "a.b"}]}"#,
            AllowListError::Schema,
        ),
        (
            r#"{"schema": "1", "hosts": [{"host": "a.b"}]}"#,
            AllowListError::Schema,
        ),
        (r#"{"schema": 1}"#, AllowListError::Hosts),
        (r#"{"schema": 1, "hosts": []}"#, AllowListError::Hosts),
        (
            r#"{"schema": 1, "hosts": [{"name": "a.b"}]}"#,
            AllowListError::Hosts,
        ),
        (
            r#"{"schema": 1, "hosts": [{"host": "a b"}]}"#,
            AllowListError::HostName,
        ),
        (
            r#"{"schema": 1, "hosts": [{"host": "a..b"}]}"#,
            AllowListError::HostName,
        ),
    ];
    for (text, error) in cases {
        assert_eq!(AllowList::parse(text), Err(error), "{text}");
    }
}

#[test]
fn a_table_with_an_empty_list_refuses_every_host() -> TestResult {
    let (mut controller, applied) = controller(true, vec![]);
    let mut table =
        AppAllowTable::with_allow_list(app_uid()?, AllowList::default(), FakeClock::new());
    assert_eq!(
        table.allow(&mut controller, &grant(TILES, vec![V4_A], MAX_TTL)),
        Err(RulesError::HostNotAllowed)
    );
    assert!(applied.borrow().is_empty());
    Ok(())
}
