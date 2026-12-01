//! Full peer check with APKs signed by two different keys: the pinned key passes, the other key
//! and every incomplete install are rejected.

#![cfg(any(target_os = "linux", target_os = "android"))]

mod common;

use common::{
    Fixture, KEY_A_CERT, KEY_B_CERT, TEST_PACKAGE, TEST_UID, apk_signed_by, apk_with_blocks,
    packages_line, pin_for, v2_block, v3_block,
};
use nj_peerauth::{ApkError, AuthReject, PackageError, authorize_uid, verify_package_signature};

/// The credential check with a fixed app UID, so it runs on any test host: a reinstalled app
/// whose new UID fails the signature check, or has no installed APK, is refused and the known
/// UID stays as it was. A good new UID is accepted and remembered.
#[test]
fn a_refused_new_uid_leaves_the_known_uid_unchanged_on_any_host() {
    let old = TEST_UID;
    let new = TEST_UID.wrapping_add(1);
    let fixture = Fixture::new("cred-reinstall-bad-key", &packages_line(TEST_PACKAGE, new));
    fixture.install(TEST_PACKAGE, "b1", &apk_signed_by(KEY_B_CERT));
    let config = fixture.config(old, pin_for(KEY_A_CERT));
    assert_eq!(authorize_uid(&config, new), Err(AuthReject::CertMismatch));
    assert_eq!(config.live_uid.get(), old);

    let empty = Fixture::new("cred-reinstall-no-apk", &packages_line(TEST_PACKAGE, new));
    let config = empty.config(old, pin_for(KEY_A_CERT));
    assert_eq!(authorize_uid(&config, new), Err(AuthReject::NoApk));
    assert_eq!(config.live_uid.get(), old);

    // Another suite package with the same key at the new UID: refused before the signature
    // check, the known UID unchanged.
    let other = Fixture::new(
        "cred-other-package",
        &packages_line("dev.nightjar.postmark", new),
    );
    other.install("dev.nightjar.postmark", "a1", &apk_signed_by(KEY_A_CERT));
    let config = other.config(old, pin_for(KEY_A_CERT));
    assert_eq!(
        authorize_uid(&config, new),
        Err(AuthReject::UidMismatch {
            expected: old,
            actual: new
        })
    );
    assert_eq!(config.live_uid.get(), old);

    // The reinstalled app signed by the pinned key: accepted, and the new UID is remembered.
    let good = Fixture::new("cred-reinstall-good", &packages_line(TEST_PACKAGE, new));
    good.install(TEST_PACKAGE, "a1", &apk_signed_by(KEY_A_CERT));
    let config = good.config(old, pin_for(KEY_A_CERT));
    assert_eq!(authorize_uid(&config, new), Ok(TEST_PACKAGE.to_owned()));
    assert_eq!(config.live_uid.get(), new);
}

#[test]
fn an_apk_signed_by_the_pinned_key_passes() {
    let fixture = Fixture::new("auth-key-a", &packages_line(TEST_PACKAGE, TEST_UID));
    fixture.install(TEST_PACKAGE, "a1", &apk_signed_by(KEY_A_CERT));
    let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
    assert_eq!(
        verify_package_signature(&config, TEST_UID),
        Ok(TEST_PACKAGE.to_owned())
    );
}

#[test]
fn an_apk_signed_by_another_key_is_rejected() {
    let fixture = Fixture::new("auth-key-b", &packages_line(TEST_PACKAGE, TEST_UID));
    fixture.install(TEST_PACKAGE, "b1", &apk_signed_by(KEY_B_CERT));
    let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
    let reject = verify_package_signature(&config, TEST_UID).unwrap_err();
    assert_eq!(reject, AuthReject::CertMismatch);
    assert_eq!(reject.reason(), "certificate_mismatch");
}

#[test]
fn a_v3_block_from_another_key_is_rejected_even_when_v2_matches() {
    let fixture = Fixture::new("auth-mixed", &packages_line(TEST_PACKAGE, TEST_UID));
    let apk = apk_with_blocks(&[v2_block(KEY_A_CERT), v3_block(KEY_B_CERT)]);
    fixture.install(TEST_PACKAGE, "m1", &apk);
    let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
    assert_eq!(
        verify_package_signature(&config, TEST_UID),
        Err(AuthReject::CertMismatch)
    );
}

#[test]
fn every_installed_copy_must_carry_the_pinned_key() {
    let fixture = Fixture::new("auth-two-copies", &packages_line(TEST_PACKAGE, TEST_UID));
    fixture.install(TEST_PACKAGE, "old", &apk_signed_by(KEY_A_CERT));
    fixture.install(TEST_PACKAGE, "new", &apk_signed_by(KEY_B_CERT));
    let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
    assert_eq!(
        verify_package_signature(&config, TEST_UID),
        Err(AuthReject::CertMismatch)
    );
}

/// Another suite app signed with the same key holds the UID: it is not the app package, so the
/// signature check refuses it before any APK is read.
#[test]
fn another_suite_package_with_the_same_key_is_refused() {
    let other = "dev.nightjar.postmark";
    let fixture = Fixture::new("auth-other-package", &packages_line(other, TEST_UID));
    fixture.install(other, "a1", &apk_signed_by(KEY_A_CERT));
    let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
    let result = verify_package_signature(&config, TEST_UID);
    assert_eq!(result, Err(AuthReject::WrongPackage));
    assert_eq!(
        result.err().map(|reject| reject.reason()),
        Some("package_mismatch")
    );
}

#[test]
fn a_uid_without_package_is_rejected() {
    let fixture = Fixture::new("auth-no-package", &packages_line(TEST_PACKAGE, TEST_UID));
    let config = fixture.config(10_999, pin_for(KEY_A_CERT));
    let reject = verify_package_signature(&config, 10_999).unwrap_err();
    assert_eq!(reject, AuthReject::Package(PackageError::NotFound));
    assert_eq!(reject.reason(), "package_not_found");
}

#[test]
fn a_package_without_installed_apk_is_rejected() {
    let fixture = Fixture::new("auth-no-apk", &packages_line(TEST_PACKAGE, TEST_UID));
    let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
    assert_eq!(
        verify_package_signature(&config, TEST_UID),
        Err(AuthReject::NoApk)
    );
}

#[test]
fn an_unsigned_apk_is_rejected() {
    let fixture = Fixture::new("auth-unsigned", &packages_line(TEST_PACKAGE, TEST_UID));
    fixture.install(TEST_PACKAGE, "u1", &common::zip_with_block(&[], b""));
    let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
    assert_eq!(
        verify_package_signature(&config, TEST_UID),
        Err(AuthReject::Apk(ApkError::NoSigningBlock))
    );
}

/// The full check over a real socket pair. The test process is the peer, so its own UID is the
/// app UID in the fixture package list. A test runner usually has a non-app UID (root or a
/// login user below 10000). Then the full check must reject it as not an app UID, and the
/// positive path is covered by the file-level tests above.
#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod over_a_socket {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;
    use std::time::Duration;

    use super::common::{
        Fixture, KEY_A_CERT, KEY_B_CERT, TEST_PACKAGE, apk_signed_by, packages_line, pin_for,
    };
    use nj_peerauth::auth::APP_ID_RANGE;
    use nj_peerauth::packages::app_id;
    use nj_peerauth::{AuthReject, authenticate, peer_credentials};

    fn own_uid() -> std::io::Result<u32> {
        let (a, _b) = UnixStream::pair()?;
        Ok(peer_credentials(&a)?.uid)
    }

    #[test]
    fn the_app_signed_by_the_pinned_key_is_authorized() {
        let uid = own_uid().unwrap();
        let fixture = Fixture::new("socket-key-a", &packages_line(TEST_PACKAGE, uid));
        fixture.install(TEST_PACKAGE, "a1", &apk_signed_by(KEY_A_CERT));
        let config = fixture.config(uid, pin_for(KEY_A_CERT));

        let (server, mut client) = UnixStream::pair().unwrap();
        if !APP_ID_RANGE.contains(&app_id(uid)) {
            assert_eq!(
                authenticate(server, &config).unwrap_err(),
                AuthReject::NotAppUid(uid)
            );
            return;
        }
        let mut peer = authenticate(server, &config).unwrap();
        assert_eq!(peer.package, TEST_PACKAGE);
        assert_eq!(peer.credentials.uid, uid);

        client.write_all(b"hello").unwrap();
        let mut buf = [0u8; 5];
        peer.stream.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, b"hello");
    }

    #[test]
    fn the_app_signed_by_another_key_is_rejected_and_closed() {
        let uid = own_uid().unwrap();
        let fixture = Fixture::new("socket-key-b", &packages_line(TEST_PACKAGE, uid));
        fixture.install(TEST_PACKAGE, "b1", &apk_signed_by(KEY_B_CERT));
        let config = fixture.config(uid, pin_for(KEY_A_CERT));

        let (server, mut client) = UnixStream::pair().unwrap();
        let reject = authenticate(server, &config).unwrap_err();
        if APP_ID_RANGE.contains(&app_id(uid)) {
            assert_eq!(reject, AuthReject::CertMismatch);
        } else {
            assert_eq!(reject, AuthReject::NotAppUid(uid));
        }

        client
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let mut buf = [0u8; 8];
        assert_eq!(client.read(&mut buf).unwrap(), 0);
    }

    #[test]
    fn a_wrong_uid_is_rejected_before_the_package_check() {
        let uid = own_uid().unwrap();
        let other = uid.wrapping_add(1);
        // The package list is empty. The UID check runs first, so the list is never read.
        let fixture = Fixture::new("socket-uid", "");
        let config = fixture.config(other, pin_for(KEY_A_CERT));

        let (server, _client) = UnixStream::pair().unwrap();
        assert_eq!(
            authenticate(server, &config).unwrap_err(),
            AuthReject::UidMismatch {
                expected: other,
                actual: uid
            }
        );
    }

    #[test]
    fn a_new_app_uid_after_a_reinstall_is_accepted_and_remembered() {
        let uid = own_uid().unwrap();
        if !APP_ID_RANGE.contains(&app_id(uid)) || uid >= nj_peerauth::packages::PER_USER_RANGE {
            // The test host runs as root or as a system user: no app UID to test with.
            return;
        }
        let old = uid.wrapping_add(1);
        let fixture = Fixture::new("socket-reinstall", &packages_line(TEST_PACKAGE, uid));
        fixture.install(TEST_PACKAGE, "a1", &apk_signed_by(KEY_A_CERT));
        let config = fixture.config(old, pin_for(KEY_A_CERT));

        let (server, _client) = UnixStream::pair().unwrap();
        let peer = authenticate(server, &config).unwrap();
        assert_eq!(peer.package, TEST_PACKAGE);
        assert_eq!(config.live_uid.get(), uid);
    }

    /// A new UID of the app package whose APK fails the signature check is refused, and the
    /// UID that the bridge knows stays as it was.
    #[test]
    fn a_refused_new_uid_leaves_the_known_uid_unchanged() -> std::io::Result<()> {
        let uid = own_uid()?;
        if !APP_ID_RANGE.contains(&app_id(uid)) || uid >= nj_peerauth::packages::PER_USER_RANGE {
            // The test host runs as root or as a system user: no app UID to test with.
            return Ok(());
        }
        let old = uid.wrapping_add(1);
        let fixture = Fixture::new(
            "socket-reinstall-bad-key",
            &packages_line(TEST_PACKAGE, uid),
        );
        fixture.install(TEST_PACKAGE, "b1", &apk_signed_by(KEY_B_CERT));
        let config = fixture.config(old, pin_for(KEY_A_CERT));

        let (server, _client) = UnixStream::pair()?;
        assert_eq!(
            authenticate(server, &config).err(),
            Some(AuthReject::CertMismatch)
        );
        assert_eq!(config.live_uid.get(), old);
        // The same peer with no installed APK: refused, the known UID unchanged.
        let empty = Fixture::new("socket-reinstall-no-apk", &packages_line(TEST_PACKAGE, uid));
        let config = empty.config(old, pin_for(KEY_A_CERT));
        let (server, _client) = UnixStream::pair()?;
        assert_eq!(authenticate(server, &config).err(), Some(AuthReject::NoApk));
        assert_eq!(config.live_uid.get(), old);
        Ok(())
    }

    #[test]
    fn a_new_uid_of_another_package_with_the_suite_key_is_refused() {
        let uid = own_uid().unwrap();
        let old = uid.wrapping_add(1);
        // The other app has the same signing key, but it is not the package of the app.
        let fixture = Fixture::new(
            "socket-other-package",
            &packages_line("dev.nightjar.postmark", uid),
        );
        fixture.install("dev.nightjar.postmark", "a1", &apk_signed_by(KEY_A_CERT));
        let config = fixture.config(old, pin_for(KEY_A_CERT));

        let (server, _client) = UnixStream::pair().unwrap();
        assert_eq!(
            authenticate(server, &config).unwrap_err(),
            AuthReject::UidMismatch {
                expected: old,
                actual: uid
            }
        );
        assert_eq!(config.live_uid.get(), old);
    }

    #[test]
    fn a_new_uid_is_refused_when_the_package_list_is_missing() {
        let uid = own_uid().unwrap();
        let old = uid.wrapping_add(1);
        let fixture = Fixture::new("socket-no-list", "");
        let mut config = fixture.config(old, pin_for(KEY_A_CERT));
        config.packages_list = config.packages_list.with_file_name("absent.list");

        let (server, _client) = UnixStream::pair().unwrap();
        assert_eq!(
            authenticate(server, &config).unwrap_err(),
            AuthReject::UidMismatch {
                expected: old,
                actual: uid
            }
        );
    }
}

// Edge cases: key rotation, non-app UIDs, missing files.

mod edge_cases {
    use super::common::{
        Fixture, KEY_A_CERT, KEY_B_CERT, TEST_PACKAGE, TEST_UID, apk_signed_by, apk_with_blocks,
        packages_line, pin_for, rotation_lineage_attributes, scheme_value, v2_block,
        v3_signer_with_attributes,
    };
    use nj_peerauth::apk::{V3_BLOCK_ID, V31_BLOCK_ID};
    use nj_peerauth::{AuthReject, verify_package_signature};

    fn rotated_apk(old: &[u8], new: &[u8]) -> Vec<u8> {
        let lineage = rotation_lineage_attributes(&[old, new]);
        apk_with_blocks(&[
            v2_block(old),
            (
                V3_BLOCK_ID,
                scheme_value(&[v3_signer_with_attributes(&[old], &[])]),
            ),
            (
                V31_BLOCK_ID,
                scheme_value(&[v3_signer_with_attributes(&[new], &lineage)]),
            ),
        ])
    }

    #[test]
    fn an_apk_rotated_away_from_the_pinned_key_is_rejected() {
        let fixture = Fixture::new("rotated-away", &packages_line(TEST_PACKAGE, TEST_UID));
        fixture.install(TEST_PACKAGE, "r1", &rotated_apk(KEY_A_CERT, KEY_B_CERT));
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        assert_eq!(
            verify_package_signature(&config, TEST_UID),
            Err(AuthReject::CertMismatch)
        );
    }

    #[test]
    fn an_apk_rotated_to_the_pinned_key_is_rejected() {
        let fixture = Fixture::new("rotated-to", &packages_line(TEST_PACKAGE, TEST_UID));
        fixture.install(TEST_PACKAGE, "r2", &rotated_apk(KEY_B_CERT, KEY_A_CERT));
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        assert_eq!(
            verify_package_signature(&config, TEST_UID),
            Err(AuthReject::CertMismatch)
        );
    }

    #[test]
    fn root_and_system_uids_are_not_app_uids() {
        for uid in [0u32, 1000, 1001, 9999, 20_000, 1_000_000] {
            let fixture = Fixture::new("not-app", &packages_line(TEST_PACKAGE, uid));
            fixture.install(TEST_PACKAGE, "s1", &apk_signed_by(KEY_A_CERT));
            let config = fixture.config(uid, pin_for(KEY_A_CERT));
            let reject = verify_package_signature(&config, uid).unwrap_err();
            assert_eq!(reject, AuthReject::NotAppUid(uid));
            assert_eq!(reject.reason(), "not_app_uid");
        }
    }

    #[test]
    fn the_app_id_range_boundaries_are_app_uids() {
        for uid in [10_000u32, 19_999, 1_010_000] {
            let fixture = Fixture::new("app-bound", &packages_line(TEST_PACKAGE, uid));
            fixture.install(TEST_PACKAGE, "b1", &apk_signed_by(KEY_A_CERT));
            let config = fixture.config(uid, pin_for(KEY_A_CERT));
            assert_eq!(
                verify_package_signature(&config, uid),
                Ok(TEST_PACKAGE.to_owned())
            );
        }
    }

    #[test]
    fn a_missing_install_root_is_a_lookup_failure() {
        let mut fixture = Fixture::new("no-data-app", &packages_line(TEST_PACKAGE, TEST_UID));
        fixture.data_app = fixture.root.join("absent");
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        let reject = verify_package_signature(&config, TEST_UID).unwrap_err();
        assert_eq!(reject, AuthReject::ApkLookup(std::io::ErrorKind::NotFound));
        assert_eq!(reject.reason(), "apk_lookup_failed");
    }

    #[test]
    fn a_missing_package_list_is_rejected() {
        let mut fixture = Fixture::new("no-list", "");
        fixture.packages_list = fixture.root.join("absent.list");
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        let reject = verify_package_signature(&config, TEST_UID).unwrap_err();
        assert_eq!(reject.reason(), "package_list_unreadable");
    }

    #[test]
    fn a_shared_uid_is_rejected() {
        let list = format!(
            "{}{}",
            packages_line(TEST_PACKAGE, TEST_UID),
            packages_line("com.example.other", TEST_UID)
        );
        let fixture = Fixture::new("shared", &list);
        fixture.install(TEST_PACKAGE, "s1", &apk_signed_by(KEY_A_CERT));
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        let reject = verify_package_signature(&config, TEST_UID).unwrap_err();
        assert_eq!(reject.reason(), "shared_uid");
    }

    #[test]
    fn a_corrupt_apk_is_rejected_with_the_signing_block_reason() {
        let fixture = Fixture::new("corrupt", &packages_line(TEST_PACKAGE, TEST_UID));
        fixture.install(TEST_PACKAGE, "c1", b"not an apk");
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        let reject = verify_package_signature(&config, TEST_UID).unwrap_err();
        assert_eq!(reject.reason(), "signing_block_invalid");
    }
}

// The APK is opened without following links and checked through the opened file.

mod safe_open {
    use super::common::{
        Fixture, KEY_A_CERT, TEST_PACKAGE, TEST_UID, apk_signed_by, packages_line, pin_for,
    };
    use nj_peerauth::auth::APP_ID_RANGE;
    use nj_peerauth::locate::{DATA_APP_DIR, find_installed_apks};
    use nj_peerauth::packages::PACKAGES_LIST_PATH;
    use nj_peerauth::{AuthConfig, AuthReject, CertPin, verify_package_signature};
    use std::path::PathBuf;

    #[test]
    fn a_symlink_to_a_correctly_signed_apk_is_rejected() {
        let fixture = Fixture::new("open-symlink", &packages_line(TEST_PACKAGE, TEST_UID));
        let target = fixture.root.join("signed-elsewhere.apk");
        std::fs::write(&target, apk_signed_by(KEY_A_CERT)).unwrap();
        let dir = fixture
            .data_app
            .join("~~l==")
            .join(format!("{TEST_PACKAGE}-l=="));
        std::fs::create_dir_all(&dir).unwrap();
        std::os::unix::fs::symlink(&target, dir.join("base.apk")).unwrap();

        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        let reject = verify_package_signature(&config, TEST_UID).unwrap_err();
        assert_eq!(reject, AuthReject::ApkIsSymlink);
        assert_eq!(reject.reason(), "apk_is_symlink");
    }

    #[test]
    fn a_dangling_base_apk_symlink_is_rejected() {
        let fixture = Fixture::new("open-dangling", &packages_line(TEST_PACKAGE, TEST_UID));
        let dir = fixture
            .data_app
            .join("~~g==")
            .join(format!("{TEST_PACKAGE}-g=="));
        std::fs::create_dir_all(&dir).unwrap();
        std::os::unix::fs::symlink(fixture.root.join("absent.apk"), dir.join("base.apk")).unwrap();
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        assert_eq!(
            verify_package_signature(&config, TEST_UID),
            Err(AuthReject::ApkIsSymlink)
        );
    }

    #[test]
    fn a_base_apk_that_is_a_directory_is_rejected() {
        let fixture = Fixture::new("open-dir", &packages_line(TEST_PACKAGE, TEST_UID));
        let apk = fixture
            .data_app
            .join("~~d==")
            .join(format!("{TEST_PACKAGE}-d=="))
            .join("base.apk");
        std::fs::create_dir_all(&apk).unwrap();
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        let reject = verify_package_signature(&config, TEST_UID).unwrap_err();
        assert_eq!(reject, AuthReject::ApkNotRegularFile);
        assert_eq!(reject.reason(), "apk_not_regular_file");
    }

    #[test]
    fn a_base_apk_that_is_a_fifo_is_rejected_without_blocking() {
        use rustix::fs::{CWD, FileType, Mode, mknodat};

        let fixture = Fixture::new("open-fifo", &packages_line(TEST_PACKAGE, TEST_UID));
        let dir = fixture
            .data_app
            .join("~~f==")
            .join(format!("{TEST_PACKAGE}-f=="));
        std::fs::create_dir_all(&dir).unwrap();
        let fifo = dir.join("base.apk");
        mknodat(CWD, &fifo, FileType::Fifo, Mode::RUSR | Mode::WUSR, 0).unwrap();
        assert_eq!(
            find_installed_apks(&fixture.data_app, TEST_PACKAGE).unwrap(),
            vec![fifo]
        );

        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        assert_eq!(
            verify_package_signature(&config, TEST_UID),
            Err(AuthReject::ApkNotRegularFile)
        );
    }

    #[test]
    fn a_regular_file_and_a_symlink_together_are_rejected() {
        let fixture = Fixture::new("open-mixed", &packages_line(TEST_PACKAGE, TEST_UID));
        let real = fixture.install(TEST_PACKAGE, "a1", &apk_signed_by(KEY_A_CERT));
        let dir = fixture
            .data_app
            .join("~~z==")
            .join(format!("{TEST_PACKAGE}-z=="));
        std::fs::create_dir_all(&dir).unwrap();
        std::os::unix::fs::symlink(&real, dir.join("base.apk")).unwrap();
        let config = fixture.config(TEST_UID, pin_for(KEY_A_CERT));
        assert_eq!(
            verify_package_signature(&config, TEST_UID),
            Err(AuthReject::ApkIsSymlink)
        );
    }

    #[test]
    fn the_production_config_uses_the_build_pin_and_system_paths() {
        let config = AuthConfig::from_build(TEST_UID).unwrap();
        assert_eq!(config.app_uid, TEST_UID);
        assert_eq!(Ok(config.pin), CertPin::compiled());
        assert_eq!(config.packages_list, PathBuf::from(PACKAGES_LIST_PATH));
        assert_eq!(config.data_app_dir, PathBuf::from(DATA_APP_DIR));
        assert!(APP_ID_RANGE.contains(&TEST_UID));
    }
}
