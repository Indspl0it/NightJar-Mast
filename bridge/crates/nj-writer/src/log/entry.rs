//! One line of the mutation log.

use serde::{Deserialize, Serialize};

use crate::gate::MutationKind;

/// The text that stands for "the target did not exist".
pub const ABSENT: &str = "ABSENT";

/// The largest value one entry may hold, in bytes. The allow-list allows at most 65536 bytes.
pub const MAX_VALUE_BYTES: usize = 65_536;

/// The longest target text, in bytes.
pub const MAX_TARGET_LEN: usize = 512;

/// The state of one mutation.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EntryState {
    /// Logged before the write. The write may or may not have happened.
    Pending,
    /// Written and read back. The new value is in place until a restore.
    Verified,
    /// The write failed and the prior value was put back.
    Failed,
    /// The mutation was undone by a revert or a restore.
    Restored,
}

impl EntryState {
    /// True while the target may still hold the new value, so restore-all must handle it.
    pub const fn is_open(self) -> bool {
        matches!(self, Self::Pending | Self::Verified)
    }
}

/// A value: the bytes, or absent.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Value {
    /// The target did not exist (or is to be removed).
    Absent,
    /// The bytes.
    Bytes(Vec<u8>),
}

impl Value {
    /// The log text: `ABSENT` or lower case hexadecimal.
    pub fn to_text(&self) -> String {
        match self {
            Self::Absent => ABSENT.to_owned(),
            Self::Bytes(bytes) => to_hex(bytes),
        }
    }

    /// Parses the log text. `None` for anything else than `ABSENT` or even-length lower case
    /// hexadecimal of at most [`MAX_VALUE_BYTES`] bytes.
    pub fn from_text(text: &str) -> Option<Self> {
        if text == ABSENT {
            return Some(Self::Absent);
        }
        if text.len() > MAX_VALUE_BYTES.saturating_mul(2) {
            return None;
        }
        let (pairs, rest) = text.as_bytes().as_chunks::<2>();
        if !rest.is_empty() {
            return None;
        }
        let mut out = Vec::with_capacity(pairs.len());
        for [high, low] in pairs {
            out.push(hex_value(*high)?.checked_mul(16)? | hex_value(*low)?);
        }
        Some(Self::Bytes(out))
    }

    fn len(&self) -> usize {
        match self {
            Self::Absent => 0,
            Self::Bytes(bytes) => bytes.len(),
        }
    }
}

/// One mutation log entry.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Entry {
    /// The journal transaction.
    pub txn: u64,
    /// When the entry was written, in `CLOCK_BOOTTIME` nanoseconds.
    pub ts: u64,
    /// The kind of mutation.
    pub kind: MutationKind,
    /// The target in text form.
    pub target: String,
    /// The value before the mutation.
    pub prev: Value,
    /// The value the mutation writes. `Absent` for a remove.
    pub new: Value,
    /// The state.
    pub state: EntryState,
}

/// Why an entry cannot be logged.
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error)]
pub enum EntryError {
    /// The transaction is 0.
    #[error("the entry has no transaction")]
    NoTxn,
    /// The target is empty, too long or has a control character.
    #[error("the entry target is not valid")]
    BadTarget,
    /// A value is larger than [`MAX_VALUE_BYTES`].
    #[error("an entry value is too large")]
    ValueTooLarge,
}

impl Entry {
    /// Checks the entry before it is logged.
    pub fn validate(&self) -> Result<(), EntryError> {
        if self.txn == 0 {
            return Err(EntryError::NoTxn);
        }
        if self.target.is_empty()
            || self.target.len() > MAX_TARGET_LEN
            || self.target.chars().any(char::is_control)
        {
            return Err(EntryError::BadTarget);
        }
        if self.prev.len() > MAX_VALUE_BYTES || self.new.len() > MAX_VALUE_BYTES {
            return Err(EntryError::ValueTooLarge);
        }
        Ok(())
    }

    /// The JSON line, without the line break.
    pub(crate) fn to_line(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string(&Line {
            txn: self.txn,
            ts: self.ts,
            kind: self.kind,
            target: self.target.clone(),
            prev: self.prev.to_text(),
            new: self.new.to_text(),
            state: self.state,
        })
    }

    /// Parses one JSON line. `None` when the line is not a valid entry.
    pub(crate) fn from_line(line: &str) -> Option<Self> {
        let raw: Line = serde_json::from_str(line).ok()?;
        let entry = Self {
            txn: raw.txn,
            ts: raw.ts,
            kind: raw.kind,
            target: raw.target,
            prev: Value::from_text(&raw.prev)?,
            new: Value::from_text(&raw.new)?,
            state: raw.state,
        };
        entry.validate().ok()?;
        Some(entry)
    }
}

/// The JSON shape of a line.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Line {
    txn: u64,
    ts: u64,
    kind: MutationKind,
    target: String,
    prev: String,
    new: String,
    state: EntryState,
}

fn hex_value(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => byte.checked_sub(b'0'),
        b'a'..=b'f' => byte.checked_sub(b'a').and_then(|v| v.checked_add(10)),
        _ => None,
    }
}

fn to_hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len().saturating_mul(2));
    for byte in bytes {
        for nibble in [byte.wrapping_shr(4), byte & 0x0f] {
            if let Some(digit) = DIGITS.get(usize::from(nibble)) {
                out.push(char::from(*digit));
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn value_text_round_trip() {
        for value in [
            Value::Absent,
            Value::Bytes(Vec::new()),
            Value::Bytes(vec![0x00, 0xab, 0xff]),
        ] {
            assert_eq!(Value::from_text(&value.to_text()), Some(value));
        }
        for bad in ["absent", "ABC", "0", "0g", "AB"] {
            assert_eq!(Value::from_text(bad), None, "{bad}");
        }
    }
}
