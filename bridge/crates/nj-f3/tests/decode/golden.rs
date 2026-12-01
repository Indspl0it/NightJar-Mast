//! Golden tests: the decoder against the reference decoder output and the expected records.

use nj_core::F3Record;
use nj_f3::decode::{DecodeStats, TypeStats};
use nj_f3::qdb::sha256;
use serde_json::Value;

use crate::support::{
    EDGES_QMDL, EXPECTED_JSONL, EXPECTED_STATS, MAIN_TEXT, Must, OEM_TEXT, TestResult, VALID_F3DEC,
    VALID_F3DEC_COUNTS, VALID_QMDL, fail, golden_decoder, golden_frames,
};

/// Parses the count line of the reference decoder: `f3 decoded <hits> unresolved <misses>`.
fn reference_counts() -> TestResult<(u64, u64)> {
    let words: Vec<&str> = VALID_F3DEC_COUNTS.split_whitespace().collect();
    let ["f3", "decoded", hits, "unresolved", misses] = words.as_slice() else {
        return fail(format!("bad count line {VALID_F3DEC_COUNTS:?}"));
    };
    Ok((hits.parse()?, misses.parse()?))
}

/// The reference output lines, without line ends.
fn reference_lines() -> Vec<&'static str> {
    VALID_F3DEC
        .split('\n')
        .map(|line| line.strip_suffix('\r').unwrap_or(line))
        .filter(|line| !line.is_empty())
        .collect()
}

/// Frame bodies with their records, in stream order.
type Records = Vec<(Vec<u8>, F3Record)>;

/// Decodes a golden stream. Every frame gets its own receive time.
fn decode_stream(
    decoder: &mut nj_f3::decode::F3Decoder,
    stream: &[u8],
    first_ns: i64,
) -> TestResult<Records> {
    let mut records = Vec::new();
    for (position, body) in golden_frames(stream).into_iter().enumerate() {
        let received = first_ns
            .checked_add(i64::try_from(position)?.checked_mul(1_000).must()?)
            .must()?;
        match decoder.decode_frame(&body, received) {
            Ok(Some(record)) => {
                assert_eq!(record.time.received_ns, received);
                records.push((body, record));
            }
            Ok(None) => {}
            Err(error) => assert!(error.is_input_error(), "{error}"),
        }
    }
    Ok(records)
}

#[test]
fn compact_lines_equal_the_reference_decoder_byte_for_byte() -> TestResult {
    let mut decoder = golden_decoder()?;
    let hits: Vec<(Vec<u8>, F3Record)> = decode_stream(&mut decoder, VALID_QMDL, 1_000)?
        .into_iter()
        .filter(|(_, record)| record.text.is_some())
        .collect();
    let lines = reference_lines();
    assert_eq!(hits.len(), lines.len(), "one reference line per hit");

    let mut compact_lines = 0usize;
    for ((body, record), line) in hits.iter().zip(&lines) {
        let file = record.file.as_deref().must()?;
        if record.frame_type == 0x99 {
            // The reference prints the low 48 bits of the u64 at offset 4.
            let raw = u64::from_le_bytes(body.get(4..12).must()?.try_into()?) & 0xFFFF_FFFF_FFFF;
            let mine = format!(
                "{raw:>16} {file}:{} {}",
                record.line.must()?,
                record.text.as_deref().must()?
            );
            assert_eq!(&mine, line);
            compact_lines = compact_lines.checked_add(1).must()?;
        } else {
            // 0x9D lines differ on purpose (tag, `?` markers, string table). Same row, though.
            assert!(line.contains(&format!(" {file}:")), "{line}");
        }
    }
    assert_eq!(
        compact_lines, 58,
        "every 0x99 frame of the golden file was compared"
    );
    Ok(())
}

#[test]
fn hit_and_miss_counts_equal_the_reference_decoder() -> TestResult {
    let (reference_hits, reference_misses) = reference_counts()?;
    let mut decoder = golden_decoder()?;
    decode_stream(&mut decoder, VALID_QMDL, 1_000)?;
    let stats = decoder.stats();
    assert_eq!(stats.f3_hits(), reference_hits);
    // The reference counts a stripped row as unresolved, and it looks up offset 12 of every
    // 0x9D frame of 16 bytes or more, blobs and clock records included. No such frame of this
    // file has a hash hit.
    let ours = [
        stats.compact.misses,
        stats.mtrace.misses,
        stats.f3_stripped(),
        stats.blobs,
        stats.clock_records,
        stats.unknown_selector,
    ]
    .iter()
    .sum::<u64>();
    assert_eq!(ours, reference_misses);
    Ok(())
}

#[test]
fn golden_frames_give_the_expected_records_and_counters() -> TestResult {
    let expected: Vec<Value> = EXPECTED_JSONL
        .split('\n')
        .map(|line| line.strip_suffix('\r').unwrap_or(line))
        .filter(|line| !line.is_empty())
        .map(serde_json::from_str)
        .collect::<Result<_, _>>()?;
    let expected_stats: Vec<Value> = serde_json::from_str(EXPECTED_STATS)?;
    assert_eq!(expected_stats.len(), 2);

    let main_sha = sha256(MAIN_TEXT);
    let oem_sha = sha256(OEM_TEXT);
    let mut decoder = golden_decoder()?;
    let mut actual: Vec<(&str, F3Record)> = Vec::new();
    for (position, (name, stream)) in [("valid", VALID_QMDL), ("edges", EDGES_QMDL)]
        .into_iter()
        .enumerate()
    {
        let set_number = i64::try_from(position)?.checked_add(1).must()?;
        let first_ns = 1_000_000i64.checked_mul(set_number).must()?;
        for (_, record) in decode_stream(&mut decoder, stream, first_ns)? {
            actual.push((name, record));
        }
        assert_stats(decoder.stats(), expected_stats.get(position).must()?, name)?;
    }

    assert_eq!(actual.len(), expected.len(), "record count");
    for (index, ((name, record), want)) in actual.iter().zip(&expected).enumerate() {
        let context = format!("record {index} ({name}, hash {})", record.hash);
        assert_eq!(want["file_set"], *name, "{context}");
        assert_eq!(want["frame_type"], record.frame_type, "{context}");
        assert_eq!(want["hash"], record.hash, "{context}");
        assert_eq!(
            opt_u64(&want["modem_ts"])?,
            record.time.modem_ts,
            "{context}: modem time"
        );
        assert_eq!(
            opt_u64(&want["ssid"])?,
            record.ssid.map(u64::from),
            "{context}: ssid"
        );
        assert_eq!(
            opt_u64(&want["level"])?,
            record.level.map(u64::from),
            "{context}: level"
        );
        assert_eq!(
            opt_u64(&want["line"])?,
            record.line.map(u64::from),
            "{context}: line"
        );
        assert_eq!(
            opt_u64(&want["format_id"])?,
            record.format_id.map(u64::from),
            "{context}: format id"
        );
        assert_eq!(
            want["file"].as_str(),
            record.file.as_deref(),
            "{context}: file"
        );
        assert_eq!(
            want["text"].as_str(),
            record.text.as_deref(),
            "{context}: text"
        );
        assert_eq!(want["stripped"], record.stripped, "{context}: stripped");
        assert_eq!(want["arg_width"], record.arg_width, "{context}: width");
        let want_args: Vec<u64> = want["args"]
            .as_array()
            .must()?
            .iter()
            .map(|arg| arg.as_u64().must())
            .collect::<TestResult<_>>()?;
        assert_eq!(want_args, record.args, "{context}: args");
        let want_sha = match want["qdb"].as_str() {
            Some("main") => Some(main_sha),
            Some("oem") => Some(oem_sha),
            None => None,
            Some(other) => return fail(format!("unknown qdb {other}")),
        };
        assert_eq!(want_sha, record.qdb_sha256, "{context}: qdb");
        assert_eq!(record.sub_id, None, "{context}: no header carries a sub id");
    }
    Ok(())
}

fn opt_u64(value: &Value) -> TestResult<Option<u64>> {
    if value.is_null() {
        Ok(None)
    } else {
        Ok(Some(value.as_u64().must()?))
    }
}

/// A counter of an expected stats object. A missing counter reads as `u64::MAX`, so the
/// comparison fails and names it.
fn counter(want: &Value, key: &str) -> u64 {
    want[key].as_u64().unwrap_or(u64::MAX)
}

fn assert_stats(actual: &DecodeStats, want: &Value, name: &str) -> TestResult {
    let field = |key: &str| counter(want, key);
    assert_eq!(actual.blobs, field("blob"), "{name}: blobs");
    assert_eq!(
        actual.clock_records,
        field("clock"),
        "{name}: clock records"
    );
    assert_eq!(actual.malformed, field("malformed"), "{name}: malformed");
    assert_eq!(actual.truncated, field("truncated"), "{name}: truncated");
    assert_eq!(
        actual.unknown_version,
        field("unknown_version"),
        "{name}: unknown version"
    );
    assert_eq!(
        actual.unknown_variant_total(),
        field("unknown_variant"),
        "{name}: variants"
    );
    assert_eq!(
        actual.unknown_selector,
        field("unknown_selector"),
        "{name}: selector"
    );
    assert_eq!(actual.raw_only, field("raw"), "{name}: raw only");
    assert_eq!(actual.restarts, field("restart"), "{name}: restarts");
    assert_eq!(
        actual.mtrace_ambiguous,
        field("mtrace_ambiguous"),
        "{name}: ambiguous"
    );
    assert_type(&actual.compact, &want["f3_99"], name, "0x99");
    assert_type(&actual.mtrace, &want["f3_9d"], name, "0x9D");
    Ok(())
}

fn assert_type(actual: &TypeStats, want: &Value, name: &str, kind: &str) {
    let field = |key: &str| counter(want, key);
    assert_eq!(actual.frames, field("frames"), "{name} {kind}: frames");
    assert_eq!(actual.hits, field("hits"), "{name} {kind}: hits");
    assert_eq!(
        actual.stripped,
        field("stripped"),
        "{name} {kind}: stripped"
    );
    assert_eq!(actual.misses, field("misses"), "{name} {kind}: misses");
    assert_eq!(actual.args_equal, field("equal"), "{name} {kind}: equal");
    assert_eq!(actual.args_extra, field("extra"), "{name} {kind}: extra");
    assert_eq!(
        actual.args_missing,
        field("missing"),
        "{name} {kind}: missing"
    );
    assert_eq!(
        actual.slot_layout_unknown,
        field("lost"),
        "{name} {kind}: layout unknown"
    );
}
