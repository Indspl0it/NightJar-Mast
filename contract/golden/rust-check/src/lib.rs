//! Prost types for the contract schema, used only by the golden round-trip test.

/// Package `nightjar.contract.v1`.
pub mod v1 {
    #![allow(clippy::all, clippy::pedantic)]
    include!(concat!(env!("OUT_DIR"), "/nightjar.contract.v1.rs"));
}
