//! Wiring of the device probe for the app.
//!
//! The probe component adds no transport, decoder, normalizer or sink, so [`register`] adds
//! nothing to the registry. The IPC request handler uses these functions:
//!
//! * [`probe_result`] answers a `ProbeRequest` with a `ProbeResult` that holds the encoded
//!   `ProbeReport`.
//! * [`probe_command_result`] answers a `KIND_PROBE` command with a `CommandResult` that holds
//!   the same encoded `ProbeReport`.
//!
//! Both run the same read-only probe as the `nightjar-mast-probe` tool ([`nj_probe::collect`]) and
//! map its report to the contract `ProbeReport`. The read-only file, QRTR, DIAG build and HAL
//! steps, and the read-only walk of the modem file system tree, run on every request. The app
//! owns Research mode: the bridge keeps no copy of it for the probe. Inside
//! the bridge, the probe never touches the DIAG log mask: the masks are locked before the first
//! modem request and the OTA sample is off, because the bridge owns the mask. So the
//! over-the-air plaintext flag of the report stays false ("not known") here. Only one probe
//! runs at a time. A probe that does not end in its time limit is told to stop and the request
//! gets a time-out; the probe thread then ends its file steps and frees the slot.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::time::Duration;

use nj_probe::{Modem, ProbeOptions, Report, RootFs, collect_with_stop};
use nj_proto::v1::probe_report::QrtrService;
use nj_proto::v1::{
    CommandResult, ExtStatus, ProbeReport, ProbeRequest, ProbeResult, command_result,
};
use prost::Message;

use super::Registry;

/// The time limit when the request gives none.
pub(crate) const DEFAULT_TIMEOUT_MS: u32 = 60_000;

/// The longest time limit. A larger request value is cut to this one.
pub(crate) const MAX_TIMEOUT_MS: u32 = 600_000;

/// The `ProbeResult` message version that this bridge sends.
pub(crate) const RESULT_VERSION: u32 = 1;

/// The highest `ProbeRequest` message version that this bridge reads.
pub(crate) const MAX_REQUEST_VERSION: u32 = 1;

/// The draft profile value for an OTA stream in plaintext.
const OTA_PLAINTEXT: &str = "plaintext";

/// True while a probe runs. One probe at a time.
static RUNNING: AtomicBool = AtomicBool::new(false);

/// The one-probe slot of the daemon. A handler holds its slot, so that tests never share it.
pub(crate) fn daemon_slot() -> &'static AtomicBool {
    &RUNNING
}

/// The probe component adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// Why a probe gave no report. Each value has a stable error code without identifiers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ProbeFailure {
    /// Another probe runs.
    Busy,
    /// The request version is newer than this bridge reads.
    UnsupportedVersion,
    /// The probe did not end in its time limit.
    TimedOut,
    /// The probe thread did not start or ended without a report.
    Failed,
}

impl ProbeFailure {
    /// The error code for the app.
    pub(crate) fn code(self) -> &'static str {
        match self {
            Self::Busy => "probe_busy",
            Self::UnsupportedVersion => "unsupported_version",
            Self::TimedOut => "probe_timeout",
            Self::Failed => "probe_failed",
        }
    }

    fn ext_status(self) -> ExtStatus {
        match self {
            Self::Busy => ExtStatus::Refused,
            Self::UnsupportedVersion => ExtStatus::Unsupported,
            Self::TimedOut => ExtStatus::Timeout,
            Self::Failed => ExtStatus::Error,
        }
    }

    fn command_status(self) -> command_result::Status {
        match self {
            Self::Busy => command_result::Status::Refused,
            Self::UnsupportedVersion => command_result::Status::Unsupported,
            Self::TimedOut => command_result::Status::Timeout,
            Self::Failed => command_result::Status::Error,
        }
    }
}

/// Maps the probe report to the contract `ProbeReport`.
///
/// Fields that the probe does not measure keep their empty value: no database digests, no
/// vendor radio interface IDs, no SIM count, and no write test (the probe never writes).
pub(crate) fn to_contract(report: &Report) -> ProbeReport {
    let evidence = &report.evidence;
    if !report.draft.backend.is_empty() {
        crate::backend::set_active(report.draft.backend);
    }
    ProbeReport {
        chipset: report.draft.chipset.to_owned(),
        qrtr_services: evidence
            .qrtr
            .servers
            .iter()
            .map(|server| QrtrService {
                service: server.service,
                version: server.version,
                node: server.node,
                port: server.port,
            })
            .collect(),
        diag_reachable: evidence.diag.reachable,
        ota_plaintext: report.draft.ota_logs == OTA_PLAINTEXT,
        ext_build_id: evidence
            .diag
            .ext_build_id
            .as_ref()
            .map(|build| build.build_id.clone())
            .unwrap_or_default(),
        efs_readable: evidence.efs.listings > evidence.efs.failed,
        efs_writable_nonmutating: false,
        iradio_version: evidence.hal.iradio_version.clone().unwrap_or_default(),
        ..ProbeReport::default()
    }
}

/// The real modem of this platform.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn device_modem() -> Box<dyn Modem> {
    Box::new(nj_probe::qualcomm::QualcommModem::new())
}

/// No modem on other hosts.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn device_modem() -> Box<dyn Modem> {
    Box::new(nj_probe::NoModem)
}

/// Runs the probe on the device with the time limit `timeout_ms` (0 is [`DEFAULT_TIMEOUT_MS`],
/// at most [`MAX_TIMEOUT_MS`]).
pub(crate) fn run_device_probe(
    slot: &'static AtomicBool,
    timeout_ms: u32,
) -> Result<ProbeReport, ProbeFailure> {
    run_probe(slot, timeout_ms, || {
        (RootFs::new("/"), device_modem())
    })
}

/// The time limit for a request value.
pub(crate) fn effective_timeout(timeout_ms: u32) -> Duration {
    let ms = match timeout_ms {
        0 => DEFAULT_TIMEOUT_MS,
        ms => ms.min(MAX_TIMEOUT_MS),
    };
    Duration::from_millis(u64::from(ms))
}

/// Frees the one-probe slot when the probe ends, also on a panic.
struct SlotGuard(&'static AtomicBool);

impl Drop for SlotGuard {
    fn drop(&mut self) {
        self.0.store(false, Ordering::Release);
    }
}

/// The probe steps. The OTA sample is always off, because the bridge owns the DIAG mask. The EFS
/// walk only reads.
pub(crate) const fn probe_options() -> ProbeOptions {
    ProbeOptions {
        ota_seconds: 0,
        efs_walk: true,
    }
}

/// Runs the probe with the file system and modem that `open` makes on the probe thread. `slot`
/// is the one-probe slot: the daemon passes [`RUNNING`], and each test its own, so that tests
/// that run in parallel never share a slot.
fn run_probe<F>(
    slot: &'static AtomicBool,
    timeout_ms: u32,
    open: F,
) -> Result<ProbeReport, ProbeFailure>
where
    F: FnOnce() -> (RootFs, Box<dyn Modem>) + Send + 'static,
{
    let options = probe_options();
    if slot
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return Err(ProbeFailure::Busy);
    }
    let stop = Arc::new(AtomicBool::new(false));
    let thread_stop = Arc::clone(&stop);
    let (tx, rx) = mpsc::sync_channel::<Report>(1);
    let spawned = std::thread::Builder::new()
        .name("nj-probe".to_owned())
        .spawn(move || {
            let slot_guard = SlotGuard(slot);
            let (fs, mut modem) = open();
            // The bridge already runs, so the probe would refuse the sample anyway.
            let report = collect_with_stop(&fs, modem.as_mut(), options, &thread_stop);
            drop(modem);
            // Free the slot before the report goes out, so the caller that gets the report can
            // start the next probe at once.
            drop(slot_guard);
            // The receiver is gone after a time-out; the report is then dropped.
            let _ = tx.send(report);
        });
    if spawned.is_err() {
        slot.store(false, Ordering::Release);
        return Err(ProbeFailure::Failed);
    }
    match rx.recv_timeout(effective_timeout(timeout_ms)) {
        Ok(report) => Ok(to_contract(&report)),
        Err(mpsc::RecvTimeoutError::Timeout) => {
            stop.store(true, Ordering::SeqCst);
            Err(ProbeFailure::TimedOut)
        }
        Err(mpsc::RecvTimeoutError::Disconnected) => Err(ProbeFailure::Failed),
    }
}

/// Answers one `ProbeRequest`.
pub(crate) fn probe_result(slot: &'static AtomicBool, request: &ProbeRequest) -> ProbeResult {
    let outcome = if request.version > MAX_REQUEST_VERSION {
        Err(ProbeFailure::UnsupportedVersion)
    } else {
        run_device_probe(slot, request.timeout_ms)
    };
    result_of(request.request_id, outcome)
}

/// Builds the `ProbeResult` for one outcome.
pub(crate) fn result_of(
    request_id: u64,
    outcome: Result<ProbeReport, ProbeFailure>,
) -> ProbeResult {
    match outcome {
        Ok(report) => ProbeResult {
            request_id,
            version: RESULT_VERSION,
            status: ExtStatus::Ok as i32,
            error_code: String::new(),
            report: report.encode_to_vec(),
        },
        Err(failure) => ProbeResult {
            request_id,
            version: RESULT_VERSION,
            status: failure.ext_status() as i32,
            error_code: failure.code().to_owned(),
            report: Vec::new(),
        },
    }
}

/// Answers one `KIND_PROBE` command with id `id`, with the default time limit.
#[allow(
    dead_code,
    reason = "called by the IPC request handler once it serves the probe command kind"
)]
pub(crate) fn probe_command_result(slot: &'static AtomicBool, id: u64) -> CommandResult {
    command_result_of(id, run_device_probe(slot, 0))
}

/// Builds the `CommandResult` for one outcome.
pub(crate) fn command_result_of(
    id: u64,
    outcome: Result<ProbeReport, ProbeFailure>,
) -> CommandResult {
    match outcome {
        Ok(report) => CommandResult {
            id,
            status: command_result::Status::Ok as i32,
            error_code: String::new(),
            payload: report.encode_to_vec(),
            // A probe report is small: it always fits in one result.
            chunk: None,
        },
        Err(failure) => CommandResult {
            id,
            status: failure.command_status() as i32,
            error_code: failure.code().to_owned(),
            payload: Vec::new(),
            chunk: None,
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    use nj_probe::NoModem;

    /// A one-probe slot of its own for one test.
    fn new_slot() -> &'static AtomicBool {
        Box::leak(Box::new(AtomicBool::new(false)))
    }

    fn empty_root() -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("nj-probe-wiring-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        dir
    }

    fn no_modem() -> (RootFs, Box<dyn Modem>) {
        (RootFs::new(empty_root()), Box::new(NoModem))
    }

    #[test]
    fn register_adds_nothing() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty());
        assert!(registry.transports().is_empty());
        assert!(registry.normalizers().is_empty());
        assert!(registry.sinks().is_empty());
    }

    #[test]
    fn the_read_only_probe_runs_without_any_research_state() {
        let result = result_of(7, run_probe(new_slot(), 0, no_modem));
        assert_eq!(result.request_id, 7);
        assert_eq!(result.status(), ExtStatus::Ok);
        assert!(result.error_code.is_empty());
    }

    #[test]
    fn the_efs_walk_always_runs_and_the_ota_sample_stays_off() {
        assert!(probe_options().efs_walk);
        assert_eq!(probe_options().ota_seconds, 0);
    }

    #[test]
    fn a_probe_without_a_modem_gives_the_same_report_over_both_paths()
    -> Result<(), prost::DecodeError> {
        let slot = new_slot();
        let report = run_probe(slot, 0, no_modem);
        let Ok(report) = report else {
            panic!("probe failed: {report:?}");
        };
        // No QRTR on the empty host: no services, DIAG not reachable, nothing written.
        assert!(report.qrtr_services.is_empty());
        assert!(!report.diag_reachable);
        assert!(!report.ota_plaintext);
        assert!(!report.efs_writable_nonmutating);
        let result = result_of(9, Ok(report.clone()));
        assert_eq!(result.status(), ExtStatus::Ok);
        assert_eq!(result.version, RESULT_VERSION);
        assert_eq!(ProbeReport::decode(result.report.as_slice())?, report);
        let command = command_result_of(3, Ok(report.clone()));
        assert_eq!(command.id, 3);
        assert_eq!(command.status(), command_result::Status::Ok);
        assert_eq!(ProbeReport::decode(command.payload.as_slice())?, report);
        // The slot is free again.
        assert!(!slot.load(Ordering::Acquire));
        Ok(())
    }

    #[test]
    fn a_second_probe_is_refused_while_one_runs() {
        let slot = new_slot();
        slot.store(true, Ordering::Release);
        let busy = run_probe(slot, 0, no_modem);
        slot.store(false, Ordering::Release);
        assert_eq!(busy, Err(ProbeFailure::Busy));
        assert_eq!(
            command_result_of(1, busy).status(),
            command_result::Status::Refused
        );
    }

    #[test]
    fn a_slow_probe_times_out_and_frees_the_slot_later() {
        let slot = new_slot();
        let (release_tx, release_rx) = mpsc::channel::<()>();
        let slow = move || {
            let _ = release_rx.recv_timeout(Duration::from_secs(5));
            no_modem()
        };
        let outcome = run_probe(slot, 50, slow);
        assert_eq!(outcome, Err(ProbeFailure::TimedOut));
        assert_eq!(result_of(2, outcome).status(), ExtStatus::Timeout);
        assert!(slot.load(Ordering::Acquire));
        let _ = release_tx.send(());
        for _ in 0..500 {
            if !slot.load(Ordering::Acquire) {
                return;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        panic!("the probe slot was not freed");
    }

    #[test]
    fn newer_request_versions_are_unsupported() {
        let request = ProbeRequest {
            request_id: 5,
            version: MAX_REQUEST_VERSION.saturating_add(1),
            timeout_ms: 0,
        };
        let result = probe_result(new_slot(), &request);
        assert_eq!(result.status(), ExtStatus::Unsupported);
        assert_eq!(result.error_code, "unsupported_version");
    }

    #[test]
    fn time_limits() {
        assert_eq!(effective_timeout(0), Duration::from_millis(60_000));
        assert_eq!(effective_timeout(1_500), Duration::from_millis(1_500));
        assert_eq!(effective_timeout(u32::MAX), Duration::from_millis(600_000));
    }
}
