//! NR RRC subset decoder (TS 38.331, unaligned PER).
//!
//! Decoded messages:
//!
//! - DL-DCCH: `RRCRelease` (redirect target and cell reselection priorities) and
//!   `SecurityModeCommand` (algorithms).
//! - DL-CCCH: the message name only, so that the caller can see `RRCSetup`.
//!
//! Every other message gives [`NrRrc::Other`] with its name.

use crate::OtaError;
use crate::bits::{Alternative, BitReader};

/// The logical channel of an NR RRC PDU.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NrChannel {
    /// Downlink CCCH.
    DlCcch,
    /// Downlink DCCH.
    DlDcch,
}

/// The highest NR-ARFCN.
const MAX_NR_ARFCN: u32 = 3_279_165;

/// The highest LTE EARFCN in NR RRC (`maxEARFCN2`).
const MAX_EARFCN2: u32 = 262_143;

/// The redirect target of an `RRCRelease`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NrRedirect {
    /// An NR-ARFCN.
    Nr(u32),
    /// An LTE EARFCN.
    Eutra(u32),
    /// An extension alternative that the decoder does not read.
    Unknown,
}

/// A frequency with a reselection priority.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NrFreqPriority {
    /// The channel number.
    pub carrier_freq: u32,
    /// The priority, 0 to 7.
    pub priority: u8,
}

/// The cell reselection priorities of an `RRCRelease`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct NrPriorities {
    /// LTE frequencies.
    pub eutra: Vec<NrFreqPriority>,
    /// NR frequencies.
    pub nr: Vec<NrFreqPriority>,
    /// The T320 value index: 0 = 5 min, 1 = 10, 2 = 20, 3 = 30, 4 = 60, 5 = 120, 6 = 180.
    pub t320: Option<u8>,
}

/// An `RRCRelease`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct NrRelease {
    /// The redirect target, when present.
    pub redirect: Option<NrRedirect>,
    /// The cell reselection priorities, when present and decoded.
    pub priorities: Option<NrPriorities>,
    /// True when the release sends the phone to RRC inactive (`suspendConfig`). `None` when
    /// the decoder stopped before that field.
    pub suspend: Option<bool>,
}

/// NR security algorithms. `None` for a spare or extension value, or an absent field.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct NrAlgorithms {
    /// The ciphering algorithm: 0 = NEA0, 1 = NEA1, 2 = NEA2, 3 = NEA3.
    pub ciphering: Option<u8>,
    /// The integrity algorithm: 0 = NIA0 to 3 = NIA3. `None` when the network sent none.
    pub integrity: Option<u8>,
}

/// The decoded content of an NR RRC message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum NrRrc {
    /// `RRCRelease`.
    Release(NrRelease),
    /// `SecurityModeCommand`.
    SecurityModeCommand(NrAlgorithms),
    /// A message that the subset does not extract.
    Other,
}

/// One decoded NR RRC message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NrRrcMessage {
    /// The logical channel.
    pub channel: NrChannel,
    /// The message index in the `c1` choice of its channel.
    pub message_type: u8,
    /// The message name in the standard.
    pub name: &'static str,
    /// The content.
    pub body: NrRrc,
}

/// Message names of the DL-DCCH `c1` choice.
const DL_DCCH_NAMES: [&str; 16] = [
    "RRCReconfiguration",
    "RRCResume",
    "RRCRelease",
    "RRCReestablishment",
    "SecurityModeCommand",
    "DLInformationTransfer",
    "UECapabilityEnquiry",
    "CounterCheck",
    "MobilityFromNRCommand",
    "DLDedicatedMessageSegment",
    "UEInformationRequest",
    "DLInformationTransferMRDC",
    "LoggedMeasurementConfiguration",
    "spare",
    "spare",
    "spare",
];

/// Message names of the DL-CCCH `c1` choice.
const DL_CCCH_NAMES: [&str; 4] = ["RRCReject", "RRCSetup", "spare", "spare"];

/// The index of `RRCSetup` in the DL-CCCH `c1` choice.
pub const RRC_SETUP: u8 = 1;

fn small(value: u32) -> u8 {
    u8::try_from(value).unwrap_or(u8::MAX)
}

fn name_of(names: &[&'static str], index: u32) -> &'static str {
    names
        .get(usize::try_from(index).unwrap_or(usize::MAX))
        .copied()
        .unwrap_or("spare")
}

/// Decodes one NR RRC PDU of `channel`.
pub fn decode(channel: NrChannel, pdu: &[u8]) -> Result<NrRrcMessage, OtaError> {
    if pdu.is_empty() {
        return Err(OtaError::Malformed("empty PDU"));
    }
    let mut r = BitReader::new(pdu);
    if r.choice(2)? == 1 {
        return Ok(NrRrcMessage {
            channel,
            message_type: 0,
            name: "messageClassExtension",
            body: NrRrc::Other,
        });
    }
    let (index, name, body) = match channel {
        NrChannel::DlCcch => {
            let index = r.choice(4)?;
            (index, name_of(&DL_CCCH_NAMES, index), NrRrc::Other)
        }
        NrChannel::DlDcch => {
            let index = r.choice(16)?;
            let body = match index {
                2 => release(&mut r)?,
                4 => security_mode_command(&mut r)?,
                _ => NrRrc::Other,
            };
            (index, name_of(&DL_DCCH_NAMES, index), body)
        }
    };
    Ok(NrRrcMessage {
        channel,
        message_type: small(index),
        name,
        body,
    })
}

/// Reads `rrc-TransactionIdentifier` and `criticalExtensions`. Returns false for
/// `criticalExtensionsFuture`.
fn current_version(r: &mut BitReader<'_>) -> Result<bool, OtaError> {
    r.uint(3)?;
    Ok(r.choice(2)? == 0)
}

fn release(r: &mut BitReader<'_>) -> Result<NrRrc, OtaError> {
    if !current_version(r)? {
        return Ok(NrRrc::Other);
    }
    let [
        has_redirect,
        has_priorities,
        has_suspend,
        _deprioritisation,
        _late,
        _non_critical,
    ] = r.presence::<6>()?;
    let mut message = NrRelease::default();
    if has_redirect {
        message.redirect = Some(redirect(r)?);
    }
    if has_priorities {
        match priorities(r) {
            Ok(priorities) => message.priorities = Some(priorities),
            // A field without a decoder: the redirect stays valid, the rest is unknown.
            Err(OtaError::Unsupported(_)) => return Ok(NrRrc::Release(message)),
            Err(error) => return Err(error),
        }
    }
    message.suspend = Some(has_suspend);
    Ok(NrRrc::Release(message))
}

/// `SSB-MTC`.
fn ssb_mtc(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    match r.choice(6)? {
        0 => r.uint(4)?,
        1 => r.uint(9)?,
        2 => r.uint(19)?,
        3 => r.uint(39)?,
        4 => r.uint(79)?,
        _ => r.uint(159)?,
    };
    r.enumerated(5)?; // duration
    Ok(())
}

/// `RedirectedCarrierInfo`.
fn redirect(r: &mut BitReader<'_>) -> Result<NrRedirect, OtaError> {
    let (alternative, _) = r.choice_ext_open(2)?;
    match alternative {
        Alternative::Root(0) => {
            // CarrierInfoNR
            let extended = r.bit()?;
            let [smtc] = r.presence::<1>()?;
            let carrier = r.uint(MAX_NR_ARFCN)?;
            r.enumerated(8)?; // ssbSubcarrierSpacing
            if smtc {
                ssb_mtc(r)?;
            }
            r.skip_extensions(extended)?;
            Ok(NrRedirect::Nr(carrier))
        }
        Alternative::Root(_) => {
            // RedirectedCarrierInfo-EUTRA
            let [cn_type] = r.presence::<1>()?;
            let carrier = r.uint(MAX_EARFCN2)?;
            if cn_type {
                r.enumerated(2)?;
            }
            Ok(NrRedirect::Eutra(carrier))
        }
        Alternative::Extension(_) => Ok(NrRedirect::Unknown),
    }
}

fn freq_priorities(r: &mut BitReader<'_>, max_freq: u32) -> Result<Vec<NrFreqPriority>, OtaError> {
    let count = r.size(1, 8)?;
    let mut list = Vec::with_capacity(count);
    for _ in 0..count {
        let [sub_priority] = r.presence::<1>()?;
        let carrier_freq = r.uint(max_freq)?;
        let priority = small(r.uint(7)?);
        if sub_priority {
            r.enumerated(4)?;
        }
        list.push(NrFreqPriority {
            carrier_freq,
            priority,
        });
    }
    Ok(list)
}

/// `CellReselectionPriorities`.
fn priorities(r: &mut BitReader<'_>) -> Result<NrPriorities, OtaError> {
    let extended = r.bit()?;
    let [eutra, nr, t320] = r.presence::<3>()?;
    let mut priorities = NrPriorities::default();
    if eutra {
        priorities.eutra = freq_priorities(r, MAX_EARFCN2)?;
    }
    if nr {
        priorities.nr = freq_priorities(r, MAX_NR_ARFCN)?;
    }
    if t320 {
        priorities.t320 = Some(small(r.enumerated(8)?));
    }
    r.skip_extensions(extended)?;
    Ok(priorities)
}

fn algorithm(value: Alternative) -> Option<u8> {
    match value {
        Alternative::Root(index) if index <= 3 => Some(small(index)),
        _ => None,
    }
}

fn security_mode_command(r: &mut BitReader<'_>) -> Result<NrRrc, OtaError> {
    if !current_version(r)? {
        return Ok(NrRrc::Other);
    }
    let [_late, _non_critical] = r.presence::<2>()?;
    r.bit()?; // SecurityConfigSMC extension bit
    r.bit()?; // SecurityAlgorithmConfig extension bit
    let [has_integrity] = r.presence::<1>()?;
    let ciphering = algorithm(r.enumerated_ext(8)?);
    let integrity = if has_integrity {
        algorithm(r.enumerated_ext(8)?)
    } else {
        None
    };
    Ok(NrRrc::SecurityModeCommand(NrAlgorithms {
        ciphering,
        integrity,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redirect_to_lte() -> Result<(), OtaError> {
        let message = decode(NrChannel::DlDcch, &[0x10, 0x81, 0x00, 0xA2, 0x80])?;
        assert_eq!(message.name, "RRCRelease");
        let NrRrc::Release(release) = message.body else {
            return Err(OtaError::Malformed("not a release"));
        };
        assert_eq!(release.redirect, Some(NrRedirect::Eutra(1300)));
        assert_eq!(release.priorities, None);
        assert_eq!(release.suspend, Some(false));
        Ok(())
    }

    #[test]
    fn security_mode_command_algorithms() -> Result<(), OtaError> {
        // c1, index 4, txn 0, current version; no late or non-critical extension; both
        // extension bits clear; integrity present; NEA0 (ext 0, 000); NIA2 (ext 0, 010).
        // Bits: 0 0100 00 0 | 00 0 0 1 000 | 0 0010 000 (the last 3 bits are padding).
        let message = decode(NrChannel::DlDcch, &[0x20, 0x08, 0x10])?;
        assert_eq!(
            message.body,
            NrRrc::SecurityModeCommand(NrAlgorithms {
                ciphering: Some(0),
                integrity: Some(2),
            })
        );
        Ok(())
    }

    #[test]
    fn setup_on_ccch_is_named() -> Result<(), OtaError> {
        // c1 0, index 01.
        let message = decode(NrChannel::DlCcch, &[0b0010_0000])?;
        assert_eq!(message.name, "RRCSetup");
        assert_eq!(message.message_type, RRC_SETUP);
        Ok(())
    }

    #[test]
    fn short_input_is_malformed() {
        assert!(decode(NrChannel::DlDcch, &[]).is_err());
        assert!(decode(NrChannel::DlDcch, &[0x10, 0x81]).is_err());
    }
}
