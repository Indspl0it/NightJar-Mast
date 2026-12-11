//! Ed25519 signature check of the signed profile.
//!
//! The bridge checks the signature before it parses one byte of the profile. Only the data
//! signing key that is compiled into the bridge is accepted in production. Tests make a verifier
//! from their own key with [`ProfileVerifier::from_public_key`].
//!
//! The compiled-in key comes from the `NJ_DATA_SPKI` variable at build time, the same way as the
//! app certificate pin: the build passes the public key of the data signing key of the same
//! variant, so a debug bridge accepts the profiles that the debug build signs. When the variable
//! is not set, the bridge uses the release key. A value that is set but does not parse stops the
//! build.

use ed25519_dalek::{Signature, VerifyingKey};

use crate::error::ProfileError;

/// The release data signing public key, as base64 of the Ed25519 SubjectPublicKeyInfo. The app
/// pins the same text in a release build.
pub const RELEASE_DATA_SIGNING_SPKI: &str =
    "MCowBQYDK2VwAyEArqnJQnHXo+DNjKVYJblAhtyu5Cw5FZ1OBMopLP55D6g=";

/// The `NJ_DATA_SPKI` value seen at build time, if one was set. The build sets it to the public
/// key of the data signing key that signs the profiles of the same build: the debug key of the
/// checkout for a debug build, `NJ_DATA_SIGNING_KEY` for a release build.
pub const BUILD_DATA_SPKI: Option<&str> = option_env!("NJ_DATA_SPKI");

/// The data signing public key of this build, as base64 of the Ed25519 SubjectPublicKeyInfo:
/// `NJ_DATA_SPKI` if it was set, else the release key. [`DATA_SIGNING_PUBLIC_KEY`] is the raw key
/// inside it.
pub const DATA_SIGNING_PUBLIC_KEY_SPKI: &str = match BUILD_DATA_SPKI {
    Some(text) => text,
    None => RELEASE_DATA_SIGNING_SPKI,
};

/// The raw 32-byte Ed25519 data signing public key of this build, parsed at compile time from
/// [`DATA_SIGNING_PUBLIC_KEY_SPKI`]. A value that does not parse gives all zero bytes, and the
/// assertion below stops the build first.
pub const DATA_SIGNING_PUBLIC_KEY: [u8; 32] = match parse_spki(DATA_SIGNING_PUBLIC_KEY_SPKI) {
    Ok(key) => key,
    Err(_) => [0; 32],
};

// Fail closed at build time: a malformed NJ_DATA_SPKI is a compile error.
const _: () = assert!(
    parse_spki(DATA_SIGNING_PUBLIC_KEY_SPKI).is_ok(),
    "NJ_DATA_SPKI must be the base64 SubjectPublicKeyInfo of an Ed25519 key (44 bytes)"
);

/// Why a SubjectPublicKeyInfo text did not parse.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SpkiError {
    /// The text holds a character that is not standard base64, or padding in the middle.
    NotBase64,
    /// The text does not decode to exactly 44 bytes.
    WrongLength,
    /// The 12-byte header is not the Ed25519 SubjectPublicKeyInfo header.
    NotEd25519,
}

/// The DER header of an Ed25519 SubjectPublicKeyInfo: SEQUENCE, AlgorithmIdentifier 1.3.101.112,
/// BIT STRING of 33 bytes with no unused bits.
const ED25519_SPKI_HEADER: u128 = 0x30_2a_30_05_06_03_2b_65_70_03_21_00;
const SPKI_HEADER_BYTES: usize = 12;
const SPKI_HALF_END: usize = 28;
const SPKI_BYTES: usize = 44;

const fn base64_value(c: u8) -> Option<u32> {
    match c {
        b'A'..=b'Z' => Some(c.wrapping_sub(b'A') as u32),
        b'a'..=b'z' => Some(c.wrapping_sub(b'a').wrapping_add(26) as u32),
        b'0'..=b'9' => Some(c.wrapping_sub(b'0').wrapping_add(52) as u32),
        b'+' => Some(62),
        b'/' => Some(63),
        _ => None,
    }
}

const fn push_byte(acc: u128, byte: u8) -> u128 {
    acc.wrapping_shl(8) | byte as u128
}

const fn join_halves(high: [u8; 16], low: [u8; 16]) -> [u8; 32] {
    let [
        h0,
        h1,
        h2,
        h3,
        h4,
        h5,
        h6,
        h7,
        h8,
        h9,
        h10,
        h11,
        h12,
        h13,
        h14,
        h15,
    ] = high;
    let [
        l0,
        l1,
        l2,
        l3,
        l4,
        l5,
        l6,
        l7,
        l8,
        l9,
        l10,
        l11,
        l12,
        l13,
        l14,
        l15,
    ] = low;
    [
        h0, h1, h2, h3, h4, h5, h6, h7, h8, h9, h10, h11, h12, h13, h14, h15, l0, l1, l2, l3, l4,
        l5, l6, l7, l8, l9, l10, l11, l12, l13, l14, l15,
    ]
}

/// Parses the base64 (standard alphabet, padding optional) of an Ed25519 SubjectPublicKeyInfo and
/// gives the raw 32-byte key. This is a `const fn` so the build key is checked at compile time.
pub const fn parse_spki(text: &str) -> Result<[u8; 32], SpkiError> {
    let mut rest = text.as_bytes();
    let mut acc: u32 = 0;
    let mut bits: u32 = 0;
    let mut count: usize = 0;
    let mut header: u128 = 0;
    let mut high: u128 = 0;
    let mut low: u128 = 0;
    let mut padding = false;
    while let [c, tail @ ..] = rest {
        rest = tail;
        let c = *c;
        if c == b'=' {
            padding = true;
            continue;
        }
        if padding {
            return Err(SpkiError::NotBase64);
        }
        let Some(value) = base64_value(c) else {
            return Err(SpkiError::NotBase64);
        };
        // Only the low 14 bits of the accumulator matter, so wrapping is harmless.
        acc = acc.wrapping_shl(6) | value;
        bits = bits.wrapping_add(6);
        if bits >= 8 {
            bits = bits.wrapping_sub(8);
            let byte = (acc.wrapping_shr(bits) & 0xff) as u8;
            if count < SPKI_HEADER_BYTES {
                header = push_byte(header, byte);
            } else if count < SPKI_HALF_END {
                high = push_byte(high, byte);
            } else if count < SPKI_BYTES {
                low = push_byte(low, byte);
            } else {
                return Err(SpkiError::WrongLength);
            }
            count = match count.checked_add(1) {
                Some(next) => next,
                None => return Err(SpkiError::WrongLength),
            };
        }
    }
    if count != SPKI_BYTES {
        return Err(SpkiError::WrongLength);
    }
    if header != ED25519_SPKI_HEADER {
        return Err(SpkiError::NotEd25519);
    }
    Ok(join_halves(high.to_be_bytes(), low.to_be_bytes()))
}

/// The size of an Ed25519 signature.
pub const SIGNATURE_LEN: usize = 64;

/// The largest profile the bridge accepts, in bytes. A device profile with its F3 map fits with
/// a wide margin. The check runs before the signature check, so a huge message costs nothing.
pub const MAX_PROFILE_BYTES: usize = 1024 * 1024;

/// Checks profile signatures with one Ed25519 public key.
#[derive(Clone, Debug)]
pub struct ProfileVerifier {
    key: VerifyingKey,
}

impl ProfileVerifier {
    /// The verifier with the compiled-in data signing key. The only verifier production code
    /// uses.
    pub fn data_key() -> Result<Self, ProfileError> {
        Self::from_public_key(&DATA_SIGNING_PUBLIC_KEY)
    }

    /// A verifier with another public key, for tests. Fails when the bytes are not a valid
    /// Ed25519 point.
    pub fn from_public_key(key: &[u8; 32]) -> Result<Self, ProfileError> {
        VerifyingKey::from_bytes(key)
            .map(|key| Self { key })
            .map_err(|_| ProfileError::BadPublicKey)
    }

    /// The raw public key.
    pub fn public_key(&self) -> [u8; 32] {
        self.key.to_bytes()
    }

    /// Checks that `signature` is a valid signature of `profile`.
    ///
    /// The checks run in this order, and the first failure is the result: profile not empty,
    /// profile not larger than [`MAX_PROFILE_BYTES`], signature present, signature exactly
    /// [`SIGNATURE_LEN`] bytes, signature valid. The strict Ed25519 check is used: it refuses
    /// small-order keys and non-canonical signatures, so one profile has one valid signature
    /// form.
    pub fn verify(&self, profile: &[u8], signature: &[u8]) -> Result<(), ProfileError> {
        if profile.is_empty() {
            return Err(ProfileError::EmptyProfile);
        }
        if profile.len() > MAX_PROFILE_BYTES {
            return Err(ProfileError::ProfileTooLarge {
                len: profile.len(),
                limit: MAX_PROFILE_BYTES,
            });
        }
        if signature.is_empty() {
            return Err(ProfileError::Unsigned);
        }
        let signature =
            Signature::from_slice(signature).map_err(|_| ProfileError::SignatureLength {
                len: signature.len(),
            })?;
        self.key
            .verify_strict(profile, &signature)
            .map_err(|_| ProfileError::BadSignature)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Decodes standard base64 with padding. Test helper only.
    fn base64(text: &str) -> Option<Vec<u8>> {
        const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut out = Vec::new();
        let mut acc: u32 = 0;
        let mut bits: u32 = 0;
        for byte in text.bytes().filter(|b| *b != b'=') {
            let value = u32::try_from(ALPHABET.iter().position(|c| *c == byte)?).ok()?;
            // Only the low 14 bits of the accumulator matter, so wrapping is harmless.
            acc = acc.wrapping_shl(6) | value;
            bits = bits.wrapping_add(6);
            if bits >= 8 {
                bits = bits.wrapping_sub(8);
                out.push(u8::try_from(acc.wrapping_shr(bits) & 0xff).ok()?);
            }
        }
        Some(out)
    }

    #[test]
    fn raw_key_is_the_end_of_the_pinned_spki() -> Result<(), String> {
        let der = base64(DATA_SIGNING_PUBLIC_KEY_SPKI).ok_or("bad base64")?;
        assert_eq!(der.len(), 44);
        let (prefix, key) = der.split_at(12);
        assert_eq!(
            prefix,
            [
                0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
            ]
        );
        assert_eq!(key, DATA_SIGNING_PUBLIC_KEY);
        Ok(())
    }

    #[test]
    fn the_release_key_parses_to_its_raw_bytes() {
        assert_eq!(
            parse_spki(RELEASE_DATA_SIGNING_SPKI),
            Ok([
                0xae, 0xa9, 0xc9, 0x42, 0x71, 0xd7, 0xa3, 0xe0, 0xcd, 0x8c, 0xa5, 0x58, 0x25, 0xb9,
                0x40, 0x86, 0xdc, 0xae, 0xe4, 0x2c, 0x39, 0x15, 0x9d, 0x4e, 0x04, 0xca, 0x29, 0x2c,
                0xfe, 0x79, 0x0f, 0xa8,
            ])
        );
        // Padding is optional.
        assert_eq!(
            parse_spki(RELEASE_DATA_SIGNING_SPKI.trim_end_matches('=')),
            parse_spki(RELEASE_DATA_SIGNING_SPKI)
        );
    }

    #[test]
    fn a_bad_key_text_is_refused() {
        assert_eq!(parse_spki(""), Err(SpkiError::WrongLength));
        assert_eq!(parse_spki("MCowBQYDK2VwAyEA"), Err(SpkiError::WrongLength));
        assert_eq!(
            parse_spki("MCowBQYDK2VwAyEArqnJQnHXo+DNjKVYJblAhtyu5Cw5FZ1OBMopLP55D6g=AAAA"),
            Err(SpkiError::NotBase64)
        );
        assert_eq!(
            parse_spki("MCowBQYDK2VwAyEArqnJQnHXo+DNjKVYJblAhtyu5Cw5FZ1OBMopLP55D6gAAAA"),
            Err(SpkiError::WrongLength)
        );
        assert_eq!(
            parse_spki("MCowBQYDK2VwAyEAaV/VYXvDgqUC32Z/wcwUTWpgBzuenQCKdMXr8a0g!O0="),
            Err(SpkiError::NotBase64)
        );
        // An X25519 header (OID 1.3.101.110) is not an Ed25519 key.
        assert_eq!(
            parse_spki("MCowBQYDK2VuAyEArqnJQnHXo+DNjKVYJblAhtyu5Cw5FZ1OBMopLP55D6g="),
            Err(SpkiError::NotEd25519)
        );
    }

    #[test]
    fn compiled_in_key_is_a_valid_point() -> Result<(), ProfileError> {
        let verifier = ProfileVerifier::data_key()?;
        assert_eq!(verifier.public_key(), DATA_SIGNING_PUBLIC_KEY);
        Ok(())
    }
}
