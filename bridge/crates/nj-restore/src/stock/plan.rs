//! The restore planner: one pure function for every restore path.
//!
//! [`plan`] takes the open mutation log entries (newest first), the notes of the entries, the
//! phone as it is now ([`World`]), the current value of each target ([`Current`]) and the stock
//! snapshot. It gives the steps in the order that the restore runs them, each with a decision and
//! no side effect. The app "Restore everything", the bridge uninstall watch and the module
//! restore all run the same plan, so every rule below is a unit test.
//!
//! A target is restored only when NightJar changed it, so the input is the journal. The rules:
//!
//! - Modem firmware changed since the change: an EFS, NV or PDC value is left as it is and the
//!   report says so ([`Decision::FirmwareChanged`]). The entry closes, because no later run can
//!   do better, and the user puts the modem firmware back with a flash.
//! - The SIM that the change was made on is not in that slot now: skip and keep the entry open
//!   ([`SkipReason::SimNotInPhone`]).
//! - The current value is neither the value NightJar wrote nor the prior value: the user or the
//!   carrier changed it after NightJar, so it stays and the entry closes
//!   ([`Decision::ChangedOutside`]). The exception is an entry that is still `pending`: NightJar
//!   stopped during the write, so the value may be a partial write and is always put back. Allowed
//!   network types are put back by bit, so a change of another bit never blocks the revert.
//! - The current value cannot be read: skip and keep the entry open, again except `pending`.
//! - Several open entries of one target follow the outcome of the newest one.
//! - Every put-back runs at once, also during a call.
//!
//! The order follows the radio stack, lowest first: PDC configuration, then EFS and NV files, then
//! the QMI mode preference, then the allowed network types, then fixed system commands, GNSS
//! overlays and last the firewall. A PDC activation can restart the modem and reset
//! what sits above it, so it goes first. Within one class the order stays newest first.

use std::collections::BTreeMap;

use nj_writer::efs2::TARGET_PREFIX as EFS_TARGET_PREFIX;
use nj_writer::gate::MutationKind;
use nj_writer::log::entry::{Entry, EntryState, Value};
use nj_writer::pdc::select_target;
use nj_writer::system::NETWORK_TYPE_TARGET_PREFIX;

use super::model::{Snapshot, State};
use super::notes::Notes;

/// The current value of one target, read before the plan.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Current {
    /// The value, or `Absent` for a file that does not exist.
    Value(Value),
    /// The read failed. For a per-SIM target this usually means that the SIM is not there.
    Unreadable,
    /// This kind of target has no read. The plan then relies on the other checks.
    Unchecked,
}

/// The phone as the plan sees it now.
#[derive(Clone, Debug, Default)]
pub struct World {
    /// The SIM key now in each slot, for the slots that were read.
    pub sim_keys: BTreeMap<u32, String>,
    /// The modem firmware build now, or `None` when it cannot be read.
    pub modem_build: Option<String>,
}

/// Why a step is skipped and its entry stays open.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SkipReason {
    /// The SIM of the entry is not in the phone.
    SimNotInPhone,
    /// The current value cannot be read.
    Unreadable,
}

impl SkipReason {
    /// A fixed text without device data.
    pub const fn text(self) -> &'static str {
        match self {
            Self::SimNotInPhone => "this SIM was not in the phone",
            Self::Unreadable => "the current value cannot be read",
        }
    }
}

/// What the restore does with one entry.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Decision {
    /// Put the prior value back through the guarded writer.
    Revert,
    /// Leave the value (a person or the carrier changed it) and close the entry.
    ChangedOutside,
    /// Leave the value (the modem firmware changed) and close the entry.
    FirmwareChanged,
    /// Do nothing and keep the entry open.
    Skip(SkipReason),
}

/// One step of the plan.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Step {
    /// The index of the entry in the input list.
    pub entry: usize,
    /// What to do.
    pub decision: Decision,
    /// A fixed remark for the report, for example that the snapshot disagrees with the journal.
    pub note: Option<&'static str>,
}

/// The remark that the snapshot value and the journal prior value differ. The journal prior wins.
pub const NOTE_SNAPSHOT_DIFFERS: &str =
    "the stock snapshot differs from the journal; the journal value was used";

/// The slot of a per-SIM target.
pub fn slot_of(entry: &Entry) -> Option<u32> {
    if entry.kind != MutationKind::NetworkType {
        return None;
    }
    entry
        .target
        .strip_prefix(NETWORK_TYPE_TARGET_PREFIX)?
        .parse()
        .ok()
}

/// True when the target is modem firmware state: an EFS or NV file or the PDC configuration.
pub fn is_firmware_target(entry: &Entry) -> bool {
    match entry.kind {
        MutationKind::Efs2 => entry.target.starts_with(EFS_TARGET_PREFIX),
        MutationKind::Qmi => entry.target == select_target(),
        _ => false,
    }
}

/// True when the plan reads the current value of this entry's target.
pub fn reads_current(entry: &Entry) -> bool {
    matches!(entry.kind, MutationKind::Efs2 | MutationKind::NetworkType)
        && entry.state == EntryState::Verified
}

/// The class of an entry in the run order. Lower runs first.
fn class(entry: &Entry) -> u8 {
    match entry.kind {
        MutationKind::Qmi if entry.target == select_target() => 0,
        MutationKind::Efs2 => 1,
        MutationKind::Qmi => 2,
        MutationKind::NetworkType => 3,
        MutationKind::SystemCommand => 4,
        MutationKind::Overlay => 5,
        MutationKind::Firewall => 6,
        MutationKind::ModemReset => 7,
    }
}

/// Builds the plan. `entries` are the open entries, newest first. `currents` holds the read of the
/// newest entry of each target, by transaction.
pub fn plan(
    entries: &[Entry],
    notes: &Notes,
    world: &World,
    currents: &BTreeMap<u64, Current>,
    snapshot: Option<&Snapshot>,
) -> Vec<Step> {
    let mut by_target: BTreeMap<&str, Decision> = BTreeMap::new();
    let mut steps = Vec::with_capacity(entries.len());
    for (index, entry) in entries.iter().enumerate() {
        let earlier = by_target.get(entry.target.as_str()).copied();
        let decision = decide(entry, notes, world, currents.get(&entry.txn), earlier);
        by_target.entry(entry.target.as_str()).or_insert(decision);
        let note = (decision == Decision::Revert)
            .then(|| snapshot_note(entry, notes, snapshot))
            .flatten();
        steps.push(Step {
            entry: index,
            decision,
            note,
        });
    }
    steps.sort_by_key(|step| entries.get(step.entry).map_or(u8::MAX, class));
    steps
}

fn decide(
    entry: &Entry,
    notes: &Notes,
    world: &World,
    current: Option<&Current>,
    earlier: Option<Decision>,
) -> Decision {
    if entry.kind == MutationKind::ModemReset {
        return Decision::Revert;
    }
    // An older entry of the same target follows the newest one.
    if let Some(decision) = earlier {
        return decision;
    }
    let note = notes.get(entry.txn);
    if is_firmware_target(entry)
        && let (Some(then), Some(now)) = (
            note.and_then(|n| n.build.as_deref()),
            world.modem_build.as_deref(),
        )
        && then != now
    {
        return Decision::FirmwareChanged;
    }
    let slot = slot_of(entry);
    let sim_then = note.and_then(|n| n.sim.as_deref());
    if let (Some(slot), Some(then)) = (slot, sim_then)
        && world.sim_keys.get(&slot).is_some_and(|now| now != then)
    {
        return Decision::Skip(SkipReason::SimNotInPhone);
    }
    // A write that stopped half way can leave any value: always put the prior value back.
    if entry.state == EntryState::Pending {
        return Decision::Revert;
    }
    match current {
        None | Some(Current::Unchecked) => Decision::Revert,
        Some(Current::Unreadable) => Decision::Skip(if slot.is_some() {
            SkipReason::SimNotInPhone
        } else {
            SkipReason::Unreadable
        }),
        Some(Current::Value(now)) => {
            if *now == entry.new || *now == entry.prev {
                Decision::Revert
            } else if entry.kind == MutationKind::NetworkType {
                // The writer puts back only the bits that NightJar changed and keeps the rest.
                Decision::Revert
            } else {
                Decision::ChangedOutside
            }
        }
    }
}

fn snapshot_note(
    entry: &Entry,
    notes: &Notes,
    snapshot: Option<&Snapshot>,
) -> Option<&'static str> {
    let snapshot = snapshot?;
    let note = notes.get(entry.txn);
    let item = snapshot.find(
        &entry.target,
        note.and_then(|n| n.sim.as_deref()),
        note.and_then(|n| n.build.as_deref()),
    )?;
    let same = match (&item.state, &entry.prev) {
        (State::Value(text), Value::Bytes(_)) => *text == entry.prev.to_text(),
        (State::Absent, Value::Absent) => true,
        (State::Unknown(_), _) => return None,
        _ => false,
    };
    (!same).then_some(NOTE_SNAPSHOT_DIFFERS)
}

#[cfg(test)]
mod tests {
    use super::super::model::{Item, Origin, put_item};
    use super::super::notes::Note;
    use super::*;

    const KEY_A: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    const KEY_B: &str = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    fn entry(txn: u64, kind: MutationKind, target: &str, state: EntryState) -> Entry {
        Entry {
            txn,
            ts: txn,
            kind,
            target: target.to_owned(),
            prev: Value::Bytes(vec![1]),
            new: Value::Bytes(vec![2]),
            state,
        }
    }

    fn efs(txn: u64, state: EntryState) -> Entry {
        entry(txn, MutationKind::Efs2, "efs:/nv/item_files/x", state)
    }

    fn net(txn: u64, slot: u32, state: EntryState) -> Entry {
        entry(
            txn,
            MutationKind::NetworkType,
            &format!("{NETWORK_TYPE_TARGET_PREFIX}{slot}"),
            state,
        )
    }

    fn decisions(
        entries: &[Entry],
        notes: &Notes,
        world: &World,
        currents: &[(u64, Current)],
    ) -> Vec<(u64, Decision)> {
        let map: BTreeMap<u64, Current> = currents.iter().cloned().collect();
        plan(entries, notes, world, &map, None)
            .iter()
            .filter_map(|s| entries.get(s.entry).map(|e| (e.txn, s.decision)))
            .collect()
    }

    fn value(byte: u8) -> Current {
        Current::Value(Value::Bytes(vec![byte]))
    }

    #[test]
    fn a_target_that_still_holds_the_value_nightjar_wrote_is_reverted() {
        let entries = [efs(1, EntryState::Verified)];
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(1, value(2))],
        );
        assert_eq!(got, vec![(1, Decision::Revert)]);
    }

    #[test]
    fn a_target_that_already_holds_the_prior_value_goes_to_the_writer() {
        let entries = [efs(1, EntryState::Verified)];
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(1, value(1))],
        );
        assert_eq!(got, vec![(1, Decision::Revert)]);
    }

    #[test]
    fn a_value_changed_after_nightjar_is_left_and_the_entry_closes() {
        let entries = [efs(1, EntryState::Verified)];
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(1, value(9))],
        );
        assert_eq!(got, vec![(1, Decision::ChangedOutside)]);
    }

    #[test]
    fn a_pending_entry_is_always_reverted() {
        let entries = [efs(1, EntryState::Pending)];
        for current in [value(9), Current::Unreadable] {
            let got = decisions(
                &entries,
                &Notes::default(),
                &World::default(),
                &[(1, current)],
            );
            assert_eq!(got, vec![(1, Decision::Revert)]);
        }
    }

    #[test]
    fn an_unreadable_value_keeps_the_entry_open() {
        let entries = [efs(1, EntryState::Verified)];
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(1, Current::Unreadable)],
        );
        assert_eq!(got, vec![(1, Decision::Skip(SkipReason::Unreadable))]);
    }

    #[test]
    fn an_unreadable_slot_means_the_sim_is_not_there() {
        let entries = [net(1, 1, EntryState::Verified)];
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(1, Current::Unreadable)],
        );
        assert_eq!(got, vec![(1, Decision::Skip(SkipReason::SimNotInPhone))]);
    }

    #[test]
    fn a_swapped_sim_is_skipped_and_stays_open() {
        let mut notes = Notes::default();
        notes.add(
            1,
            Note {
                sim: Some(KEY_A.to_owned()),
                build: None,
            },
        );
        let mut world = World::default();
        world.sim_keys.insert(1, KEY_B.to_owned());
        let entries = [net(1, 1, EntryState::Verified)];
        let got = decisions(&entries, &notes, &world, &[(1, value(2))]);
        assert_eq!(got, vec![(1, Decision::Skip(SkipReason::SimNotInPhone))]);
    }

    #[test]
    fn the_same_sim_with_a_changed_bit_is_reverted_by_bit() {
        let mut notes = Notes::default();
        notes.add(
            1,
            Note {
                sim: Some(KEY_A.to_owned()),
                build: None,
            },
        );
        let mut world = World::default();
        world.sim_keys.insert(1, KEY_A.to_owned());
        let entries = [net(1, 1, EntryState::Verified)];
        let got = decisions(&entries, &notes, &world, &[(1, value(9))]);
        assert_eq!(got, vec![(1, Decision::Revert)]);
    }

    #[test]
    fn a_network_entry_without_a_sim_key_is_reverted_by_bit() {
        let entries = [net(1, 0, EntryState::Verified)];
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(1, value(9))],
        );
        assert_eq!(got, vec![(1, Decision::Revert)]);
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(1, value(2))],
        );
        assert_eq!(got, vec![(1, Decision::Revert)]);
    }

    #[test]
    fn a_firmware_change_leaves_modem_values_and_closes_the_entry() {
        let mut notes = Notes::default();
        notes.add(
            1,
            Note {
                sim: None,
                build: Some("OLD".to_owned()),
            },
        );
        let world = World {
            sim_keys: BTreeMap::new(),
            modem_build: Some("NEW".to_owned()),
        };
        let entries = [
            efs(1, EntryState::Verified),
            entry(
                2,
                MutationKind::Efs2,
                "efs:/nv/item_files/z",
                EntryState::Pending,
            ),
        ];
        let got = decisions(&entries, &notes, &world, &[(1, value(2))]);
        assert_eq!(got.first(), Some(&(1, Decision::FirmwareChanged)));
        // An entry with no note has no build to compare, so it falls back on the other checks.
        assert_eq!(got.get(1), Some(&(2, Decision::Revert)));
    }

    #[test]
    fn the_same_firmware_or_an_unknown_one_does_not_block() {
        let mut notes = Notes::default();
        notes.add(
            1,
            Note {
                sim: None,
                build: Some("B".to_owned()),
            },
        );
        let entries = [efs(1, EntryState::Verified)];
        let same = World {
            sim_keys: BTreeMap::new(),
            modem_build: Some("B".to_owned()),
        };
        assert_eq!(
            decisions(&entries, &notes, &same, &[(1, value(2))]),
            vec![(1, Decision::Revert)]
        );
        assert_eq!(
            decisions(&entries, &notes, &World::default(), &[(1, value(2))]),
            vec![(1, Decision::Revert)]
        );
    }

    #[test]
    fn older_entries_of_one_target_follow_the_newest() {
        let entries = [
            efs(3, EntryState::Verified),
            efs(2, EntryState::Verified),
            efs(1, EntryState::Verified),
        ];
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(3, value(9))],
        );
        assert!(got.iter().all(|(_, d)| *d == Decision::ChangedOutside));
        let got = decisions(
            &entries,
            &Notes::default(),
            &World::default(),
            &[(3, value(2))],
        );
        assert!(got.iter().all(|(_, d)| *d == Decision::Revert));
    }

    #[test]
    fn the_order_runs_the_modem_first_and_keeps_newest_first_inside_a_class() {
        let overlay = entry(
            5,
            MutationKind::Overlay,
            "overlay:gnss",
            EntryState::Verified,
        );
        let pdc = entry(6, MutationKind::Qmi, &select_target(), EntryState::Verified);
        let qmi = entry(7, MutationKind::Qmi, "qmi:nas:mode", EntryState::Verified);
        let entries = [
            overlay,
            net(4, 0, EntryState::Pending),
            efs(3, EntryState::Pending),
            efs(2, EntryState::Pending),
            qmi,
            pdc,
        ];
        let order: Vec<u64> = decisions(&entries, &Notes::default(), &World::default(), &[])
            .iter()
            .map(|(txn, _)| *txn)
            .collect();
        assert_eq!(order, vec![6, 3, 2, 7, 4, 5]);
    }

    #[test]
    fn a_modem_restart_entry_is_always_planned_for_a_close() {
        let entries = [entry(
            1,
            MutationKind::ModemReset,
            "modem_reset",
            EntryState::Pending,
        )];
        assert_eq!(
            decisions(&entries, &Notes::default(), &World::default(), &[]),
            vec![(1, Decision::Revert)]
        );
    }

    #[test]
    fn the_snapshot_disagreeing_with_the_journal_is_noted_and_the_journal_wins() {
        let mut snapshot = Snapshot::new(Origin::Fresh, 0, "m");
        put_item(
            &mut snapshot.global,
            "efs:/nv/item_files/x",
            Item::live(State::Value("ff".to_owned()), 0),
        );
        let entries = [efs(1, EntryState::Pending)];
        let steps = plan(
            &entries,
            &Notes::default(),
            &World::default(),
            &BTreeMap::new(),
            Some(&snapshot),
        );
        assert_eq!(steps.first().map(|s| s.decision), Some(Decision::Revert));
        assert_eq!(
            steps.first().and_then(|s| s.note),
            Some(NOTE_SNAPSHOT_DIFFERS)
        );
        // The journal prior is the byte 01, so a snapshot value of "01" agrees.
        put_item(
            &mut snapshot.global,
            "efs:/nv/item_files/y",
            Item::live(State::Value("01".to_owned()), 0),
        );
        let same = [entry(
            2,
            MutationKind::Efs2,
            "efs:/nv/item_files/y",
            EntryState::Pending,
        )];
        let steps = plan(
            &same,
            &Notes::default(),
            &World::default(),
            &BTreeMap::new(),
            Some(&snapshot),
        );
        assert_eq!(steps.first().and_then(|s| s.note), None);
    }

    #[test]
    fn every_entry_gets_exactly_one_step() {
        let entries: Vec<Entry> = (1..=20)
            .map(|n| {
                efs(
                    n,
                    if n % 3 == 0 {
                        EntryState::Pending
                    } else {
                        EntryState::Verified
                    },
                )
            })
            .collect();
        let steps = plan(
            &entries,
            &Notes::default(),
            &World::default(),
            &BTreeMap::new(),
            None,
        );
        let mut seen: Vec<usize> = steps.iter().map(|s| s.entry).collect();
        seen.sort_unstable();
        assert_eq!(seen, (0..entries.len()).collect::<Vec<_>>());
    }
}
