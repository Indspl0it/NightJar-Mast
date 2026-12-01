//! Property tests: untrusted frames and formats never panic.

use std::sync::Arc;

use nj_f3::decode::{ArgMatch, StringArgs, decode_untrusted, render};
use nj_f3::qdb::QdbSet;
use proptest::prelude::*;

use crate::support::{
    MAIN_SELECTOR, MT_STRING_HASH, NBR_HASH, TestResult, VALID_QMDL, clock_record, compact,
    golden_decoder, golden_frames, golden_set, mtrace,
};

/// Turns a helper failure into a property test failure.
fn prop<T>(result: TestResult<T>) -> Result<T, TestCaseError> {
    result.map_err(|error| TestCaseError::fail(error.to_string()))
}

fn frame_strategy() -> impl Strategy<Value = Vec<u8>> {
    prop_oneof![
        proptest::collection::vec(any::<u8>(), 0..64),
        (
            proptest::collection::vec(any::<u8>(), 0..64),
            prop_oneof![Just(0x99u8), Just(0x9Du8)]
        )
            .prop_map(|(mut bytes, first)| {
                bytes.insert(0, first);
                bytes
            }),
        (proptest::collection::vec(any::<u8>(), 0..64), any::<u8>()).prop_map(|(bytes, n)| {
            let mut frame = vec![0x9D, 0xE5, 0x00, 0x01, n];
            frame.extend(bytes);
            frame
        }),
    ]
}

proptest! {
    #[test]
    fn any_frame_decodes_without_panic(frame in frame_strategy()) {
        let mut decoder = prop(golden_decoder())?;
        match decoder.decode_frame(&frame, 1) {
            Ok(Some(record)) => {
                prop_assert!(record.frame_type == 0x99 || record.frame_type == 0x9D);
                prop_assert!(record.args.iter().all(|arg| *arg <= u64::from(u32::MAX)));
            }
            Ok(None) => {}
            Err(error) => prop_assert!(error.is_input_error()),
        }
    }

    #[test]
    fn every_prefix_of_a_valid_frame_is_safe(
        cut in 0usize..40,
        args in proptest::collection::vec(any::<u32>(), 0..6),
    ) {
        let frames = [
            compact(1 << 16, NBR_HASH, MAIN_SELECTOR, 4, &args),
            mtrace(1_000, MT_STRING_HASH, 3, &args),
            clock_record(1_000, 1 << 16),
        ];
        for frame in frames {
            let end = cut.min(frame.len());
            let mut decoder = prop(golden_decoder())?;
            let result = decoder.decode_frame(frame.get(..end).unwrap_or_default(), 1);
            if end < frame.len() {
                // A cut frame is never decoded as a message.
                prop_assert!(!matches!(result, Ok(Some(_))));
            } else {
                prop_assert!(result.is_ok());
            }
        }
    }

    #[test]
    fn any_format_renders_without_panic(
        format in ".{0,80}",
        args in proptest::collection::vec(any::<u32>(), 0..8),
    ) {
        let rendered = render(&format, &args, StringArgs::Pointer);
        prop_assert!(rendered.used_args <= args.len());
        prop_assert!(rendered.used_args <= rendered.conversions);
        prop_assert!(rendered.missing_args <= rendered.conversions);
        if rendered.arg_match == ArgMatch::Equal {
            prop_assert_eq!(rendered.used_args, args.len());
        }
    }

    #[test]
    fn format_without_percent_is_copied(
        format in "[^%]{0,60}",
        args in proptest::collection::vec(any::<u32>(), 0..3),
    ) {
        let rendered = render(&format, &args, StringArgs::Pointer);
        prop_assert!(rendered.text.starts_with(&format));
        prop_assert_eq!(rendered.conversions, 0);
    }

    #[test]
    fn single_byte_flips_of_golden_frames_never_panic(
        index in 0usize..200,
        at in 0usize..64,
        value in any::<u8>(),
    ) {
        let frames = golden_frames(VALID_QMDL);
        let pick = index.checked_rem(frames.len()).unwrap_or(0);
        let Some(mut frame) = frames.get(pick).cloned() else {
            return Err(TestCaseError::fail("the golden stream has no frame"));
        };
        if let Some(byte) = frame.get_mut(at) {
            *byte = value;
        }
        let mut decoder = prop(golden_decoder())?;
        let _ = decoder.decode_frame(&frame, 1);
    }

    #[test]
    fn untrusted_entry_never_panics(bytes in proptest::collection::vec(any::<u8>(), 0..256)) {
        let golden = Arc::new(prop(golden_set())?);
        let stats = decode_untrusted(&golden, &bytes);
        prop_assert!(stats.f3_hits() <= stats.f3_total());
        let empty = Arc::new(QdbSet::default());
        let raw = decode_untrusted(&empty, &bytes);
        prop_assert_eq!(raw.f3_hits(), 0);
    }
}

#[test]
fn untrusted_entry_decodes_separated_frames_in_order() -> TestResult {
    let mut input = clock_record(1_000, 1 << 16);
    input.push(0x7E);
    input.extend(compact(1 << 16, NBR_HASH, MAIN_SELECTOR, 4, &[1, 2, 3, 4]));
    input.push(0x7E);
    input.extend(mtrace(2_000, MT_STRING_HASH, 3, &[5]));
    let stats = decode_untrusted(&Arc::new(golden_set()?), &input);
    assert_eq!(stats.clock_records, 1);
    assert_eq!(stats.compact.frames, 1);
    assert_eq!(stats.mtrace.frames, 1);
    Ok(())
}
