//! The seccomp filter that keeps the bridge off the network.
//!
//! The bridge needs only these socket families:
//!
//! * `AF_UNIX`, for the app socket;
//! * `AF_QIPCRTR`, for QRTR (DIAG, QMI);
//! * `AF_NETLINK` with protocol `NETLINK_KOBJECT_UEVENT` (remote processor events) or
//!   `NETLINK_NETFILTER` (firewall log).
//!
//! The filter makes `socket()` fail with `EPERM` for every other family, so `AF_INET`,
//! `AF_INET6` and `AF_PACKET` are refused, and for `AF_NETLINK` with any other protocol. Every
//! other system call is not changed. [`socket_allowed`] is the same rule as a plain function, for
//! tests and logs.
//!
//! A seccomp filter cannot be removed. It stays on every thread it covers and on every child
//! process that those threads start, also across `exec`. Installing it sets `no_new_privs` on the
//! thread first, which the kernel needs for a filter without `CAP_SYS_ADMIN`.
//!
//! [`install_all_threads`] puts the filter on every thread of the process. [`install_current_thread`]
//! puts it on the calling thread only, and threads that it starts later inherit it. A failure
//! returns [`SeccompError`]; nothing is half applied, because the kernel takes the filter whole
//! or not at all.

/// `AF_UNIX`.
pub const AF_UNIX: u64 = 1;
/// `AF_INET`.
pub const AF_INET: u64 = 2;
/// `AF_INET6`.
pub const AF_INET6: u64 = 10;
/// `AF_NETLINK`.
pub const AF_NETLINK: u64 = 16;
/// `AF_PACKET`.
pub const AF_PACKET: u64 = 17;
/// `AF_QIPCRTR`.
pub const AF_QIPCRTR: u64 = 42;
/// `NETLINK_NETFILTER`, the netlink protocol of the firewall log.
pub const NETLINK_NETFILTER: u64 = 12;
/// `NETLINK_KOBJECT_UEVENT`, the netlink protocol of kernel device events.
pub const NETLINK_KOBJECT_UEVENT: u64 = 15;

/// The socket families that the filter allows.
pub const ALLOWED_FAMILIES: [u64; 3] = [AF_UNIX, AF_QIPCRTR, AF_NETLINK];

/// The netlink protocols that the filter allows.
pub const ALLOWED_NETLINK_PROTOCOLS: [u64; 2] = [NETLINK_NETFILTER, NETLINK_KOBJECT_UEVENT];

/// The error number that a refused `socket()` call returns (`EPERM`).
pub const REFUSED_ERRNO: u32 = 1;

/// True when the filter lets `socket(domain, _, protocol)` through. Only the lower 32 bits of
/// each argument count, as for the kernel (`int` arguments).
pub fn socket_allowed(domain: u64, protocol: u64) -> bool {
    let domain = domain & 0xFFFF_FFFF;
    let protocol = protocol & 0xFFFF_FFFF;
    if !ALLOWED_FAMILIES.contains(&domain) {
        return false;
    }
    domain != AF_NETLINK || ALLOWED_NETLINK_PROTOCOLS.contains(&protocol)
}

/// Why the filter was not installed.
#[derive(Debug, thiserror::Error)]
pub enum SeccompError {
    /// This CPU architecture has no filter (only `aarch64` and `x86_64` have one).
    #[error("no seccomp filter for the architecture {arch}")]
    UnsupportedArch {
        /// The architecture name.
        arch: &'static str,
    },
    /// The host is not Linux or Android.
    #[error("seccomp is not available on this host")]
    UnsupportedHost,
    /// The filter could not be built.
    #[error("cannot build the seccomp filter: {0}")]
    Build(String),
    /// The kernel refused the filter.
    #[error("the kernel refused the seccomp filter: {0}")]
    Install(String),
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod imp {
    use std::collections::BTreeMap;

    use seccompiler::{
        BpfProgram, SeccompAction, SeccompCmpArgLen, SeccompCmpOp, SeccompCondition, SeccompFilter,
        SeccompRule, TargetArch,
    };

    use super::{
        AF_NETLINK, ALLOWED_FAMILIES, ALLOWED_NETLINK_PROTOCOLS, REFUSED_ERRNO, SeccompError,
    };

    /// Index of the `domain` argument of `socket()`.
    const ARG_DOMAIN: u8 = 0;
    /// Index of the `protocol` argument of `socket()`.
    const ARG_PROTOCOL: u8 = 2;

    fn condition(arg: u8, op: SeccompCmpOp, value: u64) -> Result<SeccompCondition, SeccompError> {
        SeccompCondition::new(arg, SeccompCmpArgLen::Dword, op, value)
            .map_err(|err| SeccompError::Build(err.to_string()))
    }

    fn rule(conditions: Vec<SeccompCondition>) -> Result<SeccompRule, SeccompError> {
        SeccompRule::new(conditions).map_err(|err| SeccompError::Build(err.to_string()))
    }

    /// Builds the filter for this architecture. A rule that matches refuses the call; the two
    /// rules are "a family that is not allowed" and "netlink with a protocol that is not
    /// allowed". Every call that matches no rule, and every other system call, is allowed.
    pub(super) fn build() -> Result<BpfProgram, SeccompError> {
        let arch_name = std::env::consts::ARCH;
        let arch = TargetArch::try_from(arch_name)
            .map_err(|_| SeccompError::UnsupportedArch { arch: arch_name })?;

        let other_family = ALLOWED_FAMILIES
            .iter()
            .map(|&family| condition(ARG_DOMAIN, SeccompCmpOp::Ne, family))
            .collect::<Result<Vec<_>, _>>()?;
        let mut other_netlink = vec![condition(ARG_DOMAIN, SeccompCmpOp::Eq, AF_NETLINK)?];
        for &protocol in &ALLOWED_NETLINK_PROTOCOLS {
            other_netlink.push(condition(ARG_PROTOCOL, SeccompCmpOp::Ne, protocol)?);
        }

        // The bridge builds only for 64-bit targets, where the syscall number is already i64.
        let mut rules: BTreeMap<i64, _> = BTreeMap::new();
        rules.insert(
            libc::SYS_socket,
            vec![rule(other_family)?, rule(other_netlink)?],
        );
        let filter = SeccompFilter::new(
            rules,
            SeccompAction::Allow,
            SeccompAction::Errno(REFUSED_ERRNO),
            arch,
        )
        .map_err(|err| SeccompError::Build(err.to_string()))?;
        BpfProgram::try_from(filter).map_err(|err| SeccompError::Build(err.to_string()))
    }

    pub(super) fn install_current_thread() -> Result<(), SeccompError> {
        let program = build()?;
        seccompiler::apply_filter(&program).map_err(|err| SeccompError::Install(err.to_string()))
    }

    pub(super) fn install_all_threads() -> Result<(), SeccompError> {
        let program = build()?;
        seccompiler::apply_filter_all_threads(&program)
            .map_err(|err| SeccompError::Install(err.to_string()))
    }

    pub(super) fn instruction_count() -> Result<usize, SeccompError> {
        build().map(|program| program.len())
    }
}

/// Puts the filter on the calling thread. Threads that it starts later inherit it.
///
/// # Errors
///
/// [`SeccompError`] when the host, the architecture or the kernel does not take the filter.
pub fn install_current_thread() -> Result<(), SeccompError> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        imp::install_current_thread()
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        Err(SeccompError::UnsupportedHost)
    }
}

/// Puts the filter on every thread of the process at once.
///
/// # Errors
///
/// [`SeccompError`] when the host, the architecture or the kernel does not take the filter, for
/// example when another thread has a different filter already.
pub fn install_all_threads() -> Result<(), SeccompError> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        imp::install_all_threads()
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        Err(SeccompError::UnsupportedHost)
    }
}

/// The number of BPF instructions of the filter for this architecture, without installing it.
///
/// # Errors
///
/// [`SeccompError`] when the filter cannot be built here.
pub fn instruction_count() -> Result<usize, SeccompError> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        imp::instruction_count()
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        Err(SeccompError::UnsupportedHost)
    }
}

/// One line for the bridge log: the allowed socket families and protocols.
pub fn describe() -> String {
    "seccomp: socket() allowed for AF_UNIX, AF_QIPCRTR and AF_NETLINK \
     (NETLINK_NETFILTER, NETLINK_KOBJECT_UEVENT) only; every other family gets EPERM"
        .to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_rule_allows_only_the_bridge_families() {
        assert!(socket_allowed(AF_UNIX, 0));
        assert!(socket_allowed(AF_QIPCRTR, 0));
        assert!(socket_allowed(AF_NETLINK, NETLINK_KOBJECT_UEVENT));
        assert!(socket_allowed(AF_NETLINK, NETLINK_NETFILTER));
        assert!(!socket_allowed(AF_NETLINK, 0));
        assert!(!socket_allowed(AF_INET, 0));
        assert!(!socket_allowed(AF_INET6, 0));
        assert!(!socket_allowed(AF_PACKET, 0));
        assert!(!socket_allowed(0, 0));
        assert!(!socket_allowed(u64::MAX, 0));
    }

    #[test]
    fn only_the_lower_32_bits_count() {
        assert!(socket_allowed(AF_UNIX | 0x1_0000_0000, 0));
        assert!(!socket_allowed(AF_INET | 0x1_0000_0000, 0));
        assert!(socket_allowed(
            AF_NETLINK,
            NETLINK_NETFILTER | 0x1_0000_0000
        ));
    }

    #[cfg(all(
        any(target_os = "linux", target_os = "android"),
        any(target_arch = "x86_64", target_arch = "aarch64")
    ))]
    #[test]
    fn the_filter_builds_on_this_architecture() -> Result<(), SeccompError> {
        let count = instruction_count()?;
        assert!(count > 0);
        Ok(())
    }
}
