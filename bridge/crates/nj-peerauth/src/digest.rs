//! SHA-256 of a signing certificate.

use sha2::{Digest, Sha256};

/// Returns the SHA-256 digest of the DER bytes of one X.509 certificate.
///
/// This is the value that `apksigner verify --print-certs` shows as the certificate SHA-256
/// digest, and the value that the bridge pin holds.
pub fn certificate_sha256(der: &[u8]) -> [u8; 32] {
    let digest = Sha256::digest(der);
    let mut out = [0u8; 32];
    for (slot, byte) in out.iter_mut().zip(digest.iter()) {
        *slot = *byte;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::certificate_sha256;

    #[test]
    fn digest_of_empty_input_is_the_sha256_test_vector() {
        let expected = [
            0xe3, 0xb0, 0xc4, 0x42, 0x98, 0xfc, 0x1c, 0x14, 0x9a, 0xfb, 0xf4, 0xc8, 0x99, 0x6f,
            0xb9, 0x24, 0x27, 0xae, 0x41, 0xe4, 0x64, 0x9b, 0x93, 0x4c, 0xa4, 0x95, 0x99, 0x1b,
            0x78, 0x52, 0xb8, 0x55,
        ];
        assert_eq!(certificate_sha256(b""), expected);
    }
}
