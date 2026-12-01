//! Wiring of the F3 decoder.
//!
//! [`register`] adds the `f3` decoder for the DIAG log transports. Each decode thread gets its
//! own decoder from [`make_decoder`]. All of them share the database set that [`install`] put
//! in place, so the database text is in memory once.
//!
//! [`prepare`] checks the modem build against the verified profile and finds the message
//! databases that the profile names:
//!
//! * The modem build ID matches the profile and the main database (the first one the profile
//!   names) is found: the decoder decodes. A missing later database (for example the OEM one)
//!   only leaves the `0x99` frames that name it undecoded.
//! * The modem build ID does not match the profile: F3 decoding is off with a database
//!   mismatch. The bridge does not look for a database at all.
//! * The bridge could not read the modem build ID: F3 decoding is off with the reason "modem
//!   build unknown", never "mismatch", because nothing shows that the build differs.
//! * No source has the main database (a file with an unsupported format counts as missing):
//!   F3 decoding is off.
//!
//! When decoding is off, the decoder still emits every F3 record with its raw hash and
//! arguments, so the messages can be decoded again later. The modem build info then reports
//! the database as not matched, which is the database-mismatch signal for the app. Until
//! [`install`] runs, new decoders start with decoding off.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};

use nj_core::{BridgeError, Decoder};
use nj_f3::decode::{DecodeStats, F3Decoder, RawReason};
use nj_health::{QdbMatch, global_board};
use nj_f3::qdb::{AcquirePlan, Attempt, ExpectedQdb, QdbError, QdbSet, Qsr4Upload, acquire};
use nj_proto::v1::{DecoderStats, ModemBuildInfo, QdbDigest};

use super::{DecoderEntry, Registry};

/// The transports whose frames carry DIAG F3 messages: the live DIAG stream and the
/// `diag_mdlog` fallback.
const F3_TRANSPORTS: &[&str] = &["diag", "mdlog"];

/// Registers the `f3` decoder.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_decoder(DecoderEntry {
        name: "f3",
        transports: F3_TRANSPORTS,
        factory: make_decoder,
    });
}

/// What new decoders use: the database set, or why decoding is off.
#[derive(Clone, Debug)]
enum Installed {
    Decode(Arc<QdbSet>),
    Raw(RawReason),
}

/// The setup that [`install`] put in place. `None` until the first install.
static INSTALLED: Mutex<Option<Installed>> = Mutex::new(None);

/// Makes one decoder from the installed setup. Before the first install, decoding is off.
fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    // A panic while the lock was held cannot leave the value half written: it is replaced in
    // one assignment. So a poisoned lock still holds a valid value.
    let installed = INSTALLED
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .clone();
    let decoder = match installed {
        Some(Installed::Decode(set)) => F3Decoder::new(set)?,
        Some(Installed::Raw(reason)) => F3Decoder::raw_only(reason),
        None => F3Decoder::raw_only(RawReason::QdbUnavailable),
    };
    // The message text only serves the research live log: render it while research streaming runs.
    Ok(Box::new(decoder.with_text_gate(research_text_on)))
}

/// True while the research streams run, which is the only time anything reads the F3 text.
fn research_text_on() -> bool {
    nj_ipc::raw::global().streaming()
}

/// Puts a prepared setup in place for the decoders made from now on.
///
/// Decoders that already exist keep the setup they were made with. The bridge runtime makes
/// its decoders when the daemon starts, so the Configure handler must rebuild the decoders (for
/// example by restarting the decode threads) after it calls `install`. Without that, a new
/// database set or reason does not reach the running decoders.
#[allow(
    dead_code,
    reason = "called by the Configure handler, which the IPC task adds"
)]
pub(crate) fn install(setup: &F3Setup) {
    let installed = match &setup.set {
        Some(set) => Installed::Decode(Arc::clone(set)),
        None => Installed::Raw(setup.raw_reason.unwrap_or(RawReason::QdbUnavailable)),
    };
    global_board().set_qdb(match &installed {
        Installed::Decode(_) => QdbMatch::Matched,
        Installed::Raw(RawReason::QdbMismatch) => QdbMatch::Mismatched,
        Installed::Raw(RawReason::QdbUnavailable) => QdbMatch::Missing,
        Installed::Raw(RawReason::ModemBuildUnknown) => QdbMatch::Unknown,
    });
    *INSTALLED.lock().unwrap_or_else(PoisonError::into_inner) = Some(installed);
}

/// The SSID of the compact `0x99` message with `hash` in the database that `selector` names, in
/// the installed setup. `None` when decoding is off, the database or the hash is unknown, or the
/// message has no SSID number. The flood counters use it to name the source of a `0x99` frame.
pub(crate) fn compact_ssid(selector: [u8; 2], hash: u32) -> Option<u16> {
    match INSTALLED
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .as_ref()
    {
        Some(Installed::Decode(set)) => set.compact_ssid(selector, hash),
        Some(Installed::Raw(_)) | None => None,
    }
}

/// What the F3 setup needs from the verified profile and the modem.
#[derive(Clone, Copy, Debug)]
pub(crate) struct F3Inputs<'a> {
    /// The firmware build ID that the modem reports (`EXT_BUILD_ID`), or `None` when the bridge
    /// could not read it.
    pub modem_ext_build_id: Option<&'a str>,
    /// The firmware build ID that the verified profile names.
    pub profile_ext_build_id: &'a str,
    /// The databases the profile names, from `expected_from_configure`. The first one is the
    /// main database.
    pub expected: &'a [ExpectedQdb],
    /// The index cache directory (`qdb/` in the bridge state directory).
    pub cache_dir: &'a Path,
    /// Modem partition paths from the verified profile, in order.
    pub partition_paths: &'a [PathBuf],
    /// The baseband version string, for the build info.
    pub baseband_version: &'a str,
    /// The ID of the F3 map in the profile bundle, for the build info.
    pub f3_map_id: &'a str,
}

/// A prepared F3 setup and what the bridge reports about it.
#[derive(Debug)]
#[allow(
    dead_code,
    reason = "the report fields are read by the Configure handler, which the IPC task adds"
)]
pub(crate) struct F3Setup {
    /// The databases, when decoding is on.
    pub set: Option<Arc<QdbSet>>,
    /// Why decoding is off, when it is off.
    pub raw_reason: Option<RawReason>,
    /// The modem build info for the app. `qdb_matched` is false when decoding is off.
    pub build_info: ModemBuildInfo,
    /// Every database source the bridge tried, in order.
    pub attempts: Vec<Attempt>,
    /// Problems that did not stop decoding, or the reason it stopped, for the bridge log.
    /// No entry carries database content.
    pub problems: Vec<String>,
}

/// Prepares the F3 setup for the inputs. `upload` collects the modem's database upload when no
/// cached index matches. Every database problem gives a setup with decoding off.
#[allow(
    dead_code,
    reason = "called by the Configure handler, which the IPC task adds"
)]
pub(crate) fn prepare(inputs: &F3Inputs<'_>, upload: &mut dyn Qsr4Upload) -> F3Setup {
    let mut attempts = Vec::new();
    let mut problems = Vec::new();
    let modem_known = inputs
        .modem_ext_build_id
        .is_some_and(|modem| !normalize_build_id(modem).is_empty());
    let outcome = if !modem_known {
        problems.push(String::from("the modem build ID could not be read"));
        Err(RawReason::ModemBuildUnknown)
    } else if !build_ids_match(inputs.modem_ext_build_id, inputs.profile_ext_build_id) {
        problems.push(String::from("modem build does not match the profile"));
        Err(RawReason::QdbMismatch)
    } else {
        find_databases(inputs, upload, &mut attempts, &mut problems)
    };
    let (set, raw_reason) = match outcome {
        Ok(set) => (Some(Arc::new(set)), None),
        Err(reason) => (None, Some(reason)),
    };
    let build_info = ModemBuildInfo {
        ext_build_id: normalize_build_id(inputs.modem_ext_build_id.unwrap_or_default()).to_owned(),
        baseband_version: inputs.baseband_version.to_owned(),
        qdb_sha256: inputs
            .expected
            .first()
            .map(|expected| expected.sha256.to_vec())
            .unwrap_or_default(),
        qdb_matched: set.is_some(),
        f3_map_id: inputs.f3_map_id.to_owned(),
        qdbs: qdb_digests(set.as_deref()),
    };
    F3Setup {
        set,
        raw_reason,
        build_info,
        attempts,
        problems,
    }
}

/// One digest for each loaded database, in set order, keyed by its image GUID (text byte order,
/// as in the qdb header). Empty when no database is loaded (decoding is off).
fn qdb_digests(set: Option<&QdbSet>) -> Vec<QdbDigest> {
    set.map(|loaded| {
        loaded
            .iter()
            .map(|index| QdbDigest {
                guid: index.guid().0.to_vec(),
                sha256: index.sha256().to_vec(),
            })
            .collect()
    })
    .unwrap_or_default()
}

/// Finds the databases. Fails when the profile names none or the main database is missing.
fn find_databases(
    inputs: &F3Inputs<'_>,
    upload: &mut dyn Qsr4Upload,
    attempts: &mut Vec<Attempt>,
    problems: &mut Vec<String>,
) -> Result<QdbSet, RawReason> {
    let Some(main) = inputs.expected.first() else {
        problems.push(String::from("the profile names no message database"));
        return Err(RawReason::QdbUnavailable);
    };
    let plan = AcquirePlan {
        cache_dir: inputs.cache_dir,
        expected: inputs.expected,
        partition_paths: inputs.partition_paths,
    };
    match acquire(&plan, upload) {
        Ok(acquired) => {
            attempts.extend(acquired.attempts);
            for (guid, error) in &acquired.cache_write_errors {
                problems.push(format!("message database {guid}: cache write failed: {error}"));
            }
            for guid in &acquired.unverified {
                problems.push(format!("message database {guid} is not in the profile"));
            }
            for selector in &acquired.ambiguous_selectors {
                problems.push(format!("selector {selector:02x?} names more than one database"));
            }
            for missing in &acquired.missing {
                problems.push(match missing.guid {
                    Some(guid) => format!("message database {guid} was not found"),
                    None => String::from("a message database was not found"),
                });
            }
            if acquired.missing.contains(main) {
                return Err(RawReason::QdbUnavailable);
            }
            Ok(acquired.set)
        }
        Err(error) => {
            problems.push(format!("message databases: {error}"));
            if let QdbError::NoMatchingQdb { attempts: tried } = error {
                attempts.extend(tried);
            }
            Err(RawReason::QdbUnavailable)
        }
    }
}

/// True when the modem build ID equals the profile build ID. Surrounding white space and NUL
/// padding are ignored. An unknown or empty build ID never matches.
pub(crate) fn build_ids_match(modem: Option<&str>, profile: &str) -> bool {
    let Some(modem) = modem else {
        return false;
    };
    let modem = normalize_build_id(modem);
    !modem.is_empty() && modem == normalize_build_id(profile)
}

/// A build ID without surrounding white space and NUL padding.
fn normalize_build_id(id: &str) -> &str {
    id.trim_matches(|c: char| c.is_whitespace() || c == '\0')
}

/// The F3 part of the decoder statistics for the health report. The F3 map counts unmatched
/// lines, so `f3_unmatched` stays zero here. Counters above `u32::MAX` saturate.
#[allow(
    dead_code,
    reason = "called by the health report, which the health task adds"
)]
pub(crate) fn decoder_stats(stats: &DecodeStats, window_ms: u32) -> DecoderStats {
    DecoderStats {
        window_ms,
        f3_total: saturate(stats.f3_total()),
        f3_unmatched: 0,
        f3_stripped: saturate(stats.f3_stripped()),
        meta_total: 0,
    }
}

fn saturate(value: u64) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
}

#[cfg(test)]
mod tests {
    use super::*;

    use nj_f3::decode::TypeStats;
    use nj_f3::qdb::{QdbGuid, QdbIndex, UploadedQdb};

    /// An upload source that has nothing and counts how often it was asked.
    struct EmptyUpload {
        calls: usize,
    }

    impl Qsr4Upload for EmptyUpload {
        fn collect(&mut self) -> Result<Vec<UploadedQdb>, QdbError> {
            self.calls = self.calls.saturating_add(1);
            Ok(Vec::new())
        }
    }

    fn inputs<'a>(modem: Option<&'a str>, expected: &'a [ExpectedQdb]) -> F3Inputs<'a> {
        F3Inputs {
            modem_ext_build_id: modem,
            profile_ext_build_id: "MPSS.DE.7.0-02698",
            expected,
            cache_dir: Path::new("nightjar-test-missing-cache-dir"),
            partition_paths: &[],
            baseband_version: "baseband",
            f3_map_id: "map-1",
        }
    }

    fn expected(byte: u8) -> ExpectedQdb {
        ExpectedQdb {
            guid: None,
            sha256: [byte; 32],
        }
    }

    /// The synthetic main database text of the F3 decoder tests.
    const MAIN_TEXT: &[u8] = include_bytes!("../../../nj-f3/tests/decode/golden/main.qdb.txt");
    const MAIN_GUID: &str = "8832e367-ca1d-7400-0bd0-3e2fc76d6172";
    const OTHER_GUID: &str = "00000000-0000-4000-8000-00000000abcd";

    #[test]
    fn digests_list_each_loaded_database() -> Result<(), Box<dyn std::error::Error>> {
        assert!(qdb_digests(None).is_empty());

        let main_guid = QdbGuid::parse(MAIN_GUID)?;
        let other_guid = QdbGuid::parse(OTHER_GUID)?;
        let other_text = String::from_utf8(MAIN_TEXT.to_vec())?.replace(MAIN_GUID, OTHER_GUID);
        let set = QdbSet::new(vec![
            QdbIndex::from_text(main_guid, [1; 32], MAIN_TEXT.to_vec())?,
            QdbIndex::from_text(other_guid, [2; 32], other_text.into_bytes())?,
        ])?;

        let digests = qdb_digests(Some(&set));
        assert_eq!(digests.len(), 2);
        // GUID bytes in text order: 8832e367-... starts with 0x88, 0x32.
        assert_eq!(digests[0].guid, main_guid.0.to_vec());
        assert_eq!(digests[0].guid.get(..2), Some(&[0x88, 0x32][..]));
        assert_eq!(digests[0].sha256, vec![1u8; 32]);
        assert_eq!(digests[1].guid, other_guid.0.to_vec());
        assert_eq!(digests[1].sha256, vec![2u8; 32]);
        Ok(())
    }

    #[test]
    fn registers_the_f3_decoder_for_the_diag_transports() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        let names: Vec<(&str, &[&str])> = registry
            .decoders()
            .iter()
            .map(|entry| (entry.name, entry.transports))
            .collect();
        assert_eq!(names, vec![("f3", F3_TRANSPORTS)]);
    }

    #[test]
    fn build_ids_compare_without_padding() {
        assert!(build_ids_match(Some(" MPSS.DE.7.0\0\0"), "MPSS.DE.7.0"));
        assert!(!build_ids_match(Some("MPSS.DE.7.1"), "MPSS.DE.7.0"));
        assert!(!build_ids_match(Some(""), ""));
        assert!(!build_ids_match(None, "MPSS.DE.7.0"));
        assert!(!build_ids_match(Some("mpss.de.7.0"), "MPSS.DE.7.0"));
    }

    #[test]
    fn build_mismatch_switches_decoding_off_without_looking_for_a_database() {
        let wanted = [expected(7)];
        let mut upload = EmptyUpload { calls: 0 };
        let setup = prepare(&inputs(Some("OTHER-BUILD"), &wanted), &mut upload);
        assert_eq!(setup.raw_reason, Some(RawReason::QdbMismatch));
        assert!(setup.set.is_none());
        assert!(!setup.build_info.qdb_matched);
        assert_eq!(setup.build_info.ext_build_id, "OTHER-BUILD");
        assert_eq!(setup.build_info.qdb_sha256, vec![7u8; 32]);
        assert_eq!(setup.build_info.f3_map_id, "map-1");
        // No database is loaded, so there is no per-database digest.
        assert!(setup.build_info.qdbs.is_empty());
        assert_eq!(upload.calls, 0);
        assert!(setup.attempts.is_empty());
    }

    #[test]
    fn unknown_modem_build_is_not_a_mismatch() {
        let wanted = [expected(7)];
        for modem in [None, Some(""), Some(" \0\0")] {
            let mut upload = EmptyUpload { calls: 0 };
            let setup = prepare(&inputs(modem, &wanted), &mut upload);
            assert_eq!(setup.raw_reason, Some(RawReason::ModemBuildUnknown));
            assert_ne!(setup.raw_reason, Some(RawReason::QdbMismatch));
            assert!(setup.set.is_none());
            assert!(!setup.build_info.qdb_matched);
            assert_eq!(upload.calls, 0);
        }
    }

    #[test]
    fn missing_main_database_keeps_raw_hashes() {
        let wanted = [expected(7)];
        let mut upload = EmptyUpload { calls: 0 };
        let setup = prepare(&inputs(Some("MPSS.DE.7.0-02698"), &wanted), &mut upload);
        assert_eq!(setup.raw_reason, Some(RawReason::QdbUnavailable));
        assert!(!setup.build_info.qdb_matched);
        assert!(setup.build_info.qdbs.is_empty());
        assert_eq!(upload.calls, 1);
        assert!(!setup.attempts.is_empty());
        assert!(!setup.problems.is_empty());
    }

    #[test]
    fn profile_without_databases_keeps_raw_hashes() {
        let mut upload = EmptyUpload { calls: 0 };
        let setup = prepare(&inputs(Some("MPSS.DE.7.0-02698"), &[]), &mut upload);
        assert_eq!(setup.raw_reason, Some(RawReason::QdbUnavailable));
        assert!(setup.build_info.qdb_sha256.is_empty());
        assert_eq!(upload.calls, 0);
    }

    #[test]
    fn decoders_follow_the_installed_setup() -> Result<(), BridgeError> {
        // Before any install, and after a raw install, new decoders keep raw hashes.
        let decoder = make_decoder()?;
        assert_eq!(decoder.name(), "f3");
        let mut upload = EmptyUpload { calls: 0 };
        let setup = prepare(&inputs(Some("OTHER-BUILD"), &[expected(1)]), &mut upload);
        install(&setup);
        let mut decoder = make_decoder()?;
        let frame = nj_core::Frame::from_bytes(
            &[0x9D, 0xE5, 0, 3, 0x13, 0, 0, 0, 1, 0, 0, 0, 9, 0, 0, 0],
            5,
        )?;
        let mut out = Vec::new();
        assert_eq!(decoder.decode(&frame, &mut out)?, 1);
        assert_eq!(out.len(), 1);
        let texts: Vec<(u32, Option<&str>)> = out
            .iter()
            .filter_map(|record| match record {
                nj_core::Record::F3(record) => Some((record.hash, record.text.as_deref())),
                _ => None,
            })
            .collect();
        assert_eq!(texts, vec![(9, None)]);
        Ok(())
    }

    #[test]
    fn stats_saturate_into_the_health_report() {
        let stats = DecodeStats {
            compact: TypeStats {
                frames: u64::MAX,
                ..TypeStats::default()
            },
            mtrace: TypeStats {
                frames: 5,
                stripped: 4,
                ..TypeStats::default()
            },
            ..DecodeStats::default()
        };
        let report = decoder_stats(&stats, 5_000);
        assert_eq!(report.window_ms, 5_000);
        assert_eq!(report.f3_total, u32::MAX);
        assert_eq!(report.f3_stripped, 4);
        assert_eq!(report.f3_unmatched, 0);
    }
}
