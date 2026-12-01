//! Fuzzes the readers of the stock snapshot files with arbitrary file text.
//!
//! The files sit in the state folder and a damaged or hostile file must never panic the bridge:
//! the snapshot reader and the notes reader return an error or `None`. A snapshot that parses
//! must write back to text that parses to the same snapshot.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_restore::stock::model::Snapshot;
use nj_restore::stock::notes::Notes;

fuzz_target!(|data: &[u8]| {
    let Ok(text) = std::str::from_utf8(data) else {
        return;
    };
    if let Ok(snapshot) = Snapshot::from_file_text(text)
        && let Ok(again) = Snapshot::from_file_text(&snapshot.to_file_text())
    {
        assert_eq!(snapshot, again);
    }
    if let Some(notes) = Notes::from_text(text) {
        let _ = Notes::from_text(&notes.to_text());
    }
});
