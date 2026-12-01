//! The seccomp filter on a real kernel: a thread with the filter cannot open a network socket,
//! and the bridge socket families still open.
//!
//! Each test installs the filter on a new thread only, so the test runner and the other tests
//! keep running without it. Runs on Linux and Android, on `x86_64` and `aarch64`.

#![cfg(all(
    any(target_os = "linux", target_os = "android"),
    any(target_arch = "x86_64", target_arch = "aarch64")
))]

use nj_sandbox::seccomp::{
    AF_INET, AF_INET6, AF_NETLINK, AF_PACKET, AF_QIPCRTR, AF_UNIX, NETLINK_KOBJECT_UEVENT,
    NETLINK_NETFILTER, install_current_thread, socket_allowed,
};

/// `NETLINK_ROUTE`: a netlink protocol that the bridge never uses.
const NETLINK_ROUTE: u64 = 0;

/// What one `socket()` call gave.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Outcome {
    /// The socket opened (and was closed again).
    Opened,
    /// The call failed with this error number.
    Failed(i32),
}

fn try_socket(domain: u64, kind: i32, protocol: u64) -> Outcome {
    let (Ok(domain), Ok(protocol)) = (i32::try_from(domain), i32::try_from(protocol)) else {
        return Outcome::Failed(libc::EINVAL);
    };
    // SAFETY: `socket` takes plain integers and returns a new descriptor or -1. The descriptor is
    // owned here only and closed at once below.
    let fd = unsafe { libc::socket(domain, kind | libc::SOCK_CLOEXEC, protocol) };
    if fd < 0 {
        return Outcome::Failed(std::io::Error::last_os_error().raw_os_error().unwrap_or(0));
    }
    // SAFETY: `fd` is a valid descriptor that this function opened and nothing else uses.
    unsafe { libc::close(fd) };
    Outcome::Opened
}

/// Runs `body` on a new thread that has the filter installed.
fn with_filter<T: Send + 'static>(body: fn() -> T) -> Result<T, String> {
    std::thread::spawn(move || {
        install_current_thread().map_err(|err| err.to_string())?;
        Ok(body())
    })
    .join()
    .map_err(|_| "the filtered thread panicked".to_owned())?
}

#[test]
fn network_families_get_eperm_under_the_filter() -> Result<(), String> {
    let outcomes = with_filter(|| {
        [
            try_socket(AF_INET, libc::SOCK_STREAM, 0),
            try_socket(AF_INET, libc::SOCK_DGRAM, 0),
            try_socket(AF_INET6, libc::SOCK_STREAM, 0),
            try_socket(AF_INET6, libc::SOCK_DGRAM, 0),
            try_socket(AF_PACKET, libc::SOCK_RAW, 0),
            try_socket(AF_NETLINK, libc::SOCK_RAW, NETLINK_ROUTE),
        ]
    })?;
    for outcome in outcomes {
        assert_eq!(outcome, Outcome::Failed(libc::EPERM));
    }
    Ok(())
}

#[test]
fn bridge_families_are_not_refused_by_the_filter() -> Result<(), String> {
    let outcomes = with_filter(|| {
        [
            try_socket(AF_UNIX, libc::SOCK_STREAM, 0),
            try_socket(AF_NETLINK, libc::SOCK_RAW, NETLINK_KOBJECT_UEVENT),
            try_socket(AF_NETLINK, libc::SOCK_RAW, NETLINK_NETFILTER),
            try_socket(AF_QIPCRTR, libc::SOCK_DGRAM, 0),
        ]
    })?;
    let [unix, uevent, netfilter, qrtr] = outcomes;
    assert_eq!(unix, Outcome::Opened);
    // The kernel may still refuse these for its own reasons (no permission for a non-root test
    // user, no QRTR module on a host), but never with the filter's EPERM where the kernel would
    // allow the call: compare with the same call on a thread without the filter.
    for (filtered, unfiltered) in [
        (
            uevent,
            try_socket(AF_NETLINK, libc::SOCK_RAW, NETLINK_KOBJECT_UEVENT),
        ),
        (
            netfilter,
            try_socket(AF_NETLINK, libc::SOCK_RAW, NETLINK_NETFILTER),
        ),
        (qrtr, try_socket(AF_QIPCRTR, libc::SOCK_DGRAM, 0)),
    ] {
        assert_eq!(filtered, unfiltered);
    }
    Ok(())
}

#[test]
fn a_thread_without_the_filter_is_not_changed() {
    // The filter is per thread here: this test thread never installed it.
    assert_ne!(
        try_socket(AF_INET, libc::SOCK_DGRAM, 0),
        Outcome::Failed(libc::EPERM)
    );
    assert!(!socket_allowed(AF_INET, 0));
}
