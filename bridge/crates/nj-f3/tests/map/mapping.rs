//! Matching, conditions, value tables, enrich windows, pending rules, the SIM, unmatched counts
//! and the bounds.

use std::sync::Arc;

use nj_core::{ClockFit, MetaRecord, Normalize, NormalizeContext, Record, RecordTime};
use nj_f3::decode::NS_PER_TICK;
use nj_f3::map::fields::{BodyKind, FieldValue, Kind, TYPED_FIELDS, apply, field_kind};
use nj_f3::map::glob::{GlobMatch, glob};
use nj_f3::map::{
    F3Map, F3Mapper, MAX_CACHE_ENTRIES, MAX_HELD, MAX_TEMPLATE_BYTES, MapStats, signed_view,
};
use nj_f3::qdb::{QdbGuid, QdbIndex, QdbSet};
use nj_proto::v1::NormalizedEvent;
use serde_json::json;

type Events = Vec<NormalizedEvent>;

use crate::support::{
    Bench, MAIN_GUID, Must, OEM_GUID, OTHER_SHA256, TableBuilder, TestResult, body_name,
    compact_record, fields_of, low, main_sha256, map_json, medium, ms, mtrace_record,
    reference_map,
};

const GSM_L1: (&str, &str) = (
    "rr_l1_send.c",
    "gs%d:Starting L1 (gsm_only: %d, x2g_resel: %d, x2g_cco: %d, x2g_ho: %d, x2g_redir: %d)",
);
const NR_REL: (&str, &str) = (
    "nr5g_rrc_crp.c",
    "CRP: Sent NR5G_RRC_CONN_REL_IND to NAS, rel_reason %d, redir_net_type %d",
);
const NR_REL_MM: (&str, &str) = (
    "mm5g_connection_handler.c",
    "DS: SUB %d =MM5G= NR5G_RRC_CONN_REL_IND: conn_state=%d, rel_reason=%d, redirected_net_type=%d, waitTime - %d",
);
const PAGE_UEID: (&str, &str) = (
    "nr5g_rrc_paging.c",
    "RRC PAGING: UE ID (5G-S-TMSI), amf_pointer = %d, amf_set_id = %d, tmsi_5g = %d",
);
const PAGE_IMSI: (&str, &str) = (
    "nr5g_rrc_paging.c",
    "RRC PAGING: UE ID (IMSI), mcc_len = %d",
);
const PAGE_DLM: (&str, &str) = (
    "nr5g_rrc_paging.c",
    "Received NR5G_RRC_PAGING_DLM in state - %d ",
);
const LTE_ENC: (&str, &str) = (
    "lte_rrc_sec.c",
    "Initial Security Activation: copy comp K-RRC-enc. Ciphering Algo = %d",
);
const REG_REJ: (&str, &str) = (
    "cmss_c.c",
    "REG_REJECT_IND: domain %d, cause %d, net_type %d, tac %d, stack2_oper %d, sub %d",
);
const ID_REQ: (&str, &str) = (
    "mm5g_security.c",
    "DS: SUB %d =MM5G= Received IDENTITY_REQUEST message. type=%d, switching_off=%d",
);
const ID_RSP: (&str, &str) = (
    "mm5g_security.c",
    "DS: SUB %d =MM5G= Sending IDENTITY RESPONSE type %d",
);
const UNKNOWN: (&str, &str) = ("other.c", "nothing maps this %d");

const ALL: [(&str, &str); 11] = [
    GSM_L1, NR_REL, NR_REL_MM, PAGE_UEID, PAGE_IMSI, PAGE_DLM, LTE_ENC, REG_REJ, ID_REQ, ID_RSP,
    UNKNOWN,
];

fn reference_bench() -> TestResult<Bench> {
    Bench::new(reference_map()?, &ALL)
}

fn feed(bench: &mut Bench, template: (&str, &str), args: &[i64], t_ms: i64) -> TestResult<Events> {
    bench.feed(template.0, template.1, args, t_ms)
}

/// The single event that a record sends at once.
fn single(events: Events) -> TestResult<NormalizedEvent> {
    assert_eq!(
        events.len(),
        1,
        "expected exactly one event, got {events:?}"
    );
    events.into_iter().next().must()
}

#[test]
fn the_first_rule_whose_condition_holds_takes_the_record() -> TestResult {
    let mut bench = reference_bench()?;
    // gsm stack, gsm_only, resel, cco, ho, redir.
    let cases: [(&[i64], serde_json::Value); 5] = [
        (
            &[1, 0, 0, 0, 0, 1],
            json!({"reason": "REASON_REDIRECT", "to_net_type": "NET_TYPE_GSM"}),
        ),
        (
            &[1, 0, 1, 0, 0, 0],
            json!({"reason": "REASON_RESELECTION", "to_net_type": "NET_TYPE_GSM"}),
        ),
        (
            &[1, 0, 0, 0, 1, 0],
            json!({"reason": "REASON_HANDOVER", "to_net_type": "NET_TYPE_GSM"}),
        ),
        (
            &[1, 0, 1, 0, 0, 1],
            json!({"reason": "REASON_REDIRECT", "to_net_type": "NET_TYPE_GSM"}),
        ),
        (&[1, 1, 0, 0, 0, 0], json!({"to_net_type": "NET_TYPE_GSM"})),
    ];
    for (t_ms, (args, want)) in (10_i64..).step_by(10).zip(cases) {
        let event = single(feed(&mut bench, GSM_L1, args, t_ms)?)?;
        assert_eq!(body_name(&event)?, "NetTypeChanged");
        assert_eq!(fields_of(&event)?, want);
    }
    assert_eq!(bench.stats.snapshot().events, 5);
    Ok(())
}

#[test]
fn the_2g_redirect_rule_emits_a_network_type_change_to_2g_with_low_confidence() -> TestResult {
    let mut bench = reference_bench()?;
    let event = single(feed(&mut bench, GSM_L1, &[1, 0, 0, 0, 0, 1], 5)?)?;
    assert_eq!(body_name(&event)?, "NetTypeChanged");
    assert_eq!(
        fields_of(&event)?,
        json!({"reason": "REASON_REDIRECT", "to_net_type": "NET_TYPE_GSM"})
    );
    assert_eq!(
        event.confidence,
        low(),
        "a pending rule is never verdict-grade"
    );
    assert_eq!(bench.stats.snapshot().pending_events, 1);
    Ok(())
}

#[test]
fn a_condition_compares_the_signed_and_the_unsigned_reading() -> TestResult {
    let mut bench = reference_bench()?;
    // redir_net_type -1 (0xFFFFFFFF): a plain release, proven.
    let release = single(feed(&mut bench, NR_REL, &[50, -1], 0)?)?;
    assert_eq!(body_name(&release)?, "GenericEvent");
    assert_eq!(
        fields_of(&release)?,
        json!({"fields": {"net_type": "NET_TYPE_NR_SA"}, "type": "rrc.conn_release"})
    );
    assert_eq!(release.confidence, medium());
    // A redirect target: the redirect rule (pending) waits 50 ms for the NAS line.
    assert!(feed(&mut bench, NR_REL, &[50, 3], 100)?.is_empty());
    // The NAS line is of SIM 1 (`DS: SUB 1`); the RRC release carries no SIM. A known SIM
    // never pairs with an unknown one, so the line does not change the event: the release
    // reason stays the RRC value 50, and the line is counted as a dropped enrich.
    assert!(feed(&mut bench, NR_REL_MM, &[1, 2, 77, 3, 0], 110)?.is_empty());
    let redirect = single(bench.flush())?;
    assert_eq!(body_name(&redirect)?, "RedirectObserved");
    assert_eq!(
        fields_of(&redirect)?,
        json!({
            "kind": "KIND_CONNECTION_RELEASE",
            "release_reason": 50,
            "source_net_type": "NET_TYPE_NR_SA"
        })
    );
    assert_eq!(redirect.confidence, low());
    assert_eq!(redirect.ts_elapsed_ns, ms(100));
    assert_eq!(redirect.sim, -1);
    let counters = bench.stats.snapshot();
    assert_eq!(counters.enrich_applied, 0);
    assert_eq!(counters.enrich_dropped, 1);
    Ok(())
}

#[test]
fn a_condition_on_a_missing_argument_is_false() -> TestResult {
    let mut bench = reference_bench()?;
    // Only one argument: neither `redir == -1` nor `redir != -1` holds.
    assert!(feed(&mut bench, NR_REL, &[50], 0)?.is_empty());
    assert!(bench.flush().is_empty());
    let counters = bench.stats.snapshot();
    assert_eq!(counters.unmatched, 1);
    assert_eq!(counters.taken, 0);
    Ok(())
}

#[test]
fn identity_paging_carries_matched_self_and_pending_paging_is_low_confidence() -> TestResult {
    let mut bench = reference_bench()?;
    let tmsi = single(feed(&mut bench, PAGE_UEID, &[0, 0, 0], 0)?)?;
    assert_eq!(
        fields_of(&tmsi)?,
        json!({
            "id_type": "IDENTITY_TYPE_FIVE_G_S_TMSI",
            "matched_self": true,
            "net_type": "NET_TYPE_NR_SA"
        })
    );
    assert_eq!(tmsi.confidence, medium());

    let imsi = single(feed(&mut bench, PAGE_IMSI, &[3], 10)?)?;
    assert_eq!(
        fields_of(&imsi)?,
        json!({"id_type": "IDENTITY_TYPE_IMSI", "matched_self": true, "net_type": "NET_TYPE_NR_SA"})
    );
    assert_eq!(
        imsi.confidence,
        low(),
        "permanent identity paging is not proven yet"
    );

    // A plain paging message is not about this phone's identity.
    let plain = single(feed(&mut bench, PAGE_DLM, &[1], 20)?)?;
    assert_eq!(fields_of(&plain)?, json!({"net_type": "NET_TYPE_NR_SA"}));
    Ok(())
}

#[test]
fn value_tables_map_known_codes_and_leave_unknown_codes_unknown() -> TestResult {
    let mut bench = reference_bench()?;
    let mut t_ms: i64 = 0;
    let mut cipher_for = |code: i64| -> TestResult<serde_json::Value> {
        t_ms = t_ms.saturating_add(1_000);
        assert!(
            feed(&mut bench, LTE_ENC, &[code], t_ms)?.is_empty(),
            "the event waits 200 ms"
        );
        let event = single(bench.flush())?;
        Ok(fields_of(&event)?
            .get("enc_alg")
            .cloned()
            .unwrap_or(json!(null)))
    };
    assert_eq!(cipher_for(2)?, json!("CIPHER_ALG_EEA1"));
    assert_eq!(cipher_for(3)?, json!("CIPHER_ALG_EEA2"));
    assert_eq!(cipher_for(7)?, json!(null));
    assert_eq!(cipher_for(-1)?, json!(null));
    Ok(())
}

#[test]
fn raw_values_fill_numeric_fields_and_negative_values_stay_unknown() -> TestResult {
    let mut bench = reference_bench()?;
    let reject = single(feed(&mut bench, REG_REJ, &[1, 21, 0, 0, 0, 0], 0)?)?;
    assert_eq!(
        fields_of(&reject)?,
        json!({"cause": 21, "net_type": "NET_TYPE_GSM"})
    );
    // Network code 5 is not in the table, and a negative cause does not fit an unsigned field.
    let unknown = single(feed(&mut bench, REG_REJ, &[1, -5, 5, 0, 0, 0], 10)?)?;
    assert_eq!(fields_of(&unknown)?, json!({}));
    assert_eq!(body_name(&unknown)?, "RejectReceived");
    Ok(())
}

#[test]
fn table_keys_and_conditions_also_match_the_unsigned_reading() -> TestResult {
    let rules = r#"
        {"id":"big","file":"a.c","pattern":"big %d","args":{"a":0},"when":"a == 4294967295",
         "emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_LTE"}},"verified":"proven"},
        {"id":"table","file":"a.c","pattern":"table %d","args":{"a":0},
         "values":{"a":{"-1":"IDENTITY_TYPE_IMSI","4000000000":"IDENTITY_TYPE_TMSI"}},
         "emit":{"type":"PagingObserved","fields":{"id_type":{"arg":"a"}}},"verified":"proven"},
        {"id":"not_minus_one","file":"a.c","pattern":"neq %d","args":{"a":0},"when":"a != -1",
         "emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_GSM"}},"verified":"proven"}
    "#;
    let mut bench = Bench::from_json(
        &map_json(rules),
        &[("a.c", "big %d"), ("a.c", "table %d"), ("a.c", "neq %d")],
    )?;
    assert_eq!(single(bench.feed("a.c", "big %d", &[-1], 0)?)?.seq, 1);
    let signed = single(bench.feed("a.c", "table %d", &[-1], 1)?)?;
    assert_eq!(
        fields_of(&signed)?,
        json!({"id_type": "IDENTITY_TYPE_IMSI"})
    );
    let unsigned = single(bench.feed("a.c", "table %d", &[4_000_000_000], 2)?)?;
    assert_eq!(
        fields_of(&unsigned)?,
        json!({"id_type": "IDENTITY_TYPE_TMSI"})
    );
    // 0xFFFFFFFF reads as -1, so `a != -1` does not hold.
    assert!(bench.feed("a.c", "neq %d", &[4_294_967_295], 3)?.is_empty());
    assert_eq!(single(bench.feed("a.c", "neq %d", &[5], 4)?)?.seq, 4);
    Ok(())
}

#[test]
fn signed_reading_follows_the_argument_width() {
    assert_eq!(signed_view(0xFF, 1), -1);
    assert_eq!(signed_view(0x7F, 1), 127);
    assert_eq!(signed_view(0xFFFF, 2), -1);
    assert_eq!(signed_view(0x8000, 2), -32_768);
    assert_eq!(signed_view(0xFFFF_FFFF, 4), -1);
    assert_eq!(signed_view(0x7FFF_FFFF, 4), 2_147_483_647);
    assert_eq!(signed_view(u64::MAX, 8), -1);
    assert_eq!(signed_view(0xFF_FFFF, 3), 0xFF_FFFF);
    assert_eq!(signed_view(5, 0), 5);
}

#[test]
fn an_enrich_line_fills_the_newest_event_inside_its_window_only() -> TestResult {
    let mut bench = reference_bench()?;
    // A response without a request is dropped.
    assert!(feed(&mut bench, ID_RSP, &[0, 1], 0)?.is_empty());
    // Two requests; the response fills the newer one.
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 100)?.is_empty());
    assert!(feed(&mut bench, ID_REQ, &[0, 2, 0], 200)?.is_empty());
    // At 1200 ms the older request's window (ends at 1100 ms) has passed, so it goes out first.
    // The response is exactly 1000 ms after the newer request: inside its window.
    let older = single(feed(&mut bench, ID_RSP, &[0, 1], 1_200)?)?;
    let newer = single(bench.flush())?;
    assert_eq!(fields_of(&older)?.get("responded"), None);
    assert_eq!(
        fields_of(&older)?.get("identity_type"),
        Some(&json!("IDENTITY_TYPE_SUCI"))
    );
    assert_eq!(fields_of(&newer)?.get("responded"), Some(&json!(true)));
    assert_eq!(
        fields_of(&newer)?.get("identity_type"),
        Some(&json!("IDENTITY_TYPE_FIVE_G_GUTI"))
    );
    assert!(older.seq < newer.seq);

    // One millisecond late: dropped, the request stays unanswered.
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 10_000)?.is_empty());
    let late = feed(&mut bench, ID_RSP, &[0, 1], 11_001)?;
    assert_eq!(late.len(), 1, "the late line first sends the request");
    assert_eq!(fields_of(late.first().must()?)?.get("responded"), None);
    let counters = bench.stats.snapshot();
    assert_eq!(counters.enrich_applied, 1);
    assert_eq!(counters.enrich_dropped, 2);
    Ok(())
}

#[test]
fn an_enrich_line_older_than_its_target_is_dropped() -> TestResult {
    let mut bench = reference_bench()?;
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 500)?.is_empty());
    // Frames can arrive out of order: this line is 10 ms older than the request.
    assert!(feed(&mut bench, ID_RSP, &[0, 1], 490)?.is_empty());
    let request = single(bench.flush())?;
    assert_eq!(fields_of(&request)?.get("responded"), None);
    assert_eq!(bench.stats.snapshot().enrich_dropped, 1);
    Ok(())
}

#[test]
fn a_waiting_event_goes_out_when_a_later_record_passes_its_window() -> TestResult {
    let mut bench = reference_bench()?;
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 0)?.is_empty());
    // At exactly the end of the window the request still waits.
    let at_end = single(feed(&mut bench, PAGE_DLM, &[1], 1_000)?)?;
    assert_eq!(body_name(&at_end)?, "PagingObserved");
    assert_eq!(at_end.seq, 1);
    assert_eq!(bench.mapper.waiting(), 1);
    let out = feed(&mut bench, PAGE_DLM, &[1], 1_001)?;
    assert_eq!(out.len(), 2);
    let request = out.first().must()?;
    let paging = out.get(1).must()?;
    assert_eq!(body_name(request)?, "IdentityRequested");
    assert_eq!(request.seq, 2);
    assert_eq!(body_name(paging)?, "PagingObserved");
    assert_eq!(paging.seq, 3, "sequence numbers rise in send order");
    assert_eq!(bench.mapper.waiting(), 0);
    Ok(())
}

#[test]
fn a_pending_enrich_rule_lowers_the_target_confidence() -> TestResult {
    let rules = r#"
        {"id":"smc","file":"a.c","pattern":"smc","emit":{"type":"SecurityModeObserved",
         "fields":{"layer":"LAYER_AS"}},"verified":"proven"},
        {"id":"smc_ok","file":"a.c","pattern":"ok","enrich":{"of":"smc","within_ms":100,
         "fields":{"accepted":true}},"verified":"proven"},
        {"id":"smc_alg","file":"a.c","pattern":"alg %d","args":{"a":0},
         "values":{"a":{"2":"CIPHER_ALG_EEA1"}},
         "enrich":{"of":"smc","within_ms":100,"fields":{"enc_alg":{"arg":"a"}}},
         "verified":"pending"}
    "#;
    let templates = [("a.c", "smc"), ("a.c", "ok"), ("a.c", "alg %d")];
    let mut bench = Bench::from_json(&map_json(rules), &templates)?;
    assert!(bench.feed("a.c", "smc", &[], 0)?.is_empty());
    assert!(bench.feed("a.c", "ok", &[], 10)?.is_empty());
    let proven = single(bench.flush())?;
    assert_eq!(
        proven.confidence,
        medium(),
        "a proven enrich keeps the confidence"
    );
    assert_eq!(
        fields_of(&proven)?,
        json!({"accepted": true, "layer": "LAYER_AS"})
    );

    assert!(bench.feed("a.c", "smc", &[], 1_000)?.is_empty());
    assert!(bench.feed("a.c", "alg %d", &[2], 1_010)?.is_empty());
    let lowered = single(bench.flush())?;
    assert_eq!(lowered.confidence, low());
    assert_eq!(
        fields_of(&lowered)?,
        json!({"enc_alg": "CIPHER_ALG_EEA1", "layer": "LAYER_AS"})
    );
    Ok(())
}

#[test]
fn generic_events_take_constant_and_argument_entries_as_text() -> TestResult {
    let rules = r#"
        {"id":"g","file":"a.c","pattern":"g %d","args":{"c":0},"emit":{"type":"GenericEvent",
         "fields":{"type":"test.kind","fields":{"flag":true,"n":7,"skip":null,"name":"x"},
         "code":{"arg":"c"}}},"verified":"proven"},
        {"id":"g_more","file":"a.c","pattern":"more %d","args":{"v":0},
         "enrich":{"of":"g","within_ms":10,"fields":{"extra":{"arg":"v"}}},"verified":"proven"}
    "#;
    let mut bench = Bench::from_json(&map_json(rules), &[("a.c", "g %d"), ("a.c", "more %d")])?;
    assert!(bench.feed("a.c", "g %d", &[-5], 0)?.is_empty());
    assert!(bench.feed("a.c", "more %d", &[9], 5)?.is_empty());
    let event = single(bench.flush())?;
    assert_eq!(
        fields_of(&event)?,
        json!({
            "fields": {"code": "-5", "extra": "9", "flag": "true", "n": "7", "name": "x"},
            "type": "test.kind"
        })
    );
    Ok(())
}

#[test]
fn the_sim_comes_from_the_frame_or_the_dual_sim_prefix_and_filters_rules() -> TestResult {
    let mut bench = reference_bench()?;
    let sub1 = single(feed(&mut bench, REG_REJ, &[1, 21, 0, 0, 0, 0], 0)?)?;
    assert_eq!(sub1.sim, -1, "no DS: SUB prefix and no frame SIM");
    assert!(feed(&mut bench, ID_REQ, &[1, 1, 0], 10)?.is_empty());
    assert!(feed(&mut bench, ID_REQ, &[9, 1, 0], 20)?.is_empty());
    let out = bench.flush();
    let sims: Vec<i32> = out.iter().map(|event| event.sim).collect();
    assert_eq!(sims, [1, -1], "SUB 9 is not a SIM index");

    // The frame's subscription ID wins over the prefix.
    let hash = bench.table.find(ID_REQ.0, ID_REQ.1)?;
    let mut record = compact_record(hash, bench.sha256, &[1, 1, 0]);
    record.sub_id = Some(0);
    let mut sink = Vec::new();
    bench.mapper.map_record(&record, ms(100), &mut sink);
    bench.mapper.flush(&mut sink);
    assert_eq!(sink.first().must()?.sim, 0);

    let rules = r#"
        {"id":"sim_one","file":"a.c","pattern":"DS: SUB %d x","sim":1,
         "emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_LTE"}},"verified":"proven"},
        {"id":"sim_any","file":"a.c","pattern":"plain %d","sim":"any",
         "emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_GSM"}},"verified":"proven"},
        {"id":"sim_zero","file":"a.c","pattern":"plain %d","sim":0,
         "emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_UMTS"}},"verified":"proven"}
    "#;
    let templates = [("a.c", "DS: SUB %d x"), ("a.c", "plain %d")];
    let mut filtered = Bench::from_json(&map_json(rules), &templates)?;
    assert!(
        filtered.feed("a.c", "DS: SUB %d x", &[0], 0)?.is_empty(),
        "SIM 0 is filtered out"
    );
    assert_eq!(
        single(filtered.feed("a.c", "DS: SUB %d x", &[1], 1)?)?.sim,
        1
    );
    // `any` takes a record whose SIM is unknown.
    assert_eq!(single(filtered.feed("a.c", "plain %d", &[0], 2)?)?.sim, -1);
    assert_eq!(filtered.stats.snapshot().unmatched, 1);
    Ok(())
}

#[test]
fn records_without_a_template_or_rule_are_counted_as_unmatched() -> TestResult {
    let mut bench = reference_bench()?;
    assert!(feed(&mut bench, UNKNOWN, &[1], 0)?.is_empty());

    let known = bench.table.find(PAGE_DLM.0, PAGE_DLM.1)?;
    let mut no_digest = compact_record(known, bench.sha256, &[1]);
    no_digest.qdb_sha256 = None;
    let other_digest = compact_record(known, [0x22; 32], &[1]);
    let unknown_hash = compact_record(7, bench.sha256, &[1]);
    let mut other_type = compact_record(known, bench.sha256, &[1]);
    other_type.frame_type = 0x10;
    let mut out = Vec::new();
    for record in [&no_digest, &other_digest, &unknown_hash, &other_type] {
        assert_eq!(bench.mapper.map_record(record, ms(10), &mut out), 0);
    }
    // The same template through the `0x9D` section is matched.
    let mtrace = mtrace_record(known, bench.sha256, &[1]);
    assert_eq!(bench.mapper.map_record(&mtrace, ms(20), &mut out), 1);

    let counters = bench.stats.snapshot();
    assert_eq!(counters.records, 6);
    assert_eq!(counters.unmatched, 5);
    assert_eq!(counters.no_template, 4);
    assert_eq!(counters.taken, 1);
    assert_eq!(bench.stats.unmatched_u32(), 5);
    Ok(())
}

#[test]
fn other_record_kinds_are_ignored() -> TestResult {
    let mut bench = reference_bench()?;
    let clock = ClockFit::new(NS_PER_TICK)?;
    let ctx = NormalizeContext::new(&clock);
    let mut out = Vec::new();
    let meta = Record::Meta(MetaRecord::new(RecordTime::received(5)));
    assert_eq!(bench.mapper.normalize(&meta, &ctx, &mut out)?, 0);
    assert!(out.is_empty());
    assert_eq!(bench.stats.snapshot().records, 0);
    Ok(())
}

#[test]
fn the_wait_queue_is_bounded_and_sends_the_oldest_first() -> TestResult {
    let rules = r#"
        {"id":"slow","file":"a.c","pattern":"slow %d","args":{"n":0},
         "emit":{"type":"RejectReceived","fields":{"cause":{"arg":"n"}}},"verified":"proven"},
        {"id":"slow_more","file":"a.c","pattern":"never","enrich":{"of":"slow","within_ms":60000,
         "fields":{"protected":true}},"verified":"proven"}
    "#;
    let mut bench = Bench::from_json(&map_json(rules), &[("a.c", "slow %d"), ("a.c", "never")])?;
    for n in 0..MAX_HELD {
        assert!(
            bench
                .feed("a.c", "slow %d", &[i64::try_from(n)?], 0)?
                .is_empty()
        );
    }
    let early = single(bench.feed("a.c", "slow %d", &[999], 0)?)?;
    assert_eq!(
        fields_of(&early)?,
        json!({}),
        "the oldest event (cause 0) goes out first"
    );
    assert_eq!(early.seq, 1);
    assert_eq!(bench.mapper.waiting(), MAX_HELD);
    assert_eq!(bench.stats.snapshot().held_overflow, 1);
    let rest = bench.flush();
    assert_eq!(rest.len(), MAX_HELD);
    assert_eq!(fields_of(rest.last().must()?)?, json!({"cause": 999}));
    Ok(())
}

#[test]
fn templates_over_the_length_cap_match_nothing() -> TestResult {
    let long = format!("{}%d", "x".repeat(MAX_TEMPLATE_BYTES));
    let rules = concat!(
        r#"{"id":"all","file":"*","pattern":"*","#,
        r#""emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_LTE"}},"#,
        r#""verified":"proven"}"#
    );
    let mut bench = Bench::from_json(
        &map_json(rules),
        &[("a.c", long.as_str()), ("a.c", "short")],
    )?;
    assert!(bench.feed("a.c", &long, &[], 0)?.is_empty());
    assert_eq!(single(bench.feed("a.c", "short", &[], 1)?)?.seq, 1);
    let counters = bench.stats.snapshot();
    assert_eq!(counters.too_long, 1);
    assert_eq!(counters.unmatched, 1);
    Ok(())
}

#[test]
fn the_match_cache_starts_again_when_full() -> TestResult {
    let rules = concat!(
        r#"{"id":"none","file":"a.c","pattern":"never","#,
        r#""emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_LTE"}},"#,
        r#""verified":"proven"}"#
    );
    let templates: Vec<String> = (0..=MAX_CACHE_ENTRIES)
        .map(|n| format!("t{n} %d"))
        .collect();
    let pairs: Vec<(&str, &str)> = templates.iter().map(|t| ("a.c", t.as_str())).collect();
    let mut bench = Bench::from_json(&map_json(rules), &pairs)?;
    for template in &templates {
        assert!(bench.feed("a.c", template, &[1], 0)?.is_empty());
    }
    let counters = bench.stats.snapshot();
    assert_eq!(counters.cache_resets, 1);
    assert_eq!(counters.unmatched, u64::try_from(templates.len())?);
    Ok(())
}

#[test]
fn wildcard_matching_stops_at_its_step_cap() {
    // One star and a long literal: every shift compares the whole literal again.
    let pattern = format!("*{}b", "a".repeat(510));
    let text = "a".repeat(100_000);
    assert_eq!(glob(pattern.as_bytes(), text.as_bytes()), GlobMatch::Budget);
    // The longest real case, a 512-byte pattern on a 4096-byte template, stays below the cap.
    let real_pattern = format!("*{}b", "a".repeat(510));
    let real_text = "a".repeat(4_096);
    assert_eq!(
        glob(real_pattern.as_bytes(), real_text.as_bytes()),
        GlobMatch::No
    );
    assert_eq!(glob(b"*a*b", b"xaxb"), GlobMatch::Yes);
}

#[test]
fn every_typed_field_has_a_kind_and_can_be_written() -> TestResult {
    for (body, name) in TYPED_FIELDS {
        let kind = field_kind(*body, name).must()?;
        let value = match kind {
            Kind::Enum(_) => FieldValue::Enum(1),
            Kind::Bool => FieldValue::Bool(true),
            Kind::U32 | Kind::I64 => FieldValue::Int(1),
            Kind::Str => FieldValue::Str("1".to_owned()),
            other => return Err(format!("{name} has the generic kind {other:?}").into()),
        };
        let mut payload = body.empty_body();
        assert!(
            apply(&mut payload, name, &value),
            "{name} could not be written"
        );
        assert_ne!(payload, body.empty_body(), "{name} did not change the body");
        // A value of the wrong type is refused and changes nothing.
        let mut untouched = body.empty_body();
        assert!(!apply(
            &mut untouched,
            name,
            &FieldValue::Entries(Vec::new())
        ));
        assert_eq!(untouched, body.empty_body());
    }
    for body in BodyKind::ALL {
        if body != BodyKind::GenericEvent {
            assert_eq!(field_kind(body, "no_such_field"), None);
        }
        assert_eq!(BodyKind::from_type_name(body.type_name()), Some(body));
    }
    assert_eq!(BodyKind::from_type_name("CellObserved"), None);
    Ok(())
}

#[test]
fn interpreters_share_one_counter_set() -> TestResult {
    let bench = reference_bench()?;
    let shared: Arc<MapStats> = Arc::clone(&bench.stats);
    let table_set = bench.table.set(bench.sha256)?;
    let mut second = F3Mapper::new(reference_map()?, table_set, Arc::clone(&shared))?;
    let hash = bench.table.find(PAGE_DLM.0, PAGE_DLM.1)?;
    let mut out = Vec::new();
    second.map_record(&compact_record(hash, bench.sha256, &[1]), 0, &mut out);
    assert_eq!(bench.mapper.stats().snapshot().events, 1);
    assert_eq!(second.map().id(), "mpss-de-7.0");
    Ok(())
}

#[test]
fn poll_releases_a_waiting_event_after_silence() -> TestResult {
    let mut bench = reference_bench()?;
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 0)?.is_empty());
    let mut out = Vec::new();
    // At exactly the end of the window the request still waits.
    assert_eq!(bench.mapper.poll(ms(1_000), &mut out), 0);
    assert_eq!(bench.mapper.waiting(), 1);
    // One millisecond later, with no record in between, it goes out.
    assert_eq!(bench.mapper.poll(ms(1_001), &mut out), 1);
    assert_eq!(body_name(out.first().must()?)?, "IdentityRequested");
    assert_eq!(bench.mapper.waiting(), 0);

    // A time older than one seen before never holds a new event longer.
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 1_500)?.is_empty());
    assert_eq!(bench.mapper.poll(ms(200), &mut out), 0);
    assert_eq!(bench.mapper.poll(ms(2_501), &mut out), 1);
    let seqs: Vec<u64> = out.iter().map(|event| event.seq).collect();
    assert_eq!(seqs, [1, 2], "sequence numbers rise across polls");
    Ok(())
}

#[test]
fn flush_on_a_modem_restart_sends_waiting_events_and_stops_later_enrich() -> TestResult {
    let mut bench = reference_bench()?;
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 0)?.is_empty());
    // The modem restarts: the wiring flushes.
    let before = single(bench.flush())?;
    assert_eq!(fields_of(&before)?.get("responded"), None);
    assert_eq!(bench.mapper.waiting(), 0);
    // A response line after the restart, still inside the old window, changes nothing.
    assert!(feed(&mut bench, ID_RSP, &[0, 1], 10)?.is_empty());
    assert!(bench.flush().is_empty());
    let counters = bench.stats.snapshot();
    assert_eq!(counters.enrich_applied, 0);
    assert_eq!(counters.enrich_dropped, 1);
    Ok(())
}

#[test]
fn an_enrich_line_changes_only_an_event_of_the_same_sim() -> TestResult {
    let mut bench = reference_bench()?;
    // A request on SIM 0, then a newer one on SIM 1.
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 0)?.is_empty());
    assert!(feed(&mut bench, ID_REQ, &[1, 2, 0], 10)?.is_empty());
    // The SIM 0 response fills the SIM 0 request, not the newer SIM 1 request.
    assert!(feed(&mut bench, ID_RSP, &[0, 1], 20)?.is_empty());
    // A response whose SIM is not known (SUB 9 is not a SIM index) pairs with neither.
    assert!(feed(&mut bench, ID_RSP, &[9, 1], 30)?.is_empty());
    let out = bench.flush();
    assert_eq!(out.len(), 2);
    let sim0 = out.iter().find(|event| event.sim == 0).must()?;
    let sim1 = out.iter().find(|event| event.sim == 1).must()?;
    assert_eq!(fields_of(sim0)?.get("responded"), Some(&json!(true)));
    assert_eq!(fields_of(sim1)?.get("responded"), None);

    // A SIM 1 response with only a SIM 0 request waiting is dropped.
    assert!(feed(&mut bench, ID_REQ, &[0, 1, 0], 5_000)?.is_empty());
    assert!(feed(&mut bench, ID_RSP, &[1, 1], 5_010)?.is_empty());
    let alone = single(bench.flush())?;
    assert_eq!(alone.sim, 0);
    assert_eq!(fields_of(&alone)?.get("responded"), None);

    let counters = bench.stats.snapshot();
    assert_eq!(counters.enrich_applied, 1);
    assert_eq!(counters.enrich_dropped, 2);
    Ok(())
}

#[test]
fn a_known_sim_never_pairs_with_an_unknown_one() -> TestResult {
    // The target names no SIM (-1); the enrich line names SIM 0.
    let rules = r#"
        {"id":"smc","file":"a.c","pattern":"smc","emit":{"type":"SecurityModeObserved",
         "fields":{"layer":"LAYER_AS"}},"verified":"proven"},
        {"id":"smc_ok","file":"a.c","pattern":"DS: SUB %d ok","enrich":{"of":"smc","within_ms":100,
         "fields":{"accepted":true}},"verified":"proven"}
    "#;
    let templates = [("a.c", "smc"), ("a.c", "DS: SUB %d ok")];
    let mut bench = Bench::from_json(&map_json(rules), &templates)?;
    assert!(bench.feed("a.c", "smc", &[], 0)?.is_empty());
    assert!(bench.feed("a.c", "DS: SUB %d ok", &[0], 10)?.is_empty());
    let event = single(bench.flush())?;
    assert_eq!(event.sim, -1);
    assert_eq!(fields_of(&event)?, json!({"layer": "LAYER_AS"}));
    assert_eq!(bench.stats.snapshot().enrich_dropped, 1);
    Ok(())
}

#[test]
fn a_record_of_a_database_that_the_map_does_not_list_gets_no_template() -> TestResult {
    let rules = concat!(
        r#"{"id":"plain","file":"a.c","pattern":"plain %d","#,
        r#""emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_LTE"}},"#,
        r#""verified":"proven"}"#
    );
    let map = Arc::new(F3Map::parse(map_json(rules).as_bytes())?);
    let mut table = TableBuilder::default();
    let hash = table.hash("a.c", "plain %d")?;
    let main_digest = main_sha256()?;
    let main = QdbIndex::from_text(
        QdbGuid::parse(MAIN_GUID)?,
        main_digest,
        table.text(MAIN_GUID)?,
    )?;
    // A second database of the set with the same template and hash, but the map does not list it.
    let oem = QdbIndex::from_text(
        QdbGuid::parse(OEM_GUID)?,
        OTHER_SHA256,
        table.text(OEM_GUID)?,
    )?;
    let set = Arc::new(QdbSet::new(vec![main, oem])?);
    let stats = Arc::new(MapStats::default());
    let mut mapper = F3Mapper::new(map, set, Arc::clone(&stats))?;
    let mut out = Vec::new();
    assert_eq!(
        mapper.map_record(&compact_record(hash, main_digest, &[1]), 0, &mut out),
        1
    );
    assert_eq!(
        mapper.map_record(&compact_record(hash, OTHER_SHA256, &[1]), 1, &mut out),
        0
    );
    let counters = stats.snapshot();
    assert_eq!(counters.no_template, 1);
    assert_eq!(counters.unmatched, 1);
    Ok(())
}

#[test]
fn wildcard_matching_has_a_total_step_cap_per_template() -> TestResult {
    // Each costly rule takes about two million steps on this template: below the cap per rule,
    // but ten of them pass the total cap per template (sixteen million).
    let template = "a".repeat(MAX_TEMPLATE_BYTES);
    let rules_with = |count: usize| -> String {
        let emit = r#""emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_GSM"}}"#;
        let costly = format!("*{}b", "a".repeat(510));
        let mut rules = Vec::new();
        for n in 0..count {
            let id = format!("costly{n}");
            rules.push(format!(
                r#"{{"id":"{id}","file":"a.c","pattern":"{costly}",{emit},"verified":"proven"}}"#
            ));
        }
        rules.push(format!(
            r#"{{"id":"all","file":"*","pattern":"*",{emit},"verified":"proven"}}"#
        ));
        map_json(&rules.join(","))
    };
    // Two costly rules fit in the total cap, so the last rule still takes the record.
    let mut few = Bench::from_json(&rules_with(2), &[("a.c", template.as_str())])?;
    assert_eq!(single(few.feed("a.c", &template, &[], 0)?)?.seq, 1);
    assert_eq!(few.stats.snapshot().glob_budget, 0);
    // Ten costly rules pass the total cap: the template matches no rule, counted once.
    let mut many = Bench::from_json(&rules_with(10), &[("a.c", template.as_str())])?;
    assert!(many.feed("a.c", &template, &[], 0)?.is_empty());
    let counters = many.stats.snapshot();
    assert_eq!(
        counters.glob_budget, 1,
        "the total cap stopped matching: {counters:?}"
    );
    assert_eq!(counters.unmatched, 1);
    // The result is cached: a second record of the template costs no new match and no count.
    assert!(many.feed("a.c", &template, &[], 1)?.is_empty());
    assert_eq!(many.stats.snapshot().glob_budget, 1);
    // Another template in the same map is matched as usual: the stop is per template.
    let mut mixed = Bench::from_json(
        &rules_with(10),
        &[("a.c", template.as_str()), ("a.c", "short")],
    )?;
    assert!(mixed.feed("a.c", &template, &[], 0)?.is_empty());
    let event = single(mixed.feed("a.c", "short", &[], 1)?)?;
    assert_eq!(fields_of(&event)?, json!({"net_type": "NET_TYPE_GSM"}));
    Ok(())
}
