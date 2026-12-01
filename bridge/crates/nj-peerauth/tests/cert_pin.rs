//! The signing certificate pin compiled into the bridge.

use nj_peerauth::pin::{BUILD_CERT_SHA256, RELEASE_CERT_SHA256};
use nj_peerauth::{CertPin, PinError};

const RELEASE_BYTES: [u8; 32] = [
    0xBA, 0x4C, 0x89, 0x90, 0x1C, 0x27, 0xD3, 0xFB, 0xD6, 0xB1, 0x24, 0x84, 0x2E, 0xB8, 0x0C, 0xBA,
    0xA3, 0xE8, 0xD3, 0xAB, 0xE5, 0xF2, 0xA3, 0xB0, 0x69, 0x25, 0xAC, 0x47, 0x8F, 0x1B, 0x13, 0x8A,
];

#[test]
fn the_release_pin_is_the_suite_apk_key_digest() {
    assert_eq!(CertPin::release().unwrap().as_bytes(), &RELEASE_BYTES);
    assert_eq!(
        RELEASE_CERT_SHA256,
        "BA:4C:89:90:1C:27:D3:FB:D6:B1:24:84:2E:B8:0C:BA:A3:E8:D3:AB:E5:F2:A3:B0:69:25:AC:47:8F:1B:13:8A"
    );
}

#[test]
fn the_compiled_pin_is_the_build_value_or_the_release_pin() {
    let compiled = CertPin::compiled().unwrap();
    match BUILD_CERT_SHA256 {
        Some(text) => assert_eq!(compiled, CertPin::parse(text).unwrap()),
        None => assert_eq!(compiled, CertPin::release().unwrap()),
    }
}

#[test]
fn hex_without_colons_and_in_lower_case_is_accepted() {
    let text = "ba4c89901c27d3fbd6b124842eb80cbaa3e8d3abe5f2a3b06925ac478f1b138a";
    assert_eq!(CertPin::parse(text).unwrap().as_bytes(), &RELEASE_BYTES);
}

#[test]
fn surrounding_whitespace_is_ignored() {
    let text = format!("  {RELEASE_CERT_SHA256}\n");
    assert_eq!(CertPin::parse(&text).unwrap().as_bytes(), &RELEASE_BYTES);
}

#[test]
fn a_short_pin_is_rejected() {
    assert_eq!(CertPin::parse("BA:4C:89"), Err(PinError::WrongLength));
    assert_eq!(CertPin::parse(""), Err(PinError::WrongLength));
}

#[test]
fn a_non_hex_character_is_rejected() {
    let text = RELEASE_CERT_SHA256.replacen('B', "G", 1);
    assert_eq!(CertPin::parse(&text), Err(PinError::NotHex));
}

#[test]
fn matches_compares_the_full_digest() {
    let pin = CertPin::from_bytes(RELEASE_BYTES);
    assert!(pin.matches(&RELEASE_BYTES));
    let mut other = RELEASE_BYTES;
    other[31] ^= 0x01;
    assert!(!pin.matches(&other));
}

// Edge cases of the pin text. A build pin with any of these faults stops the build through the
// compile-time check; these tests prove the parser rejects each one.

#[test]
fn the_build_pin_is_valid_in_every_binary_that_builds() {
    const { assert!(nj_peerauth::pin::BUILD_PIN.is_ok()) };
    assert_eq!(
        CertPin::compiled(),
        CertPin::parse(nj_peerauth::pin::BUILD_PIN_TEXT)
    );
}

#[test]
fn an_empty_pin_is_rejected() {
    assert_eq!(CertPin::parse(""), Err(PinError::WrongLength));
    assert_eq!(CertPin::parse("   "), Err(PinError::WrongLength));
    assert_eq!(CertPin::parse(":::::"), Err(PinError::WrongLength));
}

#[test]
fn sixty_three_digits_are_rejected() {
    let text = "a".repeat(63);
    assert_eq!(CertPin::parse(&text), Err(PinError::WrongLength));
}

#[test]
fn sixty_four_digits_are_accepted() {
    let text = "a".repeat(64);
    assert_eq!(CertPin::parse(&text).unwrap().as_bytes(), &[0xaa; 32]);
}

#[test]
fn sixty_five_and_more_digits_are_rejected() {
    for len in [65usize, 66, 128, 1000] {
        let text = "a".repeat(len);
        assert_eq!(
            CertPin::parse(&text),
            Err(PinError::WrongLength),
            "{len} digits"
        );
    }
}

#[test]
fn a_non_ascii_character_is_rejected() {
    let text = format!("{}\u{e9}", "a".repeat(63));
    assert_eq!(CertPin::parse(&text), Err(PinError::NotHex));
}

#[test]
fn the_digit_order_is_kept_across_both_halves() {
    let text = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";
    let expected: Vec<u8> = (0u8..32).collect();
    assert_eq!(CertPin::parse(text).unwrap().as_bytes().to_vec(), expected);
}
