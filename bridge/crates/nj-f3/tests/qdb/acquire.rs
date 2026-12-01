//! Acquisition loads every database the profile expects (main image and OEM
//! protection domain), each from the index cache first, then the modem's
//! upload, then the modem partition paths. The SHA-256 and GUID of every
//! `.qdb` file are checked before use.

use std::path::PathBuf;

use nj_f3::qdb::{
    AcquirePlan, AttemptOutcome, ExpectedQdb, MAX_QDB_FILE_BYTES, MAX_UPLOAD_FILES, QdbError,
    QdbGuid, QdbIndex, QdbSource, Qsr4Upload, Section, UploadedQdb, acquire,
    expected_from_configure, sha256,
};
use nj_proto::v1::{Configure, QdbDigest};

use crate::support::{
    SYNTHETIC_GUID, SYNTHETIC_QDB, SYNTHETIC_QDB_SHA256_HEX, TempDir, qdb_bytes, sha_from_hex,
    table_text,
};

/// A modem upload that returns fixed files and counts its calls.
struct FakeUpload {
    files: Result<Vec<UploadedQdb>, ()>,
    calls: u32,
}

impl FakeUpload {
    fn with(files: Vec<UploadedQdb>) -> Self {
        Self {
            files: Ok(files),
            calls: 0,
        }
    }

    fn failing() -> Self {
        Self {
            files: Err(()),
            calls: 0,
        }
    }
}

impl Qsr4Upload for FakeUpload {
    fn collect(&mut self) -> Result<Vec<UploadedQdb>, QdbError> {
        self.calls = self.calls.saturating_add(1);
        match &self.files {
            Ok(files) => Ok(files.clone()),
            Err(()) => Err(QdbError::Truncated {
                what: "fake upload",
            }),
        }
    }
}

fn main_guid() -> QdbGuid {
    QdbGuid::parse(SYNTHETIC_GUID).unwrap()
}

fn oem_guid() -> QdbGuid {
    QdbGuid::parse("45a17203-b31e-55e2-bd71-c37dfaea651f").unwrap()
}

/// The OEM database: the same hash 1000 as the main one, other text.
fn oem_qdb() -> Vec<u8> {
    let guid = oem_guid();
    qdb_bytes(
        guid,
        &table_text(guid, "1000:1:0:2:oem.c:oem PD counter is %d\n", "", None),
    )
}

fn main_upload() -> UploadedQdb {
    UploadedQdb {
        guid: Some(main_guid()),
        bytes: SYNTHETIC_QDB.to_vec(),
    }
}

fn oem_upload() -> UploadedQdb {
    UploadedQdb {
        guid: Some(oem_guid()),
        bytes: oem_qdb(),
    }
}

/// A valid database of an image the profile does not name.
fn foreign_upload() -> UploadedQdb {
    let guid = QdbGuid([0x45; 16]);
    UploadedQdb {
        guid: Some(guid),
        bytes: qdb_bytes(
            guid,
            &table_text(guid, "1:2:3:4:other.c:other image\n", "", None),
        ),
    }
}

fn expected_main() -> ExpectedQdb {
    ExpectedQdb {
        guid: Some(main_guid()),
        sha256: sha_from_hex(SYNTHETIC_QDB_SHA256_HEX),
    }
}

fn expected_oem() -> ExpectedQdb {
    ExpectedQdb {
        guid: Some(oem_guid()),
        sha256: sha256(&oem_qdb()),
    }
}

fn outcomes(attempts: &[nj_f3::qdb::Attempt]) -> Vec<(QdbSource, AttemptOutcome)> {
    attempts
        .iter()
        .map(|attempt| (attempt.source, attempt.outcome.clone()))
        .collect()
}

#[test]
fn every_expected_database_is_loaded_from_the_upload_and_cached() {
    let cache = TempDir::new("acquire-both");
    let expected = [expected_main(), expected_oem()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let mut upload = FakeUpload::with(vec![foreign_upload(), oem_upload(), main_upload()]);

    let acquired = acquire(&plan, &mut upload).unwrap();
    assert_eq!(upload.calls, 1);
    assert_eq!(acquired.set.len(), 2);
    assert!(acquired.missing.is_empty());
    assert_eq!(acquired.unverified, vec![QdbGuid([0x45; 16])]);
    assert_eq!(
        acquired.sources,
        vec![
            (main_guid(), QdbSource::ModemUpload),
            (oem_guid(), QdbSource::ModemUpload)
        ]
    );
    assert_eq!(
        outcomes(&acquired.attempts),
        vec![
            (QdbSource::Cache, AttemptOutcome::Missing),
            (QdbSource::Cache, AttemptOutcome::Missing),
            (QdbSource::ModemUpload, AttemptOutcome::ShaMismatch),
            (QdbSource::ModemUpload, AttemptOutcome::Used),
            (QdbSource::ModemUpload, AttemptOutcome::Used),
        ]
    );
    assert!(acquired.cache_write_errors.is_empty());
    for entry in &expected {
        assert!(QdbIndex::path_in(cache.path(), &entry.sha256).exists());
    }

    // The 0x99 selector picks the database: the same hash, two texts.
    let main_selector = main_guid().selector();
    let oem_selector = oem_guid().selector();
    assert_eq!(
        acquired
            .set
            .lookup_by_selector(main_selector, Section::Content, 1000)
            .unwrap()
            .text,
        b"Alpha start: count %d"
    );
    assert_eq!(
        acquired
            .set
            .lookup_by_selector(oem_selector, Section::Content, 1000)
            .unwrap()
            .text,
        b"oem PD counter is %d"
    );
}

#[test]
fn cached_indexes_are_used_first_and_the_modem_is_not_asked() {
    let cache = TempDir::new("acquire-cache-first");
    QdbIndex::build(SYNTHETIC_QDB, &expected_main().sha256)
        .unwrap()
        .store(cache.path())
        .unwrap();
    QdbIndex::build(&oem_qdb(), &expected_oem().sha256)
        .unwrap()
        .store(cache.path())
        .unwrap();
    let expected = [expected_main(), expected_oem()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let mut upload = FakeUpload::with(vec![main_upload(), oem_upload()]);

    let acquired = acquire(&plan, &mut upload).unwrap();
    assert_eq!(upload.calls, 0);
    assert_eq!(
        acquired.sources,
        vec![
            (main_guid(), QdbSource::Cache),
            (oem_guid(), QdbSource::Cache)
        ]
    );
    assert_eq!(
        outcomes(&acquired.attempts),
        vec![
            (QdbSource::Cache, AttemptOutcome::Used),
            (QdbSource::Cache, AttemptOutcome::Used)
        ]
    );
}

#[test]
fn second_start_uses_the_cache_that_the_first_start_wrote() {
    let cache = TempDir::new("acquire-second-start");
    let expected = [expected_main(), expected_oem()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let first = acquire(
        &plan,
        &mut FakeUpload::with(vec![main_upload(), oem_upload()]),
    )
    .unwrap();
    assert!(first.missing.is_empty());

    let mut upload = FakeUpload::with(vec![main_upload(), oem_upload()]);
    let second = acquire(&plan, &mut upload).unwrap();
    assert_eq!(upload.calls, 0);
    for guid in [main_guid(), oem_guid()] {
        assert_eq!(
            second.set.get(&guid).unwrap().entries(Section::Content),
            first.set.get(&guid).unwrap().entries(Section::Content)
        );
    }
}

#[test]
fn partial_cache_asks_the_modem_only_for_the_rest() {
    let cache = TempDir::new("acquire-partial-cache");
    QdbIndex::build(SYNTHETIC_QDB, &expected_main().sha256)
        .unwrap()
        .store(cache.path())
        .unwrap();
    let expected = [expected_main(), expected_oem()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let mut upload = FakeUpload::with(vec![main_upload(), oem_upload()]);
    let acquired = acquire(&plan, &mut upload).unwrap();
    assert_eq!(upload.calls, 1);
    assert_eq!(
        acquired.sources,
        vec![
            (main_guid(), QdbSource::Cache),
            (oem_guid(), QdbSource::ModemUpload)
        ]
    );
    // The main file in the upload is no longer missing, so it matches nothing.
    assert_eq!(acquired.attempts[2].outcome, AttemptOutcome::ShaMismatch);
    assert_eq!(acquired.attempts[3].outcome, AttemptOutcome::Used);
    assert_eq!(acquired.attempts[3].guid, Some(oem_guid()));
}

#[test]
fn partitions_are_tried_in_profile_order_for_what_is_still_missing() {
    let cache = TempDir::new("acquire-parts-cache");
    let partitions_dir = TempDir::new("acquire-parts");
    let absent = partitions_dir.path().join("absent.qdb");
    let foreign = partitions_dir.path().join("foreign.qdb");
    let oem = partitions_dir.path().join("modem_oem.qdb");
    let main_copy = partitions_dir.path().join("pakala.qdb");
    std::fs::write(&foreign, foreign_upload().bytes).unwrap();
    std::fs::write(&oem, oem_qdb()).unwrap();
    std::fs::write(&main_copy, SYNTHETIC_QDB).unwrap();
    let paths = vec![absent, foreign, oem.clone(), main_copy];
    let expected = [expected_main(), expected_oem()];
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    // The modem uploads only the main database.
    let mut upload = FakeUpload::with(vec![main_upload()]);

    let acquired = acquire(&plan, &mut upload).unwrap();
    assert_eq!(
        acquired.sources,
        vec![
            (main_guid(), QdbSource::ModemUpload),
            (oem_guid(), QdbSource::Partition)
        ]
    );
    // The last path is not read: nothing is missing any more.
    assert_eq!(
        outcomes(&acquired.attempts),
        vec![
            (QdbSource::Cache, AttemptOutcome::Missing),
            (QdbSource::Cache, AttemptOutcome::Missing),
            (QdbSource::ModemUpload, AttemptOutcome::Used),
            (QdbSource::Partition, AttemptOutcome::Missing),
            (QdbSource::Partition, AttemptOutcome::ShaMismatch),
            (QdbSource::Partition, AttemptOutcome::Used),
        ]
    );
    assert_eq!(
        acquired.attempts.last().unwrap().detail,
        oem.display().to_string()
    );
}

#[test]
fn a_missing_database_is_reported_and_the_others_are_used() {
    let cache = TempDir::new("acquire-missing-oem");
    let expected = [expected_main(), expected_oem()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(&plan, &mut FakeUpload::with(vec![main_upload()])).unwrap();
    assert_eq!(acquired.missing, vec![expected_oem()]);
    assert_eq!(acquired.set.len(), 1);
    // Frames that select the missing database get no row, never the main text.
    assert!(acquired.set.by_selector(oem_guid().selector()).is_none());
    assert!(
        acquired
            .set
            .lookup_by_selector(oem_guid().selector(), Section::Content, 1000)
            .is_none()
    );
}

#[test]
fn failed_or_empty_upload_falls_back_to_partitions() {
    for (tag, mut upload, failed) in [
        ("failed", FakeUpload::failing(), true),
        ("empty", FakeUpload::with(Vec::new()), false),
    ] {
        let cache = TempDir::new(&format!("acquire-{tag}-cache"));
        let partitions_dir = TempDir::new(&format!("acquire-{tag}-parts"));
        let matching = partitions_dir.path().join("qdsp6m.qdb");
        std::fs::write(&matching, SYNTHETIC_QDB).unwrap();
        let paths = vec![matching];
        let expected = [expected_main()];
        let plan = AcquirePlan {
            cache_dir: cache.path(),
            expected: &expected,
            partition_paths: &paths,
        };
        let acquired = acquire(&plan, &mut upload).unwrap();
        assert_eq!(
            acquired.sources,
            vec![(main_guid(), QdbSource::Partition)],
            "{tag}"
        );
        let upload_attempt = &acquired.attempts[1];
        assert_eq!(upload_attempt.source, QdbSource::ModemUpload, "{tag}");
        if failed {
            assert!(
                matches!(upload_attempt.outcome, AttemptOutcome::Failed(_)),
                "{tag}"
            );
        } else {
            assert_eq!(upload_attempt.outcome, AttemptOutcome::Missing, "{tag}");
        }
    }
}

#[test]
fn damaged_cache_is_rebuilt_from_the_upload() {
    let cache = TempDir::new("acquire-damaged-cache");
    let cache_file = QdbIndex::path_in(cache.path(), &expected_main().sha256);
    std::fs::write(&cache_file, b"NJQDBIX1 but far too short").unwrap();
    let expected = [expected_main()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(&plan, &mut FakeUpload::with(vec![main_upload()])).unwrap();
    assert_eq!(
        acquired.sources,
        vec![(main_guid(), QdbSource::ModemUpload)]
    );
    assert!(matches!(
        acquired.attempts[0].outcome,
        AttemptOutcome::Failed(_)
    ));
    assert!(QdbIndex::load(cache.path(), &expected_main().sha256).is_ok());
}

#[test]
fn file_with_the_expected_sha_but_another_guid_is_not_used() {
    // The profile pairs the OEM GUID with the SHA-256 of the main file.
    let cache = TempDir::new("acquire-guid-mismatch");
    let expected = [ExpectedQdb {
        guid: Some(oem_guid()),
        sha256: expected_main().sha256,
    }];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    match acquire(&plan, &mut FakeUpload::with(vec![main_upload()])) {
        Err(QdbError::NoMatchingQdb { attempts }) => {
            assert!(matches!(attempts[1].outcome, AttemptOutcome::Failed(_)));
            assert_eq!(attempts[1].guid, Some(oem_guid()));
        }
        other => panic!("expected no matching database, got {other:?}"),
    }
    assert!(!QdbIndex::path_in(cache.path(), &expected_main().sha256).exists());
}

#[test]
fn file_with_the_expected_sha_but_no_valid_table_is_not_used() {
    let garbage = b"not a message database".to_vec();
    let cache = TempDir::new("acquire-garbage");
    let expected = [ExpectedQdb {
        guid: Some(main_guid()),
        sha256: sha256(&garbage),
    }];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let upload = UploadedQdb {
        guid: None,
        bytes: garbage,
    };
    match acquire(&plan, &mut FakeUpload::with(vec![upload])) {
        Err(QdbError::NoMatchingQdb { attempts }) => {
            assert_eq!(attempts.len(), 2);
            assert_eq!(attempts[1].detail, "");
            assert!(matches!(attempts[1].outcome, AttemptOutcome::Failed(_)));
        }
        other => panic!("expected no matching database, got {other:?}"),
    }
}

#[test]
fn no_matching_source_reports_every_attempt() {
    let cache = TempDir::new("acquire-none-cache");
    let partitions_dir = TempDir::new("acquire-none-parts");
    let foreign = partitions_dir.path().join("foreign.qdb");
    std::fs::write(&foreign, foreign_upload().bytes).unwrap();
    let paths = vec![foreign];
    let expected = [expected_main()];
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    match acquire(&plan, &mut FakeUpload::with(vec![foreign_upload()])) {
        Err(QdbError::NoMatchingQdb { attempts }) => assert_eq!(
            outcomes(&attempts),
            vec![
                (QdbSource::Cache, AttemptOutcome::Missing),
                (QdbSource::ModemUpload, AttemptOutcome::ShaMismatch),
                (QdbSource::Partition, AttemptOutcome::ShaMismatch),
            ]
        ),
        other => panic!("expected no matching database, got {other:?}"),
    }
    assert!(!QdbIndex::path_in(cache.path(), &expected_main().sha256).exists());
}

#[test]
fn empty_plan_finds_nothing_and_asks_nobody() {
    let cache = TempDir::new("acquire-empty-plan");
    let paths = vec![PathBuf::from("never/read.qdb")];
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &[],
        partition_paths: &paths,
    };
    let mut upload = FakeUpload::with(vec![main_upload()]);
    match acquire(&plan, &mut upload) {
        Err(QdbError::NoMatchingQdb { attempts }) => assert!(attempts.is_empty()),
        other => panic!("expected no matching database, got {other:?}"),
    }
    assert_eq!(upload.calls, 0);
}

#[test]
fn plan_with_a_guid_or_sha_twice_is_rejected() {
    let cache = TempDir::new("acquire-duplicate-plan");
    let paths: Vec<PathBuf> = Vec::new();
    let same_guid = [
        expected_main(),
        ExpectedQdb {
            guid: Some(main_guid()),
            sha256: expected_oem().sha256,
        },
    ];
    let same_sha = [
        expected_main(),
        ExpectedQdb {
            guid: Some(oem_guid()),
            sha256: expected_main().sha256,
        },
    ];
    for expected in [same_guid, same_sha] {
        let plan = AcquirePlan {
            cache_dir: cache.path(),
            expected: &expected,
            partition_paths: &paths,
        };
        assert!(matches!(
            acquire(&plan, &mut FakeUpload::with(Vec::new())),
            Err(QdbError::DuplicateGuid(_))
        ));
    }
}

#[test]
fn unreadable_or_empty_partition_files_are_skipped() {
    let cache = TempDir::new("acquire-bad-parts-cache");
    let partitions_dir = TempDir::new("acquire-bad-parts");
    let directory = partitions_dir.path().join("is_a_directory.qdb");
    std::fs::create_dir(&directory).unwrap();
    let empty = partitions_dir.path().join("empty.qdb");
    std::fs::write(&empty, b"").unwrap();
    let matching = partitions_dir.path().join("qdsp6m.qdb");
    std::fs::write(&matching, SYNTHETIC_QDB).unwrap();
    let paths = vec![directory, empty, matching];
    let expected = [expected_main()];
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(&plan, &mut FakeUpload::with(Vec::new())).unwrap();
    let partition_outcomes: Vec<AttemptOutcome> = acquired
        .attempts
        .iter()
        .filter(|attempt| attempt.source == QdbSource::Partition)
        .map(|attempt| attempt.outcome.clone())
        .collect();
    assert_eq!(partition_outcomes.len(), 3);
    assert!(matches!(partition_outcomes[0], AttemptOutcome::Failed(_)));
    assert_eq!(partition_outcomes[1], AttemptOutcome::ShaMismatch);
    assert_eq!(partition_outcomes[2], AttemptOutcome::Used);
}

#[test]
fn missing_cache_directory_is_created() {
    let base = TempDir::new("acquire-missing-cache");
    let missing_cache = base.path().join("no-such-dir");
    let expected = [expected_main()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: &missing_cache,
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(&plan, &mut FakeUpload::with(vec![main_upload()])).unwrap();
    assert!(acquired.cache_write_errors.is_empty());
    assert!(QdbIndex::path_in(&missing_cache, &expected_main().sha256).exists());
}

#[test]
fn cache_path_that_is_a_file_still_gives_usable_indexes() {
    let base = TempDir::new("acquire-cache-is-file");
    let cache_file = base.path().join("qdb");
    std::fs::write(&cache_file, b"a file, not a directory").unwrap();
    let expected = [expected_main(), expected_oem()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: &cache_file,
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(
        &plan,
        &mut FakeUpload::with(vec![main_upload(), oem_upload()]),
    )
    .unwrap();
    assert_eq!(acquired.set.len(), 2);
    let failed: Vec<QdbGuid> = acquired
        .cache_write_errors
        .iter()
        .map(|(guid, _)| *guid)
        .collect();
    // In upload order.
    assert_eq!(failed, vec![main_guid(), oem_guid()]);
    assert_eq!(
        acquired
            .set
            .lookup(&main_guid(), Section::Content, 1000)
            .unwrap()
            .text,
        b"Alpha start: count %d"
    );
}

#[cfg(unix)]
#[test]
fn read_only_cache_directory_still_gives_a_usable_index() {
    use std::os::unix::fs::PermissionsExt;
    let base = TempDir::new("acquire-read-only");
    let cache = base.path().join("qdb");
    std::fs::create_dir(&cache).unwrap();
    std::fs::set_permissions(&cache, std::fs::Permissions::from_mode(0o555)).unwrap();
    // Root ignores directory permissions; the probe tells which case runs.
    let writable = std::fs::write(cache.join("probe"), b"").is_ok();
    let expected = [expected_main()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: &cache,
        expected: &expected,
        partition_paths: &paths,
    };
    let result = acquire(&plan, &mut FakeUpload::with(vec![main_upload()]));
    std::fs::set_permissions(&cache, std::fs::Permissions::from_mode(0o755)).unwrap();
    let acquired = result.unwrap();
    assert_eq!(acquired.cache_write_errors.is_empty(), writable);
    assert_eq!(
        acquired
            .set
            .lookup(&main_guid(), Section::Content, 1000)
            .unwrap()
            .text,
        b"Alpha start: count %d"
    );
}

/// The plan an older peer gives: only qdb_sha256, the digest of the main
/// database.
fn older_peer_plan() -> Vec<ExpectedQdb> {
    let configure = Configure {
        qdb_sha256: expected_main().sha256.to_vec(),
        ..Configure::default()
    };
    expected_from_configure(&configure).unwrap()
}

#[test]
fn plan_from_configure_digests_loads_every_listed_database() {
    let configure = Configure {
        qdbs: vec![
            QdbDigest {
                guid: main_guid().0.to_vec(),
                sha256: expected_main().sha256.to_vec(),
            },
            QdbDigest {
                guid: oem_guid().0.to_vec(),
                sha256: expected_oem().sha256.to_vec(),
            },
        ],
        // The older field repeats the main digest, as the contract asks.
        qdb_sha256: expected_main().sha256.to_vec(),
        ..Configure::default()
    };
    let expected = expected_from_configure(&configure).unwrap();
    assert_eq!(expected, vec![expected_main(), expected_oem()]);
    let cache = TempDir::new("acquire-configure-digests");
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(
        &plan,
        &mut FakeUpload::with(vec![main_upload(), oem_upload()]),
    )
    .unwrap();
    assert_eq!(acquired.set.len(), 2);
    assert!(acquired.missing.is_empty());
}

#[test]
fn older_peer_plan_loads_the_main_database_by_sha256() {
    let expected = older_peer_plan();
    assert_eq!(expected.len(), 1);
    assert_eq!(expected[0].guid, None);
    let cache = TempDir::new("acquire-older-peer");
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    // The modem uploads both databases; only the main one has the digest.
    let mut upload = FakeUpload::with(vec![oem_upload(), main_upload()]);
    let acquired = acquire(&plan, &mut upload).unwrap();
    assert_eq!(
        acquired.sources,
        vec![(main_guid(), QdbSource::ModemUpload)]
    );
    // The OEM database is not covered by the plan, so it is unverified.
    assert_eq!(acquired.unverified, vec![oem_guid()]);
    assert_eq!(acquired.attempts[2].guid, Some(main_guid()));
    // Frames with the main selector decode; the OEM selector gives nothing.
    assert_eq!(
        acquired
            .set
            .lookup_by_selector(main_guid().selector(), Section::Content, 1000)
            .unwrap()
            .text,
        b"Alpha start: count %d"
    );
    assert!(acquired.set.by_selector(oem_guid().selector()).is_none());

    // The next start finds it in the cache without asking the modem.
    let mut upload = FakeUpload::with(Vec::new());
    let second = acquire(&plan, &mut upload).unwrap();
    assert_eq!(upload.calls, 0);
    assert_eq!(second.sources, vec![(main_guid(), QdbSource::Cache)]);
}

#[test]
fn older_peer_plan_accepts_an_unknown_guid_matched_by_sha256() {
    // A main database whose GUID the bridge has never seen, from a partition.
    let guid = QdbGuid([0x5a; 16]);
    let bytes = qdb_bytes(
        guid,
        &table_text(guid, "7:1:0:1:new.c:new image text\n", "", None),
    );
    let configure = Configure {
        qdb_sha256: sha256(&bytes).to_vec(),
        ..Configure::default()
    };
    let expected = expected_from_configure(&configure).unwrap();
    let cache = TempDir::new("acquire-unknown-guid");
    let partitions_dir = TempDir::new("acquire-unknown-guid-parts");
    let path = partitions_dir.path().join("qdsp6m.qdb");
    std::fs::write(&path, &bytes).unwrap();
    let paths = vec![path];
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(&plan, &mut FakeUpload::with(Vec::new())).unwrap();
    assert_eq!(acquired.sources, vec![(guid, QdbSource::Partition)]);
    assert_eq!(
        acquired
            .set
            .lookup(&guid, Section::Content, 7)
            .unwrap()
            .text,
        b"new image text"
    );
}

#[test]
fn older_peer_plan_with_no_matching_file_reports_the_entry_as_missing() {
    let expected = older_peer_plan();
    let cache = TempDir::new("acquire-older-peer-none");
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    match acquire(&plan, &mut FakeUpload::with(vec![oem_upload()])) {
        Err(QdbError::NoMatchingQdb { attempts }) => {
            assert_eq!(attempts[0].guid, None);
            assert_eq!(attempts[1].outcome, AttemptOutcome::ShaMismatch);
        }
        other => panic!("expected no matching database, got {other:?}"),
    }
}

#[test]
fn plan_mixing_an_entry_without_guid_and_others_is_rejected() {
    let cache = TempDir::new("acquire-mixed-plan");
    let expected = [
        ExpectedQdb {
            guid: None,
            sha256: expected_main().sha256,
        },
        expected_oem(),
    ];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    assert!(matches!(
        acquire(&plan, &mut FakeUpload::with(Vec::new())),
        Err(QdbError::BadDigest(_))
    ));
}

#[test]
fn two_guids_with_the_same_last_two_bytes_are_reported_as_ambiguous() {
    // The second GUID differs from the main one only in its first byte, so both end in the
    // same two bytes and share one 0x99 selector (01 00 for the synthetic main GUID).
    let first = main_guid();
    let mut second_bytes = first.0;
    second_bytes[0] = 0x99;
    let second = QdbGuid(second_bytes);
    let selector = first.selector();
    assert_eq!(selector, [0x01, 0x00]);
    assert_eq!(second.selector(), selector);
    let second_qdb = qdb_bytes(
        second,
        &table_text(second, "1000:1:0:3:twin.c:twin text\n", "", None),
    );
    let expected = [
        expected_main(),
        ExpectedQdb {
            guid: Some(second),
            sha256: sha256(&second_qdb),
        },
    ];
    let cache = TempDir::new("acquire-ambiguous");
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let upload = vec![
        main_upload(),
        UploadedQdb {
            guid: Some(second),
            bytes: second_qdb,
        },
    ];
    let acquired = acquire(&plan, &mut FakeUpload::with(upload)).unwrap();
    assert_eq!(acquired.set.len(), 2);
    assert_eq!(acquired.ambiguous_selectors, vec![selector]);
    // 0x99 frames with that selector decode nothing; GUID lookups still work.
    assert!(
        acquired
            .set
            .lookup_by_selector(selector, Section::Content, 1000)
            .is_none()
    );
    assert_eq!(
        acquired
            .set
            .lookup(&second, Section::Content, 1000)
            .unwrap()
            .text,
        b"twin text"
    );
}

#[test]
fn distinct_selectors_report_no_ambiguity() {
    let cache = TempDir::new("acquire-not-ambiguous");
    let expected = [expected_main(), expected_oem()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let acquired = acquire(
        &plan,
        &mut FakeUpload::with(vec![main_upload(), oem_upload()]),
    )
    .unwrap();
    assert!(acquired.ambiguous_selectors.is_empty());
}

#[test]
fn oversize_upload_file_is_skipped_before_hashing() {
    let cache = TempDir::new("acquire-oversize-upload");
    let expected = [expected_main()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let oversize = UploadedQdb {
        guid: Some(oem_guid()),
        bytes: vec![0u8; MAX_QDB_FILE_BYTES + 1],
    };
    let at_cap_garbage = UploadedQdb {
        guid: None,
        bytes: vec![0u8; MAX_QDB_FILE_BYTES],
    };
    let acquired = acquire(
        &plan,
        &mut FakeUpload::with(vec![oversize, at_cap_garbage, main_upload()]),
    )
    .unwrap();
    assert_eq!(
        acquired.attempts[1].outcome,
        AttemptOutcome::Failed("too large".to_owned())
    );
    assert_eq!(acquired.attempts[1].detail, oem_guid().to_string());
    // A file exactly at the cap is hashed; it matches nothing.
    assert_eq!(acquired.attempts[2].outcome, AttemptOutcome::ShaMismatch);
    assert_eq!(acquired.attempts[3].outcome, AttemptOutcome::Used);
}

#[test]
fn upload_with_too_many_files_is_cut_at_the_cap() {
    let cache = TempDir::new("acquire-many-files");
    let expected = [expected_main()];
    let paths: Vec<PathBuf> = Vec::new();
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let filler = |n: usize| UploadedQdb {
        guid: None,
        bytes: n.to_le_bytes().to_vec(),
    };

    // The matching file is the last one inside the cap: it is used.
    let mut inside: Vec<UploadedQdb> = (0..MAX_UPLOAD_FILES.checked_sub(1).unwrap())
        .map(filler)
        .collect();
    inside.push(main_upload());
    inside.extend((0..5).map(filler));
    let acquired = acquire(&plan, &mut FakeUpload::with(inside)).unwrap();
    let upload_attempts: Vec<&nj_f3::qdb::Attempt> = acquired
        .attempts
        .iter()
        .filter(|attempt| attempt.source == QdbSource::ModemUpload)
        .collect();
    // 32 files looked at plus one attempt for the 5 skipped files.
    assert_eq!(
        upload_attempts.len(),
        MAX_UPLOAD_FILES.checked_add(1).unwrap()
    );
    let last = upload_attempts.last().unwrap();
    assert_eq!(last.detail, "5 files");
    assert!(matches!(last.outcome, AttemptOutcome::Failed(_)));
    assert_eq!(
        acquired.sources,
        vec![(main_guid(), QdbSource::ModemUpload)]
    );

    // The matching file is the first one past the cap: it is never looked at.
    let cache = TempDir::new("acquire-many-files-past");
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let mut past: Vec<UploadedQdb> = (0..MAX_UPLOAD_FILES).map(filler).collect();
    past.push(main_upload());
    match acquire(&plan, &mut FakeUpload::with(past)) {
        Err(QdbError::NoMatchingQdb { attempts }) => {
            let last = attempts.last().unwrap();
            assert_eq!(last.detail, "1 files");
            assert!(matches!(last.outcome, AttemptOutcome::Failed(_)));
        }
        other => panic!("expected no matching database, got {other:?}"),
    }

    // Exactly at the cap: no skipped-files attempt.
    let cache = TempDir::new("acquire-many-files-at-cap");
    let plan = AcquirePlan {
        cache_dir: cache.path(),
        expected: &expected,
        partition_paths: &paths,
    };
    let mut at_cap: Vec<UploadedQdb> = (0..MAX_UPLOAD_FILES.checked_sub(1).unwrap())
        .map(filler)
        .collect();
    at_cap.push(main_upload());
    let acquired = acquire(&plan, &mut FakeUpload::with(at_cap)).unwrap();
    assert!(
        acquired
            .attempts
            .iter()
            .all(|attempt| !attempt.detail.ends_with(" files"))
    );
}
