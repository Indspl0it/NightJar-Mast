//! LTE RRC subset decoder (TS 36.331, unaligned PER).
//!
//! Decoded messages:
//!
//! - BCCH-DL-SCH: `SystemInformationBlockType1` (PLMN, tracking area code, cell identity,
//!   barred state, scheduled SIBs) and `SystemInformation` with SIB6 (UTRA priorities) and SIB7
//!   (GERAN priorities). A `SystemInformation` that holds another root SIB before them stops
//!   there, because that SIB cannot be passed without its own decoder; the result then says
//!   that it is incomplete.
//! - DL-DCCH: `RRCConnectionRelease` (cause, redirect, idle-mode priorities, T320),
//!   `RRCConnectionReconfiguration` (`includeLocationInfo` of the report configurations),
//!   `UECapabilityEnquiry`, `SecurityModeCommand` and `UEInformationRequest`.
//!
//! Every other message gives [`LteRrc::Other`] with its name.

use crate::OtaError;
use crate::bits::{Alternative, BitReader};

/// The logical channel of an LTE RRC PDU.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LteChannel {
    /// BCCH on BCH (the master information block).
    BcchBch,
    /// BCCH on DL-SCH (system information).
    BcchDlSch,
    /// MCCH.
    Mcch,
    /// PCCH (paging).
    Pcch,
    /// Downlink CCCH.
    DlCcch,
    /// Downlink DCCH.
    DlDcch,
    /// Uplink CCCH.
    UlCcch,
    /// Uplink DCCH.
    UlDcch,
}

impl LteChannel {
    /// True for a channel from the network to the phone.
    pub fn is_downlink(self) -> bool {
        !matches!(self, Self::UlCcch | Self::UlDcch)
    }
}

/// The logical channel of the PDU type byte of an LTE RRC OTA log packet (`0xB0C0`).
///
/// The numbering changes with the packet version. The tables come from published
/// open-source DIAG decoders and are not checked against device data. `None` for a version
/// or type that the tables do not hold.
pub fn channel_for(version: u8, pdu_type: u8) -> Option<LteChannel> {
    use LteChannel::{BcchBch, BcchDlSch, DlCcch, DlDcch, Mcch, Pcch, UlCcch, UlDcch};
    let table: [(u8, LteChannel); 8] = match version {
        2 | 3 | 4 | 6 | 7 | 8 | 13 | 22 => [
            (1, BcchBch),
            (2, BcchDlSch),
            (3, Mcch),
            (4, Pcch),
            (5, DlCcch),
            (6, DlDcch),
            (7, UlCcch),
            (8, UlDcch),
        ],
        9 | 12 => [
            (8, BcchBch),
            (9, BcchDlSch),
            (10, Mcch),
            (11, Pcch),
            (12, DlCcch),
            (13, DlDcch),
            (14, UlCcch),
            (15, UlDcch),
        ],
        15 | 16 | 20 | 24 | 25 => [
            (1, BcchBch),
            (2, BcchDlSch),
            (4, Mcch),
            (5, Pcch),
            (6, DlCcch),
            (7, DlDcch),
            (8, UlCcch),
            (9, UlDcch),
        ],
        19 | 26 | 27 => [
            (1, BcchBch),
            (3, BcchDlSch),
            (6, Mcch),
            (7, Pcch),
            (8, DlCcch),
            (9, DlDcch),
            (10, UlCcch),
            (11, UlDcch),
        ],
        _ => return None,
    };
    table
        .into_iter()
        .find(|(code, _)| *code == pdu_type)
        .map(|(_, channel)| channel)
}

/// A PLMN identity.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Plmn {
    /// The three MCC digits. `None` when the entry takes the MCC of the entry before it.
    pub mcc: Option<[u8; 3]>,
    /// The two or three MNC digits.
    pub mnc: Vec<u8>,
}

impl Plmn {
    /// The text form `MCC-MNC`, for example `001-01`. `None` without an MCC.
    pub fn text(&self) -> Option<String> {
        let mcc = self.mcc?;
        let mut text: String = mcc
            .iter()
            .map(|d| char::from(b'0'.saturating_add(*d)))
            .collect();
        text.push('-');
        text.extend(self.mnc.iter().map(|d| char::from(b'0'.saturating_add(*d))));
        Some(text)
    }
}

/// System information block type 1.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Sib1 {
    /// The PLMN identities, at most 6.
    pub plmns: Vec<Plmn>,
    /// The tracking area code.
    pub tac: u16,
    /// The 28-bit cell identity.
    pub cell_identity: u32,
    /// True when the cell is barred.
    pub cell_barred: bool,
    /// The SIB numbers that the scheduling information names, in order. SIB types that the
    /// table does not know are left out.
    pub scheduled_sibs: Vec<u8>,
    /// The system information value tag.
    pub value_tag: u8,
}

/// The GERAN band of an ARFCN.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GeranBand {
    /// DCS 1800.
    Dcs1800,
    /// PCS 1900.
    Pcs1900,
}

/// A set of GERAN carriers (`CarrierFreqsGERAN`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GeranCarriers {
    /// The first ARFCN.
    pub starting_arfcn: u16,
    /// The band of the ARFCNs.
    pub band: GeranBand,
    /// The explicit list of the following ARFCNs. Empty for the other forms.
    pub following: Vec<u16>,
}

/// A UTRA frequency with its reselection priority.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct UtraPriority {
    /// The UARFCN.
    pub carrier_freq: u16,
    /// The priority, 0 to 7. `None` when the network sent none.
    pub priority: Option<u8>,
}

/// A GERAN carrier set with its reselection priority.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GeranPriority {
    /// The carriers.
    pub carriers: GeranCarriers,
    /// The priority, 0 to 7. `None` when the network sent none.
    pub priority: Option<u8>,
}

/// System information block type 6 (UTRA reselection).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Sib6 {
    /// The UTRA FDD frequencies.
    pub fdd: Vec<UtraPriority>,
    /// The UTRA TDD frequencies.
    pub tdd: Vec<UtraPriority>,
}

/// System information block type 7 (GERAN reselection).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Sib7 {
    /// The GERAN carrier sets.
    pub geran: Vec<GeranPriority>,
}

/// A `SystemInformation` message.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SystemInformation {
    /// SIB6, when the message holds it.
    pub sib6: Option<Sib6>,
    /// SIB7, when the message holds it.
    pub sib7: Option<Sib7>,
    /// The numbers of the other SIBs in the message, in order.
    pub other_sibs: Vec<u8>,
    /// False when the decoder stopped before the end of the SIB list.
    pub complete: bool,
}

/// The release cause of an `RRCConnectionRelease`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReleaseCause {
    /// `loadBalancingTAUrequired`.
    LoadBalancingTauRequired,
    /// `other`.
    Other,
    /// `cs-FallbackHighPriority`.
    CsFallbackHighPriority,
    /// `rrc-Suspend`.
    RrcSuspend,
}

impl ReleaseCause {
    /// The value number in the standard.
    pub fn value(self) -> u32 {
        match self {
            Self::LoadBalancingTauRequired => 0,
            Self::Other => 1,
            Self::CsFallbackHighPriority => 2,
            Self::RrcSuspend => 3,
        }
    }
}

/// The redirect target of an `RRCConnectionRelease`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RedirectTarget {
    /// An LTE EARFCN.
    Eutra(u32),
    /// GERAN carriers.
    Geran(GeranCarriers),
    /// A UTRA FDD UARFCN.
    UtraFdd(u16),
    /// A UTRA TDD UARFCN.
    UtraTdd(u16),
    /// A CDMA2000 carrier.
    Cdma2000 {
        /// The ARFCN.
        arfcn: u16,
    },
    /// An NR-ARFCN.
    Nr(u32),
    /// An extension alternative that the decoder does not read.
    Unknown,
}

/// A frequency with a priority, from the idle-mode mobility control information.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FreqPriority {
    /// The channel number.
    pub carrier_freq: u32,
    /// The priority, 0 to 7.
    pub priority: u8,
}

/// The idle-mode mobility control information of an `RRCConnectionRelease`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct IdlePriorities {
    /// LTE frequencies.
    pub eutra: Vec<FreqPriority>,
    /// GERAN carrier sets. The priority is always present here.
    pub geran: Vec<GeranPriority>,
    /// UTRA FDD frequencies.
    pub utra_fdd: Vec<FreqPriority>,
    /// UTRA TDD frequencies.
    pub utra_tdd: Vec<FreqPriority>,
    /// Number of CDMA2000 HRPD and 1xRTT band class entries.
    pub cdma2000_entries: usize,
    /// The T320 value index: 0 = 5 min, 1 = 10, 2 = 20, 3 = 30, 4 = 60, 5 = 120, 6 = 180.
    pub t320: Option<u8>,
}

/// An `RRCConnectionRelease`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConnectionRelease {
    /// The release cause.
    pub cause: ReleaseCause,
    /// The redirect target, when present.
    pub redirect: Option<RedirectTarget>,
    /// The idle-mode priorities, when present.
    pub idle: Option<IdlePriorities>,
}

/// An `RRCConnectionReconfiguration`.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Reconfiguration {
    /// True when the message holds a measurement configuration.
    pub has_meas_config: bool,
    /// True when a report configuration asks for location information. `None` when the
    /// message has no measurement configuration, or when the decoder could not reach the
    /// report configurations.
    pub include_location_info: Option<bool>,
}

/// A radio access technology in a UE capability request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CapabilityNetType {
    /// `eutra`.
    Eutra,
    /// `utra`.
    Utra,
    /// `geran-cs`.
    GeranCs,
    /// `geran-ps`.
    GeranPs,
    /// `cdma2000-1XRTT`.
    Cdma2000OneXRtt,
    /// `nr`.
    Nr,
    /// `eutra-nr`.
    EutraNr,
    /// A spare or extension value.
    Other,
}

impl CapabilityNetType {
    /// The name in the standard.
    pub fn name(self) -> &'static str {
        match self {
            Self::Eutra => "eutra",
            Self::Utra => "utra",
            Self::GeranCs => "geran-cs",
            Self::GeranPs => "geran-ps",
            Self::Cdma2000OneXRtt => "cdma2000-1XRTT",
            Self::Nr => "nr",
            Self::EutraNr => "eutra-nr",
            Self::Other => "other",
        }
    }
}

/// A pair of security algorithm numbers. `None` for a spare or extension value.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Algorithms {
    /// The ciphering algorithm: 0 = EEA0, 1 = EEA1, 2 = EEA2, 3 = EEA3.
    pub ciphering: Option<u8>,
    /// The integrity algorithm: 0 = EIA0, 1 = EIA1, 2 = EIA2, 3 = EIA3.
    pub integrity: Option<u8>,
}

/// The decoded content of an LTE RRC message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LteRrc {
    /// `SystemInformationBlockType1`.
    Sib1(Sib1),
    /// `SystemInformation`.
    SystemInformation(SystemInformation),
    /// `RRCConnectionRelease`.
    ConnectionRelease(ConnectionRelease),
    /// `RRCConnectionReconfiguration`.
    Reconfiguration(Reconfiguration),
    /// `UECapabilityEnquiry` with the requested access technologies.
    CapabilityEnquiry(Vec<CapabilityNetType>),
    /// `SecurityModeCommand`.
    SecurityModeCommand(Algorithms),
    /// `UEInformationRequest`.
    UeInformationRequest {
        /// `rach-ReportReq`.
        rach_report: bool,
        /// `rlf-ReportReq`.
        rlf_report: bool,
    },
    /// A message that the subset does not extract, or a critical extension that the decoder
    /// does not read.
    Other,
}

/// One decoded LTE RRC message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LteRrcMessage {
    /// The logical channel.
    pub channel: LteChannel,
    /// The message index in the `c1` choice of its channel.
    pub message_type: u8,
    /// The message name in the standard.
    pub name: &'static str,
    /// The content.
    pub body: LteRrc,
}

/// Message names of the DL-DCCH `c1` choice.
const DL_DCCH_NAMES: [&str; 16] = [
    "CSFBParametersResponseCDMA2000",
    "DLInformationTransfer",
    "HandoverFromEUTRAPreparationRequest",
    "MobilityFromEUTRACommand",
    "RRCConnectionReconfiguration",
    "RRCConnectionRelease",
    "SecurityModeCommand",
    "UECapabilityEnquiry",
    "CounterCheck",
    "UEInformationRequest",
    "LoggedMeasurementConfiguration",
    "RNReconfiguration",
    "RRCConnectionResume",
    "spare",
    "spare",
    "spare",
];

/// Message names of the DL-CCCH `c1` choice.
const DL_CCCH_NAMES: [&str; 4] = [
    "RRCConnectionReestablishment",
    "RRCConnectionReestablishmentReject",
    "RRCConnectionReject",
    "RRCConnectionSetup",
];

/// The index of `RRCConnectionSetup` in the DL-CCCH `c1` choice.
pub const RRC_CONNECTION_SETUP: u8 = 3;

/// The index of `SecurityModeCommand` in the DL-DCCH `c1` choice.
pub const SECURITY_MODE_COMMAND: u8 = 6;

/// Decodes one LTE RRC PDU of `channel`. BCCH-DL-SCH and DL-DCCH messages are decoded as
/// listed in the module text. A DL-CCCH message gives its name only. A PDU on another channel
/// is not read and gives [`LteRrc::Other`].
pub fn decode(channel: LteChannel, pdu: &[u8]) -> Result<LteRrcMessage, OtaError> {
    if pdu.is_empty() {
        return Err(OtaError::Malformed("empty PDU"));
    }
    let mut r = BitReader::new(pdu);
    let message = |message_type: u8, name: &'static str, body: LteRrc| LteRrcMessage {
        channel,
        message_type,
        name,
        body,
    };
    match channel {
        LteChannel::BcchDlSch => {
            if r.choice(2)? == 1 {
                return Ok(message(0, "messageClassExtension", LteRrc::Other));
            }
            if r.choice(2)? == 0 {
                let si = system_information(&mut r)?;
                Ok(message(
                    0,
                    "SystemInformation",
                    LteRrc::SystemInformation(si),
                ))
            } else {
                let sib1 = sib1(&mut r)?;
                Ok(message(
                    1,
                    "SystemInformationBlockType1",
                    LteRrc::Sib1(sib1),
                ))
            }
        }
        LteChannel::DlDcch => {
            if r.choice(2)? == 1 {
                return Ok(message(0, "messageClassExtension", LteRrc::Other));
            }
            let index = r.choice(16)?;
            let message_type = u8::try_from(index).unwrap_or(u8::MAX);
            let name = DL_DCCH_NAMES
                .get(usize::try_from(index).unwrap_or(usize::MAX))
                .copied()
                .unwrap_or("spare");
            let body = match index {
                4 => reconfiguration(&mut r)?,
                5 => connection_release(&mut r)?,
                6 => security_mode_command(&mut r)?,
                7 => capability_enquiry(&mut r)?,
                9 => ue_information_request(&mut r)?,
                _ => LteRrc::Other,
            };
            Ok(message(message_type, name, body))
        }
        LteChannel::DlCcch => {
            if r.choice(2)? == 1 {
                return Ok(message(0, "messageClassExtension", LteRrc::Other));
            }
            let index = r.choice(4)?;
            let name = DL_CCCH_NAMES
                .get(usize::try_from(index).unwrap_or(usize::MAX))
                .copied()
                .unwrap_or("spare");
            Ok(message(small(index), name, LteRrc::Other))
        }
        _ => Ok(message(0, "not decoded on this channel", LteRrc::Other)),
    }
}

// ---------------------------------------------------------------------------------------------
// Shared structures
// ---------------------------------------------------------------------------------------------

fn small(value: u32) -> u8 {
    u8::try_from(value).unwrap_or(u8::MAX)
}

fn digit(r: &mut BitReader<'_>) -> Result<u8, OtaError> {
    r.uint(9).map(small)
}

fn plmn(r: &mut BitReader<'_>) -> Result<Plmn, OtaError> {
    let [has_mcc] = r.presence::<1>()?;
    let mcc = if has_mcc {
        Some([digit(r)?, digit(r)?, digit(r)?])
    } else {
        None
    };
    let digits = r.size(2, 3)?;
    let mut mnc = Vec::with_capacity(digits);
    for _ in 0..digits {
        mnc.push(digit(r)?);
    }
    Ok(Plmn { mcc, mnc })
}

/// `CarrierFreqsGERAN`.
fn geran_carriers(r: &mut BitReader<'_>) -> Result<GeranCarriers, OtaError> {
    let starting_arfcn = u16::try_from(r.uint(1023)?).unwrap_or(u16::MAX);
    let band = if r.enumerated(2)? == 0 {
        GeranBand::Dcs1800
    } else {
        GeranBand::Pcs1900
    };
    let mut following = Vec::new();
    match r.choice(3)? {
        0 => {
            let count = r.size(0, 31)?;
            for _ in 0..count {
                following.push(u16::try_from(r.uint(1023)?).unwrap_or(u16::MAX));
            }
        }
        1 => {
            r.int(1, 8)?;
            r.uint(31)?;
        }
        _ => r.skip_octets(1, 16)?,
    }
    Ok(GeranCarriers {
        starting_arfcn,
        band,
        following,
    })
}

fn priority(r: &mut BitReader<'_>) -> Result<u8, OtaError> {
    r.uint(7).map(small)
}

/// `SpeedStateScaleFactors`: two 4-value enumerations.
fn speed_state_scale_factors(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    r.enumerated(4)?;
    r.enumerated(4)?;
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// BCCH-DL-SCH
// ---------------------------------------------------------------------------------------------

/// The SIB numbers of the root values of `SIB-Type`, then of its extension values.
const SIB_TYPE_ROOT_FIRST: u32 = 3;
const SIB_TYPE_EXTENSIONS: [u8; 6] = [19, 20, 21, 24, 25, 26];

fn sib1(r: &mut BitReader<'_>) -> Result<Sib1, OtaError> {
    let [p_max, tdd, _non_critical] = r.presence::<3>()?;
    // cellAccessRelatedInfo
    let [csg_identity] = r.presence::<1>()?;
    let count = r.size(1, 6)?;
    let mut plmns = Vec::with_capacity(count);
    for _ in 0..count {
        plmns.push(plmn(r)?);
        r.enumerated(2)?; // cellReservedForOperatorUse
    }
    let tac = u16::try_from(r.bits(16)?).unwrap_or(u16::MAX);
    let cell_identity = r.bits(28)?;
    let cell_barred = r.enumerated(2)? == 0;
    r.enumerated(2)?; // intraFreqReselection
    r.bit()?; // csg-Indication
    if csg_identity {
        r.skip(27)?;
    }
    // cellSelectionInfo
    let [rx_lev_min_offset] = r.presence::<1>()?;
    r.int(-70, -22)?;
    if rx_lev_min_offset {
        r.int(1, 8)?;
    }
    if p_max {
        r.int(-30, 33)?;
    }
    r.int(1, 64)?; // freqBandIndicator
    let mut scheduled_sibs = Vec::new();
    let messages = r.size(1, 32)?;
    for _ in 0..messages {
        r.enumerated(7)?; // si-Periodicity
        let sibs = r.size(0, 31)?;
        for _ in 0..sibs {
            match r.enumerated_ext(16)? {
                Alternative::Root(index) => {
                    scheduled_sibs.push(small(index.saturating_add(SIB_TYPE_ROOT_FIRST)));
                }
                Alternative::Extension(index) => {
                    let at = usize::try_from(index).unwrap_or(usize::MAX);
                    if let Some(sib) = SIB_TYPE_EXTENSIONS.get(at) {
                        scheduled_sibs.push(*sib);
                    }
                }
            }
        }
    }
    if tdd {
        r.enumerated(7)?; // subframeAssignment
        r.enumerated(9)?; // specialSubframePatterns
    }
    r.enumerated(7)?; // si-WindowLength
    let value_tag = small(r.uint(31)?);
    Ok(Sib1 {
        plmns,
        tac,
        cell_identity,
        cell_barred,
        scheduled_sibs,
        value_tag,
    })
}

/// The SIB numbers of the extension alternatives of the `sib-TypeAndInfo` item choice.
const SI_EXTENSION_SIBS: [u8; 13] = [12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 24, 25, 26];

fn system_information(r: &mut BitReader<'_>) -> Result<SystemInformation, OtaError> {
    let mut si = SystemInformation::default();
    if r.choice(2)? == 1 {
        // criticalExtensionsFuture
        return Ok(si);
    }
    let [_non_critical] = r.presence::<1>()?;
    let count = r.size(1, 32)?;
    for _ in 0..count {
        match r.choice_ext(10)? {
            Alternative::Root(4) => si.sib6 = Some(sib6(r)?),
            Alternative::Root(5) => si.sib7 = Some(sib7(r)?),
            Alternative::Root(index) => {
                // SIB2 to SIB11 other than SIB6 and SIB7: no decoder, so the list stops here.
                si.other_sibs.push(small(index.saturating_add(2)));
                return Ok(si);
            }
            Alternative::Extension(index) => {
                // sib12 and later were open types and are passed. An extension past the table
                // is listed as 0.
                let at = usize::try_from(index).unwrap_or(usize::MAX);
                si.other_sibs
                    .push(SI_EXTENSION_SIBS.get(at).copied().unwrap_or(0));
            }
        }
    }
    si.complete = true;
    Ok(si)
}

fn utra_fdd(r: &mut BitReader<'_>) -> Result<UtraPriority, OtaError> {
    let extended = r.bit()?;
    let [has_priority] = r.presence::<1>()?;
    let carrier_freq = u16::try_from(r.uint(16383)?).unwrap_or(u16::MAX);
    let priority = if has_priority {
        Some(priority(r)?)
    } else {
        None
    };
    r.uint(31)?; // threshX-High
    r.uint(31)?; // threshX-Low
    r.int(-60, -13)?; // q-RxLevMin
    r.int(-50, 33)?; // p-MaxUTRA
    r.int(-24, 0)?; // q-QualMin
    r.skip_extensions(extended)?;
    Ok(UtraPriority {
        carrier_freq,
        priority,
    })
}

fn utra_tdd(r: &mut BitReader<'_>) -> Result<UtraPriority, OtaError> {
    let extended = r.bit()?;
    let [has_priority] = r.presence::<1>()?;
    let carrier_freq = u16::try_from(r.uint(16383)?).unwrap_or(u16::MAX);
    let priority = if has_priority {
        Some(priority(r)?)
    } else {
        None
    };
    r.uint(31)?; // threshX-High
    r.uint(31)?; // threshX-Low
    r.int(-60, -13)?; // q-RxLevMin
    r.int(-50, 33)?; // p-MaxUTRA
    r.skip_extensions(extended)?;
    Ok(UtraPriority {
        carrier_freq,
        priority,
    })
}

fn sib6(r: &mut BitReader<'_>) -> Result<Sib6, OtaError> {
    let extended = r.bit()?;
    let [fdd, tdd, scale] = r.presence::<3>()?;
    let mut sib = Sib6::default();
    if fdd {
        let count = r.size(1, 16)?;
        for _ in 0..count {
            sib.fdd.push(utra_fdd(r)?);
        }
    }
    if tdd {
        let count = r.size(1, 16)?;
        for _ in 0..count {
            sib.tdd.push(utra_tdd(r)?);
        }
    }
    r.uint(7)?; // t-ReselectionUTRA
    if scale {
        speed_state_scale_factors(r)?;
    }
    r.skip_extensions(extended)?;
    Ok(sib)
}

/// `CarrierFreqsInfoGERAN`.
fn geran_info(r: &mut BitReader<'_>) -> Result<GeranPriority, OtaError> {
    let extended = r.bit()?;
    let carriers = geran_carriers(r)?;
    // commonInfo
    let [has_priority, p_max] = r.presence::<2>()?;
    let priority = if has_priority {
        Some(priority(r)?)
    } else {
        None
    };
    r.skip(8)?; // ncc-Permitted
    r.uint(45)?; // q-RxLevMin
    if p_max {
        r.uint(39)?;
    }
    r.uint(31)?; // threshX-High
    r.uint(31)?; // threshX-Low
    r.skip_extensions(extended)?;
    Ok(GeranPriority { carriers, priority })
}

fn sib7(r: &mut BitReader<'_>) -> Result<Sib7, OtaError> {
    let extended = r.bit()?;
    let [scale, list] = r.presence::<2>()?;
    let mut sib = Sib7::default();
    r.uint(7)?; // t-ReselectionGERAN
    if scale {
        speed_state_scale_factors(r)?;
    }
    if list {
        let count = r.size(1, 16)?;
        for _ in 0..count {
            sib.geran.push(geran_info(r)?);
        }
    }
    r.skip_extensions(extended)?;
    Ok(sib)
}

// ---------------------------------------------------------------------------------------------
// DL-DCCH
// ---------------------------------------------------------------------------------------------

/// Reads `rrc-TransactionIdentifier` and the `criticalExtensions` choices. Returns false for
/// `criticalExtensionsFuture` or a spare, whose content the decoder does not read.
fn r8_body(r: &mut BitReader<'_>, c1_alternatives: u32) -> Result<bool, OtaError> {
    r.uint(3)?; // rrc-TransactionIdentifier
    if r.choice(2)? == 1 {
        return Ok(false);
    }
    Ok(r.choice(c1_alternatives)? == 0)
}

fn connection_release(r: &mut BitReader<'_>) -> Result<LteRrc, OtaError> {
    if !r8_body(r, 4)? {
        return Ok(LteRrc::Other);
    }
    let [has_redirect, has_idle, _non_critical] = r.presence::<3>()?;
    let cause = match r.enumerated(4)? {
        0 => ReleaseCause::LoadBalancingTauRequired,
        1 => ReleaseCause::Other,
        2 => ReleaseCause::CsFallbackHighPriority,
        _ => ReleaseCause::RrcSuspend,
    };
    let redirect = if has_redirect {
        Some(redirect_target(r)?)
    } else {
        None
    };
    let idle = if has_idle {
        Some(idle_priorities(r)?)
    } else {
        None
    };
    Ok(LteRrc::ConnectionRelease(ConnectionRelease {
        cause,
        redirect,
        idle,
    }))
}

/// `BandclassCDMA2000`: 32 root values and an extension marker.
fn band_class(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    r.enumerated_ext(32).map(|_| ())
}

/// `RedirectedCarrierInfo`.
fn redirect_target(r: &mut BitReader<'_>) -> Result<RedirectTarget, OtaError> {
    let (alternative, value) = r.choice_ext_open(6)?;
    let target = match (alternative, value) {
        (Alternative::Root(0), _) => RedirectTarget::Eutra(r.uint(65535)?),
        (Alternative::Root(1), _) => RedirectTarget::Geran(geran_carriers(r)?),
        (Alternative::Root(2), _) => {
            RedirectTarget::UtraFdd(u16::try_from(r.uint(16383)?).unwrap_or(u16::MAX))
        }
        (Alternative::Root(3), _) => {
            RedirectTarget::UtraTdd(u16::try_from(r.uint(16383)?).unwrap_or(u16::MAX))
        }
        (Alternative::Root(_), _) => {
            // cdma2000-HRPD or cdma2000-1xRTT: CarrierFreqCDMA2000.
            band_class(r)?;
            let arfcn = u16::try_from(r.uint(2047)?).unwrap_or(u16::MAX);
            RedirectTarget::Cdma2000 { arfcn }
        }
        (Alternative::Extension(1), Some(mut inner)) => {
            // nr-r15: CarrierInfoNR-r15.
            inner.bit()?; // extension bit
            inner.presence::<1>()?; // smtc-r15
            RedirectTarget::Nr(inner.uint(3_279_165)?)
        }
        (Alternative::Extension(_), _) => RedirectTarget::Unknown,
    };
    Ok(target)
}

fn freq_priorities(
    r: &mut BitReader<'_>,
    max_count: u32,
    max_freq: u32,
) -> Result<Vec<FreqPriority>, OtaError> {
    let count = r.size(1, max_count)?;
    let mut list = Vec::with_capacity(count);
    for _ in 0..count {
        let carrier_freq = r.uint(max_freq)?;
        list.push(FreqPriority {
            carrier_freq,
            priority: priority(r)?,
        });
    }
    Ok(list)
}

/// `IdleModeMobilityControlInfo`.
fn idle_priorities(r: &mut BitReader<'_>) -> Result<IdlePriorities, OtaError> {
    let extended = r.bit()?;
    let [eutra, geran, fdd, tdd, hrpd, one_x, t320] = r.presence::<7>()?;
    let mut idle = IdlePriorities::default();
    if eutra {
        idle.eutra = freq_priorities(r, 8, 65535)?;
    }
    if geran {
        let count = r.size(1, 16)?;
        for _ in 0..count {
            let carriers = geran_carriers(r)?;
            idle.geran.push(GeranPriority {
                carriers,
                priority: Some(priority(r)?),
            });
        }
    }
    if fdd {
        idle.utra_fdd = freq_priorities(r, 16, 16383)?;
    }
    if tdd {
        idle.utra_tdd = freq_priorities(r, 16, 16383)?;
    }
    for present in [hrpd, one_x] {
        if present {
            let count = r.size(1, 32)?;
            for _ in 0..count {
                band_class(r)?;
                priority(r)?;
            }
            idle.cdma2000_entries = idle.cdma2000_entries.saturating_add(count);
        }
    }
    if t320 {
        idle.t320 = Some(small(r.enumerated(8)?));
    }
    r.skip_extensions(extended)?;
    Ok(idle)
}

fn reconfiguration(r: &mut BitReader<'_>) -> Result<LteRrc, OtaError> {
    if !r8_body(r, 8)? {
        return Ok(LteRrc::Other);
    }
    let [meas, _mobility, _nas, _radio, _security, _non_critical] = r.presence::<6>()?;
    if !meas {
        return Ok(LteRrc::Reconfiguration(Reconfiguration::default()));
    }
    let include_location_info = match meas_config(r) {
        Ok(include) => Some(include),
        // A structure without a decoder before the report configurations: the flag stays
        // unknown, and the rest of the message is still a reconfiguration.
        Err(OtaError::Unsupported(_)) => None,
        Err(error) => return Err(error),
    };
    Ok(LteRrc::Reconfiguration(Reconfiguration {
        has_meas_config: true,
        include_location_info,
    }))
}

fn id_list(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    let count = r.size(1, 32)?;
    for _ in 0..count {
        r.int(1, 32)?;
    }
    Ok(())
}

/// `MeasConfig`, up to and including the report configurations. Returns true when one of
/// them asks for location information.
fn meas_config(r: &mut BitReader<'_>) -> Result<bool, OtaError> {
    r.bit()?; // extension bit: the additions come after the fields read here
    let present = r.presence::<11>()?;
    let [object_remove, object_add, report_remove, report_add, ..] = present;
    if object_remove {
        id_list(r)?;
    }
    if object_add {
        let count = r.size(1, 32)?;
        for _ in 0..count {
            meas_object(r)?;
        }
    }
    if report_remove {
        id_list(r)?;
    }
    let mut include = false;
    if report_add {
        let count = r.size(1, 32)?;
        for _ in 0..count {
            r.int(1, 32)?; // reportConfigId
            let asks = if r.choice(2)? == 0 {
                report_config_eutra(r)?
            } else {
                report_config_other_network(r)?
            };
            include = include || asks;
        }
    }
    Ok(include)
}

fn meas_object(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    r.int(1, 32)?; // measObjectId
    match r.choice_ext(4)? {
        Alternative::Root(0) => meas_object_eutra(r),
        Alternative::Root(1) => meas_object_utra(r),
        Alternative::Root(2) => meas_object_geran(r),
        Alternative::Root(_) => Err(OtaError::Unsupported("CDMA2000 measurement object")),
        Alternative::Extension(_) => Ok(()),
    }
}

fn meas_object_eutra(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    let extended = r.bit()?;
    let [
        offset,
        cells_remove,
        cells_add,
        black_remove,
        black_add,
        cgi,
    ] = r.presence::<6>()?;
    r.uint(65535)?; // carrierFreq
    r.enumerated(6)?; // allowedMeasBandwidth
    r.bit()?; // presenceAntennaPort1
    r.skip(2)?; // neighCellConfig
    if offset {
        r.enumerated(31)?;
    }
    if cells_remove {
        id_list(r)?;
    }
    if cells_add {
        let count = r.size(1, 32)?;
        for _ in 0..count {
            r.int(1, 32)?; // cellIndex
            r.uint(503)?; // physCellId
            r.enumerated(31)?; // cellIndividualOffset
        }
    }
    if black_remove {
        id_list(r)?;
    }
    if black_add {
        let count = r.size(1, 32)?;
        for _ in 0..count {
            r.int(1, 32)?; // cellIndex
            let [range] = r.presence::<1>()?;
            r.uint(503)?; // start
            if range {
                r.enumerated(16)?;
            }
        }
    }
    if cgi {
        r.uint(503)?;
    }
    r.skip_extensions(extended)
}

fn meas_object_utra(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    let extended = r.bit()?;
    let [offset, cells_remove, cells_add, cgi] = r.presence::<4>()?;
    r.uint(16383)?; // carrierFreq
    if offset {
        r.int(-15, 15)?;
    }
    if cells_remove {
        id_list(r)?;
    }
    if cells_add {
        let fdd = r.choice(2)? == 0;
        let count = r.size(1, 32)?;
        for _ in 0..count {
            r.int(1, 32)?; // cellIndex
            r.uint(if fdd { 511 } else { 127 })?; // physCellId
        }
    }
    if cgi {
        let fdd = r.choice(2)? == 0;
        r.uint(if fdd { 511 } else { 127 })?;
    }
    r.skip_extensions(extended)
}

fn meas_object_geran(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    let extended = r.bit()?;
    let [offset, ncc, cgi] = r.presence::<3>()?;
    geran_carriers(r)?;
    if offset {
        r.int(-15, 15)?;
    }
    if ncc {
        r.skip(8)?;
    }
    if cgi {
        r.skip(6)?; // networkColourCode and baseStationColourCode
    }
    r.skip_extensions(extended)
}

/// `ThresholdEUTRA`.
fn threshold_eutra(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    if r.choice(2)? == 0 {
        r.uint(97)?;
    } else {
        r.uint(34)?;
    }
    Ok(())
}

/// `ReportConfigEUTRA`. Returns `includeLocationInfo-r10` (extension group 2).
fn report_config_eutra(r: &mut BitReader<'_>) -> Result<bool, OtaError> {
    let extended = r.bit()?;
    if r.choice(2)? == 0 {
        // event
        match r.choice_ext(5)? {
            Alternative::Root(2) => {
                r.int(-30, 30)?; // a3-Offset
                r.bit()?; // reportOnLeave
            }
            Alternative::Root(4) => {
                threshold_eutra(r)?;
                threshold_eutra(r)?;
            }
            Alternative::Root(_) => threshold_eutra(r)?,
            Alternative::Extension(_) => {}
        }
        r.uint(30)?; // hysteresis
        r.enumerated(16)?; // timeToTrigger
    } else {
        r.enumerated(2)?; // purpose
    }
    r.enumerated(2)?; // triggerQuantity
    r.enumerated(2)?; // reportQuantity
    r.int(1, 8)?; // maxReportCells
    r.enumerated(16)?; // reportInterval
    r.enumerated(8)?; // reportAmount
    let mut include = false;
    if extended {
        for (index, mut group) in r.extensions()? {
            if index == 1 {
                let [location, _neighbours] = group.presence::<2>()?;
                include = location;
            }
        }
    }
    Ok(include)
}

/// `ThresholdUTRA`, `ThresholdGERAN` or `ThresholdCDMA2000`, by the choice index.
fn threshold_other_network(r: &mut BitReader<'_>) -> Result<(), OtaError> {
    match r.choice(3)? {
        0 => {
            if r.choice(2)? == 0 {
                r.int(-5, 91)?;
            } else {
                r.uint(49)?;
            }
        }
        _ => {
            r.uint(63)?;
        }
    }
    Ok(())
}

/// The report configuration for other network types. Returns `includeLocationInfo-r11`
/// (extension group 3).
fn report_config_other_network(r: &mut BitReader<'_>) -> Result<bool, OtaError> {
    let extended = r.bit()?;
    if r.choice(2)? == 0 {
        // event
        match r.choice_ext(2)? {
            Alternative::Root(0) => threshold_other_network(r)?,
            Alternative::Root(_) => {
                threshold_eutra(r)?;
                threshold_other_network(r)?;
            }
            Alternative::Extension(_) => {}
        }
        r.uint(30)?; // hysteresis
        r.enumerated(16)?; // timeToTrigger
    } else {
        r.enumerated(3)?; // purpose
    }
    r.int(1, 8)?; // maxReportCells
    r.enumerated(16)?; // reportInterval
    r.enumerated(8)?; // reportAmount
    let mut include = false;
    if extended {
        for (index, mut group) in r.extensions()? {
            if index == 2 {
                let [present] = group.presence::<1>()?;
                if present {
                    include = group.bit()?;
                }
            }
        }
    }
    Ok(include)
}

fn capability_enquiry(r: &mut BitReader<'_>) -> Result<LteRrc, OtaError> {
    if !r8_body(r, 4)? {
        return Ok(LteRrc::Other);
    }
    let [_non_critical] = r.presence::<1>()?;
    let count = r.size(1, 8)?;
    let mut requested = Vec::with_capacity(count);
    for _ in 0..count {
        let net_type = match r.enumerated_ext(8)? {
            Alternative::Root(0) => CapabilityNetType::Eutra,
            Alternative::Root(1) => CapabilityNetType::Utra,
            Alternative::Root(2) => CapabilityNetType::GeranCs,
            Alternative::Root(3) => CapabilityNetType::GeranPs,
            Alternative::Root(4) => CapabilityNetType::Cdma2000OneXRtt,
            Alternative::Root(5) => CapabilityNetType::Nr,
            Alternative::Root(6) => CapabilityNetType::EutraNr,
            _ => CapabilityNetType::Other,
        };
        requested.push(net_type);
    }
    Ok(LteRrc::CapabilityEnquiry(requested))
}

/// An algorithm number of the root values 0 to 3. Spare and extension values give `None`.
fn algorithm(value: Alternative) -> Option<u8> {
    match value {
        Alternative::Root(index) if index <= 3 => Some(small(index)),
        _ => None,
    }
}

fn security_mode_command(r: &mut BitReader<'_>) -> Result<LteRrc, OtaError> {
    if !r8_body(r, 4)? {
        return Ok(LteRrc::Other);
    }
    let [_non_critical] = r.presence::<1>()?;
    r.bit()?; // SecurityConfigSMC extension bit
    let ciphering = algorithm(r.enumerated_ext(8)?);
    let integrity = algorithm(r.enumerated_ext(8)?);
    Ok(LteRrc::SecurityModeCommand(Algorithms {
        ciphering,
        integrity,
    }))
}

fn ue_information_request(r: &mut BitReader<'_>) -> Result<LteRrc, OtaError> {
    if !r8_body(r, 4)? {
        return Ok(LteRrc::Other);
    }
    let [_non_critical] = r.presence::<1>()?;
    let rach_report = r.bit()?;
    let rlf_report = r.bit()?;
    Ok(LteRrc::UeInformationRequest {
        rach_report,
        rlf_report,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(text: &str) -> Vec<u8> {
        (0..text.len())
            .step_by(2)
            .filter_map(|i| u8::from_str_radix(text.get(i..i.saturating_add(2))?, 16).ok())
            .collect()
    }

    #[test]
    fn channel_tables() {
        assert_eq!(channel_for(2, 6), Some(LteChannel::DlDcch));
        assert_eq!(channel_for(9, 9), Some(LteChannel::BcchDlSch));
        assert_eq!(channel_for(26, 3), Some(LteChannel::BcchDlSch));
        assert_eq!(channel_for(26, 9), Some(LteChannel::DlDcch));
        assert_eq!(channel_for(20, 7), Some(LteChannel::DlDcch));
        assert_eq!(channel_for(2, 99), None);
        assert_eq!(channel_for(200, 1), None);
        assert!(!LteChannel::UlDcch.is_downlink());
        assert!(LteChannel::Pcch.is_downlink());
    }

    #[test]
    fn plmn_text() {
        let plmn = Plmn {
            mcc: Some([0, 0, 1]),
            mnc: vec![0, 1],
        };
        assert_eq!(plmn.text().as_deref(), Some("001-01"));
        assert_eq!(Plmn::default().text(), None);
    }

    #[test]
    fn a_plain_release_has_no_redirect() -> Result<(), OtaError> {
        let message = decode(LteChannel::DlDcch, &hex("2802"))?;
        assert_eq!(message.name, "RRCConnectionRelease");
        assert_eq!(
            message.body,
            LteRrc::ConnectionRelease(ConnectionRelease {
                cause: ReleaseCause::Other,
                redirect: None,
                idle: None,
            })
        );
        Ok(())
    }

    #[test]
    fn other_channels_and_messages_are_named_only() -> Result<(), OtaError> {
        let message = decode(LteChannel::Pcch, &[0x00])?;
        assert_eq!(message.body, LteRrc::Other);
        // DL-DCCH index 1: DLInformationTransfer.
        let message = decode(LteChannel::DlDcch, &[0b0000_1000])?;
        assert_eq!(message.name, "DLInformationTransfer");
        assert_eq!(message.body, LteRrc::Other);
        assert!(decode(LteChannel::DlDcch, &[]).is_err());
        Ok(())
    }
}
