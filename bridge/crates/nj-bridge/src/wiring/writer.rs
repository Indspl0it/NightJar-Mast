//! Wiring of the guarded writer executors.
//!
//! The writer adds no transport, decoder, normalizer or sink, so [`register`] adds nothing to the
//! registry. The IPC request handler uses it through [`WRITER`] and the [`Writer`] trait:
//!
//! * [`Writer::write`] runs one `WriteRequest`. The gate runs first (the IMEI ban,
//!   transaction), before any modem session opens. Then the executor runs the gate again and the
//!   write with its prior-value check, mutation log, read-back and revert. A modem file goes to
//!   the EFS2 executor, a QMI message to the QMI executor, and the allowed network types to the
//!   system command executor ([`super::wiring_exec`]). The PDC configuration selection goes to
//!   the PDC executor. Every other target is refused: this build has no executor for it.
//!
//!   A research QMI write (the action ID of a research write and a QMI target) goes to the
//!   research QMI executor before any of those. It is not recorded in the mutation log, so no log
//!   is opened for it. It runs outside the lock of the ports, under the lock of its own executor,
//!   so a research send that waits for the modem never holds a feature write back. The gate
//!   reads research mode when the request comes ([`WriterService::with_research`]): a research
//!   write is refused while research mode is off.
//! * [`Writer::revert`] puts back the prior value of one open mutation log entry. The active
//!   profile does not change it: the prior value goes back to the target that the entry
//!   records. The executor still checks the IMEI ban, reads the current value and reads back
//!   the prior value.
//!
//! Modem access goes through [`WriterPorts`]. The daemon uses [`DaemonPorts`]: each EFS2 call
//! opens its own DIAG command channel and closes it at the end, so a modem restart between
//! writes leaves no stale session. The QMI executor holds the one QMI writer key of the process
//! for the life of the bridge; its NAS client is made again when it is closed. The modem build
//! is read for every write. Tests use fake ports.
//!
//! The mutation log is opened for each call, so its damage state is always read fresh from disk.

use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use log::warn;
use nj_core::{BridgeError, Transport};
use nj_diag::cmd::{DiagChannel, DiagError};
use nj_efs2::{Efs2Client, Efs2Port, PortError};
use nj_profile::ActiveProfile;
use nj_proto::v1::write_request::Target;
use nj_proto::v1::write_result::Status;
use nj_proto::v1::{WriteRequest, WriteResult};
use nj_qmi::{QmiClient, QmiService, resolve_on_modem};
use nj_qrtr::{DEFAULT_LOOKUP_TIMEOUT, QrtrSocket, QrtrTransport, lookup_service};
use nj_restore::Current;
use nj_writer::efs2::{Efs2Executor, ExecEnv, RevertOutcome, TARGET_PREFIX};
use nj_writer::gate::{self, GateContext};
use nj_writer::log::MutationLog;
use nj_writer::overlay::{self, OverlayWriter};
use nj_writer::pdc::{KeyedPdc, PdcExecutor, PdcFailure, PdcPort, is_select_request, select_target};
use nj_writer::qmi::{KeyedNas, NasPort, QmiExecutor};
use nj_writer::research_qmi::{
    KeyedResearchQmi, ResearchFailure, ResearchQmiExecutor, ResearchQmiPort, SEND_TIMEOUT,
};
use nj_writer::system::{NETWORK_TYPE_TARGET_PREFIX, SystemExecutor, SystemPort};

use super::Registry;
use super::wiring_exec::DaemonSystemPort;
use super::wiring_research::research_mode_for_writer;

/// The writer adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// The guarded writer of the daemon. The gate reads research mode from the state that the app
/// pushes.
pub(crate) static WRITER: WriterService<DaemonPorts> =
    WriterService::with_research(DaemonPorts::new(), research_mode_for_writer);

/// The time limit of the modem build read before a write.
const BUILD_READ_TIMEOUT: Duration = Duration::from_secs(2);

/// The DIAG request time limit of an EFS2 write session.
const EFS2_TIMEOUT: Duration = Duration::from_secs(3);

/// What one write or revert needs from the caller.
pub(crate) struct WriteCall<'a> {
    /// The bridge state directory: the mutation log.
    pub state_dir: &'a Path,
    /// The active device profile.
    pub profile: &'a ActiveProfile,
    /// `CLOCK_BOOTTIME` now, in nanoseconds.
    pub now_ns: &'a dyn Fn() -> u64,
}

impl ExecEnv for WriteCall<'_> {
    fn now_ns(&self) -> u64 {
        (self.now_ns)()
    }
}

/// The writer as the IPC request handler sees it.
pub(crate) trait Writer: Sync {
    /// Runs one write request. See the module comment.
    fn write(&self, request: &WriteRequest, call: &WriteCall<'_>) -> WriteResult;

    /// Puts back the prior value of the open mutation log entry of `txn` and `target`.
    fn revert(&self, txn: u64, target: &str, call: &WriteCall<'_>) -> RevertOutcome;

    /// Reads the current value of `target`, for the restore plan. It never writes. A kind of
    /// target without a read gives [`Current::Unchecked`].
    fn current(&self, _target: &str, _call: &WriteCall<'_>) -> Current {
        Current::Unchecked
    }

    /// The `EXT_BUILD_ID` of the modem now, or `None` when it cannot be read.
    fn modem_build(&self) -> Option<String> {
        None
    }
}

/// The modem access of the writer.
pub(crate) trait WriterPorts: Send {
    /// The EFS2 port of one write session.
    type Efs2: Efs2Port;
    /// The NAS port of the QMI executor.
    type Nas: NasPort;
    /// The PDC port of the PDC executor.
    type Pdc: PdcPort;
    /// The port of the system command executor.
    type System: SystemPort;
    /// The port of the research QMI executor.
    type ResearchQmi: ResearchQmiPort;

    /// Opens an EFS2 port for one write or revert.
    fn efs2(&mut self) -> Result<Self::Efs2, String>;

    /// The research QMI executor, behind its own lock. The caller releases the lock of the ports
    /// before it runs the executor.
    fn research_qmi(&mut self) -> Result<SharedResearch<Self::ResearchQmi>, String>;

    /// The QMI executor, connected.
    fn qmi(&mut self) -> Result<&mut QmiExecutor<Self::Nas>, String>;

    /// The PDC executor. It connects its PDC client at the first request.
    fn pdc(&mut self) -> Result<&mut PdcExecutor<Self::Pdc>, String>;

    /// The system command executor (allowed network types and system commands).
    fn system(&mut self) -> Result<&mut SystemExecutor<Self::System>, String>;

    /// The `EXT_BUILD_ID` of the modem now, or `None` when unknown.
    fn modem_build(&mut self) -> Option<String>;
}

/// The research QMI executor with its own lock. A research send is the only user of it.
pub(crate) type SharedResearch<P> = Arc<Mutex<ResearchQmiExecutor<P>>>;

/// Research mode is off. The default of [`WriterService::new`], for tests.
#[cfg(test)]
fn research_off() -> bool {
    false
}

/// True for a research write with a QMI target.
fn is_research_qmi(request: &WriteRequest) -> bool {
    gate::is_research_write(request) && matches!(request.target, Some(Target::QmiMsg(_)))
}

/// The process-wide writer behind a lock. One write or revert runs at a time. A research QMI
/// send runs under the lock of its own executor instead.
pub(crate) struct WriterService<P: WriterPorts> {
    ports: Mutex<P>,
    /// Reads research mode when a request comes.
    research: fn() -> bool,
}

impl<P: WriterPorts> WriterService<P> {
    /// A writer over `ports`, with research mode off.
    #[cfg(test)]
    pub(crate) const fn new(ports: P) -> Self {
        Self::with_research(ports, research_off)
    }

    /// A writer over `ports` that reads research mode with `research` for each request.
    pub(crate) const fn with_research(ports: P, research: fn() -> bool) -> Self {
        Self {
            ports: Mutex::new(ports),
            research,
        }
    }

    fn lock(&self) -> MutexGuard<'_, P> {
        // A panic inside a call leaves at worst a QMI session that the next call checks again.
        self.ports.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Runs a research QMI write. The lock of the ports is held only to get the executor.
    fn research_write(&self, request: &WriteRequest, ctx: &GateContext<'_>) -> WriteResult {
        let executor = self.lock().research_qmi();
        match executor {
            Ok(executor) => executor
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .execute(request, ctx),
            Err(why) => {
                warn!("writer: no research QMI executor: {why}");
                result_of(request, Status::IoError)
            }
        }
    }
}

impl<P: WriterPorts> Writer for WriterService<P> {
    fn write(&self, request: &WriteRequest, call: &WriteCall<'_>) -> WriteResult {
        let ctx = GateContext {
            profile: call.profile,
            research_on: (self.research)(),
        };
        // The gate answers before any modem session opens.
        if let Err(refusal) = gate::check(request, &ctx) {
            log::info!(
                "writer: gate refused txn {}: {:?}: {}",
                request.txn_id,
                refusal.status,
                refusal.reason
            );
            return result_of(request, refusal.status);
        }
        if is_research_qmi(request) {
            // Not recorded: no log is opened, and no restore or revert can follow.
            return self.research_write(request, &ctx);
        }
        let mut ports = self.lock();
        let mut log = if request.action_id == nj_writer::log::RESEARCH_ACTION_ID {
            // A research write is not recorded: no restore, no auto-revert.
            MutationLog::unrecorded(call.state_dir)
        } else {
            MutationLog::open(call.state_dir).unwrap_or_else(|err| {
                warn!("writer: the mutation log cannot be read, the change runs without it: {err}");
                MutationLog::unscanned(call.state_dir)
            })
        };
        match &request.target {
            Some(Target::EfsPath(_)) => match ports.efs2() {
                Ok(port) => {
                    let mut executor = Efs2Executor::new(Efs2Client::new(port));
                    executor.execute(request, &ctx, &mut log, call)
                }
                Err(why) => {
                    warn!("writer: no DIAG command channel: {why}");
                    result_of(request, Status::IoError)
                }
            },
            Some(Target::QmiMsg(msg)) if is_select_request(msg.service, msg.msg_id) => {
                match ports.pdc() {
                    Ok(executor) => executor.execute(request, &ctx, &mut log, call),
                    Err(why) => {
                        warn!("writer: no PDC executor: {why}");
                        result_of(request, Status::IoError)
                    }
                }
            }
            Some(Target::QmiMsg(_)) => match ports.qmi() {
                Ok(executor) => executor.execute(request, &ctx, &mut log, call),
                Err(why) => {
                    warn!("writer: no NAS client: {why}");
                    result_of(request, Status::IoError)
                }
            },
            Some(Target::NetworkType(_)) => match ports.system() {
                Ok(executor) => executor.execute(request, &ctx, &mut log, call),
                Err(why) => {
                    warn!("writer: no system command executor: {why}");
                    result_of(request, Status::IoError)
                }
            },
            // The gate approved a target that this build has no executor for.
            _ => result_of(request, Status::RefusedAllowlist),
        }
    }

    fn revert(&self, txn: u64, target: &str, call: &WriteCall<'_>) -> RevertOutcome {
        let mut ports = self.lock();
        let mut log = match MutationLog::open(call.state_dir) {
            Ok(log) => log,
            Err(_) => return RevertOutcome::Failed("the mutation log cannot be opened"),
        };
        if target.starts_with(TARGET_PREFIX) {
            return match ports.efs2() {
                Ok(port) => {
                    Efs2Executor::new(Efs2Client::new(port)).revert(txn, target, &mut log, call)
                }
                Err(_) => RevertOutcome::Failed("no DIAG command channel"),
            };
        }
        if target == select_target() {
            return match ports.pdc() {
                Ok(executor) => executor.revert(txn, target, &mut log, call),
                Err(_) => RevertOutcome::Failed("no PDC executor"),
            };
        }
        if target.starts_with("qmi:") {
            return match ports.qmi() {
                Ok(executor) => executor.revert(txn, target, &mut log, call),
                Err(_) => RevertOutcome::Failed("no NAS client"),
            };
        }
        if target.starts_with(NETWORK_TYPE_TARGET_PREFIX)
            || target.starts_with(nj_writer::syscmd::TARGET_PREFIX)
        {
            return match ports.system() {
                Ok(executor) => executor.revert(txn, target, &mut log, call),
                Err(_) => RevertOutcome::Failed("no system command executor"),
            };
        }
        if target.starts_with(overlay::TARGET_PREFIX) {
            // The overlay files live in the state folder; no modem port is needed.
            return OverlayWriter::for_device(call.state_dir).revert(txn, target, &mut log, call);
        }
        RevertOutcome::Refused("this build has no executor for the target")
    }

    fn current(&self, target: &str, _call: &WriteCall<'_>) -> Current {
        let mut ports = self.lock();
        if target.starts_with(TARGET_PREFIX) {
            return match ports.efs2() {
                Ok(port) => Efs2Executor::new(Efs2Client::new(port))
                    .current_target_value(target)
                    .map_or(Current::Unreadable, Current::Value),
                Err(_) => Current::Unreadable,
            };
        }
        if target.starts_with(NETWORK_TYPE_TARGET_PREFIX) {
            return match ports.system() {
                Ok(executor) => executor
                    .current_target_value(target)
                    .map_or(Current::Unreadable, Current::Value),
                Err(_) => Current::Unreadable,
            };
        }
        Current::Unchecked
    }

    fn modem_build(&self) -> Option<String> {
        self.lock().modem_build()
    }
}

/// A `WriteResult` with `status` and no read-back.
fn result_of(request: &WriteRequest, status: Status) -> WriteResult {
    WriteResult {
        txn_id: request.txn_id,
        status: status as i32,
        readback: Vec::new(),
        readback_absent: false,
        request_id: request.request_id,
        old_value_not_saved: false,
    }
}

/// The modem access of the daemon.
pub(crate) struct DaemonPorts {
    qmi: Option<QmiExecutor<KeyedNas<QrtrTransport>>>,
    /// True when the writer key could not be claimed. Every QMI write is then refused.
    key_lost: bool,
    /// The system command executor, made at its first use.
    system: Option<SystemExecutor<DaemonSystemPort>>,
    /// The PDC executor, made at its first use.
    pdc: Option<PdcExecutor<KeyedPdc<QrtrTransport>>>,
    /// The research QMI executor, made at its first use.
    research_qmi: Option<SharedResearch<KeyedResearchQmi<QrtrTransport>>>,
}

impl DaemonPorts {
    /// Ports that have not connected yet.
    pub(crate) const fn new() -> Self {
        Self {
            qmi: None,
            key_lost: false,
            system: None,
            pdc: None,
            research_qmi: None,
        }
    }
}

/// The wait for a modem service event, for the PDC settle after an activation: it blocks on the
/// service hub (a QRTR service appeared or left, or a modem subsystem uevent) and ends at the
/// time limit or at the shutdown. The mark is read again before each activation, so that an
/// event of an earlier switch never ends the wait of the next one.
struct ServiceHubWait {
    hub: Arc<nj_core::ChangeHub>,
    seen: u64,
}

impl nj_writer::pdc::ServiceWait for ServiceHubWait {
    fn mark(&mut self) {
        self.seen = self.hub.epoch();
    }

    fn wait(&mut self, limit: Duration) -> nj_writer::pdc::WaitEnd {
        use nj_writer::pdc::WaitEnd;
        match self.hub.wait_after(self.seen, Some(limit)) {
            nj_core::Wait::Changed(epoch) => {
                self.seen = epoch;
                WaitEnd::Event
            }
            nj_core::Wait::TimedOut => WaitEnd::TimedOut,
            nj_core::Wait::Closed => WaitEnd::Closed,
        }
    }
}

fn service_wait() -> nj_writer::pdc::PdcWait {
    let hub = crate::uevents::service_hub();
    let seen = hub.epoch();
    Box::new(ServiceHubWait { hub, seen })
}

impl WriterPorts for DaemonPorts {
    type Efs2 = WriterPort<QrtrTransport>;
    type Nas = KeyedNas<QrtrTransport>;
    type Pdc = KeyedPdc<QrtrTransport>;
    type System = DaemonSystemPort;
    type ResearchQmi = KeyedResearchQmi<QrtrTransport>;

    fn research_qmi(&mut self) -> Result<SharedResearch<Self::ResearchQmi>, String> {
        if self.research_qmi.is_none() {
            // The executor shares the one writer key with the other executors. It is `None` only
            // when the key is held outside the guarded writer, and then stays refused.
            self.research_qmi = ResearchQmiExecutor::with_connect(Box::new(connect_research))
                .map(|executor| Arc::new(Mutex::new(executor)));
        }
        let missing = || "the writer key is not available".to_owned();
        self.research_qmi.clone().ok_or_else(missing)
    }

    fn pdc(&mut self) -> Result<&mut PdcExecutor<KeyedPdc<QrtrTransport>>, String> {
        if self.pdc.is_none() {
            // The executor shares the one writer key with the QMI executor. It is `None` only
            // when the key is held outside the guarded writer, and then stays refused.
            self.pdc = PdcExecutor::with_connect(Box::new(connect_pdc), service_wait());
        }
        let missing = || "the writer key is not available".to_owned();
        self.pdc.as_mut().ok_or_else(missing)
    }

    fn system(&mut self) -> Result<&mut SystemExecutor<DaemonSystemPort>, String> {
        if self.system.is_none() {
            // The executor shares the one writer key with the QMI executor. It is `None` only
            // when the key is held outside the guarded writer, and then stays refused.
            self.system = super::wiring_exec::open_system();
        }
        let missing = || "the writer key is not available".to_owned();
        self.system.as_mut().ok_or_else(missing)
    }

    fn efs2(&mut self) -> Result<Self::Efs2, String> {
        super::wiring_reads::open_diag(EFS2_TIMEOUT)
            .map(WriterPort)
            .map_err(|e| e.to_string())
    }

    fn qmi(&mut self) -> Result<&mut QmiExecutor<Self::Nas>, String> {
        if self.key_lost {
            return Err("the QMI writer key is held elsewhere".to_owned());
        }
        if let Some(executor) = &mut self.qmi {
            if executor.is_closed() {
                executor.reconnect(connect_nas()?);
            }
        } else {
            let client = connect_nas()?;
            match QmiExecutor::with_client(client) {
                Some(executor) => self.qmi = Some(executor),
                None => {
                    self.key_lost = true;
                    return Err("the QMI writer key is held elsewhere".to_owned());
                }
            }
        }
        self.qmi.as_mut().ok_or_else(|| "no QMI executor".to_owned())
    }

    fn modem_build(&mut self) -> Option<String> {
        let mut channel = super::wiring_reads::open_diag(BUILD_READ_TIMEOUT).ok()?;
        let build = channel.ext_build_id();
        if let Err(err) = channel.close() {
            warn!("writer: DIAG channel close failed: {err}");
        }
        build.ok().map(|b| b.build_id)
    }
}

/// [`Efs2Port`] over a DIAG command channel. It closes the channel when it is dropped.
pub(crate) struct WriterPort<T: Transport>(DiagChannel<T>);

impl<T: Transport> Efs2Port for WriterPort<T> {
    fn request(&mut self, request: &[u8]) -> Result<Vec<u8>, PortError> {
        match self.0.request(request) {
            Ok(response) => Ok(response.bytes().to_vec()),
            Err(DiagError::Refused(_)) => Err(PortError::Refused),
            Err(DiagError::Timeout { .. } | DiagError::FrameBudgetExhausted { .. }) => {
                Err(PortError::Timeout)
            }
            Err(DiagError::Rejected { code, .. }) => Err(PortError::Rejected { code }),
            Err(DiagError::Transport(BridgeError::Closed { .. })) => Err(PortError::Closed),
            Err(DiagError::Transport(e) | DiagError::BadReply(e)) => Err(PortError::Transport(e)),
            Err(_) => Err(PortError::Transport(BridgeError::Malformed {
                what: "diag request",
                detail: "unknown channel error",
            })),
        }
    }
}

impl<T: Transport> Drop for WriterPort<T> {
    fn drop(&mut self) {
        if let Err(err) = self.0.close() {
            warn!("writer: DIAG channel close failed: {err}");
        }
    }
}

/// Finds the NAS service on the modem node and opens a client to it.
fn connect_nas() -> Result<QmiClient<QrtrTransport>, String> {
    let result = lookup_service(QmiService::Nas.id(), DEFAULT_LOOKUP_TIMEOUT)
        .map_err(|e| format!("NAS service lookup failed: {e}"))?;
    let server = resolve_on_modem(&result.map, QmiService::Nas)
        .ok_or_else(|| "no NAS service on the modem node".to_owned())?;
    QmiClient::connect_to(QmiService::Nas, &server, QrtrSocket::factory())
        .map_err(|e| e.to_string())
}

/// Finds `service` on the modem node and opens a client to it, with the research time limit.
fn connect_research(service: QmiService) -> Result<QmiClient<QrtrTransport>, ResearchFailure> {
    let result = lookup_service(service.id(), DEFAULT_LOOKUP_TIMEOUT)
        .map_err(|_| ResearchFailure("the QRTR service lookup failed"))?;
    let server = resolve_on_modem(&result.map, service)
        .ok_or(ResearchFailure("the service is not on the modem node"))?;
    QmiClient::connect_to(service, &server, QrtrSocket::factory())
        .map(|client| client.with_timeout(SEND_TIMEOUT))
        .map_err(|_| ResearchFailure("the QMI client did not connect"))
}

fn connect_pdc() -> Result<QmiClient<QrtrTransport>, PdcFailure> {
    let result = lookup_service(QmiService::Pdc.id(), DEFAULT_LOOKUP_TIMEOUT)
        .map_err(|_| PdcFailure("PDC service lookup failed"))?;
    let server = resolve_on_modem(&result.map, QmiService::Pdc)
        .ok_or(PdcFailure("no PDC service on the modem node"))?;
    QmiClient::connect_to(QmiService::Pdc, &server, QrtrSocket::factory())
        .map_err(|_| PdcFailure("the PDC client did not connect"))
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use std::fs;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::mpsc;
    use std::thread;

    use nj_proto::v1::write_request::{ExpectPrev, QmiMessage};
    use nj_writer::research_qmi::Answer;
    use nj_writer::gate::qmi::{
        CHANGE_DURATION_PERMANENT, SYS_SEL_PREF_CHANGE_DURATION_TLV, SYS_SEL_PREF_MODE_PREF_TLV,
    };
    use nj_writer::log::entry::{Entry, EntryState, Value};
    use nj_writer::qmi::{NasFailure, SET_SYS_SEL_PREF};
    use nj_writer::system::PortFailure;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    const ALL_3GPP: u16 = 0x005C;
    const LTE_NR: u16 = 0x0050;
    /// Allowed network types: GSM, UMTS, LTE and NR.
    const WIDE_TYPES: u64 = 0x0008_9004;
    /// Allowed network types: LTE and NR.
    const LTE_NR_TYPES: u64 = 0x0008_1000;

    /// A synthetic signed profile with writes enabled and one allow-listed test item.
    pub(crate) fn test_profile() -> ActiveProfile {
        let json = r#"{
            "schemaVersion": 1,
            "profile": "test-phone",
            "version": 1,
            "transports": { "diag": "qrtr" },
            "qrtr_services": {},
            "qdb": {
                "source": "modem_partition",
                "path": "image/test/qdsp6m.qdb",
                "f3_map": "test-modem-1.0",
                "qdbs": [{
                    "guid": "01010101010101010101010101010101",
                    "sha256": "1111111111111111111111111111111111111111111111111111111111111111"
                }]
            },
            "mask_sets": {
                "minimal": { "ssids": [{ "ssid": 3000 }] },
                "standard": { "ssids": [{ "ssid": 3000 }] },
                "research": { "ssids": [{ "ssid": 3000 }] }
            },
            "nv_allowlist": [{
                "path": "/nv/item_files/nightjar_test",
                "encoding": "raw",
                "max_bytes": 8,
                "writable": true,
                "applies": "live",
                "revert": "restore_prev"
            }],
            "backup_partitions": ["modemst1"]
        }"#;
        nj_profile::parse::parse_verified(json.as_bytes())
    }

    /// A fake NAS service with one mode preference.
    pub(crate) struct FakeNas {
        pub mode: u16,
        pub sets: Vec<Vec<u8>>,
    }

    impl NasPort for FakeNas {
        fn read_mode_pref(&mut self) -> Result<Option<u16>, NasFailure> {
            Ok(Some(self.mode))
        }

        fn set_sys_sel_pref(&mut self, area: &[u8]) -> Result<(), NasFailure> {
            self.sets.push(area.to_vec());
            let bytes = area.get(3..5).ok_or(NasFailure("short area"))?;
            self.mode = u16::from_le_bytes([bytes[0], bytes[1]]);
            Ok(())
        }
    }

    /// A fake PDC service with one active software configuration.
    pub(crate) struct FakePdc {
        pub active: Vec<u8>,
        pub selects: usize,
    }

    impl PdcPort for FakePdc {
        fn selected(&mut self) -> Result<nj_qmi::pdc::SelectedConfig, PdcFailure> {
            Ok(nj_qmi::pdc::SelectedConfig {
                active: Some(self.active.clone()),
                pending: None,
            })
        }

        fn select_and_activate(&mut self, id: &[u8]) -> Result<(), PdcFailure> {
            self.selects = self.selects.saturating_add(1);
            self.active = id.to_vec();
            Ok(())
        }
    }

    /// An EFS2 port that answers nothing. A test that opens it shows that a session opened.
    pub(crate) struct DeadEfs2;

    impl Efs2Port for DeadEfs2 {
        fn request(&mut self, _request: &[u8]) -> Result<Vec<u8>, PortError> {
            Err(PortError::Timeout)
        }
    }

    /// A fake device with allowed network types.
    pub(crate) struct FakeSystem {
        pub types: u64,
        pub commands: usize,
    }

    impl SystemPort for FakeSystem {
        fn read_network_types(
            &mut self,
            _sub: nj_exec::SimSlot,
        ) -> Result<nj_exec::NetworkTypeBitmask, PortFailure> {
            nj_exec::NetworkTypeBitmask::new(self.types).map_err(|_| PortFailure("bad value"))
        }

        fn run_mutating(&mut self, command: &nj_exec::FixedCommand) -> Result<(), PortFailure> {
            self.commands = self.commands.saturating_add(1);
            match command {
                nj_exec::FixedCommand::AllowedNetworkTypes { bitmask, .. } => {
                    self.types = u64::from(bitmask.bits());
                    Ok(())
                }
                _ => Err(PortFailure("not a fake command")),
            }
        }
    }

    /// The TLV area of a success result.
    const OK_AREA: [u8; 7] = [0x02, 4, 0, 0, 0, 0, 0];

    /// A fake research QMI service. It records what it is sent and answers with a success. With
    /// a hold it tells that the send began, then waits for a release.
    pub(crate) struct FakeResearch {
        pub sent: Vec<(QmiService, u16, Vec<u8>)>,
        hold: Option<(mpsc::Sender<()>, mpsc::Receiver<()>)>,
        /// After a held send: true when the release came, false when the wait ran out.
        pub released: Option<bool>,
    }

    impl ResearchQmiPort for FakeResearch {
        fn send(
            &mut self,
            service: QmiService,
            msg_id: u16,
            area: &[u8],
        ) -> Result<Answer, ResearchFailure> {
            self.sent.push((service, msg_id, area.to_vec()));
            if let Some((began, release)) = &self.hold {
                let _ = began.send(());
                self.released = Some(release.recv_timeout(Duration::from_secs(10)).is_ok());
            }
            Ok(Answer {
                ok: true,
                tlvs: OK_AREA.to_vec(),
            })
        }
    }

    /// Fake ports: a fake NAS, a dead EFS2 port, a fake device and a fixed build answer.
    pub(crate) struct FakePorts {
        pub qmi: QmiExecutor<FakeNas>,
        pub pdc: PdcExecutor<FakePdc>,
        pub system: SystemExecutor<FakeSystem>,
        pub research: SharedResearch<FakeResearch>,
        pub efs2_opens: usize,
        pub qmi_opens: usize,
        pub system_opens: usize,
    }

    impl FakePorts {
        pub(crate) fn new() -> Self {
            Self::with_research_service(FakeResearch {
                sent: Vec::new(),
                hold: None,
                released: None,
            })
        }

        fn with_research_service(research: FakeResearch) -> Self {
            Self {
                qmi: QmiExecutor::new(FakeNas {
                    mode: ALL_3GPP,
                    sets: Vec::new(),
                }),
                pdc: PdcExecutor::new(FakePdc {
                    active: b"cfg-stock".to_vec(),
                    selects: 0,
                }),
                system: SystemExecutor::new(FakeSystem {
                    types: WIDE_TYPES,
                    commands: 0,
                }),
                research: Arc::new(Mutex::new(ResearchQmiExecutor::new(research))),
                efs2_opens: 0,
                qmi_opens: 0,
                system_opens: 0,
            }
        }

        /// Ports whose research send tells `began` and then waits for `release`.
        fn holding_research(began: mpsc::Sender<()>, release: mpsc::Receiver<()>) -> Self {
            Self::with_research_service(FakeResearch {
                sent: Vec::new(),
                hold: Some((began, release)),
                released: None,
            })
        }
    }

    impl WriterPorts for FakePorts {
        type Efs2 = DeadEfs2;
        type Nas = FakeNas;
        type Pdc = FakePdc;
        type System = FakeSystem;
        type ResearchQmi = FakeResearch;

        fn research_qmi(&mut self) -> Result<SharedResearch<FakeResearch>, String> {
            Ok(Arc::clone(&self.research))
        }

        fn pdc(&mut self) -> Result<&mut PdcExecutor<FakePdc>, String> {
            Ok(&mut self.pdc)
        }

        fn system(&mut self) -> Result<&mut SystemExecutor<FakeSystem>, String> {
            self.system_opens = self.system_opens.saturating_add(1);
            Ok(&mut self.system)
        }

        fn efs2(&mut self) -> Result<DeadEfs2, String> {
            self.efs2_opens = self.efs2_opens.saturating_add(1);
            Ok(DeadEfs2)
        }

        fn qmi(&mut self) -> Result<&mut QmiExecutor<FakeNas>, String> {
            self.qmi_opens = self.qmi_opens.saturating_add(1);
            Ok(&mut self.qmi)
        }

        fn modem_build(&mut self) -> Option<String> {
            Some("MPSS.TEST.1.0".to_owned())
        }
    }

    fn temp_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
        let dir = std::env::temp_dir()
            .join(format!("nj-writer-wiring-{tag}-{}", std::process::id()));
        if dir.exists() {
            fs::remove_dir_all(&dir)?;
        }
        fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    fn now() -> u64 {
        1_000
    }

    fn call<'a>(dir: &'a Path, profile: &'a ActiveProfile) -> WriteCall<'a> {
        WriteCall {
            state_dir: dir,
            profile,
            now_ns: &now,
        }
    }

    fn sys_sel_pref(mode: u16, prev: u16) -> WriteRequest {
        let mut area = vec![SYS_SEL_PREF_MODE_PREF_TLV, 2, 0];
        area.extend_from_slice(&mode.to_le_bytes());
        area.extend_from_slice(&[
            SYS_SEL_PREF_CHANGE_DURATION_TLV,
            1,
            0,
            CHANGE_DURATION_PERMANENT,
        ]);
        WriteRequest {
            txn_id: 7,
            action_id: "block_2g".to_owned(),
            target: Some(Target::QmiMsg(QmiMessage {
                service: Some(QmiService::Nas.id()),
                msg_id: Some(u32::from(SET_SYS_SEL_PREF)),
            })),
            bytes: area,
            expect_prev: Some(ExpectPrev::PrevBytes(prev.to_le_bytes().to_vec())),
            request_id: 42,
            ..WriteRequest::default()
        }
    }

    fn efs_write() -> WriteRequest {
        WriteRequest {
            txn_id: 8,
            target: Some(Target::EfsPath("/nv/item_files/nightjar_test".to_owned())),
            bytes: vec![1],
            expect_prev: Some(ExpectPrev::PrevBytes(vec![0])),
            request_id: 43,
            ..WriteRequest::default()
        }
    }

    #[test]
    fn register_adds_nothing() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.transports().is_empty());
        assert!(registry.errors().is_empty());
    }

    #[test]
    fn a_qmi_write_and_its_revert_go_through_the_executor() -> TestResult {
        let dir = temp_dir("qmi")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());

        let request = sys_sel_pref(LTE_NR, ALL_3GPP);
        let result = writer.write(&request, &call(&dir, &profile));
        assert_eq!(result.status(), Status::Written);
        assert_eq!(result.txn_id, 7);
        assert_eq!(result.request_id, 42);
        assert_eq!(writer.lock().qmi.nas().mode, LTE_NR);

        let target = nj_writer::qmi::sys_sel_pref_target();
        let outcome = writer.revert(7, &target, &call(&dir, &profile));
        assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
        assert_eq!(writer.lock().qmi.nas().mode, ALL_3GPP);
        Ok(())
    }

    fn pdc_select(id: &[u8], prev: &[u8]) -> WriteRequest {
        let mut value = 1_u32.to_le_bytes().to_vec();
        value.push(u8::try_from(id.len()).unwrap_or(0));
        value.extend_from_slice(id);
        let mut area = vec![0x01];
        area.extend_from_slice(&u16::try_from(value.len()).unwrap_or(0).to_le_bytes());
        area.extend_from_slice(&value);
        WriteRequest {
            txn_id: 11,
            action_id: "pdc_mcfg_selection".to_owned(),
            target: Some(Target::QmiMsg(QmiMessage {
                service: Some(QmiService::Pdc.id()),
                msg_id: Some(0x0023),
            })),
            bytes: area,
            expect_prev: Some(ExpectPrev::PrevBytes(prev.to_vec())),
            request_id: 46,
            ..WriteRequest::default()
        }
    }

    #[test]
    fn a_pdc_selection_and_its_revert_go_through_the_pdc_executor() -> TestResult {
        let dir = temp_dir("pdc")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());

        let request = pdc_select(b"cfg-other", b"cfg-stock");
        let result = writer.write(&request, &call(&dir, &profile));
        assert_eq!(result.status(), Status::Written);
        assert_eq!(result.readback, b"cfg-other".to_vec());
        assert_eq!(writer.lock().pdc.port().active, b"cfg-other".to_vec());
        assert_eq!(writer.lock().qmi.nas().sets.len(), 0);

        let outcome = writer.revert(11, &select_target(), &call(&dir, &profile));
        assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
        assert_eq!(writer.lock().pdc.port().active, b"cfg-stock".to_vec());
        Ok(())
    }

    #[test]
    fn a_pdc_selection_with_a_stale_previous_id_is_refused() -> TestResult {
        let dir = temp_dir("pdc-prev")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());
        let result = writer.write(
            &pdc_select(b"cfg-other", b"cfg-gone"),
            &call(&dir, &profile),
        );
        assert_eq!(result.status(), Status::RefusedPrevMismatch);
        assert_eq!(writer.lock().pdc.port().selects, 0);
        Ok(())
    }

    fn network_type_write(bitmask: u64, prev: u64) -> WriteRequest {
        use nj_proto::v1::write_request::NetworkTypeTarget;
        use nj_proto::v1::write_request::network_type_target::Reason;
        WriteRequest {
            txn_id: 9,
            target: Some(Target::NetworkType(NetworkTypeTarget {
                sim: 0,
                bitmask,
                reason: Reason::User as i32,
            })),
            expect_prev: Some(ExpectPrev::PrevBytes(prev.to_le_bytes().to_vec())),
            request_id: 44,
            ..WriteRequest::default()
        }
    }

    #[test]
    fn a_network_type_write_and_its_revert_go_through_the_system_executor() -> TestResult {
        let dir = temp_dir("network-type")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());

        let request = network_type_write(LTE_NR_TYPES, WIDE_TYPES);
        let result = writer.write(&request, &call(&dir, &profile));

        assert_eq!(result.status(), Status::Written);
        assert_eq!(result.readback, LTE_NR_TYPES.to_le_bytes().to_vec());
        assert_eq!(writer.lock().system.port().types, LTE_NR_TYPES);
        assert_eq!(writer.lock().efs2_opens, 0);
        assert_eq!(writer.lock().qmi_opens, 0);

        let outcome = writer.revert(9, "network_type:sim0", &call(&dir, &profile));
        assert_eq!(outcome, RevertOutcome::Reverted { recorded: true });
        assert_eq!(writer.lock().system.port().types, WIDE_TYPES);
        Ok(())
    }

    #[test]
    fn the_gate_refuses_before_any_modem_session_opens() -> TestResult {
        let dir = temp_dir("gate")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());

        // The IMEI item.
        let mut imei = efs_write();
        imei.target = Some(Target::EfsPath("/nv/num/550".to_owned()));
        let result = writer.write(&imei, &call(&dir, &profile));
        assert_eq!(result.status(), Status::RefusedNeverTouch);
        // A target with no executor in this build.
        let reset = WriteRequest {
            target: Some(Target::ModemReset(true)),
            ..efs_write()
        };
        let result = writer.write(&reset, &call(&dir, &profile));
        assert_ne!(result.status(), Status::Written);

        let ports = writer.lock();
        assert_eq!(ports.efs2_opens, 0);
        assert_eq!(ports.qmi_opens, 0);
        Ok(())
    }

    #[test]
    fn an_efs2_write_that_passes_the_gate_opens_one_session() -> TestResult {
        let dir = temp_dir("efs2")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());

        let result = writer.write(&efs_write(), &call(&dir, &profile));

        // The dead port cannot read the prior value, so nothing is written.
        assert_eq!(result.status(), Status::IoError);
        assert_eq!(writer.lock().efs2_opens, 1);
        Ok(())
    }

    #[test]
    fn a_revert_of_an_overlay_target_goes_to_the_overlay_writer() -> TestResult {
        let dir = temp_dir("overlay-revert")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());

        // No open entry: the overlay writer answers, not the "no executor" refusal.
        let outcome = writer.revert(5, "overlay:gps.conf", &call(&dir, &profile));

        assert_eq!(outcome, RevertOutcome::NotOpen);
        Ok(())
    }

    #[test]
    fn a_revert_of_a_forged_entry_for_the_imei_item_is_refused() -> TestResult {
        let dir = temp_dir("forged")?;
        let profile = test_profile();
        let target = "efs:/nv/num/550";
        let mut log = MutationLog::open(&dir)?;
        log.append(&Entry {
            txn: 9,
            ts: 1,
            kind: gate::MutationKind::Efs2,
            target: target.to_owned(),
            prev: Value::Bytes(vec![1]),
            new: Value::Bytes(vec![2]),
            state: EntryState::Verified,
        })?;
        let writer = WriterService::new(FakePorts::new());

        let outcome = writer.revert(9, target, &call(&dir, &profile));

        assert!(matches!(outcome, RevertOutcome::Refused(_)), "{outcome:?}");
        let other = writer.revert(9, "unknown:none", &call(&dir, &profile));
        assert!(matches!(other, RevertOutcome::Refused(_)));
        Ok(())
    }

    fn always_on() -> bool {
        true
    }

    static RESEARCH_SWITCH: AtomicBool = AtomicBool::new(false);

    fn research_switch() -> bool {
        RESEARCH_SWITCH.load(Ordering::SeqCst)
    }

    /// A research write of DMS `SetOperatingMode` to online.
    fn research_set_mode() -> WriteRequest {
        WriteRequest {
            txn_id: 12,
            action_id: nj_writer::log::RESEARCH_ACTION_ID.to_owned(),
            target: Some(Target::QmiMsg(QmiMessage {
                service: Some(QmiService::Dms.id()),
                msg_id: Some(0x002E),
            })),
            bytes: vec![0x01, 1, 0, 0x00],
            expect_prev: Some(ExpectPrev::Any(true)),
            request_id: 50,
            ..WriteRequest::default()
        }
    }

    fn research_sends(writer: &WriterService<FakePorts>) -> usize {
        let ports = writer.lock();
        let executor = ports.research.lock().unwrap_or_else(PoisonError::into_inner);
        executor.port().sent.len()
    }

    #[test]
    fn a_research_qmi_write_goes_to_the_research_executor_and_leaves_no_log() -> TestResult {
        let dir = temp_dir("research-qmi")?;
        let profile = test_profile();
        let writer = WriterService::with_research(FakePorts::new(), always_on);

        let result = writer.write(&research_set_mode(), &call(&dir, &profile));

        assert_eq!(result.status(), Status::Written);
        assert_eq!(result.readback, OK_AREA.to_vec());
        assert!(result.old_value_not_saved);
        assert_eq!(result.txn_id, 12);
        assert_eq!(result.request_id, 50);
        assert_eq!(research_sends(&writer), 1);
        let ports = writer.lock();
        assert_eq!(
            (ports.efs2_opens, ports.qmi_opens, ports.system_opens),
            (0, 0, 0)
        );
        // No mutation log, so Restore everything has nothing to undo.
        assert_eq!(fs::read_dir(&dir)?.count(), 0);
        Ok(())
    }

    #[test]
    fn a_research_qmi_write_is_refused_while_research_mode_is_off() -> TestResult {
        let dir = temp_dir("research-qmi-off")?;
        let profile = test_profile();
        let writer = WriterService::new(FakePorts::new());

        let result = writer.write(&research_set_mode(), &call(&dir, &profile));

        assert_eq!(result.status(), Status::RefusedAllowlist);
        assert_eq!(research_sends(&writer), 0);
        Ok(())
    }

    #[test]
    fn research_mode_is_read_for_each_request() -> TestResult {
        let dir = temp_dir("research-qmi-switch")?;
        let profile = test_profile();
        let writer = WriterService::with_research(FakePorts::new(), research_switch);

        RESEARCH_SWITCH.store(false, Ordering::SeqCst);
        let off = writer.write(&research_set_mode(), &call(&dir, &profile));
        RESEARCH_SWITCH.store(true, Ordering::SeqCst);
        let on = writer.write(&research_set_mode(), &call(&dir, &profile));
        RESEARCH_SWITCH.store(false, Ordering::SeqCst);
        let off_again = writer.write(&research_set_mode(), &call(&dir, &profile));

        assert_eq!(off.status(), Status::RefusedAllowlist);
        assert_eq!(on.status(), Status::Written);
        assert_eq!(off_again.status(), Status::RefusedAllowlist);
        assert_eq!(research_sends(&writer), 1);
        Ok(())
    }

    #[test]
    fn a_research_qmi_write_for_the_imei_is_refused_with_research_mode_on() -> TestResult {
        let dir = temp_dir("research-qmi-imei")?;
        let profile = test_profile();
        let writer = WriterService::with_research(FakePorts::new(), always_on);

        // A research write of an EFS item: the IMEI item stays banned.
        let imei = WriteRequest {
            action_id: nj_writer::log::RESEARCH_ACTION_ID.to_owned(),
            target: Some(Target::EfsPath("/nv/num/550".to_owned())),
            ..efs_write()
        };
        assert_eq!(
            writer.write(&imei, &call(&dir, &profile)).status(),
            Status::RefusedNeverTouch
        );
        // A DMS message that the bridge does not know could write the IMEI too.
        let unknown = WriteRequest {
            target: Some(Target::QmiMsg(QmiMessage {
                service: Some(QmiService::Dms.id()),
                msg_id: Some(0x0001),
            })),
            ..research_set_mode()
        };
        assert_eq!(
            writer.write(&unknown, &call(&dir, &profile)).status(),
            Status::RefusedNeverTouch
        );
        assert_eq!(research_sends(&writer), 0);
        Ok(())
    }

    #[test]
    fn a_research_qmi_write_in_progress_does_not_hold_a_feature_write_back() -> TestResult {
        let dir = temp_dir("research-qmi-latch")?;
        let (began_tx, began_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let ports = FakePorts::holding_research(began_tx, release_rx);
        let writer = WriterService::with_research(ports, always_on);

        thread::scope(|scope| -> TestResult {
            let research = scope.spawn(|| {
                let profile = test_profile();
                writer
                    .write(&research_set_mode(), &call(&dir, &profile))
                    .status()
            });
            // The research send has begun and waits for the release. It holds the lock of its
            // own executor only. The feature write below needs the lock of the ports, and it
            // must not wait for the research send. With the old single lock this write waits
            // until the send gives up after 10 s, and the release flag below is false.
            began_rx.recv_timeout(Duration::from_secs(5))?;
            let profile = test_profile();
            let feature = writer.write(
                &network_type_write(LTE_NR_TYPES, WIDE_TYPES),
                &call(&dir, &profile),
            );
            assert_eq!(feature.status(), Status::Written);
            release_tx.send(())?;
            let research = research
                .join()
                .map_err(|_| "the research thread panicked")?;
            assert_eq!(research, Status::Written);
            Ok(())
        })?;

        let ports = writer.lock();
        let executor = ports.research.lock().unwrap_or_else(PoisonError::into_inner);
        assert_eq!(executor.port().released, Some(true));
        Ok(())
    }
}
