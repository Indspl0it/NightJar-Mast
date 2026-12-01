//! The writer path: state-changing commands run only with the writer key.
//!
//! This file has one test, because the key is claimed once per test process.

mod common;

use std::time::Duration;

use common::{FakeBackend, FakeClock, SIGKILL, Script};
use nj_exec::{
    COMMAND_TIMEOUT, DisableReason, ExecError, ExitState, FixedCommand, FixedCommandKind,
    MODULE_COMMAND_TIMEOUT, MdlogAction, MdlogFileSizeMb, NetworkTypeBitmask, NightjarPropKey,
    NightjarPropValue, PackageAction, PackageName, RootProvider, Runner, SimSlot, StagedZip,
};
use nj_qmi::catalog::WriterKey;

type TestResult = Result<(), Box<dyn std::error::Error>>;

#[test]
#[allow(
    clippy::disallowed_methods,
    reason = "this test stands in for the guarded writer, the only code that claims the key"
)]
fn state_changes_run_only_through_the_writer_path() -> TestResult {
    let key = WriterKey::claim().ok_or("the first claim must succeed")?;
    let clock = FakeClock::new();
    let runner = Runner::with_clock(
        FakeBackend::new(
            &clock,
            vec![
                Script::exits(0, b"", b""),
                Script::exits(0, b"", b""),
                Script::exits(1, b"", b"Error: unknown package\n"),
                Script::hangs(),
                Script::hangs(),
                Script::ends_after(Duration::from_secs(45), 0, b"", b""),
            ],
        ),
        clock.clone(),
    );

    // The reference GSM-only change, and its restore, run with typed argv.
    let gsm_only = FixedCommand::AllowedNetworkTypes {
        sub: SimSlot::new(0)?,
        bitmask: NetworkTypeBitmask::from_binary_str("1000000000000011")?,
    };
    assert_eq!(
        runner.run(&gsm_only),
        Err(ExecError::NeedsWriterGate(gsm_only.kind()))
    );
    let set = runner.run_mutating(&gsm_only, &key)?;
    assert!(set.succeeded());
    assert_eq!(set.kind, FixedCommandKind::AllowedNetworkTypes);

    let restore = FixedCommand::AllowedNetworkTypes {
        sub: SimSlot::new(0)?,
        bitmask: NetworkTypeBitmask::from_binary_str("11011111101111111111")?,
    };
    assert!(runner.run_mutating(&restore, &key)?.succeeded());

    // A failing exit code comes back as a result, not as success.
    let disable = FixedCommand::PackageEnable {
        package: PackageName::new("com.example.missing")?,
        action: PackageAction::Disable(DisableReason::CarrierPrivileged),
    };
    let failed = runner.run_mutating(&disable, &key)?;
    assert!(!failed.succeeded());
    assert_eq!(failed.exit, ExitState::Code(1));
    assert_eq!(failed.output.stderr, b"Error: unknown package\n");

    // The writer path keeps the 10 s timeout and the kill.
    let prop = FixedCommand::SetNightjarProp {
        key: NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?,
        value: NightjarPropValue::new("1")?,
    };
    let hung = runner.run_mutating(&prop, &key)?;
    assert!(hung.timed_out);
    assert_eq!(hung.exit, ExitState::Signal(SIGKILL));
    assert!(hung.elapsed >= COMMAND_TIMEOUT);
    assert!(hung.elapsed < MODULE_COMMAND_TIMEOUT);

    // Module install and remove get the longer 60 s timeout.
    let install = FixedCommand::ModuleInstall {
        provider: RootProvider::Magisk,
        zip: StagedZip::new("nightjar-mast.zip")?,
    };
    let stuck = runner.run_mutating(&install, &key)?;
    assert!(stuck.timed_out);
    assert!(stuck.elapsed >= MODULE_COMMAND_TIMEOUT);
    let remove = FixedCommand::ModuleRemove {
        provider: RootProvider::KernelSu,
    };
    let slow = runner.run_mutating(&remove, &key)?;
    assert!(!slow.timed_out);
    assert!(slow.succeeded());

    // Refusals start nothing.
    let started = runner.backend().spawned().len();
    let uploader = FixedCommand::PackageEnable {
        package: PackageName::new("com.oplus.logkit")?,
        action: PackageAction::Disable(DisableReason::LogUploader),
    };
    assert_eq!(
        runner.run_mutating(&uploader, &key),
        Err(ExecError::PackageNotAllowed(DisableReason::LogUploader))
    );
    let read = FixedCommand::GetAllowedNetworkTypes {
        sub: SimSlot::new(1)?,
    };
    assert_eq!(
        runner.run_mutating(&read, &key),
        Err(ExecError::NotMutating(
            FixedCommandKind::GetAllowedNetworkTypes
        ))
    );
    let logger = FixedCommand::DiagMdlog {
        action: MdlogAction::Start {
            file_size_mb: MdlogFileSizeMb::DEFAULT,
        },
    };
    assert_eq!(
        runner.run_mutating(&logger, &key),
        Err(ExecError::NotMutating(FixedCommandKind::DiagMdlog))
    );
    assert_eq!(runner.backend().spawned().len(), started);

    assert_eq!(
        runner.backend().lines(),
        [
            "/system/bin/cmd phone set-allowed-network-types-for-users -s 0 1000000000000011",
            "/system/bin/cmd phone set-allowed-network-types-for-users -s 0 11011111101111111111",
            "/system/bin/cmd package disable-user --user 0 com.example.missing",
            "/system/bin/setprop persist.nightjar.mast.hook.disabled 1",
            "/system/bin/magisk --install-module /data/adb/nightjar-mast/staging/nightjar-mast.zip",
            "/data/adb/ksud module uninstall nightjar_mast",
        ]
    );
    assert!(clock.elapsed() >= COMMAND_TIMEOUT);
    Ok(())
}
