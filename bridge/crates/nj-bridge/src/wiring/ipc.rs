//! Wiring of the app IPC server.
//!
//! [`register`] adds the `ipc` event sink. The sink factory:
//!
//! 1. finds the app UID: the `NJ_APP_UID` environment variable that the launcher sets, or, when
//!    it is absent, the UID of the app package in the system package list;
//! 2. builds the peer check from the certificate pin that is compiled into this build;
//! 3. loads the stored signed profile ([`PROFILE`] boot) before the app can connect;
//! 4. opens the ring buffer in the bridge state directory;
//! 5. starts the server on the abstract Unix socket [`SOCKET_NAME`].
//!
//! When a step fails, the sink is not registered and the daemon log says why. The bridge then
//! runs without an app endpoint, which the app sees as "bridge not reachable". A refused stored
//! profile is not a failure: the generic profile with writes disabled stays active.
//!
//! `Configure` goes to the profile cache, which checks the Ed25519 signature with the
//! compiled-in data key and the database digests against the signed profile. A refusal is
//! answered with a `CommandResult` (id 0): `STATUS_REFUSED` for a message the app can fix,
//! `STATUS_ERROR` for a failure inside the bridge.
//!
//! Writes go to the guarded writer ([`wiring_writer`]). The writer runs the gate (the IMEI ban,
//! the allow-list and the transaction), the expected-previous check and the read-back. `RestoreAll` reverts every open mutation log
//! entry, newest first, through the writer. Commands never
//! change modem state. The handler serves these command kinds:
//!
//! * `KIND_SHUTDOWN` stops the daemon.
//! * `KIND_PROBE` runs the read-only device probe ([`wiring_probe`]) with the command time
//!   limit. The read-only steps run in every mode; the modem file system walk runs only in
//!   research mode ([`RESEARCH`]).
//! * `KIND_RESEARCH_MODE` takes the research-mode push of the app into [`RESEARCH`]. The state
//!   lives in memory only and is reset when a connection starts or ends.
//! * `KIND_PARTITION_BACKUP` checks that the named partition is on the backup list of the active
//!   profile (or the default list), then runs the partition backup ([`wiring_backup`]). The
//!   backup copies every partition of that list together, read-only. It runs on its own thread
//!   with the command time limit; one backup runs at a time.
//!
//! * The read-only kinds `KIND_VERNO`, `KIND_EXT_BUILD_ID`, `KIND_EFS_READ`, `KIND_EFS_STAT`,
//!   `KIND_EFS_LIST` and `KIND_QMI_REQUEST` go to the read service ([`ReadService`]), which
//!   checks the EFS2 path allow-list and the QMI read list, and runs each read with the command
//!   time limit and its payload caps.
//!
//! * The DIAG log mask kinds `KIND_MASK_APPLY` and `KIND_MASK_RESTORE` go through the read
//!   service to the mask choice ([`super::wiring_mask`]). The log mask set of `Subscribe` goes to
//!   the same choice. A new choice ends the `diag_mdlog` session, and the next session applies
//!   the cfg file of the chosen set. The bridge sends no mask command and saves no mask.
//!
//! Every other kind gets `STATUS_UNSUPPORTED`. A request payload and a result payload each have
//! a size cap.
//!
//! * `KIND_PARTITION_BACKUP` starts the backup job ([`super::wiring_backup`]) and answers at
//!   once with the job status. The job copies the whole backup list of the active profile; the
//!   payload names one partition of that list, or none. The job has its own time limit, which
//!   scales with the size of the backup.
//!
//! * `KIND_PARTITION_HASH` with an empty partition name answers the backup status: the job
//!   progress and the last backup, with its manifest digest.
//!   With a partition name of the backup list, it answers the size and SHA-256 of that live
//!   partition. Both only read.
//!
//! The extra messages `ProbeRequest` and `BackupRequest` go to the same probe and backup, with
//! the same checks, and get a `ProbeResult` or `BackupResult` with one item for each partition.
//! `FirewallCommand` goes to the telemetry firewall ([`super::wiring_firewall`]) and gets a
//! `FirewallResult`. `RestoreAll` also removes every telemetry rule that NightJar added.
//! `ModuleRequest` goes to the boot module endpoints ([`super::wiring_module`]): GNSS overlays,
//! downloader grants and the system update action. `RestoreAll` and the end of a connection
//! close every downloader grant.
//!
//! The worker thread of a connection runs one request at a time, so a `RestoreAll` waits behind
//! a running probe, hash or `BackupRequest`. The time limits are therefore short: at most
//! [`PROBE_MAX_TIMEOUT_MS`] for a probe, [`HASH_MAX_TIMEOUT_MS`] for a hash and
//! [`BACKUP_MAX_TIMEOUT_MS`] for the wait of a `BackupRequest`. When a limit passes, the handler
//! answers at once; the probe is told to stop, the hash thread ends on its own, and the backup
//! job goes on with its own limit.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::{Duration, Instant};

use nj_backup::{BackupError, BackupOutcome};
use nj_core::BridgeError;
use nj_health::{HealthSource, global_board};
use nj_ipc::limits::MAX_FRAME_BYTES;
use nj_ipc::session::EXT_RESULT_VERSION;
use nj_ipc::{
    ConfigureRefusal, HealthInput, IpcServer, ListenAddr, PeerAuthenticator, RequestHandler,
    Restorer, ServerConfig,
};
use nj_peerauth::locate::DATA_APP_DIR;
use nj_peerauth::packages::{PACKAGES_LIST_PATH, parse_packages_list, read_packages_list};
use nj_peerauth::{AuthConfig, CertPin};
use nj_profile::{ActiveProfile, BootOutcome, ConfigureOutcome, ProfileError};
use nj_proto::v1::{
    BackupRequest, BackupResult, Command, CommandResult, Configure, ExtAck, ExtStatus, FileRead,
    FileReadResult, FirewallCommand, FirewallResult, ModemRestartRecord, ModuleRequest,
    ModuleResult, NormalizedEvent, OfflineDecodeRequest, OfflineDecodeResult, PartitionPayload,
    ProbeRequest, ProbeResult, RestoreAll, RestoreReport, SnapshotBegin, SnapshotRecord,
    SnapshotStatus, SnapshotStatusRequest, Subscribe, SystemCommand, SystemCommandResult,
    WriteRequest, WriteResult, backup_result, command, command_result, restore_report,
    write_result,
};
use nj_restore::{ItemResult, Quarantine};
use nj_ringbuf::ring::{Ring, RingConfig};
#[cfg(test)]
use nj_writer::efs2::RevertOutcome;
#[cfg(test)]
use nj_writer::log::MutationLog;
use nj_writer::log::entry::Value;
use prost::Message;

use super::wiring_firewall::FirewallService;
use super::wiring_mask::apply_subscription;
use super::wiring_module::ModuleService;
use super::wiring_profile::{PROFILE, ProfileService, ServiceError};
use super::wiring_reads::ReadService;
use super::wiring_research::{RESEARCH, ResearchMode};
use super::wiring_writer::{WRITER, WriteCall, Writer};
use super::{EventSink, Registry, SinkContext, wiring_backup, wiring_probe};
use crate::runtime::ShutdownHandle;

/// Name of the app socket in the abstract Unix socket namespace.
pub const SOCKET_NAME: &str = "nightjar_mast_bridge";

/// Package name of the app.
pub const APP_PACKAGE: &str = "dev.nightjar.mast";

/// Environment variable with the app UID, set by the launcher.
pub const APP_UID_ENV: &str = "NJ_APP_UID";

/// Mutation log of the guarded writer, relative to the state directory.
const MUTATION_LOG: &str = "journal/mutations.jsonl";

/// Largest request payload of a probe or backup command. A `PartitionPayload` holds one name of
/// at most 32 bytes, so 256 bytes leaves room for the field tags.
const MAX_REQUEST_PAYLOAD_BYTES: usize = 256;

/// Largest result payload of a probe or backup command. A probe report is a few KiB.
const MAX_RESULT_PAYLOAD_BYTES: usize = 64 * 1024;

/// How long a `BackupRequest` waits for the backup job when the request gives no limit. The job
/// itself goes on after the wait with its own limit.
const BACKUP_DEFAULT_TIMEOUT_MS: u32 = 120_000;

/// Longest wait of a `BackupRequest`. A larger value is cut to this one.
const BACKUP_MAX_TIMEOUT_MS: u32 = 300_000;

/// Time limit of a partition hash when the command gives none.
const HASH_DEFAULT_TIMEOUT_MS: u32 = 60_000;

/// Longest time limit of a partition hash. A larger command value is cut to this one.
const HASH_MAX_TIMEOUT_MS: u32 = 120_000;

/// Longest time limit of a probe over IPC. A larger request value is cut to this one. A value
/// of 0 keeps the probe default.
const PROBE_MAX_TIMEOUT_MS: u32 = 120_000;

/// The highest `BackupRequest` message version that this bridge reads.
const MAX_BACKUP_REQUEST_VERSION: u32 = 1;

/// True while a partition hash runs. One hash at a time.
static HASH_RUNNING: AtomicBool = AtomicBool::new(false);

/// True while a backup export runs. One export at a time.
static EXPORT_RUNNING: AtomicBool = AtomicBool::new(false);

/// Set while a capture decode runs. One at a time.
static DECODE_RUNNING: AtomicBool = AtomicBool::new(false);

/// Set while a carrier default lookup runs. One at a time.
static MCFG_RUNNING: AtomicBool = AtomicBool::new(false);

/// The time limit of a carrier default lookup when the command gives none, and the largest limit.
/// The first lookup reads every image file once.
const MCFG_DEFAULT_TIMEOUT_MS: u32 = 30_000;
const MCFG_MAX_TIMEOUT_MS: u32 = 120_000;

/// The time limit of a capture decode when the command gives none, and the largest limit.
const DECODE_DEFAULT_TIMEOUT_MS: u32 = 120_000;
const DECODE_MAX_TIMEOUT_MS: u32 = 600_000;

/// Time limit of a backup export when the command gives none. A copy of about 800 MB.
const EXPORT_DEFAULT_TIMEOUT_MS: u32 = 300_000;

/// Longest time limit of a backup export.
const EXPORT_MAX_TIMEOUT_MS: u32 = 600_000;

/// Registers the `ipc` sink.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_sink("ipc", make_sink);
}

/// Starts the server and returns the sink that feeds it.
fn make_sink(ctx: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
    // The launcher variable first, then the boot setup (command line, or the app binding of
    // the stored profile checked against the package list), then the package list.
    let boot_uid = crate::boot::app_uid(APP_PACKAGE, Path::new(PACKAGES_LIST_PATH));
    let app_uid = resolve_app_uid(
        std::env::var(APP_UID_ENV)
            .ok()
            .or_else(|| boot_uid.map(|uid| uid.to_string()))
            .as_deref(),
        Path::new(PACKAGES_LIST_PATH),
    )?;
    let pin_text = std::env::var(CERT_PIN_ENV)
        .ok()
        .or_else(|| read_pin_file(&ctx.state_dir.join(CERT_PIN_FILE)));
    let auth_config = auth_config(app_uid, pin_text.as_deref())?;
    // The authenticator updates this value when a reinstall gives the app a new UID.
    let live_uid = auth_config.live_uid.clone();
    let authenticator = PeerAuthenticator::new(auth_config);
    // The stored profile is loaded and checked again before the app can connect, so a
    // Configure never meets an unloaded cache.
    match PROFILE.boot(&ctx.state_dir) {
        BootOutcome::Loaded => log::info!("ipc: stored profile loaded"),
        BootOutcome::NothingStored => log::info!("ipc: no stored profile, writes stay disabled"),
        BootOutcome::Refused(reason) => {
            log::warn!("ipc: stored profile refused, writes stay disabled: {reason}");
        }
    }
    super::wiring_module::publish_nflog_groups(&ctx.state_dir);
    let (ring, report) =
        Ring::open(&ctx.state_dir, RingConfig::default()).map_err(|err| BridgeError::Io {
            op: "ring open",
            source: std::io::Error::other(err.to_string()),
        })?;
    log::info!(
        "ipc: ring open: {:?}, {} records kept, next seq {}",
        report.outcome,
        report.records_kept,
        report.next_seq
    );
    let mut config = ServerConfig::new(
        ListenAddr::Abstract(SOCKET_NAME.to_owned()),
        authenticator.pin_bytes(),
        boottime_ns,
    );
    nj_health::global_board().set_capabilities(config.capabilities.iter().map(String::as_str));
    config.health_source = health_source;
    // `HelloAck` carries the persistent modem restart record.
    config.modem_restarts = modem_restarts;
    // The research streams follow the research mode that the app pushes.
    config.raw_streaming = research_streaming;
    config.raw_streaming_expires_in = research_expires_in;
    let handler = BridgeHandler {
        shutdown: ctx.shutdown.clone(),
        state_dir: ctx.state_dir.clone(),
        profile: &PROFILE,
        // Memory only: a new daemon starts with research mode off.
        research: &RESEARCH,
        reads: ReadService::daemon(),
        writer: &WRITER,
        firewall: shared(super::wiring_firewall::daemon_service(&ctx.state_dir)),
        module: shared(super::wiring_module::daemon_service(live_uid)),
        probe_slot: wiring_probe::daemon_slot(),
        ext: super::wiring_ext_state::ExtState::daemon(),
        unsent_through_ms: 0,
    };
    super::wiring_module::log_system_update(&ctx.state_dir);
    let server = IpcServer::start(config, ring, Box::new(handler), Box::new(authenticator))
        .map_err(|source| BridgeError::Io {
            op: "ipc listen",
            source,
        })?;
    log::info!("ipc: listening on the abstract socket {SOCKET_NAME}");
    // A change of a health board value wakes the session, which then builds a new `Health`.
    let health_waker = server.publisher();
    global_board().set_waker(move || health_waker.wake_health());
    // The restart wake asks the server if an app connection is up.
    let _ = APP_PROBE.set(server.publisher());
    // The backup job pushes its phases to the app through the same event ring.
    let publisher = server.publisher();
    super::wiring_backup::set_job_publisher(Box::new(move |event| {
        if let Err(err) = publisher.publish(&event) {
            log::warn!("ipc: backup job event not kept: {err}");
        }
    }));
    // The launcher waits for this line on the daemon pipe. The socket is listening now.
    announce_ready(&mut std::io::stdout().lock());
    Ok(Box::new(IpcSink {
        server: Some(server),
    }))
}

/// The environment variable that carries the signing certificate digest of the installed app.
/// It wins over [`CERT_PIN_FILE`].
pub const CERT_PIN_ENV: &str = "NJ_CERT_PIN";

/// The file, in the state directory, that holds the signing certificate digest of the installed
/// app. The app's launcher reads the digest from the installed package and writes this file as
/// root before it starts the daemon, so a debug build, a release build and a build from another
/// keystore each get their own pin, and a daemon that the boot module starts uses it too.
pub const CERT_PIN_FILE: &str = "app.pin";

/// The longest pin or key file that is read. A digest in colon form has 95 characters.
const MAX_PIN_FILE_BYTES: u64 = 256;

/// The publisher of the running server. The restart wake reads it through [`app_connected`].
static APP_PROBE: OnceLock<nj_ipc::Publisher> = OnceLock::new();

/// True while an app connection is up. False before the server runs.
pub(crate) fn app_connected() -> bool {
    APP_PROBE.get().is_some_and(nj_ipc::Publisher::has_session)
}

/// The persistent modem restart record for `HelloAck`, or `None` before the record is open.
fn modem_restarts() -> Option<ModemRestartRecord> {
    crate::restart_record::global().map(|store| store.snapshot().to_proto())
}

/// True while research mode is on: the IPC server then sends the research streams of the raw
/// data ring.
fn research_streaming() -> bool {
    RESEARCH.is_on()
}

/// How long the current research push stays valid, for the one deadline of the IPC session.
fn research_expires_in() -> Option<std::time::Duration> {
    RESEARCH.expires_in()
}

/// The trimmed text of the small root-written file at `path` (the pin file or the data key
/// file), or `None` when it is absent, empty, too long or not text.
pub(crate) fn read_pin_file(path: &Path) -> Option<String> {
    use std::io::Read;
    let file = std::fs::File::open(path).ok()?;
    let mut text = String::new();
    file.take(MAX_PIN_FILE_BYTES.saturating_add(1))
        .read_to_string(&mut text)
        .ok()?;
    if u64::try_from(text.len()).ok()? > MAX_PIN_FILE_BYTES {
        log::warn!("ipc: the pin file is too long and is not used");
        return None;
    }
    let trimmed = text.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

/// The peer check settings: the pin from `pin_text` (the launcher's value) when it is set, else
/// the pin compiled into this build. A value that is set but not a SHA-256 digest is refused, so
/// a broken start script never falls back to another pin without notice.
fn auth_config(app_uid: u32, pin_text: Option<&str>) -> Result<AuthConfig, BridgeError> {
    match pin_text {
        Some(text) => {
            let pin = CertPin::parse(text).map_err(|_| BridgeError::Malformed {
                what: "certificate pin",
                detail: "NJ_CERT_PIN is not a SHA-256 digest",
            })?;
            log::info!("ipc: the certificate pin comes from the installed app");
            Ok(AuthConfig::with_paths(
                app_uid,
                pin,
                PathBuf::from(PACKAGES_LIST_PATH),
                PathBuf::from(DATA_APP_DIR),
            ))
        }
        None => {
            log::info!("ipc: the certificate pin is the one built in");
            AuthConfig::from_build(app_uid).map_err(|_| BridgeError::Malformed {
                what: "certificate pin",
                detail: "the pin compiled into this build is not valid",
            })
        }
    }
}

/// Finds the app UID: `env_value` when it is set, otherwise the UID of [`APP_PACKAGE`] in the
/// package list at `packages_list`.
fn resolve_app_uid(env_value: Option<&str>, packages_list: &Path) -> Result<u32, BridgeError> {
    if let Some(text) = env_value {
        return text
            .trim()
            .parse::<u32>()
            .map_err(|_| BridgeError::Malformed {
                what: "app UID",
                detail: "NJ_APP_UID is not a decimal UID",
            });
    }
    let text = read_packages_list(packages_list).map_err(|_| BridgeError::Unsupported {
        what: "app UID: the package list cannot be read",
    })?;
    let mut uids = parse_packages_list(&text)
        .into_iter()
        .filter(|entry| entry.name == APP_PACKAGE)
        .map(|entry| entry.uid);
    match (uids.next(), uids.next()) {
        (Some(uid), None) => Ok(uid),
        (None, _) => Err(BridgeError::Unsupported {
            what: "app UID: the app package is not installed",
        }),
        (Some(_), Some(_)) => Err(BridgeError::Malformed {
            what: "package list",
            detail: "the app package is listed more than once",
        }),
    }
}

/// `CLOCK_BOOTTIME` in nanoseconds, from the first field of `/proc/uptime` (10 ms resolution).
/// Returns 0 when the file cannot be read or parsed.
pub(crate) fn boottime_ns() -> i64 {
    std::fs::read_to_string("/proc/uptime")
        .ok()
        .and_then(|text| parse_uptime_ns(&text))
        .unwrap_or(0)
}

/// Parses the first field of `/proc/uptime` ("seconds.fraction") to nanoseconds.
fn parse_uptime_ns(text: &str) -> Option<i64> {
    let field = text.split_ascii_whitespace().next()?;
    let (secs, frac) = field.split_once('.').unwrap_or((field, ""));
    if secs.is_empty() || !secs.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    if !frac.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let secs: i64 = secs.parse().ok()?;
    let mut frac_ns: i64 = 0;
    let mut scale: i64 = 100_000_000;
    for digit in frac.bytes().take(9) {
        let value = i64::from(digit.checked_sub(b'0')?);
        frac_ns = frac_ns.checked_add(value.checked_mul(scale)?)?;
        scale = scale.checked_div(10)?;
    }
    secs.checked_mul(1_000_000_000)?.checked_add(frac_ns)
}

/// The one line that the daemon writes to stdout when its socket listens. The launcher waits
/// for it on the pipe, so it needs no timer. Nothing else is ever written to stdout before it.
pub(crate) const READY_LINE: &str = "NJ_BRIDGE_READY";

/// Writes [`READY_LINE`] and a newline to `out` and flushes it. A write error (the launcher is
/// gone) is logged and changes nothing: the daemon serves the socket either way.
fn announce_ready(out: &mut impl std::io::Write) {
    if let Err(err) = writeln!(out, "{READY_LINE}").and_then(|()| out.flush()) {
        log::warn!("ipc: the ready line was not written: {err}");
    }
}

/// The sink that the writer thread feeds.
struct IpcSink {
    server: Option<IpcServer>,
}

impl EventSink for IpcSink {
    fn name(&self) -> &'static str {
        "ipc"
    }

    fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
        let Some(server) = &self.server else {
            return Err(BridgeError::NotOpen { name: "ipc" });
        };
        server
            .publish(event)
            .map(|_| ())
            .map_err(|err| BridgeError::Io {
                op: "ipc publish",
                source: std::io::Error::other(err.to_string()),
            })
    }

    fn dropped(&mut self, count: u32) -> Result<(), BridgeError> {
        match &self.server {
            Some(server) => {
                server.note_dropped(count);
                Ok(())
            }
            None => Err(BridgeError::NotOpen { name: "ipc" }),
        }
    }

    fn close(&mut self) {
        global_board().clear_waker();
        if let Some(server) = self.server.take() {
            let start = Instant::now();
            let report = server.shutdown();
            log::info!(
                "ipc: closed in {} ms: session active {}, threads left {}, ring synced {}",
                start.elapsed().as_millis(),
                report.session_was_active,
                report.threads_left,
                report.ring_synced
            );
        }
    }
}

/// The `Health` fields that come from the health board. The session calls it when it builds a
/// `Health` message. It puts the ring values of the session on the board, then makes a report, so
/// the DIAG silence and the frame rate are judged at this moment and no timer runs for them.
fn health_source(input: &HealthInput) -> Option<nj_proto::v1::Health> {
    let board = global_board();
    board.set_ring(
        u8::try_from(input.ring_fill_pct).unwrap_or(u8::MAX),
        input.dropped_total,
    );
    board.set_ipc_queue_depth(input.queue_depth);
    let report = board.report();
    Some(nj_health::to_proto_health(&report.snapshot))
}

/// The request handler of this build.
struct BridgeHandler {
    shutdown: ShutdownHandle,
    state_dir: PathBuf,
    /// The profile service. The daemon uses [`PROFILE`]; tests use their own.
    profile: &'static ProfileService,
    /// The research-mode state. The daemon uses [`RESEARCH`]; tests use their own. The probe
    /// runs only while it is on.
    research: &'static ResearchMode,
    /// The read-only command kinds. The daemon uses the real modem; tests use fakes.
    reads: ReadService,
    /// The guarded writer. The daemon uses [`WRITER`]; tests use fake modem ports.
    writer: &'static dyn Writer,
    /// The telemetry firewall. The daemon uses the real runner; tests use a fake firewall.
    firewall: Shared<dyn FirewallService>,
    /// The boot module endpoints: overlays, downloader grants and the system update action.
    module: Shared<dyn ModuleService>,
    /// The one-probe slot. The daemon uses the process slot; tests use their own.
    probe_slot: &'static AtomicBool,
    /// The state of the extension commands: status sources, capture, debug fault and offline
    /// decode. The daemon uses the real device; tests use fixed sources.
    ext: super::wiring_ext_state::ExtState,
    /// The time of the newest restore report that went out with the last
    /// [`RequestHandler::unsent_reports`]. [`RequestHandler::reports_sent`] records it.
    unsent_through_ms: u64,
}

/// A service that the handler thread and the restore thread both use, one at a time.
type Shared<T> = Arc<Mutex<Box<T>>>;

fn shared<T: ?Sized>(service: Box<T>) -> Shared<T> {
    Arc::new(Mutex::new(service))
}

/// Locks a shared service. A panic in one call leaves the service usable for the next.
fn lock_service<T: ?Sized>(service: &Mutex<Box<T>>) -> MutexGuard<'_, Box<T>> {
    service.lock().unwrap_or_else(PoisonError::into_inner)
}

/// "Restore everything", on its own thread. Holds what the restore needs, so it never waits
/// behind a long request on the handler thread. The server takes the journal lock around it.
struct JournalRestorer {
    state_dir: PathBuf,
    profile: &'static ProfileService,
    writer: &'static dyn Writer,
    firewall: Shared<dyn FirewallService>,
    module: Shared<dyn ModuleService>,
}

impl Restorer for JournalRestorer {
    fn restore_all(&self, request: &RestoreAll) -> RestoreReport {
        let profile = self.profile.active();
        // The telemetry rules go too: restore everything means the stock firewall. They are not
        // mutation log entries, so the report has no item for them.
        lock_service(&self.firewall).clear_all();
        lock_service(&self.module).revoke_all();
        bound_restore_report(RestoreReport {
            request_id: request.request_id,
            items: restore_items(&self.state_dir, self.writer, &profile),
        })
    }
}

impl BridgeHandler {
    /// The restore of this handler, for the restore thread of the server.
    fn journal_restorer(&self) -> JournalRestorer {
        JournalRestorer {
            state_dir: self.state_dir.clone(),
            profile: self.profile,
            writer: self.writer,
            firewall: Arc::clone(&self.firewall),
            module: Arc::clone(&self.module),
        }
    }

    /// Answers `KIND_PROBE`. The kind has no payload. The probe runs in research mode only,
    /// with the command time limit (0 is the probe default, larger values are cut to
    /// [`PROBE_MAX_TIMEOUT_MS`]).
    fn probe_command(&self, request: &Command) -> CommandResult {
        if !request.payload.is_empty() {
            return command_result_of(
                request.id,
                command_result::Status::Refused,
                "payload_not_expected",
            );
        }
        let timeout_ms = probe_timeout_ms(request.timeout_ms);
        let outcome = wiring_probe::run_device_probe(self.probe_slot, timeout_ms);
        cap_result(wiring_probe::command_result_of(request.id, outcome))
    }

    /// Answers `KIND_RESEARCH_MODE`: takes the push of the app. A refused push leaves research
    /// mode off.
    /// Keeps the revert requests of the framework settings that the app changed through its
    /// root binder helper, so that an uninstall can put them back
    /// ([`super::wiring_framework`]).
    fn journal_sync(&self, request: &Command) -> CommandResult {
        journal_sync_result(&self.state_dir, request.id, &request.payload)
    }

    /// Answers `KIND_DECODE_CAPTURE` ([`super::wiring_capture`]): decodes a capture file of the
    /// app and writes the events next to it. The app decides when to ask.
    fn decode_capture(&self, request: &Command) -> CommandResult {
        let payload = request.payload.clone();
        let ms = match request.timeout_ms {
            0 => DECODE_DEFAULT_TIMEOUT_MS,
            ms => ms.min(DECODE_MAX_TIMEOUT_MS),
        };
        let outcome = run_with_timeout(
            &DECODE_RUNNING,
            Duration::from_millis(u64::from(ms)),
            move || super::wiring_capture::run(&payload),
        );
        match outcome {
            Ok(Ok(bytes)) => with_payload(
                command_result_of(request.id, command_result::Status::Ok, ""),
                bytes,
            ),
            Ok(Err(failure)) => {
                log::warn!("ipc: capture decode failed: {}", failure.code);
                let status = if failure.refused {
                    command_result::Status::Refused
                } else {
                    command_result::Status::Error
                };
                command_result_of(request.id, status, failure.code)
            }
            Err(TimedFailure::Busy) => {
                command_result_of(request.id, command_result::Status::Refused, "decode_busy")
            }
            Err(TimedFailure::TimedOut) => command_result_of(
                request.id,
                command_result::Status::Timeout,
                "decode_timeout",
            ),
            Err(TimedFailure::Failed) => {
                command_result_of(request.id, command_result::Status::Error, "decode_failed")
            }
        }
    }

    /// Answers `KIND_MCFG_DEFAULTS` ([`super::wiring_mcfg`]): the carrier default of modem files,
    /// read from the carrier configuration image below the image folders of the device profile.
    /// Read-only.
    fn mcfg_defaults(&self, request: &Command) -> CommandResult {
        let roots = self.profile.active().profile.mcfg_image_roots.clone();
        let payload = request.payload.clone();
        let ms = match request.timeout_ms {
            0 => MCFG_DEFAULT_TIMEOUT_MS,
            ms => ms.min(MCFG_MAX_TIMEOUT_MS),
        };
        let outcome = run_with_timeout(
            &MCFG_RUNNING,
            Duration::from_millis(u64::from(ms)),
            move || super::wiring_mcfg::run(&payload, &roots),
        );
        match outcome {
            Ok(Ok(bytes)) => with_payload(
                command_result_of(request.id, command_result::Status::Ok, ""),
                bytes,
            ),
            Ok(Err(failure)) => {
                log::info!("ipc: carrier default lookup: {}", failure.code);
                let status = match failure.kind {
                    super::wiring_mcfg::FailureKind::Refused => command_result::Status::Refused,
                    super::wiring_mcfg::FailureKind::Unsupported => {
                        command_result::Status::Unsupported
                    }
                    super::wiring_mcfg::FailureKind::Error => command_result::Status::Error,
                };
                command_result_of(request.id, status, failure.code)
            }
            Err(TimedFailure::Busy) => {
                command_result_of(request.id, command_result::Status::Refused, "lookup_busy")
            }
            Err(TimedFailure::TimedOut) => command_result_of(
                request.id,
                command_result::Status::Timeout,
                "lookup_timeout",
            ),
            Err(TimedFailure::Failed) => {
                command_result_of(request.id, command_result::Status::Error, "lookup_failed")
            }
        }
    }

    fn research_command(&self, request: &Command) -> CommandResult {
        let pushed = self.research.push(&request.payload);
        // A push, or a refused push that turned the state off, changes what the session sends
        // and whether the modem-log decoders keep the ciphertext (from the next frame on; a
        // timed push ends by itself at its time limit). The time limit is read first: research
        // mode only turns off as time passes, so a push that runs out between the two reads
        // gives off, never "until the connection ends".
        let valid_for = self.research.expires_in();
        super::wiring_meta::set_keep_ciphertext(self.research.is_on(), valid_for);
        nj_ipc::raw::global().notify_research_change();
        match pushed {
            Ok(on) => {
                log::info!("ipc: research mode push, on now: {on}");
                command_result_of(request.id, command_result::Status::Ok, "")
            }
            Err(err) => {
                log::warn!("ipc: research mode push refused: {}", err.code());
                command_result_of(request.id, command_result::Status::Refused, err.code())
            }
        }
    }

    /// Answers `KIND_RECONNECT`: wakes every reader that waits for a change, as a new app
    /// connection does, so each link that is down tries to open once. Then answers with the link
    /// state that the health board has now: `STATUS_OK` while a log transport is open,
    /// `STATUS_ERROR` `link_down` when none is. A reader that opens after this answer shows in
    /// the next `Health` message. No retry and no timer.
    fn reconnect(&self, request: &Command) -> CommandResult {
        self.shutdown.notify_change();
        let link_up = global_board().sample().transport.is_some();
        reconnect_answer(request.id, link_up)
    }

    /// The backup list of the active profile, or the default list when the profile has none.
    fn allowed_partitions(&self) -> Vec<String> {
        nj_backup::partitions_to_copy(&self.profile.active().profile.backup_partitions)
    }

    /// Starts the backup job of the whole backup list of the active profile, unless a job
    /// runs. Returns the job status after the start.
    fn start_backup_job(&self) -> wiring_backup::JobStatus {
        wiring_backup::start_backup_job(&self.state_dir, self.allowed_partitions())
    }

    /// Answers `KIND_PARTITION_BACKUP`: checks the payload, starts the backup job and answers
    /// at once with the status payload. An empty partition name asks for the whole backup list;
    /// any other name must be on that list. The job always copies the whole list, so that
    /// `modemst1` and `modemst2` are in one manifest.
    fn partition_backup(&self, request: &Command) -> CommandResult {
        let refused = |code| command_result_of(request.id, command_result::Status::Refused, code);
        let payload = match partition_payload(request) {
            Ok(payload) => payload,
            Err(code) => return refused(code),
        };
        if !payload.partition.is_empty()
            && let Err(code) = check_partition(&payload.partition, &self.allowed_partitions())
        {
            return refused(code);
        }
        let status = self.start_backup_job();
        if status.phase == wiring_backup::JobPhase::Failed {
            log::warn!("ipc: backup job not started: {}", status.error_code);
        }
        with_payload(
            command_result_of(request.id, command_result::Status::Ok, ""),
            wiring_backup::status_payload(&self.state_dir),
        )
    }

    /// Answers `KIND_PARTITION_HASH`: the backup status for an empty partition name, else the
    /// size and SHA-256 of that live partition of the backup list. Only reads.
    fn partition_hash(&self, request: &Command) -> CommandResult {
        let refused = |code| command_result_of(request.id, command_result::Status::Refused, code);
        let payload = match partition_payload(request) {
            Ok(payload) => payload,
            Err(code) => return refused(code),
        };
        let ok = command_result_of(request.id, command_result::Status::Ok, "");
        if payload.partition.is_empty() {
            return with_payload(ok, wiring_backup::status_payload(&self.state_dir));
        }
        if let Err(code) = check_partition(&payload.partition, &self.allowed_partitions()) {
            return refused(code);
        }
        let state_dir = self.state_dir.clone();
        let name = payload.partition;
        let outcome =
            run_with_timeout(&HASH_RUNNING, hash_timeout(request.timeout_ms), move || {
                wiring_backup::hash_payload(&state_dir, &name)
            });
        match outcome {
            Ok(Ok(bytes)) => with_payload(ok, bytes),
            Ok(Err(code)) => command_result_of(request.id, command_result::Status::Error, code),
            Err(TimedFailure::Busy) => refused("hash_busy"),
            Err(TimedFailure::TimedOut) => {
                command_result_of(request.id, command_result::Status::Timeout, "hash_timeout")
            }
            Err(TimedFailure::Failed) => {
                command_result_of(request.id, command_result::Status::Error, "hash_failed")
            }
        }
    }
}

/// The `PartitionPayload` of a backup or hash command, or the refusal code.
fn partition_payload(request: &Command) -> Result<PartitionPayload, &'static str> {
    if request.payload.len() > MAX_REQUEST_PAYLOAD_BYTES {
        return Err("payload_too_large");
    }
    PartitionPayload::decode(request.payload.as_slice()).map_err(|_| "payload_invalid")
}

impl BridgeHandler {
    /// Starts a log capture through the mask service.
    fn capture_start(&mut self, request: &Command) -> CommandResult {
        let call = |kind, asked: &Command| super::wiring_mask::serve(kind, asked);
        self.ext.capture.start(request, &call)
    }

    /// Stops the log capture and puts the original masks back.
    fn capture_stop(&mut self, request: &Command) -> CommandResult {
        let call = |kind, asked: &Command| super::wiring_mask::serve(kind, asked);
        self.ext.capture.stop(request, &call)
    }

    /// Answers `KIND_BACKUP_EXPORT`: copies the newest complete backup to the shared storage and
    /// answers the destination folder path.
    fn backup_export(&self, request: &Command) -> CommandResult {
        let state_dir = self.state_dir.clone();
        let ms = match request.timeout_ms {
            0 => EXPORT_DEFAULT_TIMEOUT_MS,
            ms => ms.min(EXPORT_MAX_TIMEOUT_MS),
        };
        let outcome = run_with_timeout(
            &EXPORT_RUNNING,
            Duration::from_millis(u64::from(ms)),
            move || wiring_backup::export_latest(&state_dir, Path::new(wiring_backup::EXPORT_ROOT)),
        );
        let id = request.id;
        match outcome {
            Ok(Ok(dest)) => with_payload(
                command_result_of(id, command_result::Status::Ok, ""),
                dest.to_string_lossy().into_owned().into_bytes(),
            ),
            Ok(Err(code)) => {
                let status = if code == "no_backup" {
                    command_result::Status::Refused
                } else {
                    command_result::Status::Error
                };
                command_result_of(id, status, code)
            }
            Err(TimedFailure::Busy) => {
                command_result_of(id, command_result::Status::Refused, "export_busy")
            }
            Err(TimedFailure::TimedOut) => {
                command_result_of(id, command_result::Status::Timeout, "export_timeout")
            }
            Err(TimedFailure::Failed) => {
                command_result_of(id, command_result::Status::Error, "export_failed")
            }
        }
    }
}

/// `result` with `payload`, capped at [`MAX_RESULT_PAYLOAD_BYTES`].
fn with_payload(result: CommandResult, payload: Vec<u8>) -> CommandResult {
    cap_result(CommandResult { payload, ..result })
}

/// The answer to one `KIND_JOURNAL_SYNC` request. A sync that kept every entry is `Ok` with an
/// empty payload. A sync that skipped entries is still `Ok` (the other entries are kept): the
/// payload lists each skipped target on its own line, so the app can log it. A refused sync names
/// the refusal code in `error_code`.
fn journal_sync_result(state_dir: &Path, id: u64, payload: &[u8]) -> CommandResult {
    match super::wiring_framework::sync(state_dir, payload) {
        Ok(outcome) => {
            let skipped = outcome.merged.rejected.len();
            log::info!(
                "ipc: journal sync, {} framework settings kept for revert, {skipped} entries skipped",
                outcome.kept
            );
            with_payload(
                command_result_of(id, command_result::Status::Ok, ""),
                outcome.merged.reply().into_bytes(),
            )
        }
        Err(code) => {
            log::warn!("ipc: journal sync refused: {code}");
            let status = if code == "store_failed" || code == "package_not_kept" {
                command_result::Status::Error
            } else {
                command_result::Status::Refused
            };
            command_result_of(id, status, code)
        }
    }
}

/// The hash time limit for a command value: 0 is the default, larger values are cut.
fn hash_timeout(timeout_ms: u32) -> Duration {
    let ms = match timeout_ms {
        0 => HASH_DEFAULT_TIMEOUT_MS,
        ms => ms.min(HASH_MAX_TIMEOUT_MS),
    };
    Duration::from_millis(u64::from(ms))
}

/// Waits at most `timeout` for the backup job that `started` describes, and gives its result in
/// the form of [`backup_ext_result`]. A job that runs already when the request comes is busy.
fn wait_backup_job(
    started: &wiring_backup::JobStatus,
    was_running: bool,
    timeout: Duration,
) -> Result<Result<BackupOutcome, BackupError>, TimedFailure> {
    use wiring_backup::JobPhase;
    if was_running {
        return Err(TimedFailure::Busy);
    }
    let mut status = started.clone();
    if status.phase == JobPhase::Running {
        // Blocks on the job thread's notice, up to the request limit.
        status = wiring_backup::wait_job_end(timeout);
        if status.phase == JobPhase::Running {
            return Err(TimedFailure::TimedOut);
        }
    }
    match (status.phase, status.outcome) {
        (JobPhase::Done, Some(outcome)) => Ok(Ok(outcome)),
        _ if status.error_code == "backup_timeout" => Err(TimedFailure::TimedOut),
        _ => Err(TimedFailure::Failed),
    }
}

/// Checks one requested partition name: a valid name that is on `allowed`.
fn check_partition(name: &str, allowed: &[String]) -> Result<(), &'static str> {
    if !nj_backup::is_partition_name(name) {
        return Err("partition_invalid");
    }
    if !allowed.iter().any(|entry| entry == name) {
        return Err("partition_not_allowed");
    }
    Ok(())
}

/// The probe time limit for a request value: 0 stays 0 (the probe default), larger values are
/// cut to [`PROBE_MAX_TIMEOUT_MS`].
fn probe_timeout_ms(timeout_ms: u32) -> u32 {
    timeout_ms.min(PROBE_MAX_TIMEOUT_MS)
}

/// Why a timed job gave no result.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum TimedFailure {
    /// Another job of the same kind runs.
    Busy,
    /// The job did not end in its time limit. Its thread ends on its own; it is never killed in
    /// the middle of a file step.
    TimedOut,
    /// The thread did not start or ended without a result.
    Failed,
}

/// Runs `job` on its own thread and waits at most `timeout`. `slot` allows one job at a time;
/// the thread frees it when the job ends, also on a panic, and before it hands over the result.
/// A caller that sends the next job as soon as it has the result must find the slot free.
pub(crate) fn run_with_timeout<T, F>(
    slot: &'static AtomicBool,
    timeout: Duration,
    job: F,
) -> Result<T, TimedFailure>
where
    T: Send + 'static,
    F: FnOnce() -> T + Send + 'static,
{
    struct Release(&'static AtomicBool);
    impl Drop for Release {
        fn drop(&mut self) {
            self.0.store(false, Ordering::Release);
        }
    }

    if slot
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return Err(TimedFailure::Busy);
    }
    let (tx, rx) = mpsc::sync_channel::<T>(1);
    let spawned = std::thread::Builder::new()
        .name("nj-ipc-job".to_owned())
        .spawn(move || {
            let release = Release(slot);
            let value = job();
            drop(release);
            // The receiver is gone after a time-out; the result is then dropped.
            let _ = tx.send(value);
        });
    if spawned.is_err() {
        slot.store(false, Ordering::Release);
        return Err(TimedFailure::Failed);
    }
    match rx.recv_timeout(timeout) {
        Ok(value) => Ok(value),
        Err(mpsc::RecvTimeoutError::Timeout) => Err(TimedFailure::TimedOut),
        Err(mpsc::RecvTimeoutError::Disconnected) => Err(TimedFailure::Failed),
    }
}

/// The wait of a `BackupRequest` for a value: 0 is the default, larger values are cut.
fn backup_timeout(timeout_ms: u32) -> Duration {
    let ms = match timeout_ms {
        0 => BACKUP_DEFAULT_TIMEOUT_MS,
        ms => ms.min(BACKUP_MAX_TIMEOUT_MS),
    };
    Duration::from_millis(u64::from(ms))
}

/// The `BackupResult` of a backup, with one item for each name in `requested`. The result is
/// `EXT_STATUS_OK` only when every item is. Codes hold no paths and no identifiers.
fn backup_ext_result(
    request_id: u64,
    requested: &[String],
    outcome: Result<Result<BackupOutcome, BackupError>, TimedFailure>,
) -> BackupResult {
    match outcome {
        Ok(Ok(backup)) => {
            let items: Vec<backup_result::Item> = requested
                .iter()
                .map(|name| backup_item(&backup, name))
                .collect();
            let all_ok = items.iter().all(|item| item.status == ExtStatus::Ok as i32);
            log::info!("ipc: partition backup done, {} items", items.len());
            let (status, error_code) = if all_ok {
                (ExtStatus::Ok, "")
            } else {
                (ExtStatus::Error, "partition_not_copied")
            };
            BackupResult {
                request_id,
                version: EXT_RESULT_VERSION,
                status: status as i32,
                error_code: error_code.to_owned(),
                items,
            }
        }
        Ok(Err(err)) => {
            log::warn!("ipc: partition backup failed: {err}");
            backup_failure(request_id, ExtStatus::Error, "backup_failed")
        }
        Err(TimedFailure::Busy) => backup_failure(request_id, ExtStatus::Busy, "backup_busy"),
        Err(TimedFailure::TimedOut) => {
            backup_failure(request_id, ExtStatus::Timeout, "backup_timeout")
        }
        Err(TimedFailure::Failed) => backup_failure(request_id, ExtStatus::Error, "backup_failed"),
    }
}

/// The result item of one requested partition. A copy whose hashes did not match at creation is
/// an error; a partition that is not in the manifest is not found.
fn backup_item(backup: &BackupOutcome, name: &str) -> backup_result::Item {
    let failed = |status: ExtStatus, code: &str| backup_result::Item {
        partition: name.to_owned(),
        status: status as i32,
        error_code: code.to_owned(),
        ..backup_result::Item::default()
    };
    match backup
        .manifest
        .partitions
        .iter()
        .find(|entry| entry.partition == name)
    {
        Some(entry) if entry.verified => {
            let folder = backup.dir.file_name().and_then(|folder| folder.to_str());
            let file = format!("{name}.img");
            backup_result::Item {
                partition: name.to_owned(),
                status: ExtStatus::Ok as i32,
                error_code: String::new(),
                sha256: entry.sha256.to_vec(),
                size_bytes: entry.size,
                location: folder.map_or_else(|| file.clone(), |folder| format!("{folder}/{file}")),
            }
        }
        Some(_) => failed(ExtStatus::Error, "copy_not_verified"),
        None => failed(ExtStatus::NotFound, "partition_missing"),
    }
}

/// A `BackupResult` without items. Nothing was copied, or the copy did not finish.
fn backup_failure(request_id: u64, status: ExtStatus, error_code: &str) -> BackupResult {
    BackupResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        items: Vec::new(),
    }
}

/// Replaces a `ProbeResult` whose report is larger than [`MAX_RESULT_PAYLOAD_BYTES`] with
/// `EXT_STATUS_TOO_LARGE` and no report.
fn cap_probe_result(result: ProbeResult) -> ProbeResult {
    if result.report.len() > MAX_RESULT_PAYLOAD_BYTES {
        return ProbeResult {
            status: ExtStatus::TooLarge as i32,
            error_code: "result_too_large".to_owned(),
            report: Vec::new(),
            ..result
        };
    }
    result
}

/// Replaces a result whose payload is larger than [`MAX_RESULT_PAYLOAD_BYTES`] with an error
/// without payload, so one answer never grows past the cap.
fn cap_result(result: CommandResult) -> CommandResult {
    if result.payload.len() > MAX_RESULT_PAYLOAD_BYTES {
        return command_result_of(result.id, command_result::Status::Error, "result_too_large");
    }
    result
}

impl RequestHandler for BridgeHandler {
    fn session_started(&mut self) {
        // A push of an earlier connection never carries over.
        self.research.reset();
        super::wiring_meta::set_keep_ciphertext(false, None);
        nj_ipc::raw::global().notify_research_change();
        // A reader that failed to open its device (for example /dev/diag busy at boot) waits
        // for a change. The app that connects now is a reason to try again: wake the readers.
        self.shutdown.notify_change();
    }

    fn unsent_reports(&mut self) -> Vec<RestoreReport> {
        // Restores from the boot module action, the command line and the uninstall have no app
        // to tell. The app learns about them when it connects.
        let reports = super::wiring_restore::out_of_app_reports(&self.state_dir);
        self.unsent_through_ms = reports.iter().map(|(ms, _)| *ms).max().unwrap_or(0);
        reports
            .into_iter()
            .map(|(_, report)| bound_restore_report(report))
            .collect()
    }

    fn reports_sent(&mut self) {
        if self.unsent_through_ms == 0 {
            return;
        }
        if let Err(err) = super::wiring_restore::mark_out_of_app_reports_sent(
            &self.state_dir,
            self.unsent_through_ms,
        ) {
            log::warn!("restore: the sent reports were not recorded: {err}");
        }
    }

    fn session_ended(&mut self) {
        self.research.reset();
        super::wiring_meta::set_keep_ciphertext(false, None);
        nj_ipc::raw::global().notify_research_change();
        // The bytes of a file that was not finished belong to the connection that sent them.
        self.ext.offline.clear();
        // A downloader grant belongs to the connection that asked for it.
        lock_service(&self.module).revoke_all();
    }

    fn subscribed(&mut self, request: &Subscribe) {
        // The app opened a screen or analyzer that reads the audit: scan the modem clients now.
        nj_sockaudit::scan_hub().notify();
        // The mask set of the subscription is the choice for the next logger session.
        // MASK_SET_UNSPECIFIED changes nothing. A subscription has no answer frame, so a
        // refusal is logged.
        if let Err(code) = apply_subscription(request.mask_set) {
            log::warn!("ipc: subscription mask set not applied: {code}");
        }
    }

    fn configure(&mut self, request: &Configure) -> Result<(), ConfigureRefusal> {
        // The profile cache checks the Ed25519 signature with the compiled-in data key and
        // requires every database digest of the message to be in the signed profile.
        match self.profile.configure(request) {
            Ok(ConfigureOutcome::Applied(_)) => {
                log::info!("ipc: new profile applied");
                // The boot module takes the NFLOG groups from the new profile.
                super::wiring_module::publish_nflog_groups(&self.state_dir);
                // The known-client list comes from the profile: scan with the new list.
                nj_sockaudit::scan_hub().notify();
                Ok(())
            }
            Ok(ConfigureOutcome::AlreadyActive(_)) => Ok(()),
            Err(err) => Err(configure_refusal(&err)),
        }
    }

    fn command(&mut self, request: &Command) -> CommandResult {
        match command::Kind::try_from(request.kind) {
            Ok(command::Kind::Shutdown) => {
                self.shutdown.trigger("the app asked for a shutdown");
                command_result_of(request.id, command_result::Status::Ok, "")
            }
            Ok(command::Kind::Probe) => self.probe_command(request),
            Ok(command::Kind::PartitionBackup) => self.partition_backup(request),
            Ok(command::Kind::PartitionHash) => self.partition_hash(request),
            Ok(command::Kind::BackupExport) => self.backup_export(request),
            Ok(command::Kind::ResearchMode) => self.research_command(request),
            Ok(command::Kind::Reconnect) => self.reconnect(request),
            Ok(command::Kind::JournalSync) => self.journal_sync(request),
            Ok(command::Kind::DecodeCapture) => self.decode_capture(request),
            Ok(command::Kind::McfgDefaults) => self.mcfg_defaults(request),
            Ok(command::Kind::CaptureStart) => self.capture_start(request),
            Ok(command::Kind::CaptureStop) => self.capture_stop(request),
            // The read service answers its read kinds, the status sources answer the status
            // kinds; every other kind has no implementation here. The ring statistics kind is
            // answered by the server, which owns the ring.
            Ok(kind) => self
                .reads
                .serve(kind, request)
                .or_else(|| {
                    super::wiring_ext_reads::serve(self.ext.sources.as_ref(), kind, request)
                })
                .unwrap_or_else(|| {
                    command_result_of(
                        request.id,
                        command_result::Status::Unsupported,
                        "not_available",
                    )
                }),
            Err(_) => command_result_of(
                request.id,
                command_result::Status::Unsupported,
                "not_available",
            ),
        }
    }

    fn file_read(&mut self, request: &FileRead) -> FileReadResult {
        let roots = super::wiring_file_read::allowed_roots(&self.state_dir);
        super::wiring_file_read::read_allowed(&roots, request)
    }

    fn offline_decode(&mut self, request: &OfflineDecodeRequest) -> Vec<OfflineDecodeResult> {
        self.ext
            .offline
            .handle(request, &super::wiring_capture::decode)
    }

    fn write(&mut self, request: &WriteRequest) -> WriteResult {
        let profile = self.profile.active();
        let call = WriteCall {
            state_dir: &self.state_dir,
            profile: &profile,
            now_ns: &boottime_u64,
        };
        let result = self.writer.write(request, &call);
        // The SIM key and the firmware build of the change go next to its log line, for the
        // restore plan. A failed note never changes the write result.
        super::wiring_snapshot::note_write(&self.state_dir, self.writer, request, &result);
        result
    }

    fn snapshot_begin(&mut self, request: &SnapshotBegin) -> SnapshotStatus {
        super::wiring_snapshot::begin(&self.state_dir, self.writer, request)
    }

    fn snapshot_record(&mut self, request: &SnapshotRecord) -> ExtAck {
        super::wiring_snapshot::record(&self.state_dir, request)
    }

    fn snapshot_status(&mut self, request: &SnapshotStatusRequest) -> SnapshotStatus {
        super::wiring_snapshot::status(&self.state_dir, request.request_id)
    }

    fn restore_all(&mut self, request: &RestoreAll) -> RestoreReport {
        self.journal_restorer().restore_all(request)
    }

    fn restorer(&self) -> Option<Arc<dyn Restorer>> {
        Some(Arc::new(self.journal_restorer()))
    }

    fn firewall(&mut self, request: &FirewallCommand) -> FirewallResult {
        lock_service(&self.firewall).serve(request)
    }

    fn module(&mut self, request: &ModuleRequest) -> ModuleResult {
        let profile = self.profile.active();
        let call = WriteCall {
            state_dir: &self.state_dir,
            profile: &profile,
            now_ns: &boottime_u64,
        };
        lock_service(&self.module).serve(request, &call)
    }

    fn system_command(&mut self, request: &SystemCommand) -> SystemCommandResult {
        super::wiring_exec::run_system_command(request, &self.state_dir)
    }

    fn probe(&mut self, request: &ProbeRequest) -> ProbeResult {
        // The probe checks the version and research mode itself.
        let limited = ProbeRequest {
            timeout_ms: probe_timeout_ms(request.timeout_ms),
            ..*request
        };
        cap_probe_result(wiring_probe::probe_result(self.probe_slot, &limited))
    }

    fn backup(&mut self, request: &BackupRequest) -> BackupResult {
        let id = request.request_id;
        if request.version > MAX_BACKUP_REQUEST_VERSION {
            return backup_failure(id, ExtStatus::Unsupported, "unsupported_version");
        }
        let allowed = self.allowed_partitions();
        // An empty list asks for the whole backup list.
        let requested = if request.partitions.is_empty() {
            allowed.clone()
        } else {
            request.partitions.clone()
        };
        for name in &requested {
            if let Err(code) = check_partition(name, &allowed) {
                return backup_failure(id, ExtStatus::Refused, code);
            }
        }
        // The message has no time limit field, so the wait uses the default limit. The job goes
        // on after the wait, and the app can follow it with the backup status.
        let was_running = wiring_backup::job_status().phase == wiring_backup::JobPhase::Running;
        let started = self.start_backup_job();
        let outcome = wait_backup_job(&started, was_running, backup_timeout(0));
        backup_ext_result(id, &requested, outcome)
    }
}

/// `CLOCK_BOOTTIME` now, in nanoseconds, as the writer takes it.
fn boottime_u64() -> u64 {
    u64::try_from(boottime_ns()).unwrap_or(0)
}

/// The report items of a restore: one item for each open mutation log entry, run by the restore
/// plan through `writer` (lowest radio layer first, newest first inside a layer).
///
/// While the log has damaged lines it refuses every new write. When every open entry is closed
/// after the run, the damaged lines move to the quarantine file and writes can run again:
/// `mutation_log_quarantined`. When an entry is still open, or the move fails, the log stays as it
/// is: `mutation_log_damaged`. Both items have `STATUS_IO_ERROR`, because a damaged line can be an
/// entry whose prior value is lost.
///
/// An absent or empty mutation log means that nothing is open. A log that cannot be read gives
/// one item with `STATUS_IO_ERROR`, and so does a log with damaged lines or a cut last line: the
/// report must not say that nothing is open when an entry may be lost.
fn restore_items(
    state_dir: &Path,
    writer: &dyn Writer,
    profile: &ActiveProfile,
) -> Vec<restore_report::Item> {
    match std::fs::metadata(state_dir.join(MUTATION_LOG)) {
        Ok(meta) if meta.len() == 0 => return Vec::new(),
        Ok(_) => {}
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Vec::new(),
        Err(_) => return vec![log_problem("mutation_log_unreadable")],
    }
    // The same planner as the uninstall watch and the module restore: lowest radio layer first, a
    // value that someone changed after NightJar left alone, a firmware change reported.
    let run = super::wiring_restore::restore_planned_with(state_dir, writer, profile);
    if run.log_error.is_some() {
        return vec![log_problem("mutation_log_unreadable")];
    }
    let mut items: Vec<restore_report::Item> = run
        .items
        .iter()
        .map(|item| {
            let status = match item.result {
                ItemResult::Reverted { .. }
                | ItemResult::AlreadyClosed
                // The target no longer holds a value of NightJar, so there is nothing to put back.
                | ItemResult::ChangedOutside { .. } => write_result::Status::Written,
                ItemResult::Refused { .. } => write_result::Status::RefusedAllowlist,
                // The value of NightJar is still in the modem, or the entry is still open.
                ItemResult::RevertFailed { .. }
                | ItemResult::FirmwareChanged { .. }
                | ItemResult::Skipped { .. } => write_result::Status::IoError,
            };
            // Only a revert that read the target back reports a value. An entry that closed
            // before this revert had nothing read from the modem here.
            let (readback, readback_absent) = match (item.readback(), &item.prev) {
                (Some(_), Value::Bytes(bytes)) => (bytes.clone(), false),
                (Some(_), Value::Absent) => (Vec::new(), true),
                (None, _) => (Vec::new(), false),
            };
            restore_report::Item {
                txn_id: item.txn,
                action_id: "restore_all".to_owned(),
                target: item.target.clone(),
                status: status as i32,
                readback,
                readback_absent,
            }
        })
        .collect();
    // While the log has damaged lines it refuses new writes. The run moved them to the quarantine
    // file when every entry was closed.
    if run.damaged_lines > 0 {
        items.push(match run.quarantine {
            Quarantine::Moved(moved) => {
                log::warn!(
                    "restore: {moved} damaged mutation log lines moved to the quarantine file"
                );
                log_problem("mutation_log_quarantined")
            }
            Quarantine::Kept(_) | Quarantine::NotNeeded => log_problem("mutation_log_damaged"),
        });
    } else if run.torn_tail {
        items.push(log_problem("mutation_log_damaged"));
    }
    items
}

/// The largest encoded `RestoreReport`. It stays below the frame limit with room for the frame
/// fields around the report, so a restore answer always encodes.
const RESTORE_REPORT_BUDGET: usize = 983_040;
const _: () = assert!(RESTORE_REPORT_BUDGET < MAX_FRAME_BYTES);

/// Keeps `report` within [`RESTORE_REPORT_BUDGET`], so that its frame always encodes and the
/// app always learns which entries were restored. The reverts already ran; only the report is
/// cut.
///
/// 1. Too large: the readback values are left out, item by item from the first, until it fits.
///    An item without its value still has its status; `readback_absent` stays as it was.
/// 2. Still too large (a very large number of items): items are left out from the end, and
///    one `restore_report_truncated` item with `STATUS_IO_ERROR` is added. The entries of the
///    items left out keep their state in the mutation log, so the next restore reports them.
fn bound_restore_report(mut report: RestoreReport) -> RestoreReport {
    let mut size = report.encoded_len();
    if size <= RESTORE_REPORT_BUDGET {
        return report;
    }
    // Each step lowers `size` by the change of one item only. The length prefix of a smaller
    // item is never longer, so `size` stays at or above the real encoded length.
    for item in &mut report.items {
        if size <= RESTORE_REPORT_BUDGET {
            break;
        }
        let before = item.encoded_len();
        item.readback = Vec::new();
        size = size.saturating_sub(before.saturating_sub(item.encoded_len()));
    }
    if size <= RESTORE_REPORT_BUDGET {
        return report;
    }
    let marker = log_problem("restore_report_truncated");
    // Room for the marker item: its length, plus its tag and length prefix.
    let budget = RESTORE_REPORT_BUDGET.saturating_sub(marker.encoded_len().saturating_add(16));
    while size > budget {
        let Some(item) = report.items.pop() else {
            break;
        };
        size = size.saturating_sub(item.encoded_len());
    }
    report.items.push(marker);
    report
}

/// One report item with `STATUS_IO_ERROR` for a problem of the whole mutation log.
fn log_problem(code: &str) -> restore_report::Item {
    restore_report::Item {
        action_id: "restore_all".to_owned(),
        target: code.to_owned(),
        status: write_result::Status::IoError as i32,
        ..restore_report::Item::default()
    }
}

/// Maps a profile refusal to the `CommandResult` status and code that answer `Configure`.
///
/// A message the app can fix (bad signature, wrong digest, bad field) is `STATUS_REFUSED`. A
/// failure inside the bridge (cache not loaded, storage error, damaged store, unusable key) is
/// `STATUS_ERROR`. Codes hold no identifiers and no profile content.
fn configure_refusal(err: &ServiceError) -> ConfigureRefusal {
    let refused = |error_code| ConfigureRefusal {
        status: command_result::Status::Refused,
        error_code,
    };
    let failed = |error_code| ConfigureRefusal {
        status: command_result::Status::Error,
        error_code,
    };
    match err {
        ServiceError::NotBooted => failed("profile_not_loaded"),
        ServiceError::Profile(profile) => match profile {
            ProfileError::EmptyProfile => refused("profile_empty"),
            ProfileError::ProfileTooLarge { .. } => refused("profile_too_large"),
            ProfileError::Unsigned => refused("profile_unsigned"),
            ProfileError::SignatureLength { .. } => refused("profile_signature_length"),
            ProfileError::BadSignature => refused("profile_signature_invalid"),
            ProfileError::BadAppUid { .. } => refused("app_uid_invalid"),
            ProfileError::CertPinLength { .. } => refused("cert_pin_length"),
            ProfileError::CertPinUnset => refused("cert_pin_unset"),
            ProfileError::BadQdbDigest { .. } => refused("qdb_digest_invalid"),
            ProfileError::QdbNotInProfile { .. } => refused("qdb_not_in_profile"),
            ProfileError::BadPublicKey => failed("profile_key_invalid"),
            ProfileError::Io { .. } => failed("profile_store_failed"),
            ProfileError::BadStore { .. } => failed("profile_store_damaged"),
        },
    }
}

/// The answer to `KIND_RECONNECT` for the link state `link_up`.
fn reconnect_answer(id: u64, link_up: bool) -> CommandResult {
    if link_up {
        command_result_of(id, command_result::Status::Ok, "")
    } else {
        command_result_of(id, command_result::Status::Error, "link_down")
    }
}

fn command_result_of(id: u64, status: command_result::Status, error_code: &str) -> CommandResult {
    CommandResult {
        id,
        status: status as i32,
        error_code: error_code.to_owned(),
        payload: Vec::new(),
        chunk: None,
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn the_ready_line_is_one_fixed_line() {
        let mut out = Vec::new();

        announce_ready(&mut out);

        assert_eq!(out, b"NJ_BRIDGE_READY\n");
    }

    #[test]
    fn a_closed_pipe_does_not_stop_the_ready_line_step() {
        struct Closed;
        impl std::io::Write for Closed {
            fn write(&mut self, _buf: &[u8]) -> std::io::Result<usize> {
                Err(std::io::ErrorKind::BrokenPipe.into())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }

        announce_ready(&mut Closed);
    }

    use super::*;

    use nj_backup::{Manifest, PartitionEntry};
    use nj_writer::gate::MutationKind;
    use nj_writer::log::entry::{Entry, EntryState};
    use std::sync::Mutex;

    use crate::wiring::wiring_writer::WriterService;
    use crate::wiring::wiring_writer::tests::FakePorts;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    fn temp_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
        use std::sync::atomic::{AtomicU64, Ordering};
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "nj-bridge-ipc-{tag}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    /// A handler with its own profile service, so tests do not share the daemon one.
    fn handler(dir: &Path) -> BridgeHandler {
        BridgeHandler {
            shutdown: ShutdownHandle::new(),
            state_dir: dir.to_path_buf(),
            profile: Box::leak(Box::new(ProfileService::new())),
            research: Box::leak(Box::new(ResearchMode::new(test_clock))),
            reads: ReadService::new(
                std::sync::Arc::new(crate::wiring::wiring_reads::tests::NoModem),
                Box::leak(Box::new(AtomicBool::new(false))),
            ),
            writer: Box::leak(Box::new(WriterService::new(FakePorts::new()))),
            firewall: shared::<dyn FirewallService>(Box::new(
                crate::wiring::wiring_firewall::NoFirewall,
            )),
            module: shared::<dyn ModuleService>(Box::new(
                crate::wiring::wiring_module::DaemonModule::new(dir.join("no-module"), None),
            )),
            probe_slot: Box::leak(Box::new(AtomicBool::new(false))),
            ext: crate::wiring::wiring_ext_state::ExtState::with_sources(std::sync::Arc::new(
                crate::wiring::wiring_ext_state::FixedSources,
            )),
            unsent_through_ms: 0,
        }
    }

    // The boot clock of the test handlers, one value for each test thread.
    thread_local! {
        static NOW: std::cell::Cell<i64> = const { std::cell::Cell::new(START_NS) };
    }

    const START_NS: i64 = 100_000_000_000;
    const LATER_NS: i64 = 131_000_000_000;

    fn test_clock() -> i64 {
        NOW.with(std::cell::Cell::get)
    }

    fn research_push(on: bool) -> Command {
        let payload = nj_proto::v1::ResearchModePayload {
            on,
            sent_elapsed_ns: START_NS,
            valid_ms: 30_000,
        };
        command_of(command::Kind::ResearchMode, payload.encode_to_vec())
    }

    #[test]
    fn reconnect_wakes_the_readers_and_answers_with_the_link_state() -> TestResult {
        let dir = temp_dir("reconnect")?;
        let mut handler = handler(&dir);
        let before = handler.shutdown.change_epoch();
        let result = handler.command(&command_of(command::Kind::Reconnect, Vec::new()));
        assert!(handler.shutdown.change_epoch() > before);
        assert_eq!(result.id, 42);
        // The health board is shared by the tests of this process, so either link state can
        // show here. The kind is never answered as unsupported.
        let up = result.status() == command_result::Status::Ok && result.error_code.is_empty();
        let down =
            result.status() == command_result::Status::Error && result.error_code == "link_down";
        assert!(up || down, "{result:?}");
        Ok(())
    }

    #[test]
    fn the_reconnect_answer_follows_the_link_state() {
        let up = reconnect_answer(7, true);
        assert_eq!(up.id, 7);
        assert_eq!(up.status(), command_result::Status::Ok);
        assert!(up.error_code.is_empty());
        let down = reconnect_answer(8, false);
        assert_eq!(down.id, 8);
        assert_eq!(down.status(), command_result::Status::Error);
        assert_eq!(down.error_code, "link_down");
    }

    #[test]
    fn research_mode_is_off_by_default_and_on_after_a_push() -> TestResult {
        let dir = temp_dir("research")?;
        let mut handler = handler(&dir);
        assert!(!handler.research.is_on());
        let result = handler.command(&research_push(true));
        assert_eq!(result.id, 42);
        assert_eq!(result.status(), command_result::Status::Ok);
        assert!(handler.research.is_on());
        let result = handler.command(&research_push(false));
        assert_eq!(result.status(), command_result::Status::Ok);
        assert!(!handler.research.is_on());
        Ok(())
    }

    #[test]
    fn research_mode_is_off_again_after_a_reconnect() -> TestResult {
        let dir = temp_dir("research-session")?;
        let mut handler = handler(&dir);
        handler.command(&research_push(true));
        handler.session_ended();
        assert!(!handler.research.is_on());
        handler.command(&research_push(true));
        handler.session_started();
        assert!(!handler.research.is_on());
        Ok(())
    }

    #[test]
    fn restore_reports_from_outside_the_app_go_out_once_after_the_connection_starts() -> TestResult
    {
        use nj_restore::report::{Source, write_report};
        use nj_restore::{Quarantine, RestoreRun};

        let dir = temp_dir("unsent-reports")?;
        let mut handler = handler(&dir);
        let run = RestoreRun {
            items: Vec::new(),
            damaged_lines: 0,
            torn_tail: false,
            quarantine: Quarantine::NotNeeded,
            log_error: None,
        };
        write_report(&dir, &run, Source::Cli, 5_000)?;

        let first = handler.unsent_reports();
        assert_eq!(first.len(), 1);
        assert_eq!(first.first().map(|report| report.request_id), Some(0));
        // A connection that ends before the send marks nothing: the report waits.
        assert_eq!(handler.unsent_reports().len(), 1);

        handler.reports_sent();

        assert!(handler.unsent_reports().is_empty());
        Ok(())
    }

    #[test]
    fn an_app_session_wakes_the_readers_that_wait_for_a_change() -> TestResult {
        let dir = temp_dir("session-wake")?;
        let mut handler = handler(&dir);
        let before = handler.shutdown.change_epoch();

        handler.session_started();

        assert!(
            handler.shutdown.change_epoch() > before,
            "a reader that failed to open its device tries again when the app connects"
        );
        Ok(())
    }

    #[test]
    fn research_mode_is_off_after_a_restart() -> TestResult {
        let dir = temp_dir("research-restart")?;
        handler(&dir).command(&research_push(true));
        // A new daemon has a new, empty state.
        assert!(!handler(&dir).research.is_on());
        Ok(())
    }

    #[test]
    fn research_mode_expires() -> TestResult {
        let dir = temp_dir("research-expiry")?;
        let mut handler = handler(&dir);
        handler.command(&research_push(true));
        assert!(handler.research.is_on());
        NOW.with(|now| now.set(LATER_NS));
        assert!(!handler.research.is_on());
        NOW.with(|now| now.set(START_NS));
        Ok(())
    }

    #[test]
    fn a_bad_research_push_is_refused_and_reads_off() -> TestResult {
        let dir = temp_dir("research-bad")?;
        let mut handler = handler(&dir);
        handler.command(&research_push(true));
        let result = handler.command(&command_of(command::Kind::ResearchMode, vec![0xFF, 0xFF]));
        assert_eq!(result.status(), command_result::Status::Refused);
        assert_eq!(result.error_code, "payload_invalid");
        assert!(!handler.research.is_on());
        Ok(())
    }

    const TOO_LARGE_REQUEST: usize = MAX_REQUEST_PAYLOAD_BYTES + 1;
    const TOO_LARGE_RESULT: usize = MAX_RESULT_PAYLOAD_BYTES + 1;

    fn command_of(kind: command::Kind, payload: Vec<u8>) -> Command {
        Command {
            id: 42,
            kind: kind as i32,
            payload,
            ..Command::default()
        }
    }

    fn partition(name: &str) -> Vec<u8> {
        PartitionPayload {
            partition: name.to_owned(),
        }
        .encode_to_vec()
    }

    #[test]
    fn a_probe_command_runs_the_read_only_probe_without_research_mode() -> TestResult {
        let dir = temp_dir("probe")?;
        let result = handler(&dir).command(&command_of(command::Kind::Probe, Vec::new()));
        assert_eq!(result.id, 42);
        // Another test can hold the one probe slot; only "busy" may refuse it.
        if result.status() == command_result::Status::Refused {
            assert_eq!(result.error_code, "probe_busy");
        } else {
            assert_eq!(result.status(), command_result::Status::Ok);
        }
        Ok(())
    }

    #[test]
    fn a_probe_command_with_a_payload_is_refused() -> TestResult {
        let dir = temp_dir("probe-payload")?;
        let result = handler(&dir).command(&command_of(command::Kind::Probe, vec![1]));
        assert_eq!(result.status(), command_result::Status::Refused);
        assert_eq!(result.error_code, "payload_not_expected");
        Ok(())
    }

    #[test]
    fn a_backup_command_checks_its_payload_and_the_backup_list() -> TestResult {
        let dir = temp_dir("backup")?;
        let mut handler = handler(&dir);
        let cases = [
            (vec![0; TOO_LARGE_REQUEST], "payload_too_large"),
            (vec![0xFF, 0xFF, 0xFF], "payload_invalid"),
            (partition("../modemst1"), "partition_invalid"),
            (partition("boot_a"), "partition_not_allowed"),
        ];
        for kind in [command::Kind::PartitionBackup, command::Kind::PartitionHash] {
            for (payload, code) in cases.clone() {
                let result = handler.command(&command_of(kind, payload));
                assert_eq!(
                    result.status(),
                    command_result::Status::Refused,
                    "{kind:?} {code}"
                );
                assert_eq!(result.error_code, code);
            }
        }
        Ok(())
    }

    #[test]
    fn hash_time_limits_are_bounded() {
        let default = Duration::from_millis(u64::from(HASH_DEFAULT_TIMEOUT_MS));
        let longest = Duration::from_millis(u64::from(HASH_MAX_TIMEOUT_MS));
        assert_eq!(hash_timeout(0), default);
        assert_eq!(hash_timeout(5), Duration::from_millis(5));
        assert_eq!(hash_timeout(u32::MAX), longest);
    }

    #[test]
    fn a_backup_request_reports_a_running_job_as_busy_and_a_failed_one_as_failed() {
        use wiring_backup::{JobPhase, JobStatus};
        let running = JobStatus {
            phase: JobPhase::Running,
            ..JobStatus::default()
        };
        assert_eq!(
            wait_backup_job(&running, true, Duration::ZERO).map(|_| ()),
            Err(TimedFailure::Busy)
        );
        let failed = JobStatus {
            phase: JobPhase::Failed,
            error_code: "no_space",
            ..JobStatus::default()
        };
        assert_eq!(
            wait_backup_job(&failed, false, Duration::ZERO).map(|_| ()),
            Err(TimedFailure::Failed)
        );
        let late = JobStatus {
            error_code: "backup_timeout",
            ..failed.clone()
        };
        assert_eq!(
            wait_backup_job(&late, false, Duration::ZERO).map(|_| ()),
            Err(TimedFailure::TimedOut)
        );
        let done = JobStatus {
            phase: JobPhase::Done,
            outcome: Some(outcome()),
            ..JobStatus::default()
        };
        assert!(matches!(
            wait_backup_job(&done, false, Duration::ZERO),
            Ok(Ok(_))
        ));
    }

    #[test]
    fn a_timed_job_reports_busy_and_timeout() {
        static SLOT: AtomicBool = AtomicBool::new(false);
        let (release_tx, release_rx) = mpsc::channel::<()>();
        let slow = run_with_timeout(&SLOT, Duration::from_millis(20), move || {
            let _ = release_rx.recv_timeout(Duration::from_secs(5));
        });
        assert_eq!(slow, Err(TimedFailure::TimedOut));
        // The first job still holds the slot.
        let busy = run_with_timeout(&SLOT, Duration::from_millis(20), || ());
        assert_eq!(busy, Err(TimedFailure::Busy));
        let _ = release_tx.send(());
        let mut freed = false;
        for _ in 0..200 {
            if !SLOT.load(Ordering::Acquire) {
                freed = true;
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(freed, "the slot was not freed after the job ended");
        assert_eq!(run_with_timeout(&SLOT, Duration::from_secs(5), || 7), Ok(7));
    }

    #[test]
    fn the_slot_is_free_when_the_caller_has_the_result() {
        static SLOT: AtomicBool = AtomicBool::new(false);
        // A caller that sends the next job at once after a result must never meet a busy slot.
        for round in 0..500_u32 {
            assert_eq!(
                run_with_timeout(&SLOT, Duration::from_secs(5), move || round),
                Ok(round),
            );
        }
    }

    #[test]
    fn a_probe_request_runs_the_read_only_probe_without_research_mode() -> TestResult {
        let dir = temp_dir("ext-probe")?;
        let request = ProbeRequest {
            request_id: 21,
            version: 1,
            timeout_ms: u32::MAX,
        };
        let result = handler(&dir).probe(&request);
        assert_eq!(result.request_id, 21);
        // Another test can hold the one probe slot; only "busy" may refuse it.
        if result.status() == ExtStatus::Refused {
            assert_eq!(result.error_code, "probe_busy");
        } else {
            assert_eq!(result.status(), ExtStatus::Ok);
        }
        Ok(())
    }

    #[test]
    fn a_probe_request_of_a_newer_version_is_unsupported() -> TestResult {
        let dir = temp_dir("ext-probe-version")?;
        let request = ProbeRequest {
            request_id: 22,
            version: 99,
            timeout_ms: 0,
        };
        let result = handler(&dir).probe(&request);
        assert_eq!(result.status(), ExtStatus::Unsupported);
        assert_eq!(result.error_code, "unsupported_version");
        Ok(())
    }

    #[test]
    fn a_backup_request_checks_its_version_and_every_name() -> TestResult {
        let dir = temp_dir("ext-backup")?;
        let mut handler = handler(&dir);
        let cases = [
            (
                99,
                vec!["modemst1"],
                ExtStatus::Unsupported,
                "unsupported_version",
            ),
            (
                1,
                vec!["modemst1", "../fsg"],
                ExtStatus::Refused,
                "partition_invalid",
            ),
            (
                1,
                vec!["modemst1", ""],
                ExtStatus::Refused,
                "partition_invalid",
            ),
            (
                1,
                vec!["boot_a"],
                ExtStatus::Refused,
                "partition_not_allowed",
            ),
        ];
        for (version, names, status, code) in cases {
            let request = BackupRequest {
                request_id: 31,
                version,
                partitions: names.iter().map(|name| (*name).to_owned()).collect(),
            };
            let result = handler.backup(&request);
            assert_eq!(result.request_id, 31);
            assert_eq!(result.status(), status, "{code}");
            assert_eq!(result.error_code, code);
            assert!(result.items.is_empty(), "{code}: nothing may be copied");
        }
        Ok(())
    }

    fn outcome() -> BackupOutcome {
        let entry = |partition: &str, verified| PartitionEntry {
            partition: partition.to_owned(),
            size: 4_096,
            sha256: [0xAB; 32],
            verified,
        };
        BackupOutcome {
            dir: PathBuf::from("backup").join("1700000000000"),
            manifest: Manifest {
                version: 1,
                ts_unix_ms: 1_700_000_000_000,
                modem_build: String::new(),
                partitions: vec![entry("modemst1", true), entry("modemst2", false)],
            },
        }
    }

    #[test]
    fn backup_items_report_each_requested_partition() {
        let requested = ["modemst1", "modemst2", "fsg"].map(str::to_owned);
        let result = backup_ext_result(41, &requested, Ok(Ok(outcome())));
        assert_eq!(result.request_id, 41);
        assert_eq!(result.status(), ExtStatus::Error);
        assert_eq!(result.error_code, "partition_not_copied");
        let items = &result.items;
        assert_eq!(items.len(), 3);
        assert_eq!(items[0].status(), ExtStatus::Ok);
        assert_eq!(items[0].sha256, vec![0xAB; 32]);
        assert_eq!(items[0].size_bytes, 4_096);
        assert_eq!(items[0].location, "1700000000000/modemst1.img");
        assert_eq!(items[1].status(), ExtStatus::Error);
        assert_eq!(items[1].error_code, "copy_not_verified");
        assert!(items[1].location.is_empty());
        assert_eq!(items[2].status(), ExtStatus::NotFound);
        assert_eq!(items[2].error_code, "partition_missing");

        let only_good = backup_ext_result(42, &["modemst1".to_owned()], Ok(Ok(outcome())));
        assert_eq!(only_good.status(), ExtStatus::Ok);
        assert!(only_good.error_code.is_empty());
    }

    #[test]
    fn backup_failures_have_no_items() {
        let requested = ["modemst1".to_owned()];
        let cases = [
            (TimedFailure::Busy, ExtStatus::Busy, "backup_busy"),
            (TimedFailure::TimedOut, ExtStatus::Timeout, "backup_timeout"),
            (TimedFailure::Failed, ExtStatus::Error, "backup_failed"),
        ];
        for (failure, status, code) in cases {
            let result = backup_ext_result(43, &requested, Err(failure));
            assert_eq!(result.status(), status);
            assert_eq!(result.error_code, code);
            assert!(result.items.is_empty());
        }
        let failed = backup_ext_result(44, &requested, Ok(Err(BackupError::NoPartitions)));
        assert_eq!(failed.status(), ExtStatus::Error);
        assert_eq!(failed.error_code, "backup_failed");
    }

    #[test]
    fn probe_time_limits_are_bounded_and_large_reports_are_cut() {
        assert_eq!(probe_timeout_ms(0), 0);
        assert_eq!(probe_timeout_ms(5), 5);
        assert_eq!(probe_timeout_ms(u32::MAX), PROBE_MAX_TIMEOUT_MS);
        let big = ProbeResult {
            request_id: 9,
            status: ExtStatus::Ok as i32,
            report: vec![0; TOO_LARGE_RESULT],
            ..ProbeResult::default()
        };
        let capped = cap_probe_result(big);
        assert_eq!(capped.request_id, 9);
        assert_eq!(capped.status(), ExtStatus::TooLarge);
        assert!(capped.report.is_empty());
    }

    #[test]
    fn backup_time_limits_are_bounded() {
        let default = Duration::from_millis(u64::from(BACKUP_DEFAULT_TIMEOUT_MS));
        let longest = Duration::from_millis(u64::from(BACKUP_MAX_TIMEOUT_MS));
        assert_eq!(backup_timeout(0), default);
        assert_eq!(backup_timeout(5), Duration::from_millis(5));
        assert_eq!(backup_timeout(u32::MAX), longest);
    }

    #[test]
    fn an_oversized_result_becomes_an_error_without_payload() {
        let big = CommandResult {
            id: 3,
            status: command_result::Status::Ok as i32,
            payload: vec![0; TOO_LARGE_RESULT],
            ..CommandResult::default()
        };
        let capped = cap_result(big);
        assert_eq!(capped.status(), command_result::Status::Error);
        assert_eq!(capped.error_code, "result_too_large");
        assert!(capped.payload.is_empty());
    }

    #[test]
    fn app_uid_comes_from_the_environment_first() -> TestResult {
        let uid = resolve_app_uid(Some(" 10234\n"), Path::new("/nonexistent/packages.list"))?;
        assert_eq!(uid, 10_234);
        Ok(())
    }

    #[test]
    fn a_bad_environment_uid_is_an_error_not_a_fallback() {
        let result = resolve_app_uid(Some("app"), Path::new("/nonexistent/packages.list"));
        assert!(result.is_err());
    }

    #[test]
    fn app_uid_falls_back_to_the_package_list() -> TestResult {
        let dir = temp_dir("pkg")?;
        let list = dir.join("packages.list");
        std::fs::write(
            &list,
            "com.example.other 10100 0 /data/user/0/x default:targetSdkVersion=34 none 0 1\n\
             dev.nightjar.mast 10234 0 /data/user/0/y default:targetSdkVersion=34 none 0 1\n",
        )?;
        assert_eq!(resolve_app_uid(None, &list)?, 10_234);
        Ok(())
    }

    #[test]
    fn a_missing_or_doubled_app_package_is_an_error() -> TestResult {
        let dir = temp_dir("pkg-bad")?;
        let list = dir.join("packages.list");
        std::fs::write(&list, "com.example.other 10100 0 /x default none 0 1\n")?;
        assert!(resolve_app_uid(None, &list).is_err());
        std::fs::write(
            &list,
            "dev.nightjar.mast 10234 0 /x default none 0 1\n\
             dev.nightjar.mast 10235 0 /y default none 0 1\n",
        )?;
        assert!(resolve_app_uid(None, &list).is_err());
        assert!(resolve_app_uid(None, &dir.join("absent.list")).is_err());
        Ok(())
    }

    #[test]
    fn uptime_parses_to_nanoseconds() {
        assert_eq!(parse_uptime_ns("12.34 56.78\n"), Some(12_340_000_000));
        assert_eq!(parse_uptime_ns("7 1"), Some(7_000_000_000));
        assert_eq!(parse_uptime_ns("0.000000001"), Some(1));
        assert_eq!(parse_uptime_ns(""), None);
        assert_eq!(parse_uptime_ns("-1.0"), None);
        assert_eq!(parse_uptime_ns("1.2x"), None);
        assert_eq!(parse_uptime_ns("99999999999999999999.0"), None);
    }

    #[test]
    fn every_write_is_refused_and_nothing_is_written() -> TestResult {
        let dir = temp_dir("write")?;
        let result = handler(&dir).write(&WriteRequest {
            txn_id: 9,
            ..WriteRequest::default()
        });
        assert_eq!(result.txn_id, 9);
        // The gate checks the request shape first: a request without a target stops there.
        assert_eq!(result.status(), write_result::Status::RefusedAllowlist);
        Ok(())
    }

    #[test]
    fn shutdown_command_requests_the_daemon_stop() -> TestResult {
        let dir = temp_dir("shutdown")?;
        let mut handler = handler(&dir);
        let result = handler.command(&Command {
            id: 4,
            kind: command::Kind::Shutdown as i32,
            ..Command::default()
        });
        assert_eq!(result.status(), command_result::Status::Ok);
        assert!(handler.shutdown.is_triggered());
        let other = handler.command(&Command {
            id: 5,
            kind: command::Kind::CaptureStart as i32,
            ..Command::default()
        });
        assert_eq!(other.id, 5);
        // Capture is served now; a start without a mask payload is refused.
        assert_eq!(other.status(), command_result::Status::Refused);
        Ok(())
    }

    #[test]
    fn read_kinds_reach_the_read_service() -> TestResult {
        let dir = temp_dir("reads")?;
        let mut handler = handler(&dir);
        let build = handler.command(&command_of(command::Kind::ExtBuildId, Vec::new()));
        assert_eq!(build.id, 42);
        assert_eq!(build.status(), command_result::Status::Error);
        assert_eq!(build.error_code, "modem_unavailable");
        let off_list = nj_proto::v1::EfsPathPayload {
            path: "policyman/test".to_owned(),
            max_bytes: 0,
        };
        let refused = handler.command(&command_of(
            command::Kind::EfsRead,
            off_list.encode_to_vec(),
        ));
        assert_eq!(refused.status(), command_result::Status::Refused);
        assert_eq!(refused.error_code, "path_invalid");
        Ok(())
    }

    #[test]
    fn the_status_kinds_answer_with_their_result_messages() -> TestResult {
        let dir = temp_dir("status-kinds")?;
        let mut handler = handler(&dir);
        let procs = handler.command(&command_of(command::Kind::RemoteprocState, Vec::new()));
        assert_eq!(procs.status(), command_result::Status::Ok);
        let procs = nj_proto::v1::RemoteprocStateResult::decode(procs.payload.as_slice())?;
        assert_eq!(procs.procs.len(), 1);
        let sockets = handler.command(&command_of(command::Kind::SocketAudit, Vec::new()));
        let sockets = nj_proto::v1::SocketAuditResult::decode(sockets.payload.as_slice())?;
        assert_eq!(sockets.holders.first().map(|h| h.pid), Some(77));
        let types = handler.command(&command_of(command::Kind::NetworkTypeGet, Vec::new()));
        let types = nj_proto::v1::NetworkTypeGetResult::decode(types.payload.as_slice())?;
        assert_eq!(types.sims.len(), 1);
        // A payload is refused.
        let refused = handler.command(&command_of(command::Kind::SocketAudit, vec![1]));
        assert_eq!(refused.status(), command_result::Status::Refused);
        Ok(())
    }

    #[test]
    fn the_capture_commands_need_the_mask_service() -> TestResult {
        let dir = temp_dir("capture-kinds")?;
        let mut handler = handler(&dir);
        // The mask service of this test is not started: a stop gets the answer of the mask kinds.
        let stop = handler.command(&command_of(command::Kind::CaptureStop, Vec::new()));
        assert_ne!(stop.status(), command_result::Status::Ok);
        // A bad payload is refused before the mask service is called.
        let bad = handler.command(&command_of(command::Kind::CaptureStart, vec![0xFF, 0xFF]));
        assert_eq!(bad.status(), command_result::Status::Refused);
        assert_eq!(bad.error_code, "payload_invalid");
        // The mask service of this test is not started: the answer is the one of the mask kinds.
        let payload = nj_proto::v1::CapturePayload {
            mask_set: nj_proto::v1::MaskSet::Standard as i32,
            ..nj_proto::v1::CapturePayload::default()
        }
        .encode_to_vec();
        let start = handler.command(&command_of(command::Kind::CaptureStart, payload));
        assert_ne!(start.status(), command_result::Status::Ok);
        Ok(())
    }

    #[test]
    fn a_file_read_stays_inside_the_state_folders() -> TestResult {
        let dir = temp_dir("file-read")?;
        std::fs::create_dir_all(dir.join("backup"))?;
        std::fs::write(dir.join("backup").join("m.json"), b"hello")?;
        std::fs::write(dir.join("outside.txt"), b"no")?;
        let mut handler = handler(&dir);
        let ask = |path: PathBuf| FileRead {
            request_id: 5,
            version: 1,
            path: path.to_string_lossy().into_owned(),
            offset: 0,
            max_bytes: 0,
        };
        let inside = handler.file_read(&ask(dir.join("backup").join("m.json")));
        assert_eq!(inside.status(), ExtStatus::Ok);
        assert_eq!(inside.data, b"hello".to_vec());
        assert!(inside.eof);
        let outside = handler.file_read(&ask(dir.join("outside.txt")));
        assert_eq!(outside.status(), ExtStatus::Refused);
        Ok(())
    }

    #[test]
    fn an_offline_decode_chunk_waits_for_the_last_chunk() {
        use nj_proto::v1::offline_decode_request::Format;
        let dir = temp_dir("offline").expect("dir");
        let mut handler = handler(&dir);
        let first = OfflineDecodeRequest {
            request_id: 8,
            version: 1,
            format: Format::Qmdl as i32,
            index: 0,
            data: Vec::new(),
            last: false,
        };
        assert!(handler.offline_decode(&first).is_empty());
        let wrong = OfflineDecodeRequest {
            index: 5,
            ..first.clone()
        };
        let results = handler.offline_decode(&wrong);
        assert_eq!(
            results.first().map(|r| r.error_code.as_str()),
            Some("chunk_out_of_order")
        );
    }

    #[test]
    fn kinds_without_an_implementation_are_unsupported() -> TestResult {
        let dir = temp_dir("unsupported")?;
        let mut handler = handler(&dir);
        for kind in [
            command::Kind::MaskApply,
            command::Kind::MaskRestore,
            // The server answers this kind before the handler; the handler has no ring.
            command::Kind::RingStats,
        ] {
            let result = handler.command(&command_of(kind, Vec::new()));
            assert_eq!(
                result.status(),
                command_result::Status::Unsupported,
                "{kind:?}"
            );
            assert_eq!(result.error_code, "not_available", "{kind:?}");
        }
        let unknown = handler.command(&Command {
            id: 3,
            kind: 999,
            ..Command::default()
        });
        assert_eq!(unknown.status(), command_result::Status::Unsupported);
        Ok(())
    }

    #[test]
    fn every_write_target_is_refused() -> TestResult {
        let dir = temp_dir("write-targets")?;
        let mut handler = handler(&dir);
        for txn_id in 1..=3_u64 {
            let result = handler.write(&WriteRequest {
                txn_id,
                request_id: txn_id,
                ..WriteRequest::default()
            });
            assert_eq!(result.status(), write_result::Status::RefusedAllowlist);
            assert!(result.readback.is_empty());
        }
        Ok(())
    }

    #[test]
    fn a_subscription_mask_set_that_is_not_a_profile_set_changes_nothing() -> TestResult {
        use crate::wiring::wiring_mask::{restart_counter, wanted_set};
        let dir = temp_dir("subscribe")?;
        let mut handler = handler(&dir);
        let before = restart_counter().load(std::sync::atomic::Ordering::Acquire);
        // No mask set, an unknown value and a custom mask change nothing.
        for mask_set in [
            nj_proto::v1::MaskSet::Unspecified as i32,
            99,
            nj_proto::v1::MaskSet::Custom as i32,
        ] {
            handler.subscribed(&Subscribe {
                mask_set,
                ..Subscribe::default()
            });
        }
        assert_eq!(wanted_set(), None);
        assert_eq!(
            restart_counter().load(std::sync::atomic::Ordering::Acquire),
            before
        );
        Ok(())
    }

    /// A writer that records each call. A revert of a target that starts with `bad:` fails, one
    /// that starts with `ban:` is refused, one that starts with `gone:` finds no open entry, and
    /// one that starts with `unrecorded:` is reverted without its `restored` line.
    #[derive(Default)]
    struct RecordingWriter {
        writes: Mutex<Vec<(u64, bool)>>,
        reverts: Mutex<Vec<(u64, String)>>,
    }

    impl Writer for RecordingWriter {
        fn write(&self, request: &WriteRequest, call: &WriteCall<'_>) -> WriteResult {
            self.writes
                .lock()
                .unwrap()
                .push((request.txn_id, call.profile.writes_enabled()));
            WriteResult {
                txn_id: request.txn_id,
                status: write_result::Status::Written as i32,
                readback: vec![9],
                readback_absent: false,
                request_id: request.request_id,
                old_value_not_saved: false,
            }
        }

        fn revert(&self, txn: u64, target: &str, _call: &WriteCall<'_>) -> RevertOutcome {
            self.reverts.lock().unwrap().push((txn, target.to_owned()));
            if target.starts_with("bad:") {
                RevertOutcome::Failed("fake failure")
            } else if target.starts_with("ban:") {
                RevertOutcome::Refused("fake refusal")
            } else if target.starts_with("gone:") {
                RevertOutcome::NotOpen
            } else if target.starts_with("unrecorded:") {
                RevertOutcome::Reverted { recorded: false }
            } else {
                RevertOutcome::Reverted { recorded: true }
            }
        }
    }

    fn recording_handler(dir: &Path) -> (BridgeHandler, &'static RecordingWriter) {
        let writer: &'static RecordingWriter = Box::leak(Box::new(RecordingWriter::default()));
        let mut handler = handler(dir);
        handler.writer = writer;
        (handler, writer)
    }

    fn log_entry(txn: u64, target: &str, prev: Value, state: EntryState) -> Entry {
        Entry {
            txn,
            ts: txn,
            kind: MutationKind::Efs2,
            target: target.to_owned(),
            prev,
            new: Value::Bytes(vec![2]),
            state,
        }
    }

    #[test]
    fn a_write_goes_to_the_writer() -> TestResult {
        let dir = temp_dir("write")?;
        let (mut handler, writer) = recording_handler(&dir);
        let request = WriteRequest {
            txn_id: 5,
            request_id: 6,
            ..WriteRequest::default()
        };

        let result = handler.write(&request);

        assert_eq!(result.status(), write_result::Status::Written);
        assert_eq!(result.request_id, 6);
        // No profile is loaded in the test handler, so writes are not enabled.
        assert_eq!(*writer.writes.lock().unwrap(), vec![(5, false)]);
        Ok(())
    }

    #[test]
    fn a_write_without_a_profile_is_refused_by_the_writer_without_a_modem_session() -> TestResult {
        let dir = temp_dir("write-refused")?;
        let mut handler = handler(&dir);
        let request = WriteRequest {
            txn_id: 5,
            target: Some(nj_proto::v1::write_request::Target::EfsPath(
                "/nv/item_files/nightjar_test".to_owned(),
            )),
            bytes: vec![1],
            expect_prev: Some(nj_proto::v1::write_request::ExpectPrev::PrevBytes(vec![0])),
            request_id: 6,
            ..WriteRequest::default()
        };

        let result = handler.write(&request);

        assert_ne!(result.status(), write_result::Status::Written);
        assert_eq!(result.txn_id, 5);
        assert_eq!(result.request_id, 6);
        Ok(())
    }

    #[test]
    fn restore_reverts_open_entries_newest_first() -> TestResult {
        let dir = temp_dir("restore-open")?;
        let mut log = MutationLog::open(&dir)?;
        let one = || Value::Bytes(vec![1]);
        log.append(&log_entry(
            1,
            "efs:/a",
            Value::Bytes(vec![7]),
            EntryState::Verified,
        ))?;
        log.append(&log_entry(2, "efs:/b", Value::Absent, EntryState::Pending))?;
        log.append(&log_entry(3, "bad:target", one(), EntryState::Verified))?;
        log.append(&log_entry(4, "ban:target", one(), EntryState::Verified))?;
        // Closed entries are not reverted again.
        log.append(&log_entry(5, "efs:/c", one(), EntryState::Verified))?;
        log.append(&log_entry(5, "efs:/c", one(), EntryState::Restored))?;
        let (mut handler, writer) = recording_handler(&dir);

        let report = handler.restore_all(&RestoreAll { request_id: 3 });

        let order: Vec<u64> = writer
            .reverts
            .lock()
            .unwrap()
            .iter()
            .map(|(txn, _)| *txn)
            .collect();
        assert_eq!(order, vec![4, 3, 2, 1]);
        let statuses: Vec<_> = report
            .items
            .iter()
            .map(restore_report::Item::status)
            .collect();
        assert_eq!(
            statuses,
            vec![
                write_result::Status::RefusedAllowlist,
                write_result::Status::IoError,
                write_result::Status::Written,
                write_result::Status::Written,
            ]
        );
        let last = report.items.last().unwrap();
        assert_eq!(last.readback, vec![7]);
        let absent = report.items.get(2).unwrap();
        assert!(absent.readback_absent);
        Ok(())
    }

    #[test]
    fn restore_reports_an_unreplayed_mutation_log() -> TestResult {
        let dir = temp_dir("restore")?;
        let mut handler = handler(&dir);
        let request = RestoreAll { request_id: 3 };
        assert!(handler.restore_all(&request).items.is_empty());
        std::fs::create_dir_all(dir.join("journal"))?;
        std::fs::write(dir.join(MUTATION_LOG), "")?;
        assert!(handler.restore_all(&request).items.is_empty());
        std::fs::write(dir.join(MUTATION_LOG), "{}\n")?;
        let report = handler.restore_all(&request);
        assert_eq!(report.request_id, 3);
        assert_eq!(report.items.len(), 1);
        let status = report.items.first().map(restore_report::Item::status);
        assert_eq!(status, Some(write_result::Status::IoError));
        Ok(())
    }

    #[test]
    fn the_handler_gives_a_restorer_that_reports_like_restore_all() -> TestResult {
        let dir = temp_dir("restorer")?;
        let mut handler = handler(&dir);
        let restorer = handler.restorer().ok_or("no restorer")?;
        let request = RestoreAll { request_id: 9 };
        assert!(restorer.restore_all(&request).items.is_empty());
        std::fs::create_dir_all(dir.join("journal"))?;
        std::fs::write(dir.join(MUTATION_LOG), "{}\n")?;
        let own = restorer.restore_all(&request);
        // The first run quarantines the damaged log; give the direct run the same input.
        std::fs::write(dir.join(MUTATION_LOG), "{}\n")?;
        let direct = handler.restore_all(&request);
        assert_eq!(own.request_id, 9);
        assert_eq!(own.items.len(), 1);
        assert_eq!(own.items, direct.items);
        Ok(())
    }

    /// Adds one complete line that does not parse to the mutation log.
    fn append_damaged_line(dir: &Path) -> std::io::Result<()> {
        use std::io::Write;
        let mut file = std::fs::OpenOptions::new()
            .append(true)
            .open(dir.join(MUTATION_LOG))?;
        file.write_all(b"{\"not\":\"an entry\"}\n")
    }

    #[test]
    fn restore_moves_damaged_lines_away_once_every_entry_is_closed() -> TestResult {
        let dir = temp_dir("restore-quarantine")?;
        let mut log = MutationLog::open(&dir)?;
        log.append(&log_entry(
            1,
            "efs:/a",
            Value::Bytes(vec![7]),
            EntryState::Verified,
        ))?;
        log.append(&log_entry(
            2,
            "gone:/b",
            Value::Bytes(vec![8]),
            EntryState::Verified,
        ))?;
        drop(log);
        append_damaged_line(&dir)?;
        assert_eq!(MutationLog::open(&dir)?.damaged_lines(), 1);
        let (mut handler, _writer) = recording_handler(&dir);

        let report = handler.restore_all(&RestoreAll { request_id: 3 });

        let last = report.items.last().unwrap();
        assert_eq!(last.target, "mutation_log_quarantined");
        assert_eq!(last.status(), write_result::Status::IoError);
        // The log takes new writes again, and the damaged line is kept for a person to read.
        assert_eq!(MutationLog::open(&dir)?.damaged_lines(), 0);
        assert!(
            dir.join("journal")
                .join(nj_writer::log::QUARANTINE_FILE)
                .exists()
        );
        Ok(())
    }

    #[test]
    fn restore_keeps_damaged_lines_while_an_entry_is_still_open() -> TestResult {
        for (tag, target) in [
            ("restore-damaged-failed", "bad:/a"),
            ("restore-damaged-refused", "ban:/a"),
            ("restore-damaged-unrecorded", "unrecorded:/a"),
        ] {
            let dir = temp_dir(tag)?;
            let mut log = MutationLog::open(&dir)?;
            log.append(&log_entry(
                1,
                target,
                Value::Bytes(vec![7]),
                EntryState::Verified,
            ))?;
            drop(log);
            append_damaged_line(&dir)?;
            let (mut handler, _writer) = recording_handler(&dir);

            let report = handler.restore_all(&RestoreAll { request_id: 3 });

            let last = report.items.last().unwrap();
            assert_eq!(last.target, "mutation_log_damaged", "{target}");
            assert_eq!(last.status(), write_result::Status::IoError);
            assert_eq!(MutationLog::open(&dir)?.damaged_lines(), 1, "{target}");
            assert!(
                !dir.join("journal")
                    .join(nj_writer::log::QUARANTINE_FILE)
                    .exists()
            );
        }
        Ok(())
    }

    #[test]
    fn an_entry_closed_before_the_revert_reports_no_read_back_value() -> TestResult {
        let dir = temp_dir("restore-not-open")?;
        let mut log = MutationLog::open(&dir)?;
        log.append(&log_entry(
            1,
            "gone:/a",
            Value::Bytes(vec![7]),
            EntryState::Verified,
        ))?;
        log.append(&log_entry(
            2,
            "gone:/b",
            Value::Absent,
            EntryState::Verified,
        ))?;
        log.append(&log_entry(
            3,
            "efs:/c",
            Value::Bytes(vec![9]),
            EntryState::Verified,
        ))?;
        let (mut handler, _writer) = recording_handler(&dir);

        let report = handler.restore_all(&RestoreAll { request_id: 3 });

        assert_eq!(report.items.len(), 3);
        for item in &report.items {
            assert_eq!(item.status(), write_result::Status::Written);
        }
        // Newest first: the reverted entry carries its value, the closed ones carry nothing.
        assert_eq!(report.items[0].readback, vec![9]);
        for item in &report.items[1..] {
            assert!(item.readback.is_empty(), "{}", item.target);
            assert!(!item.readback_absent, "{}", item.target);
        }
        Ok(())
    }

    fn report_of(items: usize, value_bytes: usize) -> RestoreReport {
        RestoreReport {
            request_id: 4,
            items: (0..items)
                .map(|i| restore_report::Item {
                    txn_id: i as u64,
                    action_id: "restore_all".to_owned(),
                    target: format!("efs:/nv/item_files/test/{i}"),
                    status: write_result::Status::Written as i32,
                    readback: vec![0xA5; value_bytes],
                    readback_absent: false,
                })
                .collect(),
        }
    }

    fn encodes(report: RestoreReport) -> bool {
        let frame = nj_ipc::session::body(nj_proto::v1::frame::Body::RestoreReport(report));
        nj_ipc::encode_frame(&frame).is_ok()
    }

    #[test]
    fn a_small_restore_report_is_unchanged() {
        let report = report_of(3, 64);
        assert_eq!(bound_restore_report(report.clone()), report);
    }

    #[test]
    fn a_restore_report_with_large_values_drops_values_and_keeps_every_item() {
        // Twenty values of the largest log size: about 1.3 MiB before the bound.
        let report = report_of(20, 65_536);
        assert!(!encodes(report.clone()));

        let bounded = bound_restore_report(report);

        assert!(bounded.encoded_len() <= RESTORE_REPORT_BUDGET);
        assert_eq!(bounded.items.len(), 20);
        assert!(
            bounded
                .items
                .iter()
                .all(|i| i.status() == write_result::Status::Written)
        );
        // Values are dropped from the first item only as far as needed.
        assert!(bounded.items.first().unwrap().readback.is_empty());
        assert_eq!(bounded.items.last().unwrap().readback.len(), 65_536);
        assert!(encodes(bounded));
    }

    #[test]
    fn a_journal_sync_with_a_bad_target_keeps_the_rest_and_names_the_bad_one() {
        use nj_proto::v1::JournalMirror;
        use nj_proto::v1::journal_mirror::Entry;
        use prost::Message as _;

        let dir = std::env::temp_dir().join(format!("nj-ipc-sync-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let entry = |target: &str| Entry {
            txn_id: 1,
            action_id: "test".to_owned(),
            target: target.to_owned(),
            state: nj_proto::v1::enforcement_event::Phase::Applied as i32,
            ..Entry::default()
        };
        let mirror = JournalMirror {
            entries: vec![
                entry("oplus_freezer:dev.nightjar.mast"),
                entry("package:com.example.logger"),
            ],
        };
        let result = journal_sync_result(&dir, 7, &mirror.encode_to_vec());
        assert_eq!(result.id, 7);
        assert_eq!(result.status, command_result::Status::Ok as i32);
        assert_eq!(result.payload, b"oplus_freezer:dev.nightjar.mast\n");
        assert!(
            std::fs::read_to_string(dir.join(super::super::wiring_framework::STORE))
                .unwrap()
                .contains("package:com.example.logger")
        );

        let clean = JournalMirror {
            entries: vec![entry("package:com.example.other")],
        };
        let result = journal_sync_result(&dir, 8, &clean.encode_to_vec());
        assert_eq!(result.status, command_result::Status::Ok as i32);
        assert!(result.payload.is_empty());

        let refused = journal_sync_result(&dir, 9, &[0xFF, 0xFF]);
        assert_eq!(refused.status, command_result::Status::Refused as i32);
        assert_eq!(refused.error_code, "payload_invalid");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_restore_report_with_too_many_items_is_cut_with_a_marker() {
        // Targets alone pass the budget: about 70 bytes per item.
        let report = report_of(30_000, 0);
        assert!(report.encoded_len() > RESTORE_REPORT_BUDGET);

        let bounded = bound_restore_report(report);

        assert!(bounded.encoded_len() <= RESTORE_REPORT_BUDGET);
        assert!(bounded.items.len() < 30_000);
        let last = bounded.items.last().unwrap();
        assert_eq!(last.target, "restore_report_truncated");
        assert_eq!(last.status(), write_result::Status::IoError);
        assert_eq!(bounded.items.first().unwrap().txn_id, 0);
        assert!(encodes(bounded));
    }

    #[test]
    fn the_launcher_pin_replaces_the_built_in_pin() -> TestResult {
        let text = "00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF";
        let config = auth_config(10_123, Some(text))?;
        let expected = CertPin::parse(text).map_err(|_| "test pin")?;
        assert_eq!(
            PeerAuthenticator::new(config).pin_bytes(),
            *expected.as_bytes()
        );
        Ok(())
    }

    #[test]
    fn without_a_launcher_pin_the_built_in_pin_stays() -> TestResult {
        let config = auth_config(10_123, None)?;
        let built = CertPin::compiled().map_err(|_| "built pin")?;
        assert_eq!(
            PeerAuthenticator::new(config).pin_bytes(),
            *built.as_bytes()
        );
        Ok(())
    }

    #[test]
    fn the_pin_file_is_read_trimmed_and_capped() -> TestResult {
        let dir = temp_dir("pin-file")?;
        let path = dir.join(CERT_PIN_FILE);
        assert_eq!(read_pin_file(&path), None);
        std::fs::write(&path, "  ab:cd  \n")?;
        assert_eq!(read_pin_file(&path).as_deref(), Some("ab:cd"));
        std::fs::write(&path, "a".repeat(300))?;
        assert_eq!(read_pin_file(&path), None);
        std::fs::write(&path, "\n")?;
        assert_eq!(read_pin_file(&path), None);
        Ok(())
    }

    #[test]
    fn a_broken_launcher_pin_is_refused() {
        assert!(auth_config(10_123, Some("not a digest")).is_err());
        assert!(auth_config(10_123, Some("abcd")).is_err());
    }

    /// A message whose signature is not valid for the data key.
    fn forged() -> Configure {
        Configure {
            profile_bytes: b"{\"profile\":\"x\"}".to_vec(),
            profile_sig: vec![0; 64],
            app_uid: 10_123,
            cert_pin: vec![0xAB; 32],
            ..Configure::default()
        }
    }

    #[test]
    fn configure_before_the_boot_load_is_a_bridge_error() -> TestResult {
        let dir = temp_dir("configure-unbooted")?;
        let refusal = handler(&dir).configure(&forged());
        assert_eq!(
            refusal,
            Err(ConfigureRefusal {
                status: command_result::Status::Error,
                error_code: "profile_not_loaded",
            })
        );
        Ok(())
    }

    #[test]
    fn configure_with_a_bad_signature_is_refused_and_nothing_changes() -> TestResult {
        let dir = temp_dir("configure-forged")?;
        let mut handler = handler(&dir);
        assert_eq!(handler.profile.boot(&dir), BootOutcome::NothingStored);
        assert_eq!(
            handler.configure(&forged()),
            Err(ConfigureRefusal {
                status: command_result::Status::Refused,
                error_code: "profile_signature_invalid",
            })
        );
        let mut unsigned = forged();
        unsigned.profile_sig.clear();
        assert_eq!(
            handler.configure(&unsigned).map_err(|r| r.error_code),
            Err("profile_unsigned")
        );
        assert_eq!(handler.profile.app(), None);
        assert!(!handler.profile.active().writes_enabled());
        Ok(())
    }

    #[test]
    fn bridge_side_profile_failures_are_errors_not_refusals() {
        let storage = [
            ServiceError::NotBooted,
            ServiceError::Profile(ProfileError::BadPublicKey),
            ServiceError::Profile(ProfileError::io(
                "profile write",
                std::io::Error::from(std::io::ErrorKind::Other),
            )),
            ServiceError::Profile(ProfileError::BadStore { detail: "test" }),
        ];
        for err in &storage {
            assert_eq!(
                configure_refusal(err).status,
                command_result::Status::Error,
                "{err}"
            );
        }
        let message = [
            ProfileError::EmptyProfile,
            ProfileError::ProfileTooLarge { len: 2, limit: 1 },
            ProfileError::Unsigned,
            ProfileError::SignatureLength { len: 63 },
            ProfileError::BadSignature,
            ProfileError::BadAppUid { uid: 0 },
            ProfileError::CertPinLength { len: 31 },
            ProfileError::CertPinUnset,
            ProfileError::BadQdbDigest { detail: "test" },
            ProfileError::QdbNotInProfile { index: 1 },
        ];
        for err in message {
            assert!(err.is_message_error());
            let refusal = configure_refusal(&ServiceError::Profile(err));
            assert_eq!(refusal.status, command_result::Status::Refused);
        }
    }
}
