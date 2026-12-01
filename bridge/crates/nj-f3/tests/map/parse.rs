//! Strict loading: what refuses the map, and what only skips a rule.

use std::sync::Arc;

use nj_f3::map::model::{MAX_MAP_BYTES, MAX_RULES};
use nj_f3::map::{F3Map, F3Mapper, MapError, MapStats, SkipReason};
use nj_f3::qdb::QdbSet;

use crate::support::{
    Bench, Must, OTHER_SHA256, REFERENCE_MAP, SHIPPED_MAP, TableBuilder, TestResult, fail,
    fields_of, main_sha256, map_json, reference_map,
};

const GOOD: &str = r#"{"id":"good","file":"a.c","pattern":"hello %d","emit":{"type":"PagingObserved","fields":{"net_type":"NET_TYPE_LTE"}},"verified":"proven"}"#;

fn refused(rules: &str) -> TestResult<MapError> {
    match F3Map::parse(map_json(rules).as_bytes()) {
        Ok(_) => fail(format!("the map was accepted: {rules}")),
        Err(error) => Ok(error),
    }
}

fn refused_rule(rules: &str) -> TestResult<usize> {
    match refused(rules)? {
        MapError::InvalidRule { index, .. } => Ok(index),
        other => fail(format!("expected a rule error, got {other:?}")),
    }
}

fn skip_reasons(rules: &str) -> TestResult<Vec<(String, SkipReason)>> {
    let map = F3Map::parse(map_json(rules).as_bytes())?;
    Ok(map
        .skipped()
        .iter()
        .map(|rule| (rule.id.clone(), rule.reason))
        .collect())
}

fn emit_rule(id: &str, fields: &str) -> String {
    format!(
        r#"{{"id":"{id}","file":"a.c","pattern":"x %d","args":{{"a":0}},"values":{{}},"emit":{{"type":"SecurityModeObserved","fields":{fields}}},"verified":"proven"}}"#
    )
}

#[test]
fn the_shipped_map_loads_with_every_rule_active() -> TestResult {
    let map = F3Map::parse(SHIPPED_MAP)?;
    assert_eq!(map.id(), "mpss-de-7.0");
    assert_eq!(map.build_prefix(), "MPSS.DE.7.0");
    assert!(map.lists_qdb(&main_sha256()?));
    assert!(!map.lists_qdb(&OTHER_SHA256));
    // Never fewer rules than the frozen copy that the interpreter tests use.
    assert!(map.rule_count() >= 40, "{} rules", map.rule_count());
    // The shipped map also has rules for contract event types that the interpreter cannot
    // emit yet. Those rules are skipped and counted, and so is an enrich rule whose target is
    // one of them. Every other rule must be active. A rule skipped for any other reason, or
    // for an event type not in this list, fails the test.
    const NOT_YET_EMITTED: [&str; 1] = ["LocationRequest"];
    let shipped: serde_json::Value = serde_json::from_slice(SHIPPED_MAP)?;
    let rules = shipped
        .get("rules")
        .and_then(|rules| rules.as_array())
        .must()?;
    let emit_type = |rule: &serde_json::Value| {
        rule.pointer("/emit/type")
            .and_then(|value| value.as_str())
            .map(str::to_owned)
    };
    let not_yet_emitted = |name: &Option<String>| {
        name.as_deref()
            .is_some_and(|n| NOT_YET_EMITTED.contains(&n))
    };
    for skipped in map.skipped() {
        let rule = rules.get(skipped.index).must()?;
        match skipped.reason {
            SkipReason::UnknownEventType => {
                let event_type = emit_type(rule);
                assert!(
                    not_yet_emitted(&event_type),
                    "{skipped:?} emits {event_type:?}"
                );
            }
            SkipReason::EnrichTargetMissing => {
                let of = rule.pointer("/enrich/of").and_then(|v| v.as_str()).must()?;
                let target = rules
                    .iter()
                    .find(|r| r.get("id").and_then(|id| id.as_str()) == Some(of))
                    .must()?;
                let event_type = emit_type(target);
                assert!(
                    not_yet_emitted(&event_type),
                    "{skipped:?}: {of} emits {event_type:?}"
                );
            }
            other => panic!("{skipped:?} skipped for {other:?}"),
        }
    }
    Ok(())
}

#[test]
fn the_reference_map_loads_with_every_rule_active() -> TestResult {
    let map = reference_map()?;
    assert_eq!(map.id(), "mpss-de-7.0");
    assert_eq!(map.version(), 1);
    assert_eq!(map.build_prefix(), "MPSS.DE.7.0");
    assert_eq!(map.qdb_sha256(), &[main_sha256()?]);
    assert!(map.lists_qdb(&main_sha256()?));
    assert!(!map.lists_qdb(&OTHER_SHA256));
    assert_eq!(map.rule_count(), 40);
    assert!(map.skipped().is_empty(), "skipped: {:?}", map.skipped());
    let ids: Vec<&str> = map.rule_ids().collect();
    assert_eq!(ids.first(), Some(&"nr_page_dlm"));
    assert_eq!(ids.last(), Some(&"eia0_used"));
    Ok(())
}

#[test]
fn the_map_as_compact_json_from_the_profile_bundle_loads_the_same() -> TestResult {
    // The profile loader stores the map as compact JSON.
    let value: serde_json::Value = serde_json::from_slice(REFERENCE_MAP)?;
    let compact = serde_json::to_vec(&value)?;
    assert_eq!(
        F3Map::parse(&compact)?.rule_count(),
        F3Map::parse(REFERENCE_MAP)?.rule_count()
    );
    Ok(())
}

#[test]
fn bad_json_duplicate_keys_and_trailing_text_are_refused() -> TestResult {
    let cases: Vec<String> = vec![
        String::new(),
        "{".to_owned(),
        "[]x".to_owned(),
        "{\"schemaVersion\":1,\"schemaVersion\":1}".to_owned(),
        format!("{} trailing", map_json(GOOD)),
        map_json(&GOOD.replace(
            r#""verified":"proven""#,
            r#""verified":"proven","id":"again""#,
        )),
        map_json(&GOOD.replace(
            r#""net_type":"NET_TYPE_LTE""#,
            r#""net_type":"NET_TYPE_LTE","net_type":"NET_TYPE_GSM""#,
        )),
    ];
    for text in cases {
        match F3Map::parse(text.as_bytes()) {
            Err(MapError::Syntax { .. } | MapError::Invalid { .. }) => {}
            other => return fail(format!("expected a refusal for {text:?}, got {other:?}")),
        }
    }
    // A duplicate key is a syntax error even when the rest is valid.
    let duplicate = map_json(&GOOD.replace(r#""file":"a.c""#, r#""file":"a.c","file":"b.c""#));
    assert!(matches!(
        F3Map::parse(duplicate.as_bytes()),
        Err(MapError::Syntax { .. })
    ));
    Ok(())
}

#[test]
fn a_rule_provenance_is_free_text_of_1_to_1024_characters() -> TestResult {
    let with = |value: &str| {
        GOOD.replace(
            r#""verified":"proven""#,
            &format!(r#""verified":"proven","provenance":{value}"#),
        )
    };
    let text = "x".repeat(1_024);
    let map = F3Map::parse(map_json(&with(&format!("\"{text}\""))).as_bytes())?;
    assert_eq!(map.rule_count(), 1);
    assert!(map.skipped().is_empty());
    for bad in [
        "\"\"".to_owned(),
        format!("\"{text}x\""),
        "7".to_owned(),
        "true".to_owned(),
        "null".to_owned(),
        "[\"a\"]".to_owned(),
    ] {
        assert_eq!(refused_rule(&with(&bad))?, 0, "{bad}");
    }
    Ok(())
}

#[test]
fn a_map_over_the_size_cap_is_refused_before_parsing() {
    let over = MAX_MAP_BYTES.saturating_add(1);
    let big = vec![b' '; over];
    assert!(matches!(
        F3Map::parse(&big),
        Err(MapError::TooLarge { len, limit }) if len == over && limit == MAX_MAP_BYTES
    ));
}

#[test]
fn header_breaks_refuse_the_map() -> TestResult {
    let good = map_json(GOOD);
    let cases = [
        good.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
        good.replace("\"schemaVersion\":1,", ""),
        good.replace("\"map\":\"test-map\"", "\"map\":\"Test Map\""),
        good.replace("\"version\":1,", "\"version\":0,"),
        good.replace("\"version\":1,", "\"version\":1000001,"),
        good.replace("\"build_prefix\":\"TEST\"", "\"build_prefix\":\"\""),
        good.replace("\"qdb_sha256\":[", "\"qdb_sha256\":[\"ABC\","),
        good.replace(
            "\"qdb_sha256\":[",
            &format!("\"qdb_sha256\":[\"{}\",", crate::support::MAIN_SHA256_HEX),
        ),
        good.replace(
            "\"qdb_sha256\":[",
            &format!("\"qdb_sha256\":[\"{}\",", "A".repeat(64)),
        ),
        good.replace("\"rules\":[", "\"other\":1,\"rules\":["),
        good.replace("\"build_prefix\"", "\"extra\":1,\"build_prefix\""),
        "[]".to_owned(),
    ];
    for case in cases {
        match F3Map::parse(case.as_bytes()) {
            Err(MapError::Invalid { .. }) => {}
            other => {
                return fail(format!(
                    "expected a header refusal for {case}, got {other:?}"
                ));
            }
        }
    }
    Ok(())
}

#[test]
fn too_many_rules_are_refused() -> TestResult {
    let rules: Vec<String> = (0..=MAX_RULES)
        .map(|n| GOOD.replace("\"id\":\"good\"", &format!("\"id\":\"r{n}\"")))
        .collect();
    assert!(F3Map::parse(map_json(&rules.join(",")).as_bytes()).is_err());
    let at_cap: Vec<String> = (0..MAX_RULES)
        .map(|n| GOOD.replace("\"id\":\"good\"", &format!("\"id\":\"r{n}\"")))
        .collect();
    assert_eq!(
        F3Map::parse(map_json(&at_cap.join(",")).as_bytes())?.rule_count(),
        MAX_RULES
    );
    Ok(())
}

#[test]
fn rule_schema_breaks_refuse_the_map_and_name_the_rule() -> TestResult {
    let breaks = [
        GOOD.replace("\"verified\":\"proven\"", "\"verified\":\"maybe\""),
        GOOD.replace("\"id\":\"good\"", "\"id\":\"Good\""),
        GOOD.replace("\"file\":\"a.c\"", "\"file\":\"a b.c\""),
        GOOD.replace("\"file\":\"a.c\"", "\"file\":\"\""),
        GOOD.replace("\"pattern\":\"hello %d\"", "\"pattern\":\"\""),
        GOOD.replace(
            "\"pattern\":\"hello %d\"",
            &format!("\"pattern\":\"{}\"", "p".repeat(513)),
        ),
        GOOD.replace("\"verified\"", "\"color\":\"red\",\"verified\""),
        GOOD.replace("\"verified\"", "\"args\":{\"a\":32},\"verified\""),
        GOOD.replace("\"verified\"", "\"args\":{\"A\":0},\"verified\""),
        GOOD.replace(
            "\"verified\"",
            "\"values\":{\"a\":{\"1\":true}},\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"values\":{\"a\":{\"x\":true}},\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"values\":{\"a\":{\"1\":true,\"01\":false}},\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"values\":{\"a\":{\"1\":[1]}},\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"when\":\"a==1\",\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"when\":\"a > 1\",\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"when\":\"b == 1\",\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"when\":\"a == x\",\"verified\"",
        ),
        GOOD.replace(
            "\"verified\"",
            "\"args\":{\"a\":0},\"when\":\"a == 1 &&\",\"verified\"",
        ),
        GOOD.replace("\"verified\"", "\"when\":\"\",\"verified\""),
        GOOD.replace("\"verified\"", "\"sim\":8,\"verified\""),
        GOOD.replace("\"verified\"", "\"sim\":\"all\",\"verified\""),
        GOOD.replace("\"NET_TYPE_LTE\"", "{\"arg\":\"missing\"}"),
        GOOD.replace("\"NET_TYPE_LTE\"", "{\"arg\":3}"),
        GOOD.replace("\"net_type\"", "\"Net_type\""),
        GOOD.replace("\"type\":\"PagingObserved\"", "\"type\":\"pagingObserved\""),
        GOOD.replace("\"type\":\"PagingObserved\",", ""),
        GOOD.replace(
            "\"emit\":",
            "\"enrich\":{\"of\":\"x\",\"within_ms\":10,\"fields\":{\"a\":1}},\"emit\":",
        ),
        GOOD.replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}},",
            "",
        ),
        GOOD.replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}}",
            "\"enrich\":{\"of\":\"x\",\"within_ms\":0,\"fields\":{\"a\":1}}",
        ),
        GOOD.replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}}",
            "\"enrich\":{\"of\":\"x\",\"within_ms\":60001,\"fields\":{\"a\":1}}",
        ),
        GOOD.replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}}",
            "\"enrich\":{\"of\":\"x\",\"within_ms\":10,\"fields\":{}}",
        ),
        GOOD.replace("\"NET_TYPE_LTE\"", &format!("\"{}\"", "N".repeat(257))),
        "1".to_owned(),
    ];
    for rule in breaks {
        let rules = format!(
            "{GOOD},{}",
            rule.replace("\"id\":\"good\"", "\"id\":\"second\"")
        );
        let index = refused_rule(&rules)?;
        assert_eq!(index, 1, "rule error names the second rule for {rule}");
    }
    // Two rules with one id.
    assert_eq!(refused_rule(&format!("{GOOD},{GOOD}"))?, 1);
    Ok(())
}

#[test]
fn rules_this_bridge_cannot_carry_out_are_skipped_and_counted() -> TestResult {
    let rules = [
        GOOD.replace("\"good\"", "\"unknown_type\"")
            .replace("PagingObserved", "SatelliteBeamObserved"),
        GOOD.replace("\"good\"", "\"unknown_field\"")
            .replace("\"net_type\"", "\"beam_id\""),
        GOOD.replace("\"good\"", "\"unknown_value\"")
            .replace("NET_TYPE_LTE", "NET_TYPE_SEVEN_G"),
        GOOD.replace("\"good\"", "\"bool_as_text\"")
            .replace("\"net_type\":\"NET_TYPE_LTE\"", "\"matched_self\":\"yes\""),
        GOOD.replace("\"good\"", "\"negative_count\"")
            .replace("\"net_type\":\"NET_TYPE_LTE\"", "\"aggregate_count\":-1"),
        GOOD.replace("\"good\"", "\"float_count\"")
            .replace("\"net_type\":\"NET_TYPE_LTE\"", "\"aggregate_count\":1.5"),
        GOOD.replace("\"good\"", "\"raw_enum\"")
            .replace("\"verified\"", "\"args\":{\"n\":0},\"verified\"")
            .replace("\"NET_TYPE_LTE\"", "{\"arg\":\"n\"}"),
        GOOD.replace("\"good\"", "\"enum_table_number\"")
            .replace("\"verified\"", "\"args\":{\"n\":0},\"values\":{\"n\":{\"1\":5}},\"verified\"")
            .replace("\"NET_TYPE_LTE\"", "{\"arg\":\"n\"}"),
        GOOD.replace("\"good\"", "\"unsupported_form\"")
            .replace("\"NET_TYPE_LTE\"", "{\"min\":1}"),
        GOOD.replace("\"good\"", "\"repeated_field\"")
            .replace("PagingObserved", "RedirectObserved")
            .replace("\"net_type\":\"NET_TYPE_LTE\"", "\"target_arfcns\":1"),
        GOOD.replace("\"good\"", "\"generic_no_type\"")
            .replace("PagingObserved", "GenericEvent"),
        GOOD.replace("\"good\"", "\"enrich_nothing\"").replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}}",
            "\"enrich\":{\"of\":\"no_such_rule\",\"within_ms\":10,\"fields\":{\"matched_self\":true}}",
        ),
        GOOD.replace("\"good\"", "\"enrich_skipped\"").replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}}",
            "\"enrich\":{\"of\":\"unknown_type\",\"within_ms\":10,\"fields\":{\"matched_self\":true}}",
        ),
        GOOD.replace("\"good\"", "\"enrich_enrich\"").replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}}",
            "\"enrich\":{\"of\":\"enrich_nothing\",\"within_ms\":10,\"fields\":{\"matched_self\":true}}",
        ),
        GOOD.replace("\"good\"", "\"enrich_bad_field\"").replace(
            "\"emit\":{\"type\":\"PagingObserved\",\"fields\":{\"net_type\":\"NET_TYPE_LTE\"}}",
            "\"enrich\":{\"of\":\"good\",\"within_ms\":10,\"fields\":{\"enc_alg\":\"CIPHER_ALG_EEA2\"}}",
        ),
    ];
    let all = format!("{GOOD},{}", rules.join(","));
    let skipped = skip_reasons(&all)?;
    let expected = [
        ("unknown_type", SkipReason::UnknownEventType),
        ("unknown_field", SkipReason::UnknownField),
        ("unknown_value", SkipReason::UnknownEnumValue),
        ("bool_as_text", SkipReason::ValueType),
        ("negative_count", SkipReason::ValueType),
        ("float_count", SkipReason::ValueType),
        ("raw_enum", SkipReason::ValueType),
        ("enum_table_number", SkipReason::ValueType),
        ("unsupported_form", SkipReason::UnsupportedExpression),
        ("repeated_field", SkipReason::UnknownField),
        ("generic_no_type", SkipReason::GenericWithoutType),
        ("enrich_nothing", SkipReason::EnrichTargetMissing),
        ("enrich_skipped", SkipReason::EnrichTargetMissing),
        ("enrich_enrich", SkipReason::EnrichTargetMissing),
        ("enrich_bad_field", SkipReason::UnknownField),
    ];
    let got: Vec<(&str, SkipReason)> = skipped
        .iter()
        .map(|(id, reason)| (id.as_str(), *reason))
        .collect();
    assert_eq!(got, expected);
    let map = F3Map::parse(map_json(&all).as_bytes())?;
    assert_eq!(map.rule_count(), 16);
    assert_eq!(map.skipped().first().map(|rule| rule.index), Some(1));
    Ok(())
}

#[test]
fn a_skipped_rule_still_takes_its_records() -> TestResult {
    let skipped = GOOD
        .replace("\"good\"", "\"future\"")
        .replace("PagingObserved", "SatelliteBeamObserved");
    let mut bench = Bench::from_json(
        &map_json(&format!("{skipped},{GOOD}")),
        &[("a.c", "hello %d")],
    )?;
    let out = bench.feed("a.c", "hello %d", &[1], 10)?;
    assert!(out.is_empty(), "the later rule never sees the record");
    assert!(bench.flush().is_empty());
    let counters = bench.stats.snapshot();
    assert_eq!(counters.skipped_rule_hits, 1);
    assert_eq!(counters.taken, 1);
    assert_eq!(counters.unmatched, 0);
    assert_eq!(counters.events, 0);
    Ok(())
}

#[test]
fn a_null_constant_leaves_the_field_unknown() -> TestResult {
    let rule = emit_rule(
        "nulls",
        r#"{"layer":null,"net_type":"NET_TYPE_LTE","accepted":null}"#,
    );
    let mut bench = Bench::from_json(&map_json(&rule), &[("a.c", "x %d")])?;
    let out = bench.feed("a.c", "x %d", &[0], 1)?;
    let event = out.first().ok_or("no event")?;
    assert_eq!(
        fields_of(event)?,
        serde_json::json!({"net_type": "NET_TYPE_LTE"})
    );
    Ok(())
}

#[test]
fn the_interpreter_refuses_a_map_for_another_database_and_an_empty_set() -> TestResult {
    let table = TableBuilder::default();
    let stats = Arc::new(MapStats::default());
    let other = F3Mapper::new(
        reference_map()?,
        table.set(OTHER_SHA256)?,
        Arc::clone(&stats),
    );
    assert!(matches!(other, Err(MapError::QdbNotListed)));
    let empty = F3Mapper::new(reference_map()?, Arc::new(QdbSet::new(Vec::new())?), stats);
    assert!(matches!(empty, Err(MapError::NoDatabase)));
    Ok(())
}
