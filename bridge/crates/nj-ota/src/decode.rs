//! Picks the decoder for an OTA log packet and builds the compact OTA records.
//!
//! Log codes:
//!
//! | Code | Content | Decoder |
//! |------|---------|---------|
//! | `0xB0C0` | LTE RRC | [`lte_rrc`], channel from the packet version and PDU type |
//! | `0xB0EC`, `0xB0ED` | LTE NAS EMM, downlink and uplink | [`nas::decode_emm`] |
//! | `0xB80A`, `0xB80B` | NR NAS 5GMM, downlink and uplink | [`nas::decode_5gmm`] |
//! | `0xB821` | NR RRC | [`nr_rrc`], only with a known channel |
//! | `0x512F` | GSM RR | [`gsm_rr`] |
//! | `0x5B2F` | GSM RR, with a version byte and a direction bit | [`gsm_rr`], downlink only |
//! | `0x713A` | UMTS NAS | [`nas::decode_umts`] |
//!
//! The log-packet decoder gives no record for the NR codes yet, because their header layout is
//! not known. [`decode_pdu`] decodes their PDUs when the caller knows the channel.

use nj_core::{
    LogPacketRecord, OtaDirection, OtaMessage, OtaNetType, OtaProtocol, OtaRecord, RecordTime,
    RejectProcedure, ReselectionPriority,
};

use crate::OtaError;
use crate::gsm_rr::{self, RrBody, RrMessage};
use crate::lte_rrc::{self, LteChannel, LteRrc, LteRrcMessage, RedirectTarget};
use crate::nas::{self, NasBody, NasFamily, NasMessage, NasReject};
use crate::nr_rrc::{self, NrChannel, NrRedirect, NrRrc, NrRrcMessage};

/// LTE RRC OTA.
pub const LTE_RRC: u16 = 0xB0C0;
/// LTE NAS EMM plain OTA, from the network.
pub const LTE_NAS_IN: u16 = 0xB0EC;
/// LTE NAS EMM plain OTA, to the network.
pub const LTE_NAS_OUT: u16 = 0xB0ED;
/// NR RRC OTA.
pub const NR_RRC: u16 = 0xB821;
/// NR NAS 5GMM plain OTA, from the network.
pub const NR_NAS_IN: u16 = 0xB80A;
/// NR NAS 5GMM plain OTA, to the network.
pub const NR_NAS_OUT: u16 = 0xB80B;
/// GSM RR signalling.
pub const GSM_RR: u16 = 0x512F;
/// GSM RR signalling of a phone that adds a version byte and a direction bit to the header.
pub const GSM_RR_V: u16 = 0x5B2F;
/// UMTS NAS OTA.
pub const UMTS_NAS: u16 = 0x713A;

/// The direction bit of the channel byte of [`GSM_RR_V`]: set for a downlink message.
const GSM_DOWNLINK_BIT: u8 = 0x80;

/// True for a log code that this crate decodes.
pub fn is_ota_code(log_code: u16) -> bool {
    matches!(
        log_code,
        LTE_RRC
            | LTE_NAS_IN
            | LTE_NAS_OUT
            | NR_RRC
            | NR_NAS_IN
            | NR_NAS_OUT
            | GSM_RR
            | GSM_RR_V
            | UMTS_NAS
    )
}

/// The logical channel of an RRC PDU.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RrcChannel {
    /// An LTE channel.
    Lte(LteChannel),
    /// An NR channel.
    Nr(NrChannel),
}

/// The decoded message, by protocol.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Content {
    /// LTE RRC.
    LteRrc(LteRrcMessage),
    /// NR RRC.
    NrRrc(NrRrcMessage),
    /// NAS (EMM, 5GMM, MM or GMM).
    Nas(NasMessage),
    /// GSM RR.
    GsmRr(RrMessage),
}

/// One decoded OTA message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Decoded {
    /// The log code of the packet.
    pub log_code: u16,
    /// The network type.
    pub net_type: OtaNetType,
    /// The direction. From the log code where the code tells it, otherwise from the message
    /// type.
    pub direction: OtaDirection,
    /// The message.
    pub content: Content,
}

/// The result of [`decode_log_packet`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Outcome {
    /// The packet held a decoded message.
    Decoded(Decoded),
    /// The log code is not an OTA code. Nothing to do.
    NotOta,
    /// An OTA packet that holds nothing that this crate reads: an uplink GSM RR message of
    /// [`GSM_RR_V`]. Nothing to do, and it is no error.
    Ignored,
    /// An OTA code whose header the decoder cannot place: an unknown LTE RRC packet version
    /// or PDU type, or an NR RRC packet. The PDU is not read.
    UnknownLayout,
}

/// Decodes the PDU of one OTA log packet record.
pub fn decode_log_packet(record: &LogPacketRecord) -> Result<Outcome, OtaError> {
    let channel = match record.log_code {
        LTE_RRC => {
            let found = record
                .version
                .zip(record.channel)
                .and_then(|(version, pdu_type)| lte_rrc::channel_for(version, pdu_type));
            match found {
                Some(channel) => Some(RrcChannel::Lte(channel)),
                None => return Ok(Outcome::UnknownLayout),
            }
        }
        NR_RRC => return Ok(Outcome::UnknownLayout),
        GSM_RR_V => {
            // Without the channel byte the direction is not known: no layout.
            let Some(raw) = record.channel else {
                return Ok(Outcome::UnknownLayout);
            };
            if raw & GSM_DOWNLINK_BIT == 0 {
                return Ok(Outcome::Ignored);
            }
            None
        }
        code if is_ota_code(code) => None,
        _ => return Ok(Outcome::NotOta),
    };
    let mut decoded = decode_pdu(record.log_code, channel, &record.payload)?;
    if record.log_code == GSM_RR_V {
        // The direction bit was checked above.
        decoded.direction = OtaDirection::Downlink;
    }
    Ok(Outcome::Decoded(decoded))
}

fn downlink_if(value: Option<bool>) -> OtaDirection {
    match value {
        Some(true) => OtaDirection::Downlink,
        Some(false) => OtaDirection::Uplink,
        None => OtaDirection::Unknown,
    }
}

/// Decodes one PDU without a log header. `channel` is needed for the RRC codes.
pub fn decode_pdu(
    log_code: u16,
    channel: Option<RrcChannel>,
    pdu: &[u8],
) -> Result<Decoded, OtaError> {
    let decoded = |net_type, direction, content| Decoded {
        log_code,
        net_type,
        direction,
        content,
    };
    match (log_code, channel) {
        (LTE_RRC, Some(RrcChannel::Lte(channel))) => {
            let message = lte_rrc::decode(channel, pdu)?;
            let direction = downlink_if(Some(channel.is_downlink()));
            Ok(decoded(
                OtaNetType::Lte,
                direction,
                Content::LteRrc(message),
            ))
        }
        (NR_RRC, Some(RrcChannel::Nr(channel))) => {
            let message = nr_rrc::decode(channel, pdu)?;
            Ok(decoded(
                OtaNetType::Nr,
                OtaDirection::Downlink,
                Content::NrRrc(message),
            ))
        }
        (LTE_RRC | NR_RRC, _) => Err(OtaError::Unsupported("RRC PDU without a known channel")),
        (LTE_NAS_IN | LTE_NAS_OUT, _) => {
            let message = nas::decode_emm(pdu)?;
            let direction = downlink_if(Some(log_code == LTE_NAS_IN));
            Ok(decoded(OtaNetType::Lte, direction, Content::Nas(message)))
        }
        (NR_NAS_IN | NR_NAS_OUT, _) => {
            let message = nas::decode_5gmm(pdu)?;
            let direction = downlink_if(Some(log_code == NR_NAS_IN));
            Ok(decoded(OtaNetType::Nr, direction, Content::Nas(message)))
        }
        (GSM_RR | GSM_RR_V, _) => {
            let message = gsm_rr::decode(pdu)?;
            let direction = match message.body {
                RrBody::CipheringModeCommand { .. } | RrBody::SystemInfo(_) => {
                    OtaDirection::Downlink
                }
                RrBody::Other => OtaDirection::Unknown,
            };
            Ok(decoded(OtaNetType::Gsm, direction, Content::GsmRr(message)))
        }
        (UMTS_NAS, _) => {
            let message = nas::decode_umts(pdu)?;
            let direction = downlink_if(message.downlink);
            Ok(decoded(OtaNetType::Umts, direction, Content::Nas(message)))
        }
        _ => Err(OtaError::Unsupported("not an OTA log code")),
    }
}

impl Decoded {
    /// The protocol layer.
    pub fn protocol(&self) -> OtaProtocol {
        match self.content {
            Content::LteRrc(_) | Content::NrRrc(_) | Content::GsmRr(_) => OtaProtocol::Rrc,
            Content::Nas(_) => OtaProtocol::Nas,
        }
    }

    /// The message type number in its protocol.
    pub fn message_type(&self) -> u8 {
        match &self.content {
            Content::LteRrc(message) => message.message_type,
            Content::NrRrc(message) => message.message_type,
            Content::Nas(message) => message.message_type,
            Content::GsmRr(message) => message.message_type,
        }
    }

    /// The message name in its standard.
    pub fn name(&self) -> &'static str {
        match &self.content {
            Content::LteRrc(message) => message.name,
            Content::NrRrc(message) => message.name,
            Content::Nas(message) => message.name,
            Content::GsmRr(message) => message.name,
        }
    }

    /// The compact OTA records for this message. A `SystemInformation` with SIB6 and SIB7 gives
    /// one record for each block. Every other message gives one record. `pdu` is kept in each
    /// record.
    pub fn to_records(&self, time: RecordTime, sub_id: Option<u8>, pdu: &[u8]) -> Vec<OtaRecord> {
        let messages = self.compact_messages();
        messages
            .into_iter()
            .map(|message| {
                let mut record = OtaRecord::new(time);
                record.sub_id = sub_id;
                record.log_code = self.log_code;
                record.net_type = self.net_type;
                record.protocol = self.protocol();
                record.direction = self.direction;
                record.message_type = self.message_type();
                record.message = message;
                record.pdu = pdu.to_vec();
                record
            })
            .collect()
    }

    fn compact_messages(&self) -> Vec<OtaMessage> {
        match &self.content {
            Content::LteRrc(message) => lte_compact(&message.body),
            Content::NrRrc(message) => vec![nr_compact(&message.body)],
            Content::Nas(message) => vec![nas_compact(message)],
            Content::GsmRr(message) => vec![rr_compact(message)],
        }
    }
}

fn with_priority(
    net_type: OtaNetType,
    arfcn: u32,
    priority: Option<u8>,
) -> Option<ReselectionPriority> {
    priority.map(|priority| ReselectionPriority {
        net_type,
        arfcn,
        priority,
    })
}

fn lte_compact(body: &LteRrc) -> Vec<OtaMessage> {
    match body {
        LteRrc::Sib1(_) => vec![OtaMessage::SystemInfo {
            sib: 1,
            priorities: Vec::new(),
        }],
        LteRrc::SystemInformation(si) => {
            let mut out = Vec::new();
            // SIB3 gives the priority of the serving frequency, whose channel number is in the
            // log header and not in the block, so it has no entry here.
            if si.sib3.is_some() {
                out.push(OtaMessage::SystemInfo {
                    sib: 3,
                    priorities: Vec::new(),
                });
            }
            if si.sib4.is_some() {
                out.push(OtaMessage::SystemInfo {
                    sib: 4,
                    priorities: Vec::new(),
                });
            }
            if let Some(sib5) = &si.sib5 {
                let priorities = sib5
                    .carriers
                    .iter()
                    .filter_map(|c| with_priority(OtaNetType::Lte, c.carrier_freq, c.priority))
                    .collect();
                out.push(OtaMessage::SystemInfo { sib: 5, priorities });
            }
            if let Some(sib6) = &si.sib6 {
                let priorities = sib6
                    .fdd
                    .iter()
                    .chain(sib6.tdd.iter())
                    .filter_map(|f| {
                        with_priority(OtaNetType::Umts, u32::from(f.carrier_freq), f.priority)
                    })
                    .collect();
                out.push(OtaMessage::SystemInfo { sib: 6, priorities });
            }
            if let Some(sib7) = &si.sib7 {
                let priorities = sib7
                    .geran
                    .iter()
                    .filter_map(|g| {
                        let arfcn = u32::from(g.carriers.starting_arfcn);
                        with_priority(OtaNetType::Gsm, arfcn, g.priority)
                    })
                    .collect();
                out.push(OtaMessage::SystemInfo { sib: 7, priorities });
            }
            if si.sib24.is_some() {
                out.push(OtaMessage::SystemInfo {
                    sib: 24,
                    priorities: Vec::new(),
                });
            }
            if out.is_empty() {
                out.push(OtaMessage::Other);
            }
            out
        }
        LteRrc::ConnectionRelease(release) => {
            let (redirect_net_type, redirect_arfcn) = match &release.redirect {
                None => (None, None),
                Some(target) => {
                    let (net_type, arfcn) = lte_redirect(target);
                    (Some(net_type), arfcn)
                }
            };
            vec![OtaMessage::ConnectionRelease {
                redirect_net_type,
                redirect_arfcn,
                idle_mobility_info: release.idle.is_some(),
            }]
        }
        LteRrc::Reconfiguration(reconfiguration) => {
            match (
                reconfiguration.has_meas_config,
                reconfiguration.include_location_info,
            ) {
                (true, Some(include_location_info)) => vec![OtaMessage::MeasConfig {
                    include_location_info,
                }],
                // No measurement configuration, or the flag is not known: no claim either way.
                _ => vec![OtaMessage::Other],
            }
        }
        LteRrc::CapabilityEnquiry(_) => vec![OtaMessage::CapabilityEnquiry],
        LteRrc::SecurityModeCommand(algorithms) => vec![OtaMessage::SecurityModeCommand {
            cipher_alg: algorithms.ciphering,
            integrity_alg: algorithms.integrity,
        }],
        LteRrc::UeInformationRequest { .. } => vec![OtaMessage::UeInformationRequest],
        LteRrc::Other => vec![OtaMessage::Other],
    }
}

/// The network type and channel number of an LTE redirect target. A CDMA2000 target or an
/// extension target has the unknown network type.
pub fn lte_redirect(target: &RedirectTarget) -> (OtaNetType, Option<u32>) {
    match target {
        RedirectTarget::Eutra(arfcn) => (OtaNetType::Lte, Some(*arfcn)),
        RedirectTarget::Geran(carriers) => {
            (OtaNetType::Gsm, Some(u32::from(carriers.starting_arfcn)))
        }
        RedirectTarget::UtraFdd(arfcn) | RedirectTarget::UtraTdd(arfcn) => {
            (OtaNetType::Umts, Some(u32::from(*arfcn)))
        }
        RedirectTarget::Cdma2000 { arfcn } => (OtaNetType::Unknown, Some(u32::from(*arfcn))),
        RedirectTarget::Nr(arfcn) => (OtaNetType::Nr, Some(*arfcn)),
        RedirectTarget::Unknown => (OtaNetType::Unknown, None),
    }
}

/// The network type and channel number of an NR redirect target.
pub fn nr_redirect(target: NrRedirect) -> (OtaNetType, Option<u32>) {
    match target {
        NrRedirect::Nr(arfcn) => (OtaNetType::Nr, Some(arfcn)),
        NrRedirect::Eutra(arfcn) => (OtaNetType::Lte, Some(arfcn)),
        NrRedirect::Unknown => (OtaNetType::Unknown, None),
    }
}

fn nr_compact(body: &NrRrc) -> OtaMessage {
    match body {
        NrRrc::Release(release) => {
            let (redirect_net_type, redirect_arfcn) = match release.redirect {
                None => (None, None),
                Some(target) => {
                    let (net_type, arfcn) = nr_redirect(target);
                    (Some(net_type), arfcn)
                }
            };
            OtaMessage::ConnectionRelease {
                redirect_net_type,
                redirect_arfcn,
                idle_mobility_info: release.priorities.is_some(),
            }
        }
        NrRrc::SecurityModeCommand(algorithms) => OtaMessage::SecurityModeCommand {
            cipher_alg: algorithms.ciphering,
            integrity_alg: algorithms.integrity,
        },
        NrRrc::Other => OtaMessage::Other,
    }
}

fn nas_compact(message: &NasMessage) -> OtaMessage {
    match message.body {
        NasBody::IdentityRequest { identity_type } => OtaMessage::IdentityRequest { identity_type },
        NasBody::SecurityModeCommand {
            ciphering,
            integrity,
            ..
        } => OtaMessage::SecurityModeCommand {
            cipher_alg: Some(ciphering),
            integrity_alg: Some(integrity),
        },
        NasBody::Reject { procedure, cause } => OtaMessage::Reject {
            procedure: match procedure {
                NasReject::Attach => RejectProcedure::Attach,
                NasReject::TrackingAreaUpdate
                | NasReject::LocationUpdate
                | NasReject::RoutingAreaUpdate => RejectProcedure::AreaUpdate,
                NasReject::Service | NasReject::CmService => RejectProcedure::Service,
                NasReject::Registration => RejectProcedure::Registration,
            },
            cause,
        },
        NasBody::AuthenticationReject => OtaMessage::AuthenticationReject,
        NasBody::Other => OtaMessage::Other,
    }
}

fn rr_compact(message: &RrMessage) -> OtaMessage {
    match &message.body {
        // No ciphering is A5/0.
        RrBody::CipheringModeCommand { algorithm, .. } => OtaMessage::SecurityModeCommand {
            cipher_alg: Some(algorithm.unwrap_or(0)),
            integrity_alg: None,
        },
        RrBody::SystemInfo(_) | RrBody::Other => OtaMessage::Other,
    }
}

/// The family of a decoded NAS message, for callers that only hold a [`Decoded`].
pub fn nas_family(decoded: &Decoded) -> Option<NasFamily> {
    match &decoded.content {
        Content::Nas(message) => Some(message.family),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(
        log_code: u16,
        version: Option<u8>,
        channel: Option<u8>,
        payload: &[u8],
    ) -> LogPacketRecord {
        let mut record = LogPacketRecord::new(RecordTime::default());
        record.log_code = log_code;
        record.version = version;
        record.channel = channel;
        record.payload = payload.to_vec();
        record
    }

    #[test]
    fn routes_by_log_code() -> Result<(), OtaError> {
        // Version 2, PDU type 6: DL-DCCH. A plain release.
        let outcome = decode_log_packet(&packet(LTE_RRC, Some(2), Some(6), &[0x28, 0x02]))?;
        let Outcome::Decoded(decoded) = outcome else {
            return Err(OtaError::Malformed("not decoded"));
        };
        assert_eq!(decoded.name(), "RRCConnectionRelease");
        assert_eq!(decoded.direction, OtaDirection::Downlink);
        assert_eq!(decoded.protocol(), OtaProtocol::Rrc);
        // An unknown version is not read.
        let outcome = decode_log_packet(&packet(LTE_RRC, Some(99), Some(6), &[0x28, 0x02]))?;
        assert_eq!(outcome, Outcome::UnknownLayout);
        let outcome = decode_log_packet(&packet(LTE_RRC, None, None, &[0x28, 0x02]))?;
        assert_eq!(outcome, Outcome::UnknownLayout);
        let outcome = decode_log_packet(&packet(NR_RRC, None, None, &[0x10]))?;
        assert_eq!(outcome, Outcome::UnknownLayout);
        let outcome = decode_log_packet(&packet(0x1234, None, None, &[]))?;
        assert_eq!(outcome, Outcome::NotOta);
        // Uplink EMM.
        let outcome = decode_log_packet(&packet(LTE_NAS_OUT, Some(1), None, &[0x07, 0x5E]))?;
        let Outcome::Decoded(decoded) = outcome else {
            return Err(OtaError::Malformed("not decoded"));
        };
        assert_eq!(decoded.direction, OtaDirection::Uplink);
        assert_eq!(nas_family(&decoded), Some(NasFamily::Emm));
        Ok(())
    }

    #[test]
    fn records_for_a_release_and_a_cipher_mode() -> Result<(), OtaError> {
        let decoded = decode_pdu(GSM_RR, None, &[0x06, 0x35, 0x00])?;
        let records = decoded.to_records(RecordTime::default(), Some(1), &[0x06, 0x35, 0x00]);
        assert_eq!(records.len(), 1);
        let Some(record) = records.first() else {
            return Err(OtaError::Malformed("no record"));
        };
        assert_eq!(record.sub_id, Some(1));
        assert_eq!(record.net_type, OtaNetType::Gsm);
        assert_eq!(
            record.message,
            OtaMessage::SecurityModeCommand {
                cipher_alg: Some(0),
                integrity_alg: None,
            }
        );
        assert_eq!(record.pdu, vec![0x06, 0x35, 0x00]);
        Ok(())
    }
}
