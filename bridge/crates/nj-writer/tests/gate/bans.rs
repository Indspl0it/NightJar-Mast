//! The one compiled-in ban: the IMEI NV item. It is refused with REFUSED_NEVER_TOUCH by the gate,
//! in every spelling of its path, also when every other check passes. Nothing else is banned by
//! the gate.

use nj_profile::ActiveProfile;
use nj_proto::v1::write_result::Status;
use nj_writer::bans::{Ban, check_path};
use nj_writer::gate::check;

use crate::support::{TestResult, ctx, efs_write, profile};

/// Checks the ban directly and through the gate.
fn assert_banned(path: &str, ban: Ban) -> TestResult {
    let active = profile()?;
    assert_eq!(check_path(path), Some(ban), "{path:?}");
    let request = efs_write(path, &[1]);
    let refusal = check(&request, &ctx(&active))
        .err()
        .ok_or("a banned path passed the gate")?;
    assert_eq!(refusal.status, Status::RefusedNeverTouch, "{path:?}");
    assert_eq!(refusal.ban, Some(ban), "{path:?}");
    Ok(())
}

#[test]
fn imei_nv_item_is_banned_in_every_spelling() -> TestResult {
    for path in [
        "/nv/num/550",
        "/nv/num/550_0",
        "/nv/num/550_1",
        "/nv/num/0550",
        "/nvm/num/550",
        "/nvm/context1/550",
        "/nvm/context2/550_1",
        "/nv/num/550/x",
    ] {
        assert_banned(path, Ban::ImeiNv)?;
    }
    Ok(())
}

#[test]
fn other_numbered_items_are_not_banned() {
    for path in [
        "/nv/num",
        "/nv/num/5500",
        "/nv/num/55",
        "/nv/num/5153",
        "/nv/num/1943",
        "/nvm/num/01943",
        "/nv/num/0",
        "/nv/num/6828",
        "/nvm/context1/6828_1",
        "/nv/numx/550",
        "/nvmx/550",
    ] {
        assert_eq!(check_path(path), None, "{path:?}");
    }
}

#[test]
fn rf_calibration_mcfg_and_system_paths_are_not_banned() {
    for path in [
        "/nv/item_files/rfnv",
        "/nv/item_files/rfnv/00020000",
        "/nv/item_files/mcfg/mcfg_autoselect_by_uim",
        "/mcfg/sw/generic",
        "/sys/class/remoteproc/remoteproc0/coredump",
        "/sys/kernel/debug/remoteproc/remoteproc0/crash",
        "/d/remoteproc/remoteproc0/crash",
    ] {
        assert_eq!(check_path(path), None, "{path:?}");
    }
}

#[test]
fn non_canonical_spellings_are_banned() -> TestResult {
    for path in [
        "/sys/kernel//debug/x",
        "/nv/item_files/../num/550",
        "/nv/num/./550",
        "/nv/num/550/",
        "nv/num/550",
        "/nv/num/550\0",
        "",
        "/",
    ] {
        assert_banned(path, Ban::NonCanonicalPath)?;
    }
    Ok(())
}

#[test]
fn the_ban_comes_before_the_allow_list_check() -> TestResult {
    // The generic profile allows nothing. The gate still refuses the IMEI path with the ban, not
    // with the allow-list, so the reason is clear.
    let generic = ActiveProfile::no_profile(Vec::new());
    let request = efs_write("/nv/num/550", &[1]);
    let refusal = check(&request, &ctx(&generic))
        .err()
        .ok_or("the IMEI path passed the gate")?;
    assert_eq!(refusal.status, Status::RefusedNeverTouch);
    assert_eq!(refusal.ban, Some(Ban::ImeiNv));
    Ok(())
}
