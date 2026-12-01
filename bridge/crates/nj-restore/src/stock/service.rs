//! The snapshot service: what the bridge does for the snapshot frames and for each write.
//!
//! The bridge owns the snapshot and the app supplies the values that only the app can read. The
//! functions here hold no device access and no protobuf type, so every rule is a unit test:
//!
//! - [`status`] reads the state of the snapshot. It never starts one.
//! - [`begin`] merges the framework items that the app sent, and the journal priors, into the
//!   global section or into the section of one SIM, and writes the next generation.
//! - [`record`] stores the value of one setting just before NightJar changes it.
//! - [`note_write`] runs after each bridge write: it stores the SIM key and the firmware build of
//!   the change in the notes file, and the prior value in the snapshot.
//!
//! An item is "first value wins". A live read is used only while the journal and the framework
//! revert store hold no entry for the target: once NightJar changed the target, a live read could
//! pick up NightJar's own value. The item then takes the journal prior, or stays unknown.

use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;

use nj_writer::log::MutationLog;
use nj_writer::log::entry::Value;
use nj_writer::system::NETWORK_TYPE_TARGET_PREFIX;

use super::hmac::{key_prefix, sim_key};
use super::model::{
    FirmwareSection, Item, Items, MAX_FIRMWARE_SECTIONS, MAX_SIM_SECTIONS, Origin, SimSection,
    Snapshot, Source, State, put_item,
};
use super::notes::{MAX_SLOT, Note, Notes};
use super::store::{Loaded, STOCK_DIR, Store, StoreError};

/// The marker file that a failed uninstall leaves in `stock/`. A later install finds it and marks
/// the snapshot as carried over.
pub const KEPT_MARKER: &str = "kept-after-uninstall";

/// The reason of an item that NightJar changed before the snapshot could read it.
pub const REASON_CHANGED_FIRST: &str = "changed_before_snapshot";

/// The facts about the phone and the run that the service needs.
#[derive(Clone, Copy, Debug)]
pub struct Env<'a> {
    /// Now, in Unix milliseconds.
    pub now_ms: u64,
    /// The phone model.
    pub device_model: &'a str,
    /// True when the bridge found signs of an earlier install: Mast properties, chains or overlay
    /// flags without a state folder.
    pub earlier_install_signs: bool,
    /// The modem firmware build now, or `None` when it cannot be read.
    pub modem_build: Option<&'a str>,
}

/// The state of the snapshot as the app sees it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StatusState {
    /// No snapshot exists.
    None,
    /// Every item is known.
    Sealed,
    /// Some items are unknown.
    SealedPartial,
    /// Both generations failed their hash check.
    Damaged,
    /// The snapshot has a higher schema than this build knows.
    NewerSchema,
}

/// The answer to a status request or to the start of a snapshot.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Status {
    /// The state.
    pub state: StatusState,
    /// How the snapshot began, when one exists.
    pub origin: Option<Origin>,
    /// The counter of the current generation. 0 when none exists.
    pub generation: u64,
    /// The items that are still unknown, as `(section, key, reason)`.
    pub unknown: Vec<(String, String, String)>,
    /// The first 4 hexadecimal digits of each SIM key.
    pub sim_prefixes: Vec<String>,
    /// The number of journal entries that are still open.
    pub open_journal_entries: u32,
}

impl Status {
    fn from_loaded(loaded: &Loaded, open_journal_entries: u32) -> Self {
        let (state, snapshot) = match loaded {
            Loaded::None => (StatusState::None, None),
            Loaded::Damaged => (StatusState::Damaged, None),
            Loaded::NewerSchema => (StatusState::NewerSchema, None),
            Loaded::Snapshot(snapshot) => {
                let state = if snapshot.unknown_items().is_empty() {
                    StatusState::Sealed
                } else {
                    StatusState::SealedPartial
                };
                (state, Some(snapshot))
            }
        };
        Self {
            state,
            origin: snapshot.map(|s| s.origin),
            generation: snapshot.map_or(0, |s| s.generation),
            unknown: snapshot.map(|s| s.unknown_items()).unwrap_or_default(),
            sim_prefixes: snapshot
                .map(|s| {
                    s.sims
                        .keys()
                        .map(|key| key_prefix(key).to_owned())
                        .collect()
                })
                .unwrap_or_default(),
            open_journal_entries,
        }
    }
}

/// Why a snapshot call failed. The caller answers with a short code and goes on: a failed or
/// partial snapshot never blocks a change that the user asked for.
#[derive(Debug, thiserror::Error)]
pub enum ServiceError {
    /// A SIM snapshot came without a SIM serial number, and this bridge cannot read it.
    #[error("the SIM serial number is not available")]
    NoSimSerial,
    /// The SIM slot is not valid.
    #[error("the SIM slot is not valid")]
    BadSlot,
    /// The snapshot has no room for one more SIM.
    #[error("the snapshot holds the most SIM sections")]
    TooManySims,
    /// The slot has no known SIM key. A SIM snapshot must come first.
    #[error("no SIM snapshot was taken for this slot")]
    SimUnknown,
    /// The item is not a value or "absent", or its key is not valid.
    #[error("the item is not valid")]
    BadItem,
    /// The store failed.
    #[error("{0}")]
    Store(#[from] StoreError),
    /// The notes file failed.
    #[error("the notes file failed: {0}")]
    Notes(std::io::Error),
}

impl ServiceError {
    /// A short machine-readable code.
    pub const fn code(&self) -> &'static str {
        match self {
            Self::NoSimSerial => "sim_serial_unavailable",
            Self::BadSlot => "bad_slot",
            Self::TooManySims => "too_many_sims",
            Self::SimUnknown => "sim_unknown",
            Self::BadItem => "bad_item",
            Self::Store(StoreError::NewerSchema) => "newer_schema",
            Self::Store(StoreError::OverBound) => "over_bound",
            Self::Store(StoreError::Io { .. }) => "store_failed",
            Self::Notes(_) => "notes_failed",
        }
    }
}

/// The scope of a snapshot call.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Scope {
    /// The items that are not tied to a SIM.
    Global,
    /// The items of the SIM in one slot.
    Sim {
        /// The slot.
        slot: u32,
    },
}

/// The input of [`begin`].
#[derive(Clone, Copy, Debug)]
pub struct Begin<'a> {
    /// The scope.
    pub scope: Scope,
    /// The values that the app read: `(journal target text, state)`.
    pub framework_items: &'a [(String, State)],
    /// The SIM serial number as digits, for a SIM scope. The service makes the key from it at
    /// once and keeps only the key.
    pub serial_digits: Option<&'a [u8]>,
    /// Targets that the framework revert store holds, so that they count as changed.
    pub extra_touched: &'a [String],
}

/// The journal state of the targets that NightJar changed.
struct Journal {
    /// The oldest prior value of each target, with its transaction.
    priors: BTreeMap<String, (u64, Value)>,
    /// The transaction of every line, for the notes file.
    txns: Vec<u64>,
    /// The number of open entries.
    open: u32,
}

fn read_journal(state_dir: &Path) -> Journal {
    let mut journal = Journal {
        priors: BTreeMap::new(),
        txns: Vec::new(),
        open: 0,
    };
    let Ok(scan) = MutationLog::open(state_dir).and_then(|log| log.scan()) else {
        return journal;
    };
    for entry in &scan.entries {
        journal.txns.push(entry.txn);
        // Lines are in file order, so the first line of a target holds the oldest prior value.
        journal
            .priors
            .entry(entry.target.clone())
            .or_insert_with(|| (entry.txn, entry.prev.clone()));
    }
    journal.open = u32::try_from(scan.open_entries().len()).unwrap_or(u32::MAX);
    journal
}

/// The state of the snapshot. It never starts a snapshot.
pub fn status(state_dir: &Path) -> Status {
    let loaded = Store::new(state_dir).load();
    Status::from_loaded(&loaded, read_journal(state_dir).open)
}

/// Marks the snapshot folder as kept after a failed uninstall.
pub fn mark_kept(state_dir: &Path) -> std::io::Result<()> {
    let dir = state_dir.join(STOCK_DIR);
    if !dir.is_dir() {
        return Ok(());
    }
    std::fs::write(dir.join(KEPT_MARKER), b"1")
}

/// The origin of a snapshot that is made now.
fn new_origin(journal: &Journal, env: &Env<'_>) -> Origin {
    if !journal.priors.is_empty() {
        Origin::Upgraded
    } else if env.earlier_install_signs {
        Origin::AfterEarlierInstall
    } else {
        Origin::Fresh
    }
}

/// Loads the snapshot, or makes a new one when none can be used. `None` when the folder holds a
/// snapshot of a higher schema: this build must not touch it.
fn load_or_new(store: &Store, journal: &Journal, env: &Env<'_>) -> Option<Snapshot> {
    match store.load() {
        Loaded::NewerSchema => None,
        Loaded::Snapshot(snapshot) => {
            let mut snapshot = *snapshot;
            let marker = store.dir().join(KEPT_MARKER);
            if marker.exists() {
                snapshot.origin = Origin::CarriedOver;
                if std::fs::remove_file(&marker).is_err() {
                    log::warn!("stock: the kept marker was not removed");
                }
            }
            Some(snapshot)
        }
        // A damaged pair is never taken again over open journal entries: the new snapshot has
        // the journal priors only, and its origin says so.
        Loaded::Damaged => Some(fresh(Origin::AfterEarlierInstall, env)),
        Loaded::None => Some(fresh(new_origin(journal, env), env)),
    }
}

fn fresh(origin: Origin, env: &Env<'_>) -> Snapshot {
    Snapshot::new(origin, env.now_ms, env.device_model)
}

/// Makes room for a firmware section of `build`, and adds it. The oldest section of another build
/// goes first when the snapshot holds the most. Its items are lost to the snapshot only: the
/// journal still holds the prior value of every change.
fn ensure_firmware_section(snapshot: &mut Snapshot, build: &str, now_ms: u64) {
    if snapshot.firmware.contains_key(build) {
        return;
    }
    while snapshot.firmware.len() >= MAX_FIRMWARE_SECTIONS {
        let Some(oldest) = snapshot
            .firmware
            .iter()
            .min_by_key(|(_, section)| section.captured_ms)
            .map(|(name, _)| name.clone())
        else {
            break;
        };
        snapshot.firmware.remove(&oldest);
    }
    snapshot.firmware.insert(
        build.to_owned(),
        FirmwareSection {
            captured_ms: now_ms,
            items: Items::new(),
        },
    );
}

/// The item for `key` when the target was already changed: the journal prior, or unknown.
fn touched_item(key: &str, journal: &Journal, now_ms: u64) -> Item {
    Item {
        state: journal_state(key, journal),
        source: Source::Journal,
        read_ms: now_ms,
    }
}

fn journal_state(key: &str, journal: &Journal) -> State {
    match journal.priors.get(key) {
        Some((_, Value::Absent)) => State::Absent,
        Some((_, value)) => State::Value(value.to_text()),
        None => State::Unknown(REASON_CHANGED_FIRST.to_owned()),
    }
}

/// Starts or completes a snapshot for the global scope, or for one SIM, and writes it.
pub fn begin(state_dir: &Path, env: &Env<'_>, input: &Begin<'_>) -> Result<Status, ServiceError> {
    let store = Store::new(state_dir);
    let journal = read_journal(state_dir);
    let Some(mut snapshot) = load_or_new(&store, &journal, env) else {
        return Ok(Status::from_loaded(&Loaded::NewerSchema, journal.open));
    };
    let mut notes = Notes::load(state_dir);

    if let Some(build) = env.modem_build.filter(|build| !build.is_empty()) {
        ensure_firmware_section(&mut snapshot, build, env.now_ms);
    }

    // The journal priors of targets that NightJar changed already, so that a live read never
    // picks up NightJar's own value.
    let mut touched: BTreeSet<&str> = journal.priors.keys().map(String::as_str).collect();
    touched.extend(input.extra_touched.iter().map(String::as_str));

    let make_item = |key: &str, state: &State| -> Item {
        if touched.contains(key) {
            touched_item(key, &journal, env.now_ms)
        } else {
            Item::live(state.clone(), env.now_ms)
        }
    };

    match input.scope {
        Scope::Global => {
            for (key, state) in input.framework_items {
                let item = make_item(key, state);
                if !put_item(&mut snapshot.global, key, item) {
                    log::warn!("stock: a global item was refused: the section is full");
                }
            }
        }
        Scope::Sim { slot } => {
            if slot > MAX_SLOT {
                return Err(ServiceError::BadSlot);
            }
            let digits = input.serial_digits.ok_or(ServiceError::NoSimSerial)?;
            let salt = store.salt()?;
            let key = sim_key(&salt, digits).ok_or(ServiceError::NoSimSerial)?;
            if !snapshot.sims.contains_key(&key) && snapshot.sims.len() >= MAX_SIM_SECTIONS {
                return Err(ServiceError::TooManySims);
            }
            notes.set_slot_key(slot, &key);
            let section = snapshot.sims.entry(key).or_insert_with(|| SimSection {
                first_slot: slot,
                captured_ms: env.now_ms,
                items: Items::new(),
            });
            for (item_key, state) in input.framework_items {
                let item = make_item(item_key, state);
                if !put_item(&mut section.items, item_key, item) {
                    log::warn!("stock: a SIM item was refused: the section is full");
                }
            }
        }
    }

    // Journal priors that the app did not send: a pending entry found at snapshot time gives its
    // prior as the item value.
    place_journal_items(&mut snapshot, &journal, &notes, env);

    notes.retain_open(&journal.txns);
    store.save(&mut snapshot)?;
    notes.save(state_dir).map_err(ServiceError::Notes)?;
    Ok(Status::from_loaded(
        &Loaded::Snapshot(Box::new(snapshot)),
        journal.open,
    ))
}

/// The slot of a network type target.
fn network_slot(target: &str) -> Option<u32> {
    target
        .strip_prefix(NETWORK_TYPE_TARGET_PREFIX)?
        .parse()
        .ok()
}

/// Puts the journal prior of each target into the section that fits it, when the snapshot holds
/// no item for it yet.
fn place_journal_items(snapshot: &mut Snapshot, journal: &Journal, notes: &Notes, env: &Env<'_>) {
    for (target, (_, value)) in &journal.priors {
        let item = Item {
            state: match value {
                Value::Absent => State::Absent,
                Value::Bytes(_) => State::Value(value.to_text()),
            },
            source: Source::Journal,
            read_ms: env.now_ms,
        };
        if let Some(slot) = network_slot(target) {
            let Some(key) = notes.slot_key(slot) else {
                continue;
            };
            if let Some(section) = snapshot.sims.get_mut(key) {
                put_item(&mut section.items, target, item);
            }
        } else if target.starts_with(nj_writer::efs2::TARGET_PREFIX) || target.starts_with("qmi:") {
            if let Some(section) = env
                .modem_build
                .and_then(|build| snapshot.firmware.get_mut(build))
            {
                put_item(&mut section.items, target, item);
            }
        } else {
            put_item(&mut snapshot.global, target, item);
        }
    }
}

/// The input of [`record`].
#[derive(Clone, Copy, Debug)]
pub struct Record<'a> {
    /// The journal target text.
    pub key: &'a str,
    /// The value before the change: a value or "absent".
    pub state: &'a State,
    /// The slot of the SIM that the setting belongs to, or `None` for a global setting.
    pub sim_slot: Option<u32>,
}

/// Stores the value of one setting before NightJar changes it. The first value of a key wins.
/// An error means that the value is not stored. The caller still makes the change and reports
/// that the old value is not saved.
pub fn record(state_dir: &Path, env: &Env<'_>, input: &Record<'_>) -> Result<(), ServiceError> {
    if input.key.is_empty() || matches!(input.state, State::Unknown(_)) {
        return Err(ServiceError::BadItem);
    }
    let store = Store::new(state_dir);
    let journal = read_journal(state_dir);
    let Some(mut snapshot) = load_or_new(&store, &journal, env) else {
        // A snapshot of a newer NightJar stays as it is. The framework revert store and the
        // journal still hold the prior value of the change.
        log::info!("stock: the snapshot is from a newer NightJar; the value is not stored");
        return Ok(());
    };
    let item = Item::live(input.state.clone(), env.now_ms);
    let stored = match input.sim_slot {
        None => put_item(&mut snapshot.global, input.key, item),
        Some(slot) => {
            let notes = Notes::load(state_dir);
            let key = notes.slot_key(slot).ok_or(ServiceError::SimUnknown)?;
            let section = snapshot.sims.get_mut(key).ok_or(ServiceError::SimUnknown)?;
            put_item(&mut section.items, input.key, item)
        }
    };
    if !stored {
        return Err(ServiceError::Store(StoreError::OverBound));
    }
    store.save(&mut snapshot)?;
    Ok(())
}

/// Runs after each bridge write of transaction `txn`: stores the SIM key and the firmware build of
/// the change in the notes file, and the prior value in the snapshot. A failure is logged and
/// never fails the write: the restore then falls back on the checks that need no note.
pub fn note_write(state_dir: &Path, env: &Env<'_>, txn: u64) {
    if let Err(code) = note_write_inner(state_dir, env, txn) {
        log::warn!("stock: the note of transaction {txn} was not stored: {code}");
    }
}

fn note_write_inner(state_dir: &Path, env: &Env<'_>, txn: u64) -> Result<(), &'static str> {
    let scan = MutationLog::open(state_dir)
        .and_then(|log| log.scan())
        .map_err(|_| "the log cannot be read")?;
    let Some(entry) = scan.entries.iter().find(|entry| entry.txn == txn) else {
        return Err("no log line for the transaction");
    };
    let mut notes = Notes::load(state_dir);
    let mut note = Note::default();
    if let Some(slot) = network_slot(&entry.target) {
        note.sim = notes.slot_key(slot).map(str::to_owned);
    }
    let firmware = entry.target.starts_with(nj_writer::efs2::TARGET_PREFIX)
        || entry.target.starts_with("qmi:");
    if firmware {
        note.build = env
            .modem_build
            .filter(|build| !build.is_empty())
            .map(str::to_owned);
    }
    notes.add(txn, note);
    notes.save(state_dir).map_err(|_| "the notes file failed")?;

    // The prior value of the first change of a target is the stock value.
    let journal = read_journal(state_dir);
    let store = Store::new(state_dir);
    let Some(mut snapshot) = load_or_new(&store, &journal, env) else {
        return Ok(());
    };
    if let Some(build) = env
        .modem_build
        .filter(|build| firmware && !build.is_empty())
    {
        ensure_firmware_section(&mut snapshot, build, env.now_ms);
    }
    place_journal_items(&mut snapshot, &journal, &notes, env);
    store
        .save(&mut snapshot)
        .map_err(|_| "the snapshot failed")?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use nj_writer::gate::MutationKind;
    use nj_writer::log::entry::{Entry, EntryState};

    use super::*;

    fn temp_state_dir(tag: &str) -> PathBuf {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("nj-svc-{tag}-{}-{n}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::create_dir_all(&dir);
        dir
    }

    fn env() -> Env<'static> {
        Env {
            now_ms: 1_000,
            device_model: "CPH2649",
            earlier_install_signs: false,
            modem_build: Some("MPSS.DE.7.0"),
        }
    }

    fn items(list: &[(&str, &str)]) -> Vec<(String, State)> {
        list.iter()
            .map(|(k, v)| ((*k).to_owned(), State::Value((*v).to_owned())))
            .collect()
    }

    fn log_entry(txn: u64, target: &str, kind: MutationKind, prev: Value) -> Entry {
        Entry {
            txn,
            ts: txn,
            kind,
            target: target.to_owned(),
            prev,
            new: Value::Bytes(vec![9]),
            state: EntryState::Pending,
        }
    }

    fn append(dir: &Path, entry: &Entry) {
        let mut log = MutationLog::open(dir).ok();
        assert!(log.as_mut().is_some_and(|log| log.append(entry).is_ok()));
    }

    fn global(dir: &Path) -> Vec<(String, State)> {
        match Store::new(dir).load() {
            Loaded::Snapshot(s) => s
                .global
                .iter()
                .map(|(k, v)| (k.clone(), v.state.clone()))
                .collect(),
            _ => Vec::new(),
        }
    }

    #[test]
    fn no_snapshot_reads_as_none_and_status_never_starts_one() {
        let dir = temp_state_dir("none");
        assert_eq!(status(&dir).state, StatusState::None);
        assert!(!Store::new(&dir).exists());
    }

    #[test]
    fn a_global_begin_seals_the_items_and_the_first_value_wins() {
        let dir = temp_state_dir("global");
        let input = items(&[("airplane", "0"), ("toggle:null_cipher", "true")]);
        let begin_input = Begin {
            scope: Scope::Global,
            framework_items: &input,
            serial_digits: None,
            extra_touched: &[],
        };
        let status1 = begin(&dir, &env(), &begin_input);
        assert!(matches!(&status1, Ok(s) if s.state == StatusState::Sealed
            && s.origin == Some(Origin::Fresh) && s.generation == 1));
        // A second begin with other values changes nothing.
        let again = items(&[("airplane", "1")]);
        let second = Begin {
            framework_items: &again,
            ..begin_input
        };
        assert!(begin(&dir, &env(), &second).is_ok());
        assert!(global(&dir).contains(&("airplane".to_owned(), State::Value("0".to_owned()))));
    }

    #[test]
    fn an_unknown_item_stays_unknown_and_is_listed_then_filled_later() {
        let dir = temp_state_dir("partial");
        let first = vec![(
            "oplus_sa_mode".to_owned(),
            State::Unknown("timeout".to_owned()),
        )];
        let input = Begin {
            scope: Scope::Global,
            framework_items: &first,
            serial_digits: None,
            extra_touched: &[],
        };
        let got = begin(&dir, &env(), &input);
        assert!(
            matches!(&got, Ok(s) if s.state == StatusState::SealedPartial && s.unknown.len() == 1)
        );
        let later = items(&[("oplus_sa_mode", "2")]);
        let input = Begin {
            framework_items: &later,
            ..input
        };
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Ok(s) if s.state == StatusState::Sealed));
    }

    #[test]
    fn a_target_changed_before_the_snapshot_takes_the_journal_prior() {
        let dir = temp_state_dir("touched");
        append(
            &dir,
            &log_entry(
                1,
                "sys:airplane:mode",
                MutationKind::SystemCommand,
                Value::Bytes(b"0".to_vec()),
            ),
        );
        let live = items(&[("sys:airplane:mode", "1")]);
        let input = Begin {
            scope: Scope::Global,
            framework_items: &live,
            serial_digits: None,
            extra_touched: &[],
        };
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Ok(s) if s.origin == Some(Origin::Upgraded)));
        let expected = Value::Bytes(b"0".to_vec()).to_text();
        assert!(global(&dir).contains(&("sys:airplane:mode".to_owned(), State::Value(expected))));
    }

    #[test]
    fn a_framework_store_target_without_a_prior_stays_unknown() {
        let dir = temp_state_dir("extra");
        let live = items(&[("setting:global:x", "1")]);
        let extra = vec!["setting:global:x".to_owned()];
        let input = Begin {
            scope: Scope::Global,
            framework_items: &live,
            serial_digits: None,
            extra_touched: &extra,
        };
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Ok(s) if s.state == StatusState::SealedPartial));
    }

    #[test]
    fn a_sim_begin_makes_a_keyed_section_and_the_serial_is_never_stored() {
        let dir = temp_state_dir("sim");
        let list = items(&[("nettype:user", "00ff")]);
        let digits = b"8900101000000000001";
        let input = Begin {
            scope: Scope::Sim { slot: 1 },
            framework_items: &list,
            serial_digits: Some(digits),
            extra_touched: &[],
        };
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Ok(s) if s.sim_prefixes.len() == 1));
        let mut found = String::new();
        if let Ok(entries) = std::fs::read_dir(dir.join(STOCK_DIR)) {
            for file in entries.flatten() {
                if file.file_name() != "salt"
                    && let Ok(bytes) = std::fs::read(file.path())
                {
                    found.push_str(&String::from_utf8_lossy(&bytes));
                }
            }
        }
        assert!(!found.contains("8900101000000000001"));
        let notes = Notes::load(&dir);
        assert!(notes.slot_key(1).is_some());
    }

    #[test]
    fn a_sim_begin_without_a_serial_fails_with_a_code() {
        let dir = temp_state_dir("noserial");
        let input = Begin {
            scope: Scope::Sim { slot: 0 },
            framework_items: &[],
            serial_digits: None,
            extra_touched: &[],
        };
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Err(e) if e.code() == "sim_serial_unavailable"));
    }

    #[test]
    fn a_higher_schema_is_reported_and_left_alone() {
        let dir = temp_state_dir("newer");
        let store = Store::new(&dir);
        assert!(super::super::store::ensure_private_dir(store.dir()).is_ok());
        let path = store.dir().join(super::super::store::CURRENT_FILE);
        assert!(std::fs::write(&path, b"{\"schema\":2}").is_ok());
        let input = Begin {
            scope: Scope::Global,
            framework_items: &[],
            serial_digits: None,
            extra_touched: &[],
        };
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Ok(s) if s.state == StatusState::NewerSchema));
        assert_eq!(std::fs::read(&path).ok(), Some(b"{\"schema\":2}".to_vec()));
    }

    #[test]
    fn a_damaged_pair_starts_a_new_snapshot_after_an_earlier_install() {
        let dir = temp_state_dir("damaged");
        let store = Store::new(&dir);
        assert!(super::super::store::ensure_private_dir(store.dir()).is_ok());
        assert!(std::fs::write(store.dir().join(super::super::store::CURRENT_FILE), b"x").is_ok());
        let input = Begin {
            scope: Scope::Global,
            framework_items: &[],
            serial_digits: None,
            extra_touched: &[],
        };
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Ok(s) if s.origin == Some(Origin::AfterEarlierInstall)));
    }

    #[test]
    fn a_kept_marker_makes_the_next_snapshot_carried_over() {
        let dir = temp_state_dir("kept");
        let input = Begin {
            scope: Scope::Global,
            framework_items: &[],
            serial_digits: None,
            extra_touched: &[],
        };
        assert!(begin(&dir, &env(), &input).is_ok());
        assert!(mark_kept(&dir).is_ok());
        let got = begin(&dir, &env(), &input);
        assert!(matches!(&got, Ok(s) if s.origin == Some(Origin::CarriedOver)));
        assert!(!dir.join(STOCK_DIR).join(KEPT_MARKER).exists());
    }

    #[test]
    fn record_stores_the_first_value_and_refuses_bad_input() {
        let dir = temp_state_dir("record");
        let value = State::Value("0".to_owned());
        let first = Record {
            key: "airplane",
            state: &value,
            sim_slot: None,
        };
        assert!(record(&dir, &env(), &first).is_ok());
        let other = State::Value("1".to_owned());
        let second = Record {
            state: &other,
            ..first
        };
        assert!(record(&dir, &env(), &second).is_ok());
        assert!(global(&dir).contains(&("airplane".to_owned(), value.clone())));
        let unknown = State::Unknown("x".to_owned());
        let bad = Record {
            state: &unknown,
            ..first
        };
        assert!(matches!(
            record(&dir, &env(), &bad),
            Err(ServiceError::BadItem)
        ));
        let sim = Record {
            sim_slot: Some(1),
            ..first
        };
        assert!(matches!(
            record(&dir, &env(), &sim),
            Err(ServiceError::SimUnknown)
        ));
    }

    #[test]
    fn note_write_stores_the_build_and_the_sim_key() {
        let dir = temp_state_dir("note");
        let list = items(&[("nettype:user", "00ff")]);
        let sim_input = Begin {
            scope: Scope::Sim { slot: 1 },
            framework_items: &list,
            serial_digits: Some(b"8900101000000000001"),
            extra_touched: &[],
        };
        assert!(begin(&dir, &env(), &sim_input).is_ok());
        append(
            &dir,
            &log_entry(7, "efs:/nv/item_files/x", MutationKind::Efs2, Value::Absent),
        );
        append(
            &dir,
            &log_entry(
                8,
                "network_type:sim1",
                MutationKind::NetworkType,
                Value::Bytes(vec![1, 0, 0, 0, 0, 0, 0, 0]),
            ),
        );
        note_write(&dir, &env(), 7);
        note_write(&dir, &env(), 8);
        let notes = Notes::load(&dir);
        assert_eq!(
            notes.get(7).and_then(|n| n.build.clone()),
            Some("MPSS.DE.7.0".to_owned())
        );
        assert!(notes.get(8).and_then(|n| n.sim.clone()).is_some());
        // The prior of a file that did not exist is stored as "absent" in the firmware section.
        let stored = match Store::new(&dir).load() {
            Loaded::Snapshot(s) => s
                .firmware
                .get("MPSS.DE.7.0")
                .and_then(|f| f.items.get("efs:/nv/item_files/x"))
                .map(|i| i.state.clone()),
            _ => None,
        };
        assert_eq!(stored, Some(State::Absent));
    }

    #[test]
    fn a_new_firmware_build_adds_a_section_and_the_oldest_goes_at_the_bound() {
        let dir = temp_state_dir("fw");
        for (n, build) in ["B1", "B2", "B3", "B4", "B5"].into_iter().enumerate() {
            let at = Env {
                now_ms: u64::try_from(n).unwrap_or(0).saturating_add(1),
                modem_build: Some(build),
                ..env()
            };
            let input = Begin {
                scope: Scope::Global,
                framework_items: &[],
                serial_digits: None,
                extra_touched: &[],
            };
            assert!(begin(&dir, &at, &input).is_ok());
        }
        match Store::new(&dir).load() {
            Loaded::Snapshot(s) => {
                assert_eq!(s.firmware.len(), MAX_FIRMWARE_SECTIONS);
                assert!(!s.firmware.contains_key("B1"));
                assert!(s.firmware.contains_key("B5"));
            }
            other => assert!(matches!(other, Loaded::Snapshot(_))),
        }
    }
}
