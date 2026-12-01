//! Tests of the GNSS overlay writer, against a fake phone and a temporary state folder.

use std::cell::Cell;
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nj_proto::v1::module_request::Endpoint;
use nj_proto::v1::{ExtStatus, ModuleRequest, ModuleResult};
use nj_writer::efs2::{ExecEnv, RevertOutcome};
use nj_writer::gate::MutationKind;
use nj_writer::log::MutationLog;
use nj_writer::log::entry::{EntryState, Value};
use nj_writer::overlay::{
    ConfFile, ConfRole, MASTER_FLAG, OVERLAY_DIR, OverlayContext, OverlayPort, OverlayWriter,
    StockFailure,
};

/// One mutation log line: kind, state, previous value and new value.
type LogLine = (MutationKind, EntryState, Value, Value);

type TestResult = Result<(), Box<dyn std::error::Error>>;

/// A synthetic stock `gps.conf`.
const STOCK: &str = "# synthetic test file\nSUPL_HOST=supl.example.invalid\nSUPL_PORT=7275\n\
                     SUPL_MODE=3\nSUPL_ES=1\nUSE_EMERGENCY_PDN_FOR_EMERGENCY_SUPL=1\nCP_MTLR_ES=0\n";
const FIRST: &str = "/vendor/etc/gps.conf";
const SECOND: &str = "/odm/etc/gps.conf";
const LABEL: &str = "u:object_r:vendor_configs_file:s0";

/// The phone files outside the state folder.
#[derive(Default)]
struct FakePhone {
    files: HashMap<String, Vec<u8>>,
    /// The mount state per path. A missing path is not mounted; `None` means unreadable.
    mounted: Option<HashMap<String, bool>>,
    reads: Cell<u32>,
}

impl FakePhone {
    fn with_stock(path: &str) -> Self {
        let mut phone = Self {
            mounted: Some(HashMap::new()),
            ..Self::default()
        };
        phone
            .files
            .insert(path.to_owned(), STOCK.as_bytes().to_vec());
        phone
    }
}

impl OverlayPort for FakePhone {
    fn is_file(&mut self, path: &str) -> bool {
        self.files.contains_key(path)
    }

    fn read(&mut self, path: &str, max: usize) -> Result<Vec<u8>, StockFailure> {
        self.reads.set(self.reads.get().saturating_add(1));
        let bytes = self.files.get(path).ok_or(StockFailure::Unreadable)?;
        if bytes.len() > max {
            return Err(StockFailure::TooLarge);
        }
        Ok(bytes.clone())
    }

    fn is_mounted(&mut self, path: &str) -> Option<bool> {
        self.mounted
            .as_ref()
            .map(|m| m.get(path).copied().unwrap_or(false))
    }
}

struct Env {
    now: Cell<u64>,
}

impl Env {
    fn new() -> Self {
        Self {
            now: Cell::new(1_000),
        }
    }
}

impl ExecEnv for Env {
    fn now_ns(&self) -> u64 {
        let now = self.now.get();
        self.now.set(now.saturating_add(1));
        now
    }
}

fn temp_state_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR")).join(format!(
        "nj-writer-overlay-{tag}-{}-{n}",
        std::process::id()
    ));
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

fn files() -> Vec<ConfFile> {
    vec![
        ConfFile {
            path: FIRST.to_owned(),
            role: ConfRole::HalGps,
            selinux_label: Some(LABEL.to_owned()),
        },
        ConfFile {
            path: SECOND.to_owned(),
            role: ConfRole::HalGps,
            selinux_label: Some(LABEL.to_owned()),
        },
        ConfFile {
            path: "/vendor/etc/izat.conf".to_owned(),
            role: ConfRole::HalIzat,
            selinux_label: None,
        },
    ]
}

fn request(txn: u64, name: &str, pairs: &[(&str, &str)]) -> ModuleRequest {
    ModuleRequest {
        request_id: 7,
        version: 1,
        txn_id: txn,
        endpoint: Endpoint::Overlay as i32,
        name: name.to_owned(),
        values: pairs
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect(),
    }
}

fn policy_request(txn: u64) -> ModuleRequest {
    request(txn, "gps_conf", &[("SUPL_HOST", ""), ("SUPL_MODE", "0")])
}

fn status(result: &ModuleResult) -> Option<ExtStatus> {
    ExtStatus::try_from(result.status).ok()
}

struct Case {
    dir: PathBuf,
    writer: OverlayWriter<FakePhone>,
    log: MutationLog,
    files: Vec<ConfFile>,
}

impl Case {
    fn new(tag: &str, phone: FakePhone) -> Result<Self, Box<dyn std::error::Error>> {
        let dir = temp_state_dir(tag)?;
        let log = MutationLog::open(&dir)?;
        Ok(Self {
            writer: OverlayWriter::new(phone, &dir),
            dir,
            log,
            files: files(),
        })
    }

    fn run(&mut self, req: &ModuleRequest, env: &Env) -> ModuleResult {
        let ctx = OverlayContext {
            files: &self.files,
            module_present: true,
        };
        self.writer.execute(req, &ctx, &mut self.log, env)
    }

    fn overlay(&self, name: &str) -> PathBuf {
        self.dir.join(OVERLAY_DIR).join(name)
    }

    fn lines(&self) -> Result<Vec<LogLine>, Box<dyn std::error::Error>> {
        let scan = self.log.scan()?;
        Ok(scan
            .entries
            .iter()
            .map(|e| (e.kind, e.state, e.prev.clone(), e.new.clone()))
            .collect())
    }
}

fn expected_overlay() -> String {
    STOCK
        .replace("SUPL_HOST=supl.example.invalid", "SUPL_HOST=")
        .replace("SUPL_MODE=3", "SUPL_MODE=0")
}

#[test]
fn a_set_writes_the_overlay_from_the_stock_file_and_logs_the_prior_state() -> TestResult {
    let mut case = Case::new("set", FakePhone::with_stock(SECOND))?;
    let env = Env::new();

    let result = case.run(&policy_request(42), &env);

    assert_eq!(
        status(&result),
        Some(ExtStatus::Ok),
        "{}",
        result.error_code
    );
    assert_eq!(result.request_id, 7);
    let expected = expected_overlay();
    assert_eq!(fs::read_to_string(case.overlay("gps.conf"))?, expected);
    // The first profile file does not exist on this phone: the second is the target.
    assert_eq!(
        fs::read_to_string(case.overlay("gps.conf.target"))?,
        format!("{SECOND}\n{LABEL}\n")
    );
    assert_eq!(fs::read_to_string(case.overlay("gps.conf.stock"))?, STOCK);
    assert!(case.overlay("gps.conf.enabled").is_file());
    assert!(case.overlay(MASTER_FLAG).is_file());
    // The lines of keys that the request does not edit are the stock lines.
    assert!(expected.contains("SUPL_ES=1\nUSE_EMERGENCY_PDN_FOR_EMERGENCY_SUPL=1\n"));
    let want: BTreeMap<String, String> = [
        ("SUPL_HOST", ""),
        ("SUPL_MODE", "0"),
        ("enabled", "true"),
        ("applies", "reboot"),
    ]
    .iter()
    .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
    .collect();
    assert_eq!(result.readback, want);
    let new = Value::Bytes(expected.into_bytes());
    assert_eq!(
        case.lines()?,
        vec![
            (
                MutationKind::Overlay,
                EntryState::Pending,
                Value::Absent,
                new.clone()
            ),
            (
                MutationKind::Overlay,
                EntryState::Verified,
                Value::Absent,
                new
            ),
        ]
    );
    Ok(())
}

#[test]
fn the_same_set_again_writes_nothing_new() -> TestResult {
    let mut case = Case::new("again", FakePhone::with_stock(FIRST))?;
    let env = Env::new();
    case.run(&policy_request(42), &env);

    let again = case.run(&policy_request(43), &env);

    assert_eq!(status(&again), Some(ExtStatus::Ok));
    assert_eq!(case.lines()?.len(), 2, "no new mutation log line");
    Ok(())
}

#[test]
fn bad_requests_are_refused_with_a_precise_code() -> TestResult {
    let cases: Vec<(ModuleRequest, ExtStatus, &str)> = vec![
        (policy_request(0), ExtStatus::Refused, "no_txn"),
        (
            request(42, "gps_conf", &[("SUPL_ES", "0")]),
            ExtStatus::Refused,
            "key_not_allowed",
        ),
        (
            request(42, "gps_conf", &[("LPP_PROFILE", "0")]),
            ExtStatus::Refused,
            "key_not_allowed",
        ),
        (
            request(42, "gps_conf", &[("SUPL_HOST", "a\nSUPL_ES=0")]),
            ExtStatus::Refused,
            "bad_value",
        ),
        (
            request(42, "hosts", &[("SUPL_HOST", "")]),
            ExtStatus::Refused,
            "unknown_overlay",
        ),
        (
            request(42, "izat_conf", &[("SUPL_HOST", "")]),
            ExtStatus::NotFound,
            "target_not_found",
        ),
    ];
    for (req, want_status, want_code) in cases {
        let mut case = Case::new("bad", FakePhone::with_stock(FIRST))?;
        let env = Env::new();
        let result = case.run(&req, &env);
        assert_eq!(status(&result), Some(want_status), "{want_code}");
        assert_eq!(result.error_code, want_code);
        assert!(case.lines()?.is_empty(), "{want_code}");
    }

    let mut wrong_endpoint = policy_request(42);
    wrong_endpoint.endpoint = Endpoint::Action as i32;
    let mut case = Case::new("endpoint", FakePhone::with_stock(FIRST))?;
    let result = case.run(&wrong_endpoint, &Env::new());
    assert_eq!(result.error_code, "not_overlay");

    let many: Vec<(String, String)> = (0..17).map(|i| (format!("K{i}"), String::new())).collect();
    let mut too_many = policy_request(42);
    too_many.values = many.into_iter().collect();
    let result = case.run(&too_many, &Env::new());
    assert_eq!(result.error_code, "too_many_values");
    Ok(())
}

#[test]
fn without_the_boot_module_nothing_is_written() -> TestResult {
    let mut case = Case::new("no-module", FakePhone::with_stock(FIRST))?;
    let ctx = OverlayContext {
        files: &case.files,
        module_present: false,
    };
    let env = Env::new();
    let result = case
        .writer
        .execute(&policy_request(42), &ctx, &mut case.log, &env);
    assert_eq!(status(&result), Some(ExtStatus::Unsupported));
    assert_eq!(result.error_code, "no_module");
    assert!(!result.module_present);
    assert!(!case.dir.join(OVERLAY_DIR).exists());
    Ok(())
}

#[test]
fn a_covered_target_uses_the_saved_stock_file() -> TestResult {
    let mut case = Case::new("covered", FakePhone::with_stock(FIRST))?;
    let env = Env::new();
    case.run(&policy_request(42), &env);
    // After the reboot the overlay covers the target: a read of the target gives the overlay.
    case.writer = OverlayWriter::new(
        FakePhone {
            files: HashMap::from([(FIRST.to_owned(), b"SUPL_MODE=0\n".to_vec())]),
            mounted: Some(HashMap::from([(FIRST.to_owned(), true)])),
            reads: Cell::new(0),
        },
        &case.dir,
    );

    let result = case.run(&request(43, "gps_conf", &[("SUPL_MODE", "1")]), &env);

    assert_eq!(
        status(&result),
        Some(ExtStatus::Ok),
        "{}",
        result.error_code
    );
    assert_eq!(
        case.writer.port().reads.get(),
        0,
        "the covered target is not read"
    );
    assert_eq!(
        fs::read_to_string(case.overlay("gps.conf"))?,
        STOCK.replace("SUPL_MODE=3", "SUPL_MODE=1")
    );
    Ok(())
}

#[test]
fn an_unknown_mount_state_or_a_missing_saved_stock_writes_nothing() -> TestResult {
    let mut unknown = FakePhone::with_stock(FIRST);
    unknown.mounted = None;
    let mut case = Case::new("mount-unknown", unknown)?;
    let env = Env::new();
    let result = case.run(&policy_request(42), &env);
    assert_eq!(result.error_code, "mount_state_unknown");
    assert!(case.lines()?.is_empty());

    let mut covered = FakePhone::with_stock(FIRST);
    covered.mounted = Some(HashMap::from([(FIRST.to_owned(), true)]));
    let mut case = Case::new("no-stock", covered)?;
    let result = case.run(&policy_request(42), &env);
    assert_eq!(result.error_code, "stock_unknown");
    assert!(case.lines()?.is_empty());
    Ok(())
}

#[test]
fn a_stock_file_over_the_limit_is_too_large() -> TestResult {
    let mut phone = FakePhone::with_stock(FIRST);
    phone.files.insert(FIRST.to_owned(), vec![b'#'; 70_000]);
    let mut case = Case::new("big", phone)?;
    let result = case.run(&policy_request(42), &Env::new());
    assert_eq!(status(&result), Some(ExtStatus::TooLarge));
    assert!(case.lines()?.is_empty());
    Ok(())
}

#[test]
fn a_clear_with_an_unreadable_overlay_state_runs_and_reports_unsaved() -> TestResult {
    let mut case = Case::new("clear-unreadable", FakePhone::with_stock(FIRST))?;
    case.run(&policy_request(42), &Env::new());
    // The content path holds a folder now, so the content cannot be read.
    fs::remove_file(case.overlay("gps.conf"))?;
    fs::create_dir(case.overlay("gps.conf"))?;
    let lines_before = case.lines()?.len();

    let result = case.run(&request(43, "gps_conf", &[]), &Env::new());

    assert_eq!(
        status(&result),
        Some(ExtStatus::Ok),
        "{}",
        result.error_code
    );
    assert_eq!(
        result
            .readback
            .get("old_value_not_saved")
            .map(String::as_str),
        Some("yes")
    );
    assert!(!case.overlay("gps.conf.enabled").exists());
    assert_eq!(case.lines()?.len(), lines_before, "no old value, no entry");
    Ok(())
}

#[test]
fn a_clear_removes_the_flags() -> TestResult {
    let mut case = Case::new("clear", FakePhone::with_stock(FIRST))?;
    case.run(&policy_request(42), &Env::new());
    let env = Env::new();

    let result = case.run(&request(43, "gps_conf", &[]), &env);

    assert_eq!(
        status(&result),
        Some(ExtStatus::Ok),
        "{}",
        result.error_code
    );
    assert_eq!(
        result.readback.get("enabled").map(String::as_str),
        Some("false")
    );
    assert_eq!(
        result.readback.get("applies").map(String::as_str),
        Some("reboot")
    );
    assert!(!case.overlay("gps.conf.enabled").exists());
    assert!(!case.overlay(MASTER_FLAG).exists());
    // The overlay files stay for a later set.
    assert!(case.overlay("gps.conf.stock").is_file());
    let lines = case.lines()?;
    assert_eq!(lines.len(), 4);
    assert_eq!(
        lines.last().map(|l| (l.1, l.3.clone())),
        Some((EntryState::Verified, Value::Absent))
    );

    let again = case.run(&request(44, "gps_conf", &[]), &env);
    assert_eq!(status(&again), Some(ExtStatus::Ok));
    assert_eq!(
        case.lines()?.len(),
        4,
        "a clear of a cleared overlay logs nothing"
    );
    Ok(())
}

#[test]
fn a_clear_keeps_the_master_flag_while_another_overlay_is_on() -> TestResult {
    let mut phone = FakePhone::with_stock(FIRST);
    phone.files.insert(
        "/vendor/etc/izat.conf".to_owned(),
        b"XTRA_SERVER_1=x.invalid\n".to_vec(),
    );
    let mut case = Case::new("two", phone)?;
    let env = Env::new();
    case.run(&policy_request(42), &env);
    case.run(&request(43, "izat_conf", &[("XTRA_SERVER_1", "")]), &env);

    case.run(&request(44, "gps_conf", &[]), &env);

    assert!(!case.overlay("gps.conf.enabled").exists());
    assert!(case.overlay("izat.conf.enabled").is_file());
    assert!(case.overlay(MASTER_FLAG).is_file());
    Ok(())
}

#[test]
fn a_revert_puts_back_the_prior_state() -> TestResult {
    let mut case = Case::new("revert", FakePhone::with_stock(FIRST))?;
    case.run(&policy_request(42), &Env::new());
    let env = Env::new();

    let outcome = case
        .writer
        .revert(42, "overlay:gps.conf", &mut case.log, &env);

    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert!(!case.overlay("gps.conf.enabled").exists());
    assert_eq!(
        case.lines()?.last().map(|l| l.1),
        Some(EntryState::Restored)
    );
    assert_eq!(
        case.writer
            .revert(42, "overlay:gps.conf", &mut case.log, &env),
        RevertOutcome::NotOpen
    );
    assert_eq!(
        case.writer.revert(42, "efs:/nv/x", &mut case.log, &env),
        RevertOutcome::Refused("not an overlay target")
    );
    Ok(())
}

#[test]
fn a_revert_of_a_second_set_puts_back_the_first_overlay() -> TestResult {
    let mut case = Case::new("revert-second", FakePhone::with_stock(FIRST))?;
    let normal = Env::new();
    case.run(&policy_request(42), &normal);
    let first = fs::read(case.overlay("gps.conf"))?;
    case.run(&request(43, "gps_conf", &[("SUPL_MODE", "1")]), &normal);

    let outcome = case
        .writer
        .revert(43, "overlay:gps.conf", &mut case.log, &normal);

    assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
    assert_eq!(fs::read(case.overlay("gps.conf"))?, first);
    assert!(case.overlay("gps.conf.enabled").is_file());
    Ok(())
}

#[test]
fn a_revert_after_a_manual_flag_removal_finds_the_prior_state_in_place() -> TestResult {
    let mut case = Case::new("revert-prior", FakePhone::with_stock(FIRST))?;
    let env = Env::new();
    case.run(&policy_request(42), &env);
    // The restore action of the module removed the flags already.
    fs::remove_file(case.overlay("gps.conf.enabled"))?;
    fs::remove_file(case.overlay(MASTER_FLAG))?;

    let outcome = case
        .writer
        .revert(42, "overlay:gps.conf", &mut case.log, &env);

    assert_eq!(outcome, RevertOutcome::AlreadyPrior { recorded: true });
    Ok(())
}
