//! Typed firewall rules with the fake exec backend: the rule check runs on
//! the plain path, rule changes need the writer path, and a rule address of
//! the other family never starts a process.

mod common;

use common::{FakeBackend, FakeClock, Script};
use nj_exec::fields::{DestNet, DestPort, FirewallRule, IpAddress, RuleAction, RuleProto};
use nj_exec::{
    AppUid, ExecError, ExitState, FieldError, FixedCommand, IpFamily, IptablesOp, NjChain, Runner,
};

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn runner(clock: &FakeClock, scripts: Vec<Script>) -> Runner<FakeBackend, FakeClock> {
    Runner::with_clock(FakeBackend::new(clock, scripts), clock.clone())
}

fn https_accept(addr: IpAddress) -> Result<FirewallRule, FieldError> {
    FirewallRule::new(
        Some(AppUid::new(10_123)?),
        RuleProto::Tcp,
        Some(DestNet::host(addr)),
        Some(DestPort::new(443)?),
        RuleAction::Accept,
    )
}

fn on_app_allow(family: IpFamily, op: IptablesOp) -> Result<FixedCommand, FieldError> {
    Ok(FixedCommand::Iptables {
        family,
        chain: NjChain::new("njmast_app_allow")?,
        op,
    })
}

#[test]
fn the_rule_check_runs_with_a_fixed_argv() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![Script::exits(0, b"", b""), Script::exits(1, b"", b"")],
    );
    let v4 = https_accept(IpAddress::V4([192, 0, 2, 7]))?;
    let v6 = https_accept(IpAddress::V6([0x2001, 0xdb8, 0, 0, 0, 0, 0, 7]))?;
    let check_v4 = on_app_allow(IpFamily::V4, IptablesOp::CheckRule { rule: v4 })?;
    let check_v6 = on_app_allow(IpFamily::V6, IptablesOp::CheckRule { rule: v6 })?;

    let present = runner.run(&check_v4)?;
    let absent = runner.run(&check_v6)?;

    assert_eq!(
        runner.backend().lines(),
        [
            concat!(
                "/system/bin/iptables -w -C njmast_app_allow -p tcp --dport 443 -d 192.0.2.7/32",
                " -m owner --uid-owner 10123 -j ACCEPT",
            ),
            concat!(
                "/system/bin/ip6tables -w -C njmast_app_allow -p tcp --dport 443",
                " -d 2001:db8:0:0:0:0:0:7/128 -m owner --uid-owner 10123 -j ACCEPT",
            ),
        ]
    );
    assert!(present.succeeded());
    assert_eq!(absent.exit, ExitState::Code(1));
    Ok(())
}

#[test]
fn rule_changes_are_refused_on_the_plain_path() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![]);
    let rule = https_accept(IpAddress::V4([192, 0, 2, 7]))?;
    for op in [
        IptablesOp::AppendRule { rule },
        IptablesOp::DeleteRule { rule },
    ] {
        let command = on_app_allow(IpFamily::V4, op)?;
        assert_eq!(
            runner.run(&command),
            Err(ExecError::NeedsWriterGate(command.kind()))
        );
    }
    assert!(runner.backend().lines().is_empty());
    Ok(())
}

#[test]
fn a_rule_address_of_the_other_family_starts_nothing() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::exits(0, b"", b"")]);
    let rule = https_accept(IpAddress::V4([192, 0, 2, 7]))?;
    let command = on_app_allow(IpFamily::V6, IptablesOp::CheckRule { rule })?;
    assert_eq!(
        runner.run(&command),
        Err(ExecError::Field(FieldError::AddressFamilyMismatch))
    );
    assert!(runner.backend().lines().is_empty());
    Ok(())
}
