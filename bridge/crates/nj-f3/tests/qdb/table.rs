//! A loaded database gives the same table, row for row and section by
//! section, as the section rule run in Python: `Content` rows split on the
//! first 5 colons, `MtraceContent` rows on the first 6, string-table rows on
//! the first one. Rows with an empty file field are flagged stripped.

use nj_f3::qdb::{
    QdbError, QdbGuid, QdbIndex, QdbRow, Section, decode_container, rows, sha256, sha256_hex,
};

use crate::support::{
    ExpectedRow, SYNTHETIC_GUID, SYNTHETIC_MALFORMED, SYNTHETIC_QDB, SYNTHETIC_QDB_SHA256_HEX,
    SYNTHETIC_ROWS, SYNTHETIC_ROWS_PER_SECTION, SYNTHETIC_STRIPPED, TABLE_TEXT, expected_rows,
    qdb_bytes, sha_from_hex, table_text, to_crlf, to_lf,
};

fn assert_row_matches(actual: &QdbRow<'_>, expected: &ExpectedRow) {
    let at = (expected.section, expected.hash);
    assert_eq!(actual.section, expected.section, "{at:?}");
    assert_eq!(actual.hash, expected.hash, "{at:?}");
    assert_eq!(
        actual.ss_mask,
        expected.ss_mask.as_slice(),
        "ss_mask {at:?}"
    );
    assert_eq!(actual.ssid, expected.ssid.as_slice(), "ssid {at:?}");
    assert_eq!(actual.line, expected.line.as_slice(), "line {at:?}");
    assert_eq!(actual.level, expected.level.as_slice(), "level {at:?}");
    assert_eq!(actual.client, expected.client.as_slice(), "client {at:?}");
    assert_eq!(actual.file, expected.file.as_slice(), "file {at:?}");
    assert_eq!(actual.tag, expected.tag.as_slice(), "tag {at:?}");
    assert_eq!(actual.text, expected.text.as_slice(), "text {at:?}");
    assert_eq!(actual.stripped(), expected.stripped, "stripped {at:?}");
}

fn synthetic_sha() -> [u8; 32] {
    sha_from_hex(SYNTHETIC_QDB_SHA256_HEX)
}

#[test]
fn python_built_qdb_inflates_to_the_table_text() {
    let container = decode_container(SYNTHETIC_QDB).unwrap();
    assert_eq!(container.guid.to_string(), SYNTHETIC_GUID);
    assert_eq!(container.text, to_lf(TABLE_TEXT));
    assert_eq!(sha256_hex(&sha256(SYNTHETIC_QDB)), SYNTHETIC_QDB_SHA256_HEX);
}

#[test]
fn loaded_table_equals_reference_rows_row_for_row() {
    let expected = expected_rows();
    assert_eq!(expected.len(), SYNTHETIC_ROWS);
    let container = decode_container(SYNTHETIC_QDB).unwrap();
    let (actual, summary) = rows(&container.text).unwrap();
    assert_eq!(actual.len(), expected.len());
    for ((_, actual_row), expected_row) in actual.iter().zip(&expected) {
        assert_row_matches(actual_row, expected_row);
    }
    assert_eq!(summary.rows, SYNTHETIC_ROWS_PER_SECTION);
    assert_eq!(summary.stripped, SYNTHETIC_STRIPPED);
    assert_eq!(summary.malformed, SYNTHETIC_MALFORMED);
    assert_eq!(summary.version.as_deref(), Some("00.10.00"));
    assert_eq!(summary.guid.unwrap().to_string(), SYNTHETIC_GUID);
    assert_eq!(summary.sections, [true, true, true]);
}

#[test]
fn crlf_table_gives_the_same_rows() {
    let lf = to_lf(TABLE_TEXT);
    let crlf = to_crlf(&lf);
    let (from_lf, lf_summary) = rows(&lf).unwrap();
    let (from_crlf, crlf_summary) = rows(&crlf).unwrap();
    let lf_rows: Vec<QdbRow<'_>> = from_lf.into_iter().map(|(_, row)| row).collect();
    let crlf_rows: Vec<QdbRow<'_>> = from_crlf.into_iter().map(|(_, row)| row).collect();
    assert_eq!(lf_rows, crlf_rows);
    assert_eq!(lf_summary, crlf_summary);
}

#[test]
fn index_finds_every_reference_row_in_its_section() {
    let index = QdbIndex::build(SYNTHETIC_QDB, &synthetic_sha()).unwrap();
    let expected = expected_rows();
    assert_eq!(index.len(), expected.len());
    for expected_row in &expected {
        let row = index
            .lookup(expected_row.section, expected_row.hash)
            .unwrap();
        assert_row_matches(&row, expected_row);
    }
    for (section, count) in Section::ALL.into_iter().zip(SYNTHETIC_ROWS_PER_SECTION) {
        assert_eq!(index.entries(section).len(), count, "{section:?}");
    }
    let stats = index.stats().unwrap();
    assert_eq!(stats.table.stripped, SYNTHETIC_STRIPPED);
    assert_eq!(stats.table.malformed, SYNTHETIC_MALFORMED);
    assert_eq!(stats.duplicate_hashes, 0);
    assert_eq!(index.guid().to_string(), SYNTHETIC_GUID);
}

#[test]
fn same_hash_in_three_sections_gives_three_rows() {
    let index = QdbIndex::build(SYNTHETIC_QDB, &synthetic_sha()).unwrap();
    assert_eq!(
        index.lookup(Section::Content, 1000).unwrap().text,
        b"Alpha start: count %d"
    );
    let mtrace = index.lookup(Section::Mtrace, 1000).unwrap();
    assert_eq!(mtrace.text, b"same hash as a Content row: %x");
    assert_eq!(mtrace.tag, b"=RF=");
    assert_eq!(mtrace.client, b"RF");
    assert_eq!(mtrace.line_number(), Some(77));
    assert_eq!(mtrace.file_hash(), Some(0x00ff_00ff));
    assert_eq!(
        index.lookup(Section::QtraceStr, 1000).unwrap().text,
        b"string with the same hash"
    );
}

#[test]
fn malformed_lines_and_lines_outside_sections_are_not_rows() {
    let index = QdbIndex::build(SYNTHETIC_QDB, &synthetic_sha()).unwrap();
    // Content: a hash with a letter, five fields, a hash above u32.
    assert!(index.lookup(Section::Content, 6000).is_none());
    // Mtrace: a row with only six fields.
    assert!(index.lookup(Section::Mtrace, 3200).is_none());
    // String table: a hash with no colon.
    assert!(index.lookup(Section::QtraceStr, 5003).is_none());
    // A hash that exists only in another section.
    assert!(index.lookup(Section::Content, 5000).is_none());
    assert!(index.lookup(Section::QtraceStr, 3100).is_none());
}

#[test]
fn build_checks_sha256_before_use() {
    assert!(matches!(
        QdbIndex::build(SYNTHETIC_QDB, &[0u8; 32]),
        Err(QdbError::ShaMismatch { .. })
    ));
}

#[test]
fn rust_built_qdb_gives_the_same_index_as_python_built_qdb() {
    let guid = QdbGuid::parse(SYNTHETIC_GUID).unwrap();
    let rebuilt = qdb_bytes(guid, &to_lf(TABLE_TEXT));
    let ours = QdbIndex::build(&rebuilt, &sha256(&rebuilt)).unwrap();
    let theirs = QdbIndex::build(SYNTHETIC_QDB, &synthetic_sha()).unwrap();
    for section in Section::ALL {
        assert_eq!(ours.entries(section), theirs.entries(section));
    }
    assert_eq!(ours.text(), theirs.text());
}

#[test]
fn unsupported_tables_are_rejected_before_use() {
    let guid = QdbGuid::parse(SYNTHETIC_GUID).unwrap();
    let other_version = to_lf(TABLE_TEXT)
        .split(|byte| *byte == b'\n')
        .map(|line| {
            if line.starts_with(b"<Version>") {
                b"<Version> 00.11.00 <\\Version>".to_vec()
            } else {
                line.to_vec()
            }
        })
        .collect::<Vec<_>>()
        .join(&b'\n');
    let header_guid_differs = QdbGuid([0x31; 16]);
    let without_mtrace = format!(
        "<GUID> {guid} <\\GUID>\n<Version> 00.10.00 <\\Version>\n<Content>\n1:1:0:1:a.c:x\n<\\Content>\n"
    );
    let cases: [(QdbGuid, Vec<u8>); 3] = [
        (guid, other_version),
        (header_guid_differs, to_lf(TABLE_TEXT)),
        (guid, without_mtrace.into_bytes()),
    ];
    for (header_guid, text) in cases {
        let qdb = qdb_bytes(header_guid, &text);
        assert!(
            matches!(
                QdbIndex::build(&qdb, &sha256(&qdb)),
                Err(QdbError::UnsupportedQdb(_))
            ),
            "header {header_guid}"
        );
    }
}

#[test]
fn oem_style_table_without_a_string_table_is_accepted() {
    let guid = QdbGuid::parse("45a17203-b31e-55e2-bd71-c37dfaea651f").unwrap();
    let text = table_text(
        guid,
        "14336:1:0:1:oem.c:oem counter is %d\n",
        "1:5|0a0b0c0d:0:QSH:I q.c::QSH: init\n",
        None,
    );
    let qdb = qdb_bytes(guid, &text);
    let index = QdbIndex::build(&qdb, &sha256(&qdb)).unwrap();
    assert_eq!(
        index.lookup(Section::Content, 14336).unwrap().text,
        b"oem counter is %d"
    );
    let mtrace = index.lookup(Section::Mtrace, 1).unwrap();
    assert_eq!(mtrace.tag, b"");
    assert_eq!(mtrace.text, b"QSH: init");
    assert!(index.entries(Section::QtraceStr).is_empty());
    assert!(!index.stats().unwrap().table.sections[2]);
}

#[test]
fn cut_or_damaged_qdb_is_an_error() {
    let cut = &SYNTHETIC_QDB[..SYNTHETIC_QDB.len() / 2];
    assert!(decode_container(cut).is_err());
    let mut damaged = SYNTHETIC_QDB.to_vec();
    for byte in damaged.iter_mut().skip(70).take(16) {
        *byte = 0xFF;
    }
    assert!(decode_container(&damaged).is_err());
}
