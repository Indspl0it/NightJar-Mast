//! Turns decoded OTA messages into normalized events for the app.
//!
//! The normalizer reads [`Record::LogPacket`] records with an OTA log code, decodes the PDU and
//! appends events. It ignores every other record. Events:
//!
//! - LTE SIB1: `SystemInfoObserved` (`sib1`) with the cell key, value tag and barred state.
//! - LTE SIB4, SIB5, SIB6, SIB7 and SIB24, GSM type 2, 2bis, 2ter, 2quater and 3:
//!   `SystemInfoObserved` with the full key of the cell that sent them, the neighbour count and
//!   whether the chain of blocks is complete. SIB6 and SIB7 also carry the highest legacy
//!   priority and the highest LTE priority of the cell. The join of the blocks to the cell, and
//!   the proof that a cell lists no neighbours, are in [`crate::sysinfo`].
//! - RRC connection release: `RrcEventObserved` (connection release). Also
//!   `RedirectObserved` for a redirect, and for idle priorities that put a legacy network type
//!   above every LTE (or, for an NR release, NR) frequency.
//! - RRC reconfiguration with a measurement configuration: `RrcEventObserved` (measurement
//!   configuration).
//! - UE capability enquiry and UE information request: `RrcEventObserved`.
//! - RRC, NAS or GSM security mode command: `SecurityModeObserved`.
//! - NAS identity request: `IdentityRequested`.
//! - NAS reject: `RejectReceived`.
//! - NAS authentication reject: `NasProcedureObserved` (authentication reject).
//!
//! Uplink messages give no events. The source is OTA. Plaintext signalling is a raw fact, so
//! the confidence is high, except for an RRC event whose pre-security state is not known (see
//! below), which has medium confidence.
//!
//! # Pre-security state
//!
//! Per SIM, the normalizer follows the RRC connection: an RRC connection setup starts it with
//! no access-stratum security, an RRC security mode command makes it secure, and a release
//! ends it. Before the first setup that the bridge sees, the state is not known. Then
//! `pre_security` is false and the event has medium confidence, so that an unknown state never
//! reads as a known fact.
//!
//! # SIM slot
//!
//! The event SIM is the subscription ID of the log packet. A packet without a multi-SIM wrapper
//! has no subscription ID; its events have SIM 0, because a single-SIM log stream comes from
//! the first subscription.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use nj_core::{BridgeError, LogPacketRecord, Normalize, NormalizeContext, Record};
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{
    Confidence, IdentityRequested, NasProcedureObserved, NormalizedEvent, RedirectObserved,
    RejectReceived, RrcEventObserved, SecurityModeObserved, Source,
};

use crate::OtaError;
use crate::decode::{self, Content, Decoded, Outcome};
use crate::gsm_rr::{RrBody, RrMessage};
use crate::lte_rrc::{self, ConnectionRelease, LteChannel, LteRrc, LteRrcMessage, RedirectTarget};
use crate::nas::{NasBody, NasFamily, NasMessage, NasReject};
use crate::nr_rrc::{self, NrChannel, NrRelease, NrRrc, NrRrcMessage};
use crate::sysinfo::SysInfoJoin;

/// The backend name of the events.
pub const BACKEND: &str = "qualcomm";

/// The sequence number of the next event. One counter for the whole process. The IPC layer
/// owns the numbers that the app sees and may replace this value.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

/// The wire values of the contract enums. Plain numbers keep this file independent of the
/// generated variant names; the tests check each value against its contract name.
pub mod wire {
    /// `NetType`.
    pub mod net {
        /// `NET_TYPE_UNSPECIFIED`.
        pub const UNSPECIFIED: i32 = 0;
        /// `NET_TYPE_GSM`.
        pub const GSM: i32 = 1;
        /// `NET_TYPE_UMTS`.
        pub const UMTS: i32 = 2;
        /// `NET_TYPE_LTE`.
        pub const LTE: i32 = 3;
        /// `NET_TYPE_NR_SA`.
        pub const NR_SA: i32 = 5;
    }

    /// `Layer`.
    pub mod layer {
        /// `LAYER_NAS`.
        pub const NAS: i32 = 1;
        /// `LAYER_AS`.
        pub const AS: i32 = 2;
        /// `LAYER_GSM_RR`.
        pub const GSM_RR: i32 = 3;
        /// `LAYER_GSM_MM`.
        pub const GSM_MM: i32 = 4;
    }

    /// `IdentityType`.
    pub mod identity {
        /// `IDENTITY_TYPE_UNSPECIFIED`.
        pub const UNSPECIFIED: i32 = 0;
        /// `IDENTITY_TYPE_IMSI`.
        pub const IMSI: i32 = 1;
        /// `IDENTITY_TYPE_IMEI`.
        pub const IMEI: i32 = 2;
        /// `IDENTITY_TYPE_IMEISV`.
        pub const IMEISV: i32 = 3;
        /// `IDENTITY_TYPE_TMSI`.
        pub const TMSI: i32 = 4;
        /// `IDENTITY_TYPE_P_TMSI`.
        pub const P_TMSI: i32 = 5;
        /// `IDENTITY_TYPE_FIVE_G_GUTI`.
        pub const FIVE_G_GUTI: i32 = 7;
        /// `IDENTITY_TYPE_FIVE_G_S_TMSI`.
        pub const FIVE_G_S_TMSI: i32 = 9;
        /// `IDENTITY_TYPE_SUCI`.
        pub const SUCI: i32 = 10;
    }

    /// `SecurityState`.
    pub mod security_state {
        /// `SECURITY_STATE_UNSPECIFIED`.
        pub const UNSPECIFIED: i32 = 0;
        /// `SECURITY_STATE_NAS_SECURE`.
        pub const NAS_SECURE: i32 = 3;
    }

    /// `CipherAlg`.
    pub mod cipher {
        /// `CIPHER_ALG_UNSPECIFIED`.
        pub const UNSPECIFIED: i32 = 0;
        /// `CIPHER_ALG_EEA0`. EEA1 to EEA3 follow.
        pub const EEA0: i32 = 2;
        /// `CIPHER_ALG_NEA0`. NEA1 to NEA3 follow.
        pub const NEA0: i32 = 6;
        /// `CIPHER_ALG_A5_0`. A5/1 to A5/7 follow.
        pub const A5_0: i32 = 10;
    }

    /// `IntegrityAlg`.
    pub mod integrity {
        /// `INTEGRITY_ALG_UNSPECIFIED`.
        pub const UNSPECIFIED: i32 = 0;
        /// `INTEGRITY_ALG_NOT_SIGNALLED`.
        pub const NOT_SIGNALLED: i32 = 1;
        /// `INTEGRITY_ALG_EIA0`. EIA1 to EIA3 follow.
        pub const EIA0: i32 = 2;
        /// `INTEGRITY_ALG_NIA0`. NIA1 to NIA3 follow.
        pub const NIA0: i32 = 6;
    }

    /// `SecurityModeObserved.Anomaly`.
    pub mod anomaly {
        /// `ANOMALY_NONE`.
        pub const NONE: i32 = 1;
        /// `ANOMALY_SC_ZERO`.
        pub const SC_ZERO: i32 = 2;
        /// `ANOMALY_INSECURE_A5_2`.
        pub const INSECURE_A5_2: i32 = 3;
        /// `ANOMALY_NULL_INT_AND_CIPH`.
        pub const NULL_INT_AND_CIPH: i32 = 4;
    }

    /// `RejectReceived.Procedure`.
    pub mod reject {
        /// `PROCEDURE_ATTACH`.
        pub const ATTACH: i32 = 1;
        /// `PROCEDURE_TAU`.
        pub const TAU: i32 = 2;
        /// `PROCEDURE_SERVICE`.
        pub const SERVICE: i32 = 3;
        /// `PROCEDURE_REGISTRATION`.
        pub const REGISTRATION: i32 = 4;
        /// `PROCEDURE_LAU`.
        pub const LAU: i32 = 8;
        /// `PROCEDURE_RAU`.
        pub const RAU: i32 = 9;
        /// `PROCEDURE_CM_SERVICE`.
        pub const CM_SERVICE: i32 = 10;
    }

    /// `RedirectObserved.Kind`.
    pub mod redirect {
        /// `KIND_CONNECTION_RELEASE`.
        pub const CONNECTION_RELEASE: i32 = 1;
        /// `KIND_IDLE_MOBILITY_PRIORITY`.
        pub const IDLE_MOBILITY_PRIORITY: i32 = 2;
    }

    /// `RrcEventObserved.Kind`.
    pub mod rrc_event {
        /// `KIND_CONNECTION_RELEASE`.
        pub const CONNECTION_RELEASE: i32 = 2;
        /// `KIND_UE_CAPABILITY_ENQUIRY`.
        pub const UE_CAPABILITY_ENQUIRY: i32 = 12;
        /// `KIND_UE_INFORMATION_REQUEST`.
        pub const UE_INFORMATION_REQUEST: i32 = 13;
        /// `KIND_MEASUREMENT_CONFIG`.
        pub const MEASUREMENT_CONFIG: i32 = 14;
    }

    /// `NasProcedureObserved.Procedure`.
    pub mod nas_procedure {
        /// `PROCEDURE_AUTH_REJECT`.
        pub const AUTH_REJECT: i32 = 8;
    }
}

/// The access-stratum security state of one SIM.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum AsState {
    /// No connection setup seen since the start or the last release.
    #[default]
    Unknown,
    /// A connection exists and no RRC security mode command came yet.
    PreSecurity,
    /// An RRC security mode command came in this connection.
    Secure,
}

/// Counts of the normalizer since it was made.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct OtaStats {
    /// Packets with a decoded message.
    pub decoded: u64,
    /// OTA packets whose header the decoder cannot place.
    pub unknown_layout: u64,
    /// OTA packets with a broken PDU.
    pub malformed: u64,
    /// OTA packets with content outside the decoder subset (for example a ciphered NAS
    /// message).
    pub unsupported: u64,
    /// Events appended.
    pub events: u64,
}

/// The normalizer for OTA log packets.
#[derive(Debug, Default, Clone)]
pub struct OtaNormalizer {
    states: HashMap<u8, AsState>,
    stats: OtaStats,
    /// The cells that the system information blocks of each SIM belong to.
    join: SysInfoJoin,
}

impl OtaNormalizer {
    /// Makes a normalizer with every SIM in the unknown state.
    pub fn new() -> Self {
        Self::default()
    }

    /// The counts since the normalizer was made.
    pub fn stats(&self) -> OtaStats {
        self.stats
    }

    /// The access-stratum security state of SIM `sim`.
    pub fn state(&self, sim: u8) -> AsState {
        self.states.get(&sim).copied().unwrap_or_default()
    }

    /// Decodes one log packet record and appends its events. Returns the number of events.
    pub fn normalize_packet(
        &mut self,
        record: &LogPacketRecord,
        ts_elapsed_ns: i64,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, OtaError> {
        let decoded = match decode::decode_log_packet(record) {
            Ok(Outcome::Decoded(decoded)) => decoded,
            Ok(Outcome::NotOta | Outcome::Ignored) => return Ok(0),
            Ok(Outcome::UnknownLayout) => {
                self.stats.unknown_layout = self.stats.unknown_layout.saturating_add(1);
                return Ok(0);
            }
            Err(error) => {
                match error {
                    OtaError::Malformed(_) => {
                        self.stats.malformed = self.stats.malformed.saturating_add(1);
                    }
                    OtaError::Unsupported(_) => {
                        self.stats.unsupported = self.stats.unsupported.saturating_add(1);
                    }
                }
                return Err(error);
            }
        };
        self.stats.decoded = self.stats.decoded.saturating_add(1);
        let sim = record.sub_id.unwrap_or(0);
        let mut bodies = Vec::new();
        let mut confidence = Confidence::High;
        self.bodies(sim, &decoded, record, &mut bodies, &mut confidence);
        let count = bodies.len();
        for body in bodies {
            out.push(NormalizedEvent {
                seq: NEXT_SEQ.fetch_add(1, Ordering::Relaxed),
                ts_elapsed_ns,
                sim: i32::from(sim),
                source: Source::Ota as i32,
                confidence: confidence as i32,
                backend: BACKEND.to_owned(),
                ts_wall_ms: wall_clock_ms(),
                body: Some(body),
                ..Default::default()
            });
        }
        let added = u64::try_from(count).unwrap_or(u64::MAX);
        self.stats.events = self.stats.events.saturating_add(added);
        Ok(count)
    }

    fn set_state(&mut self, sim: u8, state: AsState) {
        self.states.insert(sim, state);
    }

    /// The `pre_security` value for SIM `sim` and whether the state is known.
    fn pre_security(&self, sim: u8) -> (bool, bool) {
        match self.state(sim) {
            AsState::Unknown => (false, false),
            AsState::PreSecurity => (true, true),
            AsState::Secure => (false, true),
        }
    }

    fn bodies(
        &mut self,
        sim: u8,
        decoded: &Decoded,
        record: &LogPacketRecord,
        out: &mut Vec<Body>,
        confidence: &mut Confidence,
    ) {
        if decoded.direction != nj_core::OtaDirection::Downlink {
            return;
        }
        match &decoded.content {
            Content::LteRrc(message) => self.lte_rrc(sim, message, record, out, confidence),
            Content::NrRrc(message) => self.nr_rrc(sim, message, out, confidence),
            Content::Nas(message) => nas_events(decoded, message, out),
            Content::GsmRr(message) => {
                if let RrBody::SystemInfo(info) = &message.body {
                    out.extend(
                        self.join
                            .gsm(sim, info)
                            .into_iter()
                            .map(Body::SystemInfoObserved),
                    );
                } else {
                    rr_events(message, out);
                }
            }
        }
    }

    fn lte_rrc(
        &mut self,
        sim: u8,
        message: &LteRrcMessage,
        record: &LogPacketRecord,
        out: &mut Vec<Body>,
        confidence: &mut Confidence,
    ) {
        if message.channel == LteChannel::DlCcch {
            if message.message_type == lte_rrc::RRC_CONNECTION_SETUP {
                self.set_state(sim, AsState::PreSecurity);
            }
            return;
        }
        let (pre_security, known) = self.pre_security(sim);
        let rrc_event = |kind: i32, include_location_info: Option<bool>, release_reason| {
            Body::RrcEventObserved(RrcEventObserved {
                kind,
                net_type: wire::net::LTE,
                pre_security,
                include_location_info,
                release_reason,
                ..Default::default()
            })
        };
        match &message.body {
            LteRrc::Sib1(sib1) => {
                out.extend(
                    self.join
                        .lte_sib1(sim, sib1, record.pci, record.arfcn)
                        .into_iter()
                        .map(Body::SystemInfoObserved),
                );
            }
            LteRrc::SystemInformation(si) => {
                out.extend(
                    self.join
                        .lte_system_information(sim, si, record.pci, record.arfcn)
                        .into_iter()
                        .map(Body::SystemInfoObserved),
                );
            }
            LteRrc::ConnectionRelease(release) => {
                let reason = Some(release.cause.value());
                out.push(rrc_event(wire::rrc_event::CONNECTION_RELEASE, None, reason));
                lte_release_redirects(release, pre_security, out);
                if !known {
                    *confidence = Confidence::Medium;
                }
                self.set_state(sim, AsState::Unknown);
            }
            LteRrc::Reconfiguration(reconfiguration) => {
                if reconfiguration.has_meas_config {
                    let include = reconfiguration.include_location_info;
                    out.push(rrc_event(
                        wire::rrc_event::MEASUREMENT_CONFIG,
                        include,
                        None,
                    ));
                    if !known {
                        *confidence = Confidence::Medium;
                    }
                }
            }
            LteRrc::CapabilityEnquiry(_) => {
                out.push(rrc_event(
                    wire::rrc_event::UE_CAPABILITY_ENQUIRY,
                    None,
                    None,
                ));
                if !known {
                    *confidence = Confidence::Medium;
                }
            }
            LteRrc::UeInformationRequest { .. } => {
                out.push(rrc_event(
                    wire::rrc_event::UE_INFORMATION_REQUEST,
                    None,
                    None,
                ));
                if !known {
                    *confidence = Confidence::Medium;
                }
            }
            LteRrc::SecurityModeCommand(algorithms) => {
                let enc = algorithm_wire(
                    wire::cipher::EEA0,
                    algorithms.ciphering,
                    wire::cipher::UNSPECIFIED,
                );
                let int = algorithm_wire(
                    wire::integrity::EIA0,
                    algorithms.integrity,
                    wire::integrity::UNSPECIFIED,
                );
                out.push(security_mode(
                    wire::layer::AS,
                    wire::net::LTE,
                    enc,
                    int,
                    algorithms.ciphering,
                    algorithms.integrity,
                    false,
                ));
                self.set_state(sim, AsState::Secure);
            }
            LteRrc::Other => {}
        }
    }

    fn nr_rrc(
        &mut self,
        sim: u8,
        message: &NrRrcMessage,
        out: &mut Vec<Body>,
        confidence: &mut Confidence,
    ) {
        if message.channel == NrChannel::DlCcch {
            if message.message_type == nr_rrc::RRC_SETUP {
                self.set_state(sim, AsState::PreSecurity);
            }
            return;
        }
        let (pre_security, known) = self.pre_security(sim);
        match &message.body {
            NrRrc::Release(release) => {
                out.push(Body::RrcEventObserved(RrcEventObserved {
                    kind: wire::rrc_event::CONNECTION_RELEASE,
                    net_type: wire::net::NR_SA,
                    pre_security,
                    ..Default::default()
                }));
                nr_release_redirects(release, pre_security, out);
                if !known {
                    *confidence = Confidence::Medium;
                }
                self.set_state(sim, AsState::Unknown);
            }
            NrRrc::SecurityModeCommand(algorithms) => {
                let enc = algorithm_wire(
                    wire::cipher::NEA0,
                    algorithms.ciphering,
                    wire::cipher::UNSPECIFIED,
                );
                // NR may leave integrity out of the command.
                let int = algorithm_wire(
                    wire::integrity::NIA0,
                    algorithms.integrity,
                    wire::integrity::NOT_SIGNALLED,
                );
                out.push(security_mode(
                    wire::layer::AS,
                    wire::net::NR_SA,
                    enc,
                    int,
                    algorithms.ciphering,
                    algorithms.integrity,
                    false,
                ));
                self.set_state(sim, AsState::Secure);
            }
            NrRrc::Other => {}
        }
    }
}

impl Normalize<NormalizedEvent> for OtaNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::LogPacket(packet) = record else {
            return Ok(0);
        };
        if !decode::is_ota_code(packet.log_code) {
            return Ok(0);
        }
        let elapsed = ctx.elapsed_ns(&packet.time);
        self.normalize_packet(packet, elapsed, out)
            .map_err(BridgeError::from)
    }
}

/// The MCC and MNC text of a PLMN, or empty text when it is not known.
pub(crate) fn plmn_text(plmn: Option<&lte_rrc::Plmn>) -> (String, String) {
    let Some(plmn) = plmn else {
        return (String::new(), String::new());
    };
    let digits = |list: &[u8]| -> String {
        list.iter()
            .map(|d| char::from(b'0'.saturating_add(*d)))
            .collect()
    };
    let mcc = plmn.mcc.map(|mcc| digits(&mcc)).unwrap_or_default();
    (mcc, digits(&plmn.mnc))
}

fn security_mode(
    layer: i32,
    net_type: i32,
    enc_alg: i32,
    int_alg: i32,
    ciphering: Option<u8>,
    integrity: Option<u8>,
    imeisv_requested: bool,
) -> Body {
    let anomaly = if ciphering == Some(0) && integrity == Some(0) {
        wire::anomaly::NULL_INT_AND_CIPH
    } else {
        wire::anomaly::NONE
    };
    Body::SecurityModeObserved(SecurityModeObserved {
        layer,
        net_type,
        enc_alg,
        int_alg,
        ciphering_on: ciphering.map(|a| a != 0),
        imeisv_requested,
        anomaly,
        ..Default::default()
    })
}

/// `base` plus the algorithm number, for the defined numbers 0 to 3. `missing` when there is
/// no number. The unspecified value 0 for a spare number.
fn algorithm_wire(base: i32, number: Option<u8>, missing: i32) -> i32 {
    match number {
        None => missing,
        Some(n) if n <= 3 => base.saturating_add(i32::from(n)),
        Some(_) => 0,
    }
}

fn to_i32(value: u32) -> i32 {
    i32::try_from(value).unwrap_or(i32::MAX)
}

fn redirect(
    source: i32,
    target: i32,
    kind: i32,
    arfcns: Vec<i32>,
    pre_security: bool,
    release_reason: Option<u32>,
) -> Body {
    Body::RedirectObserved(RedirectObserved {
        source_net_type: source,
        target_net_type: target,
        pre_security,
        kind,
        target_arfcns: arfcns,
        release_reason,
    })
}

fn net_wire(net_type: nj_core::OtaNetType) -> i32 {
    match net_type {
        nj_core::OtaNetType::Gsm => wire::net::GSM,
        nj_core::OtaNetType::Umts => wire::net::UMTS,
        nj_core::OtaNetType::Lte => wire::net::LTE,
        nj_core::OtaNetType::Nr => wire::net::NR_SA,
        _ => wire::net::UNSPECIFIED,
    }
}

/// The redirect events of an LTE release.
fn lte_release_redirects(release: &ConnectionRelease, pre_security: bool, out: &mut Vec<Body>) {
    let reason = Some(release.cause.value());
    if let Some(target) = &release.redirect {
        let (net_type, arfcn) = decode::lte_redirect(target);
        let mut arfcns: Vec<i32> = arfcn.map(to_i32).into_iter().collect();
        if let RedirectTarget::Geran(carriers) = target {
            arfcns.extend(carriers.following.iter().map(|a| i32::from(*a)));
        }
        out.push(redirect(
            wire::net::LTE,
            net_wire(net_type),
            wire::redirect::CONNECTION_RELEASE,
            arfcns,
            pre_security,
            reason,
        ));
    }
    let Some(idle) = &release.idle else {
        return;
    };
    // A legacy network type ranked above every LTE frequency in the same list (or listed
    // without any LTE frequency) steers the phone down in idle mode.
    let lte_max = idle.eutra.iter().map(|f| f.priority).max();
    let above = |priority: Option<u8>| match (priority, lte_max) {
        (Some(p), Some(lte)) => p > lte,
        (Some(_), None) => true,
        (None, _) => false,
    };
    let geran_max = idle.geran.iter().filter_map(|g| g.priority).max();
    if above(geran_max) {
        let arfcns = idle
            .geran
            .iter()
            .flat_map(|g| {
                std::iter::once(g.carriers.starting_arfcn).chain(g.carriers.following.clone())
            })
            .map(i32::from)
            .collect();
        out.push(redirect(
            wire::net::LTE,
            wire::net::GSM,
            wire::redirect::IDLE_MOBILITY_PRIORITY,
            arfcns,
            pre_security,
            reason,
        ));
    }
    let utra = idle.utra_fdd.iter().chain(idle.utra_tdd.iter());
    let utra_max = utra.clone().map(|f| f.priority).max();
    if above(utra_max) {
        let arfcns = utra.map(|f| to_i32(f.carrier_freq)).collect();
        out.push(redirect(
            wire::net::LTE,
            wire::net::UMTS,
            wire::redirect::IDLE_MOBILITY_PRIORITY,
            arfcns,
            pre_security,
            reason,
        ));
    }
}

/// The redirect events of an NR release.
fn nr_release_redirects(release: &NrRelease, pre_security: bool, out: &mut Vec<Body>) {
    if let Some(target) = release.redirect {
        let (net_type, arfcn) = decode::nr_redirect(target);
        out.push(redirect(
            wire::net::NR_SA,
            net_wire(net_type),
            wire::redirect::CONNECTION_RELEASE,
            arfcn.map(to_i32).into_iter().collect(),
            pre_security,
            None,
        ));
    }
    let Some(priorities) = &release.priorities else {
        return;
    };
    let nr_max = priorities.nr.iter().map(|f| f.priority).max();
    let lte_max = priorities.eutra.iter().map(|f| f.priority).max();
    let lte_above = match (lte_max, nr_max) {
        (Some(lte), Some(nr)) => lte > nr,
        (Some(_), None) => true,
        (None, _) => false,
    };
    if lte_above {
        let arfcns = priorities
            .eutra
            .iter()
            .map(|f| to_i32(f.carrier_freq))
            .collect();
        out.push(redirect(
            wire::net::NR_SA,
            wire::net::LTE,
            wire::redirect::IDLE_MOBILITY_PRIORITY,
            arfcns,
            pre_security,
            None,
        ));
    }
}

/// The contract identity type of a NAS identity type value.
fn identity_wire(family: NasFamily, value: u8) -> i32 {
    use wire::identity::{
        FIVE_G_GUTI, FIVE_G_S_TMSI, IMEI, IMEISV, IMSI, P_TMSI, SUCI, TMSI, UNSPECIFIED,
    };
    match (family, value) {
        (NasFamily::FiveGmm, 1) => SUCI,
        (NasFamily::FiveGmm, 2) => FIVE_G_GUTI,
        (NasFamily::FiveGmm, 3) => IMEI,
        (NasFamily::FiveGmm, 4) => FIVE_G_S_TMSI,
        (NasFamily::FiveGmm, 5) => IMEISV,
        (NasFamily::FiveGmm, _) => UNSPECIFIED,
        (_, 1) => IMSI,
        (_, 2) => IMEI,
        (_, 3) => IMEISV,
        (NasFamily::Gmm, 4) => P_TMSI,
        (_, 4) => TMSI,
        _ => UNSPECIFIED,
    }
}

fn nas_events(decoded: &Decoded, message: &NasMessage, out: &mut Vec<Body>) {
    let net_type = net_wire(decoded.net_type);
    let layer = match message.family {
        NasFamily::Emm | NasFamily::FiveGmm => wire::layer::NAS,
        NasFamily::Mm | NasFamily::Gmm => wire::layer::GSM_MM,
    };
    let protected = message.protected;
    match message.body {
        NasBody::IdentityRequest { identity_type } => {
            let security_state = if protected {
                wire::security_state::NAS_SECURE
            } else {
                wire::security_state::UNSPECIFIED
            };
            out.push(Body::IdentityRequested(IdentityRequested {
                identity_type: identity_wire(message.family, identity_type),
                protected,
                security_state,
                net_type,
                layer,
                ..Default::default()
            }));
        }
        NasBody::SecurityModeCommand {
            ciphering,
            integrity,
            imeisv_requested,
        } => {
            // Values 0 to 3 are defined; 4 to 7 are spare and give the unspecified value.
            let five_g = message.family == NasFamily::FiveGmm;
            let (cipher_base, integrity_base) = if five_g {
                (wire::cipher::NEA0, wire::integrity::NIA0)
            } else {
                (wire::cipher::EEA0, wire::integrity::EIA0)
            };
            let enc = algorithm_wire(cipher_base, Some(ciphering), wire::cipher::UNSPECIFIED);
            let int = algorithm_wire(
                integrity_base,
                Some(integrity),
                wire::integrity::UNSPECIFIED,
            );
            out.push(security_mode(
                wire::layer::NAS,
                net_type,
                enc,
                int,
                Some(ciphering),
                Some(integrity),
                imeisv_requested,
            ));
        }
        NasBody::Reject { procedure, cause } => {
            let procedure = match procedure {
                NasReject::Attach => wire::reject::ATTACH,
                NasReject::TrackingAreaUpdate => wire::reject::TAU,
                NasReject::Service => wire::reject::SERVICE,
                NasReject::Registration => wire::reject::REGISTRATION,
                NasReject::LocationUpdate => wire::reject::LAU,
                NasReject::RoutingAreaUpdate => wire::reject::RAU,
                NasReject::CmService => wire::reject::CM_SERVICE,
            };
            out.push(Body::RejectReceived(RejectReceived {
                procedure,
                cause: u32::from(cause),
                protected,
                net_type,
                ..Default::default()
            }));
        }
        NasBody::AuthenticationReject => {
            out.push(Body::NasProcedureObserved(NasProcedureObserved {
                procedure: wire::nas_procedure::AUTH_REJECT,
                net_type,
                layer,
                protected,
                ..Default::default()
            }));
        }
        NasBody::Other => {}
    }
}

fn rr_events(message: &RrMessage, out: &mut Vec<Body>) {
    let RrBody::CipheringModeCommand {
        start_ciphering,
        algorithm,
        imeisv_requested,
    } = message.body
    else {
        return;
    };
    let number = algorithm.unwrap_or(0);
    let anomaly = if !start_ciphering {
        wire::anomaly::SC_ZERO
    } else if number == 2 {
        wire::anomaly::INSECURE_A5_2
    } else {
        wire::anomaly::NONE
    };
    out.push(Body::SecurityModeObserved(SecurityModeObserved {
        layer: wire::layer::GSM_RR,
        net_type: wire::net::GSM,
        enc_alg: wire::cipher::A5_0.saturating_add(i32::from(number)),
        int_alg: wire::integrity::NOT_SIGNALLED,
        ciphering_on: Some(start_ciphering),
        cs_domain: true,
        imeisv_requested,
        anomaly,
        ..Default::default()
    }));
}

#[cfg(test)]
mod tests {
    use super::*;
    use nj_core::RecordTime;
    use nj_proto::v1::{
        CipherAlg, IdentityType, IntegrityAlg, Layer, NetType, nas_procedure_observed,
        redirect_observed, reject_received, rrc_event_observed, security_mode_observed,
    };

    fn packet(log_code: u16, version: Option<u8>, channel: Option<u8>, pdu: &[u8]) -> Record {
        let mut record = LogPacketRecord::new(RecordTime::received(7));
        record.log_code = log_code;
        record.version = version;
        record.channel = channel;
        record.sub_id = Some(1);
        record.payload = pdu.to_vec();
        Record::LogPacket(record)
    }

    /// LTE RRC version 2: PDU type 5 is DL-CCCH and 6 is DL-DCCH.
    fn lte(channel: u8, pdu: &[u8]) -> Record {
        packet(decode::LTE_RRC, Some(2), Some(channel), pdu)
    }

    fn run(
        normalizer: &mut OtaNormalizer,
        record: &Record,
    ) -> Result<Vec<NormalizedEvent>, BridgeError> {
        let clock = nj_core::ClockFit::new(1.0)?;
        let ctx = NormalizeContext::new(&clock);
        let mut out = Vec::new();
        let count = normalizer.normalize(record, &ctx, &mut out)?;
        assert_eq!(count, out.len());
        Ok(out)
    }

    fn only(events: &[NormalizedEvent]) -> Option<&Body> {
        match events {
            [event] => event.body.as_ref(),
            _ => None,
        }
    }

    #[test]
    fn identity_request_gives_identity_requested() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        let request = packet(decode::LTE_NAS_IN, Some(1), None, &[7, 0x55, 1]);
        let events = run(&mut normalizer, &request)?;
        let Some(Body::IdentityRequested(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert_eq!(body.identity_type, wire::identity::IMSI);
        assert_eq!(body.net_type, wire::net::LTE);
        assert!(!body.protected);
        let event = events
            .first()
            .ok_or(BridgeError::Unsupported { what: "no event" })?;
        assert_eq!(event.sim, 1);
        assert_eq!(event.source, Source::Ota as i32);
        assert_eq!(event.confidence, Confidence::High as i32);
        assert_eq!(event.ts_elapsed_ns, 7);
        Ok(())
    }

    #[test]
    fn uplink_and_other_records_give_nothing() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        // An identity request byte pattern on the uplink code is not an event.
        let uplink = packet(decode::LTE_NAS_OUT, Some(1), None, &[7, 0x55, 1]);
        assert!(run(&mut normalizer, &uplink)?.is_empty());
        let not_ota = packet(0x1234, None, None, &[1, 2, 3]);
        assert!(run(&mut normalizer, &not_ota)?.is_empty());
        let unknown = packet(decode::LTE_RRC, Some(99), Some(6), &[0x28, 0x02]);
        assert!(run(&mut normalizer, &unknown)?.is_empty());
        assert_eq!(normalizer.stats().unknown_layout, 1);
        Ok(())
    }

    #[test]
    fn malformed_input_is_an_input_error() {
        let mut normalizer = OtaNormalizer::new();
        let result = run(
            &mut normalizer,
            &packet(decode::LTE_NAS_IN, Some(1), None, &[7]),
        );
        assert!(result.is_err_and(|error| error.is_input_error()));
        assert_eq!(normalizer.stats().malformed, 1);
    }

    #[test]
    fn release_follows_the_security_state() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        // Before any setup the state is unknown: pre_security false, medium confidence.
        let events = run(&mut normalizer, &lte(6, &[0x28, 0x02]))?;
        let Some(Body::RrcEventObserved(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert!(!body.pre_security);
        assert_eq!(body.release_reason, Some(1));
        let event = events
            .first()
            .ok_or(BridgeError::Unsupported { what: "no event" })?;
        assert_eq!(event.confidence, Confidence::Medium as i32);
        // RRCConnectionSetup on DL-CCCH (c1 bit 0, index 11), then a release with a GERAN
        // redirect.
        assert!(run(&mut normalizer, &lte(5, &[0x60]))?.is_empty());
        assert_eq!(normalizer.state(1), AsState::PreSecurity);
        let redirect = [
            0x2A, 0x32, 0x20, 0xA0, 0x03, 0x08, 0x05, 0x14, 0x20, 0x0A, 0x00, 0x78,
        ];
        let events = run(&mut normalizer, &lte(6, &redirect))?;
        let bodies: Vec<&Body> = events.iter().filter_map(|e| e.body.as_ref()).collect();
        // Release event, redirect to GERAN, and idle priorities that rank GERAN (7) above LTE (1).
        assert_eq!(bodies.len(), 3);
        let redirects: Vec<&RedirectObserved> = bodies
            .iter()
            .filter_map(|b| match b {
                Body::RedirectObserved(r) => Some(r),
                _ => None,
            })
            .collect();
        assert_eq!(redirects.len(), 2);
        for r in &redirects {
            assert!(r.pre_security);
            assert_eq!(r.source_net_type, wire::net::LTE);
            assert_eq!(r.target_net_type, wire::net::GSM);
            assert_eq!(r.target_arfcns, vec![20]);
        }
        assert_eq!(
            redirects.iter().map(|r| r.kind).collect::<Vec<_>>(),
            vec![
                wire::redirect::CONNECTION_RELEASE,
                wire::redirect::IDLE_MOBILITY_PRIORITY
            ]
        );
        let event = events
            .first()
            .ok_or(BridgeError::Unsupported { what: "no event" })?;
        assert_eq!(event.confidence, Confidence::High as i32);
        assert_eq!(normalizer.state(1), AsState::Unknown);
        Ok(())
    }

    #[test]
    fn security_mode_command_makes_the_connection_secure() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        run(&mut normalizer, &lte(5, &[0x60]))?;
        let events = run(&mut normalizer, &lte(6, &[0x36, 0x00, 0x20]))?;
        let Some(Body::SecurityModeObserved(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert_eq!(body.layer, wire::layer::AS);
        assert_eq!(body.enc_alg, wire::cipher::EEA0);
        assert_eq!(body.int_alg, wire::integrity::EIA0.saturating_add(2));
        assert_eq!(body.ciphering_on, Some(false));
        assert_eq!(body.anomaly, wire::anomaly::NONE);
        assert_eq!(normalizer.state(1), AsState::Secure);
        // A capability enquiry in a secure connection is not pre-security.
        let events = run(&mut normalizer, &lte(6, &[0x3C, 0x08, 0x04, 0x80]))?;
        let Some(Body::RrcEventObserved(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert_eq!(body.kind, wire::rrc_event::UE_CAPABILITY_ENQUIRY);
        assert!(!body.pre_security);
        Ok(())
    }

    #[test]
    fn cipher_mode_without_ciphering_is_flagged() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        let command = packet(decode::GSM_RR, None, Some(1), &[6, 0x35, 0]);
        let events = run(&mut normalizer, &command)?;
        let Some(Body::SecurityModeObserved(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert_eq!(body.layer, wire::layer::GSM_RR);
        assert_eq!(body.enc_alg, wire::cipher::A5_0);
        assert_eq!(body.ciphering_on, Some(false));
        assert_eq!(body.anomaly, wire::anomaly::SC_ZERO);
        assert!(body.cs_domain);
        Ok(())
    }

    #[test]
    fn rejects_and_authentication_reject() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        let reject = packet(decode::LTE_NAS_IN, Some(1), None, &[7, 0x4B, 10]);
        let events = run(&mut normalizer, &reject)?;
        let Some(Body::RejectReceived(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert_eq!(body.procedure, wire::reject::TAU);
        assert_eq!(body.cause, 10);
        let events = run(
            &mut normalizer,
            &packet(decode::UMTS_NAS, None, None, &[5, 0x11]),
        )?;
        let Some(Body::NasProcedureObserved(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert_eq!(body.procedure, wire::nas_procedure::AUTH_REJECT);
        assert_eq!(body.net_type, wire::net::UMTS);
        assert_eq!(body.layer, wire::layer::GSM_MM);
        Ok(())
    }

    #[test]
    fn sib1_gives_the_cell_key() -> Result<(), BridgeError> {
        let sib1 = [
            0x40, 0x40, 0x04, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x18, 0x18, 0x20, 0x11, 0x80,
            0x64, 0xA1,
        ];
        let mut normalizer = OtaNormalizer::new();
        // PDU type 2 is BCCH-DL-SCH in version 2.
        let events = run(&mut normalizer, &lte(2, &sib1))?;
        let Some(Body::SystemInfoObserved(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        assert_eq!(body.sib, "sib1");
        assert!(!body.barred);
        assert_eq!(body.value_tag, 1);
        let cell = body
            .cell
            .as_ref()
            .ok_or(BridgeError::Unsupported { what: "no cell" })?;
        assert_eq!((cell.mcc.as_str(), cell.mnc.as_str()), ("001", "01"));
        assert_eq!((cell.tac_or_lac, cell.cell_id), (1, 1));
        Ok(())
    }

    fn hex(text: &str) -> Vec<u8> {
        (0..text.len())
            .step_by(2)
            .filter_map(|at| text.get(at..at.saturating_add(2)))
            .filter_map(|pair| u8::from_str_radix(pair, 16).ok())
            .collect()
    }

    /// A BCCH-DL-SCH packet of LTE RRC version 30 from a cell with a known PCI and EARFCN.
    fn lte_cell(pdu: &str) -> Record {
        let mut record = LogPacketRecord::new(RecordTime::received(7));
        record.log_code = decode::LTE_RRC;
        record.version = Some(30);
        record.channel = Some(3);
        record.sub_id = Some(1);
        record.pci = Some(17);
        record.arfcn = Some(1300);
        record.payload = hex(pdu);
        Record::LogPacket(record)
    }

    fn gsm_packet(channel: u8, pdu: &[u8]) -> Record {
        packet(decode::GSM_RR_V, Some(1), Some(channel), pdu)
    }

    /// The system information records of `events`: block name, neighbour count, chain flag.
    fn blocks(events: &[NormalizedEvent]) -> Vec<(String, i32, Option<bool>)> {
        events
            .iter()
            .filter_map(|e| match &e.body {
                Some(Body::SystemInfoObserved(b)) => {
                    Some((b.sib.clone(), b.neighbour_count, b.chain_complete))
                }
                _ => None,
            })
            .collect()
    }

    fn block(name: &str, count: i32, chain: Option<bool>) -> (String, i32, Option<bool>) {
        (name.to_owned(), count, chain)
    }

    #[test]
    fn a_tower_that_schedules_no_neighbour_block_gives_empty_records() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        // SIB1 of a cell that schedules only SIB3.
        let events = run(&mut normalizer, &lte_cell("40400403000700a0b0d8142010828c"))?;
        assert_eq!(
            blocks(&events),
            [
                block("sib1", 0, None),
                block("sib4", 0, Some(true)),
                block("sib5", 0, Some(true)),
            ]
        );
        // The empty records carry the full key of the SIB1.
        for event in &events {
            let Some(Body::SystemInfoObserved(body)) = &event.body else {
                continue;
            };
            let cell = body.cell.clone().unwrap_or_default();
            assert_eq!((cell.tac_or_lac, cell.cell_id), (7, 0x0A0B0D));
            assert_eq!((cell.pci, cell.arfcn), (Some(17), Some(1300)));
        }
        Ok(())
    }

    #[test]
    fn a_tower_with_a_sib5_list_gives_the_count_and_waits_for_the_block() -> Result<(), BridgeError>
    {
        let mut normalizer = OtaNormalizer::new();
        // SIB1 that schedules SIB3 and SIB5: nothing is proven before SIB5 is read.
        let events = run(
            &mut normalizer,
            &lte_cell("40400403000700a0b0c8142011005460"),
        )?;
        assert_eq!(blocks(&events), [block("sib1", 0, None)]);
        // SIB3 and SIB5 (one carrier with priority 6) in one message.
        let events = run(&mut normalizer, &lte_cell("008441200a48c04028a0a4826c80"))?;
        assert_eq!(
            blocks(&events),
            [block("sib5", 1, Some(true)), block("sib4", 0, Some(true))]
        );
        Ok(())
    }

    #[test]
    fn a_message_that_groups_sib2_with_other_blocks_is_read_to_its_end() -> Result<(), BridgeError>
    {
        let mut normalizer = OtaNormalizer::new();
        // SIB1 that schedules SIB3 and SIB5.
        run(
            &mut normalizer,
            &lte_cell("40400403000700a0b0c8142011005460"),
        )?;
        // One message with SIB2 (every option present), SIB3 and SIB5 (one carrier, priority 6).
        let events = run(
            &mut normalizer,
            &lte_cell(
                "0101f855fee384ad4d6ca6d2bcb0d3942389a0cddcdcc92c566a39623a35a3f94d55fa5a5a5c\
                 11048029230100a2829209b2",
            ),
        )?;
        assert_eq!(
            blocks(&events),
            [block("sib5", 1, Some(true)), block("sib4", 0, Some(true))]
        );
        Ok(())
    }

    #[test]
    fn the_legacy_priority_event_carries_the_lte_priority() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        // SIB1 that schedules SIB3, SIB6 and SIB7.
        let events = run(
            &mut normalizer,
            &lte_cell("404004030001000000181820118064a1"),
        )?;
        assert_eq!(blocks(&events), [block("sib1", 0, None)]);
        // SIB3 gives the serving priority 4. Nothing to send yet.
        let events = run(&mut normalizer, &lte_cell("000441200a48"))?;
        assert!(events.is_empty());
        // SIB6 (UTRA priority 2) and SIB7 (GERAN priority 7).
        let events = run(
            &mut normalizer,
            &lte_cell("009101a73110404a222940028080b032ffe00840"),
        )?;
        assert_eq!(
            blocks(&events),
            [
                block("sib6", 1, Some(true)),
                block("sib7", 1, Some(true)),
                block("sib4", 0, Some(true)),
                block("sib5", 0, Some(true)),
            ]
        );
        let priorities: Vec<(Option<i32>, Option<i32>)> = events
            .iter()
            .filter_map(|e| match &e.body {
                Some(Body::SystemInfoObserved(b)) if b.sib == "sib6" || b.sib == "sib7" => {
                    Some((b.legacy_priority_max, b.serving_lte_priority_max))
                }
                _ => None,
            })
            .collect();
        assert_eq!(priorities, [(Some(2), Some(4)), (Some(7), Some(4))]);
        Ok(())
    }

    #[test]
    fn a_sib6_without_a_known_cell_keeps_the_partial_priority_record() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        let events = run(
            &mut normalizer,
            &lte_cell("009101a73110404a222940028080b032ffe00840"),
        )?;
        assert_eq!(
            blocks(&events),
            [block("sib6", 0, None), block("sib7", 0, None)]
        );
        Ok(())
    }

    /// System information type 3 of the test cell 0x1234, location area 0x1111, PLMN 001-01.
    const GSM_SI3: [u8; 23] = [
        0x49, 0x06, 0x1B, 0x12, 0x34, 0x00, 0xF1, 0x10, 0x11, 0x11, 0xD0, 0x02, 0x14, 0x56, 0x40,
        0x05, 0x1C, 0x00, 0x00, 0x2B, 0x2B, 0x2B, 0x2B,
    ];

    /// The cell of the system information record of `events`, one per record.
    fn cells(events: &[NormalizedEvent]) -> Vec<Option<(u32, u64)>> {
        events
            .iter()
            .filter_map(|e| match &e.body {
                Some(Body::SystemInfoObserved(b)) => {
                    Some(b.cell.as_ref().map(|c| (c.tac_or_lac, c.cell_id)))
                }
                _ => None,
            })
            .collect()
    }

    /// System information type 3 of the test cell `cell` in location area 0x1111. `more` sets the
    /// rest octets that announce type 2ter.
    fn gsm_si3(cell: u16, more: bool) -> Vec<u8> {
        let mut pdu = GSM_SI3.to_vec();
        let [high, low] = cell.to_be_bytes();
        if let Some(at) = pdu.get_mut(3) {
            *at = high;
        }
        if let Some(at) = pdu.get_mut(4) {
            *at = low;
        }
        if more && let Some(rest) = pdu.get_mut(19) {
            // The rest octets of the type 3 corpus vector with type 2ter.
            *rest = 0x0B;
        }
        pdu
    }

    /// An empty type 2 message with the extension indication 0 (the whole BA list).
    fn gsm_si2_empty() -> Vec<u8> {
        let mut si2 = vec![0x59, 0x06, 0x1A];
        si2.extend_from_slice(&[0u8; 16]);
        si2.extend_from_slice(&[0xFF, 0, 0, 0]);
        si2
    }

    #[test]
    fn gsm_type_3_records_name_their_cell_and_blocks_have_none() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        let si2 = gsm_si2_empty();
        // Type 2 before any type 3 message: it belongs to the serving cell, so it has no cell.
        let events = run(&mut normalizer, &gsm_packet(0x81, &si2))?;
        assert_eq!(blocks(&events), [block("si2", 0, Some(true))]);
        assert_eq!(cells(&events), [None]);
        let events = run(&mut normalizer, &gsm_packet(0x81, &GSM_SI3))?;
        // The type 3 message announces no type 2ter and no type 2quater.
        assert_eq!(blocks(&events), [block("si3", 0, Some(true))]);
        let Some(Body::SystemInfoObserved(body)) = only(&events) else {
            return Err(BridgeError::Unsupported {
                what: "wrong event",
            });
        };
        let cell = body.cell.clone().unwrap_or_default();
        assert_eq!(
            (cell.net_type, cell.mcc.as_str(), cell.mnc.as_str()),
            (wire::net::GSM, "001", "01")
        );
        assert_eq!((cell.tac_or_lac, cell.cell_id), (0x1111, 0x1234));
        // Another SIM has its own messages: its type 2 block gives its own record.
        let mut other = LogPacketRecord::new(RecordTime::received(7));
        other.log_code = decode::GSM_RR_V;
        other.version = Some(1);
        other.channel = Some(0x81);
        other.sub_id = Some(2);
        other.payload = si2.clone();
        let events = run(&mut normalizer, &Record::LogPacket(other))?;
        assert_eq!(blocks(&events), [block("si2", 0, Some(true))]);
        Ok(())
    }

    #[test]
    fn a_gsm_camp_with_neighbour_type_3_messages_keeps_each_record_apart() -> Result<(), BridgeError>
    {
        let mut normalizer = OtaNormalizer::new();
        // While on the old cell, the phone reads the type 3 message of a neighbour that
        // announces type 2ter.
        let events = run(&mut normalizer, &gsm_packet(0x81, &gsm_si3(0x0A01, true)))?;
        assert_eq!(blocks(&events), [block("si3", 0, Some(false))]);
        // It camps on the cell 0x1234: type 2 first, then the type 3 message of a second
        // neighbour, then the type 3 message of the new cell, then a repeat of it.
        let order = [
            gsm_si2_empty(),
            gsm_si3(0x0A02, true),
            gsm_si3(0x1234, false),
            gsm_si3(0x1234, false),
        ];
        let mut all = Vec::new();
        for pdu in &order {
            all.extend(run(&mut normalizer, &gsm_packet(0x81, pdu))?);
        }
        // Each message gives its own record. No neighbour message resets or completes the
        // type 2 record, and the repeat of the type 3 message gives nothing.
        assert_eq!(
            blocks(&all),
            [
                block("si2", 0, Some(true)),
                block("si3", 0, Some(false)),
                block("si3", 0, Some(true)),
            ]
        );
        assert_eq!(
            cells(&all),
            [None, Some((0x1111, 0x0A02)), Some((0x1111, 0x1234))]
        );
        Ok(())
    }

    #[test]
    fn gsm_uplink_and_unplaced_packets_give_nothing() -> Result<(), BridgeError> {
        let mut normalizer = OtaNormalizer::new();
        // Channel 0x01 has no downlink bit.
        assert!(run(&mut normalizer, &gsm_packet(0x01, &GSM_SI3))?.is_empty());
        assert_eq!(normalizer.stats().decoded, 0);
        // No channel byte: the direction is not known.
        let unplaced = packet(decode::GSM_RR_V, Some(1), None, &GSM_SI3);
        assert!(run(&mut normalizer, &unplaced)?.is_empty());
        assert_eq!(normalizer.stats().unknown_layout, 1);
        Ok(())
    }

    #[test]
    fn algorithm_values() {
        assert_eq!(algorithm_wire(wire::cipher::EEA0, Some(3), 0), 5);
        assert_eq!(algorithm_wire(wire::cipher::EEA0, Some(4), 9), 0);
        assert_eq!(algorithm_wire(wire::cipher::EEA0, None, 9), 9);
    }

    #[test]
    fn wire_values_match_the_contract() {
        use nas_procedure_observed::Procedure as NasProcedure;
        use redirect_observed::Kind as RedirectKind;
        use reject_received::Procedure as RejectProcedure;
        use rrc_event_observed::Kind as RrcKind;
        use security_mode_observed::Anomaly;

        let net = |v| NetType::try_from(v).map(|e| e.as_str_name()).ok();
        let layer = |v| Layer::try_from(v).map(|e| e.as_str_name()).ok();
        let id = |v| IdentityType::try_from(v).map(|e| e.as_str_name()).ok();
        let cipher = |v| CipherAlg::try_from(v).map(|e| e.as_str_name()).ok();
        let integrity = |v| IntegrityAlg::try_from(v).map(|e| e.as_str_name()).ok();
        let reject = |v| RejectProcedure::try_from(v).map(|e| e.as_str_name()).ok();
        let redirect = |v| RedirectKind::try_from(v).map(|e| e.as_str_name()).ok();
        let rrc = |v| RrcKind::try_from(v).map(|e| e.as_str_name()).ok();
        let nas = |v| NasProcedure::try_from(v).map(|e| e.as_str_name()).ok();
        let anomaly = |v| Anomaly::try_from(v).map(|e| e.as_str_name()).ok();
        let checks: Vec<(Option<&str>, &str)> = vec![
            (net(wire::net::GSM), "NET_TYPE_GSM"),
            (net(wire::net::UMTS), "NET_TYPE_UMTS"),
            (net(wire::net::LTE), "NET_TYPE_LTE"),
            (net(wire::net::NR_SA), "NET_TYPE_NR_SA"),
            (layer(wire::layer::NAS), "LAYER_NAS"),
            (layer(wire::layer::AS), "LAYER_AS"),
            (layer(wire::layer::GSM_RR), "LAYER_GSM_RR"),
            (layer(wire::layer::GSM_MM), "LAYER_GSM_MM"),
            (id(wire::identity::IMSI), "IDENTITY_TYPE_IMSI"),
            (id(wire::identity::IMEI), "IDENTITY_TYPE_IMEI"),
            (id(wire::identity::IMEISV), "IDENTITY_TYPE_IMEISV"),
            (id(wire::identity::TMSI), "IDENTITY_TYPE_TMSI"),
            (id(wire::identity::P_TMSI), "IDENTITY_TYPE_P_TMSI"),
            (id(wire::identity::FIVE_G_GUTI), "IDENTITY_TYPE_FIVE_G_GUTI"),
            (
                id(wire::identity::FIVE_G_S_TMSI),
                "IDENTITY_TYPE_FIVE_G_S_TMSI",
            ),
            (id(wire::identity::SUCI), "IDENTITY_TYPE_SUCI"),
            (cipher(wire::cipher::EEA0), "CIPHER_ALG_EEA0"),
            (
                cipher(wire::cipher::EEA0.saturating_add(3)),
                "CIPHER_ALG_EEA3",
            ),
            (cipher(wire::cipher::NEA0), "CIPHER_ALG_NEA0"),
            (
                cipher(wire::cipher::NEA0.saturating_add(3)),
                "CIPHER_ALG_NEA3",
            ),
            (cipher(wire::cipher::A5_0), "CIPHER_ALG_A5_0"),
            (
                cipher(wire::cipher::A5_0.saturating_add(7)),
                "CIPHER_ALG_A5_7",
            ),
            (
                integrity(wire::integrity::NOT_SIGNALLED),
                "INTEGRITY_ALG_NOT_SIGNALLED",
            ),
            (integrity(wire::integrity::EIA0), "INTEGRITY_ALG_EIA0"),
            (
                integrity(wire::integrity::EIA0.saturating_add(3)),
                "INTEGRITY_ALG_EIA3",
            ),
            (integrity(wire::integrity::NIA0), "INTEGRITY_ALG_NIA0"),
            (
                integrity(wire::integrity::NIA0.saturating_add(3)),
                "INTEGRITY_ALG_NIA3",
            ),
            (reject(wire::reject::ATTACH), "PROCEDURE_ATTACH"),
            (reject(wire::reject::TAU), "PROCEDURE_TAU"),
            (reject(wire::reject::SERVICE), "PROCEDURE_SERVICE"),
            (reject(wire::reject::REGISTRATION), "PROCEDURE_REGISTRATION"),
            (reject(wire::reject::LAU), "PROCEDURE_LAU"),
            (reject(wire::reject::RAU), "PROCEDURE_RAU"),
            (reject(wire::reject::CM_SERVICE), "PROCEDURE_CM_SERVICE"),
            (
                redirect(wire::redirect::CONNECTION_RELEASE),
                "KIND_CONNECTION_RELEASE",
            ),
            (
                redirect(wire::redirect::IDLE_MOBILITY_PRIORITY),
                "KIND_IDLE_MOBILITY_PRIORITY",
            ),
            (
                rrc(wire::rrc_event::CONNECTION_RELEASE),
                "KIND_CONNECTION_RELEASE",
            ),
            (
                rrc(wire::rrc_event::UE_CAPABILITY_ENQUIRY),
                "KIND_UE_CAPABILITY_ENQUIRY",
            ),
            (
                rrc(wire::rrc_event::UE_INFORMATION_REQUEST),
                "KIND_UE_INFORMATION_REQUEST",
            ),
            (
                rrc(wire::rrc_event::MEASUREMENT_CONFIG),
                "KIND_MEASUREMENT_CONFIG",
            ),
            (
                nas(wire::nas_procedure::AUTH_REJECT),
                "PROCEDURE_AUTH_REJECT",
            ),
            (anomaly(wire::anomaly::NONE), "ANOMALY_NONE"),
            (anomaly(wire::anomaly::SC_ZERO), "ANOMALY_SC_ZERO"),
            (
                anomaly(wire::anomaly::INSECURE_A5_2),
                "ANOMALY_INSECURE_A5_2",
            ),
            (
                anomaly(wire::anomaly::NULL_INT_AND_CIPH),
                "ANOMALY_NULL_INT_AND_CIPH",
            ),
        ];
        for (got, want) in checks {
            assert_eq!(got, Some(want), "{want}");
        }
        let state = |v| {
            nj_proto::v1::SecurityState::try_from(v)
                .map(|e| e.as_str_name())
                .ok()
        };
        assert_eq!(
            state(wire::security_state::NAS_SECURE),
            Some("SECURITY_STATE_NAS_SECURE")
        );
    }
}
