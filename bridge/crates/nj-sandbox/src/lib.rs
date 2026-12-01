//! Seccomp filter, capability drop and SELinux context report.
//!
//! - [`context`] reads the SELinux context of the bridge and tells whether it is the stock domain
//!   of a known root provider (from the provider table data file) or a custom domain.
//! - [`caps`] drops the Linux capabilities that the bridge never needs, after start-up.
//! - [`seccomp`] keeps the bridge off the network: `socket()` works only for the bridge families.

#![forbid(unsafe_code)]

pub mod caps;
pub mod context;
pub mod seccomp;

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-sandbox");
    }
}
