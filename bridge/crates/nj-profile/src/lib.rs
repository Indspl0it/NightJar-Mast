//! Signed profile cache and signature check.
//!
//! A device profile reaches the bridge only inside a `Configure` message. The bridge never reads
//! app storage. [`ProfileCache::configure`] handles the message:
//!
//! 1. It checks the app UID, the certificate pin and the shape of the database digests.
//! 2. It checks the Ed25519 signature with the compiled-in data signing key
//!    ([`verify::DATA_SIGNING_PUBLIC_KEY`]) before it parses the profile. An unsigned profile or
//!    a bad signature is refused, and the previous profile stays active.
//! 3. It parses the profile ([`parse::parse_verified`]). Unknown fields are ignored. A missing
//!    required field or a bad value gives the generic profile with writes disabled.
//! 4. It writes `profile/active.json`, `profile/active.json.sig` and `profile/app.json`, each
//!    with an atomic rename ([`store::ProfileStore`]), and makes the profile active.
//!
//! At boot, [`ProfileCache::boot`] reads the cache and checks the signature again.
//!
//! There is no unsigned entry point. [`research::check_research_import`] is the pure rule for a
//! profile that the user imported in research mode: it is refused when `nv_allowlist` or
//! `backup_partitions` is not empty, and it never enables writes.

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::panic,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]

pub mod cache;
pub mod error;
pub mod model;
pub mod parse;
pub mod research;
pub mod store;
pub mod verify;

pub use cache::{BootOutcome, ConfigureOutcome, ProfileCache};
pub use error::ProfileError;
pub use model::{
    ActiveProfile, GENERIC_NFLOG_GROUPS, KNOWN_REQUESTS, NflogGroups, Origin, Profile,
    ProviderRowRecipe, RECIPE_ITEM_PREFIX, REQUEST_NAS_SUBSCRIPTION_BIND,
};
pub use store::{AppBinding, ProfileStore};
pub use verify::{DATA_SIGNING_PUBLIC_KEY, MAX_PROFILE_BYTES, ProfileVerifier};
