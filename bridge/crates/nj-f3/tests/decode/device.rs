//! Comparison with real captures.
//!
//! Real captures and the device databases are never part of the repository. Set these
//! variables to run the comparisons:
//!
//! * `NJ_F3_QDB_MAIN`: the main `.qdb` file of the modem image (first GUID in the QSR4 list).
//! * `NJ_F3_QDB_OEM`: the OEM protection-domain `.qdb` file (second GUID).
//! * `NJ_F3_CAPTURE`: a `.qmdl` capture, for the reference comparison.
//! * `NJ_F3_REFERENCE_OUT`: the output file of `f3dec.py` on that capture and the main
//!   database text.
//! * `NJ_F3_REFERENCE_COUNTS`: what `f3dec.py` printed for the same run (its
//!   `f3 decoded <hits> unresolved <misses>` line is used).
//! * `NJ_F3_CAPTURES`: a list of `.qmdl` captures in the platform path-list form, for the
//!   argument-count rules.
//!
//! The tests need files that are never in the repository, so they are marked ignored. Run them
//! with `cargo test --test decode -- --ignored device_` after setting the variables. Run
//! without them, they fail and name the missing variables.

use std::path::PathBuf;
use std::sync::Arc;

use nj_f3::decode::F3Decoder;
use nj_f3::qdb::{QdbIndex, QdbSet, Section, sha256};

use crate::support::{Must, TestResult, fail, hdlc_frames};

fn env_path(name: &str) -> TestResult<PathBuf> {
    match std::env::var_os(name) {
        Some(value) => Ok(PathBuf::from(value)),
        None => fail(format!("set {name} to run the device comparison")),
    }
}

fn device_set() -> TestResult<QdbSet> {
    let mut indexes = Vec::new();
    for name in ["NJ_F3_QDB_MAIN", "NJ_F3_QDB_OEM"] {
        let bytes = std::fs::read(env_path(name)?)?;
        indexes.push(QdbIndex::build(&bytes, &sha256(&bytes))?);
    }
    Ok(QdbSet::new(indexes)?)
}

/// Frame bodies with their records, in capture order.
type Decoded = Vec<(Vec<u8>, Option<nj_core::F3Record>)>;

/// Decodes every frame of a capture. Returns the frame bodies with their records.
fn decode_capture(decoder: &mut F3Decoder, capture: &[u8]) -> TestResult<Decoded> {
    let (frames, bad_crc) = hdlc_frames(capture);
    assert_eq!(bad_crc, 0, "the captures have no bad CRC");
    let mut out = Vec::with_capacity(frames.len());
    for (position, body) in frames.into_iter().enumerate() {
        let received = i64::try_from(position)?.checked_mul(1_000).must()?;
        let record = match decoder.decode_frame(&body, received) {
            Ok(record) => record,
            Err(error) => {
                assert!(error.is_input_error(), "{error}");
                None
            }
        };
        out.push((body, record));
    }
    Ok(out)
}

fn ratio(part: u64, whole: u64) -> f64 {
    if whole == 0 {
        1.0
    } else {
        part as f64 / whole as f64
    }
}

#[test]
#[ignore = "needs the device files named in the module documentation"]
fn device_capture_counts_and_compact_lines_equal_the_reference_decoder() -> TestResult {
    let set = device_set()?;
    let capture = std::fs::read(env_path("NJ_F3_CAPTURE")?).must()?;
    let reference_text = std::fs::read_to_string(env_path("NJ_F3_REFERENCE_OUT")?).must()?;
    let reference_lines: Vec<&str> = reference_text
        .split('\n')
        .map(|line| line.strip_suffix('\r').unwrap_or(line))
        .filter(|line| !line.is_empty())
        .collect();
    let counts_text = std::fs::read_to_string(env_path("NJ_F3_REFERENCE_COUNTS")?).must()?;
    let counts_line = counts_text
        .lines()
        .find(|line| line.starts_with("f3 decoded"))
        .must()?;
    let words: Vec<&str> = counts_line.split_whitespace().collect();
    let [_, _, hits, _, misses, ..] = words.as_slice() else {
        return fail(format!("bad count line {counts_line:?}"));
    };
    let reference_hits: u64 = hits.parse()?;
    let reference_misses: u64 = misses.parse()?;

    let mut decoder = F3Decoder::new(Arc::new(set)).must()?;
    let decoded = decode_capture(&mut decoder, &capture)?;

    // The reference rule, written out: every 0x99 or 0x9D frame of 16 bytes or more, looked up
    // in the main database, any section, a hit when the row has a file.
    let main = decoder.qdb_set().must()?.iter().next().must()?;
    let considered: Vec<&Vec<u8>> = decoded
        .iter()
        .map(|(body, _)| body)
        .filter(|body| body.len() >= 16 && matches!(body.first(), Some(0x99 | 0x9D)))
        .collect();
    let rule_hits = considered
        .iter()
        .filter(|body| {
            let Some(hash) = body
                .get(12..16)
                .and_then(|bytes| <[u8; 4]>::try_from(bytes).ok())
            else {
                return false;
            };
            let hash = u32::from_le_bytes(hash);
            Section::ALL
                .into_iter()
                .filter(|section| *section != Section::QtraceStr)
                .any(|section| {
                    main.lookup(section, hash)
                        .is_some_and(|row| !row.stripped())
                })
        })
        .count();
    assert_eq!(
        u64::try_from(rule_hits).must()?,
        reference_hits,
        "reference rule"
    );
    let considered_count = u64::try_from(considered.len()).must()?;
    assert_eq!(
        considered_count.checked_sub(reference_hits).must()?,
        reference_misses
    );

    // This decoder: same hits, and every frame the reference calls unresolved is a stripped
    // row, a miss, or a skipped 0x9D blob or clock record.
    let stats = decoder.stats().clone();
    eprintln!("device capture: {stats:?}");
    assert_eq!(stats.f3_hits(), reference_hits, "hits");
    let skipped_long = decoded
        .iter()
        .filter(|(body, record)| {
            record.is_none() && body.len() >= 16 && matches!(body.first(), Some(0x99 | 0x9D))
        })
        .count();
    let skipped_long = u64::try_from(skipped_long)?;
    let unresolved = stats
        .f3_stripped()
        .checked_add(stats.compact.misses)
        .and_then(|sum| sum.checked_add(stats.mtrace.misses))
        .and_then(|sum| sum.checked_add(stats.unknown_selector))
        .and_then(|sum| sum.checked_add(skipped_long))
        .must()?;
    assert_eq!(unresolved, reference_misses, "misses");

    // Every 0x99 line equals the reference line byte for byte.
    let hits: Vec<&(Vec<u8>, Option<nj_core::F3Record>)> = decoded
        .iter()
        .filter(|(_, record)| record.as_ref().is_some_and(|record| record.text.is_some()))
        .collect();
    assert_eq!(hits.len(), reference_lines.len());
    let mut compact_lines = 0usize;
    for ((body, record), line) in hits.into_iter().zip(&reference_lines) {
        let record = record.as_ref().must()?;
        if record.frame_type != 0x99 {
            continue;
        }
        let raw = u64::from_le_bytes(body.get(4..12).must()?.try_into()?) & 0xFFFF_FFFF_FFFF;
        let mine = format!(
            "{raw:>16} {}:{} {}",
            record.file.as_deref().must()?,
            record.line.must()?,
            record.text.as_deref().must()?
        );
        assert_eq!(&mine, line);
        compact_lines = compact_lines.checked_add(1).must()?;
    }
    assert_eq!(u64::try_from(compact_lines).must()?, stats.compact.hits);
    eprintln!("device capture: {compact_lines} 0x99 lines equal the reference");
    Ok(())
}

#[test]
#[ignore = "needs the device files named in the module documentation"]
fn device_captures_meet_the_argument_count_rules() -> TestResult {
    let list = std::env::var_os("NJ_F3_CAPTURES").must()?;
    let mut checked = 0usize;
    for path in std::env::split_paths(&list) {
        let capture = std::fs::read(&path).must()?;
        let mut decoder = F3Decoder::new(Arc::new(device_set()?)).must()?;
        let decoded = decode_capture(&mut decoder, &capture)?;
        let stats = decoder.stats();
        let compact = &stats.compact;
        let mtrace = &stats.mtrace;

        // 0x9D: the argument count equals the conversion count for at least 99% of hits.
        let mtrace_equal = ratio(mtrace.args_equal, mtrace.hits);
        // All hits: no conversion without an argument for at least 99.999% of hits.
        let hits = stats.f3_hits();
        let without_missing = compact
            .hits_without_missing_args()
            .checked_add(mtrace.hits_without_missing_args())
            .must()?;
        let no_missing = ratio(without_missing, hits);
        // Reported metric only: strict equality over both frame types.
        let strict = ratio(
            compact.args_equal.checked_add(mtrace.args_equal).must()?,
            hits,
        );
        eprintln!(
            "{}: 0x9D equal {:.4}%, no missing argument {:.5}%, strict equal {:.4}%",
            path.display(),
            mtrace_equal * 100.0,
            no_missing * 100.0,
            strict * 100.0
        );
        assert!(mtrace_equal >= 0.99, "0x9D equal ratio {mtrace_equal}");
        assert!(no_missing >= 0.999_99, "no-missing ratio {no_missing}");

        // Neighbour lines render numeric values.
        let mut neighbour_lines = 0usize;
        for (_, record) in &decoded {
            let Some(text) = record.as_ref().and_then(|record| record.text.as_deref()) else {
                continue;
            };
            let Some(start) = text.find(" pci=").filter(|_| text.contains(" rsrp=")) else {
                continue;
            };
            for key in ["pci=", "rsrp=", "rsrq="] {
                let key_start = start
                    .checked_add(text.get(start..).must()?.find(key).must()?)
                    .must()?;
                let value_start = key_start.checked_add(key.len()).must()?;
                let value: String = text
                    .get(value_start..)
                    .must()?
                    .chars()
                    .take_while(|c| *c == '-' || c.is_ascii_digit())
                    .collect();
                assert!(value.parse::<i64>().is_ok(), "{text}");
            }
            neighbour_lines = neighbour_lines.checked_add(1).must()?;
        }
        eprintln!(
            "{}: {neighbour_lines} neighbour lines are numeric",
            path.display()
        );
        checked = checked.checked_add(1).must()?;
    }
    assert!(checked > 0, "NJ_F3_CAPTURES names no capture");
    Ok(())
}
