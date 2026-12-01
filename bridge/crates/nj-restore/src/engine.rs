//! The restore run: open entries, newest first, through a [`Reverter`].

use std::path::Path;

use nj_writer::efs2::RevertOutcome;
use nj_writer::gate::MutationKind;
use nj_writer::log::MutationLog;
use nj_writer::log::entry::{Entry, EntryState, Value};

use crate::stock::plan::Current;

/// The exit code of a restore that reverted every open entry.
pub const EXIT_ALL_REVERTED: u8 = 0;
/// The exit code of a restore that left an entry open or could not read the log.
pub const EXIT_NOT_ALL_REVERTED: u8 = 2;

/// Puts back the prior value of one open mutation log entry.
///
/// A revert never waits for a call. An implementation must
/// read the target back and close the entry with a `restored` line only when the prior value is
/// in place.
pub trait Reverter {
    /// Reverts `entry`, which was open when the restore scanned the log.
    fn revert(&mut self, entry: &Entry) -> RevertOutcome;

    /// Reads the current value of the target of `entry`, for the planner. The default has no read:
    /// the planner then relies on its other checks. A read never changes the device.
    fn current(&mut self, _entry: &Entry) -> Current {
        Current::Unchecked
    }
}

/// The result of one open entry.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ItemResult {
    /// The prior value is in place and was read back.
    Reverted {
        /// True when the target already held the prior value, so nothing was written.
        already_prior: bool,
        /// True when the `restored` line is in the mutation log. When false, the entry stays
        /// open and the next restore finds the prior value in place.
        recorded: bool,
    },
    /// The entry closed between the scan and its revert, so nothing ran.
    AlreadyClosed,
    /// The prior value is not in place, or the revert was not allowed. The entry stays open.
    RevertFailed {
        /// Why, a fixed text without device data.
        reason: &'static str,
    },
    /// The planned run did not allow the revert. The entry stays open.
    Refused {
        /// Why, a fixed text without device data.
        reason: &'static str,
    },
    /// A person or the carrier changed the value after NightJar. The value stays and the entry is
    /// closed. `recorded` is false when the closing line could not be written.
    ChangedOutside {
        /// True when the `restored` line is in the mutation log.
        recorded: bool,
    },
    /// The modem firmware changed since the change. The value stays and the entry is closed.
    /// `recorded` is false when the closing line could not be written.
    FirmwareChanged {
        /// True when the `restored` line is in the mutation log.
        recorded: bool,
    },
    /// The planner skipped the entry: the SIM is not in the phone, or the value cannot be read.
    /// The entry stays open.
    Skipped {
        /// Why, a fixed text without device data.
        reason: &'static str,
    },
}

/// One open entry and its result.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Item {
    /// The journal transaction.
    pub txn: u64,
    /// The kind of mutation.
    pub kind: MutationKind,
    /// The target in text form.
    pub target: String,
    /// The value before the mutation, which the revert puts back.
    pub prev: Value,
    /// The result.
    pub result: ItemResult,
    /// A fixed remark of the planner for the report, if any.
    pub note: Option<&'static str>,
}

impl Item {
    /// True when the entry is closed in the mutation log now.
    pub fn is_closed(&self) -> bool {
        matches!(
            self.result,
            ItemResult::Reverted { recorded: true, .. }
                | ItemResult::AlreadyClosed
                | ItemResult::ChangedOutside { recorded: true }
                | ItemResult::FirmwareChanged { recorded: true }
        )
    }

    /// The value read back after the revert: the prior value when the revert read it back.
    pub fn readback(&self) -> Option<&Value> {
        match self.result {
            ItemResult::Reverted { .. } => Some(&self.prev),
            ItemResult::AlreadyClosed
            | ItemResult::RevertFailed { .. }
            | ItemResult::Refused { .. }
            | ItemResult::ChangedOutside { .. }
            | ItemResult::FirmwareChanged { .. }
            | ItemResult::Skipped { .. } => None,
        }
    }
}

/// What happened to the damaged lines of the log.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Quarantine {
    /// The log has no damaged line.
    NotNeeded,
    /// Every open entry is closed, so the damaged lines moved to the quarantine file.
    Moved(usize),
    /// The damaged lines stay in the log, which then refuses new writes.
    Kept(String),
}

/// The result of one restore run.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RestoreRun {
    /// One item for each open entry, newest first.
    pub items: Vec<Item>,
    /// Complete log lines that do not parse.
    pub damaged_lines: usize,
    /// True when the last log line has no line break. Such a line comes from an append that
    /// never returned, so its mutation never started.
    pub torn_tail: bool,
    /// The damaged lines after the run.
    pub quarantine: Quarantine,
    /// Why the log could not be read. No entry was reverted then.
    pub log_error: Option<String>,
}

impl RestoreRun {
    /// True when the log was read, every open entry is closed and no damaged line stays.
    pub fn all_reverted(&self) -> bool {
        self.log_error.is_none()
            && self.items.iter().all(Item::is_closed)
            && !matches!(self.quarantine, Quarantine::Kept(_))
    }

    /// [`EXIT_ALL_REVERTED`] or [`EXIT_NOT_ALL_REVERTED`].
    pub fn exit_code(&self) -> u8 {
        if self.all_reverted() {
            EXIT_ALL_REVERTED
        } else {
            EXIT_NOT_ALL_REVERTED
        }
    }

    /// The items that are not closed.
    pub fn open_count(&self) -> usize {
        self.items.iter().filter(|item| !item.is_closed()).count()
    }

    pub(crate) fn log_failed(error: String) -> Self {
        Self {
            items: Vec::new(),
            damaged_lines: 0,
            torn_tail: false,
            quarantine: Quarantine::NotNeeded,
            log_error: Some(error),
        }
    }
}

/// Reverts every open entry of the mutation log in `state_dir`, newest first.
///
/// `now_ns` gives `CLOCK_BOOTTIME` in nanoseconds for the lines that the restore itself writes.
/// A restore is always allowed. An absent log has no open
/// entry. A log that cannot be read gives a run with [`RestoreRun::log_error`] and no revert.
pub fn restore_all(
    state_dir: &Path,
    reverter: &mut dyn Reverter,
    now_ns: &dyn Fn() -> u64,
) -> RestoreRun {
    // One restore holds the journal lock from the scan to the last closing line, so no write
    // appends between them. A caller that holds the lock already (the IPC server) nests.
    let _journal = nj_core::lock_journal();
    let mut log = match MutationLog::open(state_dir) {
        Ok(log) => log,
        Err(err) => return RestoreRun::log_failed(err.to_string()),
    };
    let scan = match log.scan() {
        Ok(scan) => scan,
        Err(err) => return RestoreRun::log_failed(err.to_string()),
    };
    let items: Vec<Item> = scan
        .open_entries()
        .iter()
        .rev()
        .map(|entry| Item {
            txn: entry.txn,
            kind: entry.kind,
            target: entry.target.clone(),
            prev: entry.prev.clone(),
            result: revert_one(entry, reverter, &mut log, now_ns),
            note: None,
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

/// Reverts one open entry. A modem restart has no prior state, so its entry is closed here.
pub(crate) fn revert_one(
    entry: &Entry,
    reverter: &mut dyn Reverter,
    log: &mut MutationLog,
    now_ns: &dyn Fn() -> u64,
) -> ItemResult {
    if entry.kind == MutationKind::ModemReset {
        let closed = Entry {
            ts: now_ns(),
            state: EntryState::Restored,
            ..entry.clone()
        };
        let recorded = match log.append(&closed) {
            Ok(()) => true,
            Err(err) => {
                log::warn!("restore: the modem restart entry was not closed: {err}");
                false
            }
        };
        return ItemResult::Reverted {
            already_prior: true,
            recorded,
        };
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
        RevertOutcome::Refused(reason) | RevertOutcome::Failed(reason) => {
            log::warn!("restore: an entry was not reverted: {reason}");
            ItemResult::RevertFailed { reason }
        }
    }
}
