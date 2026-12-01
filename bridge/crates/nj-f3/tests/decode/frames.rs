//! Frame-level tests: header layouts, record fields, times, routing, raw mode and bad frames.

use std::sync::Arc;

use nj_core::{BridgeError, ClockFit, Decoder, F3Record, Frame, NormalizeContext, Record};
use nj_f3::decode::{
    F3Decoder, NS_PER_TICK, RESTART_STEP_TICKS, RawReason, TICKS_PER_DIAG_UNIT, diag_time_to_ticks,
};
use nj_f3::qdb::{QdbSet, sha256};

use crate::support::{
    BUS_HASH, MAIN_GUID, MAIN_SELECTOR, MAIN_TEXT, MT_STRING_HASH, Must, NBR_HASH, OEM_GUID,
    OEM_SELECTOR, OEM_TEXT, STORE_HASH, SYN_COLONS, SYN_MT_NO_TAG, SYN_MT_STRIPPED, SYN_MT_THREE,
    SYN_MT_UNRESOLVED, SYN_STAR, SYN_STRING_COLONS, SYN_STRIPPED_CONTENT, TestResult, clock_record,
    compact, diag_time, fail, golden_decoder, index_from_text, mtrace, with_byte,
};

const T0: u64 = 32_000_000_000;
const D0: u64 = 1_000_000_000;
const SECOND_NS: i64 = 1_000_000_000;
const FIRST_RX: i64 = 10 * SECOND_NS;
const SECOND_RX: i64 = 11 * SECOND_NS;
const HALFWAY_NS: i64 = FIRST_RX + SECOND_NS / 2;

fn neg(value: i32) -> u32 {
    u32::from_ne_bytes(value.to_ne_bytes())
}

fn decode(decoder: &mut F3Decoder, frame: &[u8], received_ns: i64) -> TestResult<F3Record> {
    decoder.decode_frame(frame, received_ns)?.must()
}

#[test]
fn compact_hash_is_u32_le_at_offset_12_and_time_is_the_diag_u64_at_offset_4() -> TestResult {
    let mut decoder = golden_decoder()?;
    assert!(
        decoder
            .decode_frame(&clock_record(T0, diag_time(D0, 0)), 1)
            .must()?
            .is_none()
    );
    // 400 units of 1.25 ms after the clock record, plus half a unit (24576 / 49152).
    let frame = compact(
        diag_time(D0 + 400, 24_576),
        NBR_HASH,
        MAIN_SELECTOR,
        1,
        &[5, 6, 7],
    );
    assert_eq!(
        u32::from_le_bytes(frame.get(12..16).must()?.try_into()?),
        NBR_HASH
    );
    let record = decode(&mut decoder, &frame, 2)?;
    assert_eq!(record.hash, NBR_HASH);
    assert_eq!(record.frame_type, 0x99);
    assert_eq!(
        record.time.modem_ts,
        Some(T0 + 400 * TICKS_PER_DIAG_UNIT + 12_000)
    );
    assert_eq!(record.time.received_ns, 2);
    Ok(())
}

#[test]
fn diag_time_converts_to_ticks() {
    assert_eq!(diag_time_to_ticks(0), 0);
    assert_eq!(diag_time_to_ticks(diag_time(1, 0)), 24_000);
    assert_eq!(diag_time_to_ticks(diag_time(0, 49_152)), 24_000);
    assert_eq!(diag_time_to_ticks(diag_time(0, 1)), 0);
    assert_eq!(diag_time_to_ticks(diag_time(0, 3)), 1);
    // (2^48 - 1) * 24000 + floor(65535 * 125 / 256)
    assert_eq!(diag_time_to_ticks(u64::MAX), 6_755_399_441_055_751_999);
}

#[test]
fn mtrace_header_fields_and_tick() -> TestResult {
    let mut decoder = golden_decoder()?;
    let tick = 0x0007_8EB6_1E0E;
    let frame = mtrace(tick, MT_STRING_HASH, 20, &[4_203_127_137, 0xBEEF]);
    assert_eq!(frame.len(), 16 + 4 * 2);
    assert_eq!(frame.get(4), Some(&(0x13 + 2)));
    let record = decode(&mut decoder, &frame, 5)?;
    assert_eq!(record.time.modem_ts, Some(tick));
    assert_eq!(record.hash, MT_STRING_HASH);
    assert_eq!(record.ssid, Some(20));
    assert_eq!(record.arg_width, 4);
    assert_eq!(record.args, vec![4_203_127_137, 0xBEEF]);
    assert_eq!(
        record.text.as_deref(),
        Some("A2          | A2 HW thyme2: upland2=pa, VALE2=0xbeef")
    );
    Ok(())
}

#[test]
fn the_mtrace_client_id_is_in_the_high_bits_of_the_u16_at_offset_2() -> TestResult {
    let mut decoder = golden_decoder()?;
    // A frame of the reference phone starts 9D E5 00 13: u16 0x1300, client 76. The old reading
    // of byte 3 alone gave 0x13.
    let frame = mtrace(T0, MT_STRING_HASH, 76, &[1, 2]);
    assert_eq!(frame.get(2..4), Some(&[0x00, 0x13][..]));
    assert_eq!(decode(&mut decoder, &frame, 1)?.ssid, Some(76));
    // The six low bits are flags and never change the client.
    let flagged = with_byte(&frame, 2, 0x3F)?;
    assert_eq!(decode(&mut decoder, &flagged, 2)?.ssid, Some(76));
    // A client above 255 needs both bytes.
    let wide = mtrace(T0, MT_STRING_HASH, 1_000, &[1, 2]);
    assert_eq!(decode(&mut decoder, &wide, 3)?.ssid, Some(1_000));
    Ok(())
}

#[test]
fn compact_hit_carries_every_record_field() -> TestResult {
    let mut decoder = golden_decoder()?;
    let record = decode(
        &mut decoder,
        &compact(
            diag_time(D0, 0),
            NBR_HASH,
            MAIN_SELECTOR,
            4,
            &[123, neg(-95), neg(-11)],
        ),
        7,
    )?;
    assert_eq!(record.time.modem_ts, None, "no clock record yet");
    assert_eq!(record.sub_id, None);
    assert_eq!(record.ssid, Some(0));
    assert_eq!(record.level, Some(4));
    assert_eq!(record.file.as_deref(), Some("module_28.c"));
    assert_eq!(record.line, Some(3530));
    assert_eq!(record.format_id, Some(NBR_HASH));
    assert_eq!(record.arg_width, 4);
    assert_eq!(
        record.args,
        vec![123, u64::from(neg(-95)), u64::from(neg(-11))]
    );
    assert!(
        record
            .text
            .as_deref()
            .must()?
            .ends_with("cell pci=123 rsrp=-95 rsrq=-11")
    );
    assert!(!record.stripped);
    assert_eq!(record.qdb_sha256, Some(sha256(MAIN_TEXT)));
    Ok(())
}

/// Feeds a record to a clock fit the way the bridge runtime does, and returns its
/// `ts_elapsed_ns`.
fn elapsed_ns(clock: &mut ClockFit, record: &F3Record) -> i64 {
    if let Some(ticks) = record.time.modem_ts {
        let _ = clock.add_pair(ticks, record.time.received_ns);
    }
    NormalizeContext::new(clock).elapsed_ns(&record.time)
}

#[test]
fn record_ticks_map_to_boottime_with_the_nominal_tick_length() -> TestResult {
    let mut decoder = golden_decoder()?;
    let mut clock = ClockFit::new(NS_PER_TICK).must()?;
    let three = [1, 2, 3];
    let first = decode(&mut decoder, &mtrace(T0, SYN_MT_THREE, 3, &three), FIRST_RX)?;
    assert!(elapsed_ns(&mut clock, &first).abs_diff(FIRST_RX) <= 1);
    let second_frame = mtrace(T0 + 19_200_000, SYN_MT_THREE, 3, &three);
    let second = decode(&mut decoder, &second_frame, SECOND_RX)?;
    assert!(elapsed_ns(&mut clock, &second).abs_diff(SECOND_RX) <= 1);
    // Half a second back from the newest tick: reordered, so the fit keeps its two pairs.
    let late_frame = mtrace(T0 + 9_600_000, SYN_MT_THREE, 3, &three);
    let late = decode(&mut decoder, &late_frame, SECOND_RX + 500)?;
    let elapsed = elapsed_ns(&mut clock, &late);
    assert!(elapsed.abs_diff(HALFWAY_NS) <= 1, "elapsed {elapsed}");

    // A 0x99 frame joins the same timeline through the clock record.
    let pair = clock_record(T0, diag_time(D0, 0));
    assert!(
        decoder
            .decode_frame(&pair, SECOND_RX + 600)
            .must()?
            .is_none()
    );
    let frame = compact(diag_time(D0 + 400, 0), STORE_HASH, MAIN_SELECTOR, 1, &[1]);
    let compact_record = decode(&mut decoder, &frame, SECOND_RX + 700)?;
    assert_eq!(compact_record.time.modem_ts, Some(T0 + 9_600_000));
    let elapsed = elapsed_ns(&mut clock, &compact_record);
    assert!(elapsed.abs_diff(HALFWAY_NS) <= 1, "elapsed {elapsed}");
    Ok(())
}

#[test]
fn record_without_modem_time_uses_the_receive_time() -> TestResult {
    let mut decoder = golden_decoder()?;
    let mut clock = ClockFit::new(NS_PER_TICK).must()?;
    let frame = compact(diag_time(D0, 0), STORE_HASH, MAIN_SELECTOR, 1, &[1]);
    let record = decode(&mut decoder, &frame, 42)?;
    assert_eq!(record.time.modem_ts, None);
    assert_eq!(elapsed_ns(&mut clock, &record), 42);
    Ok(())
}

#[test]
fn modem_restart_drops_the_clock_record_but_reordering_keeps_it() -> TestResult {
    let mut decoder = golden_decoder()?;
    decode(&mut decoder, &mtrace(T0, SYN_MT_THREE, 3, &[1, 2, 3]), 1)?;
    decoder
        .decode_frame(&clock_record(T0, diag_time(D0, 0)), 2)
        .must()?;
    // Back by less than one second: reordered frames.
    decode(
        &mut decoder,
        &mtrace(T0 - RESTART_STEP_TICKS, SYN_MT_THREE, 3, &[1, 2, 3]),
        3,
    )?;
    let frame = compact(diag_time(D0 + 1, 0), STORE_HASH, MAIN_SELECTOR, 1, &[1]);
    let kept = decode(&mut decoder, &frame, 4)?;
    assert_eq!(kept.time.modem_ts, Some(T0 + 24_000));
    assert_eq!(decoder.stats().restarts, 0);

    // Back by more than one second: the modem restarted.
    decode(
        &mut decoder,
        &mtrace(T0 - RESTART_STEP_TICKS - 1, SYN_MT_THREE, 3, &[1, 2, 3]),
        5,
    )?;
    let frame = compact(diag_time(D0 + 2, 0), STORE_HASH, MAIN_SELECTOR, 1, &[1]);
    let dropped = decode(&mut decoder, &frame, 6)?;
    assert_eq!(dropped.time.modem_ts, None);
    assert_eq!(decoder.stats().restarts, 1);
    Ok(())
}

#[test]
fn reset_forgets_the_clock_state_but_keeps_the_counters() -> TestResult {
    let mut decoder = golden_decoder()?;
    decoder
        .decode_frame(&clock_record(T0, diag_time(D0, 0)), 1)
        .must()?;
    decode(&mut decoder, &mtrace(T0, SYN_MT_THREE, 3, &[1, 2, 3]), 2)?;
    decoder.reset();
    let frame = compact(diag_time(D0, 0), STORE_HASH, MAIN_SELECTOR, 1, &[1]);
    let record = decode(&mut decoder, &frame, 3)?;
    assert_eq!(record.time.modem_ts, None);
    assert_eq!(decoder.stats().clock_records, 1);
    assert_eq!(decoder.stats().mtrace.frames, 1);
    Ok(())
}

#[test]
fn clock_record_before_zero_gives_no_modem_time() -> TestResult {
    let mut decoder = golden_decoder()?;
    decoder
        .decode_frame(&clock_record(1_000, diag_time(5, 0)), 1)
        .must()?;
    let frame = compact(diag_time(6, 0), STORE_HASH, MAIN_SELECTOR, 1, &[1]);
    let after = decode(&mut decoder, &frame, 2)?;
    assert_eq!(after.time.modem_ts, Some(25_000));
    let before = decode(
        &mut decoder,
        &compact(0, STORE_HASH, MAIN_SELECTOR, 1, &[1]),
        3,
    )?;
    assert_eq!(before.time.modem_ts, None);
    Ok(())
}

#[test]
fn selector_routes_the_same_hash_to_its_own_database() -> TestResult {
    let mut decoder = golden_decoder()?;
    let frame = compact(diag_time(D0, 0), STORE_HASH, MAIN_SELECTOR, 1, &[3]);
    let main = decode(&mut decoder, &frame, 1)?;
    assert_eq!(
        main.text.as_deref(),
        Some("store_set: cannot reserve the version table: type 3.")
    );
    assert_eq!(main.qdb_sha256, Some(sha256(MAIN_TEXT)));
    let oem_frame = compact(diag_time(D0, 0), STORE_HASH, OEM_SELECTOR, 1, &[3]);
    let oem = decode(&mut decoder, &oem_frame, 2)?;
    assert_eq!(oem.text.as_deref(), Some("oem worker counter is 3"));
    assert_eq!(oem.file.as_deref(), Some("module_42.c"));
    assert_eq!(oem.qdb_sha256, Some(sha256(OEM_TEXT)));
    Ok(())
}

#[test]
fn unknown_selector_keeps_the_raw_hash_and_never_falls_back() -> TestResult {
    let mut decoder = golden_decoder()?;
    let frame = compact(diag_time(D0, 0), STORE_HASH, [0xAA, 0xBB], 1, &[3]);
    let record = decode(&mut decoder, &frame, 1)?;
    assert_eq!(record.hash, STORE_HASH);
    assert_eq!(record.args, vec![3]);
    assert_eq!(record.text, None);
    assert_eq!(record.file, None);
    assert_eq!(record.qdb_sha256, None);
    assert_eq!(decoder.stats().unknown_selector, 1);
    assert_eq!(decoder.stats().compact.misses, 0);
    Ok(())
}

#[test]
fn ambiguous_selector_is_not_decoded() -> TestResult {
    // A second database whose GUID also ends in 6172.
    let other_guid = "00000000-0000-4000-8000-000000006172";
    let other_text = String::from_utf8(OEM_TEXT.to_vec())
        .must()?
        .replace(OEM_GUID, other_guid);
    let set = QdbSet::new(vec![
        index_from_text(MAIN_GUID, MAIN_TEXT)?,
        index_from_text(other_guid, other_text.as_bytes())?,
    ])
    .must()?;
    let mut decoder = F3Decoder::new(Arc::new(set)).must()?;
    let frame = compact(diag_time(D0, 0), STORE_HASH, MAIN_SELECTOR, 1, &[3]);
    let record = decode(&mut decoder, &frame, 1)?;
    assert_eq!(record.text, None);
    assert_eq!(decoder.stats().unknown_selector, 1);
    Ok(())
}

#[test]
fn sections_are_checked_per_frame_type() -> TestResult {
    let mut decoder = golden_decoder()?;
    // A Content hash in a 0x9D frame, and an Mtrace hash in a 0x99 frame.
    let mtrace_record = decode(&mut decoder, &mtrace(T0, BUS_HASH, 1, &[1]), 1)?;
    assert_eq!(mtrace_record.text, None);
    let frame = compact(diag_time(D0, 0), MT_STRING_HASH, MAIN_SELECTOR, 1, &[1]);
    let compact_record = decode(&mut decoder, &frame, 2)?;
    assert_eq!(compact_record.text, None);
    assert_eq!(decoder.stats().mtrace.misses, 1);
    assert_eq!(decoder.stats().compact.misses, 1);
    Ok(())
}

#[test]
fn stripped_rows_keep_hash_and_line_without_text() -> TestResult {
    let mut decoder = golden_decoder()?;
    let record = decode(&mut decoder, &mtrace(T0, SYN_MT_STRIPPED, 4, &[9]), 1)?;
    assert!(record.stripped);
    assert_eq!(record.text, None);
    assert_eq!(record.file, None);
    assert_eq!(record.line, None);
    assert_eq!(record.format_id, Some(SYN_MT_STRIPPED));
    assert_eq!(record.qdb_sha256, Some(sha256(MAIN_TEXT)));

    let frame = compact(
        diag_time(D0, 0),
        SYN_STRIPPED_CONTENT,
        MAIN_SELECTOR,
        1,
        &[],
    );
    let record = decode(&mut decoder, &frame, 2)?;
    assert!(record.stripped);
    assert_eq!(record.line, Some(17));
    assert_eq!(record.text, None);
    assert_eq!(decoder.stats().f3_stripped(), 2);
    Ok(())
}

#[test]
fn mtrace_text_drops_the_tag_and_resolves_strings() -> TestResult {
    let mut decoder = golden_decoder()?;
    let frame = mtrace(T0, SYN_MT_UNRESOLVED, 10, &[SYN_STRING_COLONS, neg(-3)]);
    let record = decode(&mut decoder, &frame, 1)?;
    assert_eq!(
        record.text.as_deref(),
        Some("unresolved with: colons: inside: it: here: ok and -3")
    );
    assert_eq!(record.file.as_deref(), Some("I synthetic_edge.c"));
    assert_eq!(record.line, Some(20));
    assert_eq!(record.level, Some(2));
    let record = decode(
        &mut decoder,
        &mtrace(T0, SYN_MT_UNRESOLVED, 10, &[77, 5]),
        2,
    )?;
    assert_eq!(
        record.text.as_deref(),
        Some("unresolved <str#0x0000004d> and 5")
    );
    let record = decode(&mut decoder, &mtrace(T0, SYN_MT_NO_TAG, 18, &[0xBEEF]), 3)?;
    // One printf renderer for both frame types: `%x` without `#` has no `0x` prefix. The
    // reference prints `0xbeef` because its `0x9D` path uses Python's hex() for every `%x`;
    // `0x9D` lines differ from it on purpose (see `expected.jsonl`, which has `beef`).
    assert_eq!(record.text.as_deref(), Some("no tag colon beef"));
    Ok(())
}

#[test]
fn argument_count_rules_are_counted() -> TestResult {
    let mut decoder = golden_decoder()?;
    // Twelve arguments for three conversions.
    let args: Vec<u32> = (1..=12).collect();
    let record = decode(&mut decoder, &mtrace(T0, SYN_MT_THREE, 3, &args), 1)?;
    assert_eq!(
        record.text.as_deref(),
        Some("three 1 2 3 [+args: 0x4 0x5 0x6 0x7 0x8 0x9 0xa 0xb 0xc]")
    );
    // No argument for a conversion.
    let record = decode(&mut decoder, &mtrace(T0, SYN_MT_NO_TAG, 3, &[]), 2)?;
    assert_eq!(record.text.as_deref(), Some("no tag colon ?"));
    // Unknown slot layout.
    let frame = compact(diag_time(D0, 0), SYN_STAR, MAIN_SELECTOR, 1, &[1, 2]);
    let record = decode(&mut decoder, &frame, 3)?;
    assert_eq!(record.text.as_deref(), Some("star ? then ?"));
    // Exact match.
    decode(
        &mut decoder,
        &compact(diag_time(D0, 0), SYN_COLONS, MAIN_SELECTOR, 1, &[1, 2]),
        4,
    )?;

    let stats = decoder.stats();
    assert_eq!(stats.mtrace.args_extra, 1);
    assert_eq!(stats.mtrace.args_missing, 1);
    assert_eq!(stats.mtrace.hits_without_missing_args(), 1);
    assert_eq!(stats.compact.slot_layout_unknown, 1);
    assert_eq!(stats.compact.args_equal, 1);
    Ok(())
}

#[test]
fn raw_mode_keeps_hash_and_arguments_after_a_database_mismatch() -> TestResult {
    let mut decoder = F3Decoder::raw_only(RawReason::QdbMismatch);
    assert!(decoder.qdb_mismatch());
    assert!(decoder.qdb_set().is_none());
    let frame = compact(diag_time(D0, 0), NBR_HASH, MAIN_SELECTOR, 2, &[300, 2, 1]);
    let record = decode(&mut decoder, &frame, 1)?;
    assert_eq!(record.hash, NBR_HASH);
    assert_eq!(record.args, vec![300, 2, 1]);
    assert_eq!(record.arg_width, 2);
    assert_eq!(record.text, None);
    assert_eq!(record.file, None);
    assert_eq!(record.qdb_sha256, None);
    let record = decode(&mut decoder, &mtrace(T0, MT_STRING_HASH, 20, &[1, 2]), 2)?;
    assert_eq!(record.time.modem_ts, Some(T0));
    assert_eq!(record.ssid, Some(20));
    assert_eq!(record.text, None);
    assert_eq!(decoder.stats().raw_only, 2);
    assert_eq!(decoder.stats().f3_total(), 2);
    assert_eq!(decoder.stats().f3_hits(), 0);

    let unavailable = F3Decoder::raw_only(RawReason::QdbUnavailable);
    assert!(!unavailable.qdb_mismatch());
    assert_eq!(unavailable.raw_reason(), Some(RawReason::QdbUnavailable));
    let unknown = F3Decoder::raw_only(RawReason::ModemBuildUnknown);
    assert!(
        !unknown.qdb_mismatch(),
        "an unknown modem build is not a mismatch"
    );
    assert_eq!(unknown.raw_reason(), Some(RawReason::ModemBuildUnknown));
    Ok(())
}

#[test]
fn bad_frames_are_counted_and_leave_the_state_unchanged() -> TestResult {
    let mut decoder = golden_decoder()?;
    decoder
        .decode_frame(&clock_record(T0, diag_time(D0, 0)), 1)
        .must()?;

    let good = compact(diag_time(D0, 0), SYN_COLONS, MAIN_SELECTOR, 1, &[1, 2]);
    let wrong_count = with_byte(&good, 2, 0x13)?;
    let width_zero = with_byte(&good, 2, 0x02)?;
    let width_five = with_byte(&good, 2, 0x52)?;
    let byte_one = with_byte(&good, 1, 1)?;
    let byte_three = with_byte(&good, 3, 1)?;
    let mtrace_good = mtrace(T0, SYN_MT_THREE, 3, &[1, 2, 3]);
    let mtrace_count = with_byte(&mtrace_good, 4, 0x13 + 4)?;
    let mtrace_low = with_byte(&mtrace_good, 4, 0x12)?;
    let short_clock = clock_record(T0, 0);

    let cases: [(&[u8], &str); 11] = [
        (&[0x9D], "truncated"),
        (mtrace_good.get(..15).must()?, "truncated"),
        (good.get(..17).must()?, "truncated"),
        (&wrong_count, "malformed"),
        (&mtrace_count, "malformed"),
        (&mtrace_low, "malformed"),
        (short_clock.get(..19).must()?, "malformed"),
        (&width_zero, "version"),
        (&width_five, "version"),
        (&byte_one, "version"),
        (&byte_three, "version"),
    ];
    for (frame, kind) in cases {
        let error = decoder.decode_frame(frame, 2).err().must()?;
        assert!(error.is_input_error(), "{kind}: {error}");
        match kind {
            "truncated" => assert!(matches!(error, BridgeError::Truncated { .. }), "{error}"),
            "malformed" => assert!(matches!(error, BridgeError::Malformed { .. }), "{error}"),
            _ => assert!(matches!(error, BridgeError::Unsupported { .. }), "{error}"),
        }
    }
    let stats = decoder.stats();
    assert_eq!(stats.truncated, 3);
    assert_eq!(stats.malformed, 4);
    assert_eq!(stats.unknown_version, 4);
    assert_eq!(stats.f3_total(), 0);

    // The clock record is still in place.
    let record = decode(&mut decoder, &good, 3)?;
    assert_eq!(record.time.modem_ts, Some(T0));
    Ok(())
}

#[test]
fn skipped_frames_give_no_record() -> TestResult {
    let mut decoder = golden_decoder()?;
    let blob = [0x9D, 0xE9, 0, 0, 4, 0, 0, 0, 1, 2, 3, 4];
    let unknown = [0x9D, 0x42, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
    let log_packet = [0x10, 0, 0x12, 0, 0x12, 0, 0xC0, 0xB0];
    assert!(decoder.decode_frame(&blob, 1).must()?.is_none());
    assert!(decoder.decode_frame(&unknown, 1).must()?.is_none());
    assert!(decoder.decode_frame(&unknown, 1).must()?.is_none());
    assert!(decoder.decode_frame(&log_packet, 1).must()?.is_none());
    assert!(decoder.decode_frame(&[], 1).must()?.is_none());
    let stats = decoder.stats();
    assert_eq!(stats.blobs, 1);
    assert_eq!(stats.unknown_variants.get(&0x42), Some(&2));
    assert_eq!(stats.unknown_variant_total(), 2);
    assert_eq!(stats.f3_total(), 0);
    Ok(())
}

#[test]
fn compact_frame_without_arguments() -> TestResult {
    let mut decoder = golden_decoder()?;
    let frame = compact(diag_time(D0, 0), SYN_COLONS, MAIN_SELECTOR, 1, &[]);
    assert_eq!(frame.len(), 18);
    let record = decode(&mut decoder, &frame, 1)?;
    assert!(record.args.is_empty());
    assert_eq!(record.text.as_deref(), Some("colons a:b:c ?:?"));
    Ok(())
}

#[test]
fn decoder_trait_appends_one_record() -> TestResult {
    let mut decoder = golden_decoder()?;
    assert_eq!(decoder.name(), "f3");
    let mut out = Vec::new();
    let frame = Frame::from_bytes(&mtrace(T0, SYN_MT_THREE, 3, &[1, 2, 3]), 99).must()?;
    assert_eq!(decoder.decode(&frame, &mut out).must()?, 1);
    let blob = Frame::from_bytes(&[0x9D, 0xE9, 0, 0, 0, 0, 0, 0], 100).must()?;
    assert_eq!(decoder.decode(&blob, &mut out).must()?, 0);
    let bad = Frame::from_bytes(&[0x99, 0, 0], 101).must()?;
    assert!(decoder.decode(&bad, &mut out).is_err());
    assert_eq!(out.len(), 1);
    match out.first().must()? {
        Record::F3(record) => {
            assert_eq!(record.time.received_ns, 99);
            assert_eq!(record.text.as_deref(), Some("three 1 2 3"));
        }
        other => return fail(format!("unexpected record {}", other.kind())),
    }
    Ok(())
}

#[test]
fn compact_time_step_back_of_more_than_a_second_is_a_restart() -> TestResult {
    let mut decoder = golden_decoder()?;
    decoder.decode_frame(&clock_record(T0, diag_time(D0, 0)), 1)?;
    let ahead_frame = compact(diag_time(D0 + 1_000, 0), STORE_HASH, MAIN_SELECTOR, 1, &[1]);
    let ahead = decode(&mut decoder, &ahead_frame, 2)?;
    assert_eq!(ahead.time.modem_ts, Some(T0 + 1_000 * TICKS_PER_DIAG_UNIT));

    // Back by exactly one second (800 units of 1.25 ms): reordered, the clock record stays.
    let reordered_frame = compact(diag_time(D0 + 200, 0), STORE_HASH, MAIN_SELECTOR, 1, &[2]);
    let reordered = decode(&mut decoder, &reordered_frame, 3)?;
    assert_eq!(
        reordered.time.modem_ts,
        Some(T0 + 200 * TICKS_PER_DIAG_UNIT)
    );
    assert_eq!(decoder.stats().restarts, 0);

    // Back by more than one second from the newest 0x99 time: the modem restarted.
    let restart_frame = compact(diag_time(D0 + 199, 0), STORE_HASH, MAIN_SELECTOR, 1, &[3]);
    let restarted = decode(&mut decoder, &restart_frame, 4)?;
    assert_eq!(restarted.time.modem_ts, None);
    assert_eq!(decoder.stats().restarts, 1);

    // Later frames have no modem time until the next clock record.
    let later_frame = compact(diag_time(D0 + 300, 0), STORE_HASH, MAIN_SELECTOR, 1, &[4]);
    assert_eq!(decode(&mut decoder, &later_frame, 5)?.time.modem_ts, None);
    decoder.decode_frame(&clock_record(T0, diag_time(D0 + 300, 0)), 6)?;
    let paired_frame = compact(diag_time(D0 + 301, 0), STORE_HASH, MAIN_SELECTOR, 1, &[5]);
    let paired = decode(&mut decoder, &paired_frame, 7)?;
    assert_eq!(paired.time.modem_ts, Some(T0 + TICKS_PER_DIAG_UNIT));
    assert_eq!(decoder.stats().restarts, 1);
    Ok(())
}

#[test]
fn mtrace_hash_in_two_databases_uses_the_main_one_and_is_counted() -> TestResult {
    let other_guid = "00000000-0000-4000-8000-00000000abcd";
    let other_text = String::from_utf8(MAIN_TEXT.to_vec())?.replace(MAIN_GUID, other_guid);
    let set = QdbSet::new(vec![
        index_from_text(MAIN_GUID, MAIN_TEXT)?,
        index_from_text(other_guid, other_text.as_bytes())?,
    ])?;
    let mut decoder = F3Decoder::new(Arc::new(set))?;
    let record = decode(&mut decoder, &mtrace(T0, SYN_MT_THREE, 3, &[1, 2, 3]), 1)?;
    assert_eq!(record.text.as_deref(), Some("three 1 2 3"));
    assert_eq!(record.qdb_sha256, Some(sha256(MAIN_TEXT)));
    assert_eq!(decoder.stats().mtrace_ambiguous, 1);

    // In the golden set every Mtrace hash is in one database only.
    let mut golden = golden_decoder()?;
    decode(&mut golden, &mtrace(T0, SYN_MT_THREE, 3, &[1, 2, 3]), 1)?;
    assert_eq!(golden.stats().mtrace_ambiguous, 0);
    Ok(())
}

#[test]
fn arg_list_is_fixed_and_refuses_an_argument_past_the_format_maximum() {
    use nj_f3::decode::{ArgList, MAX_ARGS};
    let mut list = ArgList::new();
    assert!(list.is_empty());
    for value in 0..MAX_ARGS {
        assert!(list.push(value as u32));
    }
    assert_eq!(list.len(), MAX_ARGS);
    assert!(!list.push(1));
    assert_eq!(list.len(), MAX_ARGS);
    assert_eq!(list[MAX_ARGS - 1], (MAX_ARGS - 1) as u32);
    assert_eq!(MAX_ARGS, 236);
}
