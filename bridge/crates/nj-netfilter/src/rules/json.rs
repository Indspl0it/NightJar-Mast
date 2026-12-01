//! A small strict JSON reader for the compiled-in downloader allow-list.
//!
//! The crate has no JSON library. The input is a file from the repository,
//! but the reader still bounds the input size and the nesting depth, and it
//! never indexes or panics.

use std::iter::Peekable;
use std::str::Chars;

/// Longest input the reader accepts, in bytes.
pub(crate) const MAX_INPUT_BYTES: usize = 65_536;
/// Deepest nesting of arrays and objects the reader accepts.
pub(crate) const MAX_DEPTH: usize = 16;

/// A JSON value. Numbers keep their source text.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum Value {
    Null,
    Bool(bool),
    Number(String),
    String(String),
    Array(Vec<Value>),
    Object(Vec<(String, Value)>),
}

impl Value {
    /// The value of the first member with this key, for an object.
    pub(crate) fn get(&self, key: &str) -> Option<&Value> {
        match self {
            Self::Object(members) => members
                .iter()
                .find(|(name, _)| name == key)
                .map(|(_, value)| value),
            Self::Null | Self::Bool(_) | Self::Number(_) | Self::String(_) | Self::Array(_) => None,
        }
    }
}

/// The text is not JSON the reader accepts.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum JsonError {
    /// The input is longer than [`MAX_INPUT_BYTES`].
    TooLong,
    /// The nesting is deeper than [`MAX_DEPTH`].
    TooDeep,
    /// The input ended inside a value.
    UnexpectedEnd,
    /// A character is not valid at its place.
    UnexpectedChar,
    /// A string escape is not valid.
    BadEscape,
    /// A number is not valid.
    BadNumber,
    /// Text follows the top-level value.
    TrailingText,
}

/// Parses one JSON document.
pub(crate) fn parse(text: &str) -> Result<Value, JsonError> {
    if text.len() > MAX_INPUT_BYTES {
        return Err(JsonError::TooLong);
    }
    let mut parser = Parser {
        chars: text.chars().peekable(),
        depth: 0,
    };
    parser.skip_ws();
    let value = parser.value()?;
    parser.skip_ws();
    if parser.chars.next().is_some() {
        return Err(JsonError::TrailingText);
    }
    Ok(value)
}

struct Parser<'a> {
    chars: Peekable<Chars<'a>>,
    depth: usize,
}

impl Parser<'_> {
    fn skip_ws(&mut self) {
        while let Some(' ' | '\t' | '\n' | '\r') = self.chars.peek() {
            self.chars.next();
        }
    }

    fn next_char(&mut self) -> Result<char, JsonError> {
        self.chars.next().ok_or(JsonError::UnexpectedEnd)
    }

    fn expect(&mut self, wanted: char) -> Result<(), JsonError> {
        if self.next_char()? == wanted {
            Ok(())
        } else {
            Err(JsonError::UnexpectedChar)
        }
    }

    fn value(&mut self) -> Result<Value, JsonError> {
        match self.chars.peek().copied() {
            None => Err(JsonError::UnexpectedEnd),
            Some('{') => self.nested(Self::object),
            Some('[') => self.nested(Self::array),
            Some('"') => self.string().map(Value::String),
            Some('t') => self.literal("true").map(|()| Value::Bool(true)),
            Some('f') => self.literal("false").map(|()| Value::Bool(false)),
            Some('n') => self.literal("null").map(|()| Value::Null),
            Some('-' | '0'..='9') => self.number(),
            Some(_) => Err(JsonError::UnexpectedChar),
        }
    }

    fn nested(
        &mut self,
        read: fn(&mut Self) -> Result<Value, JsonError>,
    ) -> Result<Value, JsonError> {
        if self.depth >= MAX_DEPTH {
            return Err(JsonError::TooDeep);
        }
        self.depth = self.depth.saturating_add(1);
        let value = read(self);
        self.depth = self.depth.saturating_sub(1);
        value
    }

    fn literal(&mut self, word: &str) -> Result<(), JsonError> {
        for wanted in word.chars() {
            self.expect(wanted)?;
        }
        Ok(())
    }

    fn object(&mut self) -> Result<Value, JsonError> {
        self.expect('{')?;
        let mut members = Vec::new();
        self.skip_ws();
        if self.chars.peek() == Some(&'}') {
            self.chars.next();
            return Ok(Value::Object(members));
        }
        loop {
            self.skip_ws();
            match self.chars.peek() {
                Some('"') => {}
                None => return Err(JsonError::UnexpectedEnd),
                Some(_) => return Err(JsonError::UnexpectedChar),
            }
            let key = self.string()?;
            self.skip_ws();
            self.expect(':')?;
            self.skip_ws();
            let value = self.value()?;
            members.push((key, value));
            self.skip_ws();
            match self.next_char()? {
                ',' => {}
                '}' => return Ok(Value::Object(members)),
                _ => return Err(JsonError::UnexpectedChar),
            }
        }
    }

    fn array(&mut self) -> Result<Value, JsonError> {
        self.expect('[')?;
        let mut items = Vec::new();
        self.skip_ws();
        if self.chars.peek() == Some(&']') {
            self.chars.next();
            return Ok(Value::Array(items));
        }
        loop {
            self.skip_ws();
            items.push(self.value()?);
            self.skip_ws();
            match self.next_char()? {
                ',' => {}
                ']' => return Ok(Value::Array(items)),
                _ => return Err(JsonError::UnexpectedChar),
            }
        }
    }

    fn string(&mut self) -> Result<String, JsonError> {
        self.expect('"')?;
        let mut out = String::new();
        loop {
            match self.next_char()? {
                '"' => return Ok(out),
                '\\' => out.push(self.escape()?),
                c if c < ' ' => return Err(JsonError::UnexpectedChar),
                c => out.push(c),
            }
        }
    }

    fn escape(&mut self) -> Result<char, JsonError> {
        let decoded = match self.next_char()? {
            '"' => '"',
            '\\' => '\\',
            '/' => '/',
            'b' => '\u{8}',
            'f' => '\u{c}',
            'n' => '\n',
            'r' => '\r',
            't' => '\t',
            'u' => {
                let first = self.hex4()?;
                if (0xD800..=0xDBFF).contains(&first) {
                    // A high surrogate must be followed by a low surrogate.
                    self.expect('\\')?;
                    self.expect('u')?;
                    let second = self.hex4()?;
                    if !(0xDC00..=0xDFFF).contains(&second) {
                        return Err(JsonError::BadEscape);
                    }
                    let high = first.checked_sub(0xD800).ok_or(JsonError::BadEscape)?;
                    let low = second.checked_sub(0xDC00).ok_or(JsonError::BadEscape)?;
                    let code = high
                        .checked_mul(0x400)
                        .and_then(|value| value.checked_add(low))
                        .and_then(|value| value.checked_add(0x1_0000))
                        .ok_or(JsonError::BadEscape)?;
                    char::from_u32(code).ok_or(JsonError::BadEscape)?
                } else {
                    char::from_u32(first).ok_or(JsonError::BadEscape)?
                }
            }
            _ => return Err(JsonError::BadEscape),
        };
        Ok(decoded)
    }

    fn hex4(&mut self) -> Result<u32, JsonError> {
        let mut value: u32 = 0;
        for _ in 0..4 {
            let digit = self.next_char()?.to_digit(16).ok_or(JsonError::BadEscape)?;
            value = value
                .checked_mul(16)
                .and_then(|shifted| shifted.checked_add(digit))
                .ok_or(JsonError::BadEscape)?;
        }
        Ok(value)
    }

    fn number(&mut self) -> Result<Value, JsonError> {
        let mut text = String::new();
        while let Some(&c) = self.chars.peek() {
            if c.is_ascii_digit() || matches!(c, '-' | '+' | '.' | 'e' | 'E') {
                text.push(c);
                self.chars.next();
            } else {
                break;
            }
        }
        if !is_json_number(&text) {
            return Err(JsonError::BadNumber);
        }
        Ok(Value::Number(text))
    }
}

/// True when the text follows the JSON number grammar.
fn is_json_number(text: &str) -> bool {
    let mut chars = text.chars().peekable();
    if chars.peek() == Some(&'-') {
        chars.next();
    }
    match chars.next() {
        Some('0') => {}
        Some('1'..='9') => {
            while chars.peek().is_some_and(char::is_ascii_digit) {
                chars.next();
            }
        }
        _ => return false,
    }
    if chars.peek() == Some(&'.') {
        chars.next();
        if !chars.peek().is_some_and(char::is_ascii_digit) {
            return false;
        }
        while chars.peek().is_some_and(char::is_ascii_digit) {
            chars.next();
        }
    }
    if matches!(chars.peek(), Some('e' | 'E')) {
        chars.next();
        if matches!(chars.peek(), Some('+' | '-')) {
            chars.next();
        }
        if !chars.peek().is_some_and(char::is_ascii_digit) {
            return false;
        }
        while chars.peek().is_some_and(char::is_ascii_digit) {
            chars.next();
        }
    }
    chars.next().is_none()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_objects_arrays_and_scalars() -> Result<(), JsonError> {
        let value = parse(
            r#" { "a": [1, -2.5e3, true, false, null], "b": "x\"\u00e9\ud83d\ude00", "c": {} } "#,
        )?;
        let items = Value::Array(vec![
            Value::Number("1".to_owned()),
            Value::Number("-2.5e3".to_owned()),
            Value::Bool(true),
            Value::Bool(false),
            Value::Null,
        ]);
        assert_eq!(value.get("a"), Some(&items));
        assert_eq!(
            value.get("b"),
            Some(&Value::String("x\"\u{e9}\u{1f600}".to_owned()))
        );
        assert_eq!(value.get("c"), Some(&Value::Object(Vec::new())));
        assert_eq!(value.get("d"), None);
        Ok(())
    }

    #[test]
    fn refuses_bad_input() {
        let cases = [
            ("", JsonError::UnexpectedEnd),
            ("{", JsonError::UnexpectedEnd),
            ("[1,]", JsonError::UnexpectedChar),
            ("{\"a\" 1}", JsonError::UnexpectedChar),
            ("{a: 1}", JsonError::UnexpectedChar),
            ("\"\\x\"", JsonError::BadEscape),
            ("\"\\ud83d\"", JsonError::UnexpectedChar),
            ("\"\\ud83d\\u0041\"", JsonError::BadEscape),
            ("01", JsonError::BadNumber),
            ("1.", JsonError::BadNumber),
            ("-", JsonError::BadNumber),
            ("1e", JsonError::BadNumber),
            ("tru", JsonError::UnexpectedEnd),
            ("nul1", JsonError::UnexpectedChar),
            ("1 2", JsonError::TrailingText),
            ("\"a\u{1}\"", JsonError::UnexpectedChar),
        ];
        for (text, error) in cases {
            assert_eq!(parse(text), Err(error), "{text:?}");
        }
    }

    #[test]
    fn bounds_depth_and_size() {
        let deep = format!("{}{}", "[".repeat(MAX_DEPTH), "]".repeat(MAX_DEPTH));
        assert!(parse(&deep).is_ok());
        let too_deep = format!(
            "{}{}",
            "[".repeat(MAX_DEPTH.saturating_add(1)),
            "]".repeat(MAX_DEPTH.saturating_add(1))
        );
        assert_eq!(parse(&too_deep), Err(JsonError::TooDeep));
        let long = format!("\"{}\"", "a".repeat(MAX_INPUT_BYTES));
        assert_eq!(parse(&long), Err(JsonError::TooLong));
    }
}
