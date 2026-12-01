//! A property write is followed by the fixed property change notice.
//!
//! This file has one test, because the writer key is claimed once per test process.

mod common;

use common::{FakeBackend, FakeClock, Script};
use nj_exec::{FixedCommand, NightjarPropKey, NightjarPropValue, Runner};
use nj_qmi::catalog::WriterKey;

type TestResult = Result<(), Box<dyn std::error::Error>>;

const NOTICE: &str = "/system/bin/service call activity 1599295570";

#[test]
#[allow(
    clippy::disallowed_methods,
    reason = "this test stands in for the guarded writer, the only code that claims the key"
)]
fn a_property_write_sends_the_change_notice_right_after() -> TestResult {
    let key = WriterKey::claim().ok_or("the first claim must succeed")?;
    let clock = FakeClock::new();
    let runner = Runner::with_clock(
        FakeBackend::new(
            &clock,
            vec![
                // Write 1: the setprop works and the notice works.
                Script::exits(0, b"", b""),
                Script::exits(0, b"", b""),
                // Write 2: the setprop works and the notice fails. The write still counts.
                Script::exits(0, b"", b""),
                Script::exits(1, b"", b"Error\n"),
                // Write 3: the setprop fails. No notice follows.
                Script::exits(1, b"", b"Error\n"),
            ],
        ),
        clock.clone(),
    );
    let prop = FixedCommand::SetNightjarProp {
        key: NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?,
        value: NightjarPropValue::new("1")?,
    };

    let first = runner.run_mutating(&prop, &key)?;
    assert!(first.succeeded());
    assert_eq!(
        runner.backend().lines(),
        vec![
            "/system/bin/setprop persist.nightjar.mast.hook.disabled 1".to_owned(),
            NOTICE.to_owned(),
        ]
    );

    let second = runner.run_mutating(&prop, &key)?;
    assert!(
        second.succeeded(),
        "a failed notice does not fail the write"
    );
    assert_eq!(runner.backend().lines().len(), 4);
    assert_eq!(
        runner.backend().lines().get(3).map(String::as_str),
        Some(NOTICE)
    );

    let third = runner.run_mutating(&prop, &key)?;
    assert!(!third.succeeded());
    assert_eq!(
        runner.backend().lines().len(),
        5,
        "a failed write sends no notice"
    );
    Ok(())
}
