//! The QMI message header over QRTR: `u8 type | u16 txn | u16 msg_id | u16 len | TLVs`.
//!
//! All numbers are little-endian. `len` is the length of the TLV area that follows the 7-byte
//! header.

use nj_core::{BridgeError, Frame, MAX_FRAME_LEN};

use crate::tlv::{Tlv, encode_tlvs};
use crate::wire::Reader;

/// The length of the QMI header.
pub const QMI_HEADER_LEN: usize = 7;

/// The longest TLV area: one frame ([`MAX_FRAME_LEN`]) less the header. It also fits the u16
/// length field.
pub const MAX_TLV_AREA_LEN: usize = 65_529;

/// The type byte of a QMI message.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum MessageKind {
    /// A request from the client (`0`).
    Request,
    /// A response from the service (`2`).
    Response,
    /// An indication from the service (`4`).
    Indication,
}

impl MessageKind {
    /// The type byte on the wire.
    pub const fn to_byte(self) -> u8 {
        match self {
            Self::Request => 0,
            Self::Response => 2,
            Self::Indication => 4,
        }
    }

    /// The kind for a type byte, or `None` for any other value.
    pub const fn from_byte(byte: u8) -> Option<Self> {
        match byte {
            0 => Some(Self::Request),
            2 => Some(Self::Response),
            4 => Some(Self::Indication),
            _ => None,
        }
    }
}

/// One decoded QMI message. The TLV area is borrowed and not parsed yet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QmiMessage<'a> {
    /// The message type.
    pub kind: MessageKind,
    /// The transaction ID.
    pub txn: u16,
    /// The message ID.
    pub msg_id: u16,
    /// The TLV area, exactly `len` bytes.
    pub tlvs: &'a [u8],
}

impl<'a> QmiMessage<'a> {
    /// Decodes one QMI message from a received datagram.
    ///
    /// The datagram must end exactly after the `len` bytes of the TLV area. The TLVs
    /// themselves are parsed later with [`crate::TlvList::parse`].
    ///
    /// # Errors
    /// - [`BridgeError::TooLong`] when the datagram is longer than [`MAX_FRAME_LEN`].
    /// - [`BridgeError::Truncated`] when the header is incomplete or `len` is longer than the
    ///   bytes that follow the header.
    /// - [`BridgeError::Malformed`] when the type byte is not 0, 2 or 4, or when bytes follow
    ///   the declared TLV area.
    pub fn decode(bytes: &'a [u8]) -> Result<Self, BridgeError> {
        if bytes.len() > MAX_FRAME_LEN {
            return Err(BridgeError::TooLong {
                what: "qmi message",
                len: bytes.len(),
                limit: MAX_FRAME_LEN,
            });
        }
        let mut r = Reader::new(bytes, "qmi message");
        let kind_byte = r.u8()?;
        let txn = r.u16_le()?;
        let msg_id = r.u16_le()?;
        let len = usize::from(r.u16_le()?);
        let kind = MessageKind::from_byte(kind_byte).ok_or(BridgeError::Malformed {
            what: "qmi message",
            detail: "unknown message type",
        })?;
        let tlvs = r.bytes(len)?;
        if !r.is_empty() {
            return Err(BridgeError::Malformed {
                what: "qmi message",
                detail: "bytes after the declared tlv length",
            });
        }
        Ok(Self {
            kind,
            txn,
            msg_id,
            tlvs,
        })
    }
}

/// Encodes one message with a header and TLVs into a frame.
///
/// # Errors
/// [`BridgeError::TooLong`] when a TLV value or the TLV area is too long.
pub fn encode_message(
    kind: MessageKind,
    txn: u16,
    msg_id: u16,
    tlvs: &[Tlv<'_>],
) -> Result<Frame, BridgeError> {
    let area = encode_tlvs(tlvs)?;
    let len = u16::try_from(area.len()).map_err(|_| BridgeError::TooLong {
        what: "qmi tlv area",
        len: area.len(),
        limit: MAX_TLV_AREA_LEN,
    })?;
    let mut bytes = Vec::with_capacity(QMI_HEADER_LEN.saturating_add(area.len()));
    bytes.push(kind.to_byte());
    bytes.extend_from_slice(&txn.to_le_bytes());
    bytes.extend_from_slice(&msg_id.to_le_bytes());
    bytes.extend_from_slice(&len.to_le_bytes());
    bytes.extend_from_slice(&area);
    Frame::from_bytes(&bytes, 0)
}

/// Encodes one request.
///
/// # Errors
/// [`BridgeError::TooLong`] when a TLV value or the TLV area is too long.
pub fn encode_request(txn: u16, msg_id: u16, tlvs: &[Tlv<'_>]) -> Result<Frame, BridgeError> {
    encode_message(MessageKind::Request, txn, msg_id, tlvs)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tlv_area_limit_matches_the_frame_limit() {
        const {
            assert!(matches!(
                MAX_FRAME_LEN.checked_sub(QMI_HEADER_LEN),
                Some(MAX_TLV_AREA_LEN)
            ));
        };
        const { assert!(MAX_TLV_AREA_LEN <= u16::MAX as usize) };
    }

    #[test]
    fn kind_bytes_round_trip() {
        for kind in [
            MessageKind::Request,
            MessageKind::Response,
            MessageKind::Indication,
        ] {
            assert_eq!(MessageKind::from_byte(kind.to_byte()), Some(kind));
        }
        for byte in [1_u8, 3, 5, 0x80, 0xFF] {
            assert_eq!(MessageKind::from_byte(byte), None);
        }
    }

    #[test]
    fn largest_message_fits_one_frame() -> Result<(), BridgeError> {
        let value = vec![0_u8; MAX_TLV_AREA_LEN.saturating_sub(3)];
        let frame = encode_request(1, 2, &[Tlv::new(1, &value)])?;
        assert_eq!(frame.len(), MAX_FRAME_LEN);
        let msg = QmiMessage::decode(frame.bytes())?;
        assert_eq!(msg.tlvs.len(), MAX_TLV_AREA_LEN);
        Ok(())
    }
}
