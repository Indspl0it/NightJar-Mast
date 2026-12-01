//! The process-wide refusal counter of the outbound DIAG check.
//!
//! These tests live in their own test binary: every refusing test in another binary would move
//! the counter while these tests read it. The lock keeps the two tests here from overlapping.

use std::sync::{Mutex, PoisonError};

use nj_diag::allow::{self, IMEI_NV_ITEM, NV_WRITE, SUBSYS_FS, allows, refused_requests};

static COUNTER: Mutex<()> = Mutex::new(());

#[test]
fn every_refusal_is_counted_globally() {
    let _guard = COUNTER.lock().unwrap_or_else(PoisonError::into_inner);
    let item = IMEI_NV_ITEM.to_le_bytes();
    let [low, high] = item;
    for request in [
        &[][..],
        &[0x73, 0x00][..],
        &[NV_WRITE, low, high][..],
        &[0x4B, SUBSYS_FS][..],
    ] {
        let before = refused_requests();
        assert!(allow::check(request).is_err());
        assert!(refused_requests() > before, "{request:02X?}");
    }
}

#[test]
fn allows_does_not_count() {
    let _guard = COUNTER.lock().unwrap_or_else(PoisonError::into_inner);
    let before = refused_requests();
    assert!(!allows(&[]));
    assert!(allows(&[0x00]));
    assert_eq!(refused_requests(), before);
}
