//! EFS2 client: read, list and stat modem EFS2 items through the DIAG file system subsystem.
//!
//! * [`wire`]: the request encoders and the reply decoders, for read-side messages only.
//! * [`path`]: canonical paths and the read allow-list.
//! * [`client`]: [`Efs2Client`], which reads files, lists directories and stats paths over
//!   an [`Efs2Port`] (in the bridge, the DIAG command channel).
//!
//! This crate never sends a message that changes the modem file system. Writes belong to
//! the guarded writer.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod client;
pub mod path;
pub mod wire;

pub use client::{
    DirEntry, DirListing, Efs2Client, Efs2Error, Efs2Port, Efs2Stats, MAX_DIR_ENTRIES,
    MAX_FILE_LEN, MAX_SCAN_STEPS, PortError, Stat,
};
pub use path::{Efs2Path, PathError};
pub use wire::{EntryType, Op};
