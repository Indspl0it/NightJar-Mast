//! The mutation log: one durable JSON line per state, torn tails, damage, compaction, bounds.

use std::fs;
use std::path::PathBuf;

use nj_writer::gate::MutationKind;
use nj_writer::log::entry::{Entry, EntryError, EntryState, MAX_VALUE_BYTES, Value};
use nj_writer::log::{
    JOURNAL_DIR, LOG_FILE, LogError, MAX_LOG_BYTES, MutationLog, QUARANTINE_FILE,
};

use crate::support::{TestResult, temp_state_dir};

fn entry(txn: u64, target: &str, state: EntryState) -> Entry {
    Entry {
        txn,
        ts: 1_000,
        kind: MutationKind::Efs2,
        target: target.to_owned(),
        prev: Value::Absent,
        new: Value::Bytes(vec![0x01]),
        state,
    }
}

#[test]
fn append_writes_one_json_line_with_every_field() -> TestResult {
    let state = temp_state_dir("log-line")?;
    let mut log = MutationLog::open(&state)?;
    let mut first = entry(
        7,
        "efs:/nv/item_files/test/feature_flag",
        EntryState::Pending,
    );
    first.prev = Value::Bytes(vec![0x00, 0xab]);
    log.append(&first)?;
    let text = fs::read_to_string(state.join(JOURNAL_DIR).join(LOG_FILE))?;
    assert!(text.ends_with('\n'));
    assert_eq!(text.lines().count(), 1);
    let json: serde_json::Value = serde_json::from_str(text.trim_end())?;
    assert_eq!(json.get("txn"), Some(&serde_json::json!(7)));
    assert_eq!(json.get("ts"), Some(&serde_json::json!(1_000)));
    assert_eq!(json.get("kind"), Some(&serde_json::json!("efs2")));
    assert_eq!(
        json.get("target"),
        Some(&serde_json::json!("efs:/nv/item_files/test/feature_flag"))
    );
    assert_eq!(json.get("prev"), Some(&serde_json::json!("00ab")));
    assert_eq!(json.get("new"), Some(&serde_json::json!("01")));
    assert_eq!(json.get("state"), Some(&serde_json::json!("pending")));
    Ok(())
}

#[test]
fn absent_values_are_written_as_absent() -> TestResult {
    let state = temp_state_dir("log-absent")?;
    let mut log = MutationLog::open(&state)?;
    let mut remove = entry(8, "efs:/x", EntryState::Pending);
    remove.prev = Value::Bytes(vec![1]);
    remove.new = Value::Absent;
    log.append(&remove)?;
    let text = fs::read_to_string(log.path())?;
    assert!(text.contains("\"new\":\"ABSENT\""));
    assert_eq!(log.scan()?.entries, [remove]);
    Ok(())
}

#[test]
fn scan_reads_back_every_entry_in_order() -> TestResult {
    let state = temp_state_dir("log-scan")?;
    let mut log = MutationLog::open(&state)?;
    let entries = [
        entry(1, "efs:/a", EntryState::Pending),
        entry(1, "efs:/a", EntryState::Verified),
        entry(2, "efs:/b", EntryState::Pending),
    ];
    for e in &entries {
        log.append(e)?;
    }
    let scan = log.scan()?;
    assert_eq!(scan.entries, entries);
    assert_eq!(scan.damaged_lines, 0);
    assert!(!scan.torn_tail);
    Ok(())
}

#[test]
fn absent_log_is_an_empty_scan() -> TestResult {
    let state = temp_state_dir("log-none")?;
    let scan = MutationLog::open(&state)?.scan()?;
    assert!(scan.entries.is_empty());
    Ok(())
}

#[test]
fn open_entries_are_the_latest_pending_or_verified_state() -> TestResult {
    let state = temp_state_dir("log-open")?;
    let mut log = MutationLog::open(&state)?;
    for e in [
        entry(1, "efs:/a", EntryState::Pending),
        entry(2, "efs:/b", EntryState::Pending),
        entry(1, "efs:/a", EntryState::Verified),
        entry(3, "efs:/c", EntryState::Pending),
        entry(2, "efs:/b", EntryState::Failed),
        entry(3, "efs:/c", EntryState::Verified),
        entry(3, "efs:/c", EntryState::Restored),
        entry(4, "efs:/d", EntryState::Pending),
    ] {
        log.append(&e)?;
    }
    let open = log.scan()?.open_entries();
    assert_eq!(
        open,
        [
            entry(1, "efs:/a", EntryState::Verified),
            entry(4, "efs:/d", EntryState::Pending)
        ]
    );
    Ok(())
}

#[test]
fn torn_tail_is_never_used_and_the_next_append_cuts_it() -> TestResult {
    let state = temp_state_dir("log-torn")?;
    let mut log = MutationLog::open(&state)?;
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    // A power loss in the middle of the next append leaves half a line.
    let mut bytes = fs::read(log.path())?;
    bytes.extend_from_slice(b"{\"txn\":2,\"ts\":1");
    fs::write(log.path(), &bytes)?;

    let scan = log.scan()?;
    assert!(scan.torn_tail);
    assert_eq!(scan.entries.len(), 1);
    assert_eq!(scan.damaged_lines, 0);

    log.append(&entry(3, "efs:/c", EntryState::Pending))?;
    let scan = log.scan()?;
    assert!(!scan.torn_tail);
    assert_eq!(scan.damaged_lines, 0);
    assert_eq!(scan.entries.len(), 2);
    Ok(())
}

#[test]
fn complete_line_that_parses_as_json_but_cut_short_is_still_torn() -> TestResult {
    // Even a cut line that happens to be a valid entry is not used: its sync never returned.
    let state = temp_state_dir("log-torn-valid")?;
    let mut log = MutationLog::open(&state)?;
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    let text = fs::read_to_string(log.path())?;
    fs::write(log.path(), text.trim_end_matches('\n'))?;
    let scan = log.scan()?;
    assert!(scan.torn_tail);
    assert!(scan.entries.is_empty());
    Ok(())
}

/// The four damaged lines that the damage tests add: not JSON, transaction 0, a bad value and an
/// unknown field.
const DAMAGED: &[&[u8]] = &[
    b"not json\n",
    b"{\"txn\":0,\"ts\":1,\"kind\":\"efs2\",\"target\":\"efs:/b\",\"prev\":\"ABSENT\",\"new\":\"01\",\"state\":\"pending\"}\n",
    b"{\"txn\":2,\"ts\":1,\"kind\":\"efs2\",\"target\":\"efs:/b\",\"prev\":\"ZZ\",\"new\":\"01\",\"state\":\"pending\"}\n",
    b"{\"txn\":2,\"ts\":1,\"kind\":\"efs2\",\"target\":\"efs:/b\",\"prev\":\"ABSENT\",\"new\":\"01\",\"state\":\"pending\",\"extra\":1}\n",
];

/// A state directory and its log, opened fresh.
type DamagedLog = Result<(PathBuf, MutationLog), Box<dyn std::error::Error>>;

/// A log with entries 1 and 3 pending, then the damaged lines, opened fresh.
fn damaged_log(tag: &str) -> DamagedLog {
    let state = temp_state_dir(tag)?;
    let mut log = MutationLog::open(&state)?;
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    log.append(&entry(3, "efs:/c", EntryState::Pending))?;
    let mut bytes = fs::read(log.path())?;
    for line in DAMAGED {
        bytes.extend_from_slice(line);
    }
    fs::write(log.path(), &bytes)?;
    let log = MutationLog::open(&state)?;
    Ok((state, log))
}

#[test]
fn damaged_lines_are_counted_at_open_and_block_compaction() -> TestResult {
    let (_state, mut log) = damaged_log("log-damaged")?;
    assert_eq!(log.damaged_lines(), 4);
    let scan = log.scan()?;
    assert_eq!(scan.damaged_lines, 4);
    assert_eq!(scan.entries.len(), 2);
    assert!(matches!(log.compact(), Err(LogError::Damaged(4))));
    assert_eq!(log.damaged_lines(), 4);
    Ok(())
}

#[test]
fn a_damaged_log_still_records_new_mutations_and_results() -> TestResult {
    let (_state, mut log) = damaged_log("log-damaged-append")?;
    // A new mutation starts as usual: its pending line is written.
    log.append(&entry(4, "efs:/d", EntryState::Pending))?;
    // A mutation that already started, and restore-all, record their result.
    log.append(&entry(1, "efs:/a", EntryState::Verified))?;
    log.append(&entry(3, "efs:/c", EntryState::Restored))?;
    let scan = log.scan()?;
    assert_eq!(scan.entries.len(), 5);
    assert!(scan.entries.iter().any(|e| e.txn == 4));
    assert_eq!(scan.damaged_lines, 4);
    Ok(())
}

#[test]
fn quarantine_keeps_damaged_lines_and_clears_the_damage() -> TestResult {
    let (state, mut log) = damaged_log("log-quarantine")?;
    let open = log.scan()?.open_entries();
    assert_eq!(log.quarantine_damaged()?, 4);
    assert_eq!(log.damaged_lines(), 0);
    // The damaged lines are kept, byte for byte, for a person to read.
    let kept = fs::read(state.join(JOURNAL_DIR).join(QUARANTINE_FILE))?;
    assert_eq!(kept, DAMAGED.concat());
    // The log keeps every valid open entry and has no damage left.
    let scan = log.scan()?;
    assert_eq!(scan.damaged_lines, 0);
    assert_eq!(scan.open_entries(), open);
    // New mutations can start again.
    log.append(&entry(4, "efs:/d", EntryState::Pending))?;
    // A second call finds nothing and leaves the quarantine file as it is.
    assert_eq!(log.quarantine_damaged()?, 0);
    assert_eq!(
        fs::read(state.join(JOURNAL_DIR).join(QUARANTINE_FILE))?,
        DAMAGED.concat()
    );
    Ok(())
}

#[test]
fn quarantine_adds_to_earlier_damaged_lines() -> TestResult {
    let (state, mut log) = damaged_log("log-quarantine-twice")?;
    log.quarantine_damaged()?;
    let mut bytes = fs::read(log.path())?;
    bytes.extend_from_slice(b"still not json\n");
    fs::write(log.path(), &bytes)?;
    let mut log = MutationLog::open(&state)?;
    assert_eq!(log.damaged_lines(), 1);
    assert_eq!(log.quarantine_damaged()?, 1);
    let mut expected = DAMAGED.concat();
    expected.extend_from_slice(b"still not json\n");
    assert_eq!(
        fs::read(state.join(JOURNAL_DIR).join(QUARANTINE_FILE))?,
        expected
    );
    Ok(())
}

#[test]
fn full_quarantine_file_keeps_the_log_damaged() -> TestResult {
    let (state, mut log) = damaged_log("log-quarantine-full")?;
    let quarantine = state.join(JOURNAL_DIR).join(QUARANTINE_FILE);
    let full = vec![b'x'; usize::try_from(MAX_LOG_BYTES)?];
    fs::write(&quarantine, &full)?;
    assert!(matches!(
        log.quarantine_damaged(),
        Err(LogError::QuarantineFull)
    ));
    assert_eq!(log.damaged_lines(), 4);
    assert_eq!(log.scan()?.damaged_lines, 4);
    assert_eq!(fs::metadata(&quarantine)?.len(), MAX_LOG_BYTES);
    Ok(())
}

#[test]
fn quarantine_of_an_absent_or_clean_log_does_nothing() -> TestResult {
    let state = temp_state_dir("log-quarantine-clean")?;
    let mut log = MutationLog::open(&state)?;
    assert_eq!(log.quarantine_damaged()?, 0);
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    assert_eq!(log.quarantine_damaged()?, 0);
    assert!(!state.join(JOURNAL_DIR).join(QUARANTINE_FILE).exists());
    Ok(())
}

#[test]
fn open_creates_nothing_and_append_creates_missing_directories() -> TestResult {
    let state = temp_state_dir("log-dirs")?.join("missing").join("state");
    let mut log = MutationLog::open(&state)?;
    assert!(!state.exists());
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    assert!(state.join(JOURNAL_DIR).is_dir());
    assert_eq!(log.scan()?.entries.len(), 1);
    Ok(())
}

#[test]
fn compaction_keeps_open_entries_and_drops_closed_ones() -> TestResult {
    let state = temp_state_dir("log-compact")?;
    let mut log = MutationLog::open(&state)?;
    for e in [
        entry(1, "efs:/a", EntryState::Pending),
        entry(1, "efs:/a", EntryState::Verified),
        entry(2, "efs:/b", EntryState::Pending),
        entry(2, "efs:/b", EntryState::Failed),
        entry(3, "efs:/c", EntryState::Pending),
    ] {
        log.append(&e)?;
    }
    let before = log.scan()?.open_entries();
    log.compact()?;
    let scan = log.scan()?;
    assert_eq!(scan.entries, before);
    assert_eq!(scan.open_entries(), before);
    let names: Vec<String> = fs::read_dir(state.join(JOURNAL_DIR))?
        .filter_map(Result::ok)
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .collect();
    assert_eq!(names, [LOG_FILE]);
    Ok(())
}

#[test]
fn full_log_compacts_then_refuses_when_only_open_entries_remain() -> TestResult {
    let state = temp_state_dir("log-full")?;
    let one_line =
        u64::try_from(entry(1, "efs:/a", EntryState::Pending).target.len())?.saturating_add(120);
    let mut log = MutationLog::open_with_limit(&state, one_line.saturating_mul(3))?;
    // Closed entries make room after compaction.
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    log.append(&entry(1, "efs:/a", EntryState::Failed))?;
    log.append(&entry(2, "efs:/b", EntryState::Pending))?;
    log.append(&entry(3, "efs:/c", EntryState::Pending))?;
    let open = log.scan()?.open_entries();
    assert_eq!(open.len(), 2);
    // Now only open entries remain, and the limit is reached.
    let mut refused = false;
    for txn in 4..10 {
        match log.append(&entry(txn, "efs:/d", EntryState::Pending)) {
            Ok(()) => {}
            Err(LogError::Full) => {
                refused = true;
                break;
            }
            Err(other) => return Err(other.into()),
        }
    }
    assert!(refused);
    // No open entry was dropped.
    let scan = log.scan()?;
    for e in &open {
        assert!(scan.open_entries().contains(e));
    }
    assert!(u64::try_from(fs::read(log.path())?.len())? <= one_line.saturating_mul(3));
    Ok(())
}

#[test]
fn invalid_entries_are_refused() -> TestResult {
    let state = temp_state_dir("log-invalid")?;
    let mut log = MutationLog::open(&state)?;
    let mut no_txn = entry(0, "efs:/a", EntryState::Pending);
    assert!(matches!(
        log.append(&no_txn),
        Err(LogError::Entry(EntryError::NoTxn))
    ));
    no_txn.txn = 1;
    let long = "x".repeat(513);
    for target in ["", "efs:/a\nnext", long.as_str()] {
        no_txn.target = target.to_owned();
        assert!(matches!(
            log.append(&no_txn),
            Err(LogError::Entry(EntryError::BadTarget))
        ));
    }
    let mut big = entry(1, "efs:/a", EntryState::Pending);
    big.new = Value::Bytes(vec![0; MAX_VALUE_BYTES.saturating_add(1)]);
    assert!(matches!(
        log.append(&big),
        Err(LogError::Entry(EntryError::ValueTooLarge))
    ));
    big.new = Value::Bytes(vec![0xEE; MAX_VALUE_BYTES]);
    log.append(&big)?;
    assert_eq!(log.scan()?.entries, [big]);
    Ok(())
}

#[cfg(unix)]
#[test]
fn log_file_and_directory_are_private() -> TestResult {
    use std::os::unix::fs::PermissionsExt;
    let state = temp_state_dir("log-mode")?;
    let mut log = MutationLog::open(&state)?;
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    assert_eq!(
        fs::metadata(state.join(JOURNAL_DIR))?.permissions().mode() & 0o777,
        0o700
    );
    assert_eq!(
        fs::metadata(log.path())?.permissions().mode() & 0o777,
        0o600
    );
    Ok(())
}

#[test]
fn an_append_waits_while_another_thread_holds_the_journal_lock() -> TestResult {
    use std::sync::mpsc;
    use std::thread;
    use std::time::Duration;

    let state = temp_state_dir("log-lock-append")?;
    let mut log = MutationLog::open(&state)?;
    let guard = nj_core::lock_journal();
    let (tx, rx) = mpsc::channel::<Result<(), LogError>>();
    let worker = thread::spawn(move || {
        let result = log.append(&entry(1, "efs:/a", EntryState::Pending));
        let _ = tx.send(result);
    });
    // The append cannot finish while this thread holds the lock, and nothing is written.
    assert!(rx.recv_timeout(Duration::from_millis(200)).is_err());
    let path = state.join(JOURNAL_DIR).join(LOG_FILE);
    assert!(!path.exists());
    drop(guard);
    let done = rx.recv_timeout(Duration::from_secs(5))?;
    assert!(done.is_ok());
    assert!(worker.join().is_ok());
    assert_eq!(fs::read_to_string(path)?.lines().count(), 1);
    Ok(())
}

#[test]
fn compact_and_quarantine_wait_for_the_journal_lock_and_nest_inside_it() -> TestResult {
    use std::sync::mpsc;
    use std::thread;
    use std::time::Duration;

    let state = temp_state_dir("log-lock-compact")?;
    let mut log = MutationLog::open(&state)?;
    log.append(&entry(1, "efs:/a", EntryState::Pending))?;
    // A caller that holds the lock (the server around a restore) can still use the log.
    {
        let _held = nj_core::lock_journal();
        log.compact()?;
        assert_eq!(log.quarantine_damaged()?, 0);
        log.append(&entry(2, "efs:/b", EntryState::Pending))?;
    }
    let guard = nj_core::lock_journal();
    let (tx, rx) = mpsc::channel::<Result<(), LogError>>();
    let worker = thread::spawn(move || {
        let result = log.compact();
        let _ = tx.send(result);
    });
    assert!(rx.recv_timeout(Duration::from_millis(200)).is_err());
    drop(guard);
    assert!(rx.recv_timeout(Duration::from_secs(5))?.is_ok());
    assert!(worker.join().is_ok());
    Ok(())
}
