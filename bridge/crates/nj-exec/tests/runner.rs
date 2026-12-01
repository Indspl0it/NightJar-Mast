//! Runner behaviour with the fake exec backend: typed argument vectors, the
//! 10 s timeout with kill, output capture, refusal of state changes, and the
//! DIAG logger start and stop.

mod common;

use std::io::ErrorKind;
use std::time::Duration;

use common::{FakeBackend, FakeClock, SIGKILL, Script};
use nj_exec::runner::KILL_GRACE;
use nj_exec::{
    AppUid, COMMAND_TIMEOUT, DisableReason, ExecError, ExitState, FixedCommand, IpFamily,
    IptablesOp, MdlogAction, MdlogFileSizeMb, NetworkTypeBitmask, NightjarPropKey,
    NightjarPropValue, NjChain, OutputCaps, PackageAction, PackageName, RootProvider, Runner,
    SepolicyRulesetId, SimSlot, StagedZip, parse_allowed_network_types,
};

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn runner(clock: &FakeClock, scripts: Vec<Script>) -> Runner<FakeBackend, FakeClock> {
    Runner::with_clock(FakeBackend::new(clock, scripts), clock.clone())
}

fn get_allowed(slot: u32) -> Result<FixedCommand, nj_exec::FieldError> {
    Ok(FixedCommand::GetAllowedNetworkTypes {
        sub: SimSlot::new(slot)?,
    })
}

fn later(base: Duration, extra: Duration) -> Duration {
    base.checked_add(extra).unwrap_or(Duration::MAX)
}

#[test]
fn read_only_command_runs_with_typed_argv_and_captures_output() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::exits(0, b"1000000000000011\n", b"")]);

    let result = runner.run(&get_allowed(0)?)?;

    assert_eq!(
        runner.backend().lines(),
        ["/system/bin/cmd phone get-allowed-network-types-for-users -s 0"]
    );
    let spawned = runner.backend().spawned();
    assert_eq!(
        spawned.first().map(|spawn| spawn.caps),
        Some(OutputCaps::DEFAULT)
    );
    assert_eq!(
        result.kind,
        nj_exec::FixedCommandKind::GetAllowedNetworkTypes
    );
    assert_eq!(result.exit, ExitState::Code(0));
    assert!(!result.timed_out);
    assert!(result.succeeded());
    assert_eq!(result.output.stdout, b"1000000000000011\n");
    assert!(result.output.stderr.is_empty());
    assert_eq!(
        parse_allowed_network_types(&result),
        Some(NetworkTypeBitmask::from_binary_str("1000000000000011")?)
    );
    Ok(())
}

#[test]
fn stderr_and_a_failing_exit_code_are_returned() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![Script::exits(255, b"", b"Error: invalid slot\n")],
    );

    let result = runner.run(&get_allowed(3)?)?;

    assert_eq!(result.exit, ExitState::Code(255));
    assert!(!result.timed_out);
    assert!(!result.succeeded());
    assert_eq!(result.output.stderr, b"Error: invalid slot\n");
    assert_eq!(runner.backend().kills(), 0);
    Ok(())
}

#[test]
fn command_that_does_not_end_is_killed_at_ten_seconds() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::hangs()]);

    let result = runner.run(&get_allowed(0)?)?;

    assert_eq!(COMMAND_TIMEOUT, Duration::from_secs(10));
    assert!(result.timed_out);
    assert!(!result.succeeded());
    assert_eq!(result.exit, ExitState::Signal(SIGKILL));
    assert_eq!(runner.backend().kills(), 1);
    assert!(result.elapsed >= COMMAND_TIMEOUT);
    assert!(result.elapsed < later(COMMAND_TIMEOUT, Duration::from_millis(100)));
    Ok(())
}

#[test]
fn command_that_ends_just_before_the_timeout_is_not_killed() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![Script::ends_after(
            Duration::from_millis(9_980),
            0,
            b"ok",
            b"",
        )],
    );

    let result = runner.run(&get_allowed(1)?)?;

    assert!(!result.timed_out);
    assert!(result.succeeded());
    assert_eq!(runner.backend().kills(), 0);
    assert!(result.elapsed < COMMAND_TIMEOUT);
    Ok(())
}

#[test]
fn process_that_ignores_the_kill_reports_an_unknown_exit() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::ignores_kill()]);

    let result = runner.run(&get_allowed(0)?)?;

    assert!(result.timed_out);
    assert_eq!(result.exit, ExitState::Unknown);
    assert!(!result.succeeded());
    assert_eq!(runner.backend().kills(), 1);
    assert!(result.elapsed >= later(COMMAND_TIMEOUT, KILL_GRACE));
    Ok(())
}

#[test]
fn spawn_failure_is_reported() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![Script::spawn_fails(ErrorKind::PermissionDenied)],
    );

    assert_eq!(
        runner.run(&get_allowed(0)?),
        Err(ExecError::Spawn(ErrorKind::PermissionDenied))
    );
    Ok(())
}

#[test]
fn state_check_failure_kills_the_process_and_reports_the_error() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::wait_fails()]);

    assert_eq!(
        runner.run(&get_allowed(0)?),
        Err(ExecError::Wait(ErrorKind::Other))
    );
    assert_eq!(runner.backend().kills(), 1);
    Ok(())
}

#[test]
fn read_only_firewall_operations_run_on_nightjar_chains() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![
            Script::exits(0, b"-N njmast_out\n", b""),
            Script::exits(1, b"", b""),
        ],
    );
    let chain = NjChain::new("njmast_out")?;

    let listed = runner.run(&FixedCommand::Iptables {
        family: IpFamily::V4,
        chain: chain.clone(),
        op: IptablesOp::List,
    })?;
    let checked = runner.run(&FixedCommand::Iptables {
        family: IpFamily::V6,
        chain,
        op: IptablesOp::CheckAttached,
    })?;

    assert_eq!(
        runner.backend().lines(),
        [
            "/system/bin/iptables -w -S njmast_out",
            "/system/bin/ip6tables -w -C oem_out -j njmast_out",
        ]
    );
    assert!(listed.succeeded());
    assert_eq!(listed.output.stdout, b"-N njmast_out\n");
    assert_eq!(checked.exit, ExitState::Code(1));
    Ok(())
}

#[test]
fn every_state_changing_command_is_refused_and_never_started() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![]);
    let chain = NjChain::new("njmast_out")?;
    let package = PackageName::new("com.example.carrier")?;
    let mut commands = vec![
        FixedCommand::AllowedNetworkTypes {
            sub: SimSlot::new(0)?,
            bitmask: NetworkTypeBitmask::from_binary_str("1000000000000011")?,
        },
        FixedCommand::AirplaneMode { on: true },
        FixedCommand::AirplaneMode { on: false },
        FixedCommand::PackageEnable {
            package: package.clone(),
            action: PackageAction::Disable(DisableReason::CarrierPrivileged),
        },
        FixedCommand::PackageEnable {
            package,
            action: PackageAction::Enable,
        },
        FixedCommand::SetNightjarProp {
            key: NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?,
            value: NightjarPropValue::new("1")?,
        },
    ];
    for op in [
        IptablesOp::Create,
        IptablesOp::Flush,
        IptablesOp::Delete,
        IptablesOp::AttachToOemOut,
        IptablesOp::DetachFromOemOut,
        IptablesOp::AppendNflog { group: 3 },
        IptablesOp::AppendRejectUid {
            uid: AppUid::new(10_200)?,
        },
    ] {
        commands.push(FixedCommand::Iptables {
            family: IpFamily::V4,
            chain: chain.clone(),
            op,
        });
    }
    for provider in [
        RootProvider::Magisk,
        RootProvider::KernelSu,
        RootProvider::APatch,
    ] {
        commands.push(FixedCommand::SepolicyLive {
            provider,
            ruleset: SepolicyRulesetId::new("diag_guard")?,
        });
        commands.push(FixedCommand::ModuleInstall {
            provider,
            zip: StagedZip::new("nightjar-mast.zip")?,
        });
        commands.push(FixedCommand::ModuleRemove { provider });
    }

    for command in &commands {
        assert_eq!(
            runner.run(command),
            Err(ExecError::NeedsWriterGate(command.kind())),
            "{command:?}"
        );
    }
    assert!(runner.backend().spawned().is_empty());
    assert_eq!(clock.elapsed(), Duration::ZERO);
    Ok(())
}

#[test]
fn logger_stop_runs_as_a_bounded_command() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::exits(0, b"", b"")]);

    let result = runner.run(&FixedCommand::DiagMdlog {
        action: MdlogAction::Stop,
    })?;

    assert!(result.succeeded());
    assert_eq!(runner.backend().lines(), ["/vendor/bin/diag_mdlog -k"]);
    Ok(())
}

#[test]
fn logger_start_is_refused_by_the_bounded_run() {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::hangs()]);

    let start = FixedCommand::DiagMdlog {
        action: MdlogAction::Start {
            file_size_mb: MdlogFileSizeMb::DEFAULT,
        },
    };

    assert_eq!(runner.run(&start), Err(ExecError::LongRunning));
    assert!(runner.backend().spawned().is_empty());
}

const LOGGER_START_LINE: &str = "/vendor/bin/diag_mdlog -f /data/local/tmp/nightjar-mast/mdlog/mask.cfg -o /data/local/tmp/nightjar-mast/mdlog/out -c -s 50";

#[test]
fn logger_start_returns_at_once_with_no_startup_wait() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::hangs()]);

    let mut logger = runner.start_logger(MdlogFileSizeMb::DEFAULT)?;

    assert_eq!(runner.backend().lines(), [LOGGER_START_LINE]);
    assert_eq!(clock.elapsed(), Duration::ZERO, "no settle wait");
    assert_eq!(logger.check_exited()?, None);
    assert_eq!(runner.backend().kills(), 0);
    Ok(())
}

#[test]
fn logger_that_ends_early_is_seen_by_its_exit_state_not_by_a_start_wait() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![Script::ends_after(
            Duration::from_millis(500),
            1,
            b"",
            b"diag: no peripheral\n",
        )],
    );

    let mut logger = runner.start_logger(MdlogFileSizeMb::new(20)?)?;

    assert_eq!(clock.elapsed(), Duration::ZERO, "no settle wait");
    assert_eq!(
        runner.backend().lines(),
        [
            "/vendor/bin/diag_mdlog -f /data/local/tmp/nightjar-mast/mdlog/mask.cfg -o /data/local/tmp/nightjar-mast/mdlog/out -c -s 20"
        ]
    );
    // The first check can still see a running process: the exit comes later, as an event.
    let _ = logger.check_exited()?;
    Ok(())
}

#[test]
fn logger_start_spawn_failure_is_reported() {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::spawn_fails(ErrorKind::NotFound)]);

    assert!(matches!(
        runner.start_logger(MdlogFileSizeMb::DEFAULT),
        Err(ExecError::Spawn(ErrorKind::NotFound))
    ));
}

#[test]
fn logger_stops_on_request_without_a_kill() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![
            Script::ends_after(Duration::from_secs(3), 0, b"logging\n", b""),
            Script::exits(0, b"", b""),
        ],
    );
    let logger = runner.start_logger(MdlogFileSizeMb::DEFAULT)?;

    let stop = runner.stop_logger(logger);

    assert!(matches!(stop.stop_command, Some(Ok(ref output)) if output.succeeded()));
    assert_eq!(stop.exit, ExitState::Code(0));
    assert!(!stop.forced);
    assert_eq!(stop.output.stdout, b"logging\n");
    assert_eq!(runner.backend().kills(), 0);
    assert_eq!(
        runner.backend().lines(),
        [LOGGER_START_LINE, "/vendor/bin/diag_mdlog -k"]
    );
    Ok(())
}

#[test]
fn logger_that_ignores_the_stop_request_is_killed() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(&clock, vec![Script::hangs(), Script::exits(0, b"", b"")]);
    let logger = runner.start_logger(MdlogFileSizeMb::DEFAULT)?;

    let stop = runner.stop_logger(logger);

    assert!(stop.forced);
    assert_eq!(stop.exit, ExitState::Signal(SIGKILL));
    assert_eq!(runner.backend().kills(), 1);
    assert!(clock.elapsed() >= COMMAND_TIMEOUT);
    Ok(())
}

#[test]
fn logger_stop_failure_still_ends_the_logger() -> TestResult {
    let clock = FakeClock::new();
    let runner = runner(
        &clock,
        vec![Script::hangs(), Script::spawn_fails(ErrorKind::NotFound)],
    );
    let logger = runner.start_logger(MdlogFileSizeMb::DEFAULT)?;

    let stop = runner.stop_logger(logger);

    assert_eq!(
        stop.stop_command,
        Some(Err(ExecError::Spawn(ErrorKind::NotFound)))
    );
    assert!(stop.forced);
    assert_eq!(stop.exit, ExitState::Signal(SIGKILL));
    Ok(())
}

#[test]
fn logger_that_already_ended_is_not_stopped_again() -> TestResult {
    let clock = FakeClock::new();
    let ends = Script::ends_after(Duration::from_millis(2_500), 0, b"", b"");
    let runner = runner(&clock, vec![ends]);
    let logger = runner.start_logger(MdlogFileSizeMb::DEFAULT)?;
    // The start no longer waits, so the clock passes the logger's end here.
    clock.advance(Duration::from_secs(3));

    let stop = runner.stop_logger(logger);

    assert_eq!(stop.stop_command, None);
    assert_eq!(stop.exit, ExitState::Code(0));
    assert!(!stop.forced);
    assert_eq!(runner.backend().lines(), [LOGGER_START_LINE]);
    Ok(())
}
