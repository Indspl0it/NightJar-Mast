//! The kill switch keys that a property listing yields.

use nj_exec::{HOOK_KILL_SWITCH_PREFIX, hook_kill_switch_keys, mast_prop_keys};

fn names(output: &[u8]) -> Vec<String> {
    hook_kill_switch_keys(output)
        .iter()
        .map(|key| key.as_str().to_owned())
        .collect()
}

#[test]
fn only_set_keys_under_the_prefix_are_kept_once_each() {
    let listing = b"[a.b]: [1]\n\
[persist.nightjar.mast.hook.disabled]: [1]\n\
[persist.nightjar.mast.hook.off]: []\n\
[persist.nightjar.mast.hook.off.sms]: [1]\n\
[persist.nightjar.mast.hook.off.sms]: [1]\n\
[persist.nightjar.mast.hookx.off]: [1]\n\
[persist.nightjar.mast.hook.off.Bad]: [1]\n\
garbage line\n";
    assert_eq!(
        names(listing),
        [
            "persist.nightjar.mast.hook.disabled",
            "persist.nightjar.mast.hook.off.sms"
        ]
    );
    assert!(HOOK_KILL_SWITCH_PREFIX.ends_with('.'));
}

#[test]
fn bad_bytes_and_empty_output_give_no_key() {
    assert!(names(b"").is_empty());
    assert!(names(&[0xff, 0xfe, b'\n', 0x00]).is_empty());
}

#[test]
fn the_list_is_capped() {
    let mut listing = String::new();
    for index in 0..400 {
        listing.push_str(&format!("[persist.nightjar.mast.hook.off.h{index}]: [1]\n"));
    }
    assert_eq!(names(listing.as_bytes()).len(), 256);
}

#[test]
fn every_set_mast_key_is_kept_and_other_nightjar_apps_are_left_out() {
    let listing = b"[persist.nightjar.mast.hook.disabled]: [1]
[persist.nightjar.mast.other]: [x]
[persist.nightjar.mast.cleared]: []
[persist.nightjar.hook.off]: [1]
[persist.nightjar.sms.mode]: [1]
[persist.nightjar.mastx.v]: [1]
";
    let keys: Vec<String> = mast_prop_keys(listing)
        .iter()
        .map(|key| key.as_str().to_owned())
        .collect();
    assert_eq!(
        keys,
        [
            "persist.nightjar.mast.hook.disabled",
            "persist.nightjar.mast.other"
        ]
    );
}
