//! GSM RR subset decoder (TS 44.018): the ciphering mode command.
//!
//! An RR message on a common channel may start with an L2 pseudo length octet. The decoder
//! passes it when the first octet is not the RR protocol discriminator but has the pseudo
//! length form (bits 2 and 1 = `01`).

use crate::OtaError;

/// The RR protocol discriminator, with the skip indicator 0.
const PD_RR: u8 = 0x06;

/// The message type of the ciphering mode command.
pub const CIPHERING_MODE_COMMAND: u8 = 0x35;

/// The decoded content of an RR message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RrBody {
    /// Ciphering mode command.
    CipheringModeCommand {
        /// True when the network starts ciphering.
        start_ciphering: bool,
        /// The A5 algorithm number when ciphering starts: 1 = A5/1 to 7 = A5/7. `None` when
        /// ciphering does not start.
        algorithm: Option<u8>,
        /// True when the network asks for the IMEISV in the ciphering mode complete.
        imeisv_requested: bool,
    },
    /// A message that the subset does not extract.
    Other,
}

/// One decoded RR message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RrMessage {
    /// The message type.
    pub message_type: u8,
    /// The message name in the standard, or "other".
    pub name: &'static str,
    /// The content.
    pub body: RrBody,
}

const TRUNCATED: OtaError = OtaError::Malformed("the RR message ends inside a field");

/// Decodes one RR message.
pub fn decode(pdu: &[u8]) -> Result<RrMessage, OtaError> {
    let first = pdu.first().copied().ok_or(TRUNCATED)?;
    let message = if first & 0x0F != PD_RR && first & 0x03 == 0x01 {
        pdu.get(1..).ok_or(TRUNCATED)?
    } else {
        pdu
    };
    let discriminator = message.first().copied().ok_or(TRUNCATED)?;
    if discriminator & 0x0F != PD_RR {
        return Err(OtaError::Malformed("not an RR message"));
    }
    let message_type = message.get(1).copied().ok_or(TRUNCATED)?;
    if message_type != CIPHERING_MODE_COMMAND {
        return Ok(RrMessage {
            message_type,
            name: "other",
            body: RrBody::Other,
        });
    }
    // Ciphering mode setting (bits 4 to 1) and cipher response (bits 8 to 5) share one octet.
    let setting = message.get(2).copied().ok_or(TRUNCATED)?;
    let start_ciphering = setting & 0x01 == 0x01;
    let algorithm_id = setting.wrapping_shr(1) & 0x07;
    // Algorithm identifier 0 to 6 means A5/1 to A5/7. The value 7 is reserved.
    let algorithm = if !start_ciphering {
        None
    } else if algorithm_id == 7 {
        return Err(OtaError::Malformed("reserved A5 algorithm identifier"));
    } else {
        Some(algorithm_id.saturating_add(1))
    };
    Ok(RrMessage {
        message_type,
        name: "CipheringModeCommand",
        body: RrBody::CipheringModeCommand {
            start_ciphering,
            algorithm,
            imeisv_requested: setting & 0x10 == 0x10,
        },
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ciphering_mode_command() -> Result<(), OtaError> {
        let message = decode(&[0x06, 0x35, 0x13])?;
        assert_eq!(
            message.body,
            RrBody::CipheringModeCommand {
                start_ciphering: true,
                algorithm: Some(2),
                imeisv_requested: true,
            }
        );
        // With an L2 pseudo length octet in front.
        let message = decode(&[0x09, 0x06, 0x35, 0x00])?;
        assert_eq!(
            message.body,
            RrBody::CipheringModeCommand {
                start_ciphering: false,
                algorithm: None,
                imeisv_requested: false,
            }
        );
        Ok(())
    }

    #[test]
    fn bad_input() {
        assert!(decode(&[]).is_err());
        assert!(decode(&[0x06, 0x35]).is_err());
        assert!(decode(&[0x06, 0x35, 0x0F]).is_err());
        assert!(decode(&[0x05, 0x18, 0x01]).is_err());
    }
}
