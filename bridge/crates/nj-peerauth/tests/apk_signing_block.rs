//! APK Signing Block reader: certificate digests for v2, v3 and v3.1, and rejection of
//! malformed input without a panic.

mod common;

use std::io::Cursor;

use common::{
    KEY_A_CERT, KEY_B_CERT, apk_signed_by, apk_with_blocks, pair_area, scheme_value,
    signing_block_from_area, v2_block, v2_signer, v3_block, v31_block, zip_with_block,
};
use nj_peerauth::apk::{
    MAX_SIGNING_BLOCK_LEN, SIGNING_BLOCK_MAGIC, V2_BLOCK_ID, read_signing_block,
    scheme_signer_certificates, signing_block_pairs,
};
use nj_peerauth::{ApkError, SignatureScheme, apk_signer_certificates, certificate_sha256};

fn certs_of(apk: Vec<u8>) -> Result<Vec<nj_peerauth::SignerCertificate>, ApkError> {
    apk_signer_certificates(&mut Cursor::new(apk))
}

/// Offset of the End of Central Directory record in an APK without a ZIP comment.
fn eocd_offset(apk: &[u8]) -> usize {
    apk.len().saturating_sub(22)
}

/// Offset of the trailing size field of a signing block.
fn footer_offset(block: &[u8]) -> usize {
    block.len().saturating_sub(24)
}

/// Writes `bytes` into `buf` at `at`. Returns false when the range is outside `buf`.
#[must_use]
fn put(buf: &mut [u8], at: usize, bytes: &[u8]) -> bool {
    let end = at.saturating_add(bytes.len());
    match buf.get_mut(at..end) {
        Some(slot) => {
            slot.copy_from_slice(bytes);
            true
        }
        None => false,
    }
}

#[test]
fn v2_signer_certificate_digest_is_extracted() {
    let certs = certs_of(apk_with_blocks(&[v2_block(KEY_A_CERT)])).unwrap();
    assert_eq!(certs.len(), 1);
    assert_eq!(certs[0].scheme, SignatureScheme::V2);
    assert_eq!(certs[0].sha256, certificate_sha256(KEY_A_CERT));
}

#[test]
fn v3_signer_certificate_digest_is_extracted() {
    let certs = certs_of(apk_with_blocks(&[v3_block(KEY_B_CERT)])).unwrap();
    assert_eq!(certs.len(), 1);
    assert_eq!(certs[0].scheme, SignatureScheme::V3);
    assert_eq!(certs[0].sha256, certificate_sha256(KEY_B_CERT));
}

#[test]
fn v31_signer_certificate_digest_is_extracted() {
    let certs = certs_of(apk_with_blocks(&[v31_block(KEY_A_CERT)])).unwrap();
    assert_eq!(certs[0].scheme, SignatureScheme::V31);
    assert_eq!(certs[0].sha256, certificate_sha256(KEY_A_CERT));
}

#[test]
fn v2_and_v3_blocks_are_both_reported() {
    let certs = certs_of(apk_signed_by(KEY_A_CERT)).unwrap();
    let schemes: Vec<_> = certs.iter().map(|c| c.scheme).collect();
    assert_eq!(schemes, vec![SignatureScheme::V2, SignatureScheme::V3]);
    assert!(
        certs
            .iter()
            .all(|c| c.sha256 == certificate_sha256(KEY_A_CERT))
    );
}

#[test]
fn two_keys_give_two_different_digests() {
    let a = certs_of(apk_signed_by(KEY_A_CERT)).unwrap();
    let b = certs_of(apk_signed_by(KEY_B_CERT)).unwrap();
    assert_ne!(a[0].sha256, b[0].sha256);
}

#[test]
fn only_the_first_certificate_of_a_chain_is_used() {
    let value = scheme_value(&[v2_signer(&[KEY_A_CERT, KEY_B_CERT])]);
    let certs = certs_of(apk_with_blocks(&[(V2_BLOCK_ID, value)])).unwrap();
    assert_eq!(certs.len(), 1);
    assert_eq!(certs[0].sha256, certificate_sha256(KEY_A_CERT));
}

#[test]
fn every_signer_is_reported() {
    let value = scheme_value(&[v2_signer(&[KEY_A_CERT]), v2_signer(&[KEY_B_CERT])]);
    let certs = certs_of(apk_with_blocks(&[(V2_BLOCK_ID, value)])).unwrap();
    assert_eq!(certs.len(), 2);
    assert_eq!(certs[1].sha256, certificate_sha256(KEY_B_CERT));
}

#[test]
fn unknown_pairs_such_as_padding_are_skipped() {
    let padding = (0x4272_6577u32, vec![0u8; 100]);
    let certs = certs_of(apk_with_blocks(&[padding, v2_block(KEY_A_CERT)])).unwrap();
    assert_eq!(certs.len(), 1);
}

#[test]
fn eocd_is_found_behind_a_zip_comment() {
    let block = signing_block_from_area(&pair_area(&[v2_block(KEY_A_CERT)]));
    let apk = zip_with_block(&block, b"a ZIP comment with PK\x05\x06 inside it");
    let certs = certs_of(apk).unwrap();
    assert_eq!(certs[0].sha256, certificate_sha256(KEY_A_CERT));
}

#[test]
fn a_zip_without_signing_block_is_rejected() {
    assert_eq!(
        certs_of(zip_with_block(&[], b"")),
        Err(ApkError::NoSigningBlock)
    );
}

#[test]
fn a_v1_only_apk_is_rejected() {
    let other = (0x4272_6577u32, vec![1, 2, 3, 4]);
    assert_eq!(
        certs_of(apk_with_blocks(&[other])),
        Err(ApkError::NoV2OrV3Signature)
    );
}

#[test]
fn a_file_that_is_not_a_zip_is_rejected() {
    assert_eq!(
        certs_of(b"not a zip file at all, only some text".to_vec()),
        Err(ApkError::NoEndOfCentralDirectory)
    );
    assert_eq!(certs_of(Vec::new()), Err(ApkError::NoEndOfCentralDirectory));
}

#[test]
fn a_zip64_locator_is_rejected() {
    let mut apk = apk_signed_by(KEY_A_CERT);
    let locator = eocd_offset(&apk).checked_sub(20).unwrap();
    assert!(put(&mut apk, locator, &[0x50, 0x4b, 0x06, 0x07]));
    assert_eq!(certs_of(apk), Err(ApkError::Zip64));
}

#[test]
fn a_central_directory_offset_past_the_eocd_is_rejected() {
    let mut apk = apk_signed_by(KEY_A_CERT);
    let cd_offset_field = eocd_offset(&apk).checked_add(16).unwrap();
    assert!(put(&mut apk, cd_offset_field, &u32::MAX.to_le_bytes()));
    assert_eq!(certs_of(apk), Err(ApkError::BadCentralDirectory));
}

#[test]
fn a_signing_block_size_above_the_cap_is_rejected_before_allocation() {
    let area = pair_area(&[v2_block(KEY_A_CERT)]);
    let mut block = signing_block_from_area(&area);
    let huge = MAX_SIGNING_BLOCK_LEN.checked_add(1).unwrap().to_le_bytes();
    let footer = footer_offset(&block);
    assert!(put(&mut block, footer, &huge));
    assert_eq!(
        certs_of(zip_with_block(&block, b"")),
        Err(ApkError::BadSigningBlockSize)
    );
}

#[test]
fn a_signing_block_larger_than_the_file_is_rejected() {
    let area = pair_area(&[v2_block(KEY_A_CERT)]);
    let mut block = signing_block_from_area(&area);
    let footer = footer_offset(&block);
    assert!(put(&mut block, footer, &0x0010_0000u64.to_le_bytes()));
    assert_eq!(
        certs_of(zip_with_block(&block, b"")),
        Err(ApkError::BadSigningBlockSize)
    );
}

#[test]
fn leading_and_trailing_size_fields_must_agree() {
    let area = pair_area(&[v2_block(KEY_A_CERT)]);
    let mut block = signing_block_from_area(&area);
    block[0] ^= 0x01;
    assert_eq!(
        certs_of(zip_with_block(&block, b"")),
        Err(ApkError::BadSigningBlockSize)
    );
}

#[test]
fn a_wrong_magic_means_no_signing_block() {
    let area = pair_area(&[v2_block(KEY_A_CERT)]);
    let mut block = signing_block_from_area(&area);
    let last = block.len().checked_sub(1).unwrap();
    block[last] = b'3';
    assert_eq!(
        certs_of(zip_with_block(&block, b"")),
        Err(ApkError::NoSigningBlock)
    );
}

#[test]
fn read_signing_block_returns_the_pair_area() {
    let area = pair_area(&[v2_block(KEY_A_CERT)]);
    let apk = zip_with_block(&signing_block_from_area(&area), b"");
    assert_eq!(read_signing_block(&mut Cursor::new(apk)).unwrap(), area);
    assert_eq!(SIGNING_BLOCK_MAGIC.len(), 16);
}

#[test]
fn a_pair_length_past_the_area_is_truncated() {
    let mut area = pair_area(&[v2_block(KEY_A_CERT)]);
    area[..8].copy_from_slice(&u64::MAX.to_le_bytes());
    assert_eq!(signing_block_pairs(&area), Err(ApkError::Truncated));
}

#[test]
fn a_pair_length_below_the_id_size_is_truncated() {
    let mut area = pair_area(&[v2_block(KEY_A_CERT)]);
    area[..8].copy_from_slice(&3u64.to_le_bytes());
    assert_eq!(signing_block_pairs(&area), Err(ApkError::Truncated));
}

#[test]
fn a_scheme_block_without_signers_is_rejected() {
    let value = scheme_value(&[]);
    assert_eq!(
        scheme_signer_certificates(SignatureScheme::V2, &value),
        Err(ApkError::NoSigner)
    );
}

#[test]
fn a_signer_without_certificates_is_rejected() {
    let value = scheme_value(&[v2_signer(&[])]);
    assert_eq!(
        scheme_signer_certificates(SignatureScheme::V2, &value),
        Err(ApkError::NoCertificate)
    );
}

#[test]
fn an_empty_certificate_is_rejected() {
    let empty: &[u8] = &[];
    let value = scheme_value(&[v2_signer(&[empty])]);
    assert_eq!(
        scheme_signer_certificates(SignatureScheme::V2, &value),
        Err(ApkError::NoCertificate)
    );
}

#[test]
fn too_many_signers_are_rejected() {
    let signers: Vec<Vec<u8>> = (0..17).map(|_| v2_signer(&[KEY_A_CERT])).collect();
    let value = scheme_value(&signers);
    assert_eq!(
        scheme_signer_certificates(SignatureScheme::V2, &value),
        Err(ApkError::TooManyEntries)
    );
}

/// Every prefix of a valid scheme value is malformed. The reader must return an error for each
/// one and never panic.
#[test]
fn every_truncation_of_a_scheme_value_fails_without_panic() {
    let (_, value) = v3_block(KEY_A_CERT);
    for len in 0..value.len() {
        let result = scheme_signer_certificates(SignatureScheme::V3, &value[..len]);
        assert!(result.is_err(), "prefix of {len} bytes was accepted");
    }
}

/// Every truncation of a valid APK must fail without a panic.
#[test]
fn every_truncation_of_an_apk_fails_without_panic() {
    let apk = apk_signed_by(KEY_A_CERT);
    for len in 0..apk.len() {
        let result = certs_of(apk[..len].to_vec());
        assert!(result.is_err(), "prefix of {len} bytes was accepted");
    }
}

/// Flipping any single byte of a valid APK must never cause a panic. The result can be an
/// error or a set of digests.
#[test]
fn single_byte_corruption_never_panics() {
    let apk = apk_signed_by(KEY_A_CERT);
    for index in 0..apk.len() {
        let mut corrupt = apk.clone();
        corrupt[index] ^= 0xff;
        let _ = certs_of(corrupt);
    }
}

// Edge cases: boundaries, duplicates, trailing data and key rotation.

use common::{raw_eocd_file, rotation_lineage_attributes, v3_signer_with_attributes};
use nj_peerauth::apk::{MAX_PAIRS, V3_BLOCK_ID, V31_BLOCK_ID};

#[test]
fn a_signing_block_with_no_pairs_has_no_v2_or_v3_signature() {
    let apk = zip_with_block(&signing_block_from_area(&[]), b"");
    assert_eq!(
        read_signing_block(&mut Cursor::new(apk.clone())).unwrap(),
        Vec::<u8>::new()
    );
    assert_eq!(certs_of(apk), Err(ApkError::NoV2OrV3Signature));
}

#[test]
fn the_pair_limit_is_accepted_and_one_more_is_rejected() {
    let at_limit: Vec<(u32, Vec<u8>)> = (0..MAX_PAIRS).map(|_| (0x0bad_0001, Vec::new())).collect();
    assert_eq!(
        signing_block_pairs(&pair_area(&at_limit)).unwrap().len(),
        MAX_PAIRS
    );

    let over: Vec<(u32, Vec<u8>)> = (0..=MAX_PAIRS).map(|_| (0x0bad_0001, Vec::new())).collect();
    assert_eq!(
        signing_block_pairs(&pair_area(&over)),
        Err(ApkError::TooManyEntries)
    );
}

#[test]
fn the_signer_limit_is_accepted() {
    let signers: Vec<Vec<u8>> = (0..16).map(|_| v2_signer(&[KEY_A_CERT])).collect();
    let certs = scheme_signer_certificates(SignatureScheme::V2, &scheme_value(&signers)).unwrap();
    assert_eq!(certs.len(), 16);
}

#[test]
fn eocd_is_found_behind_a_comment_of_the_largest_length() {
    let block = signing_block_from_area(&pair_area(&[v2_block(KEY_A_CERT)]));
    let comment = vec![b'c'; 0xffff];
    let certs = certs_of(zip_with_block(&block, &comment)).unwrap();
    assert_eq!(certs[0].sha256, certificate_sha256(KEY_A_CERT));
}

#[test]
fn a_central_directory_at_the_start_of_the_file_has_no_signing_block() {
    // The central directory offset is 0, so no 24-byte footer can sit before it.
    let body = vec![0u8; 10];
    let file = raw_eocd_file(&body, 10, 0);
    assert_eq!(certs_of(file), Err(ApkError::NoSigningBlock));
}

#[test]
fn trailing_bytes_after_the_signers_are_rejected() {
    let mut value = scheme_value(&[v2_signer(&[KEY_A_CERT])]);
    value.push(0x00);
    assert_eq!(
        scheme_signer_certificates(SignatureScheme::V2, &value),
        Err(ApkError::TrailingData)
    );
}

#[test]
fn duplicate_scheme_blocks_are_all_reported() {
    let certs = certs_of(apk_with_blocks(&[
        v2_block(KEY_A_CERT),
        v2_block(KEY_B_CERT),
    ]))
    .unwrap();
    assert_eq!(certs.len(), 2);
    assert_eq!(certs[0].sha256, certificate_sha256(KEY_A_CERT));
    assert_eq!(certs[1].sha256, certificate_sha256(KEY_B_CERT));
}

#[test]
fn a_rotation_lineage_does_not_change_the_reported_current_signer() {
    // Key rotated from A to B: the v3.1 signer is B and its lineage lists A then B.
    let lineage = rotation_lineage_attributes(&[KEY_A_CERT, KEY_B_CERT]);
    let signer = v3_signer_with_attributes(&[KEY_B_CERT], &lineage);
    let apk = apk_with_blocks(&[
        v2_block(KEY_A_CERT),
        (
            V3_BLOCK_ID,
            scheme_value(&[v3_signer_with_attributes(&[KEY_A_CERT], &[])]),
        ),
        (V31_BLOCK_ID, scheme_value(&[signer])),
    ]);
    let certs = certs_of(apk).unwrap();
    let digests: Vec<_> = certs.iter().map(|c| (c.scheme, c.sha256)).collect();
    assert_eq!(
        digests,
        vec![
            (SignatureScheme::V2, certificate_sha256(KEY_A_CERT)),
            (SignatureScheme::V3, certificate_sha256(KEY_A_CERT)),
            (SignatureScheme::V31, certificate_sha256(KEY_B_CERT)),
        ]
    );
}
