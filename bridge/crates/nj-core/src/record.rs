//! Internal records that decoders produce.
//!
//! Records stay inside the bridge. They never cross the app socket. A [`crate::Normalize`]
//! implementation turns them into the events that the bridge streams to the app.
//!
//! Every record struct is `#[non_exhaustive]`, so that this crate can add fields later without
//! a break in the decoder crates. Other crates make a record with `new(time)` (or `Default`) and
//! then set the public fields one by one.

/// When a record happened.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct RecordTime {
    /// The modem timestamp from the frame, in modem ticks. `None` when the source has no modem
    /// clock.
    pub modem_ts: Option<u64>,
    /// The `CLOCK_BOOTTIME` time in nanoseconds when the bridge received the frame.
    pub received_ns: i64,
}

impl RecordTime {
    /// A time with a modem timestamp.
    pub fn modem(modem_ts: u64, received_ns: i64) -> Self {
        Self {
            modem_ts: Some(modem_ts),
            received_ns,
        }
    }

    /// A time without a modem timestamp.
    pub fn received(received_ns: i64) -> Self {
        Self {
            modem_ts: None,
            received_ns,
        }
    }
}

/// One decoded F3 debug message (DIAG `0x9D` or `0x99`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct F3Record {
    /// When the message happened. The modem timestamp is the u64 at frame offset 4.
    pub time: RecordTime,
    /// The subscription ID from a multi-SIM wrapper, when the frame has one.
    pub sub_id: Option<u8>,
    /// The DIAG command code of the frame, `0x9D` or `0x99`.
    pub frame_type: u8,
    /// The subsystem ID of the message, when the frame carries it.
    pub ssid: Option<u16>,
    /// The message level mask, when the frame carries it.
    pub level: Option<u32>,
    /// The hash that identifies the message in the message database (u32 at frame offset 12).
    /// It is always kept, so that the message can be decoded again later.
    pub hash: u32,
    /// The source file name from the message database. `None` when the database has no entry
    /// or the entry has no file name.
    pub file: Option<String>,
    /// The source line number from the message database.
    pub line: Option<u32>,
    /// The format ID from the message database.
    pub format_id: Option<u32>,
    /// The width of one argument in bytes, as the frame gives it.
    pub arg_width: u8,
    /// The arguments, in order, each widened to 64 bits without sign extension.
    pub args: Vec<u64>,
    /// The formatted text, when the decoder knows the format string.
    pub text: Option<String>,
    /// True when the database entry has no file name (a stripped entry).
    pub stripped: bool,
    /// The sha256 of the message database that decoded the message. `None` when the bridge did
    /// not decode it, for example after a database mismatch.
    pub qdb_sha256: Option<[u8; 32]>,
}

impl F3Record {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// The plaintext header of one encrypted log frame (DIAG `0x9E`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct MetaRecord {
    /// When the frame happened. The modem timestamp is the u64 at frame offset 24.
    pub time: RecordTime,
    /// The subscription ID (u32 at frame offset 4).
    pub sub_id: u32,
    /// The 4 bytes at frame offset 8, not interpreted.
    pub reserved: [u8; 4],
    /// The sequence number per subscription (u64 at frame offset 12).
    pub seq: u64,
    /// The length field (u16 at frame offset 20).
    pub len: u16,
    /// The log code of the encrypted packet (u16 at frame offset 22).
    pub log_code: u16,
    /// The 32-byte plaintext header, as received.
    pub header: [u8; 32],
    /// The ciphertext after the header. `None` by default. Only research mode keeps it.
    pub ciphertext: Option<Vec<u8>>,
}

impl MetaRecord {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// A skip in the sequence numbers of encrypted log frames for one subscription.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct MetaGapRecord {
    /// When the decoder saw the skip.
    pub time: RecordTime,
    /// The subscription ID.
    pub sub_id: u32,
    /// The first missing sequence number.
    pub from: u64,
    /// The last missing sequence number.
    pub to: u64,
}

impl MetaGapRecord {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// One plaintext DIAG log packet (`0x10`, or `0x10` inside a `0x98` multi-SIM wrapper).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct LogPacketRecord {
    /// When the packet happened. The modem timestamp is the u64 after the log code.
    pub time: RecordTime,
    /// The subscription ID from the `0x98` wrapper, when the frame has one.
    pub sub_id: Option<u8>,
    /// The log code, for example `0xB0C0`.
    pub log_code: u16,
    /// The packet version, for packets that have one.
    pub version: Option<u8>,
    /// The logical channel type, for OTA packets that have one.
    pub channel: Option<u8>,
    /// The radio bearer ID, for OTA packets that have one.
    pub radio_bearer: Option<u8>,
    /// The physical cell ID, for OTA packets that have one.
    pub pci: Option<u16>,
    /// The channel number (EARFCN, NR-ARFCN, UARFCN or ARFCN), for OTA packets that have one.
    pub arfcn: Option<u32>,
    /// The system frame number, for packets that have one.
    pub sfn: Option<u16>,
    /// The payload after the log header. For OTA codes this is the raw PDU.
    pub payload: Vec<u8>,
}

impl LogPacketRecord {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// The network type of an over-the-air message.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum OtaNetType {
    /// The network type is not known.
    #[default]
    Unknown,
    /// 2G GSM.
    Gsm,
    /// 3G UMTS.
    Umts,
    /// 4G LTE.
    Lte,
    /// 5G NR.
    Nr,
}

/// The protocol layer of an over-the-air message.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum OtaProtocol {
    /// The layer is not known.
    #[default]
    Unknown,
    /// Radio resource control (RRC, or GSM RR).
    Rrc,
    /// Non-access stratum (EMM, 5GMM, or UMTS MM/GMM).
    Nas,
}

/// The direction of an over-the-air message.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum OtaDirection {
    /// The direction is not known.
    #[default]
    Unknown,
    /// From the network to the phone.
    Downlink,
    /// From the phone to the network.
    Uplink,
}

/// The procedure that a network reject belongs to.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum RejectProcedure {
    /// The procedure is not known.
    #[default]
    Unknown,
    /// Attach.
    Attach,
    /// Tracking area update, or location or routing area update.
    AreaUpdate,
    /// Service request.
    Service,
    /// 5G registration.
    Registration,
}

/// One cell reselection priority from system information.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ReselectionPriority {
    /// The network type of the frequency.
    pub net_type: OtaNetType,
    /// The channel number of the frequency.
    pub arfcn: u32,
    /// The priority, 0 (lowest) to 7.
    pub priority: u8,
}

/// The typed content of one over-the-air message. The variants hold only the fields that the
/// analyzers need.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum OtaMessage {
    /// A message that the decoder parsed but does not extract.
    #[default]
    Other,
    /// System information with cell reselection priorities (for example LTE SIB1, SIB6, SIB7).
    SystemInfo {
        /// The system information block number.
        sib: u8,
        /// The reselection priorities in the block.
        priorities: Vec<ReselectionPriority>,
    },
    /// A connection release, with redirect information when present.
    ConnectionRelease {
        /// The network type of the redirect target.
        redirect_net_type: Option<OtaNetType>,
        /// The channel number of the redirect target.
        redirect_arfcn: Option<u32>,
        /// True when the release carries idle-mode mobility control information.
        idle_mobility_info: bool,
    },
    /// A measurement configuration.
    MeasConfig {
        /// True when the network asks for location information in reports.
        include_location_info: bool,
    },
    /// A UE capability enquiry.
    CapabilityEnquiry,
    /// A UE information request.
    UeInformationRequest,
    /// A security mode or cipher mode command.
    SecurityModeCommand {
        /// The ciphering algorithm number (for example 0 for EEA0 or A5/0).
        cipher_alg: Option<u8>,
        /// The integrity algorithm number (for example 0 for EIA0).
        integrity_alg: Option<u8>,
    },
    /// An identity request.
    IdentityRequest {
        /// The identity type that the network asks for (for example 1 for IMSI).
        identity_type: u8,
    },
    /// A network reject.
    Reject {
        /// The procedure that the network rejected.
        procedure: RejectProcedure,
        /// The cause value.
        cause: u8,
    },
    /// An authentication reject.
    AuthenticationReject,
}

/// One plaintext over-the-air signalling message (RRC or NAS).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct OtaRecord {
    /// When the message happened.
    pub time: RecordTime,
    /// The subscription ID from the log packet, when it has one.
    pub sub_id: Option<u8>,
    /// The log code of the packet that carried the message.
    pub log_code: u16,
    /// The network type.
    pub net_type: OtaNetType,
    /// The protocol layer.
    pub protocol: OtaProtocol,
    /// The message direction.
    pub direction: OtaDirection,
    /// The message type number in its protocol.
    pub message_type: u8,
    /// The typed content.
    pub message: OtaMessage,
    /// The encoded message. Empty when the decoder does not keep it.
    pub pdu: Vec<u8>,
}

impl OtaRecord {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// One QMI indication from a modem service.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct QmiIndication {
    /// When the bridge received the indication.
    pub time: RecordTime,
    /// The QMI service ID, for example 3 for NAS.
    pub service: u8,
    /// The transaction ID from the QMI header.
    pub txn: u16,
    /// The QMI message ID.
    pub message_id: u16,
    /// The TLV area of the message, not parsed.
    pub tlvs: Vec<u8>,
    /// The subscription of the client that got the indication (0 primary, 1 secondary), when
    /// the client is bound to one. `None` when it is not known.
    pub sub_id: Option<u8>,
}

impl QmiIndication {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// The state of a remote processor, for example the modem.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum RemoteprocState {
    /// The state is not known.
    #[default]
    Unknown,
    /// The processor runs.
    Running,
    /// The processor stopped normally.
    Offline,
    /// The processor crashed.
    Crashed,
}

/// One state change of a remote processor.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct RemoteprocEvent {
    /// When the bridge saw the change.
    pub time: RecordTime,
    /// The processor name, for example `mss`.
    pub name: String,
    /// The state before the change.
    pub from: RemoteprocState,
    /// The state after the change.
    pub to: RemoteprocState,
    /// True when the bridge also saw a `devcoredump` uevent.
    pub devcoredump_seen: bool,
}

impl RemoteprocEvent {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// How a process connects to the modem.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum ModemClientKind {
    /// The kind is not known.
    #[default]
    Unknown,
    /// An `AF_QIPCRTR` socket.
    Qrtr,
    /// A `diag-router` client connection.
    DiagRouter,
    /// An open QMI device node.
    QmiNode,
}

/// One process that has a connection to the modem and is not on the known-client list.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct ModemClientEvent {
    /// When the bridge saw the client.
    pub time: RecordTime,
    /// The process ID.
    pub pid: u32,
    /// The Linux user ID of the process.
    pub uid: u32,
    /// The executable path of the process.
    pub exe: String,
    /// How the process connects to the modem.
    pub kind: ModemClientKind,
}

impl ModemClientEvent {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// A remote IP address. The bridge has its own type because it never uses the standard
/// network types.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum EgressAddr {
    /// The address is not known.
    #[default]
    Unknown,
    /// An IPv4 address, in network byte order.
    V4([u8; 4]),
    /// An IPv6 address, in network byte order.
    V6([u8; 16]),
}

/// What the firewall did with a logged packet.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub enum EgressVerdict {
    /// The verdict is not known.
    #[default]
    Unknown,
    /// The packet was logged for observation and allowed.
    Observed,
    /// The firewall rejected the packet.
    Rejected,
}

/// One outgoing packet that the firewall logged. Payload bytes are never kept.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct EgressEvent {
    /// When the bridge saw the packet.
    pub time: RecordTime,
    /// The Linux user ID of the app or process.
    pub uid: u32,
    /// The IP protocol number, for example 6 for TCP.
    pub proto: u8,
    /// The remote address.
    pub dst: EgressAddr,
    /// The remote port.
    pub dport: u16,
    /// The packet length in bytes.
    pub bytes: u32,
    /// What the firewall did.
    pub verdict: EgressVerdict,
}

impl EgressEvent {
    /// Makes a record with the time set and every other field empty.
    pub fn new(time: RecordTime) -> Self {
        Self {
            time,
            ..Self::default()
        }
    }
}

/// One internal record from any decoder.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub enum Record {
    /// An F3 debug message.
    F3(F3Record),
    /// The plaintext header of an encrypted log frame.
    Meta(MetaRecord),
    /// A skip in the encrypted log sequence.
    MetaGap(MetaGapRecord),
    /// A DIAG log packet.
    LogPacket(LogPacketRecord),
    /// A plaintext over-the-air message.
    Ota(OtaRecord),
    /// A QMI indication.
    Qmi(QmiIndication),
    /// A remote processor state change.
    Remoteproc(RemoteprocEvent),
    /// A process with a modem connection.
    ModemClient(ModemClientEvent),
    /// An outgoing packet that the firewall logged.
    Egress(EgressEvent),
}

impl Record {
    /// When the record happened.
    pub fn time(&self) -> RecordTime {
        match self {
            Self::F3(r) => r.time,
            Self::Meta(r) => r.time,
            Self::MetaGap(r) => r.time,
            Self::LogPacket(r) => r.time,
            Self::Ota(r) => r.time,
            Self::Qmi(r) => r.time,
            Self::Remoteproc(r) => r.time,
            Self::ModemClient(r) => r.time,
            Self::Egress(r) => r.time,
        }
    }

    /// A short, fixed name of the record kind, for logs and counters.
    pub fn kind(&self) -> &'static str {
        match self {
            Self::F3(_) => "f3",
            Self::Meta(_) => "meta",
            Self::MetaGap(_) => "meta_gap",
            Self::LogPacket(_) => "log_packet",
            Self::Ota(_) => "ota",
            Self::Qmi(_) => "qmi",
            Self::Remoteproc(_) => "remoteproc",
            Self::ModemClient(_) => "modem_client",
            Self::Egress(_) => "egress",
        }
    }
}
