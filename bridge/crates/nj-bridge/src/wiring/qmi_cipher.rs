//! The `qmi-nas-cipher` normalizer: 2G and 3G ciphering facts from QMI NAS system information.
//!
//! The NAS transports of [`super::wiring_qmi`] give two kinds of system-information frames for
//! each subscription: the answer of the `GetSystemInfo` read right after the client set-up
//! (message ID `0x004D`, a fresh start) and each system-information indication (`0x004E`, a
//! change). For GSM and WCDMA the modem reports the service status and the cipher domain: the
//! service domains (circuit-switched, packet-switched) that are ciphered now.
//!
//! Lab facts (reference phone, 2026-12-02): the GSM cipher domain shows the circuit-switched
//! domain only while a dedicated connection runs (a location update, a call) and "none" at all
//! other times; the packet-switched domain never showed. So "none" is the normal idle value and is
//! never evidence by itself.
//!
//! The normalizer therefore reports only one fact: a domain that turns ciphered gives one
//! `SecurityModeObserved` with `ciphering_on` true and no algorithm (the field names none). The
//! call-cipher check of the app matches these facts with the calls of the SIM: a 2G or 3G call
//! that ends with no circuit-switched ciphering fact is a call without ciphering.
//!
//! Only a radio with full service and a cipher domain TLV counts. A message without the cipher
//! domain makes no event and leaves the state as it was. Nothing here reads a cell identity, area
//! code or network code. No timer: every event comes from a modem message.

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use nj_core::{BridgeError, Normalize, NormalizeContext, Record};
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{
    CipherAlg, Confidence, Layer, NetType, NormalizedEvent, SecurityModeObserved, Source,
};
use nj_qmi::QmiService;
use nj_qmi::nas::{self, RadioCipherState, SystemInfoCipher};

use super::Registry;

/// The normalizer name.
const NORMALIZER_NAME: &str = "qmi-nas-cipher";

/// The backend name of the events: QMI is the Qualcomm modem interface.
const BACKEND: &str = "qualcomm";

/// The sequence number of the next event, for the whole process.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

/// Registers the normalizer.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_normalizer(NORMALIZER_NAME, make_normalizer);
}

fn make_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
    Ok(Box::new(NasCipherNormalizer::default()))
}

/// A radio with a cipher domain field.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Radio {
    Gsm,
    Wcdma,
}

impl Radio {
    fn index(self) -> usize {
        match self {
            Self::Gsm => 0,
            Self::Wcdma => 1,
        }
    }

    fn net_type(self) -> NetType {
        match self {
            Self::Gsm => NetType::Gsm,
            Self::Wcdma => NetType::Umts,
        }
    }

    /// The layer that ciphers a domain: the GSM radio resource layer for 2G calls, the GPRS
    /// logical link layer for 2G data, the 3G radio layer for both 3G domains.
    fn layer(self, domain: Domain) -> Layer {
        match (self, domain) {
            (Self::Gsm, Domain::Cs) => Layer::GsmRr,
            (Self::Gsm, Domain::Ps) => Layer::GprsLlc,
            (Self::Wcdma, _) => Layer::As,
        }
    }
}

/// A service domain.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Domain {
    Cs,
    Ps,
}

/// One "ciphering on" fact to report.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Fact {
    radio: Radio,
    domain: Domain,
}

/// The ciphered domains of one radio of one SIM, as the last message with a cipher domain said.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
struct Track {
    cs_ciphered: bool,
    ps_ciphered: bool,
}

/// Turns system-information records into `SecurityModeObserved` events.
#[derive(Default)]
struct NasCipherNormalizer {
    /// Per subscription, one track per radio. `None` when the radio has no full service.
    sims: BTreeMap<u8, [Option<Track>; 2]>,
}

impl NasCipherNormalizer {
    /// The facts of one message for one SIM. A fresh start forgets the SIM state first, so a
    /// ciphered connection that runs at the set-up is reported.
    fn facts(&mut self, subscription: u8, fresh: bool, info: &SystemInfoCipher) -> Vec<Fact> {
        let sim = self.sims.entry(subscription).or_default();
        if fresh {
            *sim = [None, None];
        }
        let mut out = Vec::new();
        for (radio, state) in [(Radio::Gsm, info.gsm), (Radio::Wcdma, info.wcdma)] {
            if let Some(slot) = sim.get_mut(radio.index()) {
                *slot = step(radio, *slot, state, &mut out);
            }
        }
        out
    }
}

/// The new track of one radio and its facts.
fn step(
    radio: Radio,
    prev: Option<Track>,
    state: Option<RadioCipherState>,
    out: &mut Vec<Fact>,
) -> Option<Track> {
    let Some(state) = state.filter(|s| s.service_status == nas::SERVICE_STATUS_AVAILABLE) else {
        // No full service on this radio: forget it.
        return None;
    };
    let before = prev.unwrap_or_default();
    let Some(cipher) = state.cipher_domain else {
        // No cipher domain in this message: nothing is known, the state stays.
        return Some(before);
    };
    let now = Track {
        cs_ciphered: nas::domain_has_cs(cipher),
        ps_ciphered: nas::domain_has_ps(cipher),
    };
    if now.cs_ciphered && !before.cs_ciphered {
        out.push(Fact {
            radio,
            domain: Domain::Cs,
        });
    }
    if now.ps_ciphered && !before.ps_ciphered {
        out.push(Fact {
            radio,
            domain: Domain::Ps,
        });
    }
    Some(now)
}

impl Normalize<NormalizedEvent> for NasCipherNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::Qmi(ind) = record else {
            return Ok(0);
        };
        if ind.service != QmiService::Nas.id_u8() {
            return Ok(0);
        }
        let fresh = match ind.message_id {
            nas::MSG_GET_SYSTEM_INFO => true,
            nas::IND_SYSTEM_INFO => false,
            _ => return Ok(0),
        };
        // A message without a subscription cannot be put on a SIM. It is not guessed.
        let Some(subscription) = ind.sub_id else {
            return Err(BridgeError::Malformed {
                what: "qmi nas system info",
                detail: "no subscription",
            });
        };
        let info = SystemInfoCipher::decode(&ind.tlvs).map_err(|err| match err {
            nj_qmi::QmiError::Transport(inner) => inner,
            _ => BridgeError::Malformed {
                what: "qmi nas system info",
                detail: "the tlv area does not decode",
            },
        })?;
        let facts = self.facts(subscription, fresh, &info);
        let ts_elapsed_ns = ctx.elapsed_ns(&ind.time);
        let ts_wall_ms = wall_clock_ms();
        for fact in &facts {
            out.push(to_event(
                *fact,
                i32::from(subscription),
                ts_elapsed_ns,
                NEXT_SEQ.fetch_add(1, Ordering::Relaxed),
                ts_wall_ms,
            ));
        }
        Ok(facts.len())
    }
}

/// Builds the event of one fact. The field names no algorithm, so `enc_alg` stays unspecified.
/// The confidence is medium: the fact is a modem summary, not the signalling message itself.
fn to_event(
    fact: Fact,
    sim: i32,
    ts_elapsed_ns: i64,
    seq: u64,
    ts_wall_ms: i64,
) -> NormalizedEvent {
    NormalizedEvent {
        seq,
        ts_elapsed_ns,
        sim,
        source: Source::Qmi as i32,
        confidence: Confidence::Medium as i32,
        backend: BACKEND.to_owned(),
        ts_wall_ms,
        body: Some(Body::SecurityModeObserved(SecurityModeObserved {
            layer: fact.radio.layer(fact.domain) as i32,
            net_type: fact.radio.net_type() as i32,
            enc_alg: CipherAlg::Unspecified as i32,
            ciphering_on: Some(true),
            cs_domain: fact.domain == Domain::Cs,
            accepted: true,
            ..Default::default()
        })),
        ..Default::default()
    }
}

fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use nj_core::{ClockFit, QmiIndication, RecordTime};

    fn tlv(ty: u8, value: &[u8]) -> Vec<u8> {
        let mut out = vec![ty];
        out.extend(u16::try_from(value.len()).unwrap_or(0).to_le_bytes());
        out.extend(value);
        out
    }

    /// A message with one radio in full service, registered on CS, with `cipher` (or no cipher
    /// domain TLV). Synthetic: no identifiers.
    fn radio_msg(radio: Radio, status: u8, cipher: Option<u8>) -> Vec<u8> {
        let (status_tlv, info, ciph) = match radio {
            Radio::Gsm => (0x12, 0x17, 0x22),
            Radio::Wcdma => (0x13, 0x18, 0x23),
        };
        let mut area = tlv(status_tlv, &[status, status, 0]);
        area.extend(tlv(info, &[1, CS, 1, CS_PS]));
        if let Some(c) = cipher {
            area.extend(tlv(ciph, &[c]));
        }
        area
    }

    fn gsm(cipher: Option<u8>) -> Vec<u8> {
        radio_msg(Radio::Gsm, nas::SERVICE_STATUS_AVAILABLE, cipher)
    }

    fn lte_msg() -> Vec<u8> {
        tlv(0x14, &[nas::SERVICE_STATUS_AVAILABLE, 2, 0])
    }

    fn record(sub: Option<u8>, msg: u16, tlvs: Vec<u8>) -> Record {
        let mut ind = QmiIndication::new(RecordTime::received(7));
        ind.service = QmiService::Nas.id_u8();
        ind.message_id = msg;
        ind.sub_id = sub;
        ind.tlvs = tlvs;
        Record::Qmi(ind)
    }

    fn feed(
        n: &mut NasCipherNormalizer,
        sub: u8,
        msg: u16,
        tlvs: Vec<u8>,
    ) -> Result<Vec<SecurityModeObserved>, BridgeError> {
        let clock = ClockFit::new(1.0)?;
        let ctx = NormalizeContext::new(&clock);
        let mut out = Vec::new();
        let count = n.normalize(&record(Some(sub), msg, tlvs), &ctx, &mut out)?;
        assert_eq!(count, out.len());
        Ok(out
            .into_iter()
            .filter_map(|e| {
                assert_eq!(e.sim, i32::from(sub));
                assert_eq!(e.source, Source::Qmi as i32);
                assert_eq!(e.confidence, Confidence::Medium as i32);
                match e.body {
                    Some(Body::SecurityModeObserved(m)) => Some(m),
                    _ => None,
                }
            })
            .collect())
    }

    const IND: u16 = nas::IND_SYSTEM_INFO;
    const SNAP: u16 = nas::MSG_GET_SYSTEM_INFO;
    const NONE: u8 = nas::SERVICE_DOMAIN_NONE;
    const CS: u8 = nas::SERVICE_DOMAIN_CS;
    const PS: u8 = nas::SERVICE_DOMAIN_PS;
    const CS_PS: u8 = nas::SERVICE_DOMAIN_CS_PS;

    fn is_on(m: &SecurityModeObserved, layer: Layer, net: NetType, cs: bool) -> bool {
        m.layer == layer as i32
            && m.net_type == net as i32
            && m.enc_alg == CipherAlg::Unspecified as i32
            && m.ciphering_on == Some(true)
            && m.cs_domain == cs
            && m.accepted
    }

    /// The lab sequence of 2026-12-02: idle "none", a ciphered location update, idle again, a
    /// ciphered call, idle again, then 5G.
    #[test]
    fn the_lab_sequence_gives_one_fact_per_ciphered_connection() -> Result<(), BridgeError> {
        let mut n = NasCipherNormalizer::default();
        assert!(feed(&mut n, 0, SNAP, gsm(Some(NONE)))?.is_empty());
        let update = feed(&mut n, 0, IND, gsm(Some(CS)))?;
        assert_eq!(update.len(), 1);
        assert!(
            update
                .first()
                .is_some_and(|m| is_on(m, Layer::GsmRr, NetType::Gsm, true))
        );
        assert!(feed(&mut n, 0, IND, gsm(Some(CS)))?.is_empty(), "no change");
        assert!(feed(&mut n, 0, IND, gsm(Some(NONE)))?.is_empty(), "idle is no event");
        assert_eq!(feed(&mut n, 0, IND, gsm(Some(CS)))?.len(), 1, "the call");
        assert!(feed(&mut n, 0, IND, gsm(Some(NONE)))?.is_empty());
        assert!(feed(&mut n, 0, IND, lte_msg())?.is_empty());
        Ok(())
    }

    #[test]
    fn packet_and_3g_ciphering_are_facts_too() -> Result<(), BridgeError> {
        let mut n = NasCipherNormalizer::default();
        let ps = feed(&mut n, 0, IND, gsm(Some(PS)))?;
        assert!(
            ps.first()
                .is_some_and(|m| is_on(m, Layer::GprsLlc, NetType::Gsm, false))
        );
        let both = feed(
            &mut n,
            0,
            IND,
            radio_msg(Radio::Wcdma, nas::SERVICE_STATUS_AVAILABLE, Some(CS_PS)),
        )?;
        assert_eq!(both.len(), 2);
        assert!(
            both.iter()
                .all(|m| m.layer == Layer::As as i32 && m.net_type == NetType::Umts as i32)
        );
        Ok(())
    }

    #[test]
    fn a_fresh_start_reports_a_running_ciphered_connection() -> Result<(), BridgeError> {
        let mut n = NasCipherNormalizer::default();
        feed(&mut n, 0, IND, gsm(Some(CS)))?;
        // The client restarts while the call runs: the read at the set-up reports it again.
        assert_eq!(feed(&mut n, 0, SNAP, gsm(Some(CS)))?.len(), 1);
        Ok(())
    }

    #[test]
    fn limited_service_and_missing_cipher_domain_make_no_event() -> Result<(), BridgeError> {
        let mut n = NasCipherNormalizer::default();
        // Limited service (status 1): not counted.
        assert!(feed(&mut n, 0, IND, radio_msg(Radio::Gsm, 1, Some(CS)))?.is_empty());
        // No cipher domain TLV: unknown, no event, and the state stays.
        feed(&mut n, 0, IND, gsm(Some(CS)))?;
        assert!(feed(&mut n, 0, IND, gsm(None))?.is_empty());
        assert!(feed(&mut n, 0, IND, gsm(Some(CS)))?.is_empty(), "still the same connection");
        Ok(())
    }

    #[test]
    fn each_sim_has_its_own_state() -> Result<(), BridgeError> {
        let mut n = NasCipherNormalizer::default();
        assert_eq!(feed(&mut n, 0, IND, gsm(Some(CS)))?.len(), 1);
        assert_eq!(feed(&mut n, 1, IND, gsm(Some(CS)))?.len(), 1);
        Ok(())
    }

    #[test]
    fn other_records_give_nothing_and_bad_ones_are_errors() -> Result<(), BridgeError> {
        let clock = ClockFit::new(1.0)?;
        let ctx = NormalizeContext::new(&clock);
        let mut n = NasCipherNormalizer::default();
        let mut out = Vec::new();
        let reject = record(Some(0), nas::IND_NETWORK_REJECT, vec![]);
        assert_eq!(n.normalize(&reject, &ctx, &mut out)?, 0);
        let Record::Qmi(mut other) = record(Some(0), IND, gsm(Some(CS))) else {
            return Err(BridgeError::Unsupported { what: "record" });
        };
        other.service = QmiService::Dms.id_u8();
        assert_eq!(n.normalize(&Record::Qmi(other), &ctx, &mut out)?, 0);
        let no_sim = record(None, IND, gsm(Some(CS)));
        assert!(n.normalize(&no_sim, &ctx, &mut out).is_err());
        let broken = record(Some(0), IND, vec![0x22, 0x05, 0x00, 0x01]);
        assert!(n.normalize(&broken, &ctx, &mut out).is_err());
        assert!(out.is_empty());
        Ok(())
    }

    #[test]
    fn the_registry_accepts_the_normalizer() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        let names: Vec<&str> = registry.normalizers().iter().map(|n| n.name).collect();
        assert_eq!(names, vec![NORMALIZER_NAME]);
    }
}
