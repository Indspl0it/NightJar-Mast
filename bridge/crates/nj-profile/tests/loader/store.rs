//! The profile cache files: written with atomic renames, read back with checks.

use std::fs;

use nj_profile::store::{ACTIVE_FILE, APP_FILE, PROFILE_DIR, SIGNATURE_FILE};
use nj_profile::{AppBinding, ProfileError, ProfileStore};

use crate::support::{TestResult, bytes, profile_json, sign, temp_state_dir, test_key};

fn app() -> AppBinding {
    AppBinding {
        app_uid: 10_123,
        cert_pin: [0xAB; 32],
    }
}

#[test]
fn save_writes_the_three_files_and_load_reads_them_back() -> TestResult {
    let state = temp_state_dir("store-roundtrip")?;
    let store = ProfileStore::new(&state);
    let profile = bytes(&profile_json())?;
    let signature = sign(&test_key(), &profile);
    store.save(&profile, &signature, &app())?;

    let dir = state.join(PROFILE_DIR);
    assert_eq!(fs::read(dir.join(ACTIVE_FILE))?, profile);
    assert_eq!(fs::read(dir.join(SIGNATURE_FILE))?, signature);
    let app_json: serde_json::Value = serde_json::from_slice(&fs::read(dir.join(APP_FILE))?)?;
    assert_eq!(app_json.get("app_uid"), Some(&serde_json::json!(10_123)));
    assert_eq!(
        app_json.get("cert_pin").and_then(|v| v.as_str()),
        Some("ab".repeat(32).as_str())
    );

    let loaded = store.load()?.ok_or("nothing loaded")?;
    assert_eq!(loaded.profile, profile);
    assert_eq!(loaded.signature, signature);
    assert_eq!(loaded.app, app());
    Ok(())
}

#[test]
fn save_leaves_no_temporary_file() -> TestResult {
    let state = temp_state_dir("store-notemp")?;
    let store = ProfileStore::new(&state);
    let profile = bytes(&profile_json())?;
    store.save(&profile, &sign(&test_key(), &profile), &app())?;
    let mut names: Vec<String> = fs::read_dir(state.join(PROFILE_DIR))?
        .filter_map(Result::ok)
        .map(|entry| entry.file_name().to_string_lossy().into_owned())
        .collect();
    names.sort();
    assert_eq!(names, [ACTIVE_FILE, SIGNATURE_FILE, APP_FILE]);
    Ok(())
}

#[test]
fn second_save_replaces_the_first() -> TestResult {
    let state = temp_state_dir("store-replace")?;
    let store = ProfileStore::new(&state);
    let first = bytes(&profile_json())?;
    store.save(&first, &sign(&test_key(), &first), &app())?;
    let second = b"{\"other\":true}".to_vec();
    let other_app = AppBinding {
        app_uid: 1_010_123,
        cert_pin: [0xCD; 32],
    };
    store.save(&second, &sign(&test_key(), &second), &other_app)?;
    let loaded = store.load()?.ok_or("nothing loaded")?;
    assert_eq!(loaded.profile, second);
    assert_eq!(loaded.app, other_app);
    Ok(())
}

#[test]
fn load_of_an_empty_state_dir_is_nothing_stored() -> TestResult {
    let state = temp_state_dir("store-empty")?;
    assert_eq!(ProfileStore::new(&state).load()?, None);
    Ok(())
}

#[test]
fn left_over_temporary_files_are_removed_and_never_read() -> TestResult {
    let state = temp_state_dir("store-leftover")?;
    let dir = state.join(PROFILE_DIR);
    fs::create_dir_all(&dir)?;
    // A crash before the first rename leaves only temporary files.
    fs::write(dir.join(format!(".{ACTIVE_FILE}.tmp")), b"{}")?;
    fs::write(dir.join(format!(".{SIGNATURE_FILE}.tmp")), [0u8; 64])?;
    let store = ProfileStore::new(&state);
    assert_eq!(store.load()?, None);
    assert!(!dir.join(format!(".{ACTIVE_FILE}.tmp")).exists());
    assert!(!dir.join(format!(".{SIGNATURE_FILE}.tmp")).exists());
    Ok(())
}

#[test]
fn files_from_two_saves_are_detected() -> TestResult {
    // A power loss between two renames can leave a new active.json with an old app.json.
    let state = temp_state_dir("store-mixed")?;
    let store = ProfileStore::new(&state);
    let first = bytes(&profile_json())?;
    store.save(&first, &sign(&test_key(), &first), &app())?;
    let old_app = fs::read(state.join(PROFILE_DIR).join(APP_FILE))?;
    let second = b"{\"other\":true}".to_vec();
    store.save(&second, &sign(&test_key(), &second), &app())?;
    fs::write(state.join(PROFILE_DIR).join(APP_FILE), old_app)?;
    assert!(matches!(store.load(), Err(ProfileError::BadStore { .. })));
    Ok(())
}

#[test]
fn damaged_app_file_is_detected() -> TestResult {
    let state = temp_state_dir("store-badapp")?;
    let store = ProfileStore::new(&state);
    let profile = bytes(&profile_json())?;
    store.save(&profile, &sign(&test_key(), &profile), &app())?;
    let app_path = state.join(PROFILE_DIR).join(APP_FILE);
    for damaged in [
        b"".to_vec(),
        b"{".to_vec(),
        b"{\"app_uid\":1}".to_vec(),
        b"{\"app_uid\":10123,\"cert_pin\":\"zz\",\"profile_sha256\":\"00\"}".to_vec(),
        vec![b' '; 5000],
    ] {
        fs::write(&app_path, &damaged)?;
        assert!(
            matches!(store.load(), Err(ProfileError::BadStore { .. })),
            "{}",
            String::from_utf8_lossy(&damaged)
        );
    }
    Ok(())
}

#[test]
fn missing_signature_or_app_file_is_detected() -> TestResult {
    for name in [SIGNATURE_FILE, APP_FILE] {
        let state = temp_state_dir("store-missing")?;
        let store = ProfileStore::new(&state);
        let profile = bytes(&profile_json())?;
        store.save(&profile, &sign(&test_key(), &profile), &app())?;
        fs::remove_file(state.join(PROFILE_DIR).join(name))?;
        assert!(
            matches!(store.load(), Err(ProfileError::BadStore { .. })),
            "{name}"
        );
    }
    Ok(())
}

#[test]
fn oversized_stored_files_are_refused_without_reading_them_whole() -> TestResult {
    let state = temp_state_dir("store-huge")?;
    let store = ProfileStore::new(&state);
    let profile = bytes(&profile_json())?;
    store.save(&profile, &sign(&test_key(), &profile), &app())?;
    let dir = state.join(PROFILE_DIR);
    fs::write(dir.join(SIGNATURE_FILE), [0u8; 65])?;
    assert!(matches!(store.load(), Err(ProfileError::BadStore { .. })));
    fs::write(
        dir.join(ACTIVE_FILE),
        vec![b' '; nj_profile::MAX_PROFILE_BYTES.saturating_add(1)],
    )?;
    assert!(matches!(store.load(), Err(ProfileError::BadStore { .. })));
    Ok(())
}

#[cfg(unix)]
#[test]
fn files_and_directory_are_private() -> TestResult {
    use std::os::unix::fs::PermissionsExt;
    let state = temp_state_dir("store-mode")?;
    let store = ProfileStore::new(&state);
    let profile = bytes(&profile_json())?;
    store.save(&profile, &sign(&test_key(), &profile), &app())?;
    let dir = state.join(PROFILE_DIR);
    assert_eq!(fs::metadata(&dir)?.permissions().mode() & 0o777, 0o700);
    for name in [ACTIVE_FILE, SIGNATURE_FILE, APP_FILE] {
        assert_eq!(
            fs::metadata(dir.join(name))?.permissions().mode() & 0o777,
            0o600,
            "{name}"
        );
    }
    Ok(())
}
