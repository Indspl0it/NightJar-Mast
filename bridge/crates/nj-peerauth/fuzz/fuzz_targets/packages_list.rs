//! Fuzzes the package list parser and the UID-to-package resolution.
//!
//! Input layout: bytes 0 to 3 are the peer UID (little-endian), the rest is the package list
//! text. Bytes that are not UTF-8 are replaced, as a list that is not valid text must still
//! parse safely. No input may panic, a parsed entry must always have a valid package name, and
//! a resolved package must be the only valid name with the app ID of the UID.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_peerauth::packages::{
    MAX_PACKAGE_NAME_LEN, app_id, is_valid_package_name, parse_line, parse_packages_list,
    resolve_single_package,
};

fuzz_target!(|data: &[u8]| {
    let Some((uid_bytes, text_bytes)) = data.split_first_chunk::<4>() else {
        return;
    };
    let uid = u32::from_le_bytes(*uid_bytes);
    let text = String::from_utf8_lossy(text_bytes);

    let entries = parse_packages_list(&text);
    assert!(entries.len() <= text.lines().count());
    for entry in &entries {
        assert!(is_valid_package_name(&entry.name));
        assert!(entry.name.len() <= MAX_PACKAGE_NAME_LEN);
    }
    for line in text.lines() {
        if let Some(entry) = parse_line(line) {
            assert!(line.contains(entry.name.as_str()));
        }
    }

    if let Ok(name) = resolve_single_package(&text, uid) {
        assert!(is_valid_package_name(&name));
        let wanted = app_id(uid);
        let mut matching: Vec<&str> = entries
            .iter()
            .filter(|entry| app_id(entry.uid) == wanted)
            .map(|entry| entry.name.as_str())
            .collect();
        matching.sort_unstable();
        matching.dedup();
        assert_eq!(matching, vec![name.as_str()]);
    }
});
