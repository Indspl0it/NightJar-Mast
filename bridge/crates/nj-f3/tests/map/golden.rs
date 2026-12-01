//! Golden tests: the reference map on reference records, and frames through the decoder.

use std::sync::Arc;

use nj_core::{ClockFit, Normalize, NormalizeContext, Record, RecordTime};
use nj_f3::decode::{F3Decoder, NS_PER_TICK};
use nj_f3::map::{F3Mapper, MapStats};
use nj_f3::qdb::{QdbGuid, QdbIndex, QdbSet, sha256};
use serde_json::json;

use crate::support::{
    Must, OEM_GUID, REFERENCE_EVENTS, TableBuilder, TestResult, body_name, compact_record,
    event_json, fail, fields_of, low, main_sha256, medium, ms, reference_map, reference_records,
};

/// The selector bytes of the main database in a `0x99` frame.
const MAIN_SELECTOR: [u8; 2] = [0x72, 0x61];
/// The selector bytes of the OEM database in a `0x99` frame.
const OEM_SELECTOR: [u8; 2] = [0x1f, 0x65];

#[test]
fn reference_records_give_the_golden_events_byte_for_byte() -> TestResult {
    let map = reference_map()?;
    let records = reference_records()?;
    let mut table = TableBuilder::default();
    let mut hashes = Vec::with_capacity(records.len());
    for record in &records {
        hashes.push(table.hash(&record.file, &record.template)?);
    }
    let sha = main_sha256()?;
    let set = table.set(sha)?;
    let stats = Arc::new(MapStats::default());
    let clock = ClockFit::new(NS_PER_TICK)?;
    let ctx = NormalizeContext::new(&clock);

    let mut captures: Vec<&str> = Vec::new();
    for record in &records {
        if !captures.contains(&record.capture.as_str()) {
            captures.push(&record.capture);
        }
    }
    let mut lines = String::new();
    let mut event_count: u64 = 0;
    for capture in captures {
        // Each capture is its own stream, so each gets its own interpreter.
        let mut mapper = F3Mapper::new(Arc::clone(&map), Arc::clone(&set), Arc::clone(&stats))?;
        let mut out = Vec::new();
        for (record, hash) in records.iter().zip(&hashes) {
            if record.capture != capture {
                continue;
            }
            let mut f3 = compact_record(*hash, sha, &record.args);
            f3.file = Some(record.file.clone());
            f3.time = RecordTime::received(ms(record.t_ms));
            mapper.normalize(&Record::F3(f3), &ctx, &mut out)?;
        }
        mapper.flush(&mut out);
        for event in &out {
            lines.push_str(&event_json(capture, event)?);
            lines.push('\n');
            event_count = event_count.saturating_add(1);
        }
    }
    if lines != REFERENCE_EVENTS {
        let first = lines
            .lines()
            .zip(REFERENCE_EVENTS.lines())
            .position(|(got, want)| got != want);
        return fail(format!(
            "events differ from the golden file (first different line: {first:?}); got:\n{lines}"
        ));
    }

    let counters = stats.snapshot();
    assert_eq!(counters.records, u64::try_from(records.len())?);
    assert_eq!(
        counters.unmatched, 0,
        "every reference record is taken by a rule"
    );
    assert_eq!(counters.no_template, 0);
    assert_eq!(counters.events, event_count);
    assert_eq!(counters.field_errors, 0);
    assert_eq!(counters.held_overflow, 0);
    assert_eq!(counters.skipped_rule_hits, 0);
    Ok(())
}

#[test]
fn golden_events_keep_the_reference_facts() -> TestResult {
    // The facts that the map's own test checks, read back from the golden file.
    let mut lte_as_commands: u32 = 0;
    let null_algorithms: [(&str, &[&str]); 2] = [
        ("int_alg", &["INTEGRITY_ALG_EIA0", "INTEGRITY_ALG_NIA0"]),
        (
            "enc_alg",
            &["CIPHER_ALG_EEA0", "CIPHER_ALG_NEA0", "CIPHER_ALG_A5_0"],
        ),
    ];
    for line in REFERENCE_EVENTS.lines() {
        let event: serde_json::Value = serde_json::from_str(line)?;
        let fields = event.get("fields").must()?;
        for (name, nulls) in null_algorithms {
            if let Some(value) = fields.get(name).and_then(|v| v.as_str()) {
                assert!(
                    !nulls.contains(&value),
                    "benign capture shows a null algorithm"
                );
            }
        }
        if fields.get("int_alg").is_some() && fields.get("accepted").is_none() {
            assert_eq!(fields.get("net_type"), Some(&json!("NET_TYPE_LTE")));
            assert_eq!(fields.get("int_alg"), Some(&json!("INTEGRITY_ALG_EIA2")));
            assert_eq!(fields.get("enc_alg"), Some(&json!("CIPHER_ALG_EEA2")));
            lte_as_commands = lte_as_commands.saturating_add(1);
        }
        // Benign captures fire no anomaly rule.
        assert!(fields.get("anomaly").is_none());
        assert!(fields.get("pre_security").is_none());
    }
    assert_eq!(
        lte_as_commands, 2,
        "both LTE security mode commands are enriched"
    );
    Ok(())
}

/// Builds a `0x99` frame: width `width`, the arguments in `width` bytes each.
fn compact(diag_time: u64, hash: u32, selector: [u8; 2], width: u8, args: &[u32]) -> Vec<u8> {
    let count = u8::try_from(args.len()).unwrap_or(u8::MAX) & 0x0F;
    let mut frame = vec![0x99, 0x00, width.wrapping_shl(4) | count, 0x00];
    frame.extend_from_slice(&diag_time.to_le_bytes());
    frame.extend_from_slice(&hash.to_le_bytes());
    frame.extend_from_slice(&selector);
    for arg in args {
        let bytes = arg.to_le_bytes();
        frame.extend_from_slice(bytes.get(..usize::from(width)).unwrap_or(&bytes));
    }
    frame
}

/// Builds a `0x9D` text frame with Mtrace client id `client` and a 48-bit tick.
fn mtrace(tick: u64, hash: u32, client: u16, args: &[u32]) -> Vec<u8> {
    let count = u8::try_from(args.len()).unwrap_or(u8::MAX);
    let [c0, c1] = client.wrapping_shl(6).to_le_bytes();
    let mut frame = vec![0x9D, 0xE5, c0, c1, 0x13u8.saturating_add(count), 0x80];
    let [t0, t1, t2, t3, t4, t5, _, _] = tick.to_le_bytes();
    frame.extend_from_slice(&[t4, t5]);
    frame.extend_from_slice(&[t0, t1, t2, t3]);
    frame.extend_from_slice(&hash.to_le_bytes());
    for arg in args {
        frame.extend_from_slice(&arg.to_le_bytes());
    }
    frame
}

const ID_REQUEST: (&str, &str) = (
    "mm5g_security.c",
    "DS: SUB %d =MM5G= Received IDENTITY_REQUEST message. type=%d, switching_off=%d",
);
const ID_RESPONSE: (&str, &str) = (
    "mm5g_security.c",
    "DS: SUB %d =MM5G= Sending IDENTITY RESPONSE type %d",
);
const GSM_L1: (&str, &str) = (
    "rr_l1_send.c",
    "gs%d:Starting L1 (gsm_only: %d, x2g_resel: %d, x2g_cco: %d, x2g_ho: %d, x2g_redir: %d)",
);
const OEM_HASH: u32 = 2_000_000;

#[test]
fn frames_through_the_decoder_and_the_interpreter_give_the_expected_events() -> TestResult {
    let mut table = TableBuilder::default();
    let id_request = table.hash(ID_REQUEST.0, ID_REQUEST.1)?;
    let id_response = table.hash(ID_RESPONSE.0, ID_RESPONSE.1)?;
    let gsm_l1 = table.hash(GSM_L1.0, GSM_L1.1)?;
    let main = QdbIndex::from_text(
        QdbGuid::parse(crate::support::MAIN_GUID)?,
        main_sha256()?,
        table.text(crate::support::MAIN_GUID)?,
    )?;
    let oem_text = format!(
        "<GUID> {OEM_GUID} <\\GUID> \n<Version> 00.10.00 <\\Version> \n<Content> \n\
         {OEM_HASH}:8:0:1:oem_only.c:OEM only %d\n<\\Content> \n<MtraceContent> \n\
         <\\MtraceContent> \n"
    );
    let oem = QdbIndex::from_text(
        QdbGuid::parse(OEM_GUID)?,
        sha256(oem_text.as_bytes()),
        oem_text.into_bytes(),
    )?;
    let set = Arc::new(QdbSet::new(vec![main, oem])?);
    let mut decoder = F3Decoder::new(Arc::clone(&set))?;
    let stats = Arc::new(MapStats::default());
    let mut mapper = F3Mapper::new(reference_map()?, set, Arc::clone(&stats))?;

    let frames: [(Vec<u8>, i64); 4] = [
        // SIM 1, concealed identity (type 1) asked.
        (mtrace(19_200_000, id_request, 7, &[1, 1, 0]), 1_000),
        // The response 200 ms later fills in `responded`.
        (mtrace(23_040_000, id_response, 7, &[1, 1]), 1_200),
        // GSM layer 1 starts for a redirect (last argument 1).
        (
            compact(0x5_0000, gsm_l1, MAIN_SELECTOR, 4, &[1, 0, 0, 0, 0, 1]),
            1_300,
        ),
        // A message of the OEM database that no rule names.
        (compact(0x6_0000, OEM_HASH, OEM_SELECTOR, 4, &[3]), 1_400),
    ];
    let clock = ClockFit::new(NS_PER_TICK)?;
    let ctx = NormalizeContext::new(&clock);
    let mut out = Vec::new();
    for (frame, t_ms) in &frames {
        let record = decoder.decode_frame(frame, ms(*t_ms))?.must()?;
        mapper.normalize(&Record::F3(record), &ctx, &mut out)?;
    }
    assert_eq!(
        out.len(),
        1,
        "only the network type change goes out at once"
    );
    assert_eq!(
        mapper.waiting(),
        1,
        "the identity request waits for its response window"
    );
    mapper.flush(&mut out);
    assert_eq!(out.len(), 2);

    let change = out.first().must()?;
    assert_eq!(body_name(change)?, "NetTypeChanged");
    assert_eq!(
        fields_of(change)?,
        json!({"reason": "REASON_REDIRECT", "to_net_type": "NET_TYPE_GSM"})
    );
    assert_eq!(change.confidence, low(), "the 2G redirect rule is pending");
    assert_eq!(change.sim, -1);
    assert_eq!(change.seq, 1);
    assert_eq!(change.ts_elapsed_ns, ms(1_300));

    let request = out.get(1).must()?;
    assert_eq!(body_name(request)?, "IdentityRequested");
    assert_eq!(
        fields_of(request)?,
        json!({
            "identity_type": "IDENTITY_TYPE_SUCI",
            "layer": "LAYER_NAS",
            "net_type": "NET_TYPE_NR_SA",
            "responded": true
        })
    );
    assert_eq!(request.confidence, medium());
    assert_eq!(request.sim, 1, "the SIM comes from the DS: SUB argument");
    assert_eq!(request.seq, 2);
    assert_eq!(request.ts_elapsed_ns, ms(1_000));
    assert_eq!(request.backend, "qualcomm");

    let counters = stats.snapshot();
    assert_eq!(counters.records, 4);
    assert_eq!(counters.unmatched, 1, "the OEM message is unmatched");
    // The map does not list the OEM database digest, so its record gets no template. That
    // record is the one unmatched record, so `unmatched` (which includes it) stays 1.
    assert_eq!(counters.no_template, 1);
    assert_eq!(counters.enrich_applied, 1);
    assert_eq!(counters.events, 2);
    assert_eq!(counters.pending_events, 1);
    Ok(())
}
