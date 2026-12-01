//! SHA-256, HMAC-SHA256 and lower case hexadecimal, and the SIM key built from them.
//!
//! The SIM key is the first 16 bytes of HMAC-SHA256(salt, SIM serial digits), as 32 hexadecimal
//! digits. The plain SHA-256 of a SIM serial number can be found by brute force, so the salt is
//! required. The key never holds the serial number, and the serial number is never kept.

use sha2::{Digest, Sha256};

const BLOCK_BYTES: usize = 64;
const INNER_PAD: u8 = 0x36;
const OUTER_PAD: u8 = 0x5c;

/// The shortest SIM serial number that the key accepts, in digits.
pub const MIN_SERIAL_DIGITS: usize = 15;
/// The longest SIM serial number that the key accepts, in digits.
pub const MAX_SERIAL_DIGITS: usize = 22;
/// The length of a SIM key in hexadecimal digits.
pub const SIM_KEY_HEX_LEN: usize = 32;
/// The number of hexadecimal digits of a SIM key that logs and screens may show.
pub const SIM_KEY_PREFIX_LEN: usize = 4;

/// SHA-256 of `data`.
pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(data);
    hasher.finalize().into()
}

/// HMAC-SHA256 of `message` under `key`.
pub fn hmac_sha256(key: &[u8], message: &[u8]) -> [u8; 32] {
    let mut block = [0u8; BLOCK_BYTES];
    if key.len() > BLOCK_BYTES {
        let digest = sha256(key);
        for (slot, byte) in block.iter_mut().zip(digest.iter()) {
            *slot = *byte;
        }
    } else {
        for (slot, byte) in block.iter_mut().zip(key.iter()) {
            *slot = *byte;
        }
    }
    let inner_key = block.map(|byte| byte ^ INNER_PAD);
    let outer_key = block.map(|byte| byte ^ OUTER_PAD);
    let mut inner = Sha256::new();
    inner.update(inner_key);
    inner.update(message);
    let inner_digest: [u8; 32] = inner.finalize().into();
    let mut outer = Sha256::new();
    outer.update(outer_key);
    outer.update(inner_digest);
    outer.finalize().into()
}

/// Lower case hexadecimal of `bytes`.
pub fn to_hex(bytes: &[u8]) -> String {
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

/// The SIM key of `serial_digits` under `salt`. `None` when the serial number is not
/// [`MIN_SERIAL_DIGITS`] to [`MAX_SERIAL_DIGITS`] ASCII digits, or the salt is empty.
pub fn sim_key(salt: &[u8], serial_digits: &[u8]) -> Option<String> {
    if salt.is_empty()
        || !(MIN_SERIAL_DIGITS..=MAX_SERIAL_DIGITS).contains(&serial_digits.len())
        || !serial_digits.iter().all(u8::is_ascii_digit)
    {
        return None;
    }
    let mac = hmac_sha256(salt, serial_digits);
    let head = mac.get(..SIM_KEY_HEX_LEN / 2)?;
    Some(to_hex(head))
}

/// True when `text` is a SIM key: [`SIM_KEY_HEX_LEN`] lower case hexadecimal digits.
pub fn is_sim_key(text: &str) -> bool {
    text.len() == SIM_KEY_HEX_LEN && text.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// The part of a SIM key that logs and screens may show.
pub fn key_prefix(key: &str) -> &str {
    key.get(..SIM_KEY_PREFIX_LEN).unwrap_or("")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hmac_matches_the_rfc_4231_vectors() {
        let mac = hmac_sha256(b"Jefe", b"what do ya want for nothing?");
        assert_eq!(
            to_hex(&mac),
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"
        );
        // A key longer than the block is hashed first (RFC 4231 test case 6).
        let long_key = [0xaa_u8; 131];
        let mac = hmac_sha256(
            &long_key,
            b"Test Using Larger Than Block-Size Key - Hash Key First",
        );
        assert_eq!(
            to_hex(&mac),
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"
        );
    }

    #[test]
    fn the_same_serial_and_salt_give_the_same_key() {
        let salt = [7u8; 32];
        let serial = b"8900101000000000001";
        let first = sim_key(&salt, serial);
        assert_eq!(first, sim_key(&salt, serial));
        let first = first.unwrap_or_default();
        assert!(is_sim_key(&first));
        assert!(!first.contains("8900101000000000001"));
    }

    #[test]
    fn another_salt_or_serial_gives_another_key() {
        let serial = b"8900101000000000001";
        let a = sim_key(&[1u8; 32], serial);
        let b = sim_key(&[2u8; 32], serial);
        let c = sim_key(&[1u8; 32], b"8900101000000000002");
        assert!(a.is_some() && b.is_some() && c.is_some());
        assert_ne!(a, b);
        assert_ne!(a, c);
    }

    #[test]
    fn a_bad_serial_or_salt_gives_no_key() {
        let salt = [1u8; 32];
        assert_eq!(sim_key(&salt, b""), None);
        assert_eq!(sim_key(&salt, b"12345678901234"), None);
        assert_eq!(sim_key(&salt, b"1234567890123456789012345"), None);
        assert_eq!(sim_key(&salt, b"89001010000000000x1"), None);
        assert_eq!(sim_key(&[], b"8900101000000000001"), None);
    }

    #[test]
    fn the_prefix_is_four_digits() {
        let key = sim_key(&[1u8; 32], b"8900101000000000001").unwrap_or_default();
        assert_eq!(key_prefix(&key).len(), SIM_KEY_PREFIX_LEN);
        assert_eq!(key_prefix("ab"), "");
    }
}
