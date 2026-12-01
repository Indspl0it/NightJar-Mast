//! AF_QIPCRTR transport and name service.
//!
//! - [`control`]: codec for QRTR control packets, commands 2 to 11.
//! - [`lookup()`]: one-shot service lookup through the name service.
//! - [`Watcher`]: a persistent lookup on its own thread that tracks servers that appear and
//!   leave, for example across a modem restart.
//! - [`QrtrTransport`]: a [`nj_core::Transport`] to one server.
//! - [`map_drift`]: compares profile hints with the discovered map. Discovery always wins.
//! - [`mapping`]: the memory map and the atomic store that the ring buffer file needs, behind
//!   safe functions, so that the ring buffer crate holds no `unsafe` code.
//! - `props::system_property`: reads one live Android system property (Android only). It is
//!   here because this is the crate that holds the bridge's libc calls.
//!
//! The real socket ([`QrtrSocket`]) exists on Linux and Android only. Everything else works
//! through the [`DatagramSocket`] trait, so tests run with an in-memory socket.
//!
//! The crate opens only `AF_QIPCRTR` sockets and, in [`netlink`], one `AF_NETLINK` socket with
//! protocol `NETLINK_NETFILTER` for the NFLOG reader, and in [`uevent`], one `AF_NETLINK` socket
//! with protocol `NETLINK_KOBJECT_UEVENT` so that threads can block until a device changes. It
//! never opens a network socket.
#![deny(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]

pub mod control;
pub mod lookup;
pub mod map;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod mapping;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod netlink;
#[cfg(target_os = "android")]
pub mod props;
pub mod socket;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod sys;
pub mod transport;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod uevent;
pub mod watcher;

pub use control::{CTRL_PKT_LEN, ControlPacket, QRTR_NODE_BCAST, QRTR_PORT_CTRL, ServerBody};
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use lookup::lookup_service;
pub use lookup::{DEFAULT_LOOKUP_TIMEOUT, DropCounts, LookupResult, MAX_LOOKUP_TIMEOUT, lookup};
pub use map::{
    InsertOutcome, MAX_SERVERS, MapDrift, QrtrAddr, Server, ServiceHint, ServiceMap, map_drift,
};
pub use socket::{DatagramSocket, Received, SocketFactory};
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use sys::{AF_QIPCRTR, QrtrSocket};
pub use transport::{DEFAULT_READ_TIMEOUT, MAX_READ_TIMEOUT, QrtrTransport};
pub use watcher::{ResyncHandle, SUBSCRIBER_QUEUE_LEN, ServiceEvent, Watcher};

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-qrtr");
    }
}
