//! The backup reader copies partitions read-only, writes a manifest that matches the bytes,
//! streams the files in 256 KiB pieces, and the gate trusts only a matching, verified manifest.

use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use nj_backup::manifest::MANIFEST_VERSION;
use std::time::Duration;

use nj_backup::{
    BackupError, CHUNK_LEN, ChunkReader, GateRefusal, MANIFEST_FILE, Manifest, Progress,
    ReaderConfig, check_folder, check_folder_with, check_manifest, check_manifest_with,
    hash_partition, hex, latest_valid, latest_valid_with, read_manifest, run_backup,
    run_backup_with_progress,
};
use sha2::{Digest, Sha256};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const BUILD: &str = "MPSS.DE.7.0-02698";
const TS: u64 = 1_763_600_000_000;
const SMALL_LEN: usize = 65_536;
/// Larger than one copy step (1 MiB) and not a multiple of the piece size: 1 MiB + 300 KiB + 7.
const FSG_LEN: usize = 1_355_783;
const READ_ONLY_HEAD: &str = "pub fn open_read_only(path: &Path) -> io::Result<File> {";

/// Fake partitions as regular files, and a backup root, in a folder of this test only.
struct Fixture {
    root: PathBuf,
    config: ReaderConfig,
}

/// Bytes that differ per partition and per offset.
fn content(seed: u8, len: usize) -> Vec<u8> {
    (0..len)
        .map(|i| seed.wrapping_add(u8::try_from(i.checked_rem(251).unwrap_or(0)).unwrap_or(0)))
        .collect()
}

impl Fixture {
    fn new(name: &str) -> Result<Self, std::io::Error> {
        let root = PathBuf::from(env!("CARGO_TARGET_TMPDIR"))
            .join("nj-backup")
            .join(name);
        // Start from an empty tree. The folder belongs to this test only.
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("by-name"))?;
        let config = ReaderConfig {
            by_name_dir: root.join("by-name"),
            backup_root: root.join("backup"),
            require_block_device: false,
            check_free_space: true,
        };
        Ok(Self { root, config })
    }

    /// A read-only fake partition.
    fn partition(&self, name: &str, bytes: &[u8]) -> Result<PathBuf, std::io::Error> {
        let path = self.config.by_name_dir.join(name);
        fs::write(&path, bytes)?;
        fs::set_permissions(&path, fs::Permissions::from_mode(0o444))?;
        Ok(path)
    }

    fn standard(&self) -> Result<(), std::io::Error> {
        self.partition("modemst1", &content(1, SMALL_LEN))?;
        self.partition("modemst2", &content(2, SMALL_LEN))?;
        self.partition("fsg", &content(3, FSG_LEN))?;
        Ok(())
    }

    fn path(&self) -> &Path {
        &self.root
    }
}

fn names(list: &[&str]) -> Vec<String> {
    list.iter().map(|n| (*n).to_owned()).collect()
}

fn sha(bytes: &[u8]) -> [u8; 32] {
    Sha256::digest(bytes).into()
}

#[test]
fn backup_copies_hashes_and_writes_the_manifest() -> TestResult {
    let fx = Fixture::new("copy")?;
    fx.standard()?;
    let list = names(&["modemst1", "modemst2", "fsg"]);
    let outcome = run_backup(&fx.config, &list, " MPSS.DE.7.0-02698\0\0", TS)?;
    assert_eq!(outcome.dir, fx.config.backup_root.join(TS.to_string()));
    assert_eq!(outcome.manifest.version, MANIFEST_VERSION);
    assert_eq!(outcome.manifest.modem_build, BUILD);
    assert_eq!(outcome.manifest.ts_unix_ms, TS);
    for name in &list {
        let source = fs::read(fx.config.by_name_dir.join(name))?;
        let copy = fs::read(outcome.dir.join(format!("{name}.img")))?;
        assert_eq!(copy, source, "{name}");
        let entry = outcome.manifest.entry(name).ok_or("missing entry")?;
        assert_eq!(entry.sha256, sha(&source), "{name}");
        assert_eq!(entry.size, u64::try_from(source.len())?);
        assert!(entry.verified);
        assert!(!outcome.dir.join(format!("{name}.img.part")).exists());
    }
    // The stored manifest is the returned one, and no temporary file stays.
    assert_eq!(read_manifest(&outcome.dir)?, outcome.manifest);
    assert!(!outcome.dir.join(format!("{MANIFEST_FILE}.tmp")).exists());
    let text = fs::read_to_string(outcome.dir.join(MANIFEST_FILE))?;
    let first = outcome.manifest.partitions.first().ok_or("no partitions")?;
    assert!(text.contains(&hex(&first.sha256)));
    Ok(())
}

#[test]
fn sources_are_read_only_and_unchanged() -> TestResult {
    let fx = Fixture::new("readonly")?;
    fx.standard()?;
    let before = fs::read(fx.config.by_name_dir.join("fsg"))?;
    run_backup(&fx.config, &names(&["fsg"]), BUILD, TS)?;
    assert_eq!(fs::read(fx.config.by_name_dir.join("fsg"))?, before);
    let mode = fs::metadata(fx.config.by_name_dir.join("fsg"))?
        .permissions()
        .mode();
    assert_eq!(mode & 0o777, 0o444);
    Ok(())
}

#[test]
fn no_code_path_opens_a_source_for_writing() {
    // Every file opened for writing is a new file (create_new), so an existing device node can
    // never be opened for writing. Sources open only through open_read_only (File::open).
    let sources = [
        include_str!("../src/reader.rs"),
        include_str!("../src/chunk.rs"),
        include_str!("../src/gate.rs"),
        include_str!("../src/manifest.rs"),
        include_str!("../src/lib.rs"),
        include_str!("../src/json.rs"),
    ];
    for text in sources {
        for (at, _) in text.match_indices(".write(true)") {
            let window: String = text[at..].chars().take(80).collect();
            assert!(window.contains(".create_new(true)"), "{window}");
        }
        for banned in [
            ".append(true)",
            ".truncate(true)",
            "set_len(",
            "O_RDWR",
            "O_WRONLY",
        ] {
            assert!(!text.contains(banned), "{banned}");
        }
    }
    let reader = include_str!("../src/reader.rs");
    let mut lines = reader
        .lines()
        .skip_while(|line| line.trim() != READ_ONLY_HEAD);
    assert!(lines.next().is_some(), "open_read_only is missing");
    assert_eq!(lines.next().map(str::trim), Some("File::open(path)"));
}

#[test]
fn bad_requests_are_refused_before_any_copy() -> TestResult {
    let fx = Fixture::new("refuse")?;
    fx.standard()?;
    let cases: [(Vec<String>, &str); 4] = [
        (Vec::new(), "empty"),
        (names(&["../modemst1"]), "bad name"),
        (names(&["fsg", "fsg"]), "duplicate"),
        (names(&["modemst1", "absent"]), "missing"),
    ];
    for (list, label) in cases {
        assert!(run_backup(&fx.config, &list, BUILD, TS).is_err(), "{label}");
    }
    // Nothing was copied: no backup folder was made.
    assert!(!fx.config.backup_root.join(TS.to_string()).exists());
    let too_many: Vec<String> = (0..40).map(|i| format!("p{i}")).collect();
    assert!(matches!(
        run_backup(&fx.config, &too_many, BUILD, TS),
        Err(BackupError::TooManyPartitions)
    ));
    let mut strict = fx.config.clone();
    strict.require_block_device = true;
    assert!(matches!(
        run_backup(&strict, &names(&["fsg"]), BUILD, TS),
        Err(BackupError::NotBlockDevice)
    ));
    Ok(())
}

#[test]
fn a_taken_folder_name_gets_a_number() -> TestResult {
    let fx = Fixture::new("taken")?;
    fx.standard()?;
    let first = run_backup(&fx.config, &names(&["fsg"]), BUILD, TS)?;
    let second = run_backup(&fx.config, &names(&["fsg"]), BUILD, TS)?;
    assert_ne!(first.dir, second.dir);
    assert_eq!(second.dir, fx.config.backup_root.join(format!("{TS}-1")));
    Ok(())
}

#[test]
fn chunks_are_256_kib_and_end_with_a_checked_hash() -> TestResult {
    let fx = Fixture::new("chunks")?;
    fx.standard()?;
    let outcome = run_backup(&fx.config, &names(&["fsg"]), BUILD, TS)?;
    let source = fs::read(fx.config.by_name_dir.join("fsg"))?;
    let mut reader = ChunkReader::open(&outcome.dir, "fsg")?;
    let expected_count = u64::try_from(source.len().div_ceil(CHUNK_LEN))?;
    assert_eq!(reader.chunk_count(), expected_count);
    let mut joined = Vec::new();
    let mut count = 0u64;
    while let Some(chunk) = reader.next_chunk()? {
        assert_eq!(chunk.index, count);
        assert_eq!(chunk.offset, u64::try_from(joined.len())?);
        assert!(chunk.data.len() <= CHUNK_LEN);
        assert_eq!(chunk.file_sha256, sha(&source));
        assert_eq!(chunk.last, count.saturating_add(1) == expected_count);
        joined.extend_from_slice(&chunk.data);
        count = count.saturating_add(1);
    }
    assert_eq!(count, expected_count);
    assert_eq!(joined, source);
    assert_eq!(reader.next_chunk()?, None);
    Ok(())
}

#[test]
fn a_changed_file_never_gives_a_clean_last_chunk() -> TestResult {
    let fx = Fixture::new("tamper")?;
    fx.standard()?;
    let outcome = run_backup(&fx.config, &names(&["fsg", "modemst1"]), BUILD, TS)?;
    // Same size, one byte changed.
    let path = outcome.dir.join("fsg.img");
    let mut bytes = fs::read(&path)?;
    if let Some(byte) = bytes.last_mut() {
        *byte ^= 0xff;
    }
    fs::write(&path, &bytes)?;
    let mut reader = ChunkReader::open(&outcome.dir, "fsg")?;
    let mut result = Ok(None);
    for _ in 0..16 {
        result = reader.next_chunk();
        if !matches!(result, Ok(Some(ref c)) if !c.last) {
            break;
        }
    }
    assert!(matches!(result, Err(BackupError::CopyMismatch)));

    // Another size is refused at open.
    let short = outcome.dir.join("modemst1.img");
    let mut data = fs::read(&short)?;
    data.pop();
    fs::write(&short, &data)?;
    assert!(matches!(
        ChunkReader::open(&outcome.dir, "modemst1"),
        Err(BackupError::SizeChanged)
    ));
    assert!(matches!(
        ChunkReader::open(&outcome.dir, "persist"),
        Err(BackupError::NotInManifest)
    ));
    assert!(matches!(
        ChunkReader::open(&outcome.dir, "../fsg"),
        Err(BackupError::BadPartitionName)
    ));
    Ok(())
}

#[test]
fn the_gate_needs_the_modem_fs_partitions_of_the_profile() -> TestResult {
    let fx = Fixture::new("gate_profile")?;
    fx.partition("fsg", &[1u8; 4096])?;
    fx.partition("efs_a", &[2u8; 4096])?;
    // The profile names `efs_a` as the modem file system partition.
    let outcome = run_backup(&fx.config, &names(&["fsg", "efs_a"]), BUILD, TS)?;
    let efs_a = names(&["efs_a"]);
    assert_eq!(
        check_manifest_with(&outcome.manifest, Some(BUILD), &efs_a),
        Ok(())
    );
    assert!(check_folder_with(&outcome.dir, Some(BUILD), &efs_a).is_ok());
    assert_eq!(
        latest_valid_with(&fx.config.backup_root, Some(BUILD), &efs_a).map(|(d, _)| d),
        Ok(outcome.dir.clone())
    );
    // The generic layout is not in this backup, so the generic check refuses it.
    assert_eq!(
        check_manifest(&outcome.manifest, Some(BUILD)),
        Err(GateRefusal::ModemstMissing)
    );
    // An empty list is never a pass.
    assert_eq!(
        check_manifest_with(&outcome.manifest, Some(BUILD), &[]),
        Err(GateRefusal::ModemstMissing)
    );
    Ok(())
}

#[test]
fn the_gate_trusts_only_a_matching_verified_manifest() -> TestResult {
    let fx = Fixture::new("gate")?;
    fx.standard()?;
    let outcome = run_backup(
        &fx.config,
        &names(&["modemst1", "modemst2", "fsg"]),
        BUILD,
        TS,
    )?;
    let manifest = outcome.manifest.clone();
    assert_eq!(
        check_manifest(&manifest, Some("MPSS.DE.7.0-02698 ")),
        Ok(())
    );
    assert_eq!(
        check_manifest(&manifest, None),
        Err(GateRefusal::ModemBuildUnknown)
    );
    assert_eq!(
        check_manifest(&manifest, Some("\0")),
        Err(GateRefusal::ModemBuildUnknown)
    );
    assert_eq!(
        check_manifest(&manifest, Some("MPSS.DE.7.0-99999")),
        Err(GateRefusal::BuildMismatch)
    );

    let mut unverified = manifest.clone();
    for entry in &mut unverified.partitions {
        entry.verified = false;
    }
    assert_eq!(
        check_manifest(&unverified, Some(BUILD)),
        Err(GateRefusal::ModemstUnverified)
    );
    let mut missing = manifest.clone();
    missing.partitions.retain(|e| e.partition != "modemst2");
    assert_eq!(
        check_manifest(&missing, Some(BUILD)),
        Err(GateRefusal::ModemstMissing)
    );
    let no_build = Manifest {
        modem_build: String::new(),
        ..manifest.clone()
    };
    assert_eq!(
        check_manifest(&no_build, Some(BUILD)),
        Err(GateRefusal::ManifestBuildMissing)
    );

    assert!(check_folder(&outcome.dir, Some(BUILD)).is_ok());
    // A backup without modemst cannot open the gate, and a newer valid one wins.
    let later = TS.saturating_add(1000);
    run_backup(&fx.config, &names(&["fsg"]), BUILD, later)?;
    let newest = run_backup(&fx.config, &names(&["modemst1", "modemst2"]), BUILD, later)?;
    let (dir, found) = latest_valid(&fx.config.backup_root, Some(BUILD))?;
    assert_eq!(dir, newest.dir);
    assert_eq!(found.ts_unix_ms, later);
    assert_eq!(
        latest_valid(&fx.config.backup_root, Some("other")).map(|(d, _)| d),
        Err(GateRefusal::NoValidBackup)
    );
    assert_eq!(
        latest_valid(&fx.path().join("absent"), Some(BUILD)).map(|(d, _)| d),
        Err(GateRefusal::NoValidBackup)
    );

    // A removed modemst file closes the gate for that folder.
    fs::remove_file(newest.dir.join("modemst2.img"))?;
    assert_eq!(
        check_folder(&newest.dir, Some(BUILD)).map(|m| m.ts_unix_ms),
        Err(GateRefusal::ModemstFileBad)
    );
    let (dir, _) = latest_valid(&fx.config.backup_root, Some(BUILD))?;
    assert_eq!(dir, outcome.dir);
    Ok(())
}

#[test]
fn the_gate_hashes_the_modemst_files_again() -> TestResult {
    let fx = Fixture::new("rehash")?;
    fx.standard()?;
    let list = names(&["modemst1", "modemst2"]);
    let older = run_backup(&fx.config, &list, BUILD, TS)?;
    let newer = run_backup(&fx.config, &list, BUILD, TS.saturating_add(1000))?;
    assert_eq!(
        latest_valid(&fx.config.backup_root, Some(BUILD))?.0,
        newer.dir
    );

    // Same size, one byte changed: the size check alone would pass.
    let path = newer.dir.join("modemst1.img");
    let mut bytes = fs::read(&path)?;
    if let Some(byte) = bytes.first_mut() {
        *byte ^= 0x01;
    }
    fs::write(&path, &bytes)?;
    assert_eq!(
        check_folder(&newer.dir, Some(BUILD)).map(|m| m.ts_unix_ms),
        Err(GateRefusal::ModemstFileBad)
    );
    // The search goes on to the older folder.
    assert_eq!(
        latest_valid(&fx.config.backup_root, Some(BUILD))?.0,
        older.dir
    );

    // A link in place of the file closes the gate, also when it points to good bytes.
    let link = older.dir.join("modemst2.img");
    let good = older.dir.join("modemst2.copy");
    fs::rename(&link, &good)?;
    std::os::unix::fs::symlink(&good, &link)?;
    assert_eq!(
        check_folder(&older.dir, Some(BUILD)).map(|m| m.ts_unix_ms),
        Err(GateRefusal::ModemstFileBad)
    );
    assert_eq!(
        latest_valid(&fx.config.backup_root, Some(BUILD)).map(|(d, _)| d),
        Err(GateRefusal::NoValidBackup)
    );
    Ok(())
}

#[test]
fn backup_folders_and_files_are_private() -> TestResult {
    let fx = Fixture::new("modes")?;
    fx.standard()?;
    // A root that exists with a wide mode is made private.
    fs::create_dir_all(&fx.config.backup_root)?;
    fs::set_permissions(&fx.config.backup_root, fs::Permissions::from_mode(0o755))?;
    let outcome = run_backup(
        &fx.config,
        &names(&["modemst1", "modemst2", "fsg"]),
        BUILD,
        TS,
    )?;
    let mode = |path: &Path| -> Result<u32, std::io::Error> {
        Ok(fs::metadata(path)?.permissions().mode() & 0o777)
    };
    assert_eq!(mode(&fx.config.backup_root)?, 0o700);
    assert_eq!(mode(&outcome.dir)?, 0o700);
    for file in ["modemst1.img", "modemst2.img", "fsg.img", MANIFEST_FILE] {
        assert_eq!(mode(&outcome.dir.join(file))?, 0o600, "{file}");
    }
    // Only the final files and the manifest stay in the folder.
    let mut left: Vec<String> = fs::read_dir(&outcome.dir)?
        .filter_map(Result::ok)
        .filter_map(|e| e.file_name().to_str().map(str::to_owned))
        .collect();
    left.sort();
    assert_eq!(
        left,
        ["fsg.img", MANIFEST_FILE, "modemst1.img", "modemst2.img"]
    );
    Ok(())
}

#[test]
fn backup_folders_sort_by_name_newest_first() -> TestResult {
    let fx = Fixture::new("order")?;
    fx.standard()?;
    let list = names(&["modemst1", "modemst2"]);
    // Folder 9 and folder 10: a text sort would put 9 first, the time sort puts 10 first.
    let nine = run_backup(&fx.config, &list, BUILD, 9)?;
    let ten = run_backup(&fx.config, &list, BUILD, 10)?;
    let ten_again = run_backup(&fx.config, &list, BUILD, 10)?;
    assert_eq!(ten_again.dir, fx.config.backup_root.join("10-1"));
    // A folder with another name never wins over a reader name.
    fs::create_dir_all(fx.config.backup_root.join("zzz"))?;
    assert_eq!(
        latest_valid(&fx.config.backup_root, Some(BUILD))?.0,
        ten_again.dir
    );
    fs::remove_file(ten_again.dir.join(MANIFEST_FILE))?;
    assert_eq!(
        latest_valid(&fx.config.backup_root, Some(BUILD))?.0,
        ten.dir
    );
    fs::remove_file(ten.dir.join(MANIFEST_FILE))?;
    assert_eq!(
        latest_valid(&fx.config.backup_root, Some(BUILD))?.0,
        nine.dir
    );
    Ok(())
}

#[test]
fn progress_counts_the_planned_work_and_ends_complete() -> TestResult {
    let fx = Fixture::new("progress")?;
    fx.standard()?;
    let progress = Progress::new(Duration::from_secs(60), 1);
    run_backup_with_progress(
        &fx.config,
        &names(&["fsg", "modemst1"]),
        BUILD,
        TS,
        &progress,
    )?;
    let seen = progress.snapshot();
    assert_eq!(seen.total_partitions, 2);
    assert_eq!(seen.done_partitions, 2);
    // Each partition: the copy and its check.
    let fsg = u64::try_from(FSG_LEN)?.saturating_mul(2);
    let modemst = u64::try_from(SMALL_LEN)?.saturating_mul(2);
    let planned = fsg.saturating_add(modemst);
    assert_eq!(seen.total_bytes, planned);
    assert_eq!(seen.done_bytes, planned);
    assert_eq!(
        seen.limit_ms,
        planned.saturating_mul(1000).saturating_add(60_000)
    );
    Ok(())
}

#[test]
fn the_observer_hears_the_plan_each_partition_and_the_byte_steps() -> TestResult {
    let fx = Fixture::new("observer")?;
    fx.standard()?;
    let calls = std::sync::Arc::new(std::sync::atomic::AtomicU64::new(0));
    let counter = std::sync::Arc::clone(&calls);
    let progress =
        Progress::new(Duration::from_secs(60), 1).with_observer(std::sync::Arc::new(move || {
            counter.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        }));

    run_backup_with_progress(
        &fx.config,
        &names(&["fsg", "modemst1"]),
        BUILD,
        TS,
        &progress,
    )?;

    // One call for the plan and one for each of the two partitions, at least. The byte steps
    // (one per 5 percent) add more, and never more than 20 for the whole run.
    let heard = calls.load(std::sync::atomic::Ordering::SeqCst);
    assert!(heard >= 3, "heard {heard} calls");
    assert!(
        heard <= 3 + 100 / nj_backup::NOTIFY_PERCENT_STEP,
        "heard {heard} calls"
    );
    Ok(())
}

#[test]
fn a_run_without_an_observer_works_as_before() -> TestResult {
    let fx = Fixture::new("no-observer")?;
    fx.standard()?;
    let progress = Progress::unlimited();

    run_backup_with_progress(&fx.config, &names(&["fsg"]), BUILD, TS, &progress)?;

    assert_eq!(progress.snapshot().done_partitions, 1);
    Ok(())
}

#[test]
fn the_time_limit_scales_with_the_size() {
    // 10 MiB/s: 100 MiB of work adds 10 s to the 60 s base.
    let progress = Progress::new(Duration::from_secs(60), 10_485_760);
    assert_eq!(progress.limit_for(0), 60_000);
    assert_eq!(progress.limit_for(104_857_600), 70_000);
    assert_eq!(Progress::unlimited().limit_for(u64::MAX), 0);
}

#[test]
fn a_run_past_its_time_limit_stops_without_a_manifest() -> TestResult {
    let fx = Fixture::new("timeout")?;
    fx.standard()?;
    // A 1 ms base and a very high rate give a 1 ms limit, which passes before the first read.
    let progress = Progress::new(Duration::from_millis(1), u64::MAX);
    std::thread::sleep(Duration::from_millis(5));
    let result = run_backup_with_progress(&fx.config, &names(&["fsg"]), BUILD, TS, &progress);
    assert!(matches!(result, Err(BackupError::TimedOut)));
    assert!(read_manifest(&fx.config.backup_root.join(TS.to_string())).is_err());
    assert_eq!(progress.snapshot().limit_ms, 1);
    Ok(())
}

#[test]
fn a_partition_hash_reads_the_live_partition() -> TestResult {
    let fx = Fixture::new("hash")?;
    fx.standard()?;
    let (size, digest) = hash_partition(&fx.config, "fsg")?;
    assert_eq!(size, u64::try_from(FSG_LEN)?);
    assert_eq!(digest, sha(&content(3, FSG_LEN)));
    assert!(matches!(
        hash_partition(&fx.config, "../fsg"),
        Err(BackupError::BadPartitionName)
    ));
    assert!(hash_partition(&fx.config, "absent").is_err());
    Ok(())
}
