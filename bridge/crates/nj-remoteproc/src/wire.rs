//! The frame that carries one state change from the watcher transport to the decoder.
//!
//! The frame stays inside the bridge. Layout, all single bytes except the name:
//!
//! | Offset | Size | Field |
//! |---|---|---|
//! | 0 | 4 | magic `NJRP` |
//! | 4 | 1 | version, 1 |
//! | 5 | 1 | from state (0 unknown, 1 running, 2 offline, 3 crashed) |
//! | 6 | 1 | to state |
//! | 7 | 1 | flags: bit 0 = `devcoredump` seen, all other bits 0 |
//! | 8 | 1 | name length, at most [`MAX_NAME_LEN`] |
//! | 9 | n | name, printable ASCII |
//!
//! The receive time travels in the frame itself ([`Frame::received_ns`]). The decoder checks
//! every field and never panics.

use nj_core::{BridgeError, Decoder, Frame, Record, RecordTime, RemoteprocEvent, RemoteprocState};

/// The first four bytes of every watcher frame.
pub const MAGIC: [u8; 4] = *b"NJRP";

/// The frame version.
pub const VERSION: u8 = 1;

/// The longest processor name in a frame, in bytes. A longer name is cut.
pub const MAX_NAME_LEN: usize = 32;

/// The header length.
const HEADER_LEN: usize = 9;

/// The `devcoredump` flag.
const FLAG_DEVCOREDUMP: u8 = 0x01;

fn state_code(state: RemoteprocState) -> u8 {
    match state {
        RemoteprocState::Running => 1,
        RemoteprocState::Offline => 2,
        RemoteprocState::Crashed => 3,
        _ => 0,
    }
}

fn code_state(code: u8) -> Result<RemoteprocState, BridgeError> {
    match code {
        0 => Ok(RemoteprocState::Unknown),
        1 => Ok(RemoteprocState::Running),
        2 => Ok(RemoteprocState::Offline),
        3 => Ok(RemoteprocState::Crashed),
        _ => Err(BridgeError::Malformed {
            what: "remoteproc frame",
            detail: "unknown state code",
        }),
    }
}

/// The part of `name` that goes into a frame: printable ASCII only, at most
/// [`MAX_NAME_LEN`] bytes. Other characters are left out.
fn frame_name(name: &str) -> Vec<u8> {
    name.bytes()
        .filter(u8::is_ascii_graphic)
        .take(MAX_NAME_LEN)
        .collect()
}

/// Writes `event` into `frame` and sets the frame receive time to the event time.
///
/// # Errors
/// [`BridgeError::TooLong`] from the frame (it cannot happen with the fixed size limits).
pub fn encode(event: &RemoteprocEvent, frame: &mut Frame) -> Result<(), BridgeError> {
    let name = frame_name(&event.name);
    let name_len = u8::try_from(name.len()).map_err(|_| BridgeError::TooLong {
        what: "remoteproc name",
        len: name.len(),
        limit: MAX_NAME_LEN,
    })?;
    let flags = if event.devcoredump_seen {
        FLAG_DEVCOREDUMP
    } else {
        0
    };
    frame.clear();
    frame.extend(&MAGIC)?;
    frame.extend(&[
        VERSION,
        state_code(event.from),
        state_code(event.to),
        flags,
        name_len,
    ])?;
    frame.extend(&name)?;
    frame.set_received_ns(event.time.received_ns);
    Ok(())
}

/// True when the bytes start with the watcher magic.
pub fn is_watcher_frame(bytes: &[u8]) -> bool {
    bytes.starts_with(&MAGIC)
}

/// Reads one watcher frame.
///
/// # Errors
/// [`BridgeError::Truncated`] for a short frame, [`BridgeError::Malformed`] for a bad magic,
/// version, state code, flag, length or name.
pub fn decode(bytes: &[u8], received_ns: i64) -> Result<RemoteprocEvent, BridgeError> {
    let Some((header, name)) = bytes.split_first_chunk::<HEADER_LEN>() else {
        return Err(BridgeError::Truncated {
            what: "remoteproc frame",
            needed: HEADER_LEN,
            available: bytes.len(),
        });
    };
    let [m0, m1, m2, m3, version, from, to, flags, name_len] = *header;
    if [m0, m1, m2, m3] != MAGIC {
        return Err(BridgeError::Malformed {
            what: "remoteproc frame",
            detail: "bad magic",
        });
    }
    if version != VERSION {
        return Err(BridgeError::Malformed {
            what: "remoteproc frame",
            detail: "unknown version",
        });
    }
    if flags & !FLAG_DEVCOREDUMP != 0 {
        return Err(BridgeError::Malformed {
            what: "remoteproc frame",
            detail: "unknown flag",
        });
    }
    let name_len = usize::from(name_len);
    if name_len > MAX_NAME_LEN {
        return Err(BridgeError::TooLong {
            what: "remoteproc name",
            len: name_len,
            limit: MAX_NAME_LEN,
        });
    }
    if name.len() < name_len {
        return Err(BridgeError::Truncated {
            what: "remoteproc name",
            needed: name_len,
            available: name.len(),
        });
    }
    if name.len() > name_len {
        return Err(BridgeError::Malformed {
            what: "remoteproc frame",
            detail: "bytes after the name",
        });
    }
    if !name.iter().all(u8::is_ascii_graphic) {
        return Err(BridgeError::Malformed {
            what: "remoteproc frame",
            detail: "name is not printable ASCII",
        });
    }
    let name = std::str::from_utf8(name).map_err(|_| BridgeError::Malformed {
        what: "remoteproc frame",
        detail: "name is not text",
    })?;

    let mut event = RemoteprocEvent::new(RecordTime::received(received_ns));
    event.name = name.to_owned();
    event.from = code_state(from)?;
    event.to = code_state(to)?;
    event.devcoredump_seen = flags & FLAG_DEVCOREDUMP != 0;
    Ok(event)
}

/// Turns watcher frames into [`Record::Remoteproc`] records.
///
/// A frame without the watcher magic is not for this decoder: it gives no record and no error.
#[derive(Debug, Default, Clone, Copy)]
pub struct RemoteprocDecoder;

impl RemoteprocDecoder {
    /// Makes a decoder.
    pub fn new() -> Self {
        Self
    }
}

impl Decoder for RemoteprocDecoder {
    fn name(&self) -> &'static str {
        "remoteproc"
    }

    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        if !is_watcher_frame(frame.bytes()) {
            return Ok(0);
        }
        let event = decode(frame.bytes(), frame.received_ns())?;
        out.push(Record::Remoteproc(event));
        Ok(1)
    }
}
