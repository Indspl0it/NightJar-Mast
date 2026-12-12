//! Profile cache.
//!
//! A device profile reaches the bridge only inside a `Configure` message. The bridge never reads
//! app storage. The peer UID and the app certificate are checked when the app connects, and
//! [`ProfileCache::configure`] handles the message:
//!
//! 1. It checks the app UID, the certificate pin and the shape of the database digests.
//! 2. It checks that the profile is not empty and not larger than [`parse::MAX_PROFILE_BYTES`].
//!    A refused message leaves the previous profile active.
//! 3. It parses the profile ([`parse::parse_verified`]). Unknown fields are ignored. A missing
//!    required field or a bad value gives the generic profile with writes disabled.
//! 4. It writes `profile/active.json` and `profile/app.json`, each with an atomic rename
//!    ([`store::ProfileStore`]), and makes the profile active.
//!
//! At boot, [`ProfileCache::boot`] reads the cache and parses the stored profile again.
//!
//! [`research::check_research_import`] is the pure rule for a profile that the user imported in
//! research mode: it is refused when `nv_allowlist` or `backup_partitions` is not empty, and it
//! never enables writes.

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

pub use cache::{BootOutcome, ConfigureOutcome, ProfileCache};
pub use error::ProfileError;
pub use model::{
    ActiveProfile, KNOWN_REQUESTS, Origin, Profile, ProviderRowRecipe, RECIPE_ITEM_PREFIX,
    REQUEST_NAS_SUBSCRIPTION_BIND,
};
pub use parse::MAX_PROFILE_BYTES;
pub use store::{AppBinding, ProfileStore};
