//! NAS subset decoder: EPS mobility management (TS 24.301), 5G mobility management
//! (TS 24.501), and UMTS MM and GMM (TS 24.008).
//!
//! Decoded messages: identity request, security mode command, the rejects (attach, tracking
//! area update, service, registration, location update, routing area update, CM service) and
//! authentication reject. A security-protected message is decoded from its plain inner message;
//! when the inner message is not plain (still ciphered), the result is
//! [`OtaError::Unsupported`]. Every other message gives [`NasBody::Other`].

use crate::OtaError;

/// The NAS protocol family.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NasFamily {
    /// EPS mobility management (LTE).
    Emm,
    /// 5G mobility management.
    FiveGmm,
    /// UMTS and GSM mobility management (circuit-switched).
    Mm,
    /// UMTS and GSM GPRS mobility management (packet-switched).
    Gmm,
}

/// The procedure of a reject.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NasReject {
    /// Attach reject (EMM or GMM).
    Attach,
    /// Tracking area update reject.
    TrackingAreaUpdate,
    /// Service reject (EMM, 5GMM or GMM).
    Service,
    /// 5G registration reject.
    Registration,
    /// Location updating reject (MM).
    LocationUpdate,
    /// Routing area update reject (GMM).
    RoutingAreaUpdate,
    /// CM service reject (MM).
    CmService,
}

/// The decoded content of a NAS message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NasBody {
    /// Identity request with the raw identity type value of its family.
    IdentityRequest {
        /// The identity type value (3 bits).
        identity_type: u8,
    },
    /// Security mode command (EMM or 5GMM).
    SecurityModeCommand {
        /// The ciphering algorithm number: 0 = EEA0 or NEA0, up to 7.
        ciphering: u8,
        /// The integrity algorithm number: 0 = EIA0 or NIA0, up to 7.
        integrity: u8,
        /// True when the network asks for the IMEISV.
        imeisv_requested: bool,
    },
    /// A reject with its cause.
    Reject {
        /// The procedure.
        procedure: NasReject,
        /// The cause value.
        cause: u8,
    },
    /// Authentication reject (EMM, 5GMM, MM) or authentication and ciphering reject (GMM).
    AuthenticationReject,
    /// A message that the subset does not extract.
    Other,
}

/// One decoded NAS message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NasMessage {
    /// The protocol family.
    pub family: NasFamily,
    /// The message type value.
    pub message_type: u8,
    /// The message name in the standard, or "other".
    pub name: &'static str,
    /// True when the message came inside a security-protected NAS message.
    pub protected: bool,
    /// True for a message from the network to the phone. Taken from the message type.
    pub downlink: Option<bool>,
    /// The content.
    pub body: NasBody,
}

/// The result of a NAS decode.
pub type NasResult = Result<NasMessage, OtaError>;

const TRUNCATED: OtaError = OtaError::Malformed("the NAS message ends inside a field");

fn byte(pdu: &[u8], at: usize) -> Result<u8, OtaError> {
    pdu.get(at).copied().ok_or(TRUNCATED)
}

fn tail(pdu: &[u8], from: usize) -> Result<&[u8], OtaError> {
    pdu.get(from..).ok_or(TRUNCATED)
}

/// Checks a length-value field at `at` with a length in `min..=max`. Returns the offset after
/// it.
fn lv(pdu: &[u8], at: usize, min: u8, max: u8) -> Result<usize, OtaError> {
    let len = byte(pdu, at)?;
    if len < min || len > max {
        return Err(OtaError::Malformed("NAS length field out of range"));
    }
    let end = at
        .checked_add(1)
        .and_then(|value| value.checked_add(usize::from(len)))
        .ok_or(TRUNCATED)?;
    if end > pdu.len() {
        return Err(TRUNCATED);
    }
    Ok(end)
}

/// The protocol discriminator of EPS mobility management.
const PD_EMM: u8 = 0x07;
/// The extended protocol discriminator of 5G mobility management.
const EPD_5GMM: u8 = 0x7E;
/// The protocol discriminator of MM.
const PD_MM: u8 = 0x05;
/// The protocol discriminator of GMM.
const PD_GMM: u8 = 0x08;

/// Decodes an LTE NAS PDU (EMM). An ESM message gives [`NasBody::Other`].
pub fn decode_emm(pdu: &[u8]) -> Result<NasMessage, OtaError> {
    let first = byte(pdu, 0)?;
    if first & 0x0F != PD_EMM {
        // ESM, or another discriminator: named only. The message type is the third byte.
        return Ok(other(NasFamily::Emm, byte(pdu, 2).unwrap_or(0), false));
    }
    match first.wrapping_shr(4) {
        0 => emm_plain(pdu, false),
        1..=4 => {
            // Security header: MAC (4 bytes) and sequence number (1 byte), then the inner
            // message.
            let inner = tail(pdu, 6)?;
            let inner_first = byte(inner, 0)?;
            if inner_first == PD_EMM {
                emm_plain(inner, true)
            } else if inner_first & 0x0F == PD_EMM || inner_first & 0x0F == 0x02 {
                // A nested security header or an ESM message.
                Ok(other(NasFamily::Emm, byte(inner, 1).unwrap_or(0), true))
            } else {
                Err(OtaError::Unsupported("ciphered NAS message"))
            }
        }
        // Security header 12 (service request) and the reserved values 5 to 11 and 13 to 15:
        // a short format without a message type octet.
        _ => Ok(other(NasFamily::Emm, 0, false)),
    }
}

fn other(family: NasFamily, message_type: u8, protected: bool) -> NasMessage {
    NasMessage {
        family,
        message_type,
        name: "other",
        protected,
        downlink: None,
        body: NasBody::Other,
    }
}

fn message(
    family: NasFamily,
    message_type: u8,
    name: &'static str,
    protected: bool,
    body: NasBody,
) -> NasMessage {
    NasMessage {
        family,
        message_type,
        name,
        protected,
        downlink: Some(true),
        body,
    }
}

/// The security mode command layout of one family.
struct SmcLayout {
    /// The shortest replayed UE security capabilities value, in octets.
    caps_min: u8,
    /// The longest replayed UE security capabilities value, in octets.
    caps_max: u8,
    /// The half-octet IEI of the IMEISV request: 0xC in EMM, 0xE in 5GMM.
    imeisv_iei: u8,
}

const EMM_SMC: SmcLayout = SmcLayout {
    caps_min: 2,
    caps_max: 5,
    imeisv_iei: 0x0C,
};

const FIVEGMM_SMC: SmcLayout = SmcLayout {
    caps_min: 2,
    caps_max: 8,
    imeisv_iei: 0x0E,
};

/// Reads the selected NAS security algorithms octet and checks the rest of the security mode
/// command: key set identifier, replayed UE security capabilities, and the optional IMEISV
/// request. The IMEISV request is the first optional IE in both families, so only the octet
/// after the capabilities can hold it.
fn smc_fields(pdu: &[u8], layout: &SmcLayout) -> Result<NasBody, OtaError> {
    let algorithms = byte(pdu, 2)?;
    byte(pdu, 3)?; // key set identifier and spare half octet
    let after_caps = lv(pdu, 4, layout.caps_min, layout.caps_max)?;
    let imeisv_requested = pdu
        .get(after_caps)
        .is_some_and(|iei| iei.wrapping_shr(4) == layout.imeisv_iei && iei & 0x07 == 1);
    Ok(NasBody::SecurityModeCommand {
        ciphering: algorithms.wrapping_shr(4) & 0x07,
        integrity: algorithms & 0x07,
        imeisv_requested,
    })
}

fn emm_plain(pdu: &[u8], protected: bool) -> Result<NasMessage, OtaError> {
    let family = NasFamily::Emm;
    let message_type = byte(pdu, 1)?;
    let done = |name: &'static str, body: NasBody| -> NasResult {
        Ok(message(family, message_type, name, protected, body))
    };
    match message_type {
        0x55 => done(
            "IdentityRequest",
            NasBody::IdentityRequest {
                identity_type: byte(pdu, 2)? & 0x07,
            },
        ),
        0x5D => done("SecurityModeCommand", smc_fields(pdu, &EMM_SMC)?),
        0x44 => done("AttachReject", reject(pdu, NasReject::Attach)?),
        0x4B => done(
            "TrackingAreaUpdateReject",
            reject(pdu, NasReject::TrackingAreaUpdate)?,
        ),
        0x4E => done("ServiceReject", reject(pdu, NasReject::Service)?),
        0x54 => done("AuthenticationReject", NasBody::AuthenticationReject),
        _ => Ok(other(family, message_type, protected)),
    }
}

fn reject(pdu: &[u8], procedure: NasReject) -> Result<NasBody, OtaError> {
    Ok(NasBody::Reject {
        procedure,
        cause: byte(pdu, 2)?,
    })
}

/// Decodes a 5G NAS PDU (5GMM). A 5GSM message gives [`NasBody::Other`].
pub fn decode_5gmm(pdu: &[u8]) -> Result<NasMessage, OtaError> {
    let epd = byte(pdu, 0)?;
    let header = byte(pdu, 1)?;
    if epd != EPD_5GMM {
        // 5GSM (0x2E) or another discriminator: named only.
        return Ok(other(NasFamily::FiveGmm, byte(pdu, 3).unwrap_or(0), false));
    }
    match header & 0x0F {
        0 => fivegmm_plain(pdu, false),
        1..=4 => {
            // MAC (4 bytes) and sequence number (1 byte) after the first two bytes.
            let inner = tail(pdu, 7)?;
            let inner_epd = byte(inner, 0)?;
            let inner_header = byte(inner, 1)?;
            if inner_epd == EPD_5GMM && inner_header & 0x0F == 0 {
                fivegmm_plain(inner, true)
            } else {
                Err(OtaError::Unsupported("ciphered NAS message"))
            }
        }
        _ => Err(OtaError::Malformed("reserved 5GMM security header type")),
    }
}

fn fivegmm_plain(pdu: &[u8], protected: bool) -> Result<NasMessage, OtaError> {
    let family = NasFamily::FiveGmm;
    let message_type = byte(pdu, 2)?;
    // The information elements start one octet later than in EMM. Past the first octet, the
    // offsets are the EMM offsets.
    let shifted = tail(pdu, 1)?;
    let done = |name: &'static str, body: NasBody| -> NasResult {
        Ok(message(family, message_type, name, protected, body))
    };
    match message_type {
        0x5B => done(
            "IdentityRequest",
            NasBody::IdentityRequest {
                identity_type: byte(shifted, 2)? & 0x07,
            },
        ),
        0x5D => done("SecurityModeCommand", smc_fields(shifted, &FIVEGMM_SMC)?),
        0x44 => done(
            "RegistrationReject",
            reject(shifted, NasReject::Registration)?,
        ),
        0x4D => done("ServiceReject", reject(shifted, NasReject::Service)?),
        0x58 => done("AuthenticationReject", NasBody::AuthenticationReject),
        _ => Ok(other(family, message_type, protected)),
    }
}

/// Decodes a UMTS or GSM NAS PDU (MM or GMM). Other discriminators give
/// [`NasBody::Other`].
pub fn decode_umts(pdu: &[u8]) -> Result<NasMessage, OtaError> {
    let first = byte(pdu, 0)?;
    let raw_type = byte(pdu, 1)?;
    match first & 0x0F {
        PD_MM => {
            // Bits 7 and 8 of the MM message type carry the send sequence number.
            let message_type = raw_type & 0x3F;
            let family = NasFamily::Mm;
            let done = |name: &'static str, body: NasBody| -> NasResult {
                Ok(message(family, message_type, name, false, body))
            };
            match message_type {
                0x18 => done(
                    "IdentityRequest",
                    NasBody::IdentityRequest {
                        identity_type: byte(pdu, 2)? & 0x07,
                    },
                ),
                0x04 => done(
                    "LocationUpdatingReject",
                    reject(pdu, NasReject::LocationUpdate)?,
                ),
                0x22 => done("CMServiceReject", reject(pdu, NasReject::CmService)?),
                0x11 => done("AuthenticationReject", NasBody::AuthenticationReject),
                _ => Ok(other(family, message_type, false)),
            }
        }
        PD_GMM => {
            let family = NasFamily::Gmm;
            let done = |name: &'static str, body: NasBody| -> NasResult {
                Ok(message(family, raw_type, name, false, body))
            };
            match raw_type {
                0x15 => done(
                    "IdentityRequest",
                    NasBody::IdentityRequest {
                        identity_type: byte(pdu, 2)? & 0x07,
                    },
                ),
                0x04 => done("AttachReject", reject(pdu, NasReject::Attach)?),
                0x0B => done(
                    "RoutingAreaUpdateReject",
                    reject(pdu, NasReject::RoutingAreaUpdate)?,
                ),
                0x0E => done("ServiceReject", reject(pdu, NasReject::Service)?),
                0x14 => done(
                    "AuthenticationAndCipheringReject",
                    NasBody::AuthenticationReject,
                ),
                _ => Ok(other(family, raw_type, false)),
            }
        }
        _ => Ok(other(NasFamily::Mm, raw_type, false)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn protected_emm_uses_the_inner_message() -> Result<(), OtaError> {
        // Security header 2, MAC, sequence number, then a plain identity request for the IMSI.
        let pdu = [0x27, 1, 2, 3, 4, 5, 0x07, 0x55, 0x01];
        let message = decode_emm(&pdu)?;
        assert!(message.protected);
        assert_eq!(message.body, NasBody::IdentityRequest { identity_type: 1 });
        // Inner bytes that are not a plain EMM message are still ciphered.
        let ciphered = [0x27, 1, 2, 3, 4, 5, 0xA1, 0xB2];
        assert_eq!(
            decode_emm(&ciphered),
            Err(OtaError::Unsupported("ciphered NAS message"))
        );
        Ok(())
    }

    #[test]
    fn smc_reads_the_imeisv_request() -> Result<(), OtaError> {
        let pdu = [0x07, 0x5D, 0x12, 0x00, 0x02, 0xE0, 0xE0, 0xC1];
        let message = decode_emm(&pdu)?;
        assert_eq!(
            message.body,
            NasBody::SecurityModeCommand {
                ciphering: 1,
                integrity: 2,
                imeisv_requested: true,
            }
        );
        // A capabilities length past the end is malformed.
        assert!(decode_emm(&[0x07, 0x5D, 0x12, 0x00, 0x05, 0xE0]).is_err());
        // A capabilities length below the minimum is malformed.
        assert!(decode_emm(&[0x07, 0x5D, 0x12, 0x00, 0x01, 0xE0]).is_err());
        Ok(())
    }

    #[test]
    fn mm_and_gmm() -> Result<(), OtaError> {
        // MM identity request with send sequence bits set.
        let message = decode_umts(&[0x05, 0x58, 0x02])?;
        assert_eq!(message.body, NasBody::IdentityRequest { identity_type: 2 });
        let message = decode_umts(&[0x05, 0x04, 0x0B])?;
        assert_eq!(
            message.body,
            NasBody::Reject {
                procedure: NasReject::LocationUpdate,
                cause: 11,
            }
        );
        let message = decode_umts(&[0x08, 0x14])?;
        assert_eq!(message.body, NasBody::AuthenticationReject);
        let message = decode_umts(&[0x08, 0x0B, 0x09])?;
        assert_eq!(
            message.body,
            NasBody::Reject {
                procedure: NasReject::RoutingAreaUpdate,
                cause: 9,
            }
        );
        assert!(decode_umts(&[0x05]).is_err());
        assert!(decode_umts(&[0x05, 0x18]).is_err());
        Ok(())
    }

    #[test]
    fn other_messages_are_not_guessed() -> Result<(), OtaError> {
        // EMM attach accept (0x42) and an ESM message.
        assert_eq!(decode_emm(&[0x07, 0x42, 0x00])?.body, NasBody::Other);
        assert_eq!(decode_emm(&[0x02, 0x01, 0xC1])?.body, NasBody::Other);
        // 5GMM registration accept.
        assert_eq!(decode_5gmm(&[0x7E, 0x00, 0x42])?.body, NasBody::Other);
        // A reserved 5GMM security header type.
        assert!(decode_5gmm(&[0x7E, 0x05, 0x42]).is_err());
        Ok(())
    }
}
