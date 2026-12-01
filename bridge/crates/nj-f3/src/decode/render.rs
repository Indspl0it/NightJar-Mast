//! printf-style rendering of F3 format strings with the frame arguments.
//!
//! The rules follow the `0x99` renderer of the reference decoder (`f3dec.py`), so a `0x99`
//! message renders to the same text byte for byte:
//!
//! * A conversion specifier is `%[flags][width][.precision][length]conversion` with flags from
//!   `-#0 +`, a decimal width or `*`, a length from `hh h ll l j z t q L` and a conversion from
//!   `diouxXcspn`. `%%` gives `%`. A `%` that does not start a specifier stays as it is.
//! * Each conversion takes one 32-bit argument slot, in order. The `l` length is 32 bits on the
//!   modem, so it also takes one slot.
//! * `%d` and `%i` read the slot as a signed 32-bit value. `%u`, `%o`, `%x` and `%X` read it as
//!   unsigned. Flags, width and precision apply as in Python's `%` operator. The length is
//!   ignored.
//! * `%p` gives `0x` and 8 hex digits. `%c` gives the character for a printable ASCII value
//!   (32 to 126) and `?` for any other value. `%s` gives `<str@0x........>` for a `0x99`
//!   pointer, or the string-table text for a `0x9D` string hash (`<str#0x........>` when the
//!   table has no entry).
//! * After `%*`, `%ll`, `%j`, `%q`, `%L` or `%n` the slot layout is unknown (never seen in
//!   captures). That conversion and every later one render as `?`, and the extra arguments are
//!   not listed.
//! * A conversion without an argument renders as `?`. Arguments left over after the last
//!   conversion are appended as ` [+args: 0x.. 0x..]`.
//!
//! One deliberate difference from Python: a width or precision above [`MAX_FIELD_WIDTH`] is
//! cut to it, so that a damaged format can never make the bridge allocate a huge string.

use std::borrow::Cow;
use std::fmt::Write as _;

/// The largest field width or precision that the renderer applies. Larger values are cut to
/// this value.
pub const MAX_FIELD_WIDTH: usize = 256;

/// Where `%s` arguments point.
#[derive(Clone, Copy, Debug)]
pub enum StringArgs<'a> {
    /// The argument is a pointer into modem memory (`0x99` frames). The text is not carried.
    Pointer,
    /// The argument is a hash in the qdb string table (`0x9D` frames).
    Table(&'a dyn StringSource),
}

/// Looks up the text for a `%s` string hash.
pub trait StringSource: std::fmt::Debug {
    /// The text for `hash`, or `None` when the table has no entry.
    fn string(&self, hash: u32) -> Option<Cow<'_, str>>;
}

/// How the arguments of a frame matched the conversions of its format.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ArgMatch {
    /// Each conversion took one argument and no argument was left over.
    Equal,
    /// Each conversion took one argument and arguments were left over.
    Extra,
    /// At least one conversion had no argument and rendered as `?`.
    Missing,
    /// The format has a conversion with an unknown slot layout (`%*`, `%ll`, `%n`, ...).
    SlotLayoutUnknown,
}

/// The result of [`render`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Rendered {
    /// The rendered text.
    pub text: String,
    /// The number of conversion specifiers in the format (`%%` is not one).
    pub conversions: usize,
    /// The number of arguments that conversions took.
    pub used_args: usize,
    /// The number of conversions that had no argument.
    pub missing_args: usize,
    /// How the arguments matched the conversions.
    pub arg_match: ArgMatch,
}

/// The length modifier of a conversion specifier.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Length {
    None,
    Short,
    Char,
    Long,
    LongLong,
    IntMax,
    Size,
    PtrDiff,
    Quad,
    LongDouble,
}

impl Length {
    /// True when the argument does not fit one 32-bit slot, so the slot layout is unknown.
    fn breaks_slots(self) -> bool {
        matches!(
            self,
            Self::LongLong | Self::IntMax | Self::Quad | Self::LongDouble
        )
    }
}

/// The flags of a conversion specifier.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Flags {
    left: bool,
    alternate: bool,
    zero: bool,
    plus: bool,
    space: bool,
}

/// The field width of a conversion specifier.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Width {
    None,
    Star,
    Value(usize),
}

/// One parsed conversion specifier.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Spec {
    flags: Flags,
    width: Width,
    precision: Option<usize>,
    length: Length,
    conversion: u8,
}

/// What starts at a `%` byte.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Token {
    /// `%%`.
    Percent,
    /// A conversion specifier.
    Conversion(Spec),
}

/// Renders `format` with `args`. Never panics, for any format and any arguments.
pub fn render(format: &str, args: &[u32], strings: StringArgs<'_>) -> Rendered {
    let bytes = format.as_bytes();
    let mut out = String::with_capacity(format.len().saturating_add(16));
    let mut next_arg = 0usize;
    let mut conversions = 0usize;
    let mut missing_args = 0usize;
    let mut layout_unknown = false;
    let mut literal_start = 0usize;
    let mut pos = 0usize;

    while let Some(&byte) = bytes.get(pos) {
        if byte != b'%' {
            pos = pos.saturating_add(1);
            continue;
        }
        // Every split point is an ASCII '%' or the end of a specifier, so it is always a
        // character boundary and `get` never returns `None` here.
        out.push_str(format.get(literal_start..pos).unwrap_or_default());
        match parse_token(bytes, pos) {
            None => {
                out.push('%');
                pos = pos.saturating_add(1);
            }
            Some((end, Token::Percent)) => {
                out.push('%');
                pos = end;
            }
            Some((end, Token::Conversion(spec))) => {
                pos = end;
                conversions = conversions.saturating_add(1);
                if spec.width == Width::Star
                    || spec.length.breaks_slots()
                    || spec.conversion == b'n'
                {
                    layout_unknown = true;
                }
                if layout_unknown {
                    out.push('?');
                } else if let Some(&value) = args.get(next_arg) {
                    next_arg = next_arg.saturating_add(1);
                    push_conversion(&mut out, &spec, value, strings);
                } else {
                    missing_args = missing_args.saturating_add(1);
                    out.push('?');
                }
            }
        }
        literal_start = pos;
    }
    out.push_str(format.get(literal_start..).unwrap_or_default());

    let leftover = args.get(next_arg..).unwrap_or_default();
    if !layout_unknown && !leftover.is_empty() {
        out.push_str(" [+args:");
        for value in leftover {
            let _ = write!(out, " {value:#x}");
        }
        out.push(']');
    }

    let arg_match = if layout_unknown {
        ArgMatch::SlotLayoutUnknown
    } else if missing_args > 0 {
        ArgMatch::Missing
    } else if leftover.is_empty() {
        ArgMatch::Equal
    } else {
        ArgMatch::Extra
    };
    Rendered {
        text: out,
        conversions,
        used_args: next_arg,
        missing_args,
        arg_match,
    }
}

/// Parses what starts at the `%` at `start`. Returns the end offset and the token, or `None`
/// when the `%` does not start a specifier.
///
/// The parse is greedy at each step. For this grammar the greedy parse finds a specifier
/// exactly when the reference regular expression does, and the same one: giving back a flag,
/// a digit or a length letter always leaves a byte that cannot follow.
fn parse_token(bytes: &[u8], start: usize) -> Option<(usize, Token)> {
    let mut pos = start.checked_add(1)?;
    if bytes.get(pos) == Some(&b'%') {
        return Some((pos.checked_add(1)?, Token::Percent));
    }

    let mut flags = Flags::default();
    while let Some(&byte) = bytes.get(pos) {
        match byte {
            b'-' => flags.left = true,
            b'#' => flags.alternate = true,
            b'0' => flags.zero = true,
            b'+' => flags.plus = true,
            b' ' => flags.space = true,
            _ => break,
        }
        pos = pos.checked_add(1)?;
    }

    let width = if bytes.get(pos) == Some(&b'*') {
        pos = pos.checked_add(1)?;
        Width::Star
    } else {
        match parse_digits(bytes, pos) {
            Some((value, end)) => {
                pos = end;
                Width::Value(value)
            }
            None => Width::None,
        }
    };

    let mut precision = None;
    if bytes.get(pos) == Some(&b'.')
        && let Some((value, end)) = parse_digits(bytes, pos.checked_add(1)?)
    {
        precision = Some(value);
        pos = end;
    }

    let first = bytes.get(pos).copied();
    let second = bytes.get(pos.checked_add(1)?).copied();
    let (length, consumed) = match (first, second) {
        (Some(b'h'), Some(b'h')) => (Length::Char, 2),
        (Some(b'h'), _) => (Length::Short, 1),
        (Some(b'l'), Some(b'l')) => (Length::LongLong, 2),
        (Some(b'l'), _) => (Length::Long, 1),
        (Some(b'j'), _) => (Length::IntMax, 1),
        (Some(b'z'), _) => (Length::Size, 1),
        (Some(b't'), _) => (Length::PtrDiff, 1),
        (Some(b'q'), _) => (Length::Quad, 1),
        (Some(b'L'), _) => (Length::LongDouble, 1),
        _ => (Length::None, 0),
    };
    pos = pos.checked_add(consumed)?;

    let conversion = *bytes.get(pos)?;
    if !b"diouxXcspn".contains(&conversion) {
        return None;
    }
    Some((
        pos.checked_add(1)?,
        Token::Conversion(Spec {
            flags,
            width,
            precision,
            length,
            conversion,
        }),
    ))
}

/// Parses a non-empty run of ASCII digits at `start`. The value saturates instead of
/// overflowing. Returns the value and the end offset.
fn parse_digits(bytes: &[u8], start: usize) -> Option<(usize, usize)> {
    let mut pos = start;
    let mut value = 0usize;
    while let Some(&byte) = bytes.get(pos) {
        if !byte.is_ascii_digit() {
            break;
        }
        let digit = usize::from(byte.wrapping_sub(b'0'));
        value = value.saturating_mul(10).saturating_add(digit);
        pos = pos.checked_add(1)?;
    }
    (pos > start).then_some((value, pos))
}

/// Appends one converted argument.
fn push_conversion(out: &mut String, spec: &Spec, value: u32, strings: StringArgs<'_>) {
    match spec.conversion {
        b'd' | b'i' => {
            // Reinterpret the 32 bits as a signed value, as the modem stored it.
            let signed = i32::from_ne_bytes(value.to_ne_bytes());
            push_integer(
                out,
                spec,
                b'd',
                signed < 0,
                u64::from(signed.unsigned_abs()),
            );
        }
        b'u' => push_integer(out, spec, b'd', false, u64::from(value)),
        b'o' | b'x' | b'X' => push_integer(out, spec, spec.conversion, false, u64::from(value)),
        b'p' => {
            let _ = write!(out, "0x{value:08x}");
        }
        b'c' => match u8::try_from(value) {
            Ok(byte) if (32..127).contains(&byte) => out.push(char::from(byte)),
            _ => out.push('?'),
        },
        b's' => match strings {
            StringArgs::Pointer => {
                let _ = write!(out, "<str@0x{value:08x}>");
            }
            StringArgs::Table(source) => match source.string(value) {
                Some(text) => out.push_str(&text),
                None => {
                    let _ = write!(out, "<str#0x{value:08x}>");
                }
            },
        },
        // `n` breaks the slot layout before it gets here, and the parser accepts no other
        // conversion. Render `?` rather than guess.
        _ => out.push('?'),
    }
}

/// Appends an integer with Python `%` semantics for flags, width and precision.
///
/// `conversion` is `d` (decimal), `o`, `x` or `X`. `negative` and `magnitude` give the value.
fn push_integer(out: &mut String, spec: &Spec, conversion: u8, negative: bool, magnitude: u64) {
    let mut digits = String::with_capacity(24);
    let _ = match conversion {
        b'o' => write!(digits, "{magnitude:o}"),
        b'x' => write!(digits, "{magnitude:x}"),
        b'X' => write!(digits, "{magnitude:X}"),
        _ => write!(digits, "{magnitude}"),
    };

    let precision = spec.precision.map_or(0, |value| value.min(MAX_FIELD_WIDTH));
    let zeros = precision.saturating_sub(digits.len());

    let sign = if negative {
        "-"
    } else if spec.flags.plus {
        "+"
    } else if spec.flags.space {
        " "
    } else {
        ""
    };
    let prefix = match (spec.flags.alternate, conversion) {
        (true, b'o') => "0o",
        (true, b'x') => "0x",
        (true, b'X') => "0X",
        _ => "",
    };

    let width = match spec.width {
        Width::Value(value) => value.min(MAX_FIELD_WIDTH),
        Width::None | Width::Star => 0,
    };
    let body = sign
        .len()
        .saturating_add(prefix.len())
        .saturating_add(zeros)
        .saturating_add(digits.len());
    let pad = width.saturating_sub(body);

    if spec.flags.left {
        out.push_str(sign);
        out.push_str(prefix);
        push_repeated(out, '0', zeros);
        out.push_str(&digits);
        push_repeated(out, ' ', pad);
    } else if spec.flags.zero {
        out.push_str(sign);
        out.push_str(prefix);
        push_repeated(out, '0', pad.saturating_add(zeros));
        out.push_str(&digits);
    } else {
        push_repeated(out, ' ', pad);
        out.push_str(sign);
        out.push_str(prefix);
        push_repeated(out, '0', zeros);
        out.push_str(&digits);
    }
}

/// Appends `count` copies of `fill`.
fn push_repeated(out: &mut String, fill: char, count: usize) {
    out.extend(std::iter::repeat_n(fill, count));
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pointer(format: &str, args: &[u32]) -> String {
        render(format, args, StringArgs::Pointer).text
    }

    #[test]
    fn percent_percent_is_not_a_conversion() {
        let rendered = render("100%% of %d", &[5], StringArgs::Pointer);
        assert_eq!(rendered.text, "100% of 5");
        assert_eq!(rendered.conversions, 1);
        assert_eq!(rendered.arg_match, ArgMatch::Equal);
    }

    #[test]
    fn lone_percent_stays_literal() {
        assert_eq!(pointer("50%! %", &[]), "50%! %");
        // "% d" is a conversion: a space flag, then `d`.
        assert_eq!(pointer("50% done", &[]), "50?one");
        assert_eq!(pointer("% then %q %5 x", &[]), "% then %q %5 x");
    }

    #[test]
    fn signed_and_unsigned_views() {
        assert_eq!(
            pointer("%d %i %u", &[u32::MAX, 0x8000_0000, u32::MAX]),
            "-1 -2147483648 4294967295"
        );
    }

    #[test]
    fn long_is_one_slot() {
        assert_eq!(pointer("%lu %ld %lx", &[1, u32::MAX, 255]), "1 -1 ff");
    }

    #[test]
    fn huge_width_is_capped() {
        let text = pointer("%999999d", &[1]);
        assert_eq!(text.len(), MAX_FIELD_WIDTH);
        assert!(text.ends_with('1'));
    }

    #[test]
    fn digit_overflow_saturates() {
        let text = pointer("%99999999999999999999999999d|", &[7]);
        assert_eq!(text.len(), MAX_FIELD_WIDTH + 1);
    }

    #[test]
    fn non_ascii_text_is_kept() {
        assert_eq!(pointer("é %d ü", &[3]), "é 3 ü");
    }
}
