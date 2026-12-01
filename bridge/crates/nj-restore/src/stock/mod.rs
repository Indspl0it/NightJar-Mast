//! The first-launch stock snapshot and the restore planner.
//!
//! - [`model`]: the snapshot record and its JSON file text.
//! - [`store`]: the `stock/` folder: atomic generations, the salt, bounds.
//! - [`hmac`]: SHA-256, HMAC-SHA256 and the SIM key.
//! - [`notes`]: the SIM key and firmware build of each journal entry, which the log does not hold.
//! - [`service`]: what the bridge does for the snapshot frames and for each write.
//! - [`plan`]: the pure restore planner that every restore path runs.

pub mod hmac;
pub mod model;
pub mod notes;
pub mod plan;
pub mod service;
pub mod store;
