//! HDLC encoder: payload, CRC trailer, escapes, closing flag.

use crate::crc::crc16_x25;
use crate::{ESCAPE, ESCAPE_XOR, FLAG};

/// Bytes added to a payload that needs no escapes: two CRC bytes and the flag.
const FRAME_OVERHEAD: usize = 3;

/// Encodes `payload` as one HDLC frame and returns the wire bytes.
#[must_use]
pub fn encode(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    encode_into(payload, &mut out);
    out
}

/// Appends `payload` as one HDLC frame to `out`.
///
/// Calling this once per payload on the same buffer builds a multi-frame
/// stream, such as a DIAG mask file.
pub fn encode_into(payload: &[u8], out: &mut Vec<u8>) {
    let crc = crc16_x25(payload).to_le_bytes();
    out.reserve(payload.len().saturating_add(FRAME_OVERHEAD));
    for &byte in payload.iter().chain(crc.iter()) {
        push_escaped(byte, out);
    }
    out.push(FLAG);
}

fn push_escaped(byte: u8, out: &mut Vec<u8>) {
    if byte == FLAG || byte == ESCAPE {
        out.push(ESCAPE);
        out.push(byte ^ ESCAPE_XOR);
    } else {
        out.push(byte);
    }
}

#[cfg(test)]
mod tests {
    use super::encode;

    #[test]
    fn plain_payload_gets_crc_and_flag() {
        assert_eq!(encode(&[0x00]), vec![0x00, 0x78, 0xF0, 0x7E]);
    }

    #[test]
    fn flag_and_escape_bytes_are_escaped() {
        assert_eq!(
            encode(&[0x7D, 0x7E, 0x01]),
            vec![0x7D, 0x5D, 0x7D, 0x5E, 0x01, 0x36, 0xC2, 0x7E]
        );
    }
}
