//! `packages.list` parser and installed APK lookup.

mod common;

use common::{
    Fixture, KEY_A_CERT, TEST_PACKAGE, TEST_UID, apk_signed_by, fresh_dir, packages_line,
};
use nj_peerauth::PackageError;
use nj_peerauth::locate::find_installed_apks;
use nj_peerauth::packages::{
    MAX_PACKAGES_LIST_LEN, PackageEntry, parse_packages_list, read_packages_list,
    resolve_single_package,
};

const LIST: &str = "\
com.example.clock 10101 0 /data/user/0/com.example.clock default:targetSdkVersion=34 3003 0 7
dev.nightjar.mast 10234 0 /data/user/0/dev.nightjar.mast default:privapp:targetSdkVersion=34 3003,3002 0 42
com.example.shared.one 10300 0 /data/user/0/com.example.shared.one platform:targetSdkVersion=34 none 0 1
com.example.shared.two 10300 0 /data/user/0/com.example.shared.two platform:targetSdkVersion=34 none 0 1
";

#[test]
fn lines_are_parsed_into_name_and_uid() {
    let entries = parse_packages_list(LIST);
    assert_eq!(entries.len(), 4);
    assert_eq!(
        entries[1],
        PackageEntry {
            name: "dev.nightjar.mast".to_owned(),
            uid: 10_234
        }
    );
}

#[test]
fn malformed_lines_are_skipped() {
    let text = "\n\
        only.one.field\n\
        bad.uid notanumber 0 /x\n\
        ../escape 10234 0 /x\n\
        dev.nightjar.mast 10234 0 /data/user/0/dev.nightjar.mast\n";
    let entries = parse_packages_list(text);
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].name, "dev.nightjar.mast");
}

#[test]
fn the_package_of_a_uid_is_resolved() {
    assert_eq!(
        resolve_single_package(LIST, 10_234),
        Ok("dev.nightjar.mast".to_owned())
    );
}

#[test]
fn a_uid_in_a_secondary_user_resolves_through_its_app_id() {
    assert_eq!(
        resolve_single_package(LIST, 1_010_234),
        Ok("dev.nightjar.mast".to_owned())
    );
}

#[test]
fn an_unknown_uid_is_not_found() {
    assert_eq!(
        resolve_single_package(LIST, 10_999),
        Err(PackageError::NotFound)
    );
}

#[test]
fn a_shared_uid_is_rejected() {
    assert_eq!(
        resolve_single_package(LIST, 10_300),
        Err(PackageError::SharedUid(2))
    );
}

#[test]
fn the_package_list_file_is_read() {
    let fixture = Fixture::new("read-list", &packages_line(TEST_PACKAGE, TEST_UID));
    let text = read_packages_list(&fixture.packages_list).unwrap();
    assert_eq!(
        resolve_single_package(&text, TEST_UID),
        Ok(TEST_PACKAGE.to_owned())
    );
}

#[test]
fn a_package_list_above_the_size_cap_is_rejected() {
    let dir = fresh_dir("big-list");
    let path = dir.join("packages.list");
    let len = usize::try_from(MAX_PACKAGES_LIST_LEN.checked_add(1).unwrap()).unwrap();
    std::fs::write(&path, vec![b'a'; len]).unwrap();
    assert_eq!(read_packages_list(&path), Err(PackageError::TooLarge));
}

#[test]
fn a_missing_package_list_is_an_io_error() {
    let dir = fresh_dir("missing-list");
    assert_eq!(
        read_packages_list(&dir.join("packages.list")),
        Err(PackageError::Io(std::io::ErrorKind::NotFound))
    );
}

#[test]
fn installed_apks_are_found_in_the_current_layout() {
    let fixture = Fixture::new("locate-new", "");
    let apk = fixture.install(TEST_PACKAGE, "abc", &apk_signed_by(KEY_A_CERT));
    fixture.install("dev.nightjar.mastx", "zzz", &apk_signed_by(KEY_A_CERT));
    let found = find_installed_apks(&fixture.data_app, TEST_PACKAGE).unwrap();
    assert_eq!(found, vec![apk]);
}

#[test]
fn installed_apks_are_found_in_the_legacy_layout() {
    let fixture = Fixture::new("locate-legacy", "");
    let dir = fixture.data_app.join(format!("{TEST_PACKAGE}-1"));
    std::fs::create_dir_all(&dir).unwrap();
    let apk = dir.join("base.apk");
    std::fs::write(&apk, apk_signed_by(KEY_A_CERT)).unwrap();
    let found = find_installed_apks(&fixture.data_app, TEST_PACKAGE).unwrap();
    assert_eq!(found, vec![apk]);
}

#[test]
fn an_install_dir_without_base_apk_gives_nothing() {
    let fixture = Fixture::new("locate-empty", "");
    std::fs::create_dir_all(
        fixture
            .data_app
            .join("~~r==")
            .join(format!("{TEST_PACKAGE}-r==")),
    )
    .unwrap();
    assert!(
        find_installed_apks(&fixture.data_app, TEST_PACKAGE)
            .unwrap()
            .is_empty()
    );
}

#[test]
fn an_invalid_package_name_finds_nothing() {
    let fixture = Fixture::new("locate-invalid", "");
    fixture.install(TEST_PACKAGE, "abc", &apk_signed_by(KEY_A_CERT));
    assert!(
        find_installed_apks(&fixture.data_app, "../app")
            .unwrap()
            .is_empty()
    );
}

// Edge cases: empty, duplicate, CRLF, overflow, non-text, symlinks and files.

#[test]
fn an_empty_package_list_finds_nothing() {
    assert_eq!(
        resolve_single_package("", TEST_UID),
        Err(PackageError::NotFound)
    );
}

#[test]
fn a_package_listed_twice_is_one_package() {
    let list = format!(
        "{}{}",
        packages_line(TEST_PACKAGE, TEST_UID),
        packages_line(TEST_PACKAGE, TEST_UID)
    );
    assert_eq!(
        resolve_single_package(&list, TEST_UID),
        Ok(TEST_PACKAGE.to_owned())
    );
}

#[test]
fn crlf_line_endings_and_tabs_are_accepted() {
    let list = "dev.nightjar.mast\t10234 0 /data/user/0/dev.nightjar.mast\r\n";
    assert_eq!(
        resolve_single_package(list, TEST_UID),
        Ok(TEST_PACKAGE.to_owned())
    );
}

#[test]
fn a_uid_that_overflows_u32_is_skipped() {
    let list = "dev.nightjar.mast 4294977530 0 /data/user/0/dev.nightjar.mast\n";
    assert!(parse_packages_list(list).is_empty());
}

#[test]
fn a_negative_uid_is_skipped() {
    let list = "dev.nightjar.mast -10234 0 /data/user/0/dev.nightjar.mast\n";
    assert!(parse_packages_list(list).is_empty());
}

#[test]
fn a_package_list_at_the_size_cap_is_read() {
    let dir = fresh_dir("cap-list");
    let path = dir.join("packages.list");
    let len = usize::try_from(MAX_PACKAGES_LIST_LEN).unwrap();
    std::fs::write(&path, vec![b'\n'; len]).unwrap();
    assert_eq!(read_packages_list(&path).unwrap().len(), len);
}

#[test]
fn a_package_list_that_is_not_text_is_rejected() {
    let dir = fresh_dir("binary-list");
    let path = dir.join("packages.list");
    std::fs::write(&path, [0xff, 0xfe, 0x00, 0x80]).unwrap();
    assert_eq!(read_packages_list(&path), Err(PackageError::NotText));
}

#[test]
fn a_missing_install_root_is_an_io_error() {
    let dir = fresh_dir("no-root");
    let err = find_installed_apks(&dir.join("absent"), TEST_PACKAGE).unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::NotFound);
}

#[test]
fn files_named_like_install_dirs_are_ignored() {
    let fixture = Fixture::new("locate-file", "");
    std::fs::write(fixture.data_app.join(format!("{TEST_PACKAGE}-file")), b"x").unwrap();
    std::fs::write(fixture.data_app.join("~~file=="), b"x").unwrap();
    assert!(
        find_installed_apks(&fixture.data_app, TEST_PACKAGE)
            .unwrap()
            .is_empty()
    );
}

#[test]
fn a_base_apk_that_is_a_directory_is_returned_for_the_open_check() {
    // The lookup returns paths only. The open check rejects anything that is not a regular
    // file (see the authentication tests).
    let fixture = Fixture::new("locate-dir-apk", "");
    let apk = fixture
        .data_app
        .join("~~d==")
        .join(format!("{TEST_PACKAGE}-d=="))
        .join("base.apk");
    std::fs::create_dir_all(&apk).unwrap();
    assert_eq!(
        find_installed_apks(&fixture.data_app, TEST_PACKAGE).unwrap(),
        vec![apk]
    );
}

#[cfg(unix)]
#[test]
fn a_symlinked_base_apk_is_returned_for_the_open_check() {
    let fixture = Fixture::new("locate-symlink", "");
    let target = fixture.root.join("elsewhere.apk");
    std::fs::write(&target, apk_signed_by(KEY_A_CERT)).unwrap();
    let dir = fixture
        .data_app
        .join("~~l==")
        .join(format!("{TEST_PACKAGE}-l=="));
    std::fs::create_dir_all(&dir).unwrap();
    let link = dir.join("base.apk");
    std::os::unix::fs::symlink(&target, &link).unwrap();
    assert_eq!(
        find_installed_apks(&fixture.data_app, TEST_PACKAGE).unwrap(),
        vec![link]
    );
}

#[cfg(unix)]
#[test]
fn dangling_entries_are_skipped_and_the_scan_goes_on() {
    let fixture = Fixture::new("locate-dangling", "");
    let gone = fixture.root.join("removed-during-scan");
    std::os::unix::fs::symlink(&gone, fixture.data_app.join("~~gone==")).unwrap();
    std::os::unix::fs::symlink(
        &gone,
        fixture.data_app.join(format!("{TEST_PACKAGE}-gone==")),
    )
    .unwrap();
    let apk = fixture.install(TEST_PACKAGE, "ok", &apk_signed_by(KEY_A_CERT));
    assert_eq!(
        find_installed_apks(&fixture.data_app, TEST_PACKAGE).unwrap(),
        vec![apk]
    );
}

#[test]
fn a_malformed_line_with_the_wanted_uid_is_ambiguous() {
    let list = format!(
        "{}bad/name 10234 0 /data/user/0/bad\n",
        packages_line(TEST_PACKAGE, TEST_UID)
    );
    assert_eq!(
        resolve_single_package(&list, TEST_UID),
        Err(PackageError::MalformedMatch)
    );
}

#[test]
fn a_malformed_line_with_another_uid_is_skipped() {
    let list = format!(
        "{}bad/name 10999 0 /data/user/0/bad\n",
        packages_line(TEST_PACKAGE, TEST_UID)
    );
    assert_eq!(
        resolve_single_package(&list, TEST_UID),
        Ok(TEST_PACKAGE.to_owned())
    );
}

#[test]
fn a_malformed_line_in_a_second_user_with_the_wanted_app_id_is_ambiguous() {
    let list = format!(
        "{}bad..name 1010234 0 /data/user/10/bad\n",
        packages_line(TEST_PACKAGE, TEST_UID)
    );
    assert_eq!(
        resolve_single_package(&list, TEST_UID),
        Err(PackageError::MalformedMatch)
    );
}

#[cfg(unix)]
#[test]
fn a_symlinked_install_dir_is_ignored() {
    let fixture = Fixture::new("locate-symlink-dir", "");
    let real = fixture.root.join("real-install");
    std::fs::create_dir_all(&real).unwrap();
    std::fs::write(real.join("base.apk"), apk_signed_by(KEY_A_CERT)).unwrap();
    let link = fixture.data_app.join(format!("{TEST_PACKAGE}-s=="));
    std::os::unix::fs::symlink(&real, link).unwrap();
    assert!(
        find_installed_apks(&fixture.data_app, TEST_PACKAGE)
            .unwrap()
            .is_empty()
    );
}
