//! Memory-mapped ring buffer and crash snapshots.
//!
//! This crate holds no `unsafe` code. The memory map and the atomic header store come from
//! `nj_qrtr::mapping`, the one crate of the workspace that may hold `unsafe` code.
//! `bridge/ci/ban-scan.sh` fails on any `unsafe` outside that crate.
//!
//! The ring needs Linux file locks and positioned file I/O, so it exists only on Linux and
//! Android. On other hosts the crate is empty, so the workspace still builds and tests there.
#![deny(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod crash;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod ring;

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-ringbuf");
    }
}
