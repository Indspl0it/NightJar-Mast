//! `Configure` handling: verify, parse, store, activate, and keep the previous profile on any
//! refusal. Boot reloads the stored profile and checks it again.

use std::fs;
use std::path::Path;

use nj_profile::store::{ACTIVE_FILE, APP_FILE, PROFILE_DIR, SIGNATURE_FILE};
use nj_profile::{
    BootOutcome, ConfigureOutcome, Origin, ProfileCache, ProfileError, ProfileStore,
    ProfileVerifier,
};
use nj_proto::v1::QdbDigest;
use serde_json::json;

use crate::support::{
    MAIN_GUID, MAIN_SHA, TestResult, bytes, configure_for, other_key, profile_json, remove, set,
    sign, temp_state_dir, test_key, test_verifier,
};

fn boot(state: &Path) -> Result<(ProfileCache, BootOutcome), ProfileError> {
    Ok(ProfileCache::boot(
        test_verifier()?,
        ProfileStore::new(state),
    ))
}

fn profile_bytes_with_version(version: u32) -> Result<Vec<u8>, serde_json::Error> {
    let mut value = profile_json();
    let _ = set(&mut value, "/version", json!(version));
    bytes(&value)
}

#[test]
fn first_boot_has_no_profile_and_writes_disabled() -> TestResult {
    let state = temp_state_dir("cfg-first")?;
    let (cache, outcome) = boot(&state)?;
    assert_eq!(outcome, BootOutcome::NothingStored);
    assert_eq!(cache.active().origin, Origin::NoProfile);
    assert!(!cache.active().writes_enabled());
    assert_eq!(cache.app(), None);
    Ok(())
}

#[test]
fn valid_configure_is_stored_and_becomes_active() -> TestResult {
    let state = temp_state_dir("cfg-valid")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    let message = configure_for(&test_key(), &profile);
    let outcome = cache.configure(&message)?;
    assert!(matches!(outcome, ConfigureOutcome::Applied(_)));
    assert_eq!(outcome.profile().origin, Origin::Signed);
    assert!(cache.active().writes_enabled());
    assert_eq!(cache.active().profile.id, "test-phone");
    assert_eq!(cache.app().map(|a| a.app_uid), Some(10_123));
    let dir = state.join(PROFILE_DIR);
    assert_eq!(fs::read(dir.join(ACTIVE_FILE))?, profile);
    assert_eq!(fs::read(dir.join(SIGNATURE_FILE))?, message.profile_sig);
    assert!(dir.join(APP_FILE).exists());
    Ok(())
}

#[test]
fn bad_signature_is_refused_and_the_previous_profile_stays_active() -> TestResult {
    let state = temp_state_dir("cfg-badsig")?;
    let (mut cache, _) = boot(&state)?;
    let first = profile_bytes_with_version(3)?;
    cache.configure(&configure_for(&test_key(), &first))?;
    let before = cache.active();
    let files_before = fs::read(state.join(PROFILE_DIR).join(ACTIVE_FILE))?;

    let second = profile_bytes_with_version(4)?;
    let mut forged = configure_for(&other_key(), &second);
    assert!(matches!(
        cache.configure(&forged),
        Err(ProfileError::BadSignature)
    ));
    forged.profile_sig.clear();
    assert!(matches!(
        cache.configure(&forged),
        Err(ProfileError::Unsigned)
    ));
    // A valid signature of other bytes does not cover these bytes.
    forged.profile_sig = sign(&test_key(), &first);
    assert!(matches!(
        cache.configure(&forged),
        Err(ProfileError::BadSignature)
    ));

    assert_eq!(cache.active(), before);
    assert_eq!(cache.active().profile.version, 3);
    assert_eq!(
        fs::read(state.join(PROFILE_DIR).join(ACTIVE_FILE))?,
        files_before
    );
    Ok(())
}

#[test]
fn bad_signature_on_first_boot_leaves_no_profile_and_writes_nothing() -> TestResult {
    let state = temp_state_dir("cfg-badsig-first")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    let result = cache.configure(&configure_for(&other_key(), &profile));
    assert!(matches!(result, Err(ProfileError::BadSignature)));
    assert_eq!(cache.active().origin, Origin::NoProfile);
    assert!(!state.join(PROFILE_DIR).join(ACTIVE_FILE).exists());
    Ok(())
}

#[test]
fn production_cache_refuses_a_test_signed_profile() -> TestResult {
    let state = temp_state_dir("cfg-prodkey")?;
    let (mut cache, _) =
        ProfileCache::boot(ProfileVerifier::data_key()?, ProfileStore::new(&state));
    let profile = bytes(&profile_json())?;
    let result = cache.configure(&configure_for(&test_key(), &profile));
    assert!(matches!(result, Err(ProfileError::BadSignature)));
    assert_eq!(cache.active().origin, Origin::NoProfile);
    Ok(())
}

#[test]
fn signed_profile_with_a_missing_field_is_stored_as_generic_with_writes_disabled() -> TestResult {
    let state = temp_state_dir("cfg-fallback")?;
    let (mut cache, _) = boot(&state)?;
    let mut value = profile_json();
    assert!(remove(&mut value, "/mask_sets"));
    let profile = bytes(&value)?;
    let mut message = configure_for(&test_key(), &profile);
    message.qdb_sha256.clear();
    message.qdbs.clear();
    let outcome = cache.configure(&message)?;
    assert_eq!(outcome.profile().origin, Origin::Fallback);
    assert!(!cache.active().writes_enabled());
    assert!(cache.active().profile.nv_allowlist.is_empty());
    // It survives a reboot the same way.
    let (rebooted, outcome) = boot(&state)?;
    assert_eq!(outcome, BootOutcome::Loaded);
    assert_eq!(rebooted.active().origin, Origin::Fallback);
    Ok(())
}

#[test]
fn same_configure_again_writes_nothing() -> TestResult {
    let state = temp_state_dir("cfg-same")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    let message = configure_for(&test_key(), &profile);
    cache.configure(&message)?;
    // Remove a file behind the cache's back: an unchanged Configure must not rewrite it.
    fs::remove_file(state.join(PROFILE_DIR).join(APP_FILE))?;
    let outcome = cache.configure(&message)?;
    assert!(matches!(outcome, ConfigureOutcome::AlreadyActive(_)));
    assert!(!state.join(PROFILE_DIR).join(APP_FILE).exists());
    Ok(())
}

#[test]
fn same_profile_from_another_app_identity_is_stored_again() -> TestResult {
    let state = temp_state_dir("cfg-newapp")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    let mut message = configure_for(&test_key(), &profile);
    cache.configure(&message)?;
    message.cert_pin = vec![0xCD; 32];
    assert!(matches!(
        cache.configure(&message)?,
        ConfigureOutcome::Applied(_)
    ));
    assert_eq!(cache.app().map(|a| a.cert_pin), Some([0xCD; 32]));
    Ok(())
}

#[test]
fn boot_reloads_the_stored_profile() -> TestResult {
    let state = temp_state_dir("cfg-reboot")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    cache.configure(&configure_for(&test_key(), &profile))?;
    let (rebooted, outcome) = boot(&state)?;
    assert_eq!(outcome, BootOutcome::Loaded);
    assert_eq!(rebooted.active(), cache.active());
    assert_eq!(rebooted.app(), cache.app());
    Ok(())
}

#[test]
fn boot_refuses_a_stored_profile_whose_bytes_were_changed() -> TestResult {
    let state = temp_state_dir("cfg-tamper")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    cache.configure(&configure_for(&test_key(), &profile))?;
    let mut changed = profile.clone();
    if let Some(last) = changed.last_mut() {
        *last = b' ';
    }
    let active_path = state.join(PROFILE_DIR).join(ACTIVE_FILE);
    fs::write(&active_path, &changed)?;
    let (rebooted, outcome) = boot(&state)?;
    assert!(matches!(outcome, BootOutcome::Refused(_)));
    assert_eq!(rebooted.active().origin, Origin::NoProfile);
    assert!(!rebooted.active().writes_enabled());
    assert_eq!(rebooted.app(), None);
    Ok(())
}

#[test]
fn boot_refuses_a_stored_profile_signed_by_another_key() -> TestResult {
    let state = temp_state_dir("cfg-otherkey")?;
    let store = ProfileStore::new(&state);
    let profile = bytes(&profile_json())?;
    let app = nj_profile::AppBinding {
        app_uid: 10_123,
        cert_pin: [0xAB; 32],
    };
    store.save(&profile, &sign(&other_key(), &profile), &app)?;
    let (rebooted, outcome) = boot(&state)?;
    assert!(matches!(outcome, BootOutcome::Refused(_)));
    assert_eq!(rebooted.active().origin, Origin::NoProfile);
    Ok(())
}

#[test]
fn bad_app_uid_is_refused() -> TestResult {
    let state = temp_state_dir("cfg-uid")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    for uid in [0, 1000, 9_999, 20_000, 99_999, 100_000, 109_999, u32::MAX] {
        let mut message = configure_for(&test_key(), &profile);
        message.app_uid = uid;
        assert!(
            matches!(cache.configure(&message), Err(ProfileError::BadAppUid { uid: u }) if u == uid),
            "{uid}"
        );
    }
    assert_eq!(cache.active().origin, Origin::NoProfile);
    for uid in [10_000, 19_999, 110_000, 1_019_999] {
        let mut message = configure_for(&test_key(), &profile);
        message.app_uid = uid;
        cache.configure(&message)?;
    }
    Ok(())
}

#[test]
fn bad_cert_pin_is_refused() -> TestResult {
    let state = temp_state_dir("cfg-pin")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    let mut message = configure_for(&test_key(), &profile);
    message.cert_pin = vec![0xAB; 31];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::CertPinLength { len: 31 })
    ));
    message.cert_pin = Vec::new();
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::CertPinLength { len: 0 })
    ));
    message.cert_pin = vec![0; 32];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::CertPinUnset)
    ));
    assert_eq!(cache.active().origin, Origin::NoProfile);
    Ok(())
}

#[test]
fn bad_digest_shapes_are_refused() -> TestResult {
    let state = temp_state_dir("cfg-digest-shape")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;

    let mut message = configure_for(&test_key(), &profile);
    message.qdb_sha256 = vec![0x11; 31];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::BadQdbDigest { .. })
    ));

    let mut message = configure_for(&test_key(), &profile);
    message.qdbs = vec![
        QdbDigest {
            guid: MAIN_GUID.to_vec(),
            sha256: MAIN_SHA.to_vec(),
        };
        9
    ];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::BadQdbDigest { .. })
    ));

    let mut message = configure_for(&test_key(), &profile);
    message.qdbs = vec![QdbDigest {
        guid: vec![0x01; 15],
        sha256: MAIN_SHA.to_vec(),
    }];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::BadQdbDigest { .. })
    ));

    let mut message = configure_for(&test_key(), &profile);
    message.qdbs = vec![QdbDigest {
        guid: MAIN_GUID.to_vec(),
        sha256: Vec::new(),
    }];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::BadQdbDigest { .. })
    ));
    assert_eq!(cache.active().origin, Origin::NoProfile);
    Ok(())
}

#[test]
fn digest_not_in_the_signed_profile_is_refused() -> TestResult {
    let state = temp_state_dir("cfg-digest-unknown")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;

    let mut message = configure_for(&test_key(), &profile);
    message.qdb_sha256 = vec![0x99; 32];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::QdbNotInProfile { index: 0 })
    ));

    let mut message = configure_for(&test_key(), &profile);
    // A known digest under the wrong GUID is not the database the profile names.
    message.qdbs = vec![QdbDigest {
        guid: vec![0x07; 16],
        sha256: MAIN_SHA.to_vec(),
    }];
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::QdbNotInProfile { index: 1 })
    ));
    assert_eq!(cache.active().origin, Origin::NoProfile);
    assert!(!state.join(PROFILE_DIR).join(ACTIVE_FILE).exists());
    Ok(())
}

#[test]
fn fallback_profile_refuses_any_digest() -> TestResult {
    let state = temp_state_dir("cfg-digest-fallback")?;
    let (mut cache, _) = boot(&state)?;
    let mut value = profile_json();
    assert!(remove(&mut value, "/qdb"));
    let profile = bytes(&value)?;

    // qdb_sha256 alone.
    let mut message = configure_for(&test_key(), &profile);
    message.qdbs.clear();
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::QdbNotInProfile { index: 0 })
    ));

    // qdbs alone.
    let mut message = configure_for(&test_key(), &profile);
    message.qdb_sha256.clear();
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::QdbNotInProfile { index: 1 })
    ));

    // Both.
    let message = configure_for(&test_key(), &profile);
    assert!(matches!(
        cache.configure(&message),
        Err(ProfileError::QdbNotInProfile { .. })
    ));

    assert_eq!(cache.active().origin, Origin::NoProfile);
    assert!(!state.join(PROFILE_DIR).join(ACTIVE_FILE).exists());

    // Without digests, the fallback is stored with writes disabled.
    let mut message = configure_for(&test_key(), &profile);
    message.qdb_sha256.clear();
    message.qdbs.clear();
    assert_eq!(
        cache.configure(&message)?.profile().origin,
        Origin::Fallback
    );
    assert!(!cache.active().writes_enabled());
    Ok(())
}

#[test]
fn empty_digests_are_accepted() -> TestResult {
    let state = temp_state_dir("cfg-digest-empty")?;
    let (mut cache, _) = boot(&state)?;
    let profile = bytes(&profile_json())?;
    let mut message = configure_for(&test_key(), &profile);
    message.qdb_sha256.clear();
    message.qdbs.clear();
    assert_eq!(cache.configure(&message)?.profile().origin, Origin::Signed);
    Ok(())
}

#[test]
fn store_failure_keeps_the_previous_profile() -> TestResult {
    let state = temp_state_dir("cfg-storefail")?;
    // A plain file where the profile directory must be makes every save fail.
    fs::write(state.join(PROFILE_DIR), b"not a directory")?;
    let (mut cache, outcome) = boot(&state)?;
    // Linux reports "not a directory" (refused). Windows reports "not found" (nothing stored).
    assert!(matches!(
        outcome,
        BootOutcome::Refused(_) | BootOutcome::NothingStored
    ));
    assert_eq!(cache.active().origin, Origin::NoProfile);
    let profile = bytes(&profile_json())?;
    let result = cache.configure(&configure_for(&test_key(), &profile));
    assert!(matches!(result, Err(ProfileError::Io { .. })));
    assert_eq!(cache.active().origin, Origin::NoProfile);
    assert_eq!(cache.app(), None);
    Ok(())
}
