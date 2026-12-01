//! Netlink framing of the netfilter log subsystem: message headers, attributes, the packet
//! message and the configuration requests.
//!
//! Layouts (Linux `netlink.h`, `nfnetlink.h`, `nfnetlink_log.h`):
//!
//! * Message header, 16 bytes, host byte order: `u32 len | u16 type | u16 flags | u32 seq |
//!   u32 pid`. `len` counts the header. The next message starts at `len` rounded up to 4.
//! * Netfilter header, 4 bytes: `u8 family | u8 version | u16 res_id` (big endian). In a log
//!   message `res_id` is the log group.
//! * Attribute: `u16 len | u16 type | value`. `len` counts the 4-byte header. The next attribute
//!   starts at `len` rounded up to 4. The two top bits of `type` are flags.
//! * Attribute values of the log subsystem are big endian.
//!
//! Every length is checked against the bytes that remain before it is used.

use nj_core::BridgeError;

/// The netlink message header length.
pub const NLMSG_HDRLEN: usize = 16;
/// The netfilter header length.
pub const NFGENMSG_LEN: usize = 4;
/// The attribute header length.
pub const NLA_HDRLEN: usize = 4;

/// Netlink control message: nothing.
pub const NLMSG_NOOP: u16 = 1;
/// Netlink control message: an error or an acknowledgement.
pub const NLMSG_ERROR: u16 = 2;
/// Netlink control message: the end of a multipart answer.
pub const NLMSG_DONE: u16 = 3;
/// Netlink control message: data was lost.
pub const NLMSG_OVERRUN: u16 = 4;

/// The netfilter subsystem ID of the log subsystem.
pub const NFNL_SUBSYS_ULOG: u8 = 4;
/// Log message type: a logged packet.
pub const NFULNL_MSG_PACKET: u8 = 0;
/// Log message type: a configuration request.
pub const NFULNL_MSG_CONFIG: u8 = 1;
/// The full message type of a logged packet: the subsystem in the high byte, the log message
/// type in the low byte.
pub const MSG_TYPE_PACKET: u16 = u16::from_be_bytes([NFNL_SUBSYS_ULOG, NFULNL_MSG_PACKET]);
/// The full message type of a configuration request.
pub const MSG_TYPE_CONFIG: u16 = u16::from_be_bytes([NFNL_SUBSYS_ULOG, NFULNL_MSG_CONFIG]);

/// Request flag: the message is a request.
pub const NLM_F_REQUEST: u16 = 0x0001;
/// Request flag: send an acknowledgement.
pub const NLM_F_ACK: u16 = 0x0004;

/// The flag bits of an attribute type.
const NLA_TYPE_MASK: u16 = 0x3FFF;

/// Packet attribute: hardware protocol and hook.
pub const NFULA_PACKET_HDR: u16 = 1;
/// Packet attribute: the packet bytes, from the network header on.
pub const NFULA_PAYLOAD: u16 = 9;
/// Packet attribute: the log prefix of the rule, a text that ends with a zero byte.
pub const NFULA_PREFIX: u16 = 10;
/// Packet attribute: the user ID of the socket that sent the packet.
pub const NFULA_UID: u16 = 11;

/// Configuration attribute: a command.
pub const NFULA_CFG_CMD: u16 = 1;
/// Configuration attribute: the copy mode and the copy range.
pub const NFULA_CFG_MODE: u16 = 2;
/// Configuration command: bind the socket to the group in `res_id`.
pub const NFULNL_CFG_CMD_BIND: u8 = 1;
/// Configuration command: unbind the socket from the group in `res_id`.
pub const NFULNL_CFG_CMD_UNBIND: u8 = 2;
/// Copy mode: copy the packet, up to the copy range.
pub const NFULNL_COPY_PACKET: u8 = 2;

/// The address family of IPv4 packets.
pub const AF_INET: u8 = 2;
/// The address family of IPv6 packets.
pub const AF_INET6: u8 = 10;

/// The most messages that one datagram may hold. Later messages are not read.
pub const MAX_MESSAGES: usize = 1024;
/// The most attributes that one message may hold.
pub const MAX_ATTRS: usize = 64;

/// One netlink message.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NlMsg<'a> {
    /// The message type.
    pub msg_type: u16,
    /// The flags.
    pub flags: u16,
    /// The sequence number.
    pub seq: u32,
    /// The bytes after the 16-byte header, up to the message length.
    pub payload: &'a [u8],
}

/// Rounds `len` up to the next multiple of 4. `None` on overflow.
fn align4(len: usize) -> Option<usize> {
    len.checked_add(3).map(|n| n & !3)
}

fn u16_ne(bytes: &[u8], at: usize) -> Option<u16> {
    let end = at.checked_add(2)?;
    let raw: [u8; 2] = bytes.get(at..end)?.try_into().ok()?;
    Some(u16::from_ne_bytes(raw))
}

fn u32_ne(bytes: &[u8], at: usize) -> Option<u32> {
    let end = at.checked_add(4)?;
    let raw: [u8; 4] = bytes.get(at..end)?.try_into().ok()?;
    Some(u32::from_ne_bytes(raw))
}

/// Splits a datagram into netlink messages.
///
/// # Errors
/// [`BridgeError::Truncated`] or [`BridgeError::Malformed`] when a header or a length field
/// does not fit the bytes that remain. The messages before the bad one come first in
/// `messages`, so a caller keeps them.
pub fn split_messages<'a>(
    datagram: &'a [u8],
    messages: &mut Vec<NlMsg<'a>>,
) -> Result<(), BridgeError> {
    let mut rest = datagram;
    while !rest.is_empty() {
        if messages.len() >= MAX_MESSAGES {
            return Err(BridgeError::TooLong {
                what: "netlink datagram message count",
                len: MAX_MESSAGES.saturating_add(1),
                limit: MAX_MESSAGES,
            });
        }
        let (Some(len), Some(msg_type), Some(flags), Some(seq)) = (
            u32_ne(rest, 0),
            u16_ne(rest, 4),
            u16_ne(rest, 6),
            u32_ne(rest, 8),
        ) else {
            return Err(BridgeError::Truncated {
                what: "netlink message header",
                needed: NLMSG_HDRLEN,
                available: rest.len(),
            });
        };
        let len = usize::try_from(len).unwrap_or(usize::MAX);
        if len < NLMSG_HDRLEN {
            return Err(BridgeError::Malformed {
                what: "netlink message",
                detail: "the length is shorter than the header",
            });
        }
        let Some(payload) = rest.get(NLMSG_HDRLEN..len) else {
            return Err(BridgeError::Truncated {
                what: "netlink message",
                needed: len,
                available: rest.len(),
            });
        };
        messages.push(NlMsg {
            msg_type,
            flags,
            seq,
            payload,
        });
        // The padding after the last message may be missing.
        let next = align4(len).unwrap_or(usize::MAX);
        rest = rest.get(next..).unwrap_or_default();
    }
    Ok(())
}

/// The netfilter header of a message.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NfGenMsg {
    /// The address family.
    pub family: u8,
    /// The netfilter version, 0.
    pub version: u8,
    /// The resource ID: the log group.
    pub res_id: u16,
}

/// One attribute.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Attr<'a> {
    /// The type without its flag bits.
    pub attr_type: u16,
    /// The value.
    pub value: &'a [u8],
}

/// Splits a netfilter message payload into its header and its attributes.
///
/// # Errors
/// [`BridgeError::Truncated`], [`BridgeError::Malformed`] or [`BridgeError::TooLong`] when the
/// header or an attribute does not fit, or there are more than [`MAX_ATTRS`] attributes.
pub fn split_attrs<'a>(
    payload: &'a [u8],
    attrs: &mut Vec<Attr<'a>>,
) -> Result<NfGenMsg, BridgeError> {
    let Some(([family, version, hi, lo], mut rest)) = payload
        .split_first_chunk::<NFGENMSG_LEN>()
        .map(|(head, rest)| (*head, rest))
    else {
        return Err(BridgeError::Truncated {
            what: "netfilter header",
            needed: NFGENMSG_LEN,
            available: payload.len(),
        });
    };
    let header = NfGenMsg {
        family,
        version,
        res_id: u16::from_be_bytes([hi, lo]),
    };
    while !rest.is_empty() {
        if attrs.len() >= MAX_ATTRS {
            return Err(BridgeError::TooLong {
                what: "netfilter attribute count",
                len: MAX_ATTRS.saturating_add(1),
                limit: MAX_ATTRS,
            });
        }
        let (Some(len), Some(raw_type)) = (u16_ne(rest, 0), u16_ne(rest, 2)) else {
            return Err(BridgeError::Truncated {
                what: "netfilter attribute header",
                needed: NLA_HDRLEN,
                available: rest.len(),
            });
        };
        let len = usize::from(len);
        if len < NLA_HDRLEN {
            return Err(BridgeError::Malformed {
                what: "netfilter attribute",
                detail: "the length is shorter than the header",
            });
        }
        let Some(value) = rest.get(NLA_HDRLEN..len) else {
            return Err(BridgeError::Truncated {
                what: "netfilter attribute",
                needed: len,
                available: rest.len(),
            });
        };
        attrs.push(Attr {
            attr_type: raw_type & NLA_TYPE_MASK,
            value,
        });
        let next = align4(len).unwrap_or(usize::MAX);
        rest = rest.get(next..).unwrap_or_default();
    }
    Ok(header)
}

/// The fields of one logged packet message that the reader uses.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LoggedPacket<'a> {
    /// The address family of the packet.
    pub family: u8,
    /// The log group.
    pub group: u16,
    /// The user ID of the sending socket, when the kernel knew it.
    pub uid: Option<u32>,
    /// The copied packet bytes, from the network header on. Only the headers are read.
    pub packet: Option<&'a [u8]>,
}

/// Reads a logged packet message. Unknown attributes are skipped.
///
/// # Errors
/// The errors of [`split_attrs`], and [`BridgeError::Malformed`] when an attribute that the
/// reader uses comes twice or has the wrong size.
pub fn parse_packet(payload: &[u8]) -> Result<LoggedPacket<'_>, BridgeError> {
    let mut attrs = Vec::new();
    let header = split_attrs(payload, &mut attrs)?;
    let mut uid = None;
    let mut packet = None;
    for attr in &attrs {
        match attr.attr_type {
            NFULA_UID => {
                let raw: [u8; 4] = attr.value.try_into().map_err(|_| BridgeError::Malformed {
                    what: "netfilter log user ID",
                    detail: "the value is not 4 bytes",
                })?;
                if uid.replace(u32::from_be_bytes(raw)).is_some() {
                    return Err(duplicate("netfilter log user ID"));
                }
            }
            NFULA_PAYLOAD if packet.is_some() => {
                return Err(duplicate("netfilter log packet"));
            }
            NFULA_PAYLOAD => packet = Some(attr.value),
            _ => {}
        }
    }
    Ok(LoggedPacket {
        family: header.family,
        group: header.res_id,
        uid,
        packet,
    })
}

const fn duplicate(what: &'static str) -> BridgeError {
    BridgeError::Malformed {
        what,
        detail: "the attribute comes twice",
    }
}

/// The error number of a netlink error message: 0 is an acknowledgement, a negative value is an
/// error. `None` when the message is too short.
pub fn error_code(payload: &[u8]) -> Option<i32> {
    let raw: [u8; 4] = payload.get(..4)?.try_into().ok()?;
    Some(i32::from_ne_bytes(raw))
}

/// Appends one attribute with its padding.
fn push_attr(out: &mut Vec<u8>, attr_type: u16, value: &[u8]) {
    // Configuration values are a few bytes, so the length always fits.
    let len = u16::try_from(NLA_HDRLEN.saturating_add(value.len())).unwrap_or(u16::MAX);
    out.extend_from_slice(&len.to_ne_bytes());
    out.extend_from_slice(&attr_type.to_ne_bytes());
    out.extend_from_slice(value);
    while out.len() & 3 != 0 {
        out.push(0);
    }
}

/// A configuration request for `group` with one attribute.
fn config_request(group: u16, seq: u32, attr_type: u16, value: &[u8]) -> Vec<u8> {
    let mut body = Vec::with_capacity(16);
    body.extend_from_slice(&[0, 0]);
    body.extend_from_slice(&group.to_be_bytes());
    push_attr(&mut body, attr_type, value);
    let len = u32::try_from(NLMSG_HDRLEN.saturating_add(body.len())).unwrap_or(u32::MAX);
    let mut out = Vec::with_capacity(NLMSG_HDRLEN.saturating_add(body.len()));
    out.extend_from_slice(&len.to_ne_bytes());
    out.extend_from_slice(&MSG_TYPE_CONFIG.to_ne_bytes());
    out.extend_from_slice(&(NLM_F_REQUEST | NLM_F_ACK).to_ne_bytes());
    out.extend_from_slice(&seq.to_ne_bytes());
    out.extend_from_slice(&0u32.to_ne_bytes());
    out.extend_from_slice(&body);
    out
}

/// The request that binds the socket to log `group`.
pub fn bind_request(group: u16, seq: u32) -> Vec<u8> {
    config_request(group, seq, NFULA_CFG_CMD, &[NFULNL_CFG_CMD_BIND])
}

/// The request that unbinds the socket from log `group`.
pub fn unbind_request(group: u16, seq: u32) -> Vec<u8> {
    config_request(group, seq, NFULA_CFG_CMD, &[NFULNL_CFG_CMD_UNBIND])
}

/// The request that makes the kernel copy at most `copy_range` bytes of each packet of `group`.
pub fn copy_mode_request(group: u16, copy_range: u32, seq: u32) -> Vec<u8> {
    let mut value = Vec::with_capacity(6);
    value.extend_from_slice(&copy_range.to_be_bytes());
    value.push(NFULNL_COPY_PACKET);
    value.push(0);
    config_request(group, seq, NFULA_CFG_MODE, &value)
}
