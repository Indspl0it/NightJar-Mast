//! Frame layout of plaintext DIAG log packets.
//!
//! A frame here is one HDLC payload without the CRC, as the DIAG codec gives it.
//!
//! Plain log packet (command `0x10`), checked on capture A:
//!
//! ```text
//! offset 0  u8   0x10
//! offset 1  u8   more flag, not used
//! offset 2  u16  length (same value as offset 4)
//! offset 4  u16  length of the log item from offset 4 to the end of the frame
//! offset 6  u16  log code
//! offset 8  u64  modem timestamp
//! offset 16      payload
//! ```
//!
//! Multi-SIM wrapper (command `0x98`), checked on capture A and on a second
//! capture from the reference phone:
//!
//! ```text
//! offset 0  u8   0x98
//! offset 1  u8   wrapper version (0x01)
//! offset 2  u16  0
//! offset 4  u32  subscription ID
//! offset 8       inner command: a plain log packet when the byte is 0x10
//! ```
//!
//! The wrapper also carries other inner commands (F3 messages, events). They
//! are not log packets and are reported as [`Parsed::WrappedOther`].
//!
//! The reference Python tools read the inner packet at offset 4 when byte 4 is
//! `0x10`. No frame on the reference phone has that form, but the decoder still
//! accepts it, with no subscription ID.

use nj_core::BridgeError;

use crate::bytes::{slice, u8_at, u16_at, u32_at, u64_at};

/// The DIAG command code of a plain log packet.
pub const CMD_LOG: u8 = 0x10;
/// The DIAG command code of the multi-SIM wrapper.
pub const CMD_MULTI_SIM: u8 = 0x98;
/// Size of the plain log packet header, up to the payload.
pub const LOG_HEADER_LEN: usize = 16;
/// Size of the multi-SIM wrapper header, up to the inner command.
pub const MULTI_SIM_HEADER_LEN: usize = 8;
/// Smallest value of the log item length: length, code and timestamp.
const MIN_ITEM_LEN: usize = 12;
/// Offset of the log item length field in a plain log packet.
const ITEM_LEN_OFFSET: usize = 4;
/// Offset of the inner packet in the tools' form of the wrapper.
const TOOL_FORM_INNER_OFFSET: usize = 4;

/// How the log packet arrived.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Wrapper {
    /// A plain `0x10` frame.
    Plain,
    /// A `0x98` wrapper with a subscription ID, inner packet at offset 8.
    MultiSim,
    /// A `0x98` wrapper in the form the reference tools read, inner packet at
    /// offset 4, no subscription ID.
    ToolForm,
}

/// One plaintext log packet, borrowed from its frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LogPacket<'a> {
    /// How the packet arrived.
    pub wrapper: Wrapper,
    /// The subscription ID from a multi-SIM wrapper.
    pub sub_id: Option<u32>,
    /// The log code.
    pub log_code: u16,
    /// The modem timestamp.
    pub timestamp: u64,
    /// The payload after the 16-byte log header.
    pub payload: &'a [u8],
}

/// What a frame holds.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Parsed<'a> {
    /// A plaintext log packet.
    Packet(LogPacket<'a>),
    /// A multi-SIM wrapper around a command that is not a log packet.
    WrappedOther {
        /// The subscription ID.
        sub_id: u32,
        /// The inner command code.
        inner_cmd: u8,
    },
    /// A frame of another DIAG command, or an empty frame. Not a log packet.
    NotLogPacket,
}

/// Reads the log packet in `frame`.
///
/// Returns an input error when a log packet frame is too short, its two length
/// fields differ, or its length does not match the frame. Every frame on the
/// reference phone has matching lengths, so a mismatch means a broken frame.
pub fn parse_frame(frame: &[u8]) -> Result<Parsed<'_>, BridgeError> {
    match frame.first() {
        Some(&CMD_LOG) => parse_log(frame, Wrapper::Plain, None).map(Parsed::Packet),
        Some(&CMD_MULTI_SIM) => parse_multi_sim(frame),
        _ => Ok(Parsed::NotLogPacket),
    }
}

fn parse_multi_sim(frame: &[u8]) -> Result<Parsed<'_>, BridgeError> {
    if frame.len() < MULTI_SIM_HEADER_LEN {
        return Err(truncated(
            "multi-SIM wrapper",
            MULTI_SIM_HEADER_LEN,
            frame.len(),
        ));
    }
    if is_tool_form(frame) {
        let inner = frame.get(TOOL_FORM_INNER_OFFSET..).unwrap_or_default();
        return parse_log(inner, Wrapper::ToolForm, None).map(Parsed::Packet);
    }
    let sub_id = u32_at(frame, 4).ok_or_else(|| truncated("multi-SIM wrapper", 8, frame.len()))?;
    let inner = frame.get(MULTI_SIM_HEADER_LEN..).unwrap_or_default();
    match inner.first() {
        None => Err(truncated("multi-SIM wrapper", 9, frame.len())),
        Some(&CMD_LOG) => parse_log(inner, Wrapper::MultiSim, Some(sub_id)).map(Parsed::Packet),
        Some(&inner_cmd) => Ok(Parsed::WrappedOther { sub_id, inner_cmd }),
    }
}

/// The tools' form has the inner `0x10` at byte 4 and a nonzero length at
/// bytes 6 and 7. The real form with subscription ID 16 has zeros there.
fn is_tool_form(frame: &[u8]) -> bool {
    u8_at(frame, 4) == Some(CMD_LOG) && u16_at(frame, 6).is_some_and(|len| len != 0)
}

fn parse_log(
    packet: &[u8],
    wrapper: Wrapper,
    sub_id: Option<u32>,
) -> Result<LogPacket<'_>, BridgeError> {
    if packet.len() < LOG_HEADER_LEN {
        return Err(truncated("log packet", LOG_HEADER_LEN, packet.len()));
    }
    let outer_len = u16_at(packet, 2).ok_or_else(|| truncated("log packet", 4, packet.len()))?;
    let item_len =
        u16_at(packet, ITEM_LEN_OFFSET).ok_or_else(|| truncated("log packet", 6, packet.len()))?;
    if outer_len != item_len {
        return Err(malformed("the two length fields differ"));
    }
    let item_len = usize::from(item_len);
    if item_len < MIN_ITEM_LEN {
        return Err(malformed("length is shorter than the log header"));
    }
    let total = ITEM_LEN_OFFSET
        .checked_add(item_len)
        .ok_or_else(|| malformed("length overflows"))?;
    if packet.len() < total {
        return Err(truncated("log packet", total, packet.len()));
    }
    if packet.len() > total {
        return Err(malformed("bytes after the end of the log item"));
    }
    let log_code = u16_at(packet, 6).ok_or_else(|| truncated("log packet", 8, packet.len()))?;
    let timestamp =
        u64_at(packet, 8).ok_or_else(|| truncated("log packet", LOG_HEADER_LEN, packet.len()))?;
    let payload_len = total.saturating_sub(LOG_HEADER_LEN);
    let payload = slice(packet, LOG_HEADER_LEN, payload_len)
        .ok_or_else(|| truncated("log packet", total, packet.len()))?;
    Ok(LogPacket {
        wrapper,
        sub_id,
        log_code,
        timestamp,
        payload,
    })
}

fn truncated(what: &'static str, needed: usize, available: usize) -> BridgeError {
    BridgeError::Truncated {
        what,
        needed,
        available,
    }
}

fn malformed(detail: &'static str) -> BridgeError {
    BridgeError::Malformed {
        what: "log packet",
        detail,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A plain log packet with the given code, timestamp and payload.
    fn plain(code: u16, timestamp: u64, payload: &[u8]) -> Vec<u8> {
        let item = u16::try_from(payload.len().saturating_add(12)).unwrap_or(u16::MAX);
        let mut frame = vec![CMD_LOG, 0];
        frame.extend_from_slice(&item.to_le_bytes());
        frame.extend_from_slice(&item.to_le_bytes());
        frame.extend_from_slice(&code.to_le_bytes());
        frame.extend_from_slice(&timestamp.to_le_bytes());
        frame.extend_from_slice(payload);
        frame
    }

    fn wrapped(sub_id: u32, inner: &[u8]) -> Vec<u8> {
        let mut frame = vec![CMD_MULTI_SIM, 1, 0, 0];
        frame.extend_from_slice(&sub_id.to_le_bytes());
        frame.extend_from_slice(inner);
        frame
    }

    fn packet(parsed: Result<Parsed<'_>, BridgeError>) -> Result<LogPacket<'_>, String> {
        match parsed {
            Ok(Parsed::Packet(packet)) => Ok(packet),
            other => Err(format!("expected a packet, got {other:?}")),
        }
    }

    #[test]
    fn plain_packet_reads_code_timestamp_and_payload() -> Result<(), String> {
        let frame = plain(0x1544, 0x0102_0304_0506_0708, &[0xAA, 0xBB, 0xCC]);
        let packet = packet(parse_frame(&frame))?;
        assert_eq!(packet.wrapper, Wrapper::Plain);
        assert_eq!(packet.sub_id, None);
        assert_eq!(packet.log_code, 0x1544);
        assert_eq!(packet.timestamp, 0x0102_0304_0506_0708);
        assert_eq!(packet.payload, &[0xAA, 0xBB, 0xCC]);
        Ok(())
    }

    #[test]
    fn plain_packet_with_an_empty_payload_is_valid() -> Result<(), String> {
        let frame = plain(0x7001, 9, &[]);
        let packet = packet(parse_frame(&frame))?;
        assert!(packet.payload.is_empty());
        Ok(())
    }

    #[test]
    fn multi_sim_packet_takes_the_sub_id_from_the_wrapper() -> Result<(), String> {
        let frame = wrapped(2, &plain(0x184E, 77, &[1, 2]));
        let packet = packet(parse_frame(&frame))?;
        assert_eq!(packet.wrapper, Wrapper::MultiSim);
        assert_eq!(packet.sub_id, Some(2));
        assert_eq!(packet.log_code, 0x184E);
        assert_eq!(packet.timestamp, 77);
        assert_eq!(packet.payload, &[1, 2]);
        Ok(())
    }

    #[test]
    fn multi_sim_with_sub_id_sixteen_is_not_the_tool_form() -> Result<(), String> {
        let frame = wrapped(16, &plain(0xB192, 5, &[]));
        let packet = packet(parse_frame(&frame))?;
        assert_eq!(packet.wrapper, Wrapper::MultiSim);
        assert_eq!(packet.sub_id, Some(16));
        assert_eq!(packet.log_code, 0xB192);
        Ok(())
    }

    #[test]
    fn tool_form_reads_the_inner_packet_at_offset_four() -> Result<(), String> {
        let mut frame = vec![CMD_MULTI_SIM, 1, 0, 0];
        frame.extend_from_slice(&plain(0x184E, 3, &[7]));
        let packet = packet(parse_frame(&frame))?;
        assert_eq!(packet.wrapper, Wrapper::ToolForm);
        assert_eq!(packet.sub_id, None);
        // The code sits at frame offset 10, as the tools read it.
        assert_eq!(u16_at(&frame, 10), Some(0x184E));
        assert_eq!(packet.log_code, 0x184E);
        assert_eq!(packet.payload, &[7]);
        Ok(())
    }

    #[test]
    fn wrapped_other_commands_are_reported_not_decoded() {
        let frame = wrapped(1, &[0x79, 0, 0, 0, 0x3A]);
        assert!(matches!(
            parse_frame(&frame),
            Ok(Parsed::WrappedOther {
                sub_id: 1,
                inner_cmd: 0x79
            })
        ));
    }

    #[test]
    fn other_commands_and_empty_frames_are_not_log_packets() {
        assert!(matches!(parse_frame(&[]), Ok(Parsed::NotLogPacket)));
        assert!(matches!(
            parse_frame(&[0x9D, 1, 2, 3]),
            Ok(Parsed::NotLogPacket)
        ));
        assert!(matches!(parse_frame(&[0x9E]), Ok(Parsed::NotLogPacket)));
    }

    #[test]
    fn short_frames_are_truncated() {
        for frame in [
            vec![CMD_LOG],
            plain(1, 2, &[]).get(..15).unwrap_or_default().to_vec(),
            vec![CMD_MULTI_SIM, 1, 0, 0, 2, 0, 0],
            wrapped(2, &[]),
            wrapped(2, plain(1, 2, &[]).get(..10).unwrap_or_default()),
        ] {
            assert!(
                matches!(parse_frame(&frame), Err(BridgeError::Truncated { .. })),
                "{frame:02x?}"
            );
        }
    }

    #[test]
    fn length_field_must_match_the_frame() {
        let mut long = plain(1, 2, &[1, 2, 3]);
        long.push(0xEE);
        assert!(matches!(
            parse_frame(&long),
            Err(BridgeError::Malformed { .. })
        ));

        let mut short = plain(1, 2, &[1, 2, 3]);
        short.pop();
        assert!(matches!(
            parse_frame(&short),
            Err(BridgeError::Truncated { .. })
        ));

        let mut differ = plain(1, 2, &[1, 2, 3]);
        if let Some(byte) = differ.get_mut(2) {
            *byte = byte.wrapping_add(1);
        }
        assert!(matches!(
            parse_frame(&differ),
            Err(BridgeError::Malformed { .. })
        ));

        let mut tiny = plain(1, 2, &[]);
        for offset in [2, 4] {
            if let Some(byte) = tiny.get_mut(offset) {
                *byte = 11;
            }
        }
        assert!(matches!(
            parse_frame(&tiny),
            Err(BridgeError::Malformed { .. })
        ));
    }

    #[test]
    fn largest_length_field_is_checked_against_the_frame() {
        let mut frame = plain(1, 2, &[]);
        for offset in [2, 3, 4, 5] {
            if let Some(byte) = frame.get_mut(offset) {
                *byte = 0xFF;
            }
        }
        assert!(matches!(
            parse_frame(&frame),
            Err(BridgeError::Truncated { .. })
        ));
    }
}
