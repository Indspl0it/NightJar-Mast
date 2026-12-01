//! Finding every message database that the profile expects.
//!
//! The modem has one database per image GUID (its QSR4 GUID list). The app
//! sends, in `Configure`, one digest per expected database (`qdbs`: GUID and
//! SHA-256 of the `.qdb` file). An older peer sends only `qdb_sha256`, the
//! digest of the main database; [`expected_from_configure`] turns either form
//! into the plan. For each expected database the bridge tries these sources
//! in order and stops at the first match:
//!
//! 1. The index cache: `<cache dir>/<sha256 hex>.idx`.
//! 2. The modem's own upload: the bridge asks the modem for its databases
//!    (DIAG subsystem `0x80` responses, named by the GUID list). It asks once,
//!    and only if the cache does not hold every expected database.
//! 3. Each modem partition path from the profile, in profile order, only for
//!    databases still missing.
//!
//! The SHA-256 of every candidate `.qdb` file is checked before the bridge
//! inflates it. When the plan names the GUID, the GUID in the file header
//! must be that GUID. A database from source 2 or 3 is indexed and written to
//! the cache, so the next start uses source 1.
//!
//! A database the bridge cannot find is reported in [`Acquired::missing`];
//! frames that need it keep their raw hash. A GUID the modem uploads that the
//! plan does not cover cannot be verified, so it is not used and is reported
//! in [`Acquired::unverified`].
//!
//! The DIAG transport lives in another crate. It reaches this module through
//! the [`Qsr4Upload`] trait.

use std::io::ErrorKind;
use std::path::{Path, PathBuf};

use nj_proto::v1::{Configure, QdbDigest};

use crate::qdb::container::{MAX_QDB_FILE_BYTES, QdbGuid};
use crate::qdb::error::QdbError;
use crate::qdb::index::{QdbIndex, read_capped, sha256};
use crate::qdb::set::{MAX_QDB_SET_MEMBERS, QdbSet};

/// The `0x99` selector of the main image database of the reference build
/// (GUID `8832e367-ca1d-7400-0bd0-3e2fc76d6172`). Test data only: never a
/// routing default. Route with [`QdbSet::by_selector`] on the loaded set.
#[cfg(test)]
const REFERENCE_BUILD_MAIN_SELECTOR: [u8; 2] = [0x72, 0x61];

/// The largest number of uploaded files the bridge looks at: twice the
/// largest database set, so a few unrelated files cannot crowd out the
/// expected ones.
pub const MAX_UPLOAD_FILES: usize = MAX_QDB_SET_MEMBERS * 2;

/// One message database file as the modem uploaded it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UploadedQdb {
    /// The image GUID from the GUID list, if the transport knows it.
    pub guid: Option<QdbGuid>,
    /// The bytes of the `.qdb` file.
    pub bytes: Vec<u8>,
}

/// Collects the message databases that the modem uploads.
///
/// The implementation sends the DIAG request that makes the modem upload its
/// databases, collects the subsystem `0x80` responses into files and reads
/// the GUID list. It must apply its own timeout, and it should stop
/// collecting at the caps below so that it never holds more data than the
/// bridge uses.
///
/// Caps the bridge applies to what `collect` returns:
///
/// * at most [`MAX_UPLOAD_FILES`] files are looked at. The rest are skipped
///   and recorded as one failed attempt.
/// * a file larger than [`MAX_QDB_FILE_BYTES`] is skipped before it is
///   hashed and recorded as failed (`too large`).
pub trait Qsr4Upload {
    /// Returns every database the modem uploaded, in upload order.
    fn collect(&mut self) -> Result<Vec<UploadedQdb>, QdbError>;
}

/// One database the profile expects.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ExpectedQdb {
    /// The image GUID. `None` for the single entry built from an older
    /// peer's `qdb_sha256`: the GUID is then taken from the file whose
    /// SHA-256 matches.
    pub guid: Option<QdbGuid>,
    /// The SHA-256 of the `.qdb` file.
    pub sha256: [u8; 32],
}

impl ExpectedQdb {
    /// One entry from a `QdbDigest`: `guid` must be exactly 16 bytes and
    /// `sha256` exactly 32 bytes.
    ///
    /// The GUID bytes are in the order of the GUID text, the same order as
    /// the `.qdb` header: `8832e367-ca1d-7400-0bd0-3e2fc76d6172` is
    /// `88 32 e3 67 ca 1d 74 00 0b d0 3e 2f c7 6d 61 72`. This is not the
    /// mixed-endian layout of a Windows GUID structure, whose first three
    /// groups are byte-swapped.
    pub fn from_digest(guid: &[u8], sha256: &[u8]) -> Result<Self, QdbError> {
        let guid = <[u8; 16]>::try_from(guid)
            .map_err(|_| QdbError::BadDigest("digest GUID is not 16 bytes"))?;
        let sha256 = <[u8; 32]>::try_from(sha256)
            .map_err(|_| QdbError::BadDigest("digest SHA-256 is not 32 bytes"))?;
        Ok(Self {
            guid: Some(QdbGuid(guid)),
            sha256,
        })
    }
}

/// Builds the plan's expected list from the digests in `Configure`.
///
/// * A non-empty `qdbs` wins: one entry per digest. Every GUID must be
///   exactly 16 bytes and every SHA-256 exactly 32 bytes. If `qdb_sha256` is
///   also set, it must be 32 bytes and equal the SHA-256 of one entry (the
///   main database), else the digests contradict each other and this is an
///   error.
/// * An empty `qdbs` with a 32-byte `qdb_sha256` (older peer): one entry
///   without a GUID. It stands for the main database. The file is accepted
///   by its SHA-256 alone and keyed by the GUID in its header, so a main
///   database with a GUID the bridge has not seen before still loads.
///   Frames are routed with [`QdbSet::by_selector`] on the loaded set; no
///   selector value is assumed.
/// * Both empty: no entry. The bridge then keeps F3 decoding off.
///
/// A GUID or SHA-256 listed twice, more than [`MAX_QDB_SET_MEMBERS`]
/// digests, or a field of the wrong length is an error.
pub fn expected_from_configure(configure: &Configure) -> Result<Vec<ExpectedQdb>, QdbError> {
    expected_from_digests(&configure.qdbs, &configure.qdb_sha256)
}

/// The same as [`expected_from_configure`], from the two fields.
pub fn expected_from_digests(
    qdbs: &[QdbDigest],
    qdb_sha256: &[u8],
) -> Result<Vec<ExpectedQdb>, QdbError> {
    let expected = if qdbs.is_empty() {
        if qdb_sha256.is_empty() {
            Vec::new()
        } else {
            let sha256 = <[u8; 32]>::try_from(qdb_sha256)
                .map_err(|_| QdbError::BadDigest("qdb_sha256 is not 32 bytes"))?;
            vec![ExpectedQdb { guid: None, sha256 }]
        }
    } else {
        if qdbs.len() > MAX_QDB_SET_MEMBERS {
            return Err(QdbError::TooLarge {
                what: "message database digest count",
                limit: MAX_QDB_SET_MEMBERS,
            });
        }
        let entries = qdbs
            .iter()
            .map(|digest| ExpectedQdb::from_digest(&digest.guid, &digest.sha256))
            .collect::<Result<Vec<_>, QdbError>>()?;
        // An app that sends both must send the same main digest in both.
        if !qdb_sha256.is_empty() {
            let older = <[u8; 32]>::try_from(qdb_sha256)
                .map_err(|_| QdbError::BadDigest("qdb_sha256 is not 32 bytes"))?;
            if !entries.iter().any(|entry| entry.sha256 == older) {
                return Err(QdbError::BadDigest(
                    "qdb_sha256 matches no entry of the digest list",
                ));
            }
        }
        entries
    };
    check_plan(&expected)?;
    Ok(expected)
}

/// Where a message database came from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum QdbSource {
    /// The index cache.
    Cache,
    /// The modem's upload.
    ModemUpload,
    /// A modem partition path from the profile.
    Partition,
}

/// What happened when the bridge tried one source.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum AttemptOutcome {
    /// The source gave the matching database, and the bridge uses it.
    Used,
    /// The source had nothing (no cache file, no file at the path, no upload).
    Missing,
    /// The source gave a file whose SHA-256 no missing database expects.
    ShaMismatch,
    /// The source failed. The text is the error, without database content.
    Failed(String),
}

/// One source the bridge tried.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Attempt {
    /// The kind of source.
    pub source: QdbSource,
    /// The GUID of the expected database the attempt was for, when known.
    pub guid: Option<QdbGuid>,
    /// The cache file path, the partition path or the upload GUID.
    pub detail: String,
    /// The result.
    pub outcome: AttemptOutcome,
}

/// What the bridge needs to find the databases.
#[derive(Clone, Copy, Debug)]
pub struct AcquirePlan<'a> {
    /// The index cache directory (`qdb/` in the bridge state directory).
    pub cache_dir: &'a Path,
    /// The expected databases, from [`expected_from_configure`].
    pub expected: &'a [ExpectedQdb],
    /// Modem partition paths from the verified profile, in order.
    pub partition_paths: &'a [PathBuf],
}

/// The databases the bridge found.
#[derive(Debug)]
pub struct Acquired {
    /// The databases, keyed by GUID, in the order of the plan.
    pub set: QdbSet,
    /// Where each database came from, with the GUID from its file header, in
    /// the order of the plan.
    pub sources: Vec<(QdbGuid, QdbSource)>,
    /// Expected databases that no source had.
    pub missing: Vec<ExpectedQdb>,
    /// GUIDs the modem uploaded that the plan does not cover.
    pub unverified: Vec<QdbGuid>,
    /// `0x99` selectors that two or more loaded databases share. Frames with
    /// these selectors cannot be decoded. Health reports them.
    pub ambiguous_selectors: Vec<[u8; 2]>,
    /// Every source tried, in order.
    pub attempts: Vec<Attempt>,
    /// Databases that were built but could not be written to the cache, with
    /// the error. They are still usable. The next start builds them again.
    pub cache_write_errors: Vec<(QdbGuid, String)>,
}

/// Finds every database the plan expects.
///
/// Returns [`QdbError::NoMatchingQdb`] with every attempt if no expected
/// database was found (also when the plan expects none). The caller then
/// switches F3 decoding off and keeps raw hashes. If only some are found, the
/// result lists the others in [`Acquired::missing`].
pub fn acquire(plan: &AcquirePlan<'_>, upload: &mut dyn Qsr4Upload) -> Result<Acquired, QdbError> {
    check_plan(plan.expected)?;
    let mut attempts: Vec<Attempt> = Vec::new();
    let mut found: Vec<Option<(QdbIndex, QdbSource)>> =
        plan.expected.iter().map(|_| None).collect();
    let mut cache_write_errors: Vec<(QdbGuid, String)> = Vec::new();
    let mut unverified: Vec<QdbGuid> = Vec::new();

    // 1. The index cache.
    for (expected, slot) in plan.expected.iter().zip(found.iter_mut()) {
        let cache_path = QdbIndex::path_in(plan.cache_dir, &expected.sha256);
        let loaded = QdbIndex::load(plan.cache_dir, &expected.sha256)
            .and_then(|index| guid_matches(expected, index));
        let outcome = match loaded {
            Ok(index) => {
                *slot = Some((index, QdbSource::Cache));
                AttemptOutcome::Used
            }
            Err(error) => outcome_of(&error),
        };
        attempts.push(Attempt {
            source: QdbSource::Cache,
            guid: expected.guid,
            detail: cache_path.display().to_string(),
            outcome,
        });
    }

    // 2. The modem's upload, once, if anything is missing.
    if found.iter().any(Option::is_none) {
        match upload.collect() {
            Ok(files) if files.is_empty() => attempts.push(Attempt {
                source: QdbSource::ModemUpload,
                guid: None,
                detail: String::new(),
                outcome: AttemptOutcome::Missing,
            }),
            Ok(files) => {
                let skipped = files.len().saturating_sub(MAX_UPLOAD_FILES);
                for file in files.into_iter().take(MAX_UPLOAD_FILES) {
                    let detail = file.guid.map(|guid| guid.to_string()).unwrap_or_default();
                    let (guid, outcome) = if file.bytes.len() > MAX_QDB_FILE_BYTES {
                        (None, AttemptOutcome::Failed("too large".to_owned()))
                    } else {
                        offer(
                            plan,
                            &mut found,
                            &mut cache_write_errors,
                            &file.bytes,
                            QdbSource::ModemUpload,
                        )
                    };
                    if let Some(uploaded) = file.guid {
                        let covered = plan
                            .expected
                            .iter()
                            .any(|entry| entry.guid == Some(uploaded));
                        if outcome != AttemptOutcome::Used
                            && !covered
                            && !unverified.contains(&uploaded)
                        {
                            unverified.push(uploaded);
                        }
                    }
                    attempts.push(Attempt {
                        source: QdbSource::ModemUpload,
                        guid,
                        detail,
                        outcome,
                    });
                }
                if skipped > 0 {
                    attempts.push(Attempt {
                        source: QdbSource::ModemUpload,
                        guid: None,
                        detail: format!("{skipped} files"),
                        outcome: AttemptOutcome::Failed(format!(
                            "more than {MAX_UPLOAD_FILES} uploaded files, the rest are skipped"
                        )),
                    });
                }
            }
            Err(error) => attempts.push(Attempt {
                source: QdbSource::ModemUpload,
                guid: None,
                detail: String::new(),
                outcome: outcome_of(&error),
            }),
        }
    }

    // 3. Modem partition paths, while anything is missing.
    for path in plan.partition_paths {
        if found.iter().all(Option::is_some) {
            break;
        }
        let (guid, outcome) = match read_capped(path, MAX_QDB_FILE_BYTES, "message database file") {
            Ok(bytes) => offer(
                plan,
                &mut found,
                &mut cache_write_errors,
                &bytes,
                QdbSource::Partition,
            ),
            Err(error) => (None, outcome_of(&error)),
        };
        attempts.push(Attempt {
            source: QdbSource::Partition,
            guid,
            detail: path.display().to_string(),
            outcome,
        });
    }

    let mut members = Vec::new();
    let mut sources = Vec::new();
    let mut missing = Vec::new();
    for (expected, slot) in plan.expected.iter().zip(found) {
        match slot {
            Some((index, source)) => {
                sources.push((index.guid(), source));
                members.push(index);
            }
            None => missing.push(*expected),
        }
    }
    if members.is_empty() {
        return Err(QdbError::NoMatchingQdb { attempts });
    }
    let set = QdbSet::new(members)?;
    let ambiguous_selectors = set.ambiguous_selectors();
    Ok(Acquired {
        set,
        sources,
        missing,
        unverified,
        ambiguous_selectors,
        attempts,
        cache_write_errors,
    })
}

/// Rejects a plan with too many entries, a GUID or SHA-256 listed twice, or
/// an entry without a GUID next to other entries.
fn check_plan(expected: &[ExpectedQdb]) -> Result<(), QdbError> {
    if expected.len() > MAX_QDB_SET_MEMBERS {
        return Err(QdbError::TooLarge {
            what: "expected message database count",
            limit: MAX_QDB_SET_MEMBERS,
        });
    }
    if expected.len() > 1 && expected.iter().any(|entry| entry.guid.is_none()) {
        return Err(QdbError::BadDigest(
            "an entry without a GUID must be the only entry",
        ));
    }
    for (position, entry) in expected.iter().enumerate() {
        for other in expected.iter().skip(position.saturating_add(1)) {
            let same_guid = entry.guid.is_some() && other.guid == entry.guid;
            if same_guid || other.sha256 == entry.sha256 {
                let name = entry.guid.map(|guid| guid.to_string()).unwrap_or_default();
                return Err(QdbError::DuplicateGuid(name));
            }
        }
    }
    Ok(())
}

/// Accepts an index when the plan names no GUID or names the index's GUID.
fn guid_matches(expected: &ExpectedQdb, index: QdbIndex) -> Result<QdbIndex, QdbError> {
    match expected.guid {
        Some(guid) if guid != index.guid() => Err(QdbError::UnsupportedQdb(
            "file header GUID is not the expected GUID",
        )),
        _ => Ok(index),
    }
}

/// Tries one candidate `.qdb` file against the databases still missing.
/// Returns the GUID of the entry it was matched to (if any) and the outcome.
fn offer(
    plan: &AcquirePlan<'_>,
    found: &mut [Option<(QdbIndex, QdbSource)>],
    cache_write_errors: &mut Vec<(QdbGuid, String)>,
    bytes: &[u8],
    source: QdbSource,
) -> (Option<QdbGuid>, AttemptOutcome) {
    let actual = sha256(bytes);
    let Some((expected, slot)) = plan
        .expected
        .iter()
        .zip(found.iter_mut())
        .find(|(expected, slot)| slot.is_none() && expected.sha256 == actual)
    else {
        return (None, AttemptOutcome::ShaMismatch);
    };
    let built =
        QdbIndex::build_verified(bytes, actual).and_then(|index| guid_matches(expected, index));
    match built {
        Ok(index) => {
            let guid = index.guid();
            if let Err(error) = index.store(plan.cache_dir) {
                cache_write_errors.push((guid, error.to_string()));
            }
            *slot = Some((index, source));
            (Some(guid), AttemptOutcome::Used)
        }
        Err(error) => (expected.guid, outcome_of(&error)),
    }
}

/// Maps an error to the outcome of one attempt.
fn outcome_of(error: &QdbError) -> AttemptOutcome {
    match error {
        QdbError::Io { source, .. } if source.kind() == ErrorKind::NotFound => {
            AttemptOutcome::Missing
        }
        QdbError::ShaMismatch { .. } => AttemptOutcome::ShaMismatch,
        other => AttemptOutcome::Failed(other.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn digest(guid: u8, sha: u8) -> QdbDigest {
        QdbDigest {
            guid: vec![guid; 16],
            sha256: vec![sha; 32],
        }
    }

    #[test]
    fn non_empty_qdbs_wins_over_qdb_sha256() {
        // qdb_sha256 repeats the digest of one entry, as an app that serves
        // older bridges sends it.
        let expected =
            expected_from_digests(&[digest(1, 0xA1), digest(2, 0xA2)], &[0xA1; 32]).unwrap();
        assert_eq!(
            expected,
            vec![
                ExpectedQdb {
                    guid: Some(QdbGuid([1; 16])),
                    sha256: [0xA1; 32]
                },
                ExpectedQdb {
                    guid: Some(QdbGuid([2; 16])),
                    sha256: [0xA2; 32]
                },
            ]
        );
    }

    #[test]
    fn qdb_sha256_must_match_an_entry_when_both_are_set() {
        let digests = [digest(1, 0xA1), digest(2, 0xA2)];
        // Equal to the second entry: accepted.
        assert_eq!(
            expected_from_digests(&digests, &[0xA2; 32]).unwrap().len(),
            2
        );
        // Equal to no entry: the digests contradict each other.
        assert!(matches!(
            expected_from_digests(&digests, &[0xFF; 32]),
            Err(QdbError::BadDigest(
                "qdb_sha256 matches no entry of the digest list"
            ))
        ));
        // Wrong length next to a digest list.
        assert!(matches!(
            expected_from_digests(&digests, &[0xA1; 31]),
            Err(QdbError::BadDigest("qdb_sha256 is not 32 bytes"))
        ));
        // Empty qdb_sha256 next to a digest list: nothing to compare.
        assert_eq!(expected_from_digests(&digests, &[]).unwrap().len(), 2);
    }

    #[test]
    fn only_qdb_sha256_gives_one_entry_without_a_guid() {
        let expected = expected_from_digests(&[], &[0xB0; 32]).unwrap();
        assert_eq!(
            expected,
            vec![ExpectedQdb {
                guid: None,
                sha256: [0xB0; 32]
            }]
        );
    }

    #[test]
    fn nothing_set_gives_an_empty_plan() {
        assert!(expected_from_digests(&[], &[]).unwrap().is_empty());
    }

    #[test]
    fn configure_message_is_read_through_its_fields() {
        let configure = Configure {
            qdbs: vec![digest(3, 0xC3)],
            qdb_sha256: vec![0xC3; 32],
            ..Configure::default()
        };
        let expected = expected_from_configure(&configure).unwrap();
        assert_eq!(expected.len(), 1);
        assert_eq!(expected[0].guid, Some(QdbGuid([3; 16])));
        let older = Configure {
            qdb_sha256: vec![0xC9; 32],
            ..Configure::default()
        };
        assert_eq!(expected_from_configure(&older).unwrap()[0].guid, None);
    }

    #[test]
    fn wrong_lengths_are_errors() {
        let short_guid = QdbDigest {
            guid: vec![1; 15],
            sha256: vec![2; 32],
        };
        let long_sha = QdbDigest {
            guid: vec![1; 16],
            sha256: vec![2; 33],
        };
        let empty = QdbDigest::default();
        for bad in [short_guid, long_sha, empty] {
            assert!(matches!(
                expected_from_digests(&[bad], &[]),
                Err(QdbError::BadDigest(_))
            ));
        }
        assert!(matches!(
            expected_from_digests(&[], &[0; 31]),
            Err(QdbError::BadDigest(_))
        ));
    }

    #[test]
    fn duplicates_and_oversize_lists_are_errors() {
        assert!(matches!(
            expected_from_digests(&[digest(1, 0xA1), digest(1, 0xA2)], &[]),
            Err(QdbError::DuplicateGuid(_))
        ));
        assert!(matches!(
            expected_from_digests(&[digest(1, 0xA1), digest(2, 0xA1)], &[]),
            Err(QdbError::DuplicateGuid(_))
        ));
        let many: Vec<QdbDigest> = (0..=16u8).map(|n| digest(n, n)).collect();
        assert_eq!(many.len(), MAX_QDB_SET_MEMBERS + 1);
        assert!(matches!(
            expected_from_digests(&many, &[]),
            Err(QdbError::TooLarge { .. })
        ));
        let at_cap: Vec<QdbDigest> = (0..16u8).map(|n| digest(n, n)).collect();
        assert_eq!(
            expected_from_digests(&at_cap, &[]).unwrap().len(),
            MAX_QDB_SET_MEMBERS
        );
    }

    #[test]
    fn entry_without_a_guid_must_be_alone() {
        let mixed = [
            ExpectedQdb {
                guid: None,
                sha256: [1; 32],
            },
            ExpectedQdb {
                guid: Some(QdbGuid([2; 16])),
                sha256: [2; 32],
            },
        ];
        assert!(matches!(check_plan(&mixed), Err(QdbError::BadDigest(_))));
    }

    #[test]
    fn digest_guid_bytes_are_in_text_order() {
        // 8832e367-ca1d-7400-0bd0-3e2fc76d6172, byte for byte as written.
        let guid = [
            0x88, 0x32, 0xe3, 0x67, 0xca, 0x1d, 0x74, 0x00, 0x0b, 0xd0, 0x3e, 0x2f, 0xc7, 0x6d,
            0x61, 0x72,
        ];
        let entry = ExpectedQdb::from_digest(&guid, &[0x5b; 32]).unwrap();
        let parsed = QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d6172").unwrap();
        assert_eq!(entry.guid, Some(parsed));
        assert_eq!(parsed.selector(), REFERENCE_BUILD_MAIN_SELECTOR);
        assert_eq!(entry.guid.unwrap().selector(), [0x72, 0x61]);
        assert_eq!(
            entry.guid.unwrap().to_string(),
            "8832e367-ca1d-7400-0bd0-3e2fc76d6172"
        );
        // The Windows mixed-endian layout of the same GUID is another GUID.
        let windows = [
            0x67, 0xe3, 0x32, 0x88, 0x1d, 0xca, 0x00, 0x74, 0x0b, 0xd0, 0x3e, 0x2f, 0xc7, 0x6d,
            0x61, 0x72,
        ];
        let swapped = ExpectedQdb::from_digest(&windows, &[0x5b; 32]).unwrap();
        assert_ne!(swapped.guid, Some(parsed));
    }

    #[test]
    fn from_digest_rejects_wrong_lengths() {
        for (guid_len, sha_len) in [(0, 32), (15, 32), (17, 32), (16, 0), (16, 31), (16, 33)] {
            assert!(
                matches!(
                    ExpectedQdb::from_digest(&vec![1; guid_len], &vec![2; sha_len]),
                    Err(QdbError::BadDigest(_))
                ),
                "{guid_len} {sha_len}"
            );
        }
        assert!(ExpectedQdb::from_digest(&[1; 16], &[2; 32]).is_ok());
    }

    #[test]
    fn main_selector_matches_the_main_guid() {
        let main = QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d6172").unwrap();
        assert_eq!(main.selector(), REFERENCE_BUILD_MAIN_SELECTOR);
    }
}
