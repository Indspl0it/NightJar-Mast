//! Wiring of the Samsung Shannon stub.
//!
//! [`register`] adds the `shannon` transport with the `sdm` codec, and only on a device that
//! has the Shannon DM node. On other devices it adds nothing, so a Qualcomm device runs no
//! reader thread that fails to open a node it does not have.
//!
//! The stub opens and closes the node and reads no data. So it gives no frames and no events,
//! and the IPC messages stay the same. It adds no decoder and no normalizer. It never sets the
//! active log transport of the health board, so health never shows it as running. When it opens,
//! the health board lists [`nj_shannon::UNSUPPORTED_REQUEST`] with the requests that this phone
//! does not support: modem log reading is not supported on this chipset. That is a neutral
//! limit, never a fault.

use log::info;
use nj_core::{BridgeError, ProtocolCodec, Transport};
use nj_health::HealthBoard;
use nj_shannon::{SdmCodec, ShannonTransport, TRANSPORT_NAME};

use super::{Registry, TransportEntry};

/// Registers the stub transport when the device has the Shannon DM node.
pub(crate) fn register(registry: &mut Registry) {
    if !nj_shannon::device_has_node() {
        return;
    }
    info!(
        "{} found: {} is registered",
        nj_shannon::DEFAULT_NODE,
        nj_shannon::HEALTH_LABEL
    );
    add_stub(registry);
}

/// Adds the stub transport entry. Split from [`register`] so that a test can add it on a
/// device without the node.
fn add_stub(registry: &mut Registry) {
    registry.add_transport(TransportEntry {
        name: TRANSPORT_NAME,
        factory: open_shannon,
        codec: Some(make_codec),
        // No frame comes, so the clock fit never runs. The value only has to be valid.
        nominal_ns_per_tick: 1.0,
    });
}

/// The backend name that this wiring reports as the active one.
const BACKEND: &str = "samsung_shannon";

fn open_shannon() -> Result<Box<dyn Transport>, BridgeError> {
    crate::backend::set_active(BACKEND);
    report_not_supported(&nj_health::global_board());
    Ok(Box::new(ShannonTransport::device(
        crate::uevents::idle_until_shutdown(),
    )))
}

fn make_codec() -> Box<dyn ProtocolCodec> {
    Box::new(SdmCodec::new())
}

/// Lists modem log reading as not supported on this chipset on `board`. Each name is listed
/// once, so a reopen adds nothing.
fn report_not_supported(board: &HealthBoard) {
    if board.add_unsupported_request(nj_shannon::UNSUPPORTED_REQUEST) {
        info!("health: modem log reading is not supported on this chipset (Shannon)");
    }
}

#[cfg(test)]
mod tests {
    use nj_health::HealthSource;

    use super::*;

    #[test]
    fn the_stub_reads_as_not_supported_never_as_a_running_transport() {
        let board = HealthBoard::new();
        report_not_supported(&board);
        report_not_supported(&board);
        let sample = board.sample();
        assert_eq!(
            sample.unsupported_requests,
            [nj_shannon::UNSUPPORTED_REQUEST]
        );
        assert_eq!(sample.transport, None);
        let health = nj_health::to_proto_health(&board.report().snapshot);
        assert!(health.transports.is_empty());
        assert_eq!(
            health.unsupported_requests,
            [nj_shannon::UNSUPPORTED_REQUEST]
        );
    }

    #[test]
    fn the_stub_entry_is_accepted_with_no_decoder() {
        let mut registry = Registry::default();
        add_stub(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        let names: Vec<&str> = registry.transports().iter().map(|t| t.entry.name).collect();
        assert_eq!(names, [TRANSPORT_NAME]);
        assert!(registry.decoders().is_empty());
        assert!(registry.normalizers().is_empty());
        assert!(registry.sinks().is_empty());
    }

    #[test]
    fn the_factories_make_the_stub() -> Result<(), BridgeError> {
        let transport = open_shannon()?;
        assert_eq!(transport.name(), TRANSPORT_NAME);
        assert_eq!(make_codec().dropped_frames(), 0);
        Ok(())
    }
}
