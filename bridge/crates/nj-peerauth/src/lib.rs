//! Peer UID check through SO_PEERCRED and APK signing certificate check.
//!
//! The bridge accepts one client: the NightJar app. A connecting peer must pass two checks
//! before the bridge reads a single byte from it:
//!
//! 1. The `SO_PEERCRED` UID of the socket must equal the app UID that the bridge got at start.
//! 2. The package that owns that UID (from `/data/system/packages.list`) must have an installed
//!    APK whose APK Signing Block (scheme v2, v3 or v3.1) names only the pinned signing
//!    certificate. The pin is compiled into the bridge from the `NJ_CERT_SHA256` build variable.
//!
//! If a check fails, the socket is closed and the caller receives an [`AuthReject`] that it
//! reports as [`AuthReject::HEALTH_CODE`].
//!
//! All file data is untrusted input. The parsers never panic, check every length field against
//! the remaining buffer and against a hard cap, and allocate only after these checks.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod apk;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod auth;
mod digest;
pub mod locate;
pub mod packages;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod peer;
pub mod pin;

pub use apk::{ApkError, SignatureScheme, SignerCertificate, apk_signer_certificates};
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use auth::{
    APP_PACKAGE, AuthConfig, AuthReject, AuthorizedPeer, SharedUid, authenticate, authorize_uid,
    verify_package_signature,
};
pub use digest::certificate_sha256;
pub use packages::PackageError;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use peer::{PeerCred, check_peer_uid, peer_credentials};
pub use pin::{CertPin, PinError};

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-peerauth");
    }
}
