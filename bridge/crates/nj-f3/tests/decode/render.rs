//! Renderer tests: Python `%` vectors and the argument-count rules.

use std::borrow::Cow;

use nj_f3::decode::{ArgMatch, MAX_FIELD_WIDTH, StringArgs, StringSource, render};

use crate::support::{Must, RENDER_VECTORS, TestResult, fail};

#[test]
fn single_conversions_match_python_percent_formatting() -> TestResult {
    let mut checked = 0usize;
    for line in RENDER_VECTORS.split('\n') {
        let line = line.strip_suffix('\r').unwrap_or(line);
        if line.is_empty() {
            continue;
        }
        let fields: Vec<&str> = line.split('\t').collect();
        let [format, value, want] = fields.as_slice() else {
            return fail(format!("bad vector {line:?}"));
        };
        let value: u32 = value.parse()?;
        let rendered = render(format, &[value], StringArgs::Pointer);
        assert_eq!(rendered.text, *want, "format {format:?} value {value}");
        assert_eq!(rendered.arg_match, ArgMatch::Equal);
        checked = checked.checked_add(1).must()?;
    }
    assert!(checked > 600, "only {checked} vectors");
    Ok(())
}

#[test]
fn every_conversion_gets_an_argument_and_extra_arguments_are_appended() {
    let rendered = render("dev: %d, enabled: ", &[13, 1], StringArgs::Pointer);
    assert_eq!(rendered.text, "dev: 13, enabled:  [+args: 0x1]");
    assert_eq!(rendered.conversions, 1);
    assert_eq!(rendered.used_args, 1);
    assert_eq!(rendered.arg_match, ArgMatch::Extra);

    let rendered = render("a %d b", &[0, 0xff, 0x10], StringArgs::Pointer);
    assert_eq!(rendered.text, "a 0 b [+args: 0xff 0x10]");
}

#[test]
fn a_conversion_without_an_argument_renders_a_marker_and_is_counted() {
    let rendered = render("x=%d y=%u z=%x", &[5], StringArgs::Pointer);
    assert_eq!(rendered.text, "x=5 y=? z=?");
    assert_eq!(rendered.missing_args, 2);
    assert_eq!(rendered.arg_match, ArgMatch::Missing);

    let rendered = render("none %s", &[], StringArgs::Pointer);
    assert_eq!(rendered.text, "none ?");
    assert_eq!(rendered.missing_args, 1);
}

#[test]
fn unknown_slot_layout_stops_mapping_and_keeps_extra_arguments_unlisted() {
    for format in [
        "%*d then %d",
        "%lld then %d",
        "%n then %d",
        "%jd then %d",
        "%qd then %d",
    ] {
        let rendered = render(format, &[1, 2, 3], StringArgs::Pointer);
        assert_eq!(rendered.text, "? then ?", "{format}");
        assert_eq!(rendered.arg_match, ArgMatch::SlotLayoutUnknown, "{format}");
        assert_eq!(rendered.used_args, 0);
    }
    // Conversions before the unknown one still take their arguments.
    let rendered = render("%d %Ld %d", &[7, 8, 9], StringArgs::Pointer);
    assert_eq!(rendered.text, "7 ? ?");
    assert_eq!(rendered.used_args, 1);
    // `f` is not a conversion, so `%Lf` is literal text and takes no argument.
    let rendered = render("%d %Lf %d", &[7, 8, 9], StringArgs::Pointer);
    assert_eq!(rendered.text, "7 %Lf 8 [+args: 0x9]");
}

#[test]
fn neighbour_line_renders_numeric_values() {
    let format = "nbr_meas_update cell pci=%d rsrp=%d rsrq=%d";
    let rsrp = u32::from_ne_bytes((-95i32).to_ne_bytes());
    let rsrq = u32::from_ne_bytes((-11i32).to_ne_bytes());
    let rendered = render(format, &[123, rsrp, rsrq], StringArgs::Pointer);
    assert!(
        rendered.text.ends_with("cell pci=123 rsrp=-95 rsrq=-11"),
        "{}",
        rendered.text
    );
    assert_eq!(rendered.arg_match, ArgMatch::Equal);
}

#[derive(Debug)]
struct OneString;

impl StringSource for OneString {
    fn string(&self, hash: u32) -> Option<Cow<'_, str>> {
        (hash == 42).then_some(Cow::Borrowed("WORKER_THREAD"))
    }
}

#[test]
fn string_arguments_use_the_table_or_the_pointer_form() {
    let rendered = render("state=%s other=%s", &[42, 7], StringArgs::Table(&OneString));
    assert_eq!(rendered.text, "state=WORKER_THREAD other=<str#0x00000007>");
    let rendered = render("state=%s", &[0xDEAD_BEEF], StringArgs::Pointer);
    assert_eq!(rendered.text, "state=<str@0xdeadbeef>");
}

#[test]
fn characters_pointers_and_percent_signs() {
    let rendered = render(
        "%c%c%c|%p|100%%|%",
        &[72, 105, 0x7F, 0x1234],
        StringArgs::Pointer,
    );
    assert_eq!(rendered.text, "Hi?|0x00001234|100%|%");
}

#[test]
fn width_and_precision_are_capped() -> TestResult {
    let rendered = render("%999999d|%.999999d", &[1, 2], StringArgs::Pointer);
    let parts: Vec<&str> = rendered.text.split('|').collect();
    let [wide, precise] = parts.as_slice() else {
        return fail(format!("two fields expected in {:?}", rendered.text));
    };
    assert_eq!(wide.len(), MAX_FIELD_WIDTH);
    assert_eq!(precise.len(), MAX_FIELD_WIDTH);
    assert!(wide.trim_start().eq("1"));
    assert!(precise.trim_start_matches('0').eq("2"));
    Ok(())
}

#[test]
fn empty_format_and_no_arguments() {
    let rendered = render("", &[], StringArgs::Pointer);
    assert_eq!(rendered.text, "");
    assert_eq!(rendered.conversions, 0);
    assert_eq!(rendered.arg_match, ArgMatch::Equal);
    let rendered = render("", &[1], StringArgs::Pointer);
    assert_eq!(rendered.text, " [+args: 0x1]");
}
