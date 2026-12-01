//! NFLOG reader: turns the netfilter log messages of NightJar's own chains into egress records.
//!
//! The firewall rules of the `nj_*` chains log packets to two netfilter log groups:
//!
//! * [`GROUP_OBSERVE`]: packets that the observation chain logs and allows.
//! * [`GROUP_REJECT`]: app packets that the egress chain rejects.
//!
//! The kernel sends each logged packet as one netlink message ([`netlink`]). The reader asks
//! the kernel to copy only [`HEADER_COPY_RANGE`] bytes of each packet, enough for the IP and
//! transport headers. [`packet`] reads those headers. [`NflogDecoder`] makes one
//! [`nj_core::EgressEvent`] per logged packet: user ID, protocol, destination address and port,
//! packet length and verdict. Payload bytes are never kept. [`NflogNormalizer`] turns the
//! records into `EgressObserved` events for the app.
//!
//! [`NflogTransport`] binds the groups and reads the datagrams from a [`source::NetlinkSource`].
//! This crate opens no socket: the bridge gives the transport the `NETLINK_NETFILTER` socket of
//! its socket crate.

pub mod decoder;
pub mod netlink;
pub mod normalize;
pub mod packet;
pub mod source;

pub use decoder::{DECODER_NAME, NflogDecoder, NflogStats};
pub use normalize::NflogNormalizer;
pub use source::{NetlinkSource, NflogTransport};

/// The log group of observed packets: the group that the observation rules log to.
pub const GROUP_OBSERVE: u16 = crate::rules::NFLOG_GROUP_OBSERVE;

/// The log group of rejected app packets: the group that the app egress rejects log to.
pub const GROUP_REJECT: u16 = crate::rules::NFLOG_GROUP_APP_REJECT;

/// The transport name of the netfilter log socket in the bridge registry. Its frames are
/// whole netlink datagrams.
pub const TRANSPORT_NAME: &str = "nflog";

/// The groups that the reader binds when the profile names none, in this order.
pub const GROUPS: [u16; 2] = [GROUP_OBSERVE, GROUP_REJECT];

/// The two NFLOG groups of Mast. The device profile can name them; the generic groups are the
/// fallback ([`NflogGroups::GENERIC`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NflogGroups {
    /// The group of the observation rules.
    pub observe: u16,
    /// The group of the app egress rejects.
    pub reject: u16,
}

impl NflogGroups {
    /// The generic groups: [`GROUP_OBSERVE`] and [`GROUP_REJECT`].
    pub const GENERIC: Self = Self {
        observe: GROUP_OBSERVE,
        reject: GROUP_REJECT,
    };

    /// The groups the reader binds, in this order.
    pub const fn bound(self) -> [u16; 2] {
        [self.observe, self.reject]
    }

    /// True when `group` is one of the two groups.
    pub const fn contains(self, group: u16) -> bool {
        group == self.observe || group == self.reject
    }
}

impl Default for NflogGroups {
    fn default() -> Self {
        Self::GENERIC
    }
}

/// The bytes of each packet that the kernel copies: the IPv6 header, extension headers and the
/// transport ports fit. Payload bytes after the headers are cut off by the kernel or ignored.
pub const HEADER_COPY_RANGE: u32 = 128;

/// The user ID of a packet whose sending socket the kernel did not know. It is never 0, which
/// is root.
pub const UNKNOWN_UID: u32 = u32::MAX;
