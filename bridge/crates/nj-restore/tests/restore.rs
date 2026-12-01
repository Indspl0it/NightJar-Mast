//! Restore-all from the mutation log: order, results, idempotence, damage and the report.

use std::collections::BTreeMap;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nj_restore::report::{
    self, DELIVERED_FILE, MAX_REPORTS, RESTORE_DIR, Source, undelivered_reports,
};
use nj_restore::{
    EXIT_ALL_REVERTED, EXIT_NOT_ALL_REVERTED, ItemResult, Quarantine, Reverter, restore_all,
};
use nj_writer::efs2::RevertOutcome;
use nj_writer::gate::MutationKind;
use nj_writer::log::entry::{Entry, EntryState, Value};
use nj_writer::log::{JOURNAL_DIR, LOG_FILE, MutationLog, QUARANTINE_FILE};

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn temp_state_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR"))
        .join(format!("nj-restore-{tag}-{}-{n}", std::process::id()));
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

fn entry(txn: u64, kind: MutationKind, target: &str, prev: Value, state: EntryState) -> Entry {
    Entry {
        txn,
        ts: txn,
        kind,
        target: target.to_owned(),
        prev,
        new: Value::Bytes(vec![0xEE]),
        state,
    }
}

fn now() -> u64 {
    99
}

/// What the fake does for one target.
#[derive(Clone, Copy)]
enum Behaviour {
    /// Puts the prior value back and closes the entry.
    Revert,
    /// The target already holds the prior value; closes the entry.
    AlreadyPrior,
    /// Puts the prior value back but cannot write the closing line.
    Unrecorded,
    /// The prior value does not come back.
    Fail,
    /// The revert is not allowed.
    Refuse,
    /// Another revert closed the entry first.
    NotOpen,
}

/// A reverter that keeps the device values in a map and closes entries like the writer does.
struct FakeReverter {
    state_dir: PathBuf,
    behaviour: BTreeMap<String, Behaviour>,
    device: BTreeMap<String, Value>,
    calls: Vec<u64>,
}

impl FakeReverter {
    fn new(state_dir: &Path) -> Self {
        Self {
            state_dir: state_dir.to_path_buf(),
            behaviour: BTreeMap::new(),
            device: BTreeMap::new(),
            calls: Vec::new(),
        }
    }

    fn close(&self, entry: &Entry) -> bool {
        let Ok(mut log) = MutationLog::open(&self.state_dir) else {
            return false;
        };
        let closed = Entry {
            state: EntryState::Restored,
            ..entry.clone()
        };
        log.append(&closed).is_ok()
    }
}

impl Reverter for FakeReverter {
    fn revert(&mut self, entry: &Entry) -> RevertOutcome {
        self.calls.push(entry.txn);
        let behaviour = self
            .behaviour
            .get(&entry.target)
            .copied()
            .unwrap_or(Behaviour::Revert);
        match behaviour {
            Behaviour::Revert => {
                self.device.insert(entry.target.clone(), entry.prev.clone());
                RevertOutcome::Reverted {
                    recorded: self.close(entry),
                }
            }
            Behaviour::AlreadyPrior => RevertOutcome::AlreadyPrior {
                recorded: self.close(entry),
            },
            Behaviour::Unrecorded => {
                self.device.insert(entry.target.clone(), entry.prev.clone());
                RevertOutcome::Reverted { recorded: false }
            }
            Behaviour::Fail => RevertOutcome::Failed("the prior value is not in place"),
            Behaviour::Refuse => RevertOutcome::Refused("the target is banned"),
            Behaviour::NotOpen => RevertOutcome::NotOpen,
        }
    }
}

fn open_targets(state_dir: &Path) -> Result<Vec<String>, Box<dyn std::error::Error>> {
    let log = MutationLog::open(state_dir)?;
    Ok(log
        .scan()?
        .open_entries()
        .into_iter()
        .map(|entry| entry.target)
        .collect())
}

fn append_raw(state_dir: &Path, text: &str) -> TestResult {
    let mut file = OpenOptions::new()
        .append(true)
        .open(state_dir.join(JOURNAL_DIR).join(LOG_FILE))?;
    file.write_all(text.as_bytes())?;
    Ok(())
}

/// Every kind of change the writer records, open and closed.
fn seed_mixed_log(state_dir: &Path) -> TestResult {
    let mut log = MutationLog::open(state_dir)?;
    log.append(&entry(
        1,
        MutationKind::Efs2,
        "efs:/nv/item_files/test/flag",
        Value::Bytes(vec![0x01]),
        EntryState::Verified,
    ))?;
    log.append(&entry(
        2,
        MutationKind::Efs2,
        "efs:/nv/item_files/test/new_file",
        Value::Absent,
        EntryState::Pending,
    ))?;
    log.append(&entry(
        3,
        MutationKind::Qmi,
        "qmi:3:0x0033",
        Value::Bytes(vec![0x5C, 0x00]),
        EntryState::Verified,
    ))?;
    log.append(&entry(
        4,
        MutationKind::NetworkType,
        "network_type:sim0",
        Value::Bytes(0x0008_9004_u64.to_le_bytes().to_vec()),
        EntryState::Verified,
    ))?;
    log.append(&entry(
        5,
        MutationKind::Overlay,
        "overlay:gnss",
        Value::Bytes(b"mtp,adb".to_vec()),
        EntryState::Verified,
    ))?;
    // Closed entries are never reverted again.
    log.append(&entry(
        6,
        MutationKind::Efs2,
        "efs:/nv/item_files/test/closed",
        Value::Bytes(vec![0x02]),
        EntryState::Verified,
    ))?;
    log.append(&entry(
        6,
        MutationKind::Efs2,
        "efs:/nv/item_files/test/closed",
        Value::Bytes(vec![0x02]),
        EntryState::Restored,
    ))?;
    log.append(&entry(
        7,
        MutationKind::Efs2,
        "efs:/nv/item_files/test/failed",
        Value::Bytes(vec![0x03]),
        EntryState::Failed,
    ))?;
    Ok(())
}

#[test]
fn every_open_entry_is_reverted_newest_first() -> TestResult {
    let state = temp_state_dir("order")?;
    seed_mixed_log(&state)?;
    let mut reverter = FakeReverter::new(&state);

    let run = restore_all(&state, &mut reverter, &now);

    assert_eq!(reverter.calls, vec![5, 4, 3, 2, 1]);
    let txns: Vec<u64> = run.items.iter().map(|item| item.txn).collect();
    assert_eq!(txns, vec![5, 4, 3, 2, 1]);
    assert!(run.items.iter().all(|item| matches!(
        item.result,
        ItemResult::Reverted {
            already_prior: false,
            recorded: true
        }
    )));
    assert_eq!(
        reverter.device.get("efs:/nv/item_files/test/new_file"),
        Some(&Value::Absent)
    );
    assert_eq!(
        reverter.device.get("network_type:sim0"),
        Some(&Value::Bytes(0x0008_9004_u64.to_le_bytes().to_vec()))
    );
    assert!(run.all_reverted());
    assert_eq!(run.exit_code(), EXIT_ALL_REVERTED);
    assert_eq!(run.open_count(), 0);
    assert!(open_targets(&state)?.is_empty());
    Ok(())
}

#[test]
fn a_second_run_changes_nothing() -> TestResult {
    let state = temp_state_dir("twice")?;
    seed_mixed_log(&state)?;
    let mut first = FakeReverter::new(&state);
    let first_run = restore_all(&state, &mut first, &now);
    assert_eq!(first_run.exit_code(), EXIT_ALL_REVERTED);
    let log_after_first = fs::read(state.join(JOURNAL_DIR).join(LOG_FILE))?;

    let mut second = FakeReverter::new(&state);
    let second_run = restore_all(&state, &mut second, &now);

    assert!(second.calls.is_empty());
    assert!(second.device.is_empty());
    assert!(second_run.items.is_empty());
    assert_eq!(second_run.exit_code(), EXIT_ALL_REVERTED);
    assert_eq!(
        fs::read(state.join(JOURNAL_DIR).join(LOG_FILE))?,
        log_after_first
    );
    Ok(())
}

#[test]
fn an_absent_log_has_nothing_to_restore() -> TestResult {
    let state = temp_state_dir("absent")?;
    let mut reverter = FakeReverter::new(&state);

    let run = restore_all(&state, &mut reverter, &now);

    assert!(run.items.is_empty());
    assert!(reverter.calls.is_empty());
    assert_eq!(run.log_error, None);
    assert_eq!(run.exit_code(), EXIT_ALL_REVERTED);
    assert!(!state.join(JOURNAL_DIR).exists());
    Ok(())
}

#[test]
fn a_failed_revert_stays_open_with_its_reason_and_is_tried_again() -> TestResult {
    let state = temp_state_dir("failed")?;
    seed_mixed_log(&state)?;
    let mut reverter = FakeReverter::new(&state);
    reverter
        .behaviour
        .insert("qmi:3:0x0033".to_owned(), Behaviour::Fail);
    reverter
        .behaviour
        .insert("overlay:gnss".to_owned(), Behaviour::Refuse);

    let run = restore_all(&state, &mut reverter, &now);

    // A failure does not stop the reverts of the older entries.
    assert_eq!(reverter.calls, vec![5, 4, 3, 2, 1]);
    let failed: Vec<(u64, ItemResult)> = run
        .items
        .iter()
        .filter(|item| !item.is_closed())
        .map(|item| (item.txn, item.result))
        .collect();
    assert_eq!(
        failed,
        vec![
            (
                5,
                ItemResult::RevertFailed {
                    reason: "the target is banned"
                }
            ),
            (
                3,
                ItemResult::RevertFailed {
                    reason: "the prior value is not in place"
                }
            ),
        ]
    );
    assert!(!run.all_reverted());
    assert_eq!(run.exit_code(), EXIT_NOT_ALL_REVERTED);
    assert_eq!(run.open_count(), 2);
    assert_eq!(open_targets(&state)?, vec!["qmi:3:0x0033", "overlay:gnss"]);

    let mut retry = FakeReverter::new(&state);
    let second = restore_all(&state, &mut retry, &now);
    assert_eq!(retry.calls, vec![5, 3]);
    assert_eq!(second.exit_code(), EXIT_ALL_REVERTED);
    Ok(())
}

#[test]
fn a_target_already_at_its_prior_value_counts_as_reverted() -> TestResult {
    let state = temp_state_dir("prior")?;
    seed_mixed_log(&state)?;
    let mut reverter = FakeReverter::new(&state);
    reverter.behaviour.insert(
        "efs:/nv/item_files/test/flag".to_owned(),
        Behaviour::AlreadyPrior,
    );
    reverter
        .behaviour
        .insert("network_type:sim0".to_owned(), Behaviour::NotOpen);

    let run = restore_all(&state, &mut reverter, &now);

    let flag = run.items.iter().find(|item| item.txn == 1);
    assert_eq!(
        flag.map(|item| item.result),
        Some(ItemResult::Reverted {
            already_prior: true,
            recorded: true
        })
    );
    let closed_first = run.items.iter().find(|item| item.txn == 4);
    assert_eq!(
        closed_first.map(|item| item.result),
        Some(ItemResult::AlreadyClosed)
    );
    assert_eq!(closed_first.and_then(|item| item.readback()), None);
    assert_eq!(run.exit_code(), EXIT_ALL_REVERTED);
    Ok(())
}

#[test]
fn a_revert_without_its_closing_line_is_not_complete() -> TestResult {
    let state = temp_state_dir("unrecorded")?;
    seed_mixed_log(&state)?;
    let mut reverter = FakeReverter::new(&state);
    reverter
        .behaviour
        .insert("overlay:gnss".to_owned(), Behaviour::Unrecorded);

    let run = restore_all(&state, &mut reverter, &now);

    let overlay = run.items.iter().find(|item| item.txn == 5);
    assert_eq!(
        overlay.map(|item| item.result),
        Some(ItemResult::Reverted {
            already_prior: false,
            recorded: false
        })
    );
    assert_eq!(run.exit_code(), EXIT_NOT_ALL_REVERTED);
    assert_eq!(open_targets(&state)?, vec!["overlay:gnss"]);
    Ok(())
}

#[test]
fn a_modem_restart_entry_is_closed_without_a_device_action() -> TestResult {
    let state = temp_state_dir("reset")?;
    let mut log = MutationLog::open(&state)?;
    log.append(&entry(
        9,
        MutationKind::ModemReset,
        "modem_reset",
        Value::Absent,
        EntryState::Pending,
    ))?;
    let mut reverter = FakeReverter::new(&state);

    let run = restore_all(&state, &mut reverter, &now);

    assert!(reverter.calls.is_empty());
    assert_eq!(
        run.items.first().map(|item| item.result),
        Some(ItemResult::Reverted {
            already_prior: true,
            recorded: true
        })
    );
    assert_eq!(run.exit_code(), EXIT_ALL_REVERTED);
    let scan = MutationLog::open(&state)?.scan()?;
    let last = scan.entries.last().ok_or("no closing line")?;
    assert_eq!(last.state, EntryState::Restored);
    assert_eq!(last.ts, 99);
    Ok(())
}

#[test]
fn damaged_lines_move_to_quarantine_only_when_every_entry_closed() -> TestResult {
    let state = temp_state_dir("damaged-ok")?;
    seed_mixed_log(&state)?;
    append_raw(&state, "{\"not\":\"an entry\"}\n")?;
    let mut reverter = FakeReverter::new(&state);

    let run = restore_all(&state, &mut reverter, &now);

    assert_eq!(run.damaged_lines, 1);
    assert_eq!(run.quarantine, Quarantine::Moved(1));
    assert_eq!(run.exit_code(), EXIT_ALL_REVERTED);
    assert!(state.join(JOURNAL_DIR).join(QUARANTINE_FILE).exists());
    assert_eq!(MutationLog::open(&state)?.damaged_lines(), 0);
    Ok(())
}

#[test]
fn damaged_lines_stay_when_an_entry_is_still_open() -> TestResult {
    let state = temp_state_dir("damaged-open")?;
    seed_mixed_log(&state)?;
    append_raw(&state, "{\"not\":\"an entry\"}\n")?;
    let mut reverter = FakeReverter::new(&state);
    reverter
        .behaviour
        .insert("network_type:sim0".to_owned(), Behaviour::Fail);

    let run = restore_all(&state, &mut reverter, &now);

    assert!(matches!(run.quarantine, Quarantine::Kept(_)));
    assert_eq!(run.exit_code(), EXIT_NOT_ALL_REVERTED);
    assert!(!state.join(JOURNAL_DIR).join(QUARANTINE_FILE).exists());
    assert_eq!(MutationLog::open(&state)?.damaged_lines(), 1);
    Ok(())
}

#[test]
fn a_torn_last_line_does_not_stop_the_restore() -> TestResult {
    let state = temp_state_dir("torn")?;
    seed_mixed_log(&state)?;
    append_raw(&state, "{\"txn\":8,\"ts\":8")?;
    let mut reverter = FakeReverter::new(&state);

    let run = restore_all(&state, &mut reverter, &now);

    assert!(run.torn_tail);
    assert_eq!(reverter.calls, vec![5, 4, 3, 2, 1]);
    assert_eq!(run.exit_code(), EXIT_ALL_REVERTED);
    Ok(())
}

#[test]
fn an_unreadable_log_reverts_nothing_and_is_not_complete() -> TestResult {
    let state = temp_state_dir("unreadable")?;
    // A directory where the log file belongs cannot be read as a file.
    fs::create_dir_all(state.join(JOURNAL_DIR).join(LOG_FILE))?;
    let mut reverter = FakeReverter::new(&state);

    let run = restore_all(&state, &mut reverter, &now);

    assert!(reverter.calls.is_empty());
    assert!(run.log_error.is_some());
    assert_eq!(run.exit_code(), EXIT_NOT_ALL_REVERTED);
    Ok(())
}

#[test]
fn the_report_lists_every_entry_result_in_revert_order() -> TestResult {
    let state = temp_state_dir("report")?;
    seed_mixed_log(&state)?;
    let mut reverter = FakeReverter::new(&state);
    reverter
        .behaviour
        .insert("qmi:3:0x0033".to_owned(), Behaviour::Fail);
    let run = restore_all(&state, &mut reverter, &now);

    let path = report::write_report(&state, &run, Source::Cli, 1_700_000_000_000)?;

    assert_eq!(
        path,
        state.join(RESTORE_DIR).join("restore-1700000000000.json")
    );
    let json: serde_json::Value = serde_json::from_slice(&fs::read(&path)?)?;
    assert_eq!(json["version"], 1);
    assert_eq!(json["source"], "cli");
    assert_eq!(json["all_reverted"], false);
    assert_eq!(json["exit_code"], 2);
    assert_eq!(json["log"]["error"], serde_json::Value::Null);
    let entries = json["entries"].as_array().ok_or("no entries")?;
    let txns: Vec<u64> = entries.iter().filter_map(|e| e["txn"].as_u64()).collect();
    assert_eq!(txns, vec![5, 4, 3, 2, 1]);
    let qmi = entries.get(2).ok_or("no QMI entry")?;
    assert_eq!(qmi["kind"], "qmi");
    assert_eq!(qmi["result"], "revert_failed");
    assert_eq!(qmi["reason"], "the prior value is not in place");
    assert_eq!(qmi["readback"], serde_json::Value::Null);
    let new_file = entries.get(3).ok_or("no new file entry")?;
    assert_eq!(new_file["result"], "reverted");
    assert_eq!(new_file["readback"], "ABSENT");
    let flag = entries.get(4).ok_or("no flag entry")?;
    assert_eq!(flag["target"], "efs:/nv/item_files/test/flag");
    assert_eq!(flag["readback"], "01");
    assert_eq!(flag["recorded"], true);
    Ok(())
}

#[test]
fn a_report_name_in_use_moves_to_the_next_millisecond() -> TestResult {
    let state = temp_state_dir("report-name")?;
    let mut reverter = FakeReverter::new(&state);
    let run = restore_all(&state, &mut reverter, &now);

    let first = report::write_report(&state, &run, Source::Cli, 5)?;
    let second = report::write_report(&state, &run, Source::Cli, 5)?;

    assert_eq!(first, state.join(RESTORE_DIR).join("restore-5.json"));
    assert_eq!(second, state.join(RESTORE_DIR).join("restore-6.json"));
    let json: serde_json::Value = serde_json::from_slice(&fs::read(&second)?)?;
    assert_eq!(json["unix_ms"], 6);
    Ok(())
}

#[test]
fn only_the_newest_reports_are_kept() -> TestResult {
    let state = temp_state_dir("report-prune")?;
    let mut reverter = FakeReverter::new(&state);
    let run = restore_all(&state, &mut reverter, &now);
    let total = u64::try_from(MAX_REPORTS)?.saturating_add(3);

    for n in 1..=total {
        report::write_report(&state, &run, Source::Cli, n.saturating_mul(10))?;
    }

    let dir = state.join(RESTORE_DIR);
    let names: Vec<String> = fs::read_dir(&dir)?
        .filter_map(Result::ok)
        .filter_map(|e| e.file_name().to_str().map(str::to_owned))
        .filter(|name| name.starts_with("restore-"))
        .collect();
    assert_eq!(names.len(), MAX_REPORTS);
    assert!(!dir.join("restore-10.json").exists());
    assert!(!dir.join("restore-30.json").exists());
    assert!(dir.join("restore-40.json").exists());
    assert!(
        dir.join(format!("restore-{}.json", total.saturating_mul(10)))
            .exists()
    );
    Ok(())
}

#[test]
fn command_line_reports_wait_until_the_app_receives_them() -> TestResult {
    let state = temp_state_dir("delivery")?;
    seed_mixed_log(&state)?;
    let mut reverter = FakeReverter::new(&state);
    let run = restore_all(&state, &mut reverter, &now);
    report::write_report(&state, &run, Source::Cli, 100)?;
    // A restore that the app asked for already reached the app.
    report::write_report(&state, &run, Source::App, 200)?;

    let pending = undelivered_reports(&state)?;

    assert_eq!(pending.len(), 1);
    let first = pending.first().ok_or("no report")?;
    assert_eq!(first.unix_ms, 100);
    assert!(first.all_reverted);
    let txns: Vec<u64> = first.entries.iter().map(|e| e.txn).collect();
    assert_eq!(txns, vec![5, 4, 3, 2, 1]);
    assert!(first.entries.iter().all(|e| e.reverted));
    assert_eq!(
        first
            .entries
            .iter()
            .find(|e| e.txn == 2)
            .and_then(|e| e.readback.clone()),
        Some(Value::Absent)
    );

    report::mark_delivered(&state, 100)?;
    assert!(undelivered_reports(&state)?.is_empty());
    // The delivered time never goes back.
    report::mark_delivered(&state, 50)?;
    assert_eq!(
        fs::read_to_string(state.join(RESTORE_DIR).join(DELIVERED_FILE))?.trim(),
        "100"
    );

    report::write_report(&state, &run, Source::Cli, 300)?;
    let later = undelivered_reports(&state)?;
    assert_eq!(
        later.iter().map(|r| r.unix_ms).collect::<Vec<_>>(),
        vec![300]
    );
    Ok(())
}

#[test]
fn a_damaged_delivered_file_sends_the_reports_again() -> TestResult {
    let state = temp_state_dir("delivered-bad")?;
    let mut reverter = FakeReverter::new(&state);
    let run = restore_all(&state, &mut reverter, &now);
    report::write_report(&state, &run, Source::Cli, 100)?;
    fs::write(state.join(RESTORE_DIR).join(DELIVERED_FILE), "not a number")?;

    let pending = undelivered_reports(&state)?;

    assert_eq!(pending.len(), 1);
    Ok(())
}

#[test]
fn an_unparsable_report_is_left_out() -> TestResult {
    let state = temp_state_dir("report-bad")?;
    let mut reverter = FakeReverter::new(&state);
    let run = restore_all(&state, &mut reverter, &now);
    report::write_report(&state, &run, Source::Cli, 100)?;
    fs::write(state.join(RESTORE_DIR).join("restore-150.json"), "{")?;

    let pending = undelivered_reports(&state)?;

    assert_eq!(
        pending.iter().map(|r| r.unix_ms).collect::<Vec<_>>(),
        vec![100]
    );
    Ok(())
}

#[test]
fn no_report_directory_means_no_undelivered_report() -> TestResult {
    let state = temp_state_dir("report-none")?;
    assert!(undelivered_reports(&state)?.is_empty());
    Ok(())
}

#[test]
fn a_restore_holds_the_journal_lock_so_a_write_waits_for_it() -> TestResult {
    use std::sync::mpsc;
    use std::thread;
    use std::time::Duration;

    /// A reverter that blocks inside the revert until the test lets it go.
    struct Gate {
        inner: FakeReverter,
        entered: mpsc::Sender<()>,
        release: mpsc::Receiver<()>,
    }
    impl Reverter for Gate {
        fn revert(&mut self, entry: &Entry) -> RevertOutcome {
            let _ = self.entered.send(());
            let _ = self.release.recv_timeout(Duration::from_secs(5));
            self.inner.revert(entry)
        }
    }

    let state = temp_state_dir("lock")?;
    seed_mixed_log(&state)?;
    let (entered_tx, entered_rx) = mpsc::channel();
    let (release_tx, release_rx) = mpsc::channel();
    let mut gate = Gate {
        inner: FakeReverter::new(&state),
        entered: entered_tx,
        release: release_rx,
    };
    let restore_state = state.clone();
    let restore = thread::spawn(move || restore_all(&restore_state, &mut gate, &now));
    entered_rx.recv_timeout(Duration::from_secs(5))?;

    // A write that appends a new pending line now waits for the whole restore.
    let (done_tx, done_rx) = mpsc::channel();
    let write_state = state.clone();
    let writer = thread::spawn(move || {
        let result = MutationLog::open(&write_state).and_then(|mut log| {
            log.append(&entry(
                50,
                MutationKind::Efs2,
                "efs:/late",
                Value::Absent,
                EntryState::Pending,
            ))
        });
        let _ = done_tx.send(result.is_ok());
    });
    assert!(done_rx.recv_timeout(Duration::from_millis(300)).is_err());

    // Let every revert go on.
    for _ in 0..8 {
        let _ = release_tx.send(());
    }
    let run = restore.join().map_err(|_| "restore thread panicked")?;
    assert_eq!(run.items.len(), 5);
    assert!(done_rx.recv_timeout(Duration::from_secs(5))?);
    assert!(writer.join().is_ok());
    // The late line is in the log, after the restore closed its entries.
    assert!(open_targets(&state)?.contains(&"efs:/late".to_owned()));
    Ok(())
}
