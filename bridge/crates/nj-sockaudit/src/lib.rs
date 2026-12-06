//! Socket audit from `/proc`: which processes hold a channel to the modem.
//!
//! At the start and on each request for a scan (a package change, a network change, a modem
//! restart, a new profile or subscription from the app) the audit lists the processes that hold an `AF_QIPCRTR` socket, a connection to
//! the DIAG router or a QMI device node, and reports each one that is not on the device
//! profile's known-client list as a [`nj_core::ModemClientEvent`]. The bridge itself is always
//! allowed.
//!
//! - [`scan`] reads `/proc` and finds the channels. It tells which method found the QRTR
//!   sockets ([`ScanMethod`]): `/proc/net/qrtr` when the kernel has it, else the socket
//!   protocol name attribute, else socket inodes that no `/proc/net` table lists.
//! - [`SockAuditTransport`] runs the scans and gives one frame ([`wire`]) per new finding.
//!   [`SockAuditDecoder`] makes the record and [`SockAuditNormalizer`] the `ModemClientSeen`
//!   event.
//! - [`AuditStatus::global`] keeps the method that worked and the counts of the last scan, for the
//!   health report. Each scan with a new result also writes one log line of counts (processes read,
//!   unreadable, sockets, QRTR holders, findings), so an empty list of findings can be told from a
//!   scan that saw nothing.
//!
//! The audit is read-only. It opens no socket, runs no command and writes no file.

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

pub mod normalize;
pub mod scan;
pub mod transport;
pub mod wire;

pub use normalize::{SockAuditNormalizer, to_event};
pub use scan::{
    DEFAULT_PROC_ROOT, Finding, KnownClients, ProcessIdentity, ProtoNamer, ScanConfig, ScanMethod,
    ScanReport, scan, sock_proto_name,
};
pub use transport::{
    AuditStatus, Clock, KnownSource, MAX_QUEUE, SockAuditConfig, SockAuditTransport,
    TRANSPORT_NAME, scan_hub,
};
pub use wire::{DECODER_NAME, SockAuditDecoder};
