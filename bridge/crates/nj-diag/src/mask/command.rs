//! DIAG mask commands: their typed form, their raw layout, and the replies to mask queries.
//!
//! Three mask families control what the modem logs:
//!
//! * log masks, opcode `0x73` (LOG_CONFIG), one bit per log code, per equipment id;
//! * F3 message masks, opcode `0x7D` (EXT_MSG_CONFIG), one `u32` per subsystem id (SSID);
//! * the event mask, opcodes `0x81` (get) and `0x82` (set), one bit per event id.
//!
//! All numbers are little-endian. The layouts:
//!
//! | Request | Bytes |
//! |---|---|
//! | log, disable all | `73 00 00 00 <u32 0>` |
//! | log, read id ranges | `73 00 00 00 <u32 1>` |
//! | log, set mask | `73 00 00 00 <u32 3> <u32 equip_id> <u32 num_items> <mask, num_items bits>` |
//! | log, get mask | `73 00 00 00 <u32 4> <u32 equip_id>` |
//! | message, read SSID ranges | `7D 01` |
//! | message, get runtime masks | `7D 03 <u16 ssid_first> <u16 ssid_last>` |
//! | message, set runtime masks | `7D 04 <u16 ssid_first> <u16 ssid_last> <u16 0> <u32 mask> x (last - first + 1)` |
//! | message, set all runtime masks | `7D 05 <u8 0> <u8 0> <u32 mask>` |
//! | event report control | `60 <u8 enable>` |
//! | event mask, get | `81 00 00 00` |
//! | event mask, set | `82 00 00 00 <u16 num_bits> <mask, num_bits bits>` |
//!
//! | Reply | Bytes |
//! |---|---|
//! | log, any operation | `<8 echoed bytes> <u32 status>`, then the operation data |
//! | log, read id ranges | status, then 16 x `<u32 items>` |
//! | log, get or set mask | status, then `<u32 equip_id> <u32 num_items> <mask>` |
//! | message, read SSID ranges | `7D 01 <u8 status> <u8 0> <u32 count>`, then count x `<u16 first> <u16 last>` |
//! | message, get or set runtime masks | `7D 0x <u16 first> <u16 last> <u8 status> <u8 0>`, then the masks |
//! | event mask, get or set | `8x <u8 status> <u16 0> <u16 num_bits> <mask>` |
//!
//! The reply layouts above are kept as a reference. NightJar no longer reads masks back: the
//! logger session applies the mask file, and nothing checks it afterwards.

use nj_core::{BridgeError, MAX_FRAME_LEN};

/// Log mask command opcode.
pub const LOG_CONFIG: u8 = 0x73;
/// F3 message mask command opcode.
pub const EXT_MSG_CONFIG: u8 = 0x7D;
/// Event report control opcode.
pub const EVENT_REPORT_CONTROL: u8 = 0x60;
/// Event mask get opcode.
pub const EVENT_MASK_GET: u8 = 0x81;
/// Event mask set opcode.
pub const EVENT_MASK_SET: u8 = 0x82;

/// Log operation: clear every log mask.
pub const LOG_OP_DISABLE: u32 = 0;
/// Log operation: read the number of log items per equipment id.
pub const LOG_OP_RETRIEVE_ID_RANGES: u32 = 1;
/// Log operation: set the mask of one equipment id.
pub const LOG_OP_SET_MASK: u32 = 3;
/// Log operation: get the mask of one equipment id.
pub const LOG_OP_GET_MASK: u32 = 4;

/// Message sub-command: read the SSID ranges.
pub const MSG_SUB_RETRIEVE_SSID_RANGES: u8 = 1;
/// Message sub-command: get the build-time masks of an SSID range.
pub const MSG_SUB_GET_BUILD_MASK: u8 = 2;
/// Message sub-command: get the runtime masks of an SSID range.
pub const MSG_SUB_GET_RUNTIME_MASK: u8 = 3;
/// Message sub-command: set the runtime masks of an SSID range.
pub const MSG_SUB_SET_RUNTIME_MASK: u8 = 4;
/// Message sub-command: set one runtime mask for every SSID.
pub const MSG_SUB_SET_ALL_RUNTIME_MASKS: u8 = 5;

/// The number of log equipment ids. Ids are `0..16`.
pub const MAX_LOG_EQUIP_IDS: u32 = 16;
/// The most log items of one equipment id. Log item ids have 12 bits.
pub const MAX_LOG_ITEMS: u32 = 4096;
/// The most SSID ranges a reply may list.
pub const MAX_SSID_RANGES: u32 = 512;

/// The opcode and padding that start every log request and reply.
const LOG_PREFIX: [u8; 4] = [LOG_CONFIG, 0, 0, 0];
/// The bytes of a log request header: prefix and operation.
const LOG_HEADER_LEN: usize = 8;
/// The bytes before the masks in a message range request or reply.
const MSG_RANGE_HEADER_LEN: usize = 8;
/// The bytes before the mask in an event mask request or reply.
const EVENT_HEADER_LEN: usize = 6;
/// The bytes of one message mask.
const MSG_MASK_LEN: usize = 4;
/// The bytes of the Mtrace client table header: command, subsystem, command code, three
/// fixed words and the entry count.
const MTRACE_HEADER_LEN: usize = 20;
/// The bytes of one Mtrace client table entry.
const MTRACE_ENTRY_LEN: usize = 4;
/// The three fixed words after the Mtrace client table command code. The stock `Diag.cfg` of
/// the reference phone has them, and the modem took tables with them (lab, 2026-11-26).
const MTRACE_TABLE_WORDS: [u32; 3] = [0x1F, 1, 1];
/// The most entries in one Mtrace client table. The stock table of the reference phone has 28.
pub const MAX_MTRACE_CLIENTS: usize = 256;
/// Subsystem dispatch opcode.
pub const SUBSYS_CMD: u8 = crate::allow::SUBSYS_CMD;
/// The Mtrace subsystem id.
pub const SUBSYS_MTRACE: u8 = crate::allow::SUBSYS_MTRACE;
/// The Mtrace client table command code.
pub const MTRACE_CLIENT_TABLE: u16 = crate::allow::MTRACE_CLIENT_TABLE;

/// The number of mask bytes that hold `bits` bits.
pub fn bytes_for_bits(bits: u32) -> usize {
    usize::try_from(bits.div_ceil(8)).unwrap_or(usize::MAX)
}

/// The number of SSIDs in `first..=last`, or `None` when `first > last`.
pub fn ssid_count(first: u16, last: u16) -> Option<usize> {
    usize::from(last)
        .checked_sub(usize::from(first))
        .map(|span| span.saturating_add(1))
}

fn malformed(what: &'static str, detail: &'static str) -> BridgeError {
    BridgeError::Malformed { what, detail }
}

/// A bounds-checked little-endian reader over untrusted bytes.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Reader<'a> {
    rest: &'a [u8],
    what: &'static str,
}

impl<'a> Reader<'a> {
    pub(crate) fn new(bytes: &'a [u8], what: &'static str) -> Self {
        Self { rest: bytes, what }
    }

    fn truncated(&self, needed: usize) -> BridgeError {
        BridgeError::Truncated {
            what: self.what,
            needed,
            available: self.rest.len(),
        }
    }

    pub(crate) fn array<const N: usize>(&mut self) -> Result<[u8; N], BridgeError> {
        let rest = self.rest;
        let Some((head, tail)) = rest.split_first_chunk::<N>() else {
            return Err(self.truncated(N));
        };
        self.rest = tail;
        Ok(*head)
    }

    pub(crate) fn u8(&mut self) -> Result<u8, BridgeError> {
        self.array::<1>().map(|[b]| b)
    }

    pub(crate) fn u16(&mut self) -> Result<u16, BridgeError> {
        self.array::<2>().map(u16::from_le_bytes)
    }

    pub(crate) fn u32(&mut self) -> Result<u32, BridgeError> {
        self.array::<4>().map(u32::from_le_bytes)
    }

    pub(crate) fn take(&mut self, n: usize) -> Result<&'a [u8], BridgeError> {
        let rest = self.rest;
        let Some((head, tail)) = rest.split_at_checked(n) else {
            return Err(self.truncated(n));
        };
        self.rest = tail;
        Ok(head)
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.rest.is_empty()
    }
}

/// The log mask of one equipment id.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct LogMask {
    equip_id: u32,
    num_items: u32,
    mask: Vec<u8>,
}

impl LogMask {
    /// Makes a log mask.
    ///
    /// # Errors
    /// [`BridgeError::Malformed`] when `equip_id` is 16 or more, or when `mask` does not hold
    /// exactly `num_items` bits. [`BridgeError::TooLong`] when `num_items` is more than
    /// [`MAX_LOG_ITEMS`].
    pub fn new(equip_id: u32, num_items: u32, mask: Vec<u8>) -> Result<Self, BridgeError> {
        if equip_id >= MAX_LOG_EQUIP_IDS {
            return Err(malformed("log mask", "equipment id is 16 or more"));
        }
        if num_items > MAX_LOG_ITEMS {
            return Err(BridgeError::TooLong {
                what: "log mask items",
                len: usize::try_from(num_items).unwrap_or(usize::MAX),
                limit: bytes_for_bits(MAX_LOG_ITEMS).saturating_mul(8),
            });
        }
        if mask.len() != bytes_for_bits(num_items) {
            return Err(malformed(
                "log mask",
                "mask length does not match the item count",
            ));
        }
        Ok(Self {
            equip_id,
            num_items,
            mask,
        })
    }

    /// The equipment id.
    pub fn equip_id(&self) -> u32 {
        self.equip_id
    }

    /// The number of log items.
    pub fn num_items(&self) -> u32 {
        self.num_items
    }

    /// The mask bytes, item 0 in bit 0 of byte 0.
    pub fn mask(&self) -> &[u8] {
        &self.mask
    }
}

/// The runtime F3 message masks of one SSID range, one `u32` per SSID.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct MsgRangeMask {
    first: u16,
    last: u16,
    masks: Vec<u32>,
}

impl MsgRangeMask {
    /// Makes a message range mask.
    ///
    /// # Errors
    /// [`BridgeError::Malformed`] when `first > last` or when `masks` does not have one entry
    /// per SSID. [`BridgeError::TooLong`] when the set request would not fit in one frame.
    pub fn new(first: u16, last: u16, masks: Vec<u32>) -> Result<Self, BridgeError> {
        let Some(count) = ssid_count(first, last) else {
            return Err(malformed(
                "message mask range",
                "first SSID is after the last SSID",
            ));
        };
        if masks.len() != count {
            return Err(malformed(
                "message mask range",
                "mask count does not match the SSID range",
            ));
        }
        let len = count
            .saturating_mul(MSG_MASK_LEN)
            .saturating_add(MSG_RANGE_HEADER_LEN);
        if len > MAX_FRAME_LEN {
            return Err(BridgeError::TooLong {
                what: "message mask set request",
                len,
                limit: MAX_FRAME_LEN,
            });
        }
        Ok(Self { first, last, masks })
    }

    /// The first SSID.
    pub fn first(&self) -> u16 {
        self.first
    }

    /// The last SSID, included.
    pub fn last(&self) -> u16 {
        self.last
    }

    /// The masks, one per SSID from `first` to `last`.
    pub fn masks(&self) -> &[u32] {
        &self.masks
    }
}

/// The event mask.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct EventMask {
    num_bits: u16,
    mask: Vec<u8>,
}

impl EventMask {
    /// Makes an event mask.
    ///
    /// # Errors
    /// [`BridgeError::Malformed`] when `mask` does not hold exactly `num_bits` bits.
    pub fn new(num_bits: u16, mask: Vec<u8>) -> Result<Self, BridgeError> {
        if mask.len() != bytes_for_bits(u32::from(num_bits)) {
            return Err(malformed(
                "event mask",
                "mask length does not match the bit count",
            ));
        }
        Ok(Self { num_bits, mask })
    }

    /// The number of event ids.
    pub fn num_bits(&self) -> u16 {
        self.num_bits
    }

    /// The mask bytes, event 0 in bit 0 of byte 0.
    pub fn mask(&self) -> &[u8] {
        &self.mask
    }
}

/// One entry of the Mtrace client table: a client and its level mask.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct MtraceClient {
    /// The Mtrace client id. It is the `u16` at bytes 2 and 3 of a `0x9D` frame, shifted right
    /// by 6 bits.
    pub client: u16,
    /// The level mask. `0` switches the client off.
    pub level_mask: u16,
}

/// The Mtrace client table (`4B 44 01 90`): which Mtrace clients send F3 text, and at which
/// levels. The log stream carries no Mtrace text without it.
///
/// The three words after the command code are the same in every table of the reference
/// phone (stock `Diag.cfg` and the captured runs). The modem refused a table that was shorter than
/// its stock table (reply status 1), so a profile keeps the stock entries in stock order and
/// only changes their level masks.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct MtraceTable {
    entries: Vec<MtraceClient>,
}

impl MtraceTable {
    /// A table of `entries`, in the order given.
    ///
    /// # Errors
    /// [`BridgeError::Malformed`] when the table is empty, and [`BridgeError::TooLong`] when it
    /// has more than [`MAX_MTRACE_CLIENTS`] entries.
    pub fn new(entries: Vec<MtraceClient>) -> Result<Self, BridgeError> {
        if entries.is_empty() {
            return Err(malformed("Mtrace client table", "the table has no entry"));
        }
        if entries.len() > MAX_MTRACE_CLIENTS {
            return Err(BridgeError::TooLong {
                what: "Mtrace client table entries",
                len: entries.len(),
                limit: MAX_MTRACE_CLIENTS,
            });
        }
        Ok(Self { entries })
    }

    /// The entries, in table order.
    pub fn entries(&self) -> &[MtraceClient] {
        &self.entries
    }
}

/// One DIAG command that changes a mask.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum MaskCommand {
    /// Clears every log mask (`73`, operation 0).
    LogDisableAll,
    /// Sets the log mask of one equipment id (`73`, operation 3).
    LogSet(LogMask),
    /// Sets the runtime message masks of one SSID range (`7D 04`).
    MsgSetRange(MsgRangeMask),
    /// Sets one runtime message mask for every SSID (`7D 05`).
    MsgSetAll {
        /// The mask for every SSID.
        mask: u32,
    },
    /// Switches event reports on or off (`60`). The modem sets or clears the whole event
    /// mask.
    EventReportControl {
        /// True to switch event reports on.
        enable: bool,
    },
    /// Sets the event mask (`82`).
    EventSet(EventMask),
    /// Sets the Mtrace client table (`4B 44 01 90`). The modem cannot be asked for the old
    /// table, so this command has no read-back and no undo. The log tool that sends it
    /// clears the table when it stops.
    MtraceClients(MtraceTable),
}

/// What one raw DIAG frame from a mask file is.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Classified {
    /// A command that changes a mask.
    Command(MaskCommand),
    /// A read-only query (version, build id, time stamp, mask reads). A mask loader does not
    /// need to send it.
    ReadOnly,
    /// A frame that is not a mask command (for example a subsystem command).
    NotMask,
}

impl MaskCommand {
    /// Encodes the command as one raw DIAG request (no HDLC framing).
    pub fn encode(&self) -> Vec<u8> {
        match self {
            Self::LogDisableAll => log_request(LOG_OP_DISABLE, &[]),
            Self::LogSet(m) => {
                let mut tail = Vec::with_capacity(m.mask.len().saturating_add(8));
                tail.extend_from_slice(&m.equip_id.to_le_bytes());
                tail.extend_from_slice(&m.num_items.to_le_bytes());
                tail.extend_from_slice(&m.mask);
                log_request(LOG_OP_SET_MASK, &tail)
            }
            Self::MsgSetRange(m) => {
                let mut out = Vec::with_capacity(
                    m.masks
                        .len()
                        .saturating_mul(MSG_MASK_LEN)
                        .saturating_add(MSG_RANGE_HEADER_LEN),
                );
                out.extend_from_slice(&[EXT_MSG_CONFIG, MSG_SUB_SET_RUNTIME_MASK]);
                out.extend_from_slice(&m.first.to_le_bytes());
                out.extend_from_slice(&m.last.to_le_bytes());
                out.extend_from_slice(&0_u16.to_le_bytes());
                for mask in &m.masks {
                    out.extend_from_slice(&mask.to_le_bytes());
                }
                out
            }
            Self::MsgSetAll { mask } => {
                let mut out = vec![EXT_MSG_CONFIG, MSG_SUB_SET_ALL_RUNTIME_MASKS, 0, 0];
                out.extend_from_slice(&mask.to_le_bytes());
                out
            }
            Self::EventReportControl { enable } => {
                vec![EVENT_REPORT_CONTROL, u8::from(*enable)]
            }
            Self::EventSet(m) => {
                let mut out = Vec::with_capacity(m.mask.len().saturating_add(EVENT_HEADER_LEN));
                out.extend_from_slice(&[EVENT_MASK_SET, 0, 0, 0]);
                out.extend_from_slice(&m.num_bits.to_le_bytes());
                out.extend_from_slice(&m.mask);
                out
            }
            Self::MtraceClients(table) => {
                let mut out = Vec::with_capacity(
                    table
                        .entries
                        .len()
                        .saturating_mul(MTRACE_ENTRY_LEN)
                        .saturating_add(MTRACE_HEADER_LEN),
                );
                out.extend_from_slice(&[SUBSYS_CMD, SUBSYS_MTRACE]);
                out.extend_from_slice(&MTRACE_CLIENT_TABLE.to_le_bytes());
                for word in MTRACE_TABLE_WORDS {
                    out.extend_from_slice(&word.to_le_bytes());
                }
                let count = u32::try_from(table.entries.len()).unwrap_or(u32::MAX);
                out.extend_from_slice(&count.to_le_bytes());
                for entry in &table.entries {
                    out.extend_from_slice(&entry.client.to_le_bytes());
                    out.extend_from_slice(&entry.level_mask.to_le_bytes());
                }
                out
            }
        }
    }

    /// A short name for logs.
    pub fn kind(&self) -> &'static str {
        match self {
            Self::LogDisableAll => "log disable all",
            Self::LogSet(_) => "log mask set",
            Self::MsgSetRange(_) => "message mask set",
            Self::MsgSetAll { .. } => "message mask set all",
            Self::EventReportControl { .. } => "event report control",
            Self::EventSet(_) => "event mask set",
            Self::MtraceClients(_) => "Mtrace client table set",
        }
    }
}

fn log_request(op: u32, tail: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(tail.len().saturating_add(LOG_HEADER_LEN));
    out.extend_from_slice(&LOG_PREFIX);
    out.extend_from_slice(&op.to_le_bytes());
    out.extend_from_slice(tail);
    out
}

/// Classifies one raw DIAG frame (no HDLC framing) from a mask file.
///
/// A mask command must have the exact layout in the module table. Read-only queries and
/// other commands are not parsed further.
///
/// # Errors
/// [`BridgeError::Malformed`] or [`BridgeError::Truncated`] when the frame is empty, or when
/// it has a mask-changing opcode and operation but a broken layout. Such a frame is never
/// skipped silently, because a broken mask set must not be applied in part.
pub fn classify(frame: &[u8]) -> Result<Classified, BridgeError> {
    let Some((&opcode, _)) = frame.split_first() else {
        return Err(malformed("mask file frame", "empty frame"));
    };
    match opcode {
        LOG_CONFIG => classify_log(frame),
        EXT_MSG_CONFIG => classify_msg(frame),
        EVENT_REPORT_CONTROL => match frame {
            [_, enable] => Ok(Classified::Command(MaskCommand::EventReportControl {
                enable: *enable != 0,
            })),
            _ => Err(malformed("event report control", "length is not two bytes")),
        },
        EVENT_MASK_SET => {
            parse_event_set(frame).map(|m| Classified::Command(MaskCommand::EventSet(m)))
        }
        SUBSYS_CMD => classify_subsystem(frame),
        // Version, build id, DIAG version, time stamp and the event mask read.
        0x00 | 0x1C | 0x1D | 0x7C | EVENT_MASK_GET => Ok(Classified::ReadOnly),
        _ => Ok(Classified::NotMask),
    }
}

/// A subsystem dispatch frame is a mask command only when it is the Mtrace client table. Any
/// other subsystem command is not a mask command.
fn classify_subsystem(frame: &[u8]) -> Result<Classified, BridgeError> {
    let mut r = Reader::new(frame, "Mtrace client table command");
    r.u8()?;
    let (Ok(subsystem), Ok(command)) = (r.u8(), r.u16()) else {
        return Ok(Classified::NotMask);
    };
    if subsystem != SUBSYS_MTRACE || command != MTRACE_CLIENT_TABLE {
        return Ok(Classified::NotMask);
    }
    for expected in MTRACE_TABLE_WORDS {
        if r.u32()? != expected {
            return Err(BridgeError::Unsupported {
                what: "Mtrace client table with unknown header words",
            });
        }
    }
    let count = r.u32()?;
    let count = usize::try_from(count).unwrap_or(usize::MAX);
    if count > MAX_MTRACE_CLIENTS {
        return Err(BridgeError::TooLong {
            what: "Mtrace client table entries",
            len: count,
            limit: MAX_MTRACE_CLIENTS,
        });
    }
    // Check the length before the allocation.
    let bytes = r.take(count.saturating_mul(MTRACE_ENTRY_LEN))?;
    if !r.is_empty() {
        return Err(malformed(
            "Mtrace client table",
            "length does not match the entry count",
        ));
    }
    let (chunks, _) = bytes.as_chunks::<MTRACE_ENTRY_LEN>();
    let entries = chunks
        .iter()
        .map(|&[c0, c1, m0, m1]| MtraceClient {
            client: u16::from_le_bytes([c0, c1]),
            level_mask: u16::from_le_bytes([m0, m1]),
        })
        .collect();
    MtraceTable::new(entries).map(|t| Classified::Command(MaskCommand::MtraceClients(t)))
}

fn classify_log(frame: &[u8]) -> Result<Classified, BridgeError> {
    let mut r = Reader::new(frame, "log mask command");
    r.array::<4>()?;
    let op = r.u32()?;
    match op {
        LOG_OP_DISABLE => {
            if r.is_empty() {
                Ok(Classified::Command(MaskCommand::LogDisableAll))
            } else {
                Err(malformed(
                    "log disable command",
                    "extra bytes after the operation",
                ))
            }
        }
        LOG_OP_SET_MASK => {
            let equip_id = r.u32()?;
            let num_items = r.u32()?;
            if num_items > MAX_LOG_ITEMS {
                return Err(BridgeError::TooLong {
                    what: "log mask items",
                    len: usize::try_from(num_items).unwrap_or(usize::MAX),
                    limit: usize::try_from(MAX_LOG_ITEMS).unwrap_or(usize::MAX),
                });
            }
            let mask = r.take(bytes_for_bits(num_items))?;
            if !r.is_empty() {
                return Err(malformed(
                    "log mask set command",
                    "extra bytes after the mask",
                ));
            }
            LogMask::new(equip_id, num_items, mask.to_vec())
                .map(|m| Classified::Command(MaskCommand::LogSet(m)))
        }
        LOG_OP_RETRIEVE_ID_RANGES | LOG_OP_GET_MASK => Ok(Classified::ReadOnly),
        _ => Ok(Classified::NotMask),
    }
}

fn classify_msg(frame: &[u8]) -> Result<Classified, BridgeError> {
    let mut r = Reader::new(frame, "message mask command");
    r.u8()?;
    let sub = r.u8()?;
    match sub {
        MSG_SUB_SET_RUNTIME_MASK => {
            let first = r.u16()?;
            let last = r.u16()?;
            r.u16()?;
            let masks = read_msg_masks(&mut r, first, last)?;
            if !r.is_empty() {
                return Err(malformed(
                    "message mask set command",
                    "length does not match the SSID range",
                ));
            }
            MsgRangeMask::new(first, last, masks)
                .map(|m| Classified::Command(MaskCommand::MsgSetRange(m)))
        }
        MSG_SUB_SET_ALL_RUNTIME_MASKS => {
            r.array::<2>()?;
            let mask = r.u32()?;
            if r.is_empty() {
                Ok(Classified::Command(MaskCommand::MsgSetAll { mask }))
            } else {
                Err(malformed(
                    "message mask set-all command",
                    "extra bytes after the mask",
                ))
            }
        }
        MSG_SUB_RETRIEVE_SSID_RANGES | MSG_SUB_GET_BUILD_MASK | MSG_SUB_GET_RUNTIME_MASK => {
            Ok(Classified::ReadOnly)
        }
        _ => Ok(Classified::NotMask),
    }
}

/// Reads one `u32` mask per SSID in `first..=last`.
fn read_msg_masks(r: &mut Reader<'_>, first: u16, last: u16) -> Result<Vec<u32>, BridgeError> {
    let Some(count) = ssid_count(first, last) else {
        return Err(malformed(
            "message mask range",
            "first SSID is after the last SSID",
        ));
    };
    // Check the length before the allocation.
    let bytes = r.take(count.saturating_mul(MSG_MASK_LEN))?;
    let (chunks, rest) = bytes.as_chunks::<MSG_MASK_LEN>();
    if !rest.is_empty() {
        return Err(malformed("message mask range", "partial mask"));
    }
    Ok(chunks.iter().map(|c| u32::from_le_bytes(*c)).collect())
}

fn parse_event_set(frame: &[u8]) -> Result<EventMask, BridgeError> {
    let mut r = Reader::new(frame, "event mask set command");
    r.array::<4>()?;
    let num_bits = r.u16()?;
    let mask = r.take(bytes_for_bits(u32::from(num_bits)))?;
    if !r.is_empty() {
        return Err(malformed(
            "event mask set command",
            "extra bytes after the mask",
        ));
    }
    EventMask::new(num_bits, mask.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reader_refuses_short_input() {
        let mut r = Reader::new(&[1, 2, 3], "test");
        assert_eq!(r.u16().ok(), Some(0x0201));
        assert!(r.u16().is_err());
        assert_eq!(r.u8().ok(), Some(3));
        assert!(r.is_empty());
    }
}
