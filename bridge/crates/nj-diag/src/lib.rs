//! DIAG commands, the outbound IMEI check, mask loader, flood counters and log transports.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod allow;
pub mod cmd;
pub mod flood;
pub mod mask;
pub mod stream;

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-diag");
    }
}
