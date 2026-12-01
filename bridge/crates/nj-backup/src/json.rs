//! A small, strict JSON reader and writer for the backup manifest.
//!
//! The reader accepts objects, arrays, strings, non-negative integers, `true`, `false` and
//! `null`. It refuses input longer than [`MAX_JSON_LEN`], nesting deeper than [`MAX_DEPTH`],
//! more than [`MAX_ITEMS`] values, and integers that do not fit a `u64`. It never panics.

use std::collections::BTreeMap;

/// The longest manifest text that is read, in bytes.
pub const MAX_JSON_LEN: usize = 64 * 1024;

/// The deepest nesting of objects and arrays.
pub const MAX_DEPTH: usize = 8;

/// The most values in one document.
pub const MAX_ITEMS: usize = 4096;

/// One JSON value.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Value {
    /// `null`.
    Null,
    /// `true` or `false`.
    Bool(bool),
    /// A non-negative integer.
    Int(u64),
    /// A string.
    Str(String),
    /// An array.
    Array(Vec<Value>),
    /// An object. A duplicate key is refused.
    Object(BTreeMap<String, Value>),
}

impl Value {
    /// The member `key` of an object.
    pub fn get(&self, key: &str) -> Option<&Value> {
        match self {
            Self::Object(map) => map.get(key),
            _ => None,
        }
    }

    /// The string, if this is a string.
    pub fn as_str(&self) -> Option<&str> {
        match self {
            Self::Str(text) => Some(text),
            _ => None,
        }
    }

    /// The integer, if this is an integer.
    pub fn as_u64(&self) -> Option<u64> {
        match self {
            Self::Int(n) => Some(*n),
            _ => None,
        }
    }

    /// The boolean, if this is a boolean.
    pub fn as_bool(&self) -> Option<bool> {
        match self {
            Self::Bool(b) => Some(*b),
            _ => None,
        }
    }

    /// The items, if this is an array.
    pub fn as_array(&self) -> Option<&[Value]> {
        match self {
            Self::Array(items) => Some(items),
            _ => None,
        }
    }
}

/// Why a document was refused. The text names the rule, never the input.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("manifest JSON refused: {0}")]
pub struct JsonError(pub &'static str);

struct Parser<'a> {
    bytes: &'a [u8],
    pos: usize,
    items: usize,
}

impl Parser<'_> {
    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn bump(&mut self) -> Option<u8> {
        let byte = self.peek()?;
        self.pos = self.pos.saturating_add(1);
        Some(byte)
    }

    fn skip_space(&mut self) {
        while matches!(self.peek(), Some(b' ' | b'\n' | b'\r' | b'\t')) {
            self.pos = self.pos.saturating_add(1);
        }
    }

    fn expect(&mut self, byte: u8) -> Result<(), JsonError> {
        self.skip_space();
        if self.bump() == Some(byte) {
            Ok(())
        } else {
            Err(JsonError("unexpected character"))
        }
    }

    fn literal(&mut self, word: &[u8]) -> Result<(), JsonError> {
        let end = self
            .pos
            .checked_add(word.len())
            .ok_or(JsonError("too long"))?;
        if self.bytes.get(self.pos..end) == Some(word) {
            self.pos = end;
            Ok(())
        } else {
            Err(JsonError("bad literal"))
        }
    }

    fn value(&mut self, depth: usize) -> Result<Value, JsonError> {
        self.items = self.items.saturating_add(1);
        if self.items > MAX_ITEMS {
            return Err(JsonError("too many values"));
        }
        self.skip_space();
        match self.peek() {
            Some(b'{') => self.object(depth),
            Some(b'[') => self.array(depth),
            Some(b'"') => self.string().map(Value::Str),
            Some(b't') => self.literal(b"true").map(|()| Value::Bool(true)),
            Some(b'f') => self.literal(b"false").map(|()| Value::Bool(false)),
            Some(b'n') => self.literal(b"null").map(|()| Value::Null),
            Some(b'0'..=b'9') => self.number(),
            _ => Err(JsonError("unexpected character")),
        }
    }

    fn nested(depth: usize) -> Result<usize, JsonError> {
        let next = depth.saturating_add(1);
        if next > MAX_DEPTH {
            return Err(JsonError("nested too deep"));
        }
        Ok(next)
    }

    fn object(&mut self, depth: usize) -> Result<Value, JsonError> {
        let depth = Self::nested(depth)?;
        self.expect(b'{')?;
        let mut map = BTreeMap::new();
        self.skip_space();
        if self.peek() == Some(b'}') {
            self.pos = self.pos.saturating_add(1);
            return Ok(Value::Object(map));
        }
        loop {
            self.skip_space();
            let key = self.string()?;
            self.expect(b':')?;
            let value = self.value(depth)?;
            if map.insert(key, value).is_some() {
                return Err(JsonError("duplicate key"));
            }
            self.skip_space();
            match self.bump() {
                Some(b',') => {}
                Some(b'}') => return Ok(Value::Object(map)),
                _ => return Err(JsonError("unexpected character")),
            }
        }
    }

    fn array(&mut self, depth: usize) -> Result<Value, JsonError> {
        let depth = Self::nested(depth)?;
        self.expect(b'[')?;
        let mut items = Vec::new();
        self.skip_space();
        if self.peek() == Some(b']') {
            self.pos = self.pos.saturating_add(1);
            return Ok(Value::Array(items));
        }
        loop {
            items.push(self.value(depth)?);
            self.skip_space();
            match self.bump() {
                Some(b',') => {}
                Some(b']') => return Ok(Value::Array(items)),
                _ => return Err(JsonError("unexpected character")),
            }
        }
    }

    fn number(&mut self) -> Result<Value, JsonError> {
        let start = self.pos;
        while matches!(self.peek(), Some(b'0'..=b'9')) {
            self.pos = self.pos.saturating_add(1);
        }
        if matches!(self.peek(), Some(b'.' | b'e' | b'E')) {
            return Err(JsonError("only whole numbers are allowed"));
        }
        let digits = self
            .bytes
            .get(start..self.pos)
            .ok_or(JsonError("bad number"))?;
        if digits.len() > 1 && digits.first() == Some(&b'0') {
            return Err(JsonError("leading zero"));
        }
        let text = std::str::from_utf8(digits).map_err(|_| JsonError("bad number"))?;
        text.parse()
            .map(Value::Int)
            .map_err(|_| JsonError("number too large"))
    }

    fn hex4(&mut self) -> Result<u32, JsonError> {
        let mut code = 0u32;
        for _ in 0..4 {
            let digit = self
                .bump()
                .and_then(|b| char::from(b).to_digit(16))
                .ok_or(JsonError("bad escape"))?;
            code = code.wrapping_shl(4) | digit;
        }
        Ok(code)
    }

    fn string(&mut self) -> Result<String, JsonError> {
        if self.bump() != Some(b'"') {
            return Err(JsonError("expected a string"));
        }
        let mut out: Vec<u8> = Vec::new();
        loop {
            match self.bump().ok_or(JsonError("unterminated string"))? {
                b'"' => break,
                b'\\' => {
                    let escaped = match self.bump().ok_or(JsonError("bad escape"))? {
                        b'"' => '"',
                        b'\\' => '\\',
                        b'/' => '/',
                        b'b' => '\u{8}',
                        b'f' => '\u{c}',
                        b'n' => '\n',
                        b'r' => '\r',
                        b't' => '\t',
                        b'u' => {
                            let code = self.hex4()?;
                            char::from_u32(code).ok_or(JsonError("escape is not a character"))?
                        }
                        _ => return Err(JsonError("bad escape")),
                    };
                    let mut buf = [0u8; 4];
                    out.extend_from_slice(escaped.encode_utf8(&mut buf).as_bytes());
                }
                byte if byte < 0x20 => return Err(JsonError("control character in string")),
                byte => out.push(byte),
            }
        }
        String::from_utf8(out).map_err(|_| JsonError("string is not UTF-8"))
    }
}

/// Parses one document. Nothing but white space may follow the value.
pub fn parse(text: &[u8]) -> Result<Value, JsonError> {
    if text.len() > MAX_JSON_LEN {
        return Err(JsonError("document too long"));
    }
    let mut parser = Parser {
        bytes: text,
        pos: 0,
        items: 0,
    };
    let value = parser.value(0)?;
    parser.skip_space();
    if parser.pos != text.len() {
        return Err(JsonError("text after the value"));
    }
    Ok(value)
}

/// Writes `text` as a JSON string with quotes and escapes.
pub fn write_str(out: &mut String, text: &str) {
    out.push('"');
    for c in text.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if u32::from(c) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", u32::from(c)));
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_the_supported_forms() -> Result<(), JsonError> {
        let value = parse(br#" {"a": [1, true, false, null, "x\n\u00e9\"\\/"], "b": {}} "#)?;
        let items = value.get("a").and_then(Value::as_array).unwrap_or_default();
        assert_eq!(items.len(), 5);
        assert_eq!(items.first().and_then(Value::as_u64), Some(1));
        assert_eq!(items.get(4).and_then(Value::as_str), Some("x\n\u{e9}\"\\/"));
        assert_eq!(value.get("b"), Some(&Value::Object(BTreeMap::new())));
        assert_eq!(parse(b"18446744073709551615")?, Value::Int(u64::MAX));
        Ok(())
    }

    #[test]
    fn refuses_bad_documents() {
        let bad: [&[u8]; 16] = [
            b"",
            b"{",
            b"{\"a\":1,}",
            b"[1,]",
            b"{\"a\":1,\"a\":2}",
            b"01",
            b"1.5",
            b"-1",
            b"18446744073709551616",
            b"\"abc",
            b"\"\\x\"",
            b"\"\\ud800\"",
            b"\"a\tb\"",
            b"tru",
            b"{} x",
            b"[[[[[[[[[1]]]]]]]]]",
        ];
        for text in bad {
            assert!(parse(text).is_err(), "{:?}", String::from_utf8_lossy(text));
        }
        assert!(parse(&vec![b' '; MAX_JSON_LEN.saturating_add(1)]).is_err());
    }

    #[test]
    fn written_strings_parse_back() -> Result<(), JsonError> {
        let text = "q\"b\\n\nt\tc\u{1}é";
        let mut out = String::new();
        write_str(&mut out, text);
        assert_eq!(parse(out.as_bytes())?, Value::Str(text.to_owned()));
        Ok(())
    }

    #[test]
    fn every_prefix_is_refused_without_panic() {
        let doc = br#"{"k":[1,"s\u0041",{"x":true}]}"#;
        assert!(parse(doc).is_ok());
        for len in 0..doc.len() {
            assert!(parse(&doc[..len]).is_err());
        }
    }
}
