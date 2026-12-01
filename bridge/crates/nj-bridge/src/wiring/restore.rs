//! Wiring of restore-all for the `restore-all` command.
//!
//! [`register`] adds the step `journal`. It reverts every open mutation log entry newest first
//! through the guarded writer ([`nj_restore::restore_all`]), with no app and no profile:
//!
//! * The writer puts back the prior value by kind and reads it back.
//! * The result goes to `restore/restore-<unix ms>.json` ([`nj_restore::report`]).
//! * The step fails when an entry stays open or the report cannot be written. The command then
//!   exits with the maintenance failure code of `main.rs`.
//!
//! The command holds the instance lock, so no daemon writes at the same time.
//!
//! When the app connects after a restore from the command line, the IPC handler sends
//! [`out_of_app_reports`] and then calls [`mark_out_of_app_reports_sent`]. The app then marks
//! its journal entries reverted and pauses its policy instead of applying it again.

use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

use nj_core::BridgeError;
use nj_profile::ActiveProfile;
use nj_proto::v1::{RestoreReport, restore_report, write_result};
use nj_restore::report::{self, Source, StoredReport};
use nj_restore::{Current, Item, ItemResult, RestoreRun, Reverter, World, restore_planned};
use nj_writer::efs2::RevertOutcome;
use nj_writer::gate::MutationKind;
use nj_writer::log::entry::{Entry, Value};

use super::Registry;
use super::wiring_framework::{FrameworkResult, FrameworkRun};
use super::wiring_ipc::boottime_ns;
use super::wiring_writer::{WRITER, WriteCall, Writer};

/// The `action_id` of every report item.
const ACTION_ID: &str = "restore_all";

/// The target of the report item that says a restore left something open that no entry item
/// shows, for example a log that could not be read.
const INCOMPLETE_TARGET: &str = "restore_incomplete";

/// Adds the `journal` step of the `restore-all` command.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_restore_all("journal", restore_all_command);
}

/// The one restore for the module action, the command line and the uninstall watch: the open
/// mutation log entries by the plan (modem layer first), then the framework revert store (allowed
/// network types of each reason, toggles, 5G standalone, IMS, settings, packages that the app
/// changed through its root helper and shell). Both parts run also when the first
/// failed, and both go into one report: a framework setting that was skipped or left shows as an
/// item with its reason. The step fails when either one left something open.
pub(super) fn restore_all_command(state_dir: &Path) -> Result<(), BridgeError> {
    run_restore(state_dir, &WRITER, unix_ms_now(), &|| {
        let world = World {
            sim_keys: std::collections::BTreeMap::new(),
            modem_build: WRITER.modem_build(),
        };
        super::wiring_framework::revert_all(state_dir, &world)
    })
}

/// The report item of one framework setting. A setting has no journal transaction, so `txn` is 0.
fn framework_item(target: String, prev: Vec<u8>, result: FrameworkResult) -> Item {
    let (result, note) = match result {
        FrameworkResult::PutBack => (
            ItemResult::Reverted {
                already_prior: false,
                recorded: true,
            },
            None,
        ),
        FrameworkResult::Failed(reason) => (ItemResult::RevertFailed { reason }, None),
        FrameworkResult::Skipped(reason) => (ItemResult::Skipped { reason }, Some(reason)),
        FrameworkResult::FirmwareChanged => {
            (ItemResult::FirmwareChanged { recorded: true }, None)
        }
    };
    Item {
        txn: 0,
        kind: MutationKind::SystemCommand,
        target,
        prev: Value::Bytes(prev),
        result,
        note,
    }
}

/// Restores every open entry through `writer`, then the framework settings that `framework` runs,
/// writes one report and gives the step result.
fn run_restore(
    state_dir: &Path,
    writer: &dyn Writer,
    unix_ms: u64,
    framework: &dyn Fn() -> FrameworkRun,
) -> Result<(), BridgeError> {
    let mut run = restore_with(state_dir, writer);
    let framework = framework();
    let props_cleared = framework.props_cleared;
    run.items.extend(
        framework
            .items
            .into_iter()
            .map(|(target, prev, result)| framework_item(target, prev, result)),
    );
    let open = run.open_count();
    log::info!(
        "restore-all: {} entries, {open} still open, log error {}, damaged lines {}",
        run.items.len(),
        run.log_error.as_deref().unwrap_or("none"),
        run.damaged_lines
    );
    match report::write_report(state_dir, &run, Source::Cli, unix_ms) {
        Ok(path) => log::info!("restore-all: report {}", path.display()),
        Err(err) => {
            log::error!("restore-all: the report was not written: {err}");
            return Err(BridgeError::io(
                "write the restore report",
                std::io::Error::other(err.to_string()),
            ));
        }
    }
    if !props_cleared {
        log::warn!("restore-all: not every NightJar Mast property was cleared");
    }
    if run.all_reverted() && props_cleared {
        Ok(())
    } else {
        Err(BridgeError::io(
            "restore-all",
            std::io::Error::other(format!(
                "not every change was reverted: {open} entries are open"
            )),
        ))
    }
}

/// Runs the planned restore through `writer` without a profile.
fn restore_with(state_dir: &Path, writer: &dyn Writer) -> RestoreRun {
    // A revert does not read the profile: the prior value goes back to the recorded target.
    let profile = ActiveProfile::no_profile(Vec::new());
    restore_planned_with(state_dir, writer, &profile)
}

/// Runs the planned restore through `writer`: the one planner of every restore path. The world of
/// the plan holds the modem build now. The bridge has no read of the SIM serial number, so the
/// SIM check of the plan relies on the read of the allowed network types of each slot (an empty
/// slot fails it).
pub(super) fn restore_planned_with(
    state_dir: &Path,
    writer: &dyn Writer,
    profile: &ActiveProfile,
) -> RestoreRun {
    let call = WriteCall {
        state_dir,
        profile,
        now_ns: &boottime_u64,
    };
    let mut reverter = WriterReverter {
        writer,
        call: &call,
    };
    let world = World {
        sim_keys: std::collections::BTreeMap::new(),
        modem_build: writer.modem_build(),
    };
    restore_planned(state_dir, &mut reverter, &world, &boottime_u64)
}

/// The guarded writer as a [`Reverter`].
struct WriterReverter<'w, 'c> {
    writer: &'w dyn Writer,
    call: &'w WriteCall<'c>,
}

impl Reverter for WriterReverter<'_, '_> {
    fn revert(&mut self, entry: &Entry) -> RevertOutcome {
        self.writer.revert(entry.txn, &entry.target, self.call)
    }

    fn current(&mut self, entry: &Entry) -> Current {
        self.writer.current(&entry.target, self.call)
    }
}

fn boottime_u64() -> u64 {
    u64::try_from(boottime_ns()).unwrap_or(0)
}

fn unix_ms_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
}

/// The reports of command line restores that the app has not received, oldest first, each with
/// the time in its file name. Each message has `request_id` 0: it answers no `RestoreAll`. The
/// caller keeps each frame within the frame limit, as for the `RestoreAll` answer. A report
/// directory that cannot be read gives no report, and the reports wait for the next connection.
pub(crate) fn out_of_app_reports(state_dir: &Path) -> Vec<(u64, RestoreReport)> {
    match report::undelivered_reports(state_dir) {
        Ok(reports) => reports
            .iter()
            .map(|stored| (stored.unix_ms, to_message(stored)))
            .collect(),
        Err(err) => {
            log::warn!("restore: the reports for the app cannot be read: {err}");
            Vec::new()
        }
    }
}

/// Records that the app received every report up to `unix_ms`.
pub(crate) fn mark_out_of_app_reports_sent(
    state_dir: &Path,
    unix_ms: u64,
) -> Result<(), BridgeError> {
    report::mark_delivered(state_dir, unix_ms).map_err(|err| {
        BridgeError::io(
            "record the sent restore reports",
            std::io::Error::other(err.to_string()),
        )
    })
}

/// One stored report as the IPC message. An entry that is back at its prior value has
/// `STATUS_WRITTEN` and its read-back value; every other entry has `STATUS_IO_ERROR`. When the
/// restore was not complete but every entry item reads written, one `restore_incomplete` item
/// with `STATUS_IO_ERROR` is added, so the app never reads an incomplete restore as complete.
fn to_message(stored: &StoredReport) -> RestoreReport {
    let mut items: Vec<restore_report::Item> = stored
        .entries
        .iter()
        .map(|entry| {
            let status = if entry.reverted {
                write_result::Status::Written
            } else {
                write_result::Status::IoError
            };
            let (readback, readback_absent) = match &entry.readback {
                Some(Value::Bytes(bytes)) => (bytes.clone(), false),
                Some(Value::Absent) => (Vec::new(), true),
                None => (Vec::new(), false),
            };
            restore_report::Item {
                txn_id: entry.txn,
                action_id: ACTION_ID.to_owned(),
                target: entry.target.clone(),
                status: status as i32,
                readback,
                readback_absent,
            }
        })
        .collect();
    if !stored.all_reverted && stored.entries.iter().all(|entry| entry.reverted) {
        items.push(restore_report::Item {
            action_id: ACTION_ID.to_owned(),
            target: INCOMPLETE_TARGET.to_owned(),
            status: write_result::Status::IoError as i32,
            ..restore_report::Item::default()
        });
    }
    RestoreReport {
        request_id: 0,
        items,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use nj_writer::log::MutationLog;
    use nj_writer::log::entry::EntryState;

    use crate::wiring::wiring_writer::WriterService;
    use crate::wiring::wiring_writer::tests::FakePorts;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    /// Allowed network types before the change: LTE and NR.
    const PRIOR_TYPES: u64 = 0x0008_1000;

    fn temp_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "nj-bridge-restore-{tag}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        if dir.exists() {
            std::fs::remove_dir_all(&dir)?;
        }
        std::fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    fn network_entry(txn: u64, state: EntryState) -> Entry {
        Entry {
            txn,
            ts: txn,
            kind: MutationKind::NetworkType,
            target: "network_type:sim0".to_owned(),
            prev: Value::Bytes(PRIOR_TYPES.to_le_bytes().to_vec()),
            new: Value::Bytes(0x0008_9004_u64.to_le_bytes().to_vec()),
            state,
        }
    }

    fn efs_entry(txn: u64) -> Entry {
        Entry {
            txn,
            ts: txn,
            kind: MutationKind::Efs2,
            target: "efs:/nv/item_files/nightjar_test".to_owned(),
            prev: Value::Bytes(vec![0x01]),
            new: Value::Bytes(vec![0x02]),
            state: EntryState::Verified,
        }
    }

    fn report_json(dir: &Path, ms: u64) -> Result<serde_json::Value, Box<dyn std::error::Error>> {
        let path = dir.join("restore").join(format!("restore-{ms}.json"));
        Ok(serde_json::from_slice(&std::fs::read(path)?)?)
    }

    #[test]
    fn register_adds_the_journal_restore_step() {
        let mut registry = Registry::default();
        register(&mut registry);
        let names: Vec<&str> = registry.restores().iter().map(|step| step.name).collect();
        assert_eq!(names, vec!["journal"]);
        assert!(registry.errors().is_empty());
    }

    #[test]
    fn the_writer_reverts_an_open_entry() -> TestResult {
        let dir = temp_dir("revert")?;
        MutationLog::open(&dir)?.append(&network_entry(4, EntryState::Verified))?;
        let writer = WriterService::new(FakePorts::new());

        let run = restore_with(&dir, &writer);

        assert_eq!(run.items.len(), 1);
        assert!(run.all_reverted());
        assert!(MutationLog::open(&dir)?.scan()?.open_entries().is_empty());
        Ok(())
    }

    #[test]
    fn a_full_restore_writes_its_report_and_succeeds() -> TestResult {
        let dir = temp_dir("full")?;
        MutationLog::open(&dir)?.append(&network_entry(4, EntryState::Pending))?;
        let writer = WriterService::new(FakePorts::new());

        run_restore(&dir, &writer, 1_000, &FrameworkRun::none)?;

        let json = report_json(&dir, 1_000)?;
        assert_eq!(json["all_reverted"], true);
        assert_eq!(json["exit_code"], 0);
        assert_eq!(json["entries"][0]["target"], "network_type:sim0");
        assert_eq!(json["entries"][0]["result"], "reverted");
        assert_eq!(json["entries"][0]["readback"], "0010080000000000");

        // A second run changes nothing and still succeeds.
        run_restore(&dir, &writer, 2_000, &FrameworkRun::none)?;
        let again = report_json(&dir, 2_000)?;
        assert_eq!(again["entries"].as_array().map(Vec::len), Some(0));
        Ok(())
    }

    #[test]
    fn a_failed_revert_is_reported_and_fails_the_step() -> TestResult {
        let dir = temp_dir("failed")?;
        let mut log = MutationLog::open(&dir)?;
        log.append(&efs_entry(3))?;
        log.append(&network_entry(4, EntryState::Verified))?;
        // The fake EFS2 port answers nothing, so the modem file revert cannot read back.
        let writer = WriterService::new(FakePorts::new());

        let result = run_restore(&dir, &writer, 1_000, &FrameworkRun::none);

        assert!(result.is_err());
        let json = report_json(&dir, 1_000)?;
        assert_eq!(json["exit_code"], 2);
        // The modem file runs before the allowed network types. Its current value cannot be read
        // (the fake port answers nothing), so the plan skips it and keeps the entry open.
        assert_eq!(json["entries"][0]["txn"], 3);
        assert_eq!(json["entries"][0]["result"], "skipped");
        assert!(json["entries"][0]["reason"].is_string());
        assert_eq!(json["entries"][1]["txn"], 4);
        assert_eq!(json["entries"][1]["result"], "reverted");
        let open = MutationLog::open(&dir)?.scan()?.open_entries();
        assert_eq!(open.len(), 1);
        assert_eq!(open.first().map(|e| e.txn), Some(3));
        Ok(())
    }

    #[test]
    fn out_of_app_reports_reach_the_app_once() -> TestResult {
        let dir = temp_dir("app")?;
        let mut log = MutationLog::open(&dir)?;
        log.append(&efs_entry(3))?;
        log.append(&network_entry(4, EntryState::Verified))?;
        let writer = WriterService::new(FakePorts::new());
        let _ = run_restore(&dir, &writer, 1_000, &FrameworkRun::none);

        let reports = out_of_app_reports(&dir);

        assert_eq!(reports.len(), 1);
        let (ms, message) = reports.first().ok_or("no report")?;
        assert_eq!(*ms, 1_000);
        assert_eq!(message.request_id, 0);
        let statuses: Vec<(u64, write_result::Status)> = message
            .items
            .iter()
            .map(|item| (item.txn_id, item.status()))
            .collect();
        assert_eq!(
            statuses,
            vec![
                (3, write_result::Status::IoError),
                (4, write_result::Status::Written),
            ]
        );
        let first = message.items.get(1).ok_or("no item")?;
        assert_eq!(first.readback, PRIOR_TYPES.to_le_bytes().to_vec());
        assert!(!first.readback_absent);

        mark_out_of_app_reports_sent(&dir, *ms)?;
        assert!(out_of_app_reports(&dir).is_empty());
        Ok(())
    }

    #[test]
    fn an_incomplete_restore_without_failed_items_is_marked() {
        let stored = StoredReport {
            unix_ms: 5,
            all_reverted: false,
            entries: Vec::new(),
        };

        let message = to_message(&stored);

        assert_eq!(message.items.len(), 1);
        let item = message.items.first();
        assert_eq!(item.map(|i| i.target.as_str()), Some(INCOMPLETE_TARGET));
        assert_eq!(item.map(|i| i.status()), Some(write_result::Status::IoError));
    }

    #[test]
    fn framework_settings_show_in_the_report_with_their_result_and_reason() -> TestResult {
        let dir = temp_dir("framework-items")?;
        let writer = WriterService::new(FakePorts::new());
        let framework = || FrameworkRun {
            items: vec![
                ("rootbinder:nettype:3:1".to_owned(), vec![1], FrameworkResult::Skipped("sim_not_present")),
                ("package:com.example.app".to_owned(), vec![1], FrameworkResult::PutBack),
                ("rootbinder:toggle:2:all".to_owned(), vec![1], FrameworkResult::FirmwareChanged),
            ],
            props_cleared: true,
        };

        let result = run_restore(&dir, &writer, 3_000, &framework);

        // A skipped setting stays open, so the step fails.
        assert!(result.is_err());
        let text = std::fs::read_to_string(dir.join("restore").join("restore-3000.json"))?;
        assert!(text.contains("rootbinder:nettype:3:1"), "{text}");
        assert!(text.contains("skipped"), "{text}");
        assert!(text.contains("sim_not_present"), "{text}");
        assert!(text.contains("package:com.example.app"), "{text}");
        Ok(())
    }

    #[test]
    fn a_framework_run_that_is_complete_makes_the_step_pass() -> TestResult {
        let dir = temp_dir("framework-done")?;
        let writer = WriterService::new(FakePorts::new());
        let framework = || FrameworkRun {
            items: vec![("package:com.example.app".to_owned(), vec![1], FrameworkResult::PutBack)],
            props_cleared: true,
        };
        run_restore(&dir, &writer, 4_000, &framework)?;
        Ok(())
    }

    #[test]
    fn properties_that_stay_make_the_step_fail() -> TestResult {
        let dir = temp_dir("framework-props")?;
        let writer = WriterService::new(FakePorts::new());
        let framework = || FrameworkRun {
            items: Vec::new(),
            props_cleared: false,
        };
        assert!(run_restore(&dir, &writer, 5_000, &framework).is_err());
        Ok(())
    }
}
