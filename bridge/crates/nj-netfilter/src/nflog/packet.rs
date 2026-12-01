//! Reads the IP and transport headers of a logged packet. Payload bytes are never read or kept.
//!
//! The kernel copies only the first bytes of each packet (the copy range of the reader). A
//! header that the copy cuts off is not an error: the fields it would give stay unknown.

use nj_core::{BridgeError, EgressAddr};

use super::netlink::{AF_INET, AF_INET6};

/// The IPv4 header length without options.
const IPV4_MIN_HEADER: usize = 20;
/// The IPv6 fixed header length.
const IPV6_HEADER: usize = 40;
/// The most IPv6 extension headers the reader walks before it gives up on the ports.
const MAX_IPV6_EXTENSIONS: usize = 8;

/// IP protocol numbers that the reader knows.
pub mod proto {
    /// IPv6 hop-by-hop options.
    pub const HOP_BY_HOP: u8 = 0;
    /// TCP.
    pub const TCP: u8 = 6;
    /// UDP.
    pub const UDP: u8 = 17;
    /// DCCP.
    pub const DCCP: u8 = 33;
    /// IPv6 routing header.
    pub const ROUTING: u8 = 43;
    /// IPv6 fragment header.
    pub const FRAGMENT: u8 = 44;
    /// IPsec ESP.
    pub const ESP: u8 = 50;
    /// IPsec authentication header.
    pub const AH: u8 = 51;
    /// IPv6 no next header.
    pub const NO_NEXT: u8 = 59;
    /// IPv6 destination options.
    pub const DEST_OPTS: u8 = 60;
    /// SCTP.
    pub const SCTP: u8 = 132;
    /// UDP-Lite.
    pub const UDP_LITE: u8 = 136;
}

/// What the headers of one packet say.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PacketSummary {
    /// The transport protocol number. For IPv6, the header after the extension headers.
    pub proto: u8,
    /// The destination address.
    pub dst: EgressAddr,
    /// The destination port, when the protocol has ports and the header is in the copy.
    pub dport: Option<u16>,
    /// The packet length in bytes, from the IP header.
    pub length: u32,
}

fn byte(bytes: &[u8], at: usize) -> Option<u8> {
    bytes.get(at).copied()
}

fn u16_be(bytes: &[u8], at: usize) -> Option<u16> {
    let end = at.checked_add(2)?;
    let raw: [u8; 2] = bytes.get(at..end)?.try_into().ok()?;
    Some(u16::from_be_bytes(raw))
}

fn has_ports(proto: u8) -> bool {
    matches!(
        proto,
        proto::TCP | proto::UDP | proto::DCCP | proto::SCTP | proto::UDP_LITE
    )
}

/// The destination port of a transport header at `offset`, for protocols with ports. Every
/// such protocol has the source port then the destination port as its first 4 bytes.
fn dport_at(packet: &[u8], offset: usize, proto: u8) -> Option<u16> {
    if !has_ports(proto) {
        return None;
    }
    u16_be(packet, offset.checked_add(2)?)
}

/// Reads the headers of `packet`, an IP packet of address family `family`.
///
/// # Errors
/// [`BridgeError::Unsupported`] for a family other than IPv4 and IPv6, and
/// [`BridgeError::Truncated`] or [`BridgeError::Malformed`] when the fixed IP header is cut
/// off or breaks the format rules.
pub fn summarize(family: u8, packet: &[u8]) -> Result<PacketSummary, BridgeError> {
    match family {
        AF_INET => summarize_v4(packet),
        AF_INET6 => summarize_v6(packet),
        _ => Err(BridgeError::Unsupported {
            what: "netfilter log address family",
        }),
    }
}

fn summarize_v4(packet: &[u8]) -> Result<PacketSummary, BridgeError> {
    let Some(header) = packet.first_chunk::<IPV4_MIN_HEADER>() else {
        return Err(BridgeError::Truncated {
            what: "IPv4 header",
            needed: IPV4_MIN_HEADER,
            available: packet.len(),
        });
    };
    let (Some(version_ihl), Some(length), Some(fragment), Some(proto), Some(dst)) = (
        byte(header, 0),
        u16_be(header, 2),
        u16_be(header, 6),
        byte(header, 9),
        header.get(16..20).and_then(|b| <[u8; 4]>::try_from(b).ok()),
    ) else {
        return Err(BridgeError::Truncated {
            what: "IPv4 header",
            needed: IPV4_MIN_HEADER,
            available: packet.len(),
        });
    };
    if version_ihl & 0xF0 != 0x40 {
        return Err(BridgeError::Malformed {
            what: "IPv4 header",
            detail: "the version is not 4",
        });
    }
    // The header length is in 4-byte words; the low nibble is at most 15, so this fits.
    let header_len = usize::from(version_ihl & 0x0F).saturating_mul(4);
    if header_len < IPV4_MIN_HEADER || usize::from(length) < header_len {
        return Err(BridgeError::Malformed {
            what: "IPv4 header",
            detail: "the header or total length is not valid",
        });
    }
    // Only the first fragment carries the transport header.
    let dport = if fragment & 0x1FFF == 0 {
        dport_at(packet, header_len, proto)
    } else {
        None
    };
    Ok(PacketSummary {
        proto,
        dst: EgressAddr::V4(dst),
        dport,
        length: u32::from(length),
    })
}

fn summarize_v6(packet: &[u8]) -> Result<PacketSummary, BridgeError> {
    let Some(header) = packet.first_chunk::<IPV6_HEADER>() else {
        return Err(BridgeError::Truncated {
            what: "IPv6 header",
            needed: IPV6_HEADER,
            available: packet.len(),
        });
    };
    let (Some(first), Some(payload_len), Some(next)) =
        (byte(header, 0), u16_be(header, 4), byte(header, 6))
    else {
        return Err(BridgeError::Truncated {
            what: "IPv6 header",
            needed: IPV6_HEADER,
            available: packet.len(),
        });
    };
    if first & 0xF0 != 0x60 {
        return Err(BridgeError::Malformed {
            what: "IPv6 header",
            detail: "the version is not 6",
        });
    }
    let dst_bytes: [u8; 16] = header
        .get(24..IPV6_HEADER)
        .and_then(|b| b.try_into().ok())
        .ok_or(BridgeError::Truncated {
            what: "IPv6 header",
            needed: IPV6_HEADER,
            available: packet.len(),
        })?;
    // A payload length of 0 marks a jumbogram, which phones do not send; the length is then
    // the fixed header only.
    let length = u32::from(payload_len).saturating_add(40);
    let (proto, dport) = walk_v6(packet, next);
    Ok(PacketSummary {
        proto,
        dst: EgressAddr::V6(dst_bytes),
        dport,
        length,
    })
}

/// Walks the IPv6 extension headers from `next`. Returns the last header type and the
/// destination port. The walk stops at a header that the copy cuts off, at a fragment that is
/// not the first, and after [`MAX_IPV6_EXTENSIONS`] headers; the port is then unknown.
fn walk_v6(packet: &[u8], first_next: u8) -> (u8, Option<u16>) {
    let mut next = first_next;
    let mut offset = IPV6_HEADER;
    for _ in 0..MAX_IPV6_EXTENSIONS {
        let header_len = match next {
            proto::HOP_BY_HOP | proto::ROUTING | proto::DEST_OPTS => {
                let units = byte(packet, offset.saturating_add(1));
                units.map(|u| usize::from(u).saturating_add(1).saturating_mul(8))
            }
            proto::FRAGMENT => {
                let Some(field) = u16_be(packet, offset.saturating_add(2)) else {
                    return (next, None);
                };
                // The fragment offset is the top 13 bits.
                if field & 0xFFF8 != 0 {
                    // A later fragment: no transport header in it.
                    return match byte(packet, offset) {
                        Some(inner) => (inner, None),
                        None => (next, None),
                    };
                }
                Some(8)
            }
            proto::AH => {
                let units = byte(packet, offset.saturating_add(1));
                units.map(|u| usize::from(u).saturating_add(2).saturating_mul(4))
            }
            proto::ESP | proto::NO_NEXT => return (next, None),
            transport => return (transport, dport_at(packet, offset, transport)),
        };
        let (Some(header_len), Some(inner)) = (header_len, byte(packet, offset)) else {
            return (next, None);
        };
        next = inner;
        offset = offset.saturating_add(header_len);
    }
    (next, None)
}
