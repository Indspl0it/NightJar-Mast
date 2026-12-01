//! Decoder for the 0x9E metadata log header.
//!
//! The modem sends its over-the-air logs encrypted, as DIAG `0x9E` frames. Only the 32-byte
//! header is plaintext: subscription, sequence number, length, log code and modem timestamp.
//! [`MetaDecoder`] turns each frame into a `MetaRecord` and keeps only that header unless
//! research mode asks for the ciphertext. It also reports skips in the sequence numbers per
//! subscription as `MetaGapRecord`s. A skip is not frame loss: see [`gap`].
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod decoder;
pub mod gap;
pub mod header;

pub use decoder::{MetaDecoder, MetaStats};
pub use gap::{GapTracker, Step};
