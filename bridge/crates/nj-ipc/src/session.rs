//! The protocol rules of one connection, without any input or output.
//!
//! [`Session::on_frame`] takes one received frame and returns the [`Step`]s that the server
//! must run: frames to send, requests for the worker thread, a subscription change, or the end
//! of the connection. The session has no timers: the bridge sends no periodic `Heartbeat`
//! and never ends a quiet connection. A peer that dies closes the socket, and the server
//! sees the end of the stream at once.
//!
//! Order of a connection:
//!
//! 1. The first frame must be `Hello`. Any other first frame gets `HelloReject` with
//!    `REASON_NOT_HELLO`. An API level outside the supported range gets `HelloReject` with
//!    `REASON_API_LEVEL`. A salt that is not 32 bytes gets `HelloReject` with
//!    `REASON_UNSPECIFIED`. The connection then ends.
//! 2. After `HelloAck` the app sends `Configure` and then `Subscribe`. A second `Hello`, a
//!    second `Configure` or a set-up message out of order gets `Goodbye`, and the connection
//!    ends. After `Subscribe`, `Subscribe` can come again.//! 3. `Heartbeat` (optional, ignored), `Command`, `WriteRequest`, `RestoreAll` and `Goodbye`
//!    are accepted at any
//!    time after `HelloAck`. Before set-up is complete, a command of a kind that can change
//!    state gets `STATUS_REFUSED` with `setup_incomplete`, and a write gets
//!    `STATUS_REFUSED_ALLOWLIST` (no profile is set yet). `RestoreAll` runs in every phase after
//!    `Hello`.
//! 4. A frame without a known body, a frame type that only the bridge sends, and an extra
//!    message (body field 18 and up) get a `CommandResult` with id 0 and `STATUS_UNSUPPORTED`.
//!    The connection stays open. The protocol has no other `Unsupported` message. Two extra
//!    messages are served: `ProbeRequest` at any time after `HelloAck` (the probe only reads),
//!    and `BackupRequest` only after set-up is complete (it writes files in the bridge state
//!    folder). Each gets its own answer message (`ProbeResult`, `BackupResult`). A request ID
//!    of 0 and a `BackupRequest` with more than [`MAX_BACKUP_PARTITIONS`] names or a name
//!    longer than [`MAX_PARTITION_NAME_BYTES`] bytes are answered by the session; they never
//!    reach the handler.
//! 5. `FirewallCommand` gets a `FirewallResult`. `OP_LIST` only reads and is accepted at any
//!    time after `HelloAck`. `OP_REPLACE` changes state: it needs a complete set-up and a journal
//!    transaction, like a `WriteRequest`. `OP_CLEAR` puts back the state from before NightJar
//!    changed the firewall, so like `RestoreAll` it runs in every phase after `Hello`; it still
//!    needs a journal transaction. A request ID of 0, an unknown op and more than [`MAX_FIREWALL_RULES`] rules
//!    are answered by the session.
//! 6. `RawFrameRead` and `QmdlWindowRequest` only read the raw data ring ([`crate::raw`]) and
//!    are accepted at any time after `HelloAck`. `RawFrameRead` gets one `RawFrameReadResult`;
//!    `QmdlWindowRequest` gets one or more `QmdlChunk`s, the last one with `last` set. A request
//!    ID of 0 and a `RawFrameRead` with more than [`crate::raw::MAX_READ_REFS`] references are
//!    answered by the session.
//!    A `Command` with a `chunk` is one part of a payload that is too large for one frame
//!    ([`crate::chunks`]). The session joins the parts of one ID and checks the joined command
//!    like any other. A part that breaks a rule gets `STATUS_ERROR` with `chunk_invalid`.
//! 7. `ModuleRequest` gets a `ModuleResult`. It is accepted only after set-up is complete, for
//!    the overlay, firewall and action endpoints. A request ID of 0, an unknown endpoint and an
//!    early request are answered by the session. The handler checks the name and the values.
//!
//! The bridge has no emergency guard and does not wait for calls. `RestoreAll` is always
//! accepted.

use std::time::Instant;

use nj_proto::v1::{
    BackupRequest, BackupResult, Command, CommandResult, Configure, ExtStatus, FileRead,
    FileReadResult, FirewallCommand, FirewallResult, Frame, Goodbye, Hello, HelloAck, HelloReject,
    ModemRestartRecord, ModuleRequest, ModuleResult, OfflineDecodeRequest, OfflineDecodeResult,
    ProbeRequest, ProbeResult, QmdlChunk, QmdlWindowRequest, RawFrameRead, RawFrameReadResult,
    RestoreAll, RingClear, RingDrain, RingEvents, RingReplay, SnapshotBegin, SnapshotRecord,
    SnapshotStatus, SnapshotStatusRequest, StreamKind, Subscribe, SystemCommand,
    SystemCommandResult, WriteRequest, WriteResult, command, command_result, firewall_command,
    frame, hello_ack, hello_reject, module_request, snapshot_begin, write_result,
};

use crate::chunks::{Assembler, CHUNK_INVALID, Joined};
use crate::limits::{
    IDENTIFIER_SALT_BYTES, MAX_API_LEVEL, MIN_API_LEVEL, SCHEMA_MINOR, SHA256_BYTES,
};

/// Error code of the answer to an unknown or misdirected frame type.
pub const UNSUPPORTED_MESSAGE: &str = "unsupported_message";

/// The most partition names in one `BackupRequest`. A longer list is refused by the session.
pub const MAX_BACKUP_PARTITIONS: usize = 32;

/// The longest partition name in a `BackupRequest`, in bytes.
pub const MAX_PARTITION_NAME_BYTES: usize = 32;

/// The `ProbeResult` and `BackupResult` message version of the answers that the session makes.
pub const EXT_RESULT_VERSION: u32 = 1;

/// The most rules in one `FirewallCommand`. A longer list is refused by the session.
pub const MAX_FIREWALL_RULES: usize = 128;

/// Where the connection is in the protocol order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Phase {
    /// Waiting for `Hello`.
    AwaitHello,
    /// `HelloAck` sent. Waiting for `Configure`.
    AwaitConfigure,
    /// Waiting for the first `Subscribe`.
    AwaitSubscribe,
    /// Set-up is complete.
    Active,
    /// The connection ends. No more frames are handled.
    Closed,
}

/// A request for the worker thread.
#[derive(Debug, Clone, PartialEq)]
pub enum Job {
    /// Check and take the device profile.
    Configure(Configure),
    /// Report a new or changed subscription.
    Subscribed(Subscribe),
    /// Run a command.
    Command(Command),
    /// Run a write.
    Write(WriteRequest),
    /// Restore every open journal entry.
    Restore(RestoreAll),
    /// Run the read-only device probe.
    Probe(ProbeRequest),
    /// Copy partitions to the bridge backup folder, read-only on the partitions.
    Backup(BackupRequest),
    /// Read or change the telemetry firewall rules.
    Firewall(FirewallCommand),
    /// Read raw frames from the raw data ring by their references.
    RawRead(RawFrameRead),
    /// Write a modem log window from the raw data ring.
    Qmdl(QmdlWindowRequest),
    /// Call one endpoint of the boot module: an overlay or an action.
    Module(ModuleRequest),
    /// Run one fixed system command with typed arguments.
    System(SystemCommand),
    /// Send the events of the ring buffer again, in parts.
    RingReplay(RingReplay),
    /// Remove events from the ring buffer.
    RingClear(RingClear),
    /// Start or complete the stock snapshot for the global scope or for one SIM.
    SnapshotBegin(SnapshotBegin),
    /// Store the value of one setting before NightJar changes it.
    SnapshotRecord(SnapshotRecord),
    /// Read the state of the stock snapshot. It never starts one.
    SnapshotStatus(SnapshotStatusRequest),
    /// Read a part of an allow-listed file.
    FileRead(FileRead),
    /// Decode one chunk of an imported modem log file without the radio.
    OfflineDecode(OfflineDecodeRequest),
}

/// The streams of a subscription.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StreamPlan {
    /// True when `STREAM_KIND_EVENTS` is subscribed.
    pub events: bool,
    /// True when `STREAM_KIND_HEALTH` is subscribed.
    pub health: bool,
    /// The first ring seq to send again, or `None` for live events only.
    pub from_seq: Option<u64>,
    /// True when `STREAM_KIND_RAW_F3` is subscribed. Research streams are sent only while
    /// research mode is on, and live only.
    pub raw_f3: bool,
    /// True when `STREAM_KIND_RAW_META` is subscribed.
    pub raw_meta: bool,
    /// True when `STREAM_KIND_QMI_INDICATIONS` is subscribed.
    pub qmi_indications: bool,
    /// True when `STREAM_KIND_RAW_FRAMES` is subscribed.
    pub raw_frames: bool,
}

impl StreamPlan {
    /// The research streams of this plan.
    pub fn raw_streams(&self) -> Vec<StreamKind> {
        [
            (self.raw_f3, StreamKind::RawF3),
            (self.raw_meta, StreamKind::RawMeta),
            (self.qmi_indications, StreamKind::QmiIndications),
            (self.raw_frames, StreamKind::RawFrames),
        ]
        .into_iter()
        .filter_map(|(on, kind)| on.then_some(kind))
        .collect()
    }
}

/// What the server must do after a frame or a tick.
#[derive(Debug, Clone, PartialEq)]
pub enum Step {
    /// Send this frame.
    Send(Frame),
    /// Give this request to the worker thread.
    Run(Job),
    /// Start or change the streams.
    Subscribe(StreamPlan),
    /// End the connection after the frames before this step are sent.
    Close,
}

/// The fixed facts of one connection.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionParams {
    /// The authenticated peer UID.
    pub peer_uid: u32,
    /// The pinned certificate digest.
    pub cert_pin: [u8; SHA256_BYTES],
    /// Identifier of this connection. Never 0.
    pub session_id: u64,
    /// Version text for `HelloAck`.
    pub bridge_version: String,
    /// Capability IDs for `HelloAck`.
    pub capabilities: Vec<String>,
}

/// The ring range for `HelloAck`.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct RingRange {
    /// Oldest seq in the ring.
    pub first: Option<u64>,
    /// Newest seq in the ring.
    pub last: Option<u64>,
}

/// `CLOCK_BOOTTIME` in nanoseconds, from the first field of `/proc/uptime` (10 ms resolution).
/// `None` when the file cannot be read or parsed, for example on a host without `/proc`.
pub fn boottime_ns() -> Option<u64> {
    std::fs::read_to_string("/proc/uptime")
        .ok()
        .and_then(|text| parse_uptime_ns(&text))
}

/// Parses the first field of `/proc/uptime` (`seconds.fraction`) to nanoseconds.
pub fn parse_uptime_ns(text: &str) -> Option<u64> {
    let field = text.split_ascii_whitespace().next()?;
    let (whole, fraction) = field.split_once('.').unwrap_or((field, ""));
    if whole.is_empty() || !whole.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    if !fraction.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let seconds: u64 = whole.parse().ok()?;
    // Up to nine fraction digits; more digits are below a nanosecond and are dropped.
    let mut nanos: u64 = 0;
    let mut scale: u64 = 100_000_000;
    for digit in fraction.bytes().take(9) {
        let value = u64::from(digit.checked_sub(b'0')?);
        nanos = nanos.checked_add(value.checked_mul(scale)?)?;
        scale = scale.checked_div(10)?;
    }
    seconds.checked_mul(1_000_000_000)?.checked_add(nanos)
}

/// True when `apiLevel` is in the supported range.
pub fn accepts_api_level(api_level: u32) -> bool {
    (MIN_API_LEVEL..=MAX_API_LEVEL).contains(&api_level)
}

/// True for a command kind that can change state. A `read_only` command of such a kind is
/// refused.
pub fn changes_state(kind: command::Kind) -> bool {
    use command::Kind;
    matches!(
        kind,
        Kind::MaskApply
            | Kind::MaskRestore
            | Kind::CaptureStart
            | Kind::CaptureStop
            | Kind::PartitionBackup
            | Kind::JournalSync
            | Kind::Shutdown
            | Kind::ResearchMode
            // The export copies about 800 MB to shared storage, and the capture decode writes a
            // file, so neither belongs in a read-only command or before the set-up is complete.
            | Kind::BackupExport
            | Kind::DecodeCapture
    )
}

/// The protocol state of one connection.
#[derive(Debug)]
pub struct Session {
    params: SessionParams,
    phase: Phase,
    /// Joins the parts of a command that is too large for one frame.
    chunks: Assembler,
    /// Reads the persistent modem restart record for `HelloAck`.
    modem_restarts: fn() -> Option<ModemRestartRecord>,
    /// How the previous session of this bridge run ended (`hello_ack::SessionEnd`), for `HelloAck`.
    previous_end: i32,
}

/// The default source of the modem restart record: none.
fn no_modem_restarts() -> Option<ModemRestartRecord> {
    None
}

impl Session {
    /// Starts a connection.
    pub fn new(params: SessionParams) -> Self {
        Self {
            params,
            phase: Phase::AwaitHello,
            chunks: Assembler::new(),
            modem_restarts: no_modem_restarts,
            previous_end: hello_ack::SessionEnd::Unspecified as i32,
        }
    }

    /// Sets how the previous session of this bridge run ended. It goes into `HelloAck`, so the
    /// app learns that its last session ended because it read nothing (the app was frozen).
    #[must_use]
    pub fn with_previous_end(mut self, end: hello_ack::SessionEnd) -> Self {
        self.previous_end = end as i32;
        self
    }

    /// Like [`Session::with_previous_end`], on a session in place.
    pub fn set_previous_end(&mut self, end: hello_ack::SessionEnd) {
        self.previous_end = end as i32;
    }

    /// Sets the source of the modem restart record that goes into `HelloAck`. The session reads
    /// it when it answers `Hello`, so the record is as new as the connection.
    #[must_use]
    pub fn with_modem_restarts(mut self, source: fn() -> Option<ModemRestartRecord>) -> Self {
        self.modem_restarts = source;
        self
    }

    /// Where the connection is in the protocol order.
    pub fn phase(&self) -> Phase {
        self.phase
    }

    /// Handles one received frame.
    pub fn on_frame(&mut self, frame: Frame, _now: Instant, ring: RingRange) -> Vec<Step> {
        if self.phase == Phase::Closed {
            return Vec::new();
        }
        if self.phase == Phase::AwaitHello {
            return match frame.body {
                Some(frame::Body::Hello(hello)) => self.on_hello(&hello, ring),
                _ => self.reject(hello_reject::Reason::NotHello),
            };
        }
        match frame.body {
            Some(frame::Body::Hello(_)) => self.goodbye("hello_repeated"),
            Some(frame::Body::Configure(configure)) => self.on_configure(configure),
            Some(frame::Body::Subscribe(subscribe)) => self.on_subscribe(subscribe),
            // Optional: an older app may still send it. It needs no answer.
            Some(frame::Body::Heartbeat(_)) => Vec::new(),
            Some(frame::Body::Goodbye(_)) => {
                self.phase = Phase::Closed;
                vec![Step::Close]
            }
            Some(frame::Body::Command(command)) => self.on_command_part(command),
            Some(frame::Body::WriteRequest(write)) => self.on_write(write),
            Some(frame::Body::RestoreAll(restore)) => vec![Step::Run(Job::Restore(restore))],
            Some(
                frame::Body::HelloAck(_)
                | frame::Body::HelloReject(_)
                | frame::Body::EventBatch(_)
                | frame::Body::RawBatch(_)
                | frame::Body::CommandResult(_)
                | frame::Body::WriteResult(_)
                | frame::Body::Health(_)
                | frame::Body::RestoreReport(_),
            )
            | None => vec![Step::Send(unsupported_frame())],
            Some(frame::Body::ProbeRequest(probe)) => on_probe(probe),
            Some(frame::Body::BackupRequest(backup)) => {
                on_backup(backup, self.phase == Phase::Active)
            }
            Some(frame::Body::FirewallCommand(firewall)) => self.on_firewall(firewall),
            Some(frame::Body::RawFrameRead(read)) => on_raw_read(read),
            Some(frame::Body::QmdlWindowRequest(window)) => on_qmdl(window),
            Some(frame::Body::ModuleRequest(module)) => {
                on_module(module, self.phase == Phase::Active)
            }
            Some(frame::Body::RingReplay(replay)) => {
                on_ring_replay(replay, self.phase == Phase::Active)
            }
            Some(frame::Body::RingClear(clear)) => {
                on_ring_clear(clear, self.phase == Phase::Active)
            }
            Some(frame::Body::SystemCommand(command)) => {
                on_remote_setting(command, self.phase == Phase::Active)
            }
            Some(frame::Body::SnapshotBegin(begin)) => {
                on_snapshot_begin(begin, self.phase == Phase::Active)
            }
            Some(frame::Body::SnapshotRecord(record)) => {
                on_snapshot_record(record, self.phase == Phase::Active)
            }
            Some(frame::Body::SnapshotStatusRequest(request)) => {
                on_snapshot_status(request, self.phase == Phase::Active)
            }
            Some(frame::Body::RingDrain(drain)) => {
                on_ring_drain(drain, self.phase == Phase::Active)
            }
            Some(frame::Body::FileRead(read)) => on_file_read(read, self.phase == Phase::Active),
            Some(frame::Body::OfflineDecodeRequest(decode)) => {
                on_offline_decode(decode, self.phase == Phase::Active)
            }
            // The result messages that only the bridge sends. They get the same answer as an
            // unknown body.
            Some(_) => vec![Step::Send(unsupported_frame())],
        }
    }

    /// Takes one `Command` frame. A command that is one part of a chunked payload waits for its
    /// other parts. The checks of [`on_command`] run on the joined command. A part that breaks a
    /// rule of `PayloadChunk` gets `STATUS_ERROR` with `chunk_invalid`.
    fn on_command_part(&mut self, command: Command) -> Vec<Step> {
        let active = self.phase == Phase::Active;
        match self.chunks.push(command) {
            Joined::Whole(command) => on_command(command, active),
            Joined::Waiting => Vec::new(),
            Joined::Invalid(id) => vec![Step::Send(command_answer(
                id,
                command_result::Status::Error,
                CHUNK_INVALID,
            ))],
        }
    }

    /// Ends the connection with `Goodbye` and `reason`.
    pub fn goodbye(&mut self, reason: &str) -> Vec<Step> {
        self.phase = Phase::Closed;
        vec![
            Step::Send(body(frame::Body::Goodbye(Goodbye {
                reason: reason.to_owned(),
            }))),
            Step::Close,
        ]
    }

    fn reject(&mut self, reason: hello_reject::Reason) -> Vec<Step> {
        self.phase = Phase::Closed;
        vec![
            Step::Send(body(frame::Body::HelloReject(HelloReject {
                reason: reason as i32,
            }))),
            Step::Close,
        ]
    }

    fn on_hello(&mut self, hello: &Hello, ring: RingRange) -> Vec<Step> {
        if !accepts_api_level(hello.api_level) {
            return self.reject(hello_reject::Reason::ApiLevel);
        }
        if hello.identifier_salt.len() != IDENTIFIER_SALT_BYTES {
            return self.reject(hello_reject::Reason::Unspecified);
        }
        self.phase = Phase::AwaitConfigure;
        vec![Step::Send(body(frame::Body::HelloAck(HelloAck {
            bridge_version: self.params.bridge_version.clone(),
            min_api: MIN_API_LEVEL,
            max_api: MAX_API_LEVEL,
            schema_minor: SCHEMA_MINOR,
            session_id: self.params.session_id,
            ring_first_seq: ring.first,
            ring_last_seq: ring.last,
            capabilities: self.params.capabilities.clone(),
            ring_epoch: 0,
            modem_restarts: (self.modem_restarts)(),
            previous_session_end: self.previous_end,
        })))]
    }

    fn on_configure(&mut self, configure: Configure) -> Vec<Step> {
        if self.phase != Phase::AwaitConfigure {
            return self.goodbye("setup_out_of_order");
        }
        if configure.app_uid != self.params.peer_uid {
            return self.goodbye("configure_uid_mismatch");
        }
        if configure.cert_pin.as_slice() != self.params.cert_pin.as_slice() {
            return self.goodbye("configure_pin_mismatch");
        }
        self.phase = Phase::AwaitSubscribe;
        vec![Step::Run(Job::Configure(configure))]
    }

    fn on_subscribe(&mut self, subscribe: Subscribe) -> Vec<Step> {
        if !matches!(self.phase, Phase::AwaitSubscribe | Phase::Active) {
            return self.goodbye("setup_out_of_order");
        }
        self.phase = Phase::Active;
        let has = |kind: StreamKind| subscribe.streams.contains(&(kind as i32));
        let plan = StreamPlan {
            events: has(StreamKind::Events),
            health: has(StreamKind::Health),
            from_seq: subscribe.from_seq,
            raw_f3: has(StreamKind::RawF3),
            raw_meta: has(StreamKind::RawMeta),
            qmi_indications: has(StreamKind::QmiIndications),
            raw_frames: has(StreamKind::RawFrames),
        };
        vec![Step::Subscribe(plan), Step::Run(Job::Subscribed(subscribe))]
    }

    fn on_write(&mut self, write: WriteRequest) -> Vec<Step> {
        if write.txn_id == 0 {
            return vec![Step::Send(write_refusal(
                write.txn_id,
                write_result::Status::RefusedNoTxn,
            ))];
        }
        // Every write changes state. Before set-up is complete no profile allows it.
        if self.phase != Phase::Active {
            log::info!(
                "ipc: write txn {} refused: phase {:?}",
                write.txn_id,
                self.phase
            );
            return vec![Step::Send(write_refusal(
                write.txn_id,
                write_result::Status::RefusedAllowlist,
            ))];
        }
        vec![Step::Run(Job::Write(write))]
    }

    /// Checks a `FirewallCommand` before it reaches the handler. See item 5 of the module
    /// comment.
    fn on_firewall(&mut self, firewall: FirewallCommand) -> Vec<Step> {
        let id = firewall.request_id;
        let answer = |status, code| vec![Step::Send(firewall_answer(id, status, code))];
        if id == 0 {
            return vec![Step::Send(firewall_answer(
                0,
                ExtStatus::Error,
                "invalid_id",
            ))];
        }
        let op = firewall_command::Op::try_from(firewall.op).unwrap_or_default();
        match op {
            firewall_command::Op::Unspecified => {
                return answer(ExtStatus::Unsupported, "unknown_op");
            }
            firewall_command::Op::List => return vec![Step::Run(Job::Firewall(firewall))],
            firewall_command::Op::Replace | firewall_command::Op::Clear => {}
        }
        if firewall.txn_id == 0 {
            return answer(ExtStatus::Refused, "no_txn");
        }
        if firewall.rules.len() > MAX_FIREWALL_RULES {
            return answer(ExtStatus::Refused, "too_many_rules");
        }
        if op == firewall_command::Op::Replace && self.phase != Phase::Active {
            return answer(ExtStatus::Refused, "setup_incomplete");
        }
        vec![Step::Run(Job::Firewall(firewall))]
    }
}

/// Checks a system command before it reaches the handler. The request ID, the message version
/// and the set-up are checked here; the handler checks the typed values and the journal
/// transaction.
fn on_remote_setting(command: SystemCommand, active: bool) -> Vec<Step> {
    let id = command.request_id;
    let answer = |status, code| vec![Step::Send(system_answer(id, status, code))];
    if id == 0 {
        return answer(ExtStatus::Error, "invalid_id");
    }
    if command.version != EXT_RESULT_VERSION {
        return answer(ExtStatus::Unsupported, "unsupported_version");
    }
    if command.command.is_none() {
        return answer(ExtStatus::Unsupported, "unknown_command");
    }
    if !active {
        return answer(ExtStatus::Refused, "setup_incomplete");
    }
    vec![Step::Run(Job::System(command))]
}

/// Checks a boot module request before it reaches the handler. The handler checks the name and
/// the values.
fn on_module(module: ModuleRequest, active: bool) -> Vec<Step> {
    let id = module.request_id;
    let answer = |status, code| vec![Step::Send(module_answer(id, status, code))];
    if id == 0 {
        return answer(ExtStatus::Error, "invalid_id");
    }
    match module_request::Endpoint::try_from(module.endpoint).unwrap_or_default() {
        module_request::Endpoint::Overlay | module_request::Endpoint::Action => {}
        module_request::Endpoint::Unspecified => {
            return answer(ExtStatus::Unsupported, "unknown_endpoint");
        }
    }
    if !active {
        return answer(ExtStatus::Refused, "setup_incomplete");
    }
    vec![Step::Run(Job::Module(module))]
}

/// Checks a `RingDrain` before it reaches the worker. A drain is a replay from `from_seq` to the
/// newest event, so it runs as a `RingReplay` and answers with `RingEvents` parts.
fn on_ring_drain(drain: RingDrain, active: bool) -> Vec<Step> {
    let id = drain.request_id;
    if id == 0 {
        return vec![Step::Send(ring_events_answer(
            0,
            ExtStatus::Error,
            "invalid_id",
        ))];
    }
    if !active {
        return vec![Step::Send(ring_events_answer(
            id,
            ExtStatus::Refused,
            "setup_incomplete",
        ))];
    }
    vec![Step::Run(Job::RingReplay(RingReplay {
        request_id: id,
        version: drain.version,
        from_seq: drain.from_seq,
        to_seq: u64::MAX,
        max_events: drain.max_events,
    }))]
}

/// The longest path of a `FileRead`, in bytes.
pub const MAX_FILE_PATH_BYTES: usize = 4096;

/// The most bytes that one `FileRead` returns (512 KiB), so the answer fits in one frame.
pub const MAX_FILE_READ_BYTES: u32 = 524_288;

/// True when `path` is an absolute path without a dot-dot part, a dot part, an empty part or a NUL
/// byte, and not longer than [`MAX_FILE_PATH_BYTES`]. The handler checks the allow-list.
pub fn file_path_is_plain(path: &str) -> bool {
    if path.len() > MAX_FILE_PATH_BYTES || !path.starts_with('/') || path.contains('\0') {
        return false;
    }
    path.split('/')
        .skip(1)
        .all(|part| !part.is_empty() && part != "." && part != "..")
}

/// Checks a `FileRead` before it reaches the handler. The handler checks the allow-list.
fn on_file_read(read: FileRead, active: bool) -> Vec<Step> {
    let id = read.request_id;
    let answer = |status, code| vec![Step::Send(file_read_answer(id, status, code))];
    if id == 0 {
        return answer(ExtStatus::Error, "invalid_id");
    }
    if !active {
        return answer(ExtStatus::Refused, "setup_incomplete");
    }
    if !file_path_is_plain(&read.path) {
        return answer(ExtStatus::Refused, "path_refused");
    }
    vec![Step::Run(Job::FileRead(read))]
}

/// The largest data of one `OfflineDecodeRequest` chunk (512 KiB).
pub const MAX_OFFLINE_CHUNK_BYTES: usize = 524_288;

/// Checks an `OfflineDecodeRequest` before it reaches the handler. The handler keeps the decoder
/// between the chunks of one request ID and checks their order.
fn on_offline_decode(decode: OfflineDecodeRequest, active: bool) -> Vec<Step> {
    use nj_proto::v1::offline_decode_request::Format;
    let id = decode.request_id;
    let answer = |status, code| vec![Step::Send(offline_decode_answer(id, status, code))];
    if id == 0 {
        return answer(ExtStatus::Error, "invalid_id");
    }
    if !active {
        return answer(ExtStatus::Refused, "setup_incomplete");
    }
    if matches!(
        Format::try_from(decode.format),
        Ok(Format::Unspecified) | Err(_)
    ) {
        return answer(ExtStatus::Unsupported, "format_not_supported");
    }
    if decode.data.len() > MAX_OFFLINE_CHUNK_BYTES {
        return answer(ExtStatus::Error, "chunk_too_large");
    }
    vec![Step::Run(Job::OfflineDecode(decode))]
}

/// Checks a `RingReplay` before it reaches the worker. It only reads the event ring.
fn on_ring_replay(replay: RingReplay, active: bool) -> Vec<Step> {
    let id = replay.request_id;
    if id == 0 {
        return vec![Step::Send(ring_events_answer(
            0,
            ExtStatus::Error,
            "invalid_id",
        ))];
    }
    if !active {
        return vec![Step::Send(ring_events_answer(
            id,
            ExtStatus::Refused,
            "setup_incomplete",
        ))];
    }
    if replay.to_seq < replay.from_seq {
        return vec![Step::Send(ring_events_answer(
            id,
            ExtStatus::Error,
            "bad_range",
        ))];
    }
    vec![Step::Run(Job::RingReplay(replay))]
}

/// Checks a `RingClear` before it reaches the worker.
fn on_ring_clear(clear: RingClear, active: bool) -> Vec<Step> {
    let id = clear.request_id;
    if id == 0 {
        return vec![Step::Send(ext_ack_answer(
            0,
            ExtStatus::Error,
            "invalid_id",
        ))];
    }
    if !active {
        return vec![Step::Send(ext_ack_answer(
            id,
            ExtStatus::Refused,
            "setup_incomplete",
        ))];
    }
    vec![Step::Run(Job::RingClear(clear))]
}

/// Checks a `SnapshotBegin` before it reaches the worker. The handler checks the SIM slot and the
/// items.
fn on_snapshot_begin(begin: SnapshotBegin, active: bool) -> Vec<Step> {
    let id = begin.request_id;
    let answer = |status, code| vec![Step::Send(snapshot_status_answer(id, status, code))];
    if id == 0 {
        return answer(ExtStatus::Error, "invalid_id");
    }
    if begin.version != EXT_RESULT_VERSION {
        return answer(ExtStatus::Unsupported, "unsupported_version");
    }
    match snapshot_begin::Scope::try_from(begin.scope).unwrap_or_default() {
        snapshot_begin::Scope::Global | snapshot_begin::Scope::Sim => {}
        snapshot_begin::Scope::Unspecified => return answer(ExtStatus::Error, "unknown_scope"),
    }
    if !active {
        return answer(ExtStatus::Refused, "setup_incomplete");
    }
    vec![Step::Run(Job::SnapshotBegin(begin))]
}

/// Checks a `SnapshotRecord` before it reaches the worker. Every refusal here is a plain answer.
/// A value that is not recorded does not stop the change that follows.
fn on_snapshot_record(record: SnapshotRecord, active: bool) -> Vec<Step> {
    let id = record.request_id;
    let answer = |status, code| vec![Step::Send(ext_ack_answer(id, status, code))];
    if id == 0 {
        return answer(ExtStatus::Error, "invalid_id");
    }
    if record.version != EXT_RESULT_VERSION {
        return answer(ExtStatus::Unsupported, "unsupported_version");
    }
    if record.txn_id == 0 || record.item.is_none() {
        return answer(ExtStatus::Error, "bad_item");
    }
    if !active {
        return answer(ExtStatus::Refused, "setup_incomplete");
    }
    vec![Step::Run(Job::SnapshotRecord(record))]
}

/// Checks a `SnapshotStatusRequest` before it reaches the worker. It only reads.
fn on_snapshot_status(request: SnapshotStatusRequest, active: bool) -> Vec<Step> {
    let id = request.request_id;
    let answer = |status, code| vec![Step::Send(snapshot_status_answer(id, status, code))];
    if id == 0 {
        return answer(ExtStatus::Error, "invalid_id");
    }
    if request.version != EXT_RESULT_VERSION {
        return answer(ExtStatus::Unsupported, "unsupported_version");
    }
    if !active {
        return answer(ExtStatus::Refused, "setup_incomplete");
    }
    vec![Step::Run(Job::SnapshotStatus(request))]
}

/// A `SnapshotStatus` frame that says the request was not served. No state is reported.
pub fn snapshot_status_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::SnapshotStatus(SnapshotStatus {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        ..SnapshotStatus::default()
    }))
}

/// A last `RingEvents` frame without events.
pub fn ring_events_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::RingEvents(RingEvents {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        events: Vec::new(),
        missing: 0,
        last: true,
    }))
}

/// A `FileReadResult` frame without data.
pub fn file_read_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::FileReadResult(FileReadResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        ..FileReadResult::default()
    }))
}

/// A last `OfflineDecodeResult` frame without events.
pub fn offline_decode_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::OfflineDecodeResult(offline_decode_result_of(
        request_id, status, error_code,
    )))
}

/// A last `OfflineDecodeResult` without events.
pub fn offline_decode_result_of(
    request_id: u64,
    status: ExtStatus,
    error_code: &str,
) -> OfflineDecodeResult {
    OfflineDecodeResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        events: Vec::new(),
        stats: None,
        last: true,
    }
}

/// An `ExtAck` frame.
pub fn ext_ack_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::ExtAck(nj_proto::v1::ExtAck {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
    }))
}

/// A `ModuleResult` frame without read-back values. Nothing changed.
pub fn module_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::ModuleResult(ModuleResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        module_present: false,
        readback: Default::default(),
    }))
}

/// A `SystemCommandResult` frame without output. Nothing ran.
pub fn system_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::SystemCommandResult(SystemCommandResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        ..SystemCommandResult::default()
    }))
}

/// A `FirewallResult` frame without rules. Nothing changed.
pub fn firewall_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::FirewallResult(FirewallResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        rules: Vec::new(),
        attached: false,
    }))
}

/// Checks a command before it reaches the handler. Before set-up is complete (`active` is
/// false), a kind that can change state is refused with `setup_incomplete`.
fn on_command(command: Command, active: bool) -> Vec<Step> {
    if command.id == 0 {
        return vec![Step::Send(command_answer(
            0,
            command_result::Status::Error,
            "invalid_id",
        ))];
    }
    let Ok(kind) = command::Kind::try_from(command.kind) else {
        return vec![Step::Send(command_answer(
            command.id,
            command_result::Status::Unsupported,
            "unknown_kind",
        ))];
    };
    match kind {
        command::Kind::Unspecified => vec![Step::Send(command_answer(
            command.id,
            command_result::Status::Unsupported,
            "unknown_kind",
        ))],
        kind if !active && changes_state(kind) => vec![Step::Send(command_answer(
            command.id,
            command_result::Status::Refused,
            "setup_incomplete",
        ))],
        kind if command.read_only && changes_state(kind) => vec![Step::Send(command_answer(
            command.id,
            command_result::Status::Refused,
            "read_only",
        ))],
        _ => vec![Step::Run(Job::Command(command))],
    }
}

/// Checks a `ProbeRequest` before it reaches the handler. The probe only reads, so it is
/// accepted in every phase after `HelloAck`. The handler checks the version and research mode.
fn on_probe(probe: ProbeRequest) -> Vec<Step> {
    if probe.request_id == 0 {
        return vec![Step::Send(probe_answer(0, ExtStatus::Error, "invalid_id"))];
    }
    vec![Step::Run(Job::Probe(probe))]
}

/// Checks a `BackupRequest` before it reaches the handler. A backup writes files in the bridge
/// state folder, so it needs a complete set-up, like `KIND_PARTITION_BACKUP`. The list size and
/// the name lengths are capped here; the handler checks each name against the backup list.
fn on_backup(backup: BackupRequest, active: bool) -> Vec<Step> {
    let id = backup.request_id;
    let refuse = |code| vec![Step::Send(backup_answer(id, ExtStatus::Refused, code))];
    if id == 0 {
        return vec![Step::Send(backup_answer(0, ExtStatus::Error, "invalid_id"))];
    }
    if !active {
        return refuse("setup_incomplete");
    }
    if backup.partitions.len() > MAX_BACKUP_PARTITIONS {
        return refuse("too_many_partitions");
    }
    if backup
        .partitions
        .iter()
        .any(|name| name.len() > MAX_PARTITION_NAME_BYTES)
    {
        return refuse("partition_invalid");
    }
    vec![Step::Run(Job::Backup(backup))]
}

/// Checks a `RawFrameRead` before it reaches the worker. It only reads the raw data ring.
fn on_raw_read(read: RawFrameRead) -> Vec<Step> {
    if read.request_id == 0 {
        return vec![Step::Send(raw_read_answer(
            0,
            ExtStatus::Error,
            "invalid_id",
        ))];
    }
    if read.raw_refs.len() > crate::raw::MAX_READ_REFS {
        return vec![Step::Send(raw_read_answer(
            read.request_id,
            ExtStatus::Refused,
            "too_many_refs",
        ))];
    }
    vec![Step::Run(Job::RawRead(read))]
}

/// Checks a `QmdlWindowRequest` before it reaches the worker. It only reads the raw data ring.
fn on_qmdl(window: QmdlWindowRequest) -> Vec<Step> {
    if window.request_id == 0 {
        return vec![Step::Send(qmdl_answer(0, ExtStatus::Error, "invalid_id"))];
    }
    if window.to_elapsed_ns < window.from_elapsed_ns {
        return vec![Step::Send(qmdl_answer(
            window.request_id,
            ExtStatus::Error,
            "bad_range",
        ))];
    }
    vec![Step::Run(Job::Qmdl(window))]
}

/// A `RawFrameReadResult` frame without items.
pub fn raw_read_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::RawFrameReadResult(RawFrameReadResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        items: Vec::new(),
    }))
}

/// A last `QmdlChunk` frame without data.
pub fn qmdl_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::QmdlChunk(QmdlChunk {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        index: 0,
        data: Vec::new(),
        last: true,
        total_bytes: 0,
    }))
}

/// A `ProbeResult` frame without a report.
pub fn probe_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::ProbeResult(ProbeResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        report: Vec::new(),
    }))
}

/// A `BackupResult` frame without items. Nothing was copied.
pub fn backup_answer(request_id: u64, status: ExtStatus, error_code: &str) -> Frame {
    body(frame::Body::BackupResult(BackupResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        items: Vec::new(),
    }))
}

/// Wraps one body in a frame.
pub fn body(body: frame::Body) -> Frame {
    Frame { body: Some(body) }
}

/// A `CommandResult` frame without payload.
pub fn command_answer(id: u64, status: command_result::Status, error_code: &str) -> Frame {
    body(frame::Body::CommandResult(CommandResult {
        id,
        status: status as i32,
        error_code: error_code.to_owned(),
        payload: Vec::new(),
        chunk: None,
    }))
}

/// A `WriteResult` frame that refuses a write. Nothing was written.
pub fn write_refusal(txn_id: u64, status: write_result::Status) -> Frame {
    body(frame::Body::WriteResult(WriteResult {
        txn_id,
        status: status as i32,
        readback: Vec::new(),
        readback_absent: false,
        request_id: 0,
        old_value_not_saved: false,
    }))
}

/// The answer to a frame without a known body.
pub fn unsupported_frame() -> Frame {
    command_answer(0, command_result::Status::Unsupported, UNSUPPORTED_MESSAGE)
}

#[cfg(test)]
mod tests {
    use nj_proto::v1::{ExtAck, ModuleRequest, QmdlChunk, system_command};

    use super::*;

    const PEER_UID: u32 = 10_234;
    const PIN: [u8; SHA256_BYTES] = [0xBA; SHA256_BYTES];

    fn new_session() -> Session {
        let params = SessionParams {
            peer_uid: PEER_UID,
            cert_pin: PIN,
            session_id: 7,
            bridge_version: "test".to_owned(),
            capabilities: Vec::new(),
        };
        Session::new(params)
    }

    fn hello() -> Frame {
        body(frame::Body::Hello(Hello {
            api_level: MIN_API_LEVEL,
            identifier_salt: vec![1; IDENTIFIER_SALT_BYTES],
            ..Hello::default()
        }))
    }

    fn configure() -> Frame {
        body(frame::Body::Configure(Configure {
            profile_bytes: vec![1],
            app_uid: PEER_UID,
            cert_pin: PIN.to_vec(),
            ..Configure::default()
        }))
    }

    fn extra_messages() -> [Frame; 4] {
        [
            body(frame::Body::SystemCommandResult(
                SystemCommandResult::default(),
            )),
            body(frame::Body::FileReadResult(FileReadResult::default())),
            body(frame::Body::ExtAck(ExtAck::default())),
            body(frame::Body::QmdlChunk(QmdlChunk::default())),
        ]
    }

    fn is_unsupported_answer(steps: &[Step]) -> bool {
        steps == [Step::Send(unsupported_frame())]
    }

    #[test]
    fn extra_messages_get_unsupported_before_setup_is_complete() {
        let now = Instant::now();
        let ring = RingRange::default();
        let mut session = new_session();
        let _ = session.on_frame(hello(), now, ring);
        assert_eq!(session.phase(), Phase::AwaitConfigure);
        for frame in extra_messages() {
            let steps = session.on_frame(frame, now, ring);
            assert!(is_unsupported_answer(&steps), "steps: {steps:?}");
            assert_eq!(session.phase(), Phase::AwaitConfigure);
        }
    }

    #[test]
    fn extra_messages_get_unsupported_when_active() {
        let now = Instant::now();
        let ring = RingRange::default();
        let mut session = new_session();
        let _ = session.on_frame(hello(), now, ring);
        let _ = session.on_frame(configure(), now, ring);
        let subscribe = body(frame::Body::Subscribe(Subscribe {
            streams: vec![StreamKind::Events as i32],
            ..Subscribe::default()
        }));
        let _ = session.on_frame(subscribe, now, ring);
        assert_eq!(session.phase(), Phase::Active);
        for frame in extra_messages() {
            let steps = session.on_frame(frame, now, ring);
            assert!(is_unsupported_answer(&steps), "steps: {steps:?}");
            assert_eq!(session.phase(), Phase::Active);
        }
    }

    #[test]
    fn an_extra_message_as_the_first_frame_gets_not_hello() {
        let now = Instant::now();
        let mut session = new_session();
        let steps = session.on_frame(
            body(frame::Body::SystemCommandResult(
                SystemCommandResult::default(),
            )),
            now,
            RingRange::default(),
        );
        let reason = steps.iter().find_map(|step| match step {
            Step::Send(Frame {
                body: Some(frame::Body::HelloReject(reject)),
            }) => Some(reject.reason()),
            _ => None,
        });
        assert_eq!(reason, Some(hello_reject::Reason::NotHello));
        assert!(steps.contains(&Step::Close));
    }

    fn system_frame(request_id: u64, version: u32, with_command: bool) -> Frame {
        body(frame::Body::SystemCommand(SystemCommand {
            request_id,
            version,
            txn_id: 9,
            command: with_command.then_some(system_command::Command::AirplaneMode(
                system_command::AirplaneMode { on: false },
            )),
        }))
    }

    #[test]
    fn a_system_command_reaches_the_worker_only_when_active_and_valid() {
        let now = Instant::now();
        let ring = RingRange::default();
        let answer = |steps: Vec<Step>| match steps.as_slice() {
            [
                Step::Send(Frame {
                    body: Some(frame::Body::SystemCommandResult(result)),
                }),
            ] => Some((
                result.request_id,
                result.status(),
                result.error_code.clone(),
            )),
            _ => None,
        };
        let mut active = active_session(now);
        assert!(matches!(
            active
                .on_frame(system_frame(4, EXT_RESULT_VERSION, true), now, ring)
                .as_slice(),
            [Step::Run(Job::System(c))] if c.request_id == 4
        ));
        assert_eq!(
            answer(active.on_frame(system_frame(0, EXT_RESULT_VERSION, true), now, ring)),
            Some((0, ExtStatus::Error, "invalid_id".to_owned()))
        );
        assert_eq!(
            answer(active.on_frame(system_frame(5, 2, true), now, ring)),
            Some((5, ExtStatus::Unsupported, "unsupported_version".to_owned()))
        );
        assert_eq!(
            answer(active.on_frame(system_frame(6, EXT_RESULT_VERSION, false), now, ring)),
            Some((6, ExtStatus::Unsupported, "unknown_command".to_owned()))
        );
        let mut setup = new_session();
        let _ = setup.on_frame(hello(), now, ring);
        assert_eq!(
            answer(setup.on_frame(system_frame(7, EXT_RESULT_VERSION, true), now, ring)),
            Some((7, ExtStatus::Refused, "setup_incomplete".to_owned()))
        );
    }

    fn active_session(now: Instant) -> Session {
        let ring = RingRange::default();
        let mut session = new_session();
        let _ = session.on_frame(hello(), now, ring);
        let _ = session.on_frame(configure(), now, ring);
        let subscribe = body(frame::Body::Subscribe(Subscribe::default()));
        let _ = session.on_frame(subscribe, now, ring);
        assert_eq!(session.phase(), Phase::Active);
        session
    }

    #[test]
    fn ring_requests_reach_the_worker_only_when_active_and_valid() {
        let now = Instant::now();
        let ring = RingRange::default();
        let replay = |id, from, to| {
            body(frame::Body::RingReplay(RingReplay {
                request_id: id,
                version: 1,
                from_seq: from,
                to_seq: to,
                max_events: 0,
            }))
        };
        let clear = |id| {
            body(frame::Body::RingClear(RingClear {
                request_id: id,
                version: 1,
                up_to_seq: u64::MAX,
            }))
        };
        let mut session = active_session(now);
        let steps = session.on_frame(replay(5, 0, 9), now, ring);
        assert!(matches!(steps.as_slice(), [Step::Run(Job::RingReplay(_))]));
        let steps = session.on_frame(clear(6), now, ring);
        assert!(matches!(steps.as_slice(), [Step::Run(Job::RingClear(_))]));
        assert_eq!(
            session.on_frame(replay(5, 9, 0), now, ring),
            vec![Step::Send(ring_events_answer(
                5,
                ExtStatus::Error,
                "bad_range"
            ))]
        );
        assert_eq!(
            session.on_frame(replay(0, 0, 9), now, ring),
            vec![Step::Send(ring_events_answer(
                0,
                ExtStatus::Error,
                "invalid_id"
            ))]
        );
        assert_eq!(
            session.on_frame(clear(0), now, ring),
            vec![Step::Send(ext_ack_answer(
                0,
                ExtStatus::Error,
                "invalid_id"
            ))]
        );
    }

    fn module(endpoint: module_request::Endpoint, request_id: u64) -> Frame {
        body(frame::Body::ModuleRequest(ModuleRequest {
            request_id,
            version: 1,
            txn_id: 4,
            endpoint: endpoint as i32,
            name: "gps_conf".to_owned(),
            ..ModuleRequest::default()
        }))
    }

    fn module_status(steps: &[Step]) -> Option<(ExtStatus, String)> {
        match steps {
            [
                Step::Send(Frame {
                    body: Some(frame::Body::ModuleResult(result)),
                }),
            ] => Some((result.status(), result.error_code.clone())),
            _ => None,
        }
    }

    #[test]
    fn a_module_request_for_each_served_endpoint_runs_when_active() {
        let now = Instant::now();
        let mut session = active_session(now);
        for endpoint in [
            module_request::Endpoint::Overlay,
            module_request::Endpoint::Action,
        ] {
            let steps = session.on_frame(module(endpoint, 3), now, RingRange::default());
            assert!(
                matches!(steps.as_slice(), [Step::Run(Job::Module(m))] if m.request_id == 3),
                "steps: {steps:?}"
            );
        }
    }

    #[test]
    fn a_module_request_is_checked_before_it_runs() {
        let now = Instant::now();
        let ring = RingRange::default();
        let mut session = active_session(now);
        let steps = session.on_frame(module(module_request::Endpoint::Overlay, 0), now, ring);
        assert_eq!(
            module_status(&steps),
            Some((ExtStatus::Error, "invalid_id".to_owned()))
        );
        let steps = session.on_frame(module(module_request::Endpoint::Unspecified, 5), now, ring);
        assert_eq!(
            module_status(&steps),
            Some((ExtStatus::Unsupported, "unknown_endpoint".to_owned()))
        );

        let mut early = new_session();
        let _ = early.on_frame(hello(), now, ring);
        let steps = early.on_frame(module(module_request::Endpoint::Overlay, 6), now, ring);
        assert_eq!(
            module_status(&steps),
            Some((ExtStatus::Refused, "setup_incomplete".to_owned()))
        );
    }

    #[test]
    fn a_module_request_for_the_removed_firewall_endpoint_is_unknown() {
        let now = Instant::now();
        let mut session = active_session(now);
        // Endpoint number 2 once carried the downloader grants. It is reserved and not served.
        let request = ModuleRequest {
            request_id: 8,
            version: 1,
            txn_id: 9,
            endpoint: 2,
            name: "download_allow".to_owned(),
            ..ModuleRequest::default()
        };
        let steps = session.on_frame(
            body(frame::Body::ModuleRequest(request)),
            now,
            RingRange::default(),
        );
        assert_eq!(
            module_status(&steps),
            Some((ExtStatus::Unsupported, "unknown_endpoint".to_owned()))
        );
    }

    fn firewall(op: firewall_command::Op, request_id: u64, txn_id: u64) -> FirewallCommand {
        FirewallCommand {
            request_id,
            version: 1,
            txn_id,
            op: op as i32,
            rules: Vec::new(),
        }
    }

    fn firewall_frame(command: FirewallCommand) -> Frame {
        body(frame::Body::FirewallCommand(command))
    }

    /// The status and error code of a session answer, or `None` when the command ran.
    fn firewall_refusal(steps: &[Step]) -> Option<(ExtStatus, String)> {
        steps.iter().find_map(|step| match step {
            Step::Send(Frame {
                body: Some(frame::Body::FirewallResult(result)),
            }) => Some((result.status(), result.error_code.clone())),
            _ => None,
        })
    }

    fn runs_firewall(steps: &[Step]) -> bool {
        matches!(steps, [Step::Run(Job::Firewall(_))])
    }

    #[test]
    fn a_firewall_replace_runs_when_active() {
        let now = Instant::now();
        let mut session = active_session(now);
        let steps = session.on_frame(
            firewall_frame(firewall(firewall_command::Op::Replace, 5, 9)),
            now,
            RingRange::default(),
        );
        assert!(runs_firewall(&steps), "steps: {steps:?}");
    }

    #[test]
    fn a_firewall_replace_before_setup_is_refused_and_list_and_clear_run() {
        let now = Instant::now();
        let ring = RingRange::default();
        let mut session = new_session();
        let _ = session.on_frame(hello(), now, ring);
        let replace = session.on_frame(
            firewall_frame(firewall(firewall_command::Op::Replace, 5, 9)),
            now,
            ring,
        );
        assert_eq!(
            firewall_refusal(&replace),
            Some((ExtStatus::Refused, "setup_incomplete".to_owned()))
        );
        let list = session.on_frame(
            firewall_frame(firewall(firewall_command::Op::List, 6, 0)),
            now,
            ring,
        );
        assert!(runs_firewall(&list), "steps: {list:?}");
        // A clear puts back the stock firewall, so it never waits for the set-up.
        let clear = session.on_frame(
            firewall_frame(firewall(firewall_command::Op::Clear, 7, 9)),
            now,
            ring,
        );
        assert!(runs_firewall(&clear), "steps: {clear:?}");
        assert_eq!(session.phase(), Phase::AwaitConfigure);
    }

    #[test]
    fn bad_firewall_commands_are_answered_by_the_session() {
        let now = Instant::now();
        let ring = RingRange::default();
        let mut session = active_session(now);
        let cases = [
            (
                firewall(firewall_command::Op::List, 0, 0),
                ExtStatus::Error,
                "invalid_id",
            ),
            (
                firewall(firewall_command::Op::Unspecified, 3, 9),
                ExtStatus::Unsupported,
                "unknown_op",
            ),
            (
                FirewallCommand {
                    op: 77,
                    ..firewall(firewall_command::Op::List, 3, 9)
                },
                ExtStatus::Unsupported,
                "unknown_op",
            ),
            (
                firewall(firewall_command::Op::Replace, 3, 0),
                ExtStatus::Refused,
                "no_txn",
            ),
            (
                firewall(firewall_command::Op::Clear, 3, 0),
                ExtStatus::Refused,
                "no_txn",
            ),
            (
                FirewallCommand {
                    rules: vec![
                        nj_proto::v1::FirewallRule::default();
                        MAX_FIREWALL_RULES.saturating_add(1)
                    ],
                    ..firewall(firewall_command::Op::Replace, 3, 9)
                },
                ExtStatus::Refused,
                "too_many_rules",
            ),
        ];
        for (command, status, code) in cases {
            let steps = session.on_frame(firewall_frame(command), now, ring);
            assert_eq!(
                firewall_refusal(&steps),
                Some((status, code.to_owned())),
                "steps: {steps:?}"
            );
            assert_eq!(session.phase(), Phase::Active);
        }
    }
}
