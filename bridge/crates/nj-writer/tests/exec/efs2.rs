//! The EFS2 executor: the write sequence, the revert and every refusal, on a fake modem.

use nj_efs2::Efs2Client;
use nj_proto::v1::write_result::Status;
use nj_writer::efs2::{
    Efs2Executor, FILE_MODE, OPCODE_UNLINK, OPCODE_WRITE, RevertOutcome, TARGET_PREFIX,
    WRITE_OPEN_FLAGS,
};
use nj_writer::gate::MutationKind;
use nj_writer::log::MutationLog;
use nj_writer::log::entry::{Entry, EntryState, MAX_VALUE_BYTES, Value};

use crate::support::{
    BANNED_PATH, BIG_PATH, Env, FLAG_PATH, FakeModem, Node, TEST_PATH, TestResult, UNLISTED_PATH,
    WriteFault, ctx, efs_write, log_file, profile, temp_state_dir,
};

/// The open flags of the reference tool: `O_WRONLY | O_CREAT | O_TRUNC`.
const REFERENCE_FLAGS: u32 = 0x241;

struct Rig {
    executor: Efs2Executor<FakeModem>,
    log: MutationLog,
}

impl Rig {
    fn new(tag: &str, fake: FakeModem) -> Result<Self, Box<dyn std::error::Error>> {
        let dir = temp_state_dir(tag)?;
        let mut fake = fake;
        fake.log_path = Some(log_file(&dir));
        Ok(Self {
            executor: Efs2Executor::new(Efs2Client::new(fake)),
            log: MutationLog::open(&dir)?,
        })
    }

    fn fake(&mut self) -> &mut FakeModem {
        self.executor.client_mut().port_mut()
    }

    fn lines(&self) -> Result<Vec<Entry>, Box<dyn std::error::Error>> {
        Ok(self.log.scan()?.entries)
    }

    fn states(&self) -> Result<Vec<EntryState>, Box<dyn std::error::Error>> {
        Ok(self.lines()?.iter().map(|e| e.state).collect())
    }
}

fn fake_with(path: &str, bytes: &[u8]) -> FakeModem {
    let mut fake = FakeModem::new();
    fake.add(path, Node::File(bytes.to_vec()));
    fake
}

fn target(path: &str) -> String {
    format!("{TARGET_PREFIX}{path}")
}

#[test]
fn a_write_follows_the_reference_sequence_and_is_verified() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("sequence", fake_with(TEST_PATH, &[0x00]))?;
    let env = Env::normal();

    let result = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01, 0x02], Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &env,
    );

    assert_eq!(result.status(), Status::Written);
    assert_eq!(result.readback, vec![0x01, 0x02]);
    assert_eq!(result.txn_id, 7);
    assert_eq!(result.request_id, 42);
    assert_eq!(rig.fake().file(TEST_PATH), Some(vec![0x01, 0x02]));
    // OPEN with the reference flags and mode, then WRITE, then CLOSE.
    assert_eq!(WRITE_OPEN_FLAGS, REFERENCE_FLAGS);
    assert_eq!(rig.fake().write_opens, vec![(REFERENCE_FLAGS, FILE_MODE)]);
    let ops = rig.fake().opcodes();
    let write_at = ops
        .iter()
        .position(|op| *op == OPCODE_WRITE)
        .ok_or("no WRITE")?;
    assert_eq!(ops.iter().filter(|op| **op == OPCODE_WRITE).count(), 1);
    // OPEN right before the WRITE, CLOSE right after it, then OPEN and READ of the read-back.
    assert_eq!(ops.get(write_at.saturating_sub(1)), Some(&0x02));
    let after: Vec<u16> = ops
        .iter()
        .skip(write_at.saturating_add(1))
        .copied()
        .collect();
    assert_eq!(after.first(), Some(&0x03));
    assert!(after.windows(2).any(|w| w == [0x02, 0x04]));
    // The pending line was on disk before the change.
    assert_eq!(rig.fake().pending_before_change, vec![true]);
    let lines = rig.lines()?;
    assert_eq!(
        lines.iter().map(|e| e.state).collect::<Vec<_>>(),
        vec![EntryState::Pending, EntryState::Verified]
    );
    let last = lines.last().ok_or("no line")?;
    assert_eq!(last.kind, MutationKind::Efs2);
    assert_eq!(last.target, target(TEST_PATH));
    assert_eq!(last.prev, Value::Bytes(vec![0x00]));
    assert_eq!(last.new, Value::Bytes(vec![0x01, 0x02]));
    assert_eq!(last.txn, 7);
    Ok(())
}

#[test]
fn a_write_creates_an_absent_file_when_absent_is_expected() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("create", FakeModem::new())?;

    let result = rig.executor.execute(
        &efs_write(FLAG_PATH, &[0x01], None),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::Written);
    assert_eq!(rig.fake().file(FLAG_PATH), Some(vec![0x01]));
    let last = rig.lines()?.pop().ok_or("no line")?;
    assert_eq!(last.prev, Value::Absent);
    assert_eq!(last.state, EntryState::Verified);
    Ok(())
}

#[test]
fn a_remove_unlinks_the_file_and_reads_back_absent() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("unlink", fake_with(TEST_PATH, &[0x05]))?;
    let mut request = efs_write(TEST_PATH, &[], Some(&[0x05]));
    request.unlink = true;

    let result = rig
        .executor
        .execute(&request, &ctx(&profile), &mut rig.log, &Env::normal());

    assert_eq!(result.status(), Status::Written);
    assert!(result.readback_absent);
    assert!(!rig.fake().exists(TEST_PATH));
    assert!(rig.fake().opcodes().contains(&OPCODE_UNLINK));
    let last = rig.lines()?.pop().ok_or("no line")?;
    assert_eq!(last.new, Value::Absent);
    assert_eq!(last.state, EntryState::Verified);
    Ok(())
}

#[test]
fn a_large_value_is_written_in_pieces_at_their_offsets() -> TestResult {
    let profile = profile()?;
    let value: Vec<u8> = (0..1300u32)
        .map(|i| u8::try_from(i.rem_euclid(251)).unwrap_or(0))
        .collect();
    let mut rig = Rig::new("pieces", fake_with(BIG_PATH, &[0x00]))?;

    let result = rig.executor.execute(
        &efs_write(BIG_PATH, &value, Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::Written);
    assert_eq!(rig.fake().file(BIG_PATH), Some(value));
    let offsets: Vec<u32> = rig
        .fake()
        .requests
        .iter()
        .filter(|r| r.get(2..4) == Some(&[0x05, 0x00][..]))
        .filter_map(|r| r.get(8..12).and_then(|b| <[u8; 4]>::try_from(b).ok()))
        .map(u32::from_le_bytes)
        .collect();
    assert_eq!(offsets, vec![0, 512, 1024]);
    Ok(())
}

#[test]
fn a_wrong_prior_value_is_refused_before_any_change() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("mismatch", fake_with(TEST_PATH, &[0x09]))?;

    let result = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::RefusedPrevMismatch);
    assert_eq!(rig.fake().changes(), 0);
    assert_eq!(rig.fake().file(TEST_PATH), Some(vec![0x09]));
    assert!(rig.lines()?.is_empty());

    // An absent file when bytes are expected is a mismatch too.
    let result = rig.executor.execute(
        &efs_write(FLAG_PATH, &[0x01], Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );
    assert_eq!(result.status(), Status::RefusedPrevMismatch);
    assert_eq!(rig.fake().changes(), 0);
    Ok(())
}

#[test]
fn the_gate_refuses_before_the_modem_is_touched() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("gate", fake_with(TEST_PATH, &[0x00]))?;
    let env = Env::normal();
    let context = ctx(&profile);

    let cases = [(
        efs_write(BANNED_PATH, &[0x01], Some(&[0x00])),
        Status::RefusedNeverTouch,
    )];
    for (request, status) in cases {
        let result = rig.executor.execute(&request, &context, &mut rig.log, &env);
        assert_eq!(result.status(), status);
    }

    let mut no_txn = efs_write(TEST_PATH, &[0x01], Some(&[0x00]));
    no_txn.txn_id = 0;
    let result = rig.executor.execute(&no_txn, &context, &mut rig.log, &env);
    assert_eq!(result.status(), Status::RefusedNoTxn);

    assert!(rig.fake().requests.is_empty());
    assert!(rig.lines()?.is_empty());
    Ok(())
}

#[test]
fn a_bad_read_back_is_reported_and_nothing_is_written_back() -> TestResult {
    let profile = profile()?;
    let mut fake = fake_with(TEST_PATH, &[0x00]);
    fake.write_faults = vec![WriteFault::Corrupt];
    let mut rig = Rig::new("readback", fake)?;

    let result = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::IoError);
    assert_eq!(rig.fake().write_opens.len(), 1);
    // The entry stays open, so Restore everything can put the prior value back.
    assert_eq!(rig.states()?, vec![EntryState::Pending]);
    Ok(())
}

#[test]
fn a_failed_write_to_an_absent_file_is_reported_and_not_unlinked() -> TestResult {
    let profile = profile()?;
    let mut fake = FakeModem::new();
    fake.write_faults = vec![WriteFault::Errno];
    let mut rig = Rig::new("absent-revert", fake)?;

    let result = rig.executor.execute(
        &efs_write(FLAG_PATH, &[0x01], None),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::IoError);
    assert!(!rig.fake().opcodes().contains(&OPCODE_UNLINK));
    assert_eq!(rig.states()?, vec![EntryState::Pending]);
    Ok(())
}

#[test]
fn a_write_that_cannot_be_undone_stays_pending_for_restore_all() -> TestResult {
    let profile = profile()?;
    let mut fake = fake_with(TEST_PATH, &[0x00]);
    fake.dead_after_writes = Some(1);
    let mut rig = Rig::new("dead", fake)?;

    let result = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::IoError);
    let open = rig.log.scan()?.open_entries();
    assert_eq!(open.len(), 1);
    assert_eq!(open.first().map(|e| e.state), Some(EntryState::Pending));
    Ok(())
}

#[test]
fn a_link_in_the_path_is_not_written() -> TestResult {
    let profile = profile()?;
    let mut fake = FakeModem::new();
    fake.add(TEST_PATH, Node::Link);
    let mut rig = Rig::new("link", fake)?;

    let result = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], None),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::IoError);
    assert_eq!(rig.fake().changes(), 0);
    assert!(rig.lines()?.is_empty());
    Ok(())
}

#[test]
fn a_prior_value_over_the_log_limit_is_written_over_and_reported_unsaved() -> TestResult {
    let profile = profile()?;
    let big = vec![0x07; MAX_VALUE_BYTES + 1];
    let mut rig = Rig::new("big-prior", fake_with(TEST_PATH, &big))?;

    let result = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], None),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::Written);
    assert!(result.old_value_not_saved);
    assert_eq!(rig.fake().file(TEST_PATH), Some(vec![0x01]));
    assert!(rig.lines()?.is_empty());
    Ok(())
}

#[test]
fn the_same_value_again_changes_nothing() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("same", fake_with(TEST_PATH, &[0x01]))?;

    let result = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], Some(&[0x01])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::Written);
    assert_eq!(rig.fake().changes(), 0);
    assert!(rig.lines()?.is_empty());
    Ok(())
}

#[test]
fn a_revert_writes_the_prior_bytes_back() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("revert-bytes", fake_with(TEST_PATH, &[0x00]))?;
    let written = rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );
    assert_eq!(written.status(), Status::Written);

    let later = Env::normal();
    let outcome = rig
        .executor
        .revert(7, &target(TEST_PATH), &mut rig.log, &later);

    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert_eq!(rig.fake().file(TEST_PATH), Some(vec![0x00]));
    assert_eq!(
        rig.states()?,
        vec![
            EntryState::Pending,
            EntryState::Verified,
            EntryState::Restored
        ]
    );
    // The entry is closed: a second revert finds nothing to do.
    let again = rig
        .executor
        .revert(7, &target(TEST_PATH), &mut rig.log, &later);
    assert_eq!(again, RevertOutcome::NotOpen);
    Ok(())
}

#[test]
fn a_revert_of_a_created_file_unlinks_it() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("revert-absent", FakeModem::new())?;
    let written = rig.executor.execute(
        &efs_write(FLAG_PATH, &[0x01], None),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );
    assert_eq!(written.status(), Status::Written);
    let unlinks_before = rig
        .fake()
        .opcodes()
        .iter()
        .filter(|op| **op == OPCODE_UNLINK)
        .count();

    let outcome = rig
        .executor
        .revert(7, &target(FLAG_PATH), &mut rig.log, &Env::normal());

    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert!(!rig.fake().exists(FLAG_PATH));
    let unlinks_after = rig
        .fake()
        .opcodes()
        .iter()
        .filter(|op| **op == OPCODE_UNLINK)
        .count();
    assert_eq!(unlinks_after, unlinks_before.saturating_add(1));
    Ok(())
}

#[test]
fn a_revert_of_a_target_already_at_its_prior_value_writes_nothing() -> TestResult {
    let profile = profile()?;
    let mut rig = Rig::new("revert-already", fake_with(TEST_PATH, &[0x00]))?;
    rig.executor.execute(
        &efs_write(TEST_PATH, &[0x01], Some(&[0x00])),
        &ctx(&profile),
        &mut rig.log,
        &Env::normal(),
    );
    // Something else put the prior value back.
    rig.fake().add(TEST_PATH, Node::File(vec![0x00]));
    let changes = rig.fake().changes();

    let outcome = rig
        .executor
        .revert(7, &target(TEST_PATH), &mut rig.log, &Env::normal());

    assert_eq!(outcome, RevertOutcome::AlreadyPrior { recorded: true });
    assert_eq!(rig.fake().changes(), changes);
    Ok(())
}

#[test]
fn a_revert_of_a_forged_log_entry_for_a_banned_path_is_refused() -> TestResult {
    let mut rig = Rig::new("revert-forged", FakeModem::new())?;
    for path in [
        BANNED_PATH,
        "/nv/item_files/../rfnv/00020000",
        "relative/path",
    ] {
        rig.log.append(&Entry {
            txn: 9,
            ts: 1,
            kind: MutationKind::Efs2,
            target: target(path),
            prev: Value::Bytes(vec![0x01]),
            new: Value::Bytes(vec![0x02]),
            state: EntryState::Verified,
        })?;

        let outcome = rig
            .executor
            .revert(9, &target(path), &mut rig.log, &Env::normal());

        assert!(
            matches!(outcome, RevertOutcome::Refused(_)),
            "{path}: {outcome:?}"
        );
    }
    assert!(rig.fake().requests.is_empty());
    Ok(())
}

#[test]
fn a_revert_does_not_depend_on_the_profile_that_allowed_the_write() -> TestResult {
    // The entry was written under a profile that listed the path. The profile active now (or
    // no profile at all) does not list it, so only the entry itself says what goes back.
    let mut rig = Rig::new("revert-unlisted", fake_with(UNLISTED_PATH, &[0x02]))?;
    rig.log.append(&Entry {
        txn: 9,
        ts: 1,
        kind: MutationKind::Efs2,
        target: target(UNLISTED_PATH),
        prev: Value::Bytes(vec![0x01; 16]),
        new: Value::Bytes(vec![0x02]),
        state: EntryState::Verified,
    })?;

    let outcome = rig
        .executor
        .revert(9, &target(UNLISTED_PATH), &mut rig.log, &Env::normal());

    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert_eq!(rig.fake().file(UNLISTED_PATH), Some(vec![0x01; 16]));
    assert_eq!(
        rig.states()?,
        vec![EntryState::Verified, EntryState::Restored]
    );
    Ok(())
}
