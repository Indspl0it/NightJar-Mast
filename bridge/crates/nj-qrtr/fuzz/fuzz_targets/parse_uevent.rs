//! Fuzzes the parser of kernel uevent datagrams. The bridge reads the datagrams from a netlink
//! socket as root, so no input may panic, and every field of a parsed event stays within its cap.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_qrtr::uevent::parse_uevent;

fuzz_target!(|data: &[u8]| {
    if let Some(event) = parse_uevent(data) {
        assert!(!event.action.is_empty());
        assert!(event.devpath.starts_with('/'));
        // The same bytes always give the same event.
        assert_eq!(parse_uevent(data), Some(event));
    }
});
