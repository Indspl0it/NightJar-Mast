//! The read-only command kinds of the IPC request handler.
//!
//! [`ReadService::serve`] answers these kinds through their merged crates:
//!
//! * `KIND_VERNO` and `KIND_EXT_BUILD_ID`: one DIAG request on a new command channel to the DIAG
//!   command server of the modem node ([`nj_diag::cmd::DiagChannel`]). No payload.
//! * `KIND_EFS_READ`, `KIND_EFS_STAT` and `KIND_EFS_LIST`: the EFS2 read service of the daemon
//!   ([`super::wiring_efs2::EFS2`]). Payload: `EfsPathPayload`. The path is checked against the
//!   EFS2 read allow-list here, before anything is sent, and again in the service: contents and
//!   attributes only inside `/nv/item_files`, listing also on `/` and `/nv`.
//! * `KIND_QMI_REQUEST`: one QMI read request on a new client of the named service
//!   ([`nj_qmi::QmiClient`]). Payload: `QmiRequestPayload`. Only a message on the QMI read list
//!   ([`nj_qmi::ReadMsg`]) is sent; a known mutating message and every other message are refused.
//!
//! This file has no write path. Every change of modem state goes through `WriteRequest` to the
//! guarded writer ([`super::wiring_writer`]), never through a command kind. A mutating QMI message
//! that a user sends from the research console is such a write: it goes to the writer as a
//! research write (`nj_writer::research_qmi`), needs research mode, and is not recorded in the
//! mutation log. The read list here does not change.
//!
//! The DIAG log mask kinds `KIND_MASK_APPLY` and `KIND_MASK_RESTORE` change only logging. They
//! go on to the mask choice ([`super::wiring_mask`]), which picks the mask set of the next
//! `diag_mdlog` session and ends the running session so that the new set applies.
//!
//! Limits:
//! * A request payload has at most [`MAX_REQUEST_PAYLOAD_BYTES`] bytes.
//! * Each read runs on its own thread with the command time limit: [`DEFAULT_TIMEOUT_MS`] when
//!   the command gives 0, at most [`MAX_TIMEOUT_MS`]. The DIAG and QMI requests get the same
//!   limit; the handler waits [`WAIT_GRACE`] longer, so the request reports its own time-out.
//!   When the wait ends first, the handler answers `STATUS_TIMEOUT` at once and the thread ends
//!   on its own. One read runs at a time: a read that comes while an earlier one still runs is
//!   refused with `read_busy`.
//! * An EFS2 file read has at most [`nj_efs2::MAX_FILE_LEN`] bytes. A result payload has at
//!   most [`MAX_RESULT_PAYLOAD_BYTES`] bytes; a larger result is an error without payload.
//!
//! Result payloads (the contract defines no result message for these kinds):
//! * `KIND_VERNO`: UTF-8 text, five fields separated by `\n`: compile date, compile time,
//!   release date, release time, version directory.
//! * `KIND_EXT_BUILD_ID`: the modem build string, UTF-8.
//! * `KIND_EFS_READ`: the file bytes.
//! * `KIND_EFS_STAT`: [`STAT_LEN`] bytes, six little-endian `u32`: mode, size, number of links,
//!   access time, data change time, attribute change time.
//! * `KIND_EFS_LIST`: a header of [`LIST_HEADER_LEN`] bytes (little-endian `u32` entry count,
//!   little-endian `u32` count of skipped names, `u8` 1 when the listing stopped early, else 0),
//!   then for each entry: `u8` type ([`entry_type_code`]), five little-endian `u32` (mode, size,
//!   access time, data change time, attribute change time), `u8` name length, the UTF-8 name.
//! * `KIND_QMI_REQUEST`: the response TLVs, encoded like the request TLVs (`u8` type,
//!   little-endian `u16` length, value), the result TLV included. A QMI failure result is still
//!   `STATUS_OK`: the app reads the result TLV. The PDC reads that answer in two steps
//!   (`GetSelectedConfig`, `ListConfigs`, `GetConfigInfo`) return the TLVs of the indication
//!   instead, with the indication result TLV (0x01) and no result TLV; when the response or the
//!   indication reports a failure, the answer is only the result TLV (0x02) with the error.
//!
//! Error codes hold no paths, no payload bytes and no identifiers.

use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use std::time::Duration;

use log::warn;
use nj_core::BridgeError;
use nj_diag::cmd::info::Verno;
use nj_diag::cmd::{DIAG_CMD_VERSION, DIAG_SERVICE, DiagChannel, DiagError, is_diag_cmd_server};
use nj_efs2::{DirListing, Efs2Error, Efs2Path, EntryType, MAX_FILE_LEN, PortError, Stat};
use nj_proto::v1::{
    Command, CommandResult, EfsPathPayload, QmiRequestPayload, command, command_result,
};
use nj_qmi::{
    MAX_TLV_AREA_LEN, MODEM_NODE, QmiClient, QmiError, QmiService, RESULT_TLV, ReadMsg, Tlv,
    TlvList, encode_tlvs, resolve_on_modem, strict_tlvs,
};
use nj_qrtr::{DEFAULT_LOOKUP_TIMEOUT, QrtrSocket, QrtrTransport, lookup_service};
use prost::Message;

use super::Registry;
use super::wiring_efs2::{EFS2, Efs2ReadError};
use super::wiring_ipc::{TimedFailure, run_with_timeout};

/// The read component adds no registry entry: the IPC handler calls it.
pub(crate) fn register(_registry: &mut Registry) {}

/// Largest request payload of a read kind: a QMI TLV area of [`MAX_TLV_AREA_LEN`] bytes plus
/// the field tags, or an EFS2 path of at most 255 bytes.
pub(crate) const MAX_REQUEST_PAYLOAD_BYTES: usize = MAX_TLV_AREA_LEN.saturating_add(64);

/// Largest result payload of a read kind (256 KiB). A full directory listing of 1024 entries
/// with 128-byte names is about 150 KiB.
pub(crate) const MAX_RESULT_PAYLOAD_BYTES: usize = 262_144;

/// Time limit of a read when the command gives none.
pub(crate) const DEFAULT_TIMEOUT_MS: u32 = 10_000;

/// Longest time limit of a read. A larger command value is cut to this one.
pub(crate) const MAX_TIMEOUT_MS: u32 = 30_000;

/// How much longer the handler waits than the request time limit.
pub(crate) const WAIT_GRACE: Duration = Duration::from_millis(500);

/// Length of a `KIND_EFS_STAT` result.
pub(crate) const STAT_LEN: usize = 24;

/// Length of the header of a `KIND_EFS_LIST` result.
pub(crate) const LIST_HEADER_LEN: usize = 9;

/// True while a read runs in the daemon. One read at a time.
static READ_RUNNING: AtomicBool = AtomicBool::new(false);

/// Why a read gave no result. Each value has a fixed status and code.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ReadError {
    /// A check refused the read. Nothing was sent, or the modem link refused it.
    Refused(&'static str),
    /// No modem channel could be set up.
    Unavailable,
    /// The modem did not answer in the time limit.
    Timeout,
    /// The path does not exist.
    NotFound,
    /// The result is larger than [`MAX_RESULT_PAYLOAD_BYTES`].
    TooLarge,
    /// The modem answered with an error: a DIAG error code (`modem_rejected`) or an EFS2
    /// errno (`modem_errno`).
    ModemError(&'static str),
    /// The request failed or the reply was not valid.
    Failed,
}

impl ReadError {
    /// The status and error code of the answer.
    fn answer(self) -> (command_result::Status, &'static str) {
        match self {
            Self::Refused(code) => (command_result::Status::Refused, code),
            Self::Unavailable => (command_result::Status::Error, "modem_unavailable"),
            Self::Timeout => (command_result::Status::Timeout, "modem_timeout"),
            Self::NotFound => (command_result::Status::Error, "not_found"),
            Self::TooLarge => (command_result::Status::Error, "result_too_large"),
            Self::ModemError(code) => (command_result::Status::Error, code),
            Self::Failed => (command_result::Status::Error, "read_failed"),
        }
    }
}

/// The modem reads behind the read kinds. The daemon uses [`DaemonReads`]; tests use fakes.
/// The caller has checked every path and message before a call.
pub(crate) trait ModemReads: Send + Sync {
    /// The VERNO response, with the time limit `timeout`.
    fn verno(&self, timeout: Duration) -> Result<Verno, ReadError>;
    /// The modem build string, with the time limit `timeout`.
    fn ext_build_id(&self, timeout: Duration) -> Result<String, ReadError>;
    /// At most `limit` bytes of the file at `path`.
    fn efs_read(&self, path: &Efs2Path, limit: usize) -> Result<Vec<u8>, ReadError>;
    /// The attributes of `path`.
    fn efs_stat(&self, path: &Efs2Path) -> Result<Stat, ReadError>;
    /// The listing of the directory `path`.
    fn efs_list(&self, path: &Efs2Path) -> Result<DirListing, ReadError>;
    /// Sends `msg` with `tlvs` and returns the encoded response TLVs.
    fn qmi_read(
        &self,
        msg: ReadMsg,
        tlvs: &[Tlv<'_>],
        timeout: Duration,
    ) -> Result<Vec<u8>, ReadError>;
}

/// One checked read, ready to run.
#[derive(Debug, Clone, PartialEq, Eq)]
enum ReadOp {
    Verno,
    ExtBuildId,
    EfsRead {
        path: Efs2Path,
        limit: usize,
    },
    EfsStat {
        path: Efs2Path,
    },
    EfsList {
        path: Efs2Path,
    },
    Qmi {
        msg: ReadMsg,
        tlvs: Vec<(u8, Vec<u8>)>,
    },
}

/// The result of the request checks.
#[derive(Debug, Clone, PartialEq, Eq)]
enum Prepared {
    /// The kind is not a read kind of this service.
    NotARead,
    /// A check refused the request with this code. Nothing was sent.
    Refused(&'static str),
    /// The read to run.
    Run(ReadOp),
}

/// The read kinds of the IPC handler.
pub(crate) struct ReadService {
    reads: Arc<dyn ModemReads>,
    slot: &'static AtomicBool,
}

impl ReadService {
    /// A service over `reads`. `slot` allows one read at a time. The DIAG log mask kinds go to
    /// the mask choice, which answers `STATUS_UNSUPPORTED` while `mdlog` is not the log
    /// transport.
    pub(crate) fn new(reads: Arc<dyn ModemReads>, slot: &'static AtomicBool) -> Self {
        Self { reads, slot }
    }

    /// The service of the daemon: the real modem reads and the daemon read slot.
    pub(crate) fn daemon() -> Self {
        Self::new(Arc::new(DaemonReads), &READ_RUNNING)
    }

    /// Answers `request` when `kind` is a read kind, or returns `None` for every other kind.
    pub(crate) fn serve(&self, kind: command::Kind, request: &Command) -> Option<CommandResult> {
        if let Some(result) = super::wiring_mask::serve(kind, request) {
            return Some(result);
        }
        let op = match prepare(kind, request) {
            Prepared::NotARead => return None,
            Prepared::Refused(code) => {
                return Some(answer(
                    request.id,
                    command_result::Status::Refused,
                    code,
                    Vec::new(),
                ));
            }
            Prepared::Run(op) => op,
        };
        let limit = read_timeout(request.timeout_ms);
        let reads = Arc::clone(&self.reads);
        let outcome = run_with_timeout(self.slot, limit.saturating_add(WAIT_GRACE), move || {
            run(&op, reads.as_ref(), limit)
        });
        Some(result_of(request.id, outcome))
    }
}

/// The read time limit for a command value: 0 is the default, larger values are cut.
pub(crate) fn read_timeout(timeout_ms: u32) -> Duration {
    let ms = match timeout_ms {
        0 => DEFAULT_TIMEOUT_MS,
        ms => ms.min(MAX_TIMEOUT_MS),
    };
    Duration::from_millis(u64::from(ms))
}

/// Checks the payload of a read kind and makes the read.
fn prepare(kind: command::Kind, request: &Command) -> Prepared {
    use command::Kind;
    match kind {
        Kind::Verno | Kind::ExtBuildId if !request.payload.is_empty() => {
            Prepared::Refused("payload_not_expected")
        }
        Kind::Verno => Prepared::Run(ReadOp::Verno),
        Kind::ExtBuildId => Prepared::Run(ReadOp::ExtBuildId),
        Kind::EfsRead | Kind::EfsStat | Kind::EfsList => match efs_op(kind, &request.payload) {
            Ok(op) => Prepared::Run(op),
            Err(code) => Prepared::Refused(code),
        },
        Kind::QmiRequest => match qmi_op(&request.payload) {
            Ok(op) => Prepared::Run(op),
            Err(code) => Prepared::Refused(code),
        },
        _ => Prepared::NotARead,
    }
}

/// Decodes an `EfsPathPayload` and checks the shape of the path. There is no allow-list.
fn efs_op(kind: command::Kind, payload: &[u8]) -> Result<ReadOp, &'static str> {
    if payload.len() > MAX_REQUEST_PAYLOAD_BYTES {
        return Err("payload_too_large");
    }
    let payload = EfsPathPayload::decode(payload).map_err(|_| "payload_invalid")?;
    let path = Efs2Path::parse(&payload.path).map_err(|_| "path_invalid")?;
    match kind {
        command::Kind::EfsList => {
            Ok(ReadOp::EfsList { path })
        }
        command::Kind::EfsStat => {
            Ok(ReadOp::EfsStat { path })
        }
        _ => {
            Ok(ReadOp::EfsRead {
                path,
                limit: read_limit(payload.max_bytes),
            })
        }
    }
}

/// The file read limit for a request value: 0 is [`MAX_FILE_LEN`], larger values are cut.
fn read_limit(max_bytes: u32) -> usize {
    match usize::try_from(max_bytes) {
        Ok(0) | Err(_) => MAX_FILE_LEN,
        Ok(bytes) => bytes.min(MAX_FILE_LEN),
    }
}

/// Decodes a `QmiRequestPayload` and checks the message against the QMI read list and the TLVs
/// against the TLV layout.
fn qmi_op(payload: &[u8]) -> Result<ReadOp, &'static str> {
    if payload.len() > MAX_REQUEST_PAYLOAD_BYTES {
        return Err("payload_too_large");
    }
    let payload = QmiRequestPayload::decode(payload).map_err(|_| "payload_invalid")?;
    let (Some(service), Some(msg_id)) = (payload.service, payload.msg_id) else {
        return Err("payload_invalid");
    };
    let msg_id = u16::try_from(msg_id).map_err(|_| "payload_invalid")?;
    let service = QmiService::from_id(service).ok_or("service_not_allowed")?;
    let msg = ReadMsg::from_id(service, msg_id).map_err(|_| "message_not_allowed")?;
    if payload.tlvs.len() > MAX_TLV_AREA_LEN {
        return Err("payload_too_large");
    }
    Ok(ReadOp::Qmi {
        msg,
        tlvs: strict_tlvs(&payload.tlvs).ok_or("tlvs_invalid")?,
    })
}

/// Runs one checked read and encodes its result payload.
fn run(op: &ReadOp, reads: &dyn ModemReads, timeout: Duration) -> Result<Vec<u8>, ReadError> {
    let payload = match op {
        ReadOp::Verno => encode_verno(&reads.verno(timeout)?),
        ReadOp::ExtBuildId => reads.ext_build_id(timeout)?.into_bytes(),
        ReadOp::EfsRead { path, limit } => {
            let bytes = reads.efs_read(path, *limit)?;
            if bytes.len() > *limit {
                return Err(ReadError::TooLarge);
            }
            bytes
        }
        ReadOp::EfsStat { path } => encode_stat(&reads.efs_stat(path)?),
        ReadOp::EfsList { path } => encode_listing(&reads.efs_list(path)?)?,
        ReadOp::Qmi { msg, tlvs } => {
            let borrowed: Vec<Tlv<'_>> = tlvs
                .iter()
                .map(|(ty, value)| Tlv::new(*ty, value))
                .collect();
            reads.qmi_read(*msg, &borrowed, timeout)?
        }
    };
    if payload.len() > MAX_RESULT_PAYLOAD_BYTES {
        return Err(ReadError::TooLarge);
    }
    Ok(payload)
}

/// The answer of a finished, failed or timed-out read.
fn result_of(id: u64, outcome: Result<Result<Vec<u8>, ReadError>, TimedFailure>) -> CommandResult {
    match outcome {
        Ok(Ok(payload)) => answer(id, command_result::Status::Ok, "", payload),
        Ok(Err(err)) => {
            let (status, code) = err.answer();
            answer(id, status, code, Vec::new())
        }
        Err(TimedFailure::Busy) => {
            answer(id, command_result::Status::Refused, "read_busy", Vec::new())
        }
        Err(TimedFailure::TimedOut) => answer(
            id,
            command_result::Status::Timeout,
            "read_timeout",
            Vec::new(),
        ),
        Err(TimedFailure::Failed) => {
            answer(id, command_result::Status::Error, "read_failed", Vec::new())
        }
    }
}

fn answer(id: u64, status: command_result::Status, code: &str, payload: Vec<u8>) -> CommandResult {
    CommandResult {
        id,
        status: status as i32,
        error_code: code.to_owned(),
        payload,
        ..CommandResult::default()
    }
}

/// The `KIND_VERNO` result: five fields separated by `\n`.
fn encode_verno(verno: &Verno) -> Vec<u8> {
    [
        verno.comp_date.as_str(),
        verno.comp_time.as_str(),
        verno.rel_date.as_str(),
        verno.rel_time.as_str(),
        verno.ver_dir.as_str(),
    ]
    .join("\n")
    .into_bytes()
}

/// The `KIND_EFS_STAT` result.
fn encode_stat(stat: &Stat) -> Vec<u8> {
    let mut out = Vec::with_capacity(STAT_LEN);
    for value in [
        stat.mode, stat.size, stat.nlink, stat.atime, stat.mtime, stat.ctime,
    ] {
        out.extend_from_slice(&value.to_le_bytes());
    }
    out
}

/// The wire code of an entry type: 0 file, 1 directory, 2 link, 3 immovable or item file, 255
/// any other type. An item file reads like a file, so it shares code 3 with the immovable file.
pub(crate) fn entry_type_code(entry_type: EntryType) -> u8 {
    match entry_type {
        EntryType::File => 0,
        EntryType::Directory => 1,
        EntryType::Link => 2,
        EntryType::ImmovableFile | EntryType::ItemFile => 3,
        EntryType::Unknown(_) => 255,
    }
}

/// The `KIND_EFS_LIST` result. A name longer than 255 bytes or a count that does not fit is a
/// failure; the EFS2 client limits names to 128 bytes and listings to 1024 entries.
fn encode_listing(listing: &DirListing) -> Result<Vec<u8>, ReadError> {
    let count = u32::try_from(listing.entries.len()).map_err(|_| ReadError::Failed)?;
    let mut out = Vec::with_capacity(LIST_HEADER_LEN);
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&listing.skipped.to_le_bytes());
    out.push(u8::from(listing.truncated));
    for entry in &listing.entries {
        let name_len = u8::try_from(entry.name.len()).map_err(|_| ReadError::Failed)?;
        out.push(entry_type_code(entry.entry_type));
        for value in [
            entry.mode,
            entry.size,
            entry.atime,
            entry.mtime,
            entry.ctime,
        ] {
            out.extend_from_slice(&value.to_le_bytes());
        }
        out.push(name_len);
        out.extend_from_slice(entry.name.as_bytes());
        if out.len() > MAX_RESULT_PAYLOAD_BYTES {
            return Err(ReadError::TooLarge);
        }
    }
    Ok(out)
}

/// The modem reads of the daemon.
pub(crate) struct DaemonReads;

impl ModemReads for DaemonReads {
    fn verno(&self, timeout: Duration) -> Result<Verno, ReadError> {
        with_diag(timeout, DiagChannel::verno)
    }

    fn ext_build_id(&self, timeout: Duration) -> Result<String, ReadError> {
        with_diag(timeout, DiagChannel::ext_build_id).map(|build| build.build_id)
    }

    fn efs_read(&self, path: &Efs2Path, limit: usize) -> Result<Vec<u8>, ReadError> {
        EFS2.read_file(path.as_str(), limit).map_err(efs_error)
    }

    fn efs_stat(&self, path: &Efs2Path) -> Result<Stat, ReadError> {
        EFS2.stat(path.as_str()).map_err(efs_error)
    }

    fn efs_list(&self, path: &Efs2Path) -> Result<DirListing, ReadError> {
        EFS2.list_dir(path.as_str()).map_err(efs_error)
    }

    fn qmi_read(
        &self,
        msg: ReadMsg,
        tlvs: &[Tlv<'_>],
        timeout: Duration,
    ) -> Result<Vec<u8>, ReadError> {
        let service = msg.service();
        let lookup = lookup_service(service.id(), DEFAULT_LOOKUP_TIMEOUT.min(timeout))
            .map_err(|_| ReadError::Unavailable)?;
        let server = resolve_on_modem(&lookup.map, service).ok_or(ReadError::Unavailable)?;
        let mut client = QmiClient::connect_to(service, &server, QrtrSocket::factory())
            .map_err(qmi_error)?
            .with_timeout(timeout);
        let owned = if nj_qmi::pdc::has_indication(msg) {
            match nj_qmi::pdc::read_two_step(&mut client, msg, tlvs) {
                Ok(list) => Ok(owned_tlvs(&list)),
                // The same form as a one-step failure: the result TLV with the error code.
                Err(QmiError::Failed { error, .. }) => Ok(vec![(RESULT_TLV, failure_result(error))]),
                Err(err) => Err(err),
            }
        } else {
            client.request(msg, tlvs).map(|response| owned_tlvs(&response.tlvs))
        };
        client.close();
        let owned = owned.map_err(qmi_error)?;
        let list: Vec<Tlv<'_>> = owned
            .iter()
            .map(|(ty, value)| Tlv::new(*ty, value))
            .collect();
        encode_tlvs(&list).map_err(|_| ReadError::Failed)
    }
}

/// Opens a DIAG command channel to the modem node with the time limit `timeout`, runs `op` and
/// closes the channel.
fn with_diag<R>(
    timeout: Duration,
    op: impl FnOnce(&mut DiagChannel<QrtrTransport>) -> Result<R, DiagError>,
) -> Result<R, ReadError> {
    let mut channel = open_diag(timeout).map_err(|_| ReadError::Unavailable)?;
    let result = op(&mut channel);
    if let Err(err) = channel.close() {
        warn!("reads: DIAG channel close failed: {err}");
    }
    result.map_err(diag_error)
}

/// Opens a DIAG command channel to the DIAG command server of the modem node. Every request on
/// it has the time limit `timeout`. The server comes from the QRTR watcher, or from a one-shot
/// lookup (at most `timeout`) when the watcher has no synced map.
///
/// # Errors
/// [`BridgeError::Unsupported`] when no DIAG command server is found; the errors of the lookup
/// and of the socket open.
pub(crate) fn open_diag(timeout: Duration) -> Result<DiagChannel<QrtrTransport>, BridgeError> {
    let server = match super::wiring_qrtr::find_server(DIAG_SERVICE, DIAG_CMD_VERSION) {
        Some(server) => server,
        None => lookup_service(DIAG_SERVICE, DEFAULT_LOOKUP_TIMEOUT.min(timeout))?
            .map
            .servers()
            .iter()
            .find(|server| is_diag_cmd_server(server) && server.node == MODEM_NODE)
            .copied()
            .ok_or(BridgeError::Unsupported {
                what: "no DIAG command service on the modem node",
            })?,
    };
    Ok(DiagChannel::over_qrtr(&server, QrtrSocket::factory())?.with_timeout(timeout))
}

/// Maps a DIAG channel error.
fn diag_error(err: DiagError) -> ReadError {
    match err {
        DiagError::Timeout { .. } | DiagError::FrameBudgetExhausted { .. } => ReadError::Timeout,
        DiagError::Refused(_) => ReadError::Refused("diag_refused"),
        DiagError::Transport(BridgeError::Closed { .. }) => ReadError::Unavailable,
        _ => ReadError::Failed,
    }
}

/// Maps an EFS2 read service error.
fn efs_error(err: Efs2ReadError) -> ReadError {
    match err {
        Efs2ReadError::Path(_) => ReadError::Refused("path_not_allowed"),
        Efs2ReadError::NoChannel(_) => ReadError::Unavailable,
        // A file that is not provisioned answers ENOENT on open. It does not exist: the same
        // answer as a missing directory entry, never a modem error. The guarded writer reads it
        // the same way.
        Efs2ReadError::Efs2(err) if err.is_not_found() => ReadError::NotFound,
        Efs2ReadError::Efs2(err) => match err {
            Efs2Error::NotFound => ReadError::NotFound,
            Efs2Error::Path(_) | Efs2Error::NotReadOnly(_) => {
                ReadError::Refused("path_not_allowed")
            }
            Efs2Error::Port {
                source: PortError::Timeout,
                ..
            } => ReadError::Timeout,
            Efs2Error::Port {
                source: PortError::Refused,
                ..
            } => ReadError::Refused("diag_refused"),
            Efs2Error::Port {
                source: PortError::Closed,
                ..
            } => ReadError::Unavailable,
            Efs2Error::Port {
                source: PortError::Rejected { code },
                op,
            } => {
                warn!(
                    "reads: modem refused EFS2 {} with DIAG error 0x{code:02X}",
                    op.name()
                );
                ReadError::ModemError("modem_rejected")
            }
            Efs2Error::Errno { op, errno } => {
                warn!("reads: EFS2 {} failed with errno {errno}", op.name());
                ReadError::ModemError("modem_errno")
            }
            _ => ReadError::Failed,
        },
    }
}

/// Maps a QMI client error.
/// The TLVs of a list as owned pairs.
fn owned_tlvs(list: &TlvList) -> Vec<(u8, Vec<u8>)> {
    list.iter().map(|(ty, value)| (ty, value.to_vec())).collect()
}

/// The value of a QMI result TLV that reports a failure with `error`.
fn failure_result(error: u16) -> Vec<u8> {
    let mut value = 1_u16.to_le_bytes().to_vec();
    value.extend_from_slice(&error.to_le_bytes());
    value
}

fn qmi_error(err: QmiError) -> ReadError {
    match err {
        QmiError::Timeout { .. } => ReadError::Timeout,
        QmiError::Refused { .. } => ReadError::Refused("message_not_allowed"),
        QmiError::Busy { .. } => ReadError::Refused("qmi_busy"),
        _ => ReadError::Failed,
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use std::sync::Mutex;
    use std::thread;

    use nj_efs2::DirEntry;
    use nj_qmi::{KNOWN_MUTATING, READ_MESSAGES};

    use super::*;

    const ITEM: &str = "/nv/item_files/modem/test/item";

    /// A fake modem: fixed answers, a log of every call, and an optional delay.
    #[derive(Default)]
    struct FakeModem {
        calls: Mutex<Vec<String>>,
        delay: Option<Duration>,
        fail: Option<ReadError>,
        file: Vec<u8>,
        qmi_reply: Vec<u8>,
    }

    impl FakeModem {
        fn log(&self, call: String) -> Result<(), ReadError> {
            self.calls.lock().map_err(|_| ReadError::Failed)?.push(call);
            if let Some(delay) = self.delay {
                thread::sleep(delay);
            }
            self.fail.map_or(Ok(()), Err)
        }

        fn calls(&self) -> Vec<String> {
            self.calls
                .lock()
                .map(|calls| calls.clone())
                .unwrap_or_default()
        }
    }

    impl ModemReads for FakeModem {
        fn verno(&self, timeout: Duration) -> Result<Verno, ReadError> {
            self.log(format!("verno {}", timeout.as_millis()))?;
            Ok(Verno {
                comp_date: "Nov 07 2026".to_owned(),
                comp_time: "10:11:12".to_owned(),
                rel_date: "Nov 08 2026".to_owned(),
                rel_time: "13:14:15".to_owned(),
                ver_dir: "testdir".to_owned(),
            })
        }
        fn ext_build_id(&self, timeout: Duration) -> Result<String, ReadError> {
            self.log(format!("ext_build_id {}", timeout.as_millis()))?;
            Ok("MPSS.TEST.1.0".to_owned())
        }
        fn efs_read(&self, path: &Efs2Path, limit: usize) -> Result<Vec<u8>, ReadError> {
            self.log(format!("efs_read {} {limit}", path.as_str()))?;
            Ok(self.file.clone())
        }
        fn efs_stat(&self, path: &Efs2Path) -> Result<Stat, ReadError> {
            self.log(format!("efs_stat {}", path.as_str()))?;
            Ok(Stat {
                mode: 0o100_644,
                size: 4,
                nlink: 1,
                atime: 10,
                mtime: 20,
                ctime: 30,
            })
        }
        fn efs_list(&self, path: &Efs2Path) -> Result<DirListing, ReadError> {
            self.log(format!("efs_list {}", path.as_str()))?;
            Ok(DirListing {
                entries: vec![DirEntry {
                    name: "item".to_owned(),
                    entry_type: EntryType::File,
                    mode: 0o100_644,
                    size: 4,
                    atime: 1,
                    mtime: 2,
                    ctime: 3,
                }],
                skipped: 2,
                truncated: true,
            })
        }
        fn qmi_read(
            &self,
            msg: ReadMsg,
            tlvs: &[Tlv<'_>],
            timeout: Duration,
        ) -> Result<Vec<u8>, ReadError> {
            self.log(format!(
                "qmi {} {} {} tlvs {}",
                msg.service().id(),
                msg.msg_id(),
                tlvs.len(),
                timeout.as_millis()
            ))?;
            Ok(self.qmi_reply.clone())
        }
    }

    fn service(modem: FakeModem) -> (ReadService, Arc<FakeModem>) {
        let modem = Arc::new(modem);
        let reads: Arc<dyn ModemReads> = modem.clone();
        let slot: &'static AtomicBool = Box::leak(Box::new(AtomicBool::new(false)));
        (ReadService::new(reads, slot), modem)
    }

    fn command(kind: command::Kind, payload: Vec<u8>) -> Command {
        Command {
            id: 7,
            kind: kind as i32,
            payload,
            read_only: true,
            ..Command::default()
        }
    }

    fn efs(kind: command::Kind, path: &str, max_bytes: u32) -> Command {
        command(
            kind,
            EfsPathPayload {
                path: path.to_owned(),
                max_bytes,
            }
            .encode_to_vec(),
        )
    }

    fn qmi(service: u32, msg_id: u32, tlvs: Vec<u8>) -> Command {
        command(
            command::Kind::QmiRequest,
            QmiRequestPayload {
                service: Some(service),
                msg_id: Some(msg_id),
                tlvs,
            }
            .encode_to_vec(),
        )
    }

    fn served(service: &ReadService, request: &Command) -> CommandResult {
        let kind = command::Kind::try_from(request.kind).unwrap_or(command::Kind::Unspecified);
        service.serve(kind, request).expect("a read kind")
    }

    // Served kinds.

    #[test]
    fn verno_answers_the_five_text_fields() {
        let (reads, modem) = service(FakeModem::default());
        let result = served(&reads, &command(command::Kind::Verno, Vec::new()));
        assert_eq!(result.id, 7);
        assert_eq!(result.status(), command_result::Status::Ok);
        assert_eq!(
            result.payload,
            b"Nov 07 2026\n10:11:12\nNov 08 2026\n13:14:15\ntestdir".to_vec()
        );
        assert_eq!(modem.calls(), vec!["verno 10000".to_owned()]);
    }

    #[test]
    fn ext_build_id_answers_the_build_string_with_the_command_time_limit() {
        let (reads, modem) = service(FakeModem::default());
        let mut request = command(command::Kind::ExtBuildId, Vec::new());
        request.timeout_ms = 2_000;
        let result = served(&reads, &request);
        assert_eq!(result.status(), command_result::Status::Ok);
        assert_eq!(result.payload, b"MPSS.TEST.1.0".to_vec());
        assert_eq!(modem.calls(), vec!["ext_build_id 2000".to_owned()]);
    }

    #[test]
    fn kinds_without_a_payload_refuse_one() {
        for kind in [command::Kind::Verno, command::Kind::ExtBuildId] {
            let (reads, modem) = service(FakeModem::default());
            let result = served(&reads, &command(kind, vec![1]));
            assert_eq!(result.status(), command_result::Status::Refused);
            assert_eq!(result.error_code, "payload_not_expected");
            assert!(modem.calls().is_empty());
        }
    }

    #[test]
    fn efs_read_answers_the_file_bytes_with_a_bounded_limit() {
        let (reads, modem) = service(FakeModem {
            file: vec![1, 2, 3, 4],
            ..FakeModem::default()
        });
        for (max_bytes, limit) in [(0, MAX_FILE_LEN), (16, 16), (u32::MAX, MAX_FILE_LEN)] {
            let result = served(&reads, &efs(command::Kind::EfsRead, ITEM, max_bytes));
            assert_eq!(result.status(), command_result::Status::Ok);
            assert_eq!(result.payload, vec![1, 2, 3, 4]);
            assert!(modem.calls().contains(&format!("efs_read {ITEM} {limit}")));
        }
    }

    #[test]
    fn efs_read_longer_than_its_limit_is_an_error() {
        let (reads, _modem) = service(FakeModem {
            file: vec![0; 8],
            ..FakeModem::default()
        });
        let result = served(&reads, &efs(command::Kind::EfsRead, ITEM, 4));
        assert_eq!(result.status(), command_result::Status::Error);
        assert_eq!(result.error_code, "result_too_large");
        assert!(result.payload.is_empty());
    }

    #[test]
    fn efs_stat_answers_six_little_endian_words() {
        let (reads, modem) = service(FakeModem::default());
        let result = served(&reads, &efs(command::Kind::EfsStat, ITEM, 0));
        assert_eq!(result.status(), command_result::Status::Ok);
        let mut expected = Vec::new();
        for value in [0o100_644_u32, 4, 1, 10, 20, 30] {
            expected.extend_from_slice(&value.to_le_bytes());
        }
        assert_eq!(result.payload.len(), STAT_LEN);
        assert_eq!(result.payload, expected);
        assert_eq!(modem.calls(), vec![format!("efs_stat {ITEM}")]);
    }

    #[test]
    fn efs_list_answers_the_header_and_each_entry() {
        let (reads, modem) = service(FakeModem::default());
        let result = served(&reads, &efs(command::Kind::EfsList, "/nv", 0));
        assert_eq!(result.status(), command_result::Status::Ok);
        let mut expected = Vec::new();
        expected.extend_from_slice(&1_u32.to_le_bytes());
        expected.extend_from_slice(&2_u32.to_le_bytes());
        expected.push(1);
        expected.push(0);
        for value in [0o100_644_u32, 4, 1, 2, 3] {
            expected.extend_from_slice(&value.to_le_bytes());
        }
        expected.push(4);
        expected.extend_from_slice(b"item");
        assert_eq!(result.payload, expected);
        assert_eq!(modem.calls(), vec!["efs_list /nv".to_owned()]);
    }

    #[test]
    fn entry_types_have_fixed_codes() {
        assert_eq!(entry_type_code(EntryType::File), 0);
        assert_eq!(entry_type_code(EntryType::Directory), 1);
        assert_eq!(entry_type_code(EntryType::Link), 2);
        assert_eq!(entry_type_code(EntryType::ImmovableFile), 3);
        assert_eq!(entry_type_code(EntryType::ItemFile), 3);
        assert_eq!(entry_type_code(EntryType::Unknown(9)), 255);
    }

    #[test]
    fn a_qmi_read_on_the_read_list_is_sent_and_answers_the_response_tlvs() {
        let msg = *READ_MESSAGES.first().expect("a read message");
        let reply = vec![0x02, 0x04, 0x00, 0, 0, 0, 0];
        let (reads, modem) = service(FakeModem {
            qmi_reply: reply.clone(),
            ..FakeModem::default()
        });
        let tlvs = vec![0x10, 0x01, 0x00, 0x05];
        let result = served(
            &reads,
            &qmi(msg.service().id(), u32::from(msg.msg_id()), tlvs),
        );
        assert_eq!(result.status(), command_result::Status::Ok);
        assert_eq!(result.payload, reply);
        assert_eq!(
            modem.calls(),
            vec![format!(
                "qmi {} {} 1 tlvs 10000",
                msg.service().id(),
                msg.msg_id()
            )]
        );
    }

    #[test]
    fn the_identity_and_call_reads_are_sent_and_their_answer_is_only_relayed() {
        use nj_qmi::catalog::{
            DMS_GET_IDS, DMS_GET_MSISDN, VOICE_GET_CALL_INFO, VOICE_GET_CONFIG,
        };
        // Synthetic answer bytes. The service relays them and keeps no copy and no log line.
        let reply = vec![0x02, 0x04, 0x00, 0, 0, 0, 0, 0x11, 0x02, 0x00, 0xAB, 0xCD];
        for msg in [DMS_GET_MSISDN, DMS_GET_IDS, VOICE_GET_CALL_INFO, VOICE_GET_CONFIG] {
            let (reads, modem) = service(FakeModem {
                qmi_reply: reply.clone(),
                ..FakeModem::default()
            });
            let result = served(
                &reads,
                &qmi(msg.service().id(), u32::from(msg.msg_id()), Vec::new()),
            );
            assert_eq!(result.status(), command_result::Status::Ok, "{}", msg.name());
            assert_eq!(result.payload, reply, "{}", msg.name());
            assert_eq!(modem.calls().len(), 1, "{}", msg.name());
        }
    }

    // Refusals: nothing is sent.

    #[test]
    fn efs2_failures_keep_a_distinct_code_for_each_reason() {
        use nj_efs2::wire::Op;
        let port = |source| {
            efs_error(Efs2ReadError::Efs2(Efs2Error::Port {
                op: Op::Opendir,
                source,
            }))
            .answer()
        };
        assert_eq!(
            port(PortError::Rejected { code: 0x15 }),
            (command_result::Status::Error, "modem_rejected")
        );
        assert_eq!(
            port(PortError::Timeout),
            (command_result::Status::Timeout, "modem_timeout")
        );
        assert_eq!(
            port(PortError::Refused),
            (command_result::Status::Refused, "diag_refused")
        );
        assert_eq!(
            port(PortError::Closed),
            (command_result::Status::Error, "modem_unavailable")
        );
        let errno = efs_error(Efs2ReadError::Efs2(Efs2Error::Errno {
            op: Op::Opendir,
            errno: 13,
        }));
        assert_eq!(
            errno.answer(),
            (command_result::Status::Error, "modem_errno")
        );
        let no_channel = efs_error(Efs2ReadError::NoChannel("no server".to_owned()));
        assert_eq!(
            no_channel.answer(),
            (command_result::Status::Error, "modem_unavailable")
        );
    }

    #[test]
    fn a_file_that_is_not_provisioned_is_not_found_and_no_modem_error() {
        use nj_efs2::wire::Op;
        // The modem answers ENOENT on the open of an item file that is absent at stock. Before the
        // fix this was "modem_errno", so the app read the file as unreadable, not as absent.
        let enoent = efs_error(Efs2ReadError::Efs2(Efs2Error::Errno {
            op: Op::Open,
            errno: nj_efs2::wire::ENOENT,
        }));
        assert_eq!(
            enoent.answer(),
            (command_result::Status::Error, "not_found")
        );
    }

    #[test]
    fn a_valid_efs_path_outside_the_item_files_is_sent_to_the_modem() {
        let cases = [
            (command::Kind::EfsRead, "/policyman/test"),
            (command::Kind::EfsStat, "/nv/reg_files/test"),
            (command::Kind::EfsList, "/policyman"),
        ];
        for (kind, path) in cases {
            let (reads, modem) = service(FakeModem::default());
            let result = served(&reads, &efs(kind, path, 0));
            assert_ne!(result.error_code, "path_not_allowed", "{path}");
            assert!(!modem.calls().is_empty(), "{path}");
        }
    }

    #[test]
    fn a_bad_efs_payload_or_path_is_refused() {
        let (reads, modem) = service(FakeModem::default());
        let bad = served(&reads, &command(command::Kind::EfsRead, vec![0xFF, 0xFF]));
        assert_eq!(bad.error_code, "payload_invalid");
        let relative = served(&reads, &efs(command::Kind::EfsRead, "nv/item_files/x", 0));
        assert_eq!(relative.error_code, "path_invalid");
        let empty = served(&reads, &efs(command::Kind::EfsStat, "", 0));
        assert_eq!(empty.error_code, "path_invalid");
        let large = served(
            &reads,
            &command(
                command::Kind::EfsList,
                vec![0; MAX_REQUEST_PAYLOAD_BYTES.saturating_add(1)],
            ),
        );
        assert_eq!(large.error_code, "payload_too_large");
        assert!(modem.calls().is_empty());
    }

    #[test]
    fn a_qmi_message_off_the_read_list_is_refused() {
        let (reads, modem) = service(FakeModem::default());
        let (service_id, msg_id, _) = *KNOWN_MUTATING.first().expect("a mutating message");
        let mutating = served(&reads, &qmi(service_id.id(), u32::from(msg_id), Vec::new()));
        assert_eq!(mutating.status(), command_result::Status::Refused);
        assert_eq!(mutating.error_code, "message_not_allowed");
        let unknown = served(&reads, &qmi(QmiService::Nas.id(), 0xFFFF, Vec::new()));
        assert_eq!(unknown.error_code, "message_not_allowed");
        let no_service = served(&reads, &qmi(200, 0x0020, Vec::new()));
        assert_eq!(no_service.error_code, "service_not_allowed");
        let wide_id = served(&reads, &qmi(QmiService::Nas.id(), 0x1_0000, Vec::new()));
        assert_eq!(wide_id.error_code, "payload_invalid");
        assert!(modem.calls().is_empty());
    }

    #[test]
    fn a_qmi_payload_without_ids_or_with_bad_tlvs_is_refused() {
        let msg = *READ_MESSAGES.first().expect("a read message");
        let (reads, modem) = service(FakeModem::default());
        let no_ids = served(
            &reads,
            &command(
                command::Kind::QmiRequest,
                QmiRequestPayload::default().encode_to_vec(),
            ),
        );
        assert_eq!(no_ids.error_code, "payload_invalid");
        for tlvs in [
            vec![0x10, 0x05, 0x00, 1],
            vec![0x10, 0x01, 0x00, 1, 0xAA],
            vec![0x10],
        ] {
            let result = served(
                &reads,
                &qmi(msg.service().id(), u32::from(msg.msg_id()), tlvs),
            );
            assert_eq!(result.error_code, "tlvs_invalid");
        }
        assert!(modem.calls().is_empty());
    }

    #[test]
    fn other_kinds_are_not_reads() {
        let (reads, _modem) = service(FakeModem::default());
        for kind in [
            command::Kind::CaptureStart,
            command::Kind::JournalSync,
            command::Kind::PartitionHash,
            command::Kind::Shutdown,
        ] {
            assert!(
                reads.serve(kind, &command(kind, Vec::new())).is_none(),
                "{kind:?}"
            );
        }
    }

    #[test]
    fn mask_kinds_go_to_the_mask_choice() {
        let _flag = super::super::MDLOG_FLAG_LOCK.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        nj_mdlog::set_fallback_selected(false);
        let (reads, modem) = service(FakeModem::default());
        for kind in [command::Kind::MaskApply, command::Kind::MaskRestore] {
            let result = reads
                .serve(kind, &command(kind, Vec::new()))
                .expect("a mask kind");
            // In the test, `mdlog` is not the selected log transport.
            assert_eq!(
                result.status(),
                command_result::Status::Unsupported,
                "{kind:?}"
            );
            assert_eq!(result.error_code, "not_available", "{kind:?}");
        }
        assert!(modem.calls().is_empty());
    }

    // Failures and time limits.

    #[test]
    fn modem_failures_map_to_fixed_codes() {
        let cases = [
            (
                ReadError::Unavailable,
                command_result::Status::Error,
                "modem_unavailable",
            ),
            (
                ReadError::Timeout,
                command_result::Status::Timeout,
                "modem_timeout",
            ),
            (
                ReadError::NotFound,
                command_result::Status::Error,
                "not_found",
            ),
            (
                ReadError::Failed,
                command_result::Status::Error,
                "read_failed",
            ),
            (
                ReadError::Refused("diag_refused"),
                command_result::Status::Refused,
                "diag_refused",
            ),
        ];
        for (fail, status, code) in cases {
            let (reads, _modem) = service(FakeModem {
                fail: Some(fail),
                ..FakeModem::default()
            });
            let result = served(&reads, &efs(command::Kind::EfsStat, ITEM, 0));
            assert_eq!(result.status(), status);
            assert_eq!(result.error_code, code);
            assert!(result.payload.is_empty());
        }
    }

    #[test]
    fn a_slow_read_times_out_and_a_second_read_is_busy_until_it_ends() {
        let (reads, modem) = service(FakeModem {
            delay: Some(Duration::from_millis(1_500)),
            ..FakeModem::default()
        });
        let mut request = command(command::Kind::Verno, Vec::new());
        request.timeout_ms = 1;
        let slow = served(&reads, &request);
        assert_eq!(slow.status(), command_result::Status::Timeout);
        assert_eq!(slow.error_code, "read_timeout");
        let busy = served(&reads, &command(command::Kind::ExtBuildId, Vec::new()));
        assert_eq!(busy.status(), command_result::Status::Refused);
        assert_eq!(busy.error_code, "read_busy");
        assert_eq!(modem.calls().len(), 1);
    }

    #[test]
    fn time_limits_are_bounded() {
        assert_eq!(
            read_timeout(0),
            Duration::from_millis(u64::from(DEFAULT_TIMEOUT_MS))
        );
        assert_eq!(read_timeout(250), Duration::from_millis(250));
        assert_eq!(
            read_timeout(u32::MAX),
            Duration::from_millis(u64::from(MAX_TIMEOUT_MS))
        );
    }

    #[test]
    fn read_limits_are_bounded() {
        assert_eq!(read_limit(0), MAX_FILE_LEN);
        assert_eq!(read_limit(1), 1);
        assert_eq!(read_limit(u32::MAX), MAX_FILE_LEN);
    }

    #[test]
    fn a_listing_with_a_name_that_does_not_fit_fails() {
        let listing = DirListing {
            entries: vec![DirEntry {
                name: "n".repeat(256),
                entry_type: EntryType::File,
                mode: 0,
                size: 0,
                atime: 0,
                mtime: 0,
                ctime: 0,
            }],
            skipped: 0,
            truncated: false,
        };
        assert_eq!(encode_listing(&listing), Err(ReadError::Failed));
    }

    /// A modem that is never reachable. The IPC tests use it.
    pub(crate) struct NoModem;

    impl ModemReads for NoModem {
        fn verno(&self, _timeout: Duration) -> Result<Verno, ReadError> {
            Err(ReadError::Unavailable)
        }
        fn ext_build_id(&self, _timeout: Duration) -> Result<String, ReadError> {
            Err(ReadError::Unavailable)
        }
        fn efs_read(&self, _path: &Efs2Path, _limit: usize) -> Result<Vec<u8>, ReadError> {
            Err(ReadError::Unavailable)
        }
        fn efs_stat(&self, _path: &Efs2Path) -> Result<Stat, ReadError> {
            Err(ReadError::Unavailable)
        }
        fn efs_list(&self, _path: &Efs2Path) -> Result<DirListing, ReadError> {
            Err(ReadError::Unavailable)
        }
        fn qmi_read(
            &self,
            _msg: ReadMsg,
            _tlvs: &[Tlv<'_>],
            _timeout: Duration,
        ) -> Result<Vec<u8>, ReadError> {
            Err(ReadError::Unavailable)
        }
    }
}
