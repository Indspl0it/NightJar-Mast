//! Golden check of the OTA decoders on the labelled corpus in `tests/corpus/vectors.json`.
//!
//! For each vector, the test decodes the PDU, builds the labels from the decoded message, and
//! compares them with the labels in the corpus. Each corpus label must be present and equal;
//! nested objects and arrays must be equal as a whole. A vector with the label `malformed`
//! must give a malformed-input error. A second part feeds random and cut bytes to every
//! decoder and checks that none panics.

mod json;

use json::Value;
use nj_ota::OtaError;
use nj_ota::decode::{self, Content, Decoded, RrcChannel};
use nj_ota::gsm_rr::{FrequencyList, RrBody, SystemInfo};
use nj_ota::lte_rrc::{GeranBand, GeranCarriers, LteChannel, LteRrc, RedirectTarget, ReleaseCause};
use nj_ota::nas::{NasBody, NasFamily};
use nj_ota::nr_rrc::{NrChannel, NrRedirect, NrRrc};
use proptest::prelude::*;

const CORPUS: &str = include_str!("../corpus/vectors.json");

fn hex(text: &str) -> Result<Vec<u8>, String> {
    if text.len().checked_rem(2) != Some(0) {
        return Err(format!("odd hex length: {text}"));
    }
    (0..text.len())
        .step_by(2)
        .map(|at| {
            let pair = text.get(at..at.saturating_add(2)).ok_or("bad hex")?;
            u8::from_str_radix(pair, 16).map_err(|error| format!("{pair}: {error}"))
        })
        .collect()
}

fn code(text: &str) -> Result<u16, String> {
    let digits = text.strip_prefix("0x").ok_or("log code without 0x")?;
    u16::from_str_radix(digits, 16).map_err(|error| format!("{text}: {error}"))
}

fn channel_of(log_code: u16, name: Option<&str>) -> Result<Option<RrcChannel>, String> {
    let Some(name) = name else {
        return Ok(None);
    };
    let found = match (log_code, name) {
        (decode::LTE_RRC, "BCCH-DL-SCH") => RrcChannel::Lte(LteChannel::BcchDlSch),
        (decode::LTE_RRC, "DL-DCCH") => RrcChannel::Lte(LteChannel::DlDcch),
        (decode::LTE_RRC, "DL-CCCH") => RrcChannel::Lte(LteChannel::DlCcch),
        (decode::NR_RRC, "DL-DCCH") => RrcChannel::Nr(NrChannel::DlDcch),
        (decode::NR_RRC, "DL-CCCH") => RrcChannel::Nr(NrChannel::DlCcch),
        _ => {
            return Err(format!(
                "unknown channel {name} for log code {log_code:#06x}"
            ));
        }
    };
    Ok(Some(found))
}

fn int(value: impl Into<i64>) -> Value {
    Value::Int(value.into())
}

fn to_i64(value: usize) -> i64 {
    i64::try_from(value).unwrap_or(i64::MAX)
}

fn text(value: &str) -> Value {
    Value::Str(value.to_owned())
}

fn obj(members: Vec<(&str, Value)>) -> Value {
    Value::Obj(
        members
            .into_iter()
            .map(|(k, v)| (k.to_owned(), v))
            .collect(),
    )
}

fn band(band: GeranBand) -> Value {
    text(match band {
        GeranBand::Dcs1800 => "dcs1800",
        GeranBand::Pcs1900 => "pcs1900",
    })
}

fn geran(carriers: &GeranCarriers) -> Vec<(&'static str, Value)> {
    vec![
        ("starting_arfcn", int(carriers.starting_arfcn)),
        ("band", band(carriers.band)),
    ]
}

fn release_cause(cause: ReleaseCause) -> &'static str {
    match cause {
        ReleaseCause::LoadBalancingTauRequired => "loadBalancingTAUrequired",
        ReleaseCause::Other => "other",
        ReleaseCause::CsFallbackHighPriority => "cs-FallbackHighPriority",
        ReleaseCause::RrcSuspend => "rrc-Suspend",
    }
}

fn typed(kind: &str, key: &'static str, value: Value) -> Value {
    obj(vec![("type", text(kind)), (key, value)])
}

fn lte_redirect(target: &RedirectTarget) -> Value {
    match target {
        RedirectTarget::Eutra(freq) => typed("eutra", "carrier_freq", int(*freq)),
        RedirectTarget::Geran(carriers) => {
            let mut members = vec![("type", text("geran"))];
            members.extend(geran(carriers));
            obj(members)
        }
        RedirectTarget::UtraFdd(freq) => typed("utra-fdd", "carrier_freq", int(*freq)),
        RedirectTarget::UtraTdd(freq) => typed("utra-tdd", "carrier_freq", int(*freq)),
        RedirectTarget::Cdma2000 { arfcn } => typed("cdma2000", "arfcn", int(*arfcn)),
        RedirectTarget::Nr(freq) => typed("nr", "carrier_freq", int(*freq)),
        RedirectTarget::Unknown => obj(vec![("type", text("unknown"))]),
    }
}

const T320: [&str; 8] = [
    "min5", "min10", "min20", "min30", "min60", "min120", "min180", "spare",
];

fn lte_labels(body: &LteRrc, out: &mut Vec<(&'static str, Value)>) {
    match body {
        LteRrc::Sib1(sib1) => {
            let plmn = sib1.plmns.first().and_then(|p| p.text());
            out.push(("plmn", plmn.map_or(Value::Null, Value::Str)));
            out.push(("tac", int(sib1.tac)));
            out.push(("cell_identity", int(sib1.cell_identity)));
            out.push(("cell_barred", Value::Bool(sib1.cell_barred)));
            let sibs = sib1.scheduled_sibs.iter().map(|s| int(*s)).collect();
            out.push(("scheduled_sibs", Value::Arr(sibs)));
        }
        LteRrc::SystemInformation(si) => {
            if let Some(sib6) = &si.sib6 {
                let list = sib6
                    .fdd
                    .iter()
                    .map(|f| {
                        obj(vec![
                            ("carrier_freq", int(f.carrier_freq)),
                            ("priority", f.priority.map_or(Value::Null, int)),
                        ])
                    })
                    .collect();
                out.push(("sib6_utra_fdd_priorities", Value::Arr(list)));
            }
            if let Some(sib7) = &si.sib7 {
                let list = sib7
                    .geran
                    .iter()
                    .map(|g| {
                        let mut members = geran(&g.carriers);
                        members.push(("priority", g.priority.map_or(Value::Null, int)));
                        obj(members)
                    })
                    .collect();
                out.push(("sib7_geran_priorities", Value::Arr(list)));
            }
            out.push(("sib2", Value::Bool(si.sib2)));
            if let Some(sib3) = &si.sib3 {
                out.push(("sib3_serving_priority", int(sib3.serving_priority)));
            }
            if let Some(sib4) = &si.sib4 {
                out.push(("sib4_neighbour_cells", int(to_i64(sib4.neighbour_cells))));
                out.push(("sib4_excluded_cells", int(to_i64(sib4.excluded_cells))));
            }
            if let Some(sib5) = &si.sib5 {
                let list = sib5
                    .carriers
                    .iter()
                    .map(|c| {
                        obj(vec![
                            ("carrier_freq", int(c.carrier_freq)),
                            ("priority", c.priority.map_or(Value::Null, int)),
                            ("neighbour_cells", int(to_i64(c.neighbour_cells))),
                        ])
                    })
                    .collect();
                out.push(("sib5_carriers", Value::Arr(list)));
            }
            if let Some(sib24) = &si.sib24 {
                out.push(("sib24_carriers", int(to_i64(sib24.carriers))));
            }
            out.push(("complete", Value::Bool(si.complete)));
        }
        LteRrc::ConnectionRelease(release) => {
            out.push(("release_cause", text(release_cause(release.cause))));
            let redirect = release.redirect.as_ref().map_or(Value::Null, lte_redirect);
            out.push(("redirected_carrier", redirect));
            let idle = release.idle.as_ref().map_or(Value::Null, |idle| {
                let freq = |list: &[nj_ota::lte_rrc::FreqPriority]| {
                    let items = list
                        .iter()
                        .map(|f| {
                            obj(vec![
                                ("carrier_freq", int(f.carrier_freq)),
                                ("priority", int(f.priority)),
                            ])
                        })
                        .collect();
                    Value::Arr(items)
                };
                let mut members = Vec::new();
                if !idle.eutra.is_empty() {
                    members.push(("eutra", freq(&idle.eutra)));
                }
                if !idle.geran.is_empty() {
                    let items = idle
                        .geran
                        .iter()
                        .map(|g| {
                            obj(vec![
                                ("starting_arfcn", int(g.carriers.starting_arfcn)),
                                ("priority", g.priority.map_or(Value::Null, int)),
                            ])
                        })
                        .collect();
                    members.push(("geran", Value::Arr(items)));
                }
                if !idle.utra_fdd.is_empty() {
                    members.push(("utra_fdd", freq(&idle.utra_fdd)));
                }
                if !idle.utra_tdd.is_empty() {
                    members.push(("utra_tdd", freq(&idle.utra_tdd)));
                }
                obj(members)
            });
            out.push(("idle_priorities", idle));
            if let Some(t320) = release.idle.as_ref().and_then(|idle| idle.t320) {
                let name = T320.get(usize::from(t320)).copied().unwrap_or("spare");
                out.push(("t320", text(name)));
            }
        }
        LteRrc::Reconfiguration(reconfiguration) => {
            let include = reconfiguration.include_location_info;
            out.push((
                "include_location_info",
                include.map_or(Value::Null, Value::Bool),
            ));
        }
        LteRrc::CapabilityEnquiry(net_types) => {
            let names = net_types
                .iter()
                .map(|net_type| text(net_type.name()))
                .collect();
            out.push(("requested", Value::Arr(names)));
        }
        LteRrc::SecurityModeCommand(algorithms) => {
            out.push(("ciphering", algorithm("eea", algorithms.ciphering)));
            out.push(("integrity", algorithm("eia", algorithms.integrity)));
        }
        LteRrc::UeInformationRequest {
            rach_report,
            rlf_report,
        } => {
            out.push(("rach_report_req", Value::Bool(*rach_report)));
            out.push(("rlf_report_req", Value::Bool(*rlf_report)));
        }
        LteRrc::Other => {}
    }
}

fn algorithm(prefix: &str, number: Option<u8>) -> Value {
    number.map_or(Value::Null, |n| Value::Str(format!("{prefix}{n}")))
}

fn nr_labels(body: &NrRrc, out: &mut Vec<(&'static str, Value)>) {
    match body {
        NrRrc::Release(release) => {
            let redirect = release.redirect.map_or(Value::Null, |target| match target {
                NrRedirect::Eutra(freq) => typed("eutra", "eutra_frequency", int(freq)),
                NrRedirect::Nr(freq) => typed("nr", "carrier_freq", int(freq)),
                NrRedirect::Unknown => obj(vec![("type", text("unknown"))]),
            });
            out.push(("redirected_carrier", redirect));
        }
        NrRrc::SecurityModeCommand(algorithms) => {
            out.push(("ciphering", algorithm("nea", algorithms.ciphering)));
            out.push(("integrity", algorithm("nia", algorithms.integrity)));
        }
        NrRrc::Other => {}
    }
}

fn identity_name(family: NasFamily, value: u8) -> &'static str {
    match (family, value) {
        (NasFamily::FiveGmm, 1) => "suci",
        (NasFamily::FiveGmm, 2) => "5g-guti",
        (NasFamily::FiveGmm, 3) => "imei",
        (NasFamily::FiveGmm, 4) => "5g-s-tmsi",
        (NasFamily::FiveGmm, 5) => "imeisv",
        (NasFamily::FiveGmm, _) => "other",
        (_, 1) => "imsi",
        (_, 2) => "imei",
        (_, 3) => "imeisv",
        (_, 4) => "tmsi",
        _ => "other",
    }
}

/// The labels of one decoded message, in the corpus vocabulary.
fn labels(decoded: &Decoded) -> Value {
    let mut out = vec![("message", text(decoded.name()))];
    match &decoded.content {
        Content::LteRrc(message) => lte_labels(&message.body, &mut out),
        Content::NrRrc(message) => nr_labels(&message.body, &mut out),
        Content::Nas(message) => {
            let five_g = message.family == NasFamily::FiveGmm;
            match message.body {
                NasBody::IdentityRequest { identity_type } => {
                    let name = identity_name(message.family, identity_type);
                    out.push(("identity_type", text(name)));
                }
                NasBody::SecurityModeCommand {
                    ciphering,
                    integrity,
                    ..
                } => {
                    let (cipher, int_prefix) = if five_g {
                        ("nea", "nia")
                    } else {
                        ("eea", "eia")
                    };
                    out.push(("ciphering", algorithm(cipher, Some(ciphering))));
                    out.push(("integrity", algorithm(int_prefix, Some(integrity))));
                }
                NasBody::Reject { cause, .. } => {
                    let key = if five_g { "mm5g_cause" } else { "emm_cause" };
                    out.push((key, int(cause)));
                }
                NasBody::AuthenticationReject | NasBody::Other => {}
            }
        }
        Content::GsmRr(message) => match &message.body {
            RrBody::CipheringModeCommand {
                start_ciphering,
                algorithm,
                ..
            } => {
                out.push(("start_ciphering", Value::Bool(*start_ciphering)));
                let name = algorithm.map_or(Value::Null, |n| Value::Str(format!("a5/{n}")));
                out.push(("algorithm", name));
            }
            RrBody::SystemInfo(info) => {
                let list = |l: &FrequencyList, out: &mut Vec<(&'static str, Value)>| {
                    out.push(("arfcn_count", int(to_i64(l.arfcns))));
                    out.push(("part_of_ba", Value::Bool(l.part_of_ba)));
                    out.push(("ba_indication", Value::Bool(l.ba_indication)));
                };
                match info {
                    SystemInfo::Si2(l) | SystemInfo::Si2bis(l) | SystemInfo::Si2ter(l) => {
                        list(l, &mut out);
                    }
                    SystemInfo::Si2quater => {}
                    SystemInfo::Si3(si3) => {
                        out.push(("cell_id", int(si3.cell_id)));
                        out.push(("lac", int(si3.lac)));
                        let plmn = si3.plmn.text();
                        out.push(("plmn", plmn.map_or(Value::Null, Value::Str)));
                        out.push(("si2ter_indicator", Value::Bool(si3.si2ter_indicator)));
                        out.push(("si2quater_indicator", Value::Bool(si3.si2quater_indicator)));
                    }
                }
            }
            RrBody::Other => {}
        },
    }
    obj(out)
}

/// One corpus vector, read.
struct Vector {
    name: String,
    log_code: u16,
    channel: Option<RrcChannel>,
    pdu: Vec<u8>,
    labels: Value,
}

fn vectors() -> Result<Vec<Vector>, String> {
    let corpus = json::parse(CORPUS)?;
    if corpus.get("format") != Some(&Value::Int(1)) {
        return Err("unknown corpus format".to_owned());
    }
    let items = corpus
        .get("vectors")
        .and_then(Value::items)
        .ok_or("no vectors")?;
    let mut out = Vec::new();
    for item in items {
        let field = |key: &str| item.get(key).ok_or_else(|| format!("vector without {key}"));
        let name = field("name")?
            .as_str()
            .ok_or("name is not text")?
            .to_owned();
        let log_code = code(field("log_code")?.as_str().ok_or("log code is not text")?)?;
        let channel = channel_of(log_code, field("channel")?.as_str())?;
        let pdu = hex(field("pdu_hex")?.as_str().ok_or("pdu_hex is not text")?)?;
        let labels = field("labels")?.clone();
        out.push(Vector {
            name,
            log_code,
            channel,
            pdu,
            labels,
        });
    }
    Ok(out)
}

#[test]
fn every_corpus_vector_gives_its_labels() -> Result<(), String> {
    let vectors = vectors()?;
    assert!(
        vectors.len() >= 50,
        "the corpus lost vectors: {}",
        vectors.len()
    );
    let mut failures = Vec::new();
    for vector in &vectors {
        let result = decode::decode_pdu(vector.log_code, vector.channel, &vector.pdu);
        if vector.labels.get("malformed") == Some(&Value::Bool(true)) {
            if !matches!(result, Err(OtaError::Malformed(_))) {
                failures.push(format!(
                    "{}: expected malformed, got {result:?}",
                    vector.name
                ));
            }
            continue;
        }
        let decoded = match result {
            Ok(decoded) => decoded,
            Err(error) => {
                failures.push(format!("{}: {error}", vector.name));
                continue;
            }
        };
        let actual = labels(&decoded);
        for (key, expected) in vector.labels.members().ok_or("labels is not an object")? {
            match actual.get(key) {
                Some(got) if got.same(expected) => {}
                got => failures.push(format!(
                    "{}: label {key}: expected {expected:?}, got {got:?}",
                    vector.name
                )),
            }
        }
    }
    if failures.is_empty() {
        Ok(())
    } else {
        Err(failures.join("\n"))
    }
}

#[test]
fn every_vector_also_gives_records() -> Result<(), String> {
    for vector in vectors()? {
        let Ok(decoded) = decode::decode_pdu(vector.log_code, vector.channel, &vector.pdu) else {
            continue;
        };
        let records = decoded.to_records(nj_core::RecordTime::default(), None, &vector.pdu);
        assert!(!records.is_empty(), "{}", vector.name);
        // SIB6 and SIB7 in one message give one record each.
        if vector.name == "lte_si_sib6_sib7" {
            assert_eq!(records.len(), 2);
        }
        for record in &records {
            assert_eq!(record.log_code, vector.log_code, "{}", vector.name);
            assert_eq!(record.pdu, vector.pdu, "{}", vector.name);
        }
    }
    Ok(())
}

#[test]
fn every_cut_of_a_corpus_pdu_is_an_error_or_a_message() -> Result<(), String> {
    // A PDU cut at any byte must never panic. Most cuts are malformed.
    for vector in vectors()? {
        for end in 0..vector.pdu.len() {
            let cut = vector.pdu.get(..end).ok_or("cut out of range")?;
            let _ = decode::decode_pdu(vector.log_code, vector.channel, cut);
        }
    }
    Ok(())
}

const CHANNELS: [Option<RrcChannel>; 9] = [
    None,
    Some(RrcChannel::Lte(LteChannel::BcchDlSch)),
    Some(RrcChannel::Lte(LteChannel::DlDcch)),
    Some(RrcChannel::Lte(LteChannel::DlCcch)),
    Some(RrcChannel::Lte(LteChannel::Pcch)),
    Some(RrcChannel::Lte(LteChannel::UlDcch)),
    Some(RrcChannel::Nr(NrChannel::DlDcch)),
    Some(RrcChannel::Nr(NrChannel::DlCcch)),
    Some(RrcChannel::Lte(LteChannel::BcchBch)),
];

const CODES: [u16; 10] = [
    decode::LTE_RRC,
    decode::LTE_NAS_IN,
    decode::LTE_NAS_OUT,
    decode::NR_RRC,
    decode::NR_NAS_IN,
    decode::NR_NAS_OUT,
    decode::GSM_RR,
    decode::GSM_RR_V,
    decode::UMTS_NAS,
    0x1234,
];

proptest! {
    #![proptest_config(ProptestConfig::with_cases(2048))]

    #[test]
    fn random_bytes_never_panic(
        pdu in proptest::collection::vec(any::<u8>(), 0..96),
        code_index in 0usize..10,
        channel_index in 0usize..9,
    ) {
        let log_code = CODES.get(code_index).copied().unwrap_or(0);
        let channel = CHANNELS.get(channel_index).copied().flatten();
        let _ = decode::decode_pdu(log_code, channel, &pdu);
    }

    #[test]
    fn random_bit_flips_in_corpus_pdus_never_panic(
        index in 0usize..256,
        flips in proptest::collection::vec((0usize..96, 0u8..8), 1..6),
    ) {
        let vectors = vectors().map_err(TestCaseError::fail)?;
        let pick = index.checked_rem(vectors.len()).unwrap_or(0);
        let Some(vector) = vectors.get(pick) else {
            return Ok(());
        };
        let mut pdu = vector.pdu.clone();
        for (at, bit) in flips {
            let place = at.checked_rem(pdu.len()).unwrap_or(0);
            if let Some(byte) = pdu.get_mut(place) {
                *byte ^= 1u8.wrapping_shl(u32::from(bit));
            }
        }
        let _ = decode::decode_pdu(vector.log_code, vector.channel, &pdu);
    }
}
