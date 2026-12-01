//! The notes file `stock/notes.json`: what the mutation log does not say about each entry.
//!
//! A mutation log line holds the journal transaction, the target and the two values. It does not
//! hold the SIM that a per-SIM change was made on, or the modem firmware build that a modem file
//! was changed under. The restore needs both: a SIM swap must not put the prior value of SIM A on
//! SIM B, and a firmware update must not get an old byte value. The bridge writes one note for
//! each change, next to the log line, and the restore planner reads it.
//!
//! The file also keeps the SIM key last reported for each slot, so that a change made on a slot
//! gets the key of the SIM that the app reported there.
//!
//! The file is bounded and written whole (temporary file, sync, rename). A missing or damaged
//! file reads as empty: the planner then falls back on the checks that need no note.

use std::collections::BTreeMap;
use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};

use serde_json::{Map, Value as Json, json};

use super::hmac::is_sim_key;
use super::model::MAX_BUILD_LEN;
use super::store::{STOCK_DIR, ensure_private_dir, sync_dir};

/// The name of the notes file inside `stock/`.
pub const NOTES_FILE: &str = "notes.json";
/// The most notes kept. The oldest transaction numbers go first.
pub const MAX_NOTES: usize = 4096;
/// The largest notes file that is read, in bytes.
pub const MAX_NOTES_BYTES: usize = 1_048_576;
/// The highest SIM slot number that the notes accept.
pub const MAX_SLOT: u32 = 7;

/// What is known about one journal entry.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Note {
    /// The SIM key of the SIM that a per-SIM change was made on.
    pub sim: Option<String>,
    /// The modem firmware build that was running at the change.
    pub build: Option<String>,
}

/// The notes of one state folder.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Notes {
    entries: BTreeMap<u64, Note>,
    slots: BTreeMap<u32, String>,
}

impl Notes {
    /// The notes in `state_dir`. A missing, oversize or damaged file gives empty notes.
    pub fn load(state_dir: &Path) -> Self {
        Self::read(&path_in(state_dir)).unwrap_or_default()
    }

    fn read(path: &Path) -> Option<Self> {
        let meta = fs::metadata(path).ok()?;
        if usize::try_from(meta.len()).ok()? > MAX_NOTES_BYTES {
            return None;
        }
        let text = fs::read_to_string(path).ok()?;
        Self::from_text(&text)
    }

    /// Parses the file text. `None` when it is not valid.
    pub fn from_text(text: &str) -> Option<Self> {
        let json: Json = serde_json::from_str(text).ok()?;
        if json.get("version")?.as_u64()? != 1 {
            return None;
        }
        let mut notes = Self::default();
        for (txn, value) in json.get("entries")?.as_object()? {
            if notes.entries.len() >= MAX_NOTES {
                return None;
            }
            let txn: u64 = txn.parse().ok()?;
            let sim = optional_text(value.get("sim"), is_sim_key)?;
            let build = optional_text(value.get("build"), valid_build)?;
            notes.entries.insert(txn, Note { sim, build });
        }
        for (slot, key) in json.get("slots")?.as_object()? {
            let slot: u32 = slot.parse().ok()?;
            let key = key.as_str()?;
            if slot > MAX_SLOT || !is_sim_key(key) {
                return None;
            }
            notes.slots.insert(slot, key.to_owned());
        }
        Some(notes)
    }

    /// The file text.
    pub fn to_text(&self) -> String {
        let entries: Map<String, Json> = self
            .entries
            .iter()
            .map(|(txn, note)| {
                (
                    txn.to_string(),
                    json!({ "sim": note.sim, "build": note.build }),
                )
            })
            .collect();
        let slots: Map<String, Json> = self
            .slots
            .iter()
            .map(|(slot, key)| (slot.to_string(), json!(key)))
            .collect();
        json!({ "version": 1, "entries": entries, "slots": slots }).to_string()
    }

    /// The note of journal transaction `txn`.
    pub fn get(&self, txn: u64) -> Option<&Note> {
        self.entries.get(&txn)
    }

    /// Adds the note of `txn`. The first note of a transaction stays. When the file is full, the
    /// lowest transaction numbers are dropped.
    pub fn add(&mut self, txn: u64, note: Note) {
        self.entries.entry(txn).or_insert(note);
        while self.entries.len() > MAX_NOTES {
            let Some(first) = self.entries.keys().next().copied() else {
                break;
            };
            self.entries.remove(&first);
        }
    }

    /// Keeps the notes of the transactions in `open` only.
    pub fn retain_open(&mut self, open: &[u64]) {
        self.entries.retain(|txn, _| open.contains(txn));
    }

    /// The SIM key last reported for `slot`.
    pub fn slot_key(&self, slot: u32) -> Option<&str> {
        self.slots.get(&slot).map(String::as_str)
    }

    /// Records the SIM key of `slot`. False when the slot or the key is not valid.
    pub fn set_slot_key(&mut self, slot: u32, key: &str) -> bool {
        if slot > MAX_SLOT || !is_sim_key(key) {
            return false;
        }
        self.slots.insert(slot, key.to_owned());
        true
    }

    /// Writes the notes to `state_dir/stock/notes.json`.
    pub fn save(&self, state_dir: &Path) -> io::Result<()> {
        let path = path_in(state_dir);
        let dir = path.parent().unwrap_or(state_dir);
        ensure_private_dir(dir)?;
        let temp = path.with_extension("tmp");
        {
            let mut file = fs::File::create(&temp)?;
            file.write_all(self.to_text().as_bytes())?;
            file.sync_all()?;
        }
        fs::rename(&temp, &path)?;
        sync_dir(dir)
    }
}

fn path_in(state_dir: &Path) -> PathBuf {
    state_dir.join(STOCK_DIR).join(NOTES_FILE)
}

fn valid_build(text: &str) -> bool {
    !text.is_empty() && text.len() <= MAX_BUILD_LEN && !text.chars().any(char::is_control)
}

/// `Some(None)` for a missing or null field, `Some(Some(text))` for a valid text, `None` for a
/// field of the wrong type or a text that fails `valid`.
fn optional_text(field: Option<&Json>, valid: fn(&str) -> bool) -> Option<Option<String>> {
    match field {
        None | Some(Json::Null) => Some(None),
        Some(Json::String(text)) if valid(text) => Some(Some(text.clone())),
        Some(_) => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key(n: u8) -> String {
        super::super::hmac::to_hex(&[n; 16])
    }

    #[test]
    fn notes_round_trip_through_the_text() {
        let mut notes = Notes::default();
        notes.add(
            7,
            Note {
                sim: Some(key(1)),
                build: Some("MPSS.DE.7.0".to_owned()),
            },
        );
        notes.add(8, Note::default());
        assert!(notes.set_slot_key(1, &key(2)));
        assert_eq!(Notes::from_text(&notes.to_text()), Some(notes));
    }

    #[test]
    fn the_first_note_of_a_transaction_stays() {
        let mut notes = Notes::default();
        notes.add(
            1,
            Note {
                sim: Some(key(1)),
                build: None,
            },
        );
        notes.add(
            1,
            Note {
                sim: Some(key(2)),
                build: None,
            },
        );
        assert_eq!(notes.get(1).and_then(|n| n.sim.clone()), Some(key(1)));
    }

    #[test]
    fn a_full_file_drops_the_lowest_transactions() {
        let mut notes = Notes::default();
        for txn in 1..=u64::try_from(MAX_NOTES).unwrap_or(0).saturating_add(5) {
            notes.add(txn, Note::default());
        }
        assert_eq!(notes.entries.len(), MAX_NOTES);
        assert!(notes.get(1).is_none());
        assert!(
            notes
                .get(u64::try_from(MAX_NOTES).unwrap_or(0).saturating_add(5))
                .is_some()
        );
    }

    #[test]
    fn bad_text_reads_as_none() {
        for text in [
            "",
            "{}",
            "{\"version\":2,\"entries\":{},\"slots\":{}}",
            "{\"version\":1,\"entries\":{\"x\":{}},\"slots\":{}}",
            "{\"version\":1,\"entries\":{\"1\":{\"sim\":\"abc\"}},\"slots\":{}}",
            "{\"version\":1,\"entries\":{},\"slots\":{\"9\":\"00000000000000000000000000000000\"}}",
        ] {
            assert_eq!(Notes::from_text(text), None, "{text}");
        }
    }

    #[test]
    fn retain_open_keeps_only_the_named_transactions() {
        let mut notes = Notes::default();
        for txn in 1..=4 {
            notes.add(txn, Note::default());
        }
        notes.retain_open(&[2, 4]);
        assert!(notes.get(1).is_none() && notes.get(2).is_some() && notes.get(4).is_some());
    }

    #[test]
    fn save_and_load_use_the_stock_folder() {
        let dir = std::env::temp_dir().join(format!("nj-notes-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let _ = fs::create_dir_all(&dir);
        let mut notes = Notes::default();
        notes.add(
            3,
            Note {
                sim: None,
                build: Some("B1".to_owned()),
            },
        );
        assert!(notes.save(&dir).is_ok());
        assert_eq!(Notes::load(&dir), notes);
        assert!(fs::write(dir.join(STOCK_DIR).join(NOTES_FILE), b"junk").is_ok());
        assert_eq!(Notes::load(&dir), Notes::default());
    }
}
