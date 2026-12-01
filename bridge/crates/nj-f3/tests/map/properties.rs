//! Property tests: untrusted map bytes and untrusted records never panic.

use nj_f3::map::{F3Map, F3Mapper, MAX_HELD, MapError, map_untrusted};
use nj_proto::v1::NormalizedEvent;
use proptest::prelude::*;

use crate::support::{
    Bench, REFERENCE_MAP, TestResult, compact_record, low, medium, reference_map,
};

/// Turns a helper failure into a property test failure.
fn prop<T>(result: TestResult<T>) -> Result<T, TestCaseError> {
    result.map_err(|error| TestCaseError::fail(error.to_string()))
}

const TEMPLATES: [(&str, &str); 4] = [
    (
        "rr_l1_send.c",
        "gs%d:Starting L1 (gsm_only: %d, x2g_resel: %d, x2g_cco: %d, x2g_ho: %d, x2g_redir: %d)",
    ),
    (
        "mm5g_security.c",
        "DS: SUB %d =MM5G= Received IDENTITY_REQUEST message. type=%d, switching_off=%d",
    ),
    (
        "mm5g_security.c",
        "DS: SUB %d =MM5G= Sending IDENTITY RESPONSE type %d",
    ),
    (
        "nr5g_rrc_crp.c",
        "CRP: Sent NR5G_RRC_CONN_REL_IND to NAS, rel_reason %d, redir_net_type %d",
    ),
];

/// A hash that no table row has.
const UNKNOWN_HASH: u32 = 7;

/// One record: template choice (4 and 5 give an unknown hash), frame type, argument width,
/// arguments, time step in nanoseconds and frame SIM.
type RecordInput = (usize, u8, u8, Vec<u64>, i64, Option<u8>);

fn record_strategy() -> impl Strategy<Value = RecordInput> {
    (
        0usize..6,
        prop_oneof![Just(0x99u8), Just(0x9Du8), any::<u8>()],
        prop_oneof![Just(4u8), Just(1u8), Just(2u8), Just(8u8), any::<u8>()],
        proptest::collection::vec(any::<u64>(), 0..40),
        prop_oneof![
            -2_000_000_000i64..2_000_000_000,
            Just(i64::MIN),
            Just(i64::MAX)
        ],
        proptest::option::of(any::<u8>()),
    )
}

/// Runs a record stream through a fresh interpreter for the reference map. Returns the events
/// and the bench.
fn run(records: &[RecordInput]) -> TestResult<(Vec<NormalizedEvent>, Bench)> {
    let mut bench = Bench::new(reference_map()?, &TEMPLATES)?;
    let mut now: i64 = 0;
    let mut out = Vec::new();
    for (choice, frame_type, width, args, step, sub_id) in records {
        let hash = match TEMPLATES.get(*choice) {
            Some((file, template)) => bench.table.find(file, template)?,
            None => UNKNOWN_HASH,
        };
        let mut record = compact_record(hash, bench.sha256, &[]);
        record.frame_type = *frame_type;
        record.arg_width = *width;
        record.args.clone_from(args);
        record.sub_id = *sub_id;
        now = now.saturating_add(*step);
        bench.mapper.map_record(&record, now, &mut out);
        if bench.mapper.waiting() > MAX_HELD {
            return Err("the wait queue is over its cap".into());
        }
    }
    bench.mapper.flush(&mut out);
    Ok((out, bench))
}

proptest! {
    #[test]
    fn any_bytes_load_or_refuse_without_panic(bytes in proptest::collection::vec(any::<u8>(), 0..512)) {
        let _ = F3Map::parse(&bytes);
    }

    #[test]
    fn a_damaged_reference_map_loads_or_refuses_without_panic(
        at in 0usize..REFERENCE_MAP.len(),
        value in any::<u8>(),
        cut in 0usize..REFERENCE_MAP.len(),
    ) {
        let mut bytes = REFERENCE_MAP.to_vec();
        if let Some(byte) = bytes.get_mut(at) {
            *byte = value;
        }
        match F3Map::parse(&bytes) {
            Ok(map) => prop_assert!(map.rule_count() <= 1024),
            Err(MapError::Syntax { .. } | MapError::Invalid { .. } | MapError::InvalidRule { .. }) => {}
            Err(other) => return Err(TestCaseError::fail(format!("unexpected error {other:?}"))),
        }
        // A cut before the closing brace is never a complete map.
        let last_brace = REFERENCE_MAP.iter().rposition(|byte| *byte == b'}').unwrap_or(0);
        let truncated = REFERENCE_MAP.get(..cut.min(last_brace)).unwrap_or_default();
        prop_assert!(F3Map::parse(truncated).is_err());
    }

    #[test]
    fn any_record_stream_maps_without_panic_and_keeps_the_event_rules(
        records in proptest::collection::vec(record_strategy(), 0..64),
    ) {
        let (out, bench) = prop(run(&records))?;
        prop_assert_eq!(bench.mapper.waiting(), 0);
        let mut last_seq = 0;
        for event in &out {
            prop_assert!(event.seq > last_seq, "sequence numbers rise");
            last_seq = event.seq;
            prop_assert!(event.body.is_some());
            prop_assert!(event.confidence == medium() || event.confidence == low());
            prop_assert!((-1..=7).contains(&event.sim));
            prop_assert_eq!(event.backend.as_str(), "qualcomm");
        }
        let counters = bench.stats.snapshot();
        prop_assert_eq!(counters.events, u64::try_from(out.len()).unwrap_or(u64::MAX));
        prop_assert_eq!(counters.field_errors, 0);
        prop_assert_eq!(counters.records, u64::try_from(records.len()).unwrap_or(u64::MAX));
        prop_assert_eq!(counters.taken.saturating_add(counters.unmatched), counters.records);
    }

    #[test]
    fn two_interpreters_on_the_same_input_give_the_same_events(
        records in proptest::collection::vec(record_strategy(), 0..32),
    ) {
        // The interpreter has no hidden global state.
        let (first, _) = prop(run(&records))?;
        let (second, _) = prop(run(&records))?;
        prop_assert_eq!(first, second);
    }
}

#[test]
fn the_fuzz_entry_point_maps_records_with_the_reference_map() -> TestResult {
    let mut input = REFERENCE_MAP.to_vec();
    input.push(0);
    // Hash 1 (GSM layer 1 start), 0x99, width 4, six arguments, step 5 ms, seed 0.
    input.extend_from_slice(&[1, 0, 4, 0x60, 5, 0, 0, 0, 0, 0, 0, 0]);
    // A partial record at the end is ignored.
    input.extend_from_slice(&[1, 0, 4]);
    let counters = map_untrusted(&input).ok_or("the reference map was refused")?;
    assert_eq!(counters.records, 1);
    assert_eq!(counters.events, 1);
    assert_eq!(counters.pending_events, 1);
    assert_eq!(map_untrusted(b"not a map\x00\x01"), None);
    assert_eq!(map_untrusted(b""), None);
    Ok(())
}

proptest! {
    #[test]
    fn the_fuzz_entry_point_never_panics(
        records in proptest::collection::vec(any::<u8>(), 0..600),
    ) {
        let mut input = REFERENCE_MAP.to_vec();
        input.push(0);
        input.extend_from_slice(&records);
        prop_assert!(map_untrusted(&input).is_some());
    }
}

#[test]
fn the_interpreter_can_move_to_a_decode_thread() {
    fn assert_send<T: Send>() {}
    assert_send::<F3Mapper>();
}
