//! An index built once is stored as `<sha256 hex>.idx` (one sorted
//! `(hash u32, offset u32)` array per section, the text and a CRC32C) and
//! read back on the next start without the `.qdb` file. A damaged or foreign
//! index file is an error, never a panic.

use std::time::{Duration, Instant};

use nj_f3::qdb::{
    INDEX_ENTRY_LEN, INDEX_HEADER_LEN, INDEX_MAGIC, QdbError, QdbGuid, QdbIndex, Section, sha256,
    sha256_hex,
};

use crate::support::{
    SYNTHETIC_QDB, SYNTHETIC_QDB_SHA256_HEX, TempDir, qdb_bytes, reseal, sha_from_hex, table_text,
};

fn synthetic_sha() -> [u8; 32] {
    sha_from_hex(SYNTHETIC_QDB_SHA256_HEX)
}

fn synthetic_index() -> QdbIndex {
    QdbIndex::build(SYNTHETIC_QDB, &synthetic_sha()).unwrap()
}

fn u32_at(bytes: &[u8], offset: usize) -> usize {
    u32::from_le_bytes(
        bytes[offset..offset.checked_add(4).unwrap()]
            .try_into()
            .unwrap(),
    ) as usize
}

/// A synthetic table about as large as the device table: Content rows,
/// Mtrace rows (one third stripped) and string rows.
fn large_text(guid: QdbGuid, rows: u32) -> Vec<u8> {
    let mut content = String::new();
    let mut mtrace = String::new();
    let mut strings = String::new();
    for hash in (0..rows).rev() {
        match hash % 4 {
            0 => content.push_str(&format!(
                "{hash}:8:0:{hash}:file_{hash}.c:message {hash} value %d\n"
            )),
            1 => mtrace.push_str(&format!("{hash}:|0a0b0c0d:::::\n")),
            2 => mtrace.push_str(&format!(
                "{hash}:{hash}|0a0b0c0d:2:CM:I cm_{hash}.c:=CM=:mtrace {hash} %d\n"
            )),
            _ => strings.push_str(&format!("{hash}:string {hash}\n")),
        }
    }
    table_text(guid, &content, &mtrace, Some(&strings))
}

#[test]
fn stored_index_loads_with_the_same_entries_and_rows() {
    let dir = TempDir::new("store-load");
    let built = synthetic_index();
    let path = built.store(dir.path()).unwrap();
    assert_eq!(
        path.file_name().unwrap().to_str().unwrap(),
        format!("{SYNTHETIC_QDB_SHA256_HEX}.idx")
    );
    assert!(
        !dir.path()
            .join(format!("{SYNTHETIC_QDB_SHA256_HEX}.idx.tmp"))
            .exists()
    );

    let loaded = QdbIndex::load(dir.path(), &synthetic_sha()).unwrap();
    assert_eq!(loaded.text(), built.text());
    assert_eq!(loaded.guid(), built.guid());
    assert_eq!(sha256_hex(loaded.sha256()), SYNTHETIC_QDB_SHA256_HEX);
    for section in Section::ALL {
        assert_eq!(loaded.entries(section), built.entries(section));
        for entry in built.entries(section) {
            assert_eq!(
                loaded.lookup(section, entry.hash),
                built.lookup(section, entry.hash)
            );
        }
    }
}

#[test]
fn index_file_layout_is_header_then_sorted_arrays_then_text() {
    let index = synthetic_index();
    let bytes = index.to_index_bytes().unwrap();
    assert_eq!(&bytes[..8], &INDEX_MAGIC);
    assert_eq!(&bytes[8..40], index.sha256());
    assert_eq!(&bytes[40..56], &index.guid().0);
    let counts = [u32_at(&bytes, 56), u32_at(&bytes, 60), u32_at(&bytes, 64)];
    let text_len = u32_at(&bytes, 68);
    let crc = u32::from_le_bytes(bytes[72..76].try_into().unwrap());
    assert_eq!(crc, crc32c::crc32c(&bytes[INDEX_HEADER_LEN..]));
    assert_eq!(&bytes[76..80], &[0u8; 4]);
    let total: usize = counts.iter().sum();
    let text_start = INDEX_HEADER_LEN
        .checked_add(total.checked_mul(INDEX_ENTRY_LEN).unwrap())
        .unwrap();
    assert_eq!(bytes.len(), text_start.checked_add(text_len).unwrap());
    let text = &bytes[text_start..];
    let (rows, _) = bytes[INDEX_HEADER_LEN..text_start].as_chunks::<INDEX_ENTRY_LEN>();
    let mut entries = rows.iter();
    for (section, count) in Section::ALL.into_iter().zip(counts) {
        assert_eq!(count, index.entries(section).len());
        let mut previous: Option<u32> = None;
        for raw in entries.by_ref().take(count) {
            let hash = u32::from_le_bytes(raw[..4].try_into().unwrap());
            let offset = u32::from_le_bytes(raw[4..].try_into().unwrap()) as usize;
            assert!(
                previous.is_none_or(|before| before < hash),
                "{section:?} not sorted at {hash}"
            );
            previous = Some(hash);
            // The row starts with its hash field. Compare the value, not the text: a row may
            // write the hash with leading zeros (`0042` in the synthetic table).
            let row = &text[offset..];
            let field_end = row.iter().position(|&b| b == b':').unwrap_or(row.len());
            let field = std::str::from_utf8(&row[..field_end]).unwrap();
            assert_eq!(
                field.parse::<u32>().ok(),
                Some(hash),
                "{section:?} row {field:?}"
            );
        }
    }
}

#[test]
fn load_rejects_an_index_for_another_qdb() {
    let dir = TempDir::new("other-sha");
    let stored = synthetic_index().store(dir.path()).unwrap();
    let other = [0x55u8; 32];
    // Same bytes under the name of another SHA-256.
    std::fs::copy(&stored, QdbIndex::path_in(dir.path(), &other)).unwrap();
    assert!(matches!(
        QdbIndex::load(dir.path(), &other),
        Err(QdbError::ShaMismatch { .. })
    ));
}

#[test]
fn missing_index_is_not_found() {
    let dir = TempDir::new("missing");
    match QdbIndex::load(dir.path(), &[1u8; 32]) {
        Err(QdbError::Io { source, .. }) => {
            assert_eq!(source.kind(), std::io::ErrorKind::NotFound);
        }
        other => panic!("expected not found, got {other:?}"),
    }
}

#[test]
fn damaged_index_files_are_errors() {
    let sha = synthetic_sha();
    let good = synthetic_index().to_index_bytes().unwrap();
    assert!(u32_at(&good, 56) >= 2, "test needs two Content entries");
    const FIRST: usize = INDEX_HEADER_LEN;
    const SECOND: usize = INDEX_HEADER_LEN + INDEX_ENTRY_LEN;
    const THIRD: usize = INDEX_HEADER_LEN + 2 * INDEX_ENTRY_LEN;
    let corrupt = |bytes: &[u8]| {
        matches!(
            QdbIndex::from_index_bytes(bytes, &sha),
            Err(QdbError::CorruptIndex(_))
        )
    };

    // Wrong magic.
    let mut bad = good.clone();
    bad[0] = b'X';
    assert!(corrupt(&bad));

    // Cut short, one byte too long.
    assert!(corrupt(&good[..good.len().checked_sub(1).unwrap()]));
    let mut bad = good.clone();
    bad.push(b'\n');
    assert!(corrupt(&bad));

    // Shorter than the header.
    assert!(matches!(
        QdbIndex::from_index_bytes(&good[..INDEX_HEADER_LEN - 1], &sha),
        Err(QdbError::Truncated { .. })
    ));
    assert!(matches!(
        QdbIndex::from_index_bytes(&[], &sha),
        Err(QdbError::Truncated { .. })
    ));

    // Counts or text length far above the caps.
    for range in [56..60, 60..64, 64..68, 68..72] {
        let mut bad = good.clone();
        bad[range].copy_from_slice(&u32::MAX.to_le_bytes());
        assert!(corrupt(&bad));
    }

    // Entries out of order: swap the first two Content entries.
    let mut bad = good.clone();
    let first = bad[FIRST..SECOND].to_vec();
    let second = bad[SECOND..THIRD].to_vec();
    bad[FIRST..SECOND].copy_from_slice(&second);
    bad[SECOND..THIRD].copy_from_slice(&first);
    reseal(&mut bad);
    assert!(matches!(
        QdbIndex::from_index_bytes(&bad, &sha),
        Err(QdbError::CorruptIndex("entries are not sorted by hash"))
    ));

    // Offset outside the text.
    let mut bad = good.clone();
    bad[FIRST + 4..FIRST + 8].copy_from_slice(&u32::MAX.to_le_bytes());
    reseal(&mut bad);
    assert!(matches!(
        QdbIndex::from_index_bytes(&bad, &sha),
        Err(QdbError::CorruptIndex("entry offset is outside the text"))
    ));

    // A Content count one higher and a Mtrace count one lower: same file
    // length, but the arrays no longer line up with their sections.
    let mut bad = good.clone();
    let content = u32::try_from(u32_at(&good, 56))
        .unwrap()
        .checked_add(1)
        .unwrap();
    let mtrace = u32::try_from(u32_at(&good, 60))
        .unwrap()
        .checked_sub(1)
        .unwrap();
    bad[56..60].copy_from_slice(&content.to_le_bytes());
    bad[60..64].copy_from_slice(&mtrace.to_le_bytes());
    reseal(&mut bad);
    if let Ok(shifted) = QdbIndex::from_index_bytes(&bad, &sha) {
        // If the order still holds, lookups must never return a row of the
        // wrong section: each row is parsed again with its section's rule.
        for entry in shifted.entries(Section::Content) {
            if let Some(row) = shifted.lookup(Section::Content, entry.hash) {
                assert_eq!(row.section, Section::Content);
                assert_eq!(row.hash, entry.hash);
            }
        }
    }
}

#[test]
fn offset_into_the_wrong_row_never_returns_another_message() {
    let sha = synthetic_sha();
    let good = synthetic_index();
    let mut bytes = good.to_index_bytes().unwrap();
    // Point the first Content entry at the second Content entry's row.
    let second_offset: [u8; 4] = bytes[INDEX_HEADER_LEN + 12..INDEX_HEADER_LEN + 16]
        .try_into()
        .unwrap();
    bytes[INDEX_HEADER_LEN + 4..INDEX_HEADER_LEN + 8].copy_from_slice(&second_offset);
    reseal(&mut bytes);
    let damaged = QdbIndex::from_index_bytes(&bytes, &sha).unwrap();
    let first_hash = good.entries(Section::Content)[0].hash;
    assert!(damaged.lookup(Section::Content, first_hash).is_none());
}

#[test]
fn flipped_byte_is_caught_by_the_checksum() {
    let sha = synthetic_sha();
    let good = synthetic_index().to_index_bytes().unwrap();
    let text_byte = good.len().checked_sub(40).unwrap();
    let last_byte = good.len().checked_sub(1).unwrap();
    for position in [INDEX_HEADER_LEN, INDEX_HEADER_LEN + 5, text_byte, last_byte] {
        let mut bad = good.clone();
        bad[position] ^= 0x01;
        assert!(
            matches!(
                QdbIndex::from_index_bytes(&bad, &sha),
                Err(QdbError::CorruptIndex("checksum does not match"))
            ),
            "flip at {position}"
        );
    }
}

#[test]
fn index_of_another_format_version_is_rejected() {
    let mut bytes = synthetic_index().to_index_bytes().unwrap();
    bytes[7] = b'2';
    assert!(matches!(
        QdbIndex::from_index_bytes(&bytes, &synthetic_sha()),
        Err(QdbError::UnsupportedIndexVersion)
    ));
}

#[test]
fn table_without_rows_gives_an_empty_index_that_round_trips() {
    let dir = TempDir::new("empty");
    let guid = QdbGuid([0x22; 16]);
    let qdb = qdb_bytes(guid, &table_text(guid, "", "", None));
    let sha = sha256(&qdb);
    let built = QdbIndex::build(&qdb, &sha).unwrap();
    assert!(built.is_empty());
    built.store(dir.path()).unwrap();
    let loaded = QdbIndex::load(dir.path(), &sha).unwrap();
    assert!(loaded.is_empty());
    for section in Section::ALL {
        assert!(loaded.lookup(section, 0).is_none());
        assert!(loaded.lookup(section, u32::MAX).is_none());
    }
}

#[test]
fn empty_qdb_text_is_unsupported() {
    // No version line and no sections.
    let guid = QdbGuid([0x23; 16]);
    let qdb = qdb_bytes(guid, b"");
    assert!(matches!(
        QdbIndex::build(&qdb, &sha256(&qdb)),
        Err(QdbError::UnsupportedQdb(_))
    ));
}

#[test]
fn duplicate_hashes_keep_the_last_row_with_text_and_are_counted() {
    let guid = QdbGuid([0x24; 16]);
    let mtrace = "7:1|0a:2:CM:first.c:=CM=:first\n8:2|0b:2:CM:other.c:=CM=:other\n7:3|0c:2:CM:second.c:=CM=:second\n7:|0d:::::\n";
    let qdb = qdb_bytes(guid, &table_text(guid, "", mtrace, None));
    let sha = sha256(&qdb);
    let built = QdbIndex::build(&qdb, &sha).unwrap();
    assert_eq!(built.entries(Section::Mtrace).len(), 2);
    let stats = built.stats().unwrap();
    assert_eq!(stats.table.rows, [0, 4, 0]);
    assert_eq!(stats.duplicate_hashes, 2);
    assert_eq!(stats.table.stripped, 1);
    // The last row for hash 7 is stripped, so the last row with text wins.
    assert_eq!(built.lookup(Section::Mtrace, 7).unwrap().text, b"second");
    let loaded = QdbIndex::from_index_bytes(&built.to_index_bytes().unwrap(), &sha).unwrap();
    assert_eq!(loaded.lookup(Section::Mtrace, 7).unwrap().text, b"second");
    assert_eq!(loaded.lookup(Section::Mtrace, 8).unwrap().text, b"other");
}

#[test]
fn real_row_then_stripped_row_with_the_same_hash_keeps_the_real_row() {
    let guid = QdbGuid([0x25; 16]);
    for content in [
        "9:8:0:12:nas.c:real message %d\n9:8:0:13::\n",
        "9:8:0:13::\n9:8:0:12:nas.c:real message %d\n",
    ] {
        let qdb = qdb_bytes(guid, &table_text(guid, content, "", None));
        let built = QdbIndex::build(&qdb, &sha256(&qdb)).unwrap();
        let row = built.lookup(Section::Content, 9).unwrap();
        assert!(!row.stripped(), "{content:?}");
        assert_eq!(row.text, b"real message %d");
    }
}

#[test]
fn empty_and_directory_index_paths_are_errors() {
    let sha = synthetic_sha();
    let dir = TempDir::new("empty-file");
    std::fs::write(QdbIndex::path_in(dir.path(), &sha), b"").unwrap();
    assert!(matches!(
        QdbIndex::load(dir.path(), &sha),
        Err(QdbError::Truncated { .. })
    ));
    let other = TempDir::new("directory");
    std::fs::create_dir(QdbIndex::path_in(other.path(), &sha)).unwrap();
    assert!(QdbIndex::load(other.path(), &sha).is_err());
}

#[test]
fn store_replaces_an_old_index_and_a_stale_temporary_file() {
    let dir = TempDir::new("replace");
    let sha = synthetic_sha();
    std::fs::write(QdbIndex::path_in(dir.path(), &sha), b"old index").unwrap();
    let temporary = dir
        .path()
        .join(format!("{SYNTHETIC_QDB_SHA256_HEX}.idx.tmp"));
    std::fs::write(&temporary, b"left by a crash").unwrap();
    synthetic_index().store(dir.path()).unwrap();
    assert!(!temporary.exists());
    assert!(QdbIndex::load(dir.path(), &sha).is_ok());
}

#[test]
fn store_creates_a_missing_cache_directory() {
    let base = TempDir::new("create-dir");
    let nested = base.path().join("state").join("qdb");
    let path = synthetic_index().store(&nested).unwrap();
    assert!(path.starts_with(&nested));
    assert!(QdbIndex::load(&nested, &synthetic_sha()).is_ok());
}

#[test]
fn store_into_a_path_that_is_a_file_fails_and_leaves_no_temporary_file() {
    let base = TempDir::new("dir-is-file");
    let not_a_dir = base.path().join("qdb");
    std::fs::write(&not_a_dir, b"a file, not a directory").unwrap();
    assert!(synthetic_index().store(&not_a_dir).is_err());
    assert_eq!(std::fs::read_dir(base.path()).unwrap().count(), 1);
}

#[cfg(unix)]
#[test]
fn store_into_a_read_only_directory_fails_and_leaves_no_temporary_file() {
    use std::os::unix::fs::PermissionsExt;
    let base = TempDir::new("read-only");
    let dir = base.path().join("qdb");
    std::fs::create_dir(&dir).unwrap();
    std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o555)).unwrap();
    // Root ignores directory permissions, so check that the directory is
    // really read-only for this user first.
    let writable = std::fs::write(dir.join("probe"), b"").is_ok();
    let result = synthetic_index().store(&dir);
    let entries = std::fs::read_dir(&dir).unwrap().count();
    std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o755)).unwrap();
    if writable {
        assert!(result.is_ok(), "directory is writable for this user");
    } else {
        assert!(result.is_err());
        assert_eq!(entries, 0, "no temporary or index file left");
    }
}

#[test]
fn device_sized_index_round_trips_through_the_cache() {
    // About as many rows as the device table, in all three sections.
    const ROWS: u32 = 502_957;
    let dir = TempDir::new("large");
    let guid = QdbGuid([0x11; 16]);
    let sha = [0x42u8; 32];
    let text = large_text(guid, ROWS);

    let started = Instant::now();
    let built = QdbIndex::from_text(guid, sha, text).unwrap();
    let build_time = started.elapsed();
    built.store(dir.path()).unwrap();

    let started = Instant::now();
    let loaded = QdbIndex::load(dir.path(), &sha).unwrap();
    let load_time = started.elapsed();

    assert_eq!(loaded.len(), ROWS as usize);
    for section in Section::ALL {
        assert_eq!(loaded.entries(section), built.entries(section));
    }
    assert_eq!(
        loaded.lookup(Section::Content, 0).unwrap().text,
        b"message 0 value %d"
    );
    assert!(loaded.lookup(Section::Mtrace, 1).unwrap().stripped());
    assert_eq!(
        loaded.lookup(Section::Mtrace, 2).unwrap().text,
        b"mtrace 2 %d"
    );
    assert_eq!(
        loaded.lookup(Section::QtraceStr, 3).unwrap().text,
        b"string 3"
    );
    assert!(loaded.lookup(Section::Content, 1).is_none());
    assert!(loaded.lookup(Section::QtraceStr, ROWS).is_none());

    // The device targets are 2 s for the first build and 50 ms for a load.
    // An unoptimised test build is much slower, so the limits are checked
    // only in an optimised build (`cargo test --release`).
    eprintln!("synthetic index: build {build_time:?}, load {load_time:?}");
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
