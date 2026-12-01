//! The kill switch reset clears every hook property under the prefix, per-hook ones included,
//! and sends the property change notice after each write.
//!
//! This file has one test, because the writer key is claimed once per test process.

mod common;

use common::{FakeBackend, FakeClock, Script};
use nj_exec::{HOOK_KILL_SWITCH_PREFIX, Runner};
use nj_qmi::catalog::WriterKey;

type TestResult = Result<(), Box<dyn std::error::Error>>;

const NOTICE: &str = "/system/bin/service call activity 1599295570";

const LISTING: &[u8] = b"[dalvik.vm.heapsize]: [512m]\n\
[persist.nightjar.mast.hook.disabled]: [1]\n\
[persist.nightjar.mast.hook.off]: []\n\
[persist.nightjar.mast.hook.off.sms_filter]: [1]\n\
[persist.nightjar.mast.hook.off.sms_filter]: [1]\n\
[persist.nightjar.mast.hookx.off]: [1]\n\
[persist.nightjar.hook.off]: [1]\n\
[persist.nightjar.mast.hook.off.Bad_Name]: [1]\n\
[persist.nightjar.mast.hook.off.cell_info]: [1]\n";

#[test]
#[allow(
    clippy::disallowed_methods,
    reason = "this test stands in for the guarded writer, the only code that claims the key"
)]
fn the_reset_clears_each_set_mast_property_and_sends_the_notice() -> TestResult {
    let key = WriterKey::claim().ok_or("the first claim must succeed")?;
    let clock = FakeClock::new();
    let runner = Runner::with_clock(
        FakeBackend::new(
            &clock,
            vec![
                // The listing.
                Script::exits(0, LISTING, b""),
                // disabled: works, notice works.
                Script::exits(0, b"", b""),
                Script::exits(0, b"", b""),
                // off.sms_filter: the setprop fails, no notice.
                Script::exits(1, b"", b"Error\n"),
                // hookx.off: another Mast property, works, notice works.
                Script::exits(0, b"", b""),
                Script::exits(0, b"", b""),
                // off.cell_info: works, notice works.
                Script::exits(0, b"", b""),
                Script::exits(0, b"", b""),
            ],
        ),
        clock.clone(),
    );

    let reset = runner.reset_hook_kill_switches(&key);

    assert!(reset.listed);
    assert_eq!((reset.cleared, reset.failed), (3, 1));
    assert!(!reset.complete());
    assert_eq!(
        runner.backend().lines(),
        vec![
            "/system/bin/getprop".to_owned(),
            "/system/bin/setprop persist.nightjar.mast.hook.disabled ".to_owned(),
            NOTICE.to_owned(),
            "/system/bin/setprop persist.nightjar.mast.hook.off.sms_filter ".to_owned(),
            // Every Mast property is cleared. The property of the other NightJar app stays.
            "/system/bin/setprop persist.nightjar.mast.hookx.off ".to_owned(),
            NOTICE.to_owned(),
            "/system/bin/setprop persist.nightjar.mast.hook.off.cell_info ".to_owned(),
            NOTICE.to_owned(),
        ]
    );
    assert!(HOOK_KILL_SWITCH_PREFIX.starts_with("persist.nightjar.mast."));
    Ok(())
}
