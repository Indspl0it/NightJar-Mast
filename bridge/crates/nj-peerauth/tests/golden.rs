//! The APK signing block reader against the files in `tests/golden/`.
//!
//! The APK in `synthetic_apks.hex` is synthetic. A Python script built it from the ZIP and APK
//! Signing Block layouts with `struct` and `zlib`, apart from the Rust code. The certificate is a
//! made-up byte string and the signatures are not real. `synthetic_certs.txt` holds the SHA-256
//! of the certificate from Python `hashlib`. The reader must report exactly this digest for the
//! v2 and the v3 block.
#![cfg(test)]

use std::io::Cursor;

use nj_peerauth::{SignatureScheme, SignerCertificate, apk_signer_certificates};

const APKS: &str = include_str!("golden/synthetic_apks.hex");
const CERTS: &str = include_str!("golden/synthetic_certs.txt");

fn hex_of(text: &str, name: &str) -> Vec<u8> {
    let hex = text
        .lines()
        .filter_map(|line| line.split_once(' '))
        .find_map(|(key, value)| (key == name).then_some(value.trim()))
        .unwrap();
    hex.as_bytes()
        .chunks(2)
        .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
        .collect()
}

#[test]
fn golden_apk_gives_the_golden_certificate_digest_for_v2_and_v3() {
    let digest: [u8; 32] = hex_of(CERTS, "key_a").try_into().unwrap();
    let apk = hex_of(APKS, "v2_v3_same_key");

    let certs = apk_signer_certificates(&mut Cursor::new(apk)).unwrap();

    assert_eq!(
        certs,
        vec![
            SignerCertificate {
                scheme: SignatureScheme::V2,
                sha256: digest
            },
            SignerCertificate {
                scheme: SignatureScheme::V3,
                sha256: digest
            },
        ]
    );
}
