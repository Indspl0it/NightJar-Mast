//! IPC server, framing and batching.
//!
//! The bridge has one app endpoint: a Unix stream socket. Only the NightJar app may use it.
//! The server opens only Unix sockets. It never opens an internet socket and never listens on
//! a network.
//!
//! # Connection
//!
//! 1. The server accepts a connection and authenticates it before it reads one byte. The
//!    production [`Authenticate`] implementation checks the `SO_PEERCRED` UID and the APK
//!    signing certificate. A rejected peer is closed and counted as `AUTH_REJECT` in `Health`.
//! 2. Each frame is a 4-byte big-endian length and one encoded `Frame`, at most 1 MiB
//!    ([`limits::MAX_FRAME_BYTES`]). A larger length closes the connection. The length is checked
//!    before any buffer is allocated.
//! 3. [`session::Session`] applies the protocol rules: `Hello` first, the API level range,
//!    `Configure` then `Subscribe`, and `Unsupported` answers for unknown message types.
//! 4. Normalized events go to the ring buffer first. The session reads them from the ring and
//!    sends `EventBatch` frames ([`batch::Batcher`]). A slow or absent app therefore loses no
//!    event while the ring holds it. After a reconnect, `Subscribe.from_seq` replays from the
//!    ring, and a `MonitoringGap` event marks records that the ring no longer has.
//!
//! # Bounds
//!
//! Every queue is bounded ([`limits`]). Events that the bridge cannot keep are counted and
//! reported in the `dropped` field of the next `EventBatch` and in `Health.dropped_total`.
//!
//! # No command execution
//!
//! No message carries a command string or an argument list. This crate starts no process and
//! has no shell access. Requests that change state go to a [`RequestHandler`] as typed messages.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod batch;
pub mod chunks;
pub mod events;
pub mod framing;
pub mod handler;
pub mod limits;
pub mod raw;
pub mod session;

#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod auth;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod server;

pub use batch::Batcher;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use events::{AppendError, EventLog, EventRead};
pub use framing::{FrameDecoder, FrameError, decode_body, encode_frame};
pub use handler::{ConfigureRefusal, RequestHandler, Restorer, lock_journal};
pub use session::{Job, RingRange, Session, SessionParams, Step, StreamPlan};

#[cfg(any(target_os = "linux", target_os = "android"))]
pub use auth::{Authenticate, AuthenticatedPeer, PeerAuthenticator, Rejected};
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use server::{DrainReport, HealthInput, IpcServer, ListenAddr, Publisher, ServerConfig};

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-ipc");
    }
}
