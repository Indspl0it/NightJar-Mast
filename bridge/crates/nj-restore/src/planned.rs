//! The planned restore run: the open entries through the plan of [`crate::stock::plan`].

use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;

use nj_writer::efs2::RevertOutcome;
use nj_writer::gate::MutationKind;
use nj_writer::log::MutationLog;
use nj_writer::log::entry::{Entry, EntryState};

use crate::engine::{Item, ItemResult, Quarantine, RestoreRun, Reverter, revert_one};
use crate::stock::notes::Notes;
use crate::stock::plan::{Current, Decision, World, plan, reads_current};
use crate::stock::store::{Loaded, Store};

/// Reverts the open entries of the mutation log in `state_dir` by the plan: lowest radio layer
/// first, a value that a person changed after NightJar left alone, a firmware change reported and
/// a missing SIM skipped.
///
/// The same checks serve the bridge uninstall watch, the module restore and the app "Restore
/// everything". A put-back never waits for a call. `world` holds the facts that the plan checks
/// (the SIM keys and the modem build now); an empty world turns those two checks off.
pub fn restore_planned(
    state_dir: &Path,
    reverter: &mut dyn Reverter,
    world: &World,
    now_ns: &dyn Fn() -> u64,
) -> RestoreRun {
    let mut log = match MutationLog::open(state_dir) {
        Ok(log) => log,
        Err(err) => return RestoreRun::log_failed(err.to_string()),
    };
    let scan = match log.scan() {
        Ok(scan) => scan,
        Err(err) => return RestoreRun::log_failed(err.to_string()),
    };
    let entries: Vec<Entry> = scan.open_entries().into_iter().rev().collect();
    let notes = Notes::load(state_dir);
    let snapshot = match Store::new(state_dir).load() {
        Loaded::Snapshot(snapshot) => Some(*snapshot),
        Loaded::None | Loaded::Damaged | Loaded::NewerSchema => None,
    };
    // Only the newest entry of a target is read: it holds the value that NightJar wrote last.
    let mut currents: BTreeMap<u64, Current> = BTreeMap::new();
    let mut read_targets: BTreeSet<&str> = BTreeSet::new();
    for entry in &entries {
        if reads_current(entry) && read_targets.insert(entry.target.as_str()) {
            currents.insert(entry.txn, reverter.current(entry));
        }
    }
    let steps = plan(&entries, &notes, world, &currents, snapshot.as_ref());
    let items: Vec<Item> = steps
        .iter()
        .filter_map(|step| {
            let entry = entries.get(step.entry)?;
            let result = match step.decision {
                Decision::Revert => revert_planned(entry, reverter, &mut log, now_ns),
                Decision::ChangedOutside => ItemResult::ChangedOutside {
                    recorded: close_without_write(entry, &mut log, now_ns),
                },
                Decision::FirmwareChanged => ItemResult::FirmwareChanged {
                    recorded: close_without_write(entry, &mut log, now_ns),
                },
                Decision::Skip(reason) => ItemResult::Skipped {
                    reason: reason.text(),
                },
            };
            Some(Item {
                txn: entry.txn,
                kind: entry.kind,
                target: entry.target.clone(),
                prev: entry.prev.clone(),
                result,
                note: step.note,
            })
        })
        .collect();
    let quarantine = if scan.damaged_lines == 0 {
        Quarantine::NotNeeded
    } else if items.iter().all(Item::is_closed) {
        match log.quarantine_damaged() {
            Ok(moved) => Quarantine::Moved(moved),
            Err(err) => Quarantine::Kept(err.to_string()),
        }
    } else {
        Quarantine::Kept("an entry is still open".to_owned())
    };
    RestoreRun {
        items,
        damaged_lines: scan.damaged_lines,
        torn_tail: scan.torn_tail,
        quarantine,
        log_error: None,
    }
}

/// Appends the closing line of `entry` for a value that the restore leaves as it is. True when the
/// line is in the log.
fn close_without_write(entry: &Entry, log: &mut MutationLog, now_ns: &dyn Fn() -> u64) -> bool {
    let closed = Entry {
        ts: now_ns(),
        state: EntryState::Restored,
        ..entry.clone()
    };
    match log.append(&closed) {
        Ok(()) => true,
        Err(err) => {
            log::warn!("restore: an entry was not closed: {err}");
            false
        }
    }
}

/// Reverts one entry of a planned run. Like the plain run, but a refused revert keeps its own
/// result, so that the app report can tell a refusal from a failure.
fn revert_planned(
    entry: &Entry,
    reverter: &mut dyn Reverter,
    log: &mut MutationLog,
    now_ns: &dyn Fn() -> u64,
) -> ItemResult {
    if entry.kind == MutationKind::ModemReset {
        return revert_one(entry, reverter, log, now_ns);
    }
    match reverter.revert(entry) {
        RevertOutcome::Reverted { recorded } => ItemResult::Reverted {
            already_prior: false,
            recorded,
        },
        RevertOutcome::AlreadyPrior { recorded } => ItemResult::Reverted {
            already_prior: true,
            recorded,
        },
        RevertOutcome::NotOpen => ItemResult::AlreadyClosed,
        RevertOutcome::Refused(reason) => {
            log::warn!("restore: an entry was refused: {reason}");
            ItemResult::Refused { reason }
        }
        RevertOutcome::Failed(reason) => {
            log::warn!("restore: an entry was not reverted: {reason}");
            ItemResult::RevertFailed { reason }
        }
    }
}
