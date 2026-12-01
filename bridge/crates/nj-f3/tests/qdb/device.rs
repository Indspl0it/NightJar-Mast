//! Comparison with the device databases.
//!
//! The device `.qdb` files and their text exports are never part of the
//! repository. Set the variables of at least one pair:
//!
//! * `NJ_DEVICE_QDB` and `NJ_DEVICE_QDB_TEXT`: the main image database and
//!   the text table that the reference tools exported from it;
//! * `NJ_DEVICE_OEM_QDB` and `NJ_DEVICE_OEM_QDB_TEXT`: the same for the OEM
//!   protection domain database.
//!
//! The test needs files that are never in the repository, so it is marked
//! ignored. Run it with `cargo test --test qdb -- --ignored device_table`.
//! Run without any pair set, it fails and names the variables.
//!
//! On the reference device the main table has 120,444 Content rows, 363,890
//! Mtrace rows (142,085 stripped) and 18,623 strings; the OEM table has 396
//! Content rows and 3 Mtrace rows. The test checks against the export, not
//! against these numbers.

use std::ffi::OsString;
use std::time::{Duration, Instant};

use nj_f3::qdb::{QdbIndex, Section, decode_container, rows, sha256};

use crate::support::{TempDir, to_lf};

/// One expected row: section, hash and the fields after the hash.
type ReferenceRow<'a> = (Section, u32, Vec<&'a [u8]>);

/// The section rule, written out on its own: rows only between `<Name>` and
/// `<\Name>` lines; split on the first 5, 6 or 1 colons; a decimal hash that
/// fits in `u32`.
fn reference_rows(text: &[u8]) -> Vec<ReferenceRow<'_>> {
    let mut out = Vec::new();
    let mut section: Option<Section> = None;
    for raw in text.split(|byte| *byte == b'\n') {
        let line = raw.strip_suffix(b"\r").unwrap_or(raw);
        let trimmed = line.trim_ascii();
        match trimmed {
            b"<Content>" => section = Some(Section::Content),
            b"<MtraceContent>" => section = Some(Section::Mtrace),
            b"<QtraceStrContent>" => section = Some(Section::QtraceStr),
            b"<\\Content>" | b"<\\MtraceContent>" | b"<\\QtraceStrContent>" => section = None,
            _ => {
                let Some(current) = section else { continue };
                let fields = match current {
                    Section::Content => 6,
                    Section::Mtrace => 7,
                    Section::QtraceStr => 2,
                };
                let parts: Vec<&[u8]> = line.splitn(fields, |byte| *byte == b':').collect();
                if parts.len() != fields
                    || parts[0].is_empty()
                    || !parts[0].iter().all(u8::is_ascii_digit)
                {
                    continue;
                }
                let Ok(hash) = std::str::from_utf8(parts[0]).unwrap().parse::<u32>() else {
                    continue;
                };
                out.push((current, hash, parts[1..].to_vec()));
            }
        }
    }
    out
}

fn compare(qdb_path: OsString, text_path: OsString) {
    let qdb = std::fs::read(&qdb_path).unwrap();
    let reference_text = to_lf(&std::fs::read(&text_path).unwrap());
    let expected = reference_rows(&reference_text);

    let container = decode_container(&qdb).unwrap();
    let (actual, summary) = rows(&container.text).unwrap();
    assert_eq!(actual.len(), expected.len(), "row count of {qdb_path:?}");
    for ((_, row), (section, hash, fields)) in actual.iter().zip(&expected) {
        assert_eq!((row.section, row.hash), (*section, *hash));
        let actual_fields: Vec<&[u8]> = match row.section {
            Section::Content => vec![row.ss_mask, row.ssid, row.line, row.file, row.text],
            Section::Mtrace => vec![row.line, row.level, row.client, row.file, row.tag, row.text],
            Section::QtraceStr => vec![row.text],
        };
        assert_eq!(&actual_fields, fields, "row {section:?} {hash}");
    }
    let expected_stripped = expected
        .iter()
        .filter(|(section, _, fields)| match section {
            Section::Content => fields[3].is_empty(),
            Section::Mtrace => fields[3].is_empty(),
            Section::QtraceStr => false,
        })
        .count();
    assert_eq!(summary.stripped, expected_stripped);
    eprintln!(
        "{qdb_path:?}: rows {:?} (Content, Mtrace, strings), {} stripped, {} malformed",
        summary.rows, summary.stripped, summary.malformed
    );

    // Build once, store, and load again as on the next start.
    let sha = sha256(&qdb);
    let started = Instant::now();
    let built = QdbIndex::build(&qdb, &sha).unwrap();
    let build_time = started.elapsed();
    let cache = TempDir::new("device");
    built.store(cache.path()).unwrap();
    let started = Instant::now();
    let loaded = QdbIndex::load(cache.path(), &sha).unwrap();
    let load_time = started.elapsed();
    for (section, hash, fields) in &expected {
        let row = loaded.lookup(*section, *hash).unwrap();
        assert_eq!(Some(&row.text), fields.last(), "lookup {section:?} {hash}");
    }
    eprintln!("{qdb_path:?}: build {build_time:?}, load {load_time:?}");
    // Host timings are only a lower bound for the device. They are checked
    // in an optimised build only.
    if !cfg!(debug_assertions) {
        assert!(
            build_time <= Duration::from_secs(2),
            "build took {build_time:?}"
        );
        assert!(
            load_time <= Duration::from_millis(50),
            "load took {load_time:?}"
        );
    }
}

#[test]
#[ignore = "needs the device files named by NJ_DEVICE_QDB / NJ_DEVICE_QDB_TEXT or the OEM pair"]
fn device_table_equals_the_reference_export_row_for_row() {
    let pairs = [
        ("NJ_DEVICE_QDB", "NJ_DEVICE_QDB_TEXT"),
        ("NJ_DEVICE_OEM_QDB", "NJ_DEVICE_OEM_QDB_TEXT"),
    ];
    let mut compared = 0u32;
    for (qdb_var, text_var) in pairs {
        if let (Some(qdb), Some(text)) = (std::env::var_os(qdb_var), std::env::var_os(text_var)) {
            compare(qdb, text);
            compared = compared.saturating_add(1);
        }
    }
    assert!(
        compared > 0,
        "set NJ_DEVICE_QDB and NJ_DEVICE_QDB_TEXT (or the OEM pair) to run the device comparison"
    );
}
