//! Traits, records, errors and clock fit shared by all bridge crates.
//!
//! The data path of the bridge has four stages. Each stage has one trait here:
//!
//! 1. [`Transport`] moves raw bytes to and from one modem interface.
//! 2. [`ProtocolCodec`] cuts the byte stream into frames and builds outgoing frames.
//! 3. [`Decoder`] turns one frame into internal [`Record`]s.
//! 4. [`Normalize`] turns one [`Record`] into the events that the bridge streams to the app.
//!
//! Records never cross the app socket. [`ClockFit`] maps modem timestamps to
//! `CLOCK_BOOTTIME` nanoseconds for the events.

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

pub mod change;
pub mod clock;
pub mod codec;
pub mod error;
pub mod frame;
pub mod journal_lock;
pub mod normalize;
pub mod record;
pub mod transport;

pub use change::{ChangeHub, IdleWait, Wait};
pub use clock::{ClockFit, FitUpdate, MAX_FIT_PAIRS, REORDER_WINDOW_NS};
pub use codec::{Decoder, ProtocolCodec};
pub use error::BridgeError;
pub use frame::{Frame, MAX_FRAME_LEN};
pub use journal_lock::{JournalGuard, lock_journal};
pub use normalize::{Normalize, NormalizeContext};
pub use record::{
    EgressAddr, EgressEvent, EgressVerdict, F3Record, LogPacketRecord, MetaGapRecord, MetaRecord,
    ModemClientEvent, ModemClientKind, OtaDirection, OtaMessage, OtaNetType, OtaProtocol,
    OtaRecord, QmiIndication, Record, RecordTime, RejectProcedure, RemoteprocEvent,
    RemoteprocState, ReselectionPriority,
};
pub use transport::{Transport, TransportFactory, WakeFn};

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-core");
    }
}
