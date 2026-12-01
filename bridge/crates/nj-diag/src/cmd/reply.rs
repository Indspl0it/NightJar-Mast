//! Finds the DIAG response inside a reply from the command port.
//!
//! The modem sends replies in one of these forms:
//!
//! * the bare DIAG response, which starts with the echoed request header;
//! * an outer header `07 00 <u16 len>`, then the body;
//! * a non-HDLC packet `7E 01 <u16 len> <body> 7E`;
//! * the outer header, then the non-HDLC packet.
//!
//! The lengths are little-endian and count the body bytes after the four-byte header. Bytes
//! after the body (for example the closing `7E`) are ignored. The response is found by the
//! echo of the request header, not by fixed offsets, so a new wrapper does not break the
//! match for requests that echo two or more bytes.

use nj_core::BridgeError;

/// The tag of the outer reply header.
pub const OUTER_TAG: [u8; 2] = [0x07, 0x00];

/// The tag of a non-HDLC packet (start byte and version 1).
pub const NON_HDLC_TAG: [u8; 2] = [0x7E, 0x01];

/// DIAG error responses: the code, then the echo of the refused request.
pub const ERROR_CODES: [u8; 4] = [
    0x13, // bad command
    0x14, // bad parameters
    0x15, // bad length
    0x18, // bad mode
];

/// The echo must start in the first this many bytes of the body. A log payload deeper in the
/// body that happens to hold the same bytes is not taken as the response.
pub const ECHO_SEARCH_WINDOW: usize = 16;

/// What a reply contains for one request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Located<'a> {
    /// The response, starting at the echoed request header.
    Response {
        /// The response bytes.
        bytes: &'a [u8],
        /// Where the response starts in the raw reply.
        offset: usize,
    },
    /// The modem refused the request with a DIAG error code.
    Rejected {
        /// The DIAG error code.
        code: u8,
    },
    /// The reply belongs to another request, or is unsolicited.
    Unrelated,
}

/// Removes the known reply wrappers and returns the body.
///
/// Returns the input unchanged when it has no known wrapper.
///
/// # Errors
/// [`BridgeError::Truncated`] when a wrapper promises more bytes than the reply holds.
pub fn unwrap_reply(reply: &[u8]) -> Result<&[u8], BridgeError> {
    unwrap_with_offset(reply).map(|(_, body)| body)
}

/// Like [`unwrap_reply`], and also returns where the body starts in the reply.
fn unwrap_with_offset(reply: &[u8]) -> Result<(usize, &[u8]), BridgeError> {
    let (outer, body) = peel(reply, OUTER_TAG, "diag reply outer header")?;
    let (inner, body) = peel(body, NON_HDLC_TAG, "diag non-hdlc packet")?;
    Ok((outer.saturating_add(inner), body))
}

/// Length of a wrapper header: two tag bytes and a u16 length.
const HEADER_LEN: usize = 4;

fn peel<'a>(
    bytes: &'a [u8],
    tag: [u8; 2],
    what: &'static str,
) -> Result<(usize, &'a [u8]), BridgeError> {
    let [t0, t1] = tag;
    match bytes {
        [b0, b1, l0, l1, rest @ ..] if *b0 == t0 && *b1 == t1 => {
            let len = usize::from(u16::from_le_bytes([*l0, *l1]));
            let body = rest.get(..len).ok_or(BridgeError::Truncated {
                what,
                needed: len,
                available: rest.len(),
            })?;
            Ok((HEADER_LEN, body))
        }
        _ => Ok((0, bytes)),
    }
}

/// Finds the response to the request whose header is `echo`.
///
/// The body (after [`unwrap_reply`]) matches when it starts with `echo`. It is a rejection
/// when it starts with a DIAG error code followed by the full echo, or by a shorter part of
/// the echo of at least two bytes (one byte for a one-byte echo). Otherwise, for an echo of
/// two or more bytes, the first place in the first [`ECHO_SEARCH_WINDOW`] bytes of the body
/// where the echo starts is used. A one-byte echo must be at the start, because a single
/// byte occurs by chance in almost any reply.
///
/// # Errors
/// [`BridgeError::Malformed`] when `echo` is empty. [`BridgeError::Truncated`] from
/// [`unwrap_reply`].
pub fn locate<'a>(reply: &'a [u8], echo: &[u8]) -> Result<Located<'a>, BridgeError> {
    if echo.is_empty() {
        return Err(BridgeError::Malformed {
            what: "diag request echo",
            detail: "empty echo",
        });
    }
    let (base, body) = unwrap_with_offset(reply)?;

    if body.starts_with(echo) {
        return Ok(Located::Response {
            bytes: body,
            offset: base,
        });
    }
    if let [code, rest @ ..] = body
        && ERROR_CODES.contains(code)
        && rejection_echoes(rest, echo)
    {
        return Ok(Located::Rejected { code: *code });
    }
    if echo.len() < 2 {
        return Ok(Located::Unrelated);
    }
    // Positions 0 to ECHO_SEARCH_WINDOW - 1 may start the echo.
    let limit = ECHO_SEARCH_WINDOW
        .saturating_sub(1)
        .saturating_add(echo.len())
        .min(body.len());
    let window = body.get(..limit).unwrap_or(&[]);
    let Some(pos) = window.windows(echo.len()).position(|w| w == echo) else {
        return Ok(Located::Unrelated);
    };
    match body.get(pos..) {
        Some(bytes) => Ok(Located::Response {
            bytes,
            offset: base.saturating_add(pos),
        }),
        None => Ok(Located::Unrelated),
    }
}

/// True when the bytes after a DIAG error code echo the request: the full echo, or a part of
/// it of at least `min(echo length, 2)` bytes, which always includes the opcode.
fn rejection_echoes(rest: &[u8], echo: &[u8]) -> bool {
    if rest.starts_with(echo) {
        return true;
    }
    let needed = echo.len().min(2);
    rest.len() >= needed && echo.starts_with(rest)
}
