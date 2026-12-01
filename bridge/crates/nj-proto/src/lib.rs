//! Prost code generated from the contract protobuf files.
//!
//! All types of the package `nightjar.contract.v1` live in [`v1`]. They cover the normalized event
//! model (`NormalizedEvent` and its body types) and the IPC protocol (`Frame` and the messages
//! that it carries). The `contract` module owns the schema. Do not edit generated code. Change
//! the protobuf files instead.
//!
//! Prost drops unknown fields when it decodes a message. A re-encoded message loses fields that a newer
//! peer added. The bridge must never decode an app-sent message and send it on while it expects unknown
//! fields to survive.
//!
//! This crate only holds data types and their encoding. It opens no socket and runs no command.

/// Package `nightjar.contract.v1`.
pub mod v1 {
    // The generated code is not ours to lint. The strict bridge lints still apply to all
    // handwritten code in this crate.
    #![allow(
        clippy::all,
        clippy::pedantic,
        clippy::unwrap_used,
        clippy::expect_used,
        clippy::panic,
        clippy::indexing_slicing,
        clippy::arithmetic_side_effects,
        clippy::disallowed_types,
        clippy::disallowed_methods,
        missing_docs,
        unused_qualifications
    )]
    include!(concat!(env!("OUT_DIR"), "/nightjar.contract.v1.rs"));
}

#[cfg(test)]
mod tests;
