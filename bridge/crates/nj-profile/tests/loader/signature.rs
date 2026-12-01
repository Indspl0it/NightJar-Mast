//! The signature check runs before any parse, with the data signing key only.

use nj_profile::{MAX_PROFILE_BYTES, ProfileError, ProfileVerifier};

use crate::support::{TestResult, bytes, other_key, profile_json, sign, test_key, test_verifier};

#[test]
fn valid_signature_is_accepted() -> TestResult {
    let profile = bytes(&profile_json())?;
    test_verifier()?.verify(&profile, &sign(&test_key(), &profile))?;
    Ok(())
}

#[test]
fn signature_from_another_key_is_refused() -> TestResult {
    let profile = bytes(&profile_json())?;
    let result = test_verifier()?.verify(&profile, &sign(&other_key(), &profile));
    assert!(matches!(result, Err(ProfileError::BadSignature)));
    Ok(())
}

#[test]
fn production_key_refuses_a_profile_signed_with_a_test_key() -> TestResult {
    let profile = bytes(&profile_json())?;
    let result = ProfileVerifier::data_key()?.verify(&profile, &sign(&test_key(), &profile));
    assert!(matches!(result, Err(ProfileError::BadSignature)));
    Ok(())
}

#[test]
fn changed_profile_byte_is_refused() -> TestResult {
    let profile = bytes(&profile_json())?;
    let signature = sign(&test_key(), &profile);
    let mut changed = profile.clone();
    if let Some(last) = changed.last_mut() {
        *last ^= 0x01;
    }
    let result = test_verifier()?.verify(&changed, &signature);
    assert!(matches!(result, Err(ProfileError::BadSignature)));
    Ok(())
}

#[test]
fn changed_signature_byte_is_refused() -> TestResult {
    let profile = bytes(&profile_json())?;
    let mut signature = sign(&test_key(), &profile);
    if let Some(first) = signature.first_mut() {
        *first ^= 0x80;
    }
    let result = test_verifier()?.verify(&profile, &signature);
    assert!(matches!(result, Err(ProfileError::BadSignature)));
    Ok(())
}

#[test]
fn unsigned_profile_is_refused() -> TestResult {
    let profile = bytes(&profile_json())?;
    let result = test_verifier()?.verify(&profile, &[]);
    assert!(matches!(result, Err(ProfileError::Unsigned)));
    Ok(())
}

#[test]
fn signature_of_wrong_length_is_refused() -> TestResult {
    let profile = bytes(&profile_json())?;
    let mut long = sign(&test_key(), &profile);
    long.push(0);
    for signature in [vec![0u8; 63], long, vec![0u8; 1]] {
        let result = test_verifier()?.verify(&profile, &signature);
        assert!(
            matches!(result, Err(ProfileError::SignatureLength { len }) if len == signature.len()),
            "length {}",
            signature.len()
        );
    }
    Ok(())
}

#[test]
fn all_zero_signature_is_refused() -> TestResult {
    let profile = bytes(&profile_json())?;
    let result = test_verifier()?.verify(&profile, &[0u8; 64]);
    assert!(matches!(result, Err(ProfileError::BadSignature)));
    Ok(())
}

#[test]
fn empty_profile_is_refused_even_with_a_valid_signature() -> TestResult {
    let result = test_verifier()?.verify(&[], &sign(&test_key(), &[]));
    assert!(matches!(result, Err(ProfileError::EmptyProfile)));
    Ok(())
}

#[test]
fn oversized_profile_is_refused_before_the_signature_check() -> TestResult {
    let huge = vec![b' '; MAX_PROFILE_BYTES.saturating_add(1)];
    let signature = sign(&test_key(), &huge);
    let result = test_verifier()?.verify(&huge, &signature);
    assert!(matches!(
        result,
        Err(ProfileError::ProfileTooLarge {
            limit: MAX_PROFILE_BYTES,
            ..
        })
    ));
    Ok(())
}

#[test]
fn profile_at_the_size_limit_is_checked() -> TestResult {
    let edge = vec![b' '; MAX_PROFILE_BYTES];
    test_verifier()?.verify(&edge, &sign(&test_key(), &edge))?;
    Ok(())
}

#[test]
fn small_order_public_key_is_refused_or_never_verifies() -> TestResult {
    // The identity point is a small-order key. The strict check must never accept a signature
    // with it, even the trivial one.
    let mut identity = [0u8; 32];
    if let Some(first) = identity.first_mut() {
        *first = 0x01;
    }
    match ProfileVerifier::from_public_key(&identity) {
        Err(ProfileError::BadPublicKey) => {}
        Err(other) => return Err(other.into()),
        Ok(verifier) => {
            let mut trivial = [0u8; 64];
            if let Some(first) = trivial.first_mut() {
                *first = 0x01;
            }
            assert!(verifier.verify(b"{}", &trivial).is_err());
        }
    }
    Ok(())
}
