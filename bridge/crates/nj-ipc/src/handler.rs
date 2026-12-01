//! The bridge side of the requests that the app sends.
//!
//! The session applies every protocol rule before a request reaches the handler: the message
//! order, the request IDs and the read-only flag of commands.
//!
//! Rules for every implementation:
//!
//! * A request is typed data. A handler never runs a string as a command and never builds an
//!   argument list from request data.
//! * A handler never takes the radio writer key. Only the guarded writer, inside one
//!   enforcement journal transaction, may change modem state.
//! * Every modem request in a handler has a time limit. A handler call that blocks delays only
//!   the later requests of the same connection, never the event stream.

use std::sync::Arc;

use nj_proto::v1::{
    BackupRequest, BackupResult, Command, CommandResult, Configure, ExtAck, ExtStatus, FileRead,
    FileReadResult, FirewallCommand, FirewallResult, ModuleRequest, ModuleResult,
    OfflineDecodeRequest, OfflineDecodeResult, ProbeRequest, ProbeResult, RestoreAll,
    RestoreReport, SnapshotBegin, SnapshotRecord, SnapshotStatus, SnapshotStatusRequest, Subscribe,
    SystemCommand, SystemCommandResult, WriteRequest, WriteResult, command_result,
};

use crate::session::{EXT_RESULT_VERSION, UNSUPPORTED_MESSAGE};

/// Why a `Configure` was refused.
///
/// The protocol has no answer message for `Configure`. The server reports a refusal as a
/// `CommandResult` with id 0, this status and this error code. The app tells it apart from
/// other id 0 answers by the error code. The previous profile stays active and the connection
/// stays open. There is no retry in the same connection: a second `Configure` there ends the
/// connection with `Goodbye`. The app sends a corrected `Configure` on a new connection, or
/// goes on without a new profile.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ConfigureRefusal {
    /// `STATUS_REFUSED` when the message itself is not acceptable, `STATUS_ERROR` when the
    /// bridge could not check or store it.
    pub status: command_result::Status,
    /// A short, stable code without identifiers or profile content.
    pub error_code: &'static str,
}

/// The one process-wide lock of the enforcement journal, kept in `nj-core` so the journal
/// methods of the writer can take it too. The server takes it around every request that can write
/// the journal and around every restore. It is reentrant for one thread, so the journal methods
/// take it again inside without a deadlock. See [`nj_core::journal_lock`].
pub use nj_core::journal_lock::{JournalGuard, lock_journal};

/// Restores the previous value of every open journal entry without the handler. The server runs
/// it on its own thread, so a restore never waits behind a long request of the handler (for
/// example a capture decode of several minutes).
///
/// An implementation holds its own state. It must give the same result as
/// [`RequestHandler::restore_all`], and it must not use the handler.
pub trait Restorer: Send + Sync {
    /// Restores the previous value of every open journal entry. The server holds the journal lock
    /// ([`lock_journal`]) and sets the `request_id` of the report.
    fn restore_all(&self, request: &RestoreAll) -> RestoreReport;
}

/// Handles the requests of one app connection at a time. The server calls it from the worker
/// thread of the active connection.
pub trait RequestHandler: Send {
    /// Checks and takes the signed device profile.
    ///
    /// The session already checked that `app_uid` is the authenticated peer UID and that
    /// `cert_pin` is the pinned certificate digest.
    ///
    /// # Errors
    ///
    /// [`ConfigureRefusal`] when the profile is not taken. Nothing changes then.
    fn configure(&mut self, request: &Configure) -> Result<(), ConfigureRefusal>;

    /// Called on the worker thread when a connection starts, before its first request. State
    /// that belongs to one connection (for example the research-mode push) starts empty here.
    fn session_started(&mut self) {}

    /// Called on the worker thread when a connection ends, after its last request. State that
    /// belongs to the connection is dropped here.
    fn session_ended(&mut self) {}

    /// The restore reports that happened outside the app (the boot module action, the uninstall)
    /// and that the app has not received. The server sends each one as a `RestoreReport` with
    /// `request_id` 0 right after [`RequestHandler::session_started`], and then calls
    /// [`RequestHandler::reports_sent`]. The default has none.
    fn unsent_reports(&mut self) -> Vec<RestoreReport> {
        Vec::new()
    }

    /// Called after every report of [`RequestHandler::unsent_reports`] went out on the
    /// connection. A connection that ends first does not call it, so the reports wait for the
    /// next connection.
    fn reports_sent(&mut self) {}

    /// Reports a new or changed subscription, for example to apply its log mask set.
    fn subscribed(&mut self, request: &Subscribe) {
        let _ = request;
    }

    /// Runs one command that does not change modem state. The server sets the `id` of the
    /// result to the `id` of the command.
    fn command(&mut self, request: &Command) -> CommandResult;

    /// Runs one write. The server sets the `txn_id` of the result to the `txn_id` of the
    /// request.
    fn write(&mut self, request: &WriteRequest) -> WriteResult;

    /// Restores the previous value of every open journal entry. The server always calls it and
    /// sets the `request_id` of the report. It is called only when [`RequestHandler::restorer`]
    /// gives none: the restore then runs on the worker thread between two requests.
    fn restore_all(&mut self, request: &RestoreAll) -> RestoreReport;

    /// The restore without the handler, or `None`. The server asks once, when it starts. With a
    /// [`Restorer`] the restore runs on its own thread and starts at once, also while the worker
    /// thread runs a long request. The default is `None`.
    fn restorer(&self) -> Option<Arc<dyn Restorer>> {
        None
    }

    /// Runs the read-only device probe with the time limit of the request. The server sets the
    /// `request_id` of the result. A handler without a probe keeps this default, which answers
    /// `EXT_STATUS_UNSUPPORTED`.
    fn probe(&mut self, request: &ProbeRequest) -> ProbeResult {
        ProbeResult {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            report: Vec::new(),
        }
    }

    /// Copies the named partitions to the bridge backup folder, with a time limit. The session
    /// calls it only after set-up is complete, with at most
    /// [`MAX_BACKUP_PARTITIONS`](crate::session::MAX_BACKUP_PARTITIONS) names. The server sets
    /// the `request_id` of the result. A handler without a backup keeps this default, which
    /// answers `EXT_STATUS_UNSUPPORTED` and copies nothing.
    fn backup(&mut self, request: &BackupRequest) -> BackupResult {
        BackupResult {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            items: Vec::new(),
        }
    }

    /// Reads or changes the telemetry firewall rules. The session already checked the request
    /// ID, the op, the rule count, the journal transaction, and for `OP_REPLACE` the set-up. The
    /// server sets the `request_id` of the result. A handler without a firewall keeps this default, which
    /// answers `EXT_STATUS_UNSUPPORTED` and changes nothing.
    fn firewall(&mut self, request: &FirewallCommand) -> FirewallResult {
        FirewallResult {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            rules: Vec::new(),
            attached: false,
        }
    }

    /// Runs one fixed system command with typed arguments. The session already checked the
    /// request ID, the message version and the set-up. The server sets the `request_id` of the
    /// result. The default answers that this bridge does not run system commands.
    fn system_command(&mut self, request: &SystemCommand) -> SystemCommandResult {
        SystemCommandResult {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            ..SystemCommandResult::default()
        }
    }

    /// Reads part of a file. The session already checked the request ID, the set-up and that the
    /// path is plain (absolute, no dot-dot part). The handler checks the allow-list, the size and
    /// the offset. The server sets the `request_id` of the result. The default answers that this
    /// bridge does not read files.
    fn file_read(&mut self, request: &FileRead) -> FileReadResult {
        FileReadResult {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            ..FileReadResult::default()
        }
    }

    /// Decodes one chunk of an imported modem log file without the radio. The handler keeps the
    /// decoder between the chunks of one request ID and checks their order. It answers with
    /// zero or more results; the last one has `last` set. The server sets the `request_id` of
    /// each. The default answers that this bridge does not decode files.
    fn offline_decode(&mut self, request: &OfflineDecodeRequest) -> Vec<OfflineDecodeResult> {
        vec![OfflineDecodeResult {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            events: Vec::new(),
            stats: None,
            last: true,
        }]
    }

    /// Calls one endpoint of the boot module: sets or clears an overlay, or opens or closes a
    /// downloader firewall grant. The default answers that this bridge does not serve module requests.
    fn module(&mut self, request: &ModuleRequest) -> ModuleResult {
        ModuleResult {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            module_present: false,
            readback: Default::default(),
        }
    }

    /// Starts or completes the stock snapshot for the global scope or for one SIM. The default
    /// answers that this bridge keeps no snapshot.
    fn snapshot_begin(&mut self, request: &SnapshotBegin) -> SnapshotStatus {
        SnapshotStatus {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            ..SnapshotStatus::default()
        }
    }

    /// Stores the value of one setting before NightJar changes it. The default answers that this
    /// bridge keeps no snapshot.
    fn snapshot_record(&mut self, request: &SnapshotRecord) -> ExtAck {
        ExtAck {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
        }
    }

    /// Reads the state of the stock snapshot. It never starts one. The default answers that this
    /// bridge keeps no snapshot.
    fn snapshot_status(&mut self, request: &SnapshotStatusRequest) -> SnapshotStatus {
        SnapshotStatus {
            request_id: request.request_id,
            version: EXT_RESULT_VERSION,
            status: ExtStatus::Unsupported as i32,
            error_code: UNSUPPORTED_MESSAGE.to_owned(),
            ..SnapshotStatus::default()
        }
    }
}
