//! The chain command builder: typed rule changes in the two NightJar chains, and the list
//! of chains that the clean-up removes.

use nj_exec::command::{Effect, FixedCommand, IpFamily, IptablesOp};
use nj_exec::error::FieldError;
use nj_exec::fields::{
    AppUid, DestNet, DestPort, FirewallRule, IpAddress, NjChain, RuleAction, RuleProto,
};
use nj_netfilter::rules::{FirewallCommand, ManagedChain, RuleChange, RulesError};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const APP_UID: u32 = 10_321;
const V4_A: IpAddress = IpAddress::V4([192, 0, 2, 10]);
const V6_A: IpAddress = IpAddress::V6([0x2001, 0xdb8, 0, 0, 0, 0, 0, 0x30]);

fn app_uid() -> Result<AppUid, FieldError> {
    AppUid::new(APP_UID)
}

#[test]
fn only_the_two_nightjar_chains_take_rules() -> TestResult {
    let names: Vec<&str> = ManagedChain::ALL.iter().map(|chain| chain.name()).collect();
    assert_eq!(names, ["njmast_out", "njmast_tel"]);
    for chain in ManagedChain::ALL {
        assert_eq!(ManagedChain::from_name(chain.name()), Some(chain));
        assert_eq!(chain.chain()?.as_str(), chain.name());
    }
    for other in [
        "oem_out",
        "OUTPUT",
        "nj_other",
        "fw_OUTPUT",
        "",
        "NJ_OUT",
        // The chains of older boot modules take no rules any more.
        "njmast_app_allow",
        "njmast_obs",
    ] {
        assert_eq!(ManagedChain::from_name(other), None, "{other}");
    }
    Ok(())
}

#[test]
fn the_clean_up_lists_the_managed_chains_and_the_chains_of_older_modules() {
    let names: Vec<String> = ManagedChain::cleanup_chains()
        .iter()
        .map(|chain| chain.as_str().to_owned())
        .collect();
    assert_eq!(
        names,
        ["njmast_out", "njmast_tel", "njmast_app_allow", "njmast_obs"]
    );
    assert_eq!(
        ManagedChain::LEGACY_NAMES,
        ["njmast_app_allow", "njmast_obs"]
    );
}

#[test]
fn add_and_remove_build_append_and_delete_commands() -> TestResult {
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
    let built = commands
        .iter()
        .map(FirewallCommand::to_fixed)
        .collect::<Result<Vec<_>, _>>()?;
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
    assert_eq!(built, expected);
    // Every command changes device state, so only the writer path runs it.
    for command in &built {
        assert_eq!(command.effect(), Effect::Mutating);
    }
    Ok(())
}

#[test]
fn a_rule_without_an_address_fits_both_families() -> TestResult {
    let rule = FirewallRule::new(
        Some(app_uid()?),
        RuleProto::Any,
        None,
        None,
        RuleAction::Reject,
    )?;
    for family in [IpFamily::V4, IpFamily::V6] {
        let command = FirewallCommand {
            chain: ManagedChain::Tel,
            family,
            change: RuleChange::Add,
            rule,
        };
        assert_eq!(
            command.to_fixed()?,
            FixedCommand::Iptables {
                family,
                chain: NjChain::new("njmast_tel")?,
                op: IptablesOp::AppendRule { rule },
            }
        );
    }
    Ok(())
}

#[test]
fn a_rule_address_of_the_other_family_is_refused() -> TestResult {
    let v4_rule = FirewallRule::new(
        None,
        RuleProto::Any,
        Some(DestNet::host(V4_A)),
        None,
        RuleAction::Drop,
    )?;
    let v6_rule = FirewallRule::new(
        None,
        RuleProto::Any,
        Some(DestNet::host(V6_A)),
        None,
        RuleAction::Drop,
    )?;
    for (family, rule) in [(IpFamily::V6, v4_rule), (IpFamily::V4, v6_rule)] {
        for change in [RuleChange::Add, RuleChange::Remove] {
            let result = FirewallCommand {
                chain: ManagedChain::Out,
                family,
                change,
                rule,
            }
            .to_fixed();
            assert_eq!(
                result,
                Err(RulesError::Field(FieldError::AddressFamilyMismatch))
            );
        }
    }
    Ok(())
}
