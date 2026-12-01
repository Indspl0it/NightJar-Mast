//! The QMI executor: NAS `SetSysSelPref` through the gate, the read-back and the revert, on a
//! fake NAS service.

use nj_proto::v1::write_request::{QmiMessage, Target};
use nj_proto::v1::write_result::Status;
use nj_qmi::QmiService;
use nj_writer::efs2::RevertOutcome;
use nj_writer::gate::MutationKind;
use nj_writer::gate::qmi::{CHANGE_DURATION_PERMANENT, CHANGE_DURATION_POWER_CYCLE};
use nj_writer::log::MutationLog;
use nj_writer::log::entry::{EntryState, Value};
use nj_writer::qmi::{QmiExecutor, sys_sel_pref_target};

use crate::support::{
    Env, FakeNas, SetFault, TestResult, ctx, profile, sys_sel_pref, sys_sel_pref_area,
    temp_state_dir,
};

/// GSM, UMTS, LTE and NR.
const ALL_3GPP: u16 = 0x005C;
/// LTE and NR only: the 2G and 3G block.
const LTE_NR: u16 = 0x0050;
/// UMTS only.
const UMTS: u16 = 0x0008;

type Rig = (QmiExecutor<FakeNas>, MutationLog);

fn rig(tag: &str, nas: FakeNas) -> Result<Rig, Box<dyn std::error::Error>> {
    let dir = temp_state_dir(tag)?;
    Ok((QmiExecutor::new(nas), MutationLog::open(&dir)?))
}

fn states(log: &MutationLog) -> Result<Vec<EntryState>, Box<dyn std::error::Error>> {
    Ok(log.scan()?.entries.iter().map(|e| e.state).collect())
}

#[test]
fn a_mode_preference_change_is_written_and_verified() -> TestResult {
    let profile = profile()?;
    let (mut executor, mut log) = rig("qmi-write", FakeNas::with_mode(ALL_3GPP))?;
    let env = Env::normal();

    let result = executor.execute(
        &sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP),
        &ctx(&profile),
        &mut log,
        &env,
    );

    assert_eq!(result.status(), Status::Written);
    assert_eq!(result.readback, LTE_NR.to_le_bytes().to_vec());
    let lines = log.scan()?.entries;
    assert_eq!(
        lines.iter().map(|e| e.state).collect::<Vec<_>>(),
        vec![EntryState::Pending, EntryState::Verified]
    );
    let last = lines.last().ok_or("no line")?;
    assert_eq!(last.kind, MutationKind::Qmi);
    assert_eq!(last.target, sys_sel_pref_target());
    assert_eq!(last.prev, Value::Bytes(ALL_3GPP.to_le_bytes().to_vec()));
    assert_eq!(last.new, Value::Bytes(LTE_NR.to_le_bytes().to_vec()));
    Ok(())
}

#[test]
fn a_wrong_prior_mode_preference_sends_nothing() -> TestResult {
    let profile = profile()?;
    let (mut executor, mut log) = rig("qmi-mismatch", FakeNas::with_mode(UMTS))?;

    let result = executor.execute(
        &sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP),
        &ctx(&profile),
        &mut log,
        &Env::normal(),
    );
    assert_eq!(result.status(), Status::RefusedPrevMismatch);
    assert!(executor.nas().sets.is_empty());
    assert!(log.scan()?.entries.is_empty());
    Ok(())
}

#[test]
fn an_unknown_prior_mode_preference_still_sends_and_says_the_old_value_is_not_saved() -> TestResult
{
    let profile = profile()?;
    let unknown = FakeNas {
        mode: None,
        ..FakeNas::with_mode(0)
    };
    let (mut executor, mut log) = rig("qmi-unknown", unknown)?;

    let result = executor.execute(
        &sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP),
        &ctx(&profile),
        &mut log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::Written);
    assert!(result.old_value_not_saved);
    assert_eq!(executor.nas().sets.len(), 1);
    assert!(log.scan()?.entries.is_empty());
    Ok(())
}

#[test]
fn a_prior_mode_preference_the_revert_cannot_send_is_applied_and_not_saved() -> TestResult {
    let profile = profile()?;
    // A vendor bit above the known bits: the revert could not send it back.
    let stock = 0x0080 | ALL_3GPP;
    let (mut executor, mut log) = rig("qmi-vendor-bit", FakeNas::with_mode(stock))?;

    let result = executor.execute(
        &sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, stock),
        &ctx(&profile),
        &mut log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::Written);
    assert!(result.old_value_not_saved);
    assert_eq!(executor.nas().sets.len(), 1);
    assert!(log.scan()?.entries.is_empty());
    Ok(())
}

#[test]
fn the_gate_refuses_other_messages_and_unknown_tlvs() -> TestResult {
    let profile = profile()?;
    let (mut executor, mut log) = rig("qmi-gate", FakeNas::with_mode(ALL_3GPP))?;
    let env = Env::normal();

    let mut unknown_tlv = sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP);
    unknown_tlv.bytes.extend_from_slice(&[0x10, 1, 0, 1]);
    let mut operating_mode = sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP);
    operating_mode.target = Some(Target::QmiMsg(QmiMessage {
        service: Some(QmiService::Dms.id()),
        msg_id: Some(0x002E),
    }));

    for request in [unknown_tlv, operating_mode] {
        let result = executor.execute(&request, &ctx(&profile), &mut log, &env);
        assert_eq!(result.status(), Status::RefusedAllowlist);
    }

    assert!(log.scan()?.entries.is_empty());
    assert!(executor.nas().sets.is_empty());
    Ok(())
}

#[test]
fn a_mode_preference_the_modem_did_not_take_is_reported_and_not_sent_back() -> TestResult {
    let profile = profile()?;
    let mut nas = FakeNas::with_mode(ALL_3GPP);
    nas.set_faults = vec![SetFault::StoreOther(UMTS)];
    let (mut executor, mut log) = rig("qmi-readback", nas)?;

    let result = executor.execute(
        &sys_sel_pref(LTE_NR, CHANGE_DURATION_POWER_CYCLE, ALL_3GPP),
        &ctx(&profile),
        &mut log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::IoError);
    assert_eq!(result.readback, UMTS.to_le_bytes().to_vec());
    assert_eq!(states(&log)?, vec![EntryState::Pending]);
    assert_eq!(executor.nas().sets.len(), 1);
    Ok(())
}

#[test]
fn a_failed_mode_preference_stays_pending_for_restore_all() -> TestResult {
    let profile = profile()?;
    let mut nas = FakeNas::with_mode(ALL_3GPP);
    nas.set_faults = vec![SetFault::StoreOther(UMTS)];
    let (mut executor, mut log) = rig("qmi-stuck", nas)?;

    let result = executor.execute(
        &sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP),
        &ctx(&profile),
        &mut log,
        &Env::normal(),
    );

    assert_eq!(result.status(), Status::IoError);
    assert_eq!(result.readback, UMTS.to_le_bytes().to_vec());
    let open = log.scan()?.open_entries();
    assert_eq!(open.first().map(|e| e.state), Some(EntryState::Pending));

    // Restore-all can still put the prior value back later.
    let outcome = executor.revert(7, &sys_sel_pref_target(), &mut log, &Env::normal());
    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    Ok(())
}

/// A write that did not finish leaves a pending entry in the mutation log file. A new process
/// (a new log handle and a new executor on the same modem state) finds it in the file and the
/// restore path closes it with the prior mode preference back in place.
#[test]
fn a_pending_entry_on_disk_is_closed_by_the_restart_path() -> TestResult {
    let profile = profile()?;
    let dir = temp_state_dir("qmi-restart")?;
    let mut nas = FakeNas::with_mode(ALL_3GPP);
    nas.set_faults = vec![SetFault::StoreOther(UMTS)];
    let modem_mode = {
        let mut log = MutationLog::open(&dir)?;
        let mut executor = QmiExecutor::new(nas);
        let result = executor.execute(
            &sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP),
            &ctx(&profile),
            &mut log,
            &Env::normal(),
        );
        assert_eq!(result.status(), Status::IoError);
        executor.nas().mode
    };
    // The first process is gone. Only the file and the modem state remain.
    assert_eq!(modem_mode, Some(UMTS));

    let mut log = MutationLog::open(&dir)?;
    let open = log.scan()?.open_entries();
    assert_eq!(open.len(), 1);
    assert_eq!(open.first().map(|e| e.state), Some(EntryState::Pending));
    let mut restarted = QmiExecutor::new(FakeNas::with_mode(UMTS));
    let outcomes: Vec<RevertOutcome> = open
        .iter()
        .rev()
        .map(|entry| restarted.revert(entry.txn, &entry.target, &mut log, &Env::normal()))
        .collect();

    assert_eq!(outcomes, vec![RevertOutcome::Reverted { recorded: true }]);
    assert_eq!(restarted.nas().mode, Some(ALL_3GPP));
    let reopened = MutationLog::open(&dir)?.scan()?;
    assert!(reopened.open_entries().is_empty());
    assert_eq!(reopened.damaged_lines, 0);
    assert_eq!(
        reopened.entries.iter().map(|e| e.state).collect::<Vec<_>>(),
        vec![EntryState::Pending, EntryState::Restored]
    );
    Ok(())
}

#[test]
fn a_revert_sends_the_prior_mode_preference() -> TestResult {
    let profile = profile()?;
    let (mut executor, mut log) = rig("qmi-revert", FakeNas::with_mode(ALL_3GPP))?;
    let written = executor.execute(
        &sys_sel_pref(LTE_NR, CHANGE_DURATION_PERMANENT, ALL_3GPP),
        &ctx(&profile),
        &mut log,
        &Env::normal(),
    );
    assert_eq!(written.status(), Status::Written);

    let later = Env::normal();
    let outcome = executor.revert(7, &sys_sel_pref_target(), &mut log, &later);

    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert_eq!(
        states(&log)?,
        vec![
            EntryState::Pending,
            EntryState::Verified,
            EntryState::Restored
        ]
    );
    assert_eq!(
        executor.revert(7, &sys_sel_pref_target(), &mut log, &later),
        RevertOutcome::NotOpen
    );
    // The write area, then the revert area: the prior mode preference, permanent.
    assert_eq!(
        executor.nas().sets,
        vec![
            sys_sel_pref_area(LTE_NR, CHANGE_DURATION_PERMANENT),
            sys_sel_pref_area(ALL_3GPP, CHANGE_DURATION_PERMANENT),
        ]
    );
    Ok(())
}

#[test]
fn a_revert_of_another_target_is_refused() -> TestResult {
    let (mut executor, mut log) = rig("qmi-other", FakeNas::with_mode(ALL_3GPP))?;

    let outcome = executor.revert(7, "qmi:2:0x002e", &mut log, &Env::normal());

    assert!(matches!(outcome, RevertOutcome::Refused(_)));
    Ok(())
}
