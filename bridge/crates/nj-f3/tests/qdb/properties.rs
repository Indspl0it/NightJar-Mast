//! Property tests: any input gives an error or a value, never a panic, and
//! any table round-trips through the index file.

use nj_f3::qdb::{
    INDEX_HEADER_LEN, INDEX_MAGIC, QDB_HEADER_LEN, QDB_MAGIC, QdbGuid, QdbIndex, Section,
    decode_container, parse_guid_list, parse_row, rows, sha256,
};
use proptest::collection::{btree_map, vec};
use proptest::prelude::*;

use crate::support::{qdb_bytes, table_text};

const CASES: u32 = 2_000;

/// One field without colons or line feeds.
fn field() -> impl Strategy<Value = String> {
    "[a-zA-Z0-9 _.|%=-]{0,12}"
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(CASES))]

    #[test]
    fn any_bytes_after_the_magic_never_panic(tail in vec(any::<u8>(), 0..512)) {
        let mut input = QDB_MAGIC.to_vec();
        input.extend_from_slice(&tail);
        let _ = decode_container(&input);
    }

    #[test]
    fn any_stream_after_a_full_header_never_panics(stream in vec(any::<u8>(), 0..512)) {
        let mut input = QDB_MAGIC.to_vec();
        input.resize(QDB_HEADER_LEN, 0);
        input.extend_from_slice(&[0x78, 0xDA]);
        input.extend_from_slice(&stream);
        let _ = decode_container(&input);
    }

    #[test]
    fn any_index_bytes_never_panic(tail in vec(any::<u8>(), 0..512), sha in any::<[u8; 32]>()) {
        let mut input = INDEX_MAGIC.to_vec();
        input.extend_from_slice(&sha);
        input.extend_from_slice(&tail);
        if let Ok(index) = QdbIndex::from_index_bytes(&input, &sha) {
            for section in Section::ALL {
                for entry in index.entries(section) {
                    let _ = index.lookup(section, entry.hash);
                }
            }
            prop_assert!(index.to_index_bytes().unwrap().len() >= INDEX_HEADER_LEN);
        }
    }

    #[test]
    fn any_text_never_panics_and_rows_parse_again(text in vec(any::<u8>(), 0..1024)) {
        if let Ok((found, _)) = rows(&text) {
            for (offset, row) in found {
                let line = text[offset..].split(|byte| *byte == b'\n').next().unwrap();
                prop_assert_eq!(parse_row(row.section, line), Some(row));
            }
        }
    }

    #[test]
    fn any_lines_inside_sections_never_panic(
        lines in vec("[0-9:a-z|<>\\\\/ ]{0,24}", 0..40),
    ) {
        let body: String = lines.iter().map(|line| format!("{line}\n")).collect();
        let guid = QdbGuid([3; 16]);
        let text = table_text(guid, &body, &body, Some(&body));
        if let Ok(index) = QdbIndex::from_text(guid, [3; 32], text) {
            for section in Section::ALL {
                for entry in index.entries(section) {
                    prop_assert!(index.lookup(section, entry.hash).is_some());
                }
            }
        }
    }

    #[test]
    fn any_text_never_panics_the_guid_list_parser(text in "\\PC{0,400}") {
        let _ = parse_guid_list(&text);
    }

    #[test]
    fn any_table_round_trips_through_the_index_file(
        content in btree_map(any::<u32>(), (field(), field(), field(), field(), field()), 0..32),
        mtrace in btree_map(any::<u32>(), (field(), field(), field(), field(), field(), field()), 0..32),
        strings in btree_map(any::<u32>(), "[a-zA-Z0-9 :%]{0,20}", 0..32),
        guid in any::<[u8; 16]>(),
    ) {
        let guid = QdbGuid(guid);
        let content_body: String = content
            .iter()
            .map(|(hash, (a, b, c, d, e))| format!("{hash}:{a}:{b}:{c}:{d}:{e}\n"))
            .collect();
        let mtrace_body: String = mtrace
            .iter()
            .map(|(hash, (a, b, c, d, e, f))| format!("{hash}:{a}:{b}:{c}:{d}:{e}:{f}\n"))
            .collect();
        let strings_body: String = strings
            .iter()
            .map(|(hash, text)| format!("{hash}:{text}\n"))
            .collect();
        let qdb = qdb_bytes(guid, &table_text(guid, &content_body, &mtrace_body, Some(&strings_body)));
        let sha = sha256(&qdb);
        let built = QdbIndex::build(&qdb, &sha).unwrap();
        let loaded = QdbIndex::from_index_bytes(&built.to_index_bytes().unwrap(), &sha).unwrap();
        prop_assert_eq!(loaded.entries(Section::Content).len(), content.len());
        prop_assert_eq!(loaded.entries(Section::Mtrace).len(), mtrace.len());
        prop_assert_eq!(loaded.entries(Section::QtraceStr).len(), strings.len());
        for (hash, (ss_mask, ssid, line, file, text)) in &content {
            let row = loaded.lookup(Section::Content, *hash).unwrap();
            prop_assert_eq!(row.ss_mask, ss_mask.as_bytes());
            prop_assert_eq!(row.ssid, ssid.as_bytes());
            prop_assert_eq!(row.line, line.as_bytes());
            prop_assert_eq!(row.file, file.as_bytes());
            prop_assert_eq!(row.text, text.as_bytes());
            prop_assert_eq!(row.stripped(), file.is_empty());
        }
        for (hash, (line, level, client, file, tag, text)) in &mtrace {
            let row = loaded.lookup(Section::Mtrace, *hash).unwrap();
            prop_assert_eq!(row.line, line.as_bytes());
            prop_assert_eq!(row.level, level.as_bytes());
            prop_assert_eq!(row.client, client.as_bytes());
            prop_assert_eq!(row.file, file.as_bytes());
            prop_assert_eq!(row.tag, tag.as_bytes());
            prop_assert_eq!(row.text, text.as_bytes());
        }
        for (hash, text) in &strings {
            let row = loaded.lookup(Section::QtraceStr, *hash).unwrap();
            prop_assert_eq!(row.text, text.as_bytes());
        }
    }
}
