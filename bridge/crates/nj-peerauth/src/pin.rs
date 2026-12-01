//! The signing certificate pin compiled into the bridge.
//!
//! The pin comes from the `NJ_CERT_SHA256` variable at build time. A release build sets it to
//! the suite APK key certificate digest, and a debug build sets it to the digest of the
//! developer's debug certificate. When the variable is not set, the bridge uses the release
//! digest.
//!
//! The pin is parsed at compile time. A value that is set but is not a valid digest (empty,
//! not hex, or not exactly 64 hex digits) stops the build, so a bridge binary with a broken pin
//! cannot exist.

use std::fmt;

/// SHA-256 digest of the suite APK key certificate (alias `nightjar`, `CN=NightJar`).
pub const RELEASE_CERT_SHA256: &str = "BA:4C:89:90:1C:27:D3:FB:D6:B1:24:84:2E:B8:0C:BA:A3:E8:D3:AB:E5:F2:A3:B0:69:25:AC:47:8F:1B:13:8A";

/// The `NJ_CERT_SHA256` value seen at build time, if one was set.
pub const BUILD_CERT_SHA256: Option<&str> = option_env!("NJ_CERT_SHA256");

/// The pin text this build uses: `NJ_CERT_SHA256` if it was set, else the release digest.
pub const BUILD_PIN_TEXT: &str = match BUILD_CERT_SHA256 {
    Some(text) => text,
    None => RELEASE_CERT_SHA256,
};

/// The pin of this build, parsed at compile time.
pub const BUILD_PIN: Result<CertPin, PinError> = CertPin::parse(BUILD_PIN_TEXT);

// Fail closed at build time: a malformed NJ_CERT_SHA256 is a compile error.
const _: () = assert!(
    BUILD_PIN.is_ok(),
    "NJ_CERT_SHA256 must be a SHA-256 digest: 64 hex digits, colons allowed"
);

/// Number of hex digits in a SHA-256 digest.
const DIGEST_HEX_DIGITS: usize = 64;
/// Hex digits held in each 128-bit half of the digest.
const HALF_HEX_DIGITS: usize = 32;

/// Why a pin text did not parse.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum PinError {
    /// The text holds a character that is not a hex digit, a colon or white space.
    #[error("the certificate pin holds a character that is not a hex digit")]
    NotHex,
    /// The text does not hold exactly 64 hex digits.
    #[error("the certificate pin does not hold exactly 64 hex digits")]
    WrongLength,
}

/// A SHA-256 certificate digest that a peer APK must match.
#[derive(Clone, Copy, PartialEq, Eq)]
pub struct CertPin([u8; 32]);

const fn hex_value(c: u8) -> Option<u128> {
    match c {
        b'0'..=b'9' => Some(c.wrapping_sub(b'0') as u128),
        b'a'..=b'f' => Some(c.wrapping_sub(b'a').wrapping_add(10) as u128),
        b'A'..=b'F' => Some(c.wrapping_sub(b'A').wrapping_add(10) as u128),
        _ => None,
    }
}

const fn join_halves(high: [u8; 16], low: [u8; 16]) -> [u8; 32] {
    let [
        a0,
        a1,
        a2,
        a3,
        a4,
        a5,
        a6,
        a7,
        a8,
        a9,
        a10,
        a11,
        a12,
        a13,
        a14,
        a15,
    ] = high;
    let [
        b0,
        b1,
        b2,
        b3,
        b4,
        b5,
        b6,
        b7,
        b8,
        b9,
        b10,
        b11,
        b12,
        b13,
        b14,
        b15,
    ] = low;
    [
        a0, a1, a2, a3, a4, a5, a6, a7, a8, a9, a10, a11, a12, a13, a14, a15, b0, b1, b2, b3, b4,
        b5, b6, b7, b8, b9, b10, b11, b12, b13, b14, b15,
    ]
}

/// Appends one hex digit to a 128-bit half. Never loses bits: each half takes 32 digits.
const fn push_digit(half: u128, nibble: u128) -> Option<u128> {
    match half.checked_shl(4) {
        Some(shifted) => Some(shifted | nibble),
        None => None,
    }
}

impl CertPin {
    /// Makes a pin from raw digest bytes.
    pub const fn from_bytes(bytes: [u8; 32]) -> Self {
        Self(bytes)
    }

    /// Parses a digest written as hex (`BA:4C:...` or `ba4c...`). Colons and white space are
    /// skipped. Upper and lower case are both accepted. The text must hold exactly 64 hex
    /// digits. This is a `const fn` so the build pin is checked at compile time.
    pub const fn parse(text: &str) -> Result<Self, PinError> {
        let mut rest = text.as_bytes();
        let mut high: u128 = 0;
        let mut low: u128 = 0;
        let mut digits: usize = 0;
        while let [c, tail @ ..] = rest {
            rest = tail;
            let c = *c;
            if c == b':' || c.is_ascii_whitespace() {
                continue;
            }
            let Some(nibble) = hex_value(c) else {
                return Err(PinError::NotHex);
            };
            if digits >= DIGEST_HEX_DIGITS {
                return Err(PinError::WrongLength);
            }
            let next = if digits < HALF_HEX_DIGITS {
                push_digit(high, nibble)
            } else {
                push_digit(low, nibble)
            };
            let Some(next) = next else {
                return Err(PinError::WrongLength);
            };
            if digits < HALF_HEX_DIGITS {
                high = next;
            } else {
                low = next;
            }
            digits = match digits.checked_add(1) {
                Some(d) => d,
                None => return Err(PinError::WrongLength),
            };
        }
        if digits != DIGEST_HEX_DIGITS {
            return Err(PinError::WrongLength);
        }
        Ok(Self(join_halves(high.to_be_bytes(), low.to_be_bytes())))
    }

    /// The release pin: the suite APK key certificate digest.
    pub const fn release() -> Result<Self, PinError> {
        Self::parse(RELEASE_CERT_SHA256)
    }

    /// The pin compiled into this build. The compile-time check above makes this `Ok` in every
    /// binary that builds. It stays a `Result` so no code path can panic on it.
    pub const fn compiled() -> Result<Self, PinError> {
        BUILD_PIN
    }

    /// The raw digest bytes.
    pub const fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }

    /// True when `digest` equals the pin.
    pub fn matches(&self, digest: &[u8; 32]) -> bool {
        self.0 == *digest
    }
}

impl fmt::Display for CertPin {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let mut first = true;
        for byte in self.0 {
            if !first {
                f.write_str(":")?;
            }
            write!(f, "{byte:02X}")?;
            first = false;
        }
        Ok(())
    }
}

impl fmt::Debug for CertPin {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "CertPin({self})")
    }
}

#[cfg(test)]
mod tests {
    use super::{CertPin, PinError, RELEASE_CERT_SHA256};

    #[test]
    fn display_round_trips_the_release_pin() {
        let pin = CertPin::parse(RELEASE_CERT_SHA256).unwrap();
        assert_eq!(pin.to_string(), RELEASE_CERT_SHA256);
    }

    #[test]
    fn a_trailing_extra_digit_is_rejected() {
        let text = format!("{RELEASE_CERT_SHA256}0");
        assert_eq!(CertPin::parse(&text), Err(PinError::WrongLength));
    }
}
