//! The planned restore: order by radio layer, a value that a person changed later, a firmware
//! change, a missing SIM and the rule that no put-back waits.

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nj_restore::{Current, ItemResult, Reverter, World, restore_planned};
use nj_writer::efs2::RevertOutcome;
use nj_writer::gate::MutationKind;
use nj_writer::log::MutationLog;
use nj_writer::log::entry::{Entry, EntryState, Value};

fn temp_state_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR"))
        .join(format!("nj-planned-{tag}-{}-{n}", std::process::id()));
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

fn now() -> u64 {
    7
}

fn entry(txn: u64, kind: MutationKind, target: &str, state: EntryState) -> Entry {
    Entry {
        txn,
        ts: txn,
        kind,
        target: target.to_owned(),
        prev: Value::Bytes(vec![0x01]),
        new: Value::Bytes(vec![0x02]),
        state,
    }
}

fn append(dir: &Path, entries: &[Entry]) -> Result<(), Box<dyn std::error::Error>> {
    let mut log = MutationLog::open(dir)?;
    for e in entries {
        log.append(e)?;
    }
    Ok(())
}

/// Reverts like the writer: closes the entry and logs the order of the calls.
struct Fake {
    dir: PathBuf,
    order: Vec<String>,
    current: BTreeMap<String, Current>,
}

impl Fake {
    fn new(dir: &Path) -> Self {
        Self {
            dir: dir.to_path_buf(),
            order: Vec::new(),
            current: BTreeMap::new(),
        }
    }
}

impl Reverter for Fake {
    fn revert(&mut self, entry: &Entry) -> RevertOutcome {
        self.order.push(entry.target.clone());
        let Ok(mut log) = MutationLog::open(&self.dir) else {
            return RevertOutcome::Reverted { recorded: false };
        };
        let closed = Entry {
            state: EntryState::Restored,
            ..entry.clone()
        };
        RevertOutcome::Reverted {
            recorded: log.append(&closed).is_ok(),
        }
    }

    fn current(&mut self, entry: &Entry) -> Current {
        self.current
            .get(&entry.target)
            .cloned()
            .unwrap_or(Current::Unchecked)
    }
}

#[test]
fn the_modem_layer_is_put_back_before_the_network_type_and_the_overlay()
-> Result<(), Box<dyn std::error::Error>> {
    let dir = temp_state_dir("order")?;
    append(
        &dir,
        &[
            entry(1, MutationKind::Overlay, "overlay", EntryState::Verified),
            entry(
                2,
                MutationKind::NetworkType,
                "nettype:user",
                EntryState::Verified,
            ),
            entry(
                3,
                MutationKind::Efs2,
                "/nv/item_files/x",
                EntryState::Verified,
            ),
        ],
    )?;
    let mut fake = Fake::new(&dir);

    let run = restore_planned(&dir, &mut fake, &World::default(), &now);

    assert!(run.all_reverted());
    let efs = fake.order.iter().position(|t| t.starts_with("/nv"));
    let net = fake.order.iter().position(|t| t.starts_with("nettype"));
    let overlay = fake.order.iter().position(|t| t == "overlay");
    assert!(efs < net && net < overlay, "order was {:?}", fake.order);
    Ok(())
}

#[test]
fn a_value_that_a_person_changed_later_is_left_alone_and_the_entry_closes()
-> Result<(), Box<dyn std::error::Error>> {
    let dir = temp_state_dir("drift")?;
    append(
        &dir,
        &[entry(
            1,
            MutationKind::Efs2,
            "/nv/item_files/x",
            EntryState::Verified,
        )],
    )?;
    let mut fake = Fake::new(&dir);
    fake.current.insert(
        "/nv/item_files/x".to_owned(),
        Current::Value(Value::Bytes(vec![0x09])),
    );

    let run = restore_planned(&dir, &mut fake, &World::default(), &now);

    assert!(
        fake.order.is_empty(),
        "nothing is written over a later change"
    );
    assert!(matches!(
        run.items.first().map(|i| &i.result),
        Some(ItemResult::ChangedOutside { recorded: true })
    ));
    assert!(run.all_reverted());
    Ok(())
}

#[test]
fn a_value_that_still_holds_the_change_is_reverted() -> Result<(), Box<dyn std::error::Error>> {
    let dir = temp_state_dir("same")?;
    append(
        &dir,
        &[entry(
            1,
            MutationKind::Efs2,
            "/nv/item_files/x",
            EntryState::Verified,
        )],
    )?;
    let mut fake = Fake::new(&dir);
    fake.current.insert(
        "/nv/item_files/x".to_owned(),
        Current::Value(Value::Bytes(vec![0x02])),
    );

    let run = restore_planned(&dir, &mut fake, &World::default(), &now);

    assert_eq!(fake.order, vec!["/nv/item_files/x".to_owned()]);
    assert!(run.all_reverted());
    Ok(())
}

#[test]
fn a_pending_entry_is_always_reverted() -> Result<(), Box<dyn std::error::Error>> {
    let dir = temp_state_dir("pending")?;
    append(
        &dir,
        &[entry(
            1,
            MutationKind::Efs2,
            "/nv/item_files/x",
            EntryState::Pending,
        )],
    )?;
    let mut fake = Fake::new(&dir);
    fake.current.insert(
        "/nv/item_files/x".to_owned(),
        Current::Value(Value::Bytes(vec![0x09])),
    );

    let run = restore_planned(&dir, &mut fake, &World::default(), &now);

    assert_eq!(fake.order.len(), 1, "a half done write is put back");
    assert!(run.all_reverted());
    Ok(())
}

#[test]
fn an_empty_log_is_a_complete_restore() -> Result<(), Box<dyn std::error::Error>> {
    let dir = temp_state_dir("empty")?;
    let mut fake = Fake::new(&dir);

    let run = restore_planned(&dir, &mut fake, &World::default(), &now);

    assert!(run.items.is_empty());
    assert!(run.all_reverted());
    Ok(())
}
