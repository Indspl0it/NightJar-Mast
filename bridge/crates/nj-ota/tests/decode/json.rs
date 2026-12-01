//! A small JSON reader for the test corpus. The crate has no JSON dependency.
//!
//! It reads objects, arrays, strings without escapes other than `\"` and `\\`, whole numbers,
//! `true`, `false` and `null`. That is all the corpus uses. An object keeps its keys in order.

/// One JSON value.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Value {
    /// `null`.
    Null,
    /// `true` or `false`.
    Bool(bool),
    /// A whole number.
    Int(i64),
    /// A string.
    Str(String),
    /// An array.
    Arr(Vec<Value>),
    /// An object, keys in file order.
    Obj(Vec<(String, Value)>),
}

impl Value {
    /// The member `key` of an object.
    pub fn get(&self, key: &str) -> Option<&Value> {
        match self {
            Value::Obj(members) => members.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    /// The text of a string.
    pub fn as_str(&self) -> Option<&str> {
        match self {
            Value::Str(text) => Some(text),
            _ => None,
        }
    }

    /// The members of an object.
    pub fn members(&self) -> Option<&[(String, Value)]> {
        match self {
            Value::Obj(members) => Some(members),
            _ => None,
        }
    }

    /// The items of an array.
    pub fn items(&self) -> Option<&[Value]> {
        match self {
            Value::Arr(items) => Some(items),
            _ => None,
        }
    }

    /// Equal values. Objects are equal when they have the same keys with equal values, in any
    /// order.
    pub fn same(&self, other: &Value) -> bool {
        match (self, other) {
            (Value::Obj(a), Value::Obj(b)) => {
                a.len() == b.len()
                    && a.iter()
                        .all(|(key, value)| other.get(key).is_some_and(|v| value.same(v)))
            }
            (Value::Arr(a), Value::Arr(b)) => {
                a.len() == b.len() && a.iter().zip(b.iter()).all(|(x, y)| x.same(y))
            }
            _ => self == other,
        }
    }
}

/// Reads one JSON document.
pub fn parse(text: &str) -> Result<Value, String> {
    let mut reader = Reader {
        bytes: text.as_bytes(),
        pos: 0,
    };
    let value = reader.value()?;
    reader.space();
    if reader.pos != reader.bytes.len() {
        return Err(format!("text after the value at byte {}", reader.pos));
    }
    Ok(value)
}

struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl Reader<'_> {
    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn next(&mut self) -> Option<u8> {
        let byte = self.peek()?;
        self.pos = self.pos.saturating_add(1);
        Some(byte)
    }

    fn space(&mut self) {
        while self.peek().is_some_and(|b| b.is_ascii_whitespace()) {
            self.pos = self.pos.saturating_add(1);
        }
    }

    fn expect(&mut self, byte: u8) -> Result<(), String> {
        self.space();
        match self.next() {
            Some(found) if found == byte => Ok(()),
            found => Err(format!(
                "expected {:?} at byte {}, found {found:?}",
                char::from(byte),
                self.pos
            )),
        }
    }

    fn word(&mut self, word: &str, value: Value) -> Result<Value, String> {
        for expected in word.bytes() {
            if self.next() != Some(expected) {
                return Err(format!("bad word near byte {}", self.pos));
            }
        }
        Ok(value)
    }

    fn value(&mut self) -> Result<Value, String> {
        self.space();
        match self.peek() {
            Some(b'{') => self.object(),
            Some(b'[') => self.array(),
            Some(b'"') => self.string().map(Value::Str),
            Some(b't') => self.word("true", Value::Bool(true)),
            Some(b'f') => self.word("false", Value::Bool(false)),
            Some(b'n') => self.word("null", Value::Null),
            Some(b'-' | b'0'..=b'9') => self.number(),
            other => Err(format!("unexpected {other:?} at byte {}", self.pos)),
        }
    }

    fn object(&mut self) -> Result<Value, String> {
        self.expect(b'{')?;
        let mut members = Vec::new();
        self.space();
        if self.peek() == Some(b'}') {
            self.next();
            return Ok(Value::Obj(members));
        }
        loop {
            self.space();
            let key = self.string()?;
            self.expect(b':')?;
            let value = self.value()?;
            members.push((key, value));
            self.space();
            match self.next() {
                Some(b',') => continue,
                Some(b'}') => return Ok(Value::Obj(members)),
                other => return Err(format!("bad object at byte {}: {other:?}", self.pos)),
            }
        }
    }

    fn array(&mut self) -> Result<Value, String> {
        self.expect(b'[')?;
        let mut items = Vec::new();
        self.space();
        if self.peek() == Some(b']') {
            self.next();
            return Ok(Value::Arr(items));
        }
        loop {
            items.push(self.value()?);
            self.space();
            match self.next() {
                Some(b',') => continue,
                Some(b']') => return Ok(Value::Arr(items)),
                other => return Err(format!("bad array at byte {}: {other:?}", self.pos)),
            }
        }
    }

    fn string(&mut self) -> Result<String, String> {
        self.expect(b'"')?;
        let mut out = Vec::new();
        loop {
            match self.next() {
                None => return Err("the text ends inside a string".to_owned()),
                Some(b'"') => break,
                Some(b'\\') => match self.next() {
                    Some(escaped @ (b'"' | b'\\' | b'/')) => out.push(escaped),
                    other => return Err(format!("unsupported escape {other:?}")),
                },
                Some(byte) => out.push(byte),
            }
        }
        String::from_utf8(out).map_err(|error| error.to_string())
    }

    fn number(&mut self) -> Result<Value, String> {
        let start = self.pos;
        if self.peek() == Some(b'-') {
            self.next();
        }
        while self.peek().is_some_and(|b| b.is_ascii_digit()) {
            self.next();
        }
        let text = self
            .bytes
            .get(start..self.pos)
            .and_then(|digits| std::str::from_utf8(digits).ok())
            .ok_or("bad number")?;
        text.parse::<i64>()
            .map(Value::Int)
            .map_err(|error| format!("{text}: {error}"))
    }
}

#[test]
fn the_reader_reads_every_form() -> Result<(), String> {
    let value = parse(r#" {"a": [1, -2, true, false, null], "b": {"c": "x\"y"}, "d": []} "#)?;
    let a = value.get("a").and_then(Value::items).ok_or("no a")?;
    assert_eq!(
        a,
        [
            Value::Int(1),
            Value::Int(-2),
            Value::Bool(true),
            Value::Bool(false),
            Value::Null
        ]
    );
    let c = value
        .get("b")
        .and_then(|b| b.get("c"))
        .and_then(Value::as_str);
    assert_eq!(c, Some("x\"y"));
    assert!(parse("{").is_err());
    assert!(parse("[1,]").is_err());
    assert!(parse("1 2").is_err());
    let left = parse(r#"{"x": 1, "y": 2}"#)?;
    let right = parse(r#"{"y": 2, "x": 1}"#)?;
    assert!(left.same(&right));
    assert!(!left.same(&parse(r#"{"x": 1}"#)?));
    Ok(())
}
