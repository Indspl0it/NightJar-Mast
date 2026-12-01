//! The frame between the audit transport and its decoder.
//!
//! Layout:
//!
//! ```text
//! version (1 byte, 1) | kind (1 byte) | pid (u32 LE) | uid (u32 LE) | name length (1 byte) | name
//! ```
//!
//! Kind: 0 unknown, 1 QRTR socket, 2 DIAG router, 3 QMI node. The name has at most
//! [`MAX_EXE_LEN`] bytes of UTF-8 without NUL bytes. The frame ends after the name.

use nj_core::{BridgeError, Decoder, Frame, ModemClientEvent, ModemClientKind, Record, RecordTime};

use crate::scan::{Finding, MAX_EXE_LEN, truncate};

/// The frame format version.
pub const WIRE_VERSION: u8 = 1;

/// The decoder name.
pub const DECODER_NAME: &str = "sockaudit";

const WHAT: &str = "socket audit frame";

/// The fixed part: version, kind, pid, uid, name length.
const FIXED_LEN: usize = 11;

fn kind_byte(kind: ModemClientKind) -> u8 {
    match kind {
        ModemClientKind::Qrtr => 1,
        ModemClientKind::DiagRouter => 2,
        ModemClientKind::QmiNode => 3,
        _ => 0,
    }
}

fn kind_from_byte(byte: u8) -> Option<ModemClientKind> {
    match byte {
        0 => Some(ModemClientKind::Unknown),
        1 => Some(ModemClientKind::Qrtr),
        2 => Some(ModemClientKind::DiagRouter),
        3 => Some(ModemClientKind::QmiNode),
        _ => None,
    }
}

/// Writes `finding` into `frame` with the receive time `received_ns`. A name longer than
/// [`MAX_EXE_LEN`] bytes is cut, and NUL bytes are left out.
pub fn encode(finding: &Finding, received_ns: i64, frame: &mut Frame) -> Result<(), BridgeError> {
    frame.clear();
    let clean: String = finding.exe.chars().filter(|c| *c != '\0').collect();
    let name = truncate(&clean, MAX_EXE_LEN);
    let len = u8::try_from(name.len()).map_err(|_| BridgeError::TooLong {
        what: WHAT,
        len: name.len(),
        limit: MAX_EXE_LEN,
    })?;
    frame.extend(&[WIRE_VERSION, kind_byte(finding.kind)])?;
    frame.extend(&finding.pid.to_le_bytes())?;
    frame.extend(&finding.uid.to_le_bytes())?;
    frame.extend(&[len])?;
    frame.extend(name.as_bytes())?;
    frame.set_received_ns(received_ns);
    Ok(())
}

fn malformed(detail: &'static str) -> BridgeError {
    BridgeError::Malformed { what: WHAT, detail }
}

/// Reads a frame back into a finding. Checks every rule of the layout.
pub fn decode(bytes: &[u8]) -> Result<Finding, BridgeError> {
    let truncated = BridgeError::Truncated {
        what: WHAT,
        needed: FIXED_LEN,
        available: bytes.len(),
    };
    let (fixed, name) = bytes.split_first_chunk::<FIXED_LEN>().ok_or(truncated)?;
    let [version, kind, p0, p1, p2, p3, u0, u1, u2, u3, len] = *fixed;
    if version != WIRE_VERSION {
        return Err(malformed("unknown version"));
    }
    let kind = kind_from_byte(kind).ok_or(malformed("unknown kind"))?;
    // The one-byte length keeps the name within MAX_EXE_LEN.
    if name.len() != usize::from(len) {
        return Err(malformed("name length does not match the frame"));
    }
    if name.contains(&0) {
        return Err(malformed("NUL byte in the name"));
    }
    let exe = std::str::from_utf8(name).map_err(|_| malformed("name is not UTF-8"))?;
    Ok(Finding {
        pid: u32::from_le_bytes([p0, p1, p2, p3]),
        uid: u32::from_le_bytes([u0, u1, u2, u3]),
        exe: exe.to_owned(),
        kind,
    })
}

/// Turns an audit frame into a [`Record::ModemClient`].
#[derive(Debug, Default, Clone, Copy)]
pub struct SockAuditDecoder;

impl SockAuditDecoder {
    /// Makes a decoder.
    pub fn new() -> Self {
        Self
    }
}

impl Decoder for SockAuditDecoder {
    fn name(&self) -> &'static str {
        DECODER_NAME
    }

    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        let finding = decode(frame.bytes())?;
        let mut event = ModemClientEvent::new(RecordTime::received(frame.received_ns()));
        event.pid = finding.pid;
        event.uid = finding.uid;
        event.exe = finding.exe;
        event.kind = finding.kind;
        out.push(Record::ModemClient(event));
        Ok(1)
    }
}
