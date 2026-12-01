//! Remoteproc and devcoredump watcher.
//!
//! The watcher follows the state of the modem remote processor and reports each state change,
//! for example `running`, then `crashed`, then `offline`, then `running` again after a modem
//! restart.
//!
//! How it works:
//!
//! - [`sysfs::find_modem`] selects the modem under `/sys/class/remoteproc` by its `name`
//!   attribute (the profile's name, or a name that contains `mss`), never by the entry index.
//!   The index changes between devices and kernels.
//! - [`RemoteprocTransport`] reads the `state` attribute every second. Between two readings
//!   it waits for a kernel change notice on the attribute (`POLLPRI`), when the kernel sends
//!   one, and for a link signal from the QRTR side ([`ModemWatch::report_link_down`]). Either
//!   makes it read the state at once. Each poll also lists `/sys/class/devcoredump` to see a
//!   new crash dump. Each change becomes one small frame ([`wire`]) on the bridge data path.
//! - [`RemoteprocDecoder`] turns the frame into a [`nj_core::RemoteprocEvent`] record, and
//!   [`RemoteprocNormalizer`] turns the record into a `ModemCrash` event for the app.
//! - [`ModemWatch`] keeps the state between transport reconnects. It counts modem restarts,
//!   transitions that the watcher could not see, and dropped events. Components that talk to
//!   the modem hold a [`RestartSubscriber`] and set up their channels again after a restart: a
//!   new QRTR lookup, a new EFS2 HELLO, a new DIAG log mask.
//!
//! The watcher is read-only and opens no socket. It opens only the `name` and `state`
//! attributes, read-only, and lists the device coredump class directory. It never writes to
//! the remote processor nodes, never asks for a crash dump and never touches the kernel debug
//! file system.

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

pub mod normalize;
pub mod signal;
pub mod state;
pub mod sysfs;
pub mod transport;
pub mod watcher;
pub mod wire;

pub use normalize::{RemoteprocNormalizer, to_event};
pub use signal::{
    HintError, MAX_HINT_LEN, ModemStatus, ModemWatch, RestartNotice, RestartSubscriber, WakeFd,
};
pub use state::{parse_state, state_text};
pub use sysfs::{DEFAULT_DEVCOREDUMP_ROOT, DEFAULT_ROOT, Discovery, ModemNode, find_modem};
pub use transport::{
    Clock, RemoteprocTransport, TRANSPORT_NAME, Waiter, WatcherConfig, boottime_ns, wait_for_notice,
};
pub use watcher::{Core, Counters, DEVCOREDUMP_WINDOW_NS, MAX_PENDING, Observation};
pub use wire::RemoteprocDecoder;
