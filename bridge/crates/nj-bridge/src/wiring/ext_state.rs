//! The state that the extension commands of the IPC handler keep: the data sources of the status
//! commands, the capture and the files that are being decoded offline.
//!
//! One value of [`ExtState`] belongs to one bridge handler. The daemon uses the real device;
//! tests use [`FixedSources`] and their own state.

use std::sync::Arc;

use super::Registry;
use super::wiring_capture_session::CaptureSession;
use super::wiring_ext_reads::{DeviceSources, ExtSources};
use super::wiring_offline_decode::OfflineDecoder;

/// This file registers no component: the IPC handler owns an [`ExtState`].
pub(crate) fn register(_registry: &mut Registry) {}

/// The extension state of one bridge handler.
pub(crate) struct ExtState {
    /// Where the status commands read from.
    pub(crate) sources: Arc<dyn ExtSources>,
    /// The log capture that runs now.
    pub(crate) capture: CaptureSession,
    /// The files that the app is sending for an offline decode.
    pub(crate) offline: OfflineDecoder,
}

impl ExtState {
    /// The state of the daemon: the real device.
    pub(crate) fn daemon() -> Self {
        Self::with_sources(Arc::new(DeviceSources))
    }

    /// A state over other sources, for tests.
    pub(crate) fn with_sources(sources: Arc<dyn ExtSources>) -> Self {
        Self {
            sources,
            capture: CaptureSession,
            offline: OfflineDecoder::default(),
        }
    }
}

/// Sources with fixed data, for tests of the handler.
#[cfg(test)]
pub(crate) struct FixedSources;

#[cfg(test)]
impl ExtSources for FixedSources {
    fn remoteproc(&self) -> Vec<(String, String)> {
        vec![("modem".to_owned(), "running".to_owned())]
    }

    fn sockets(&self) -> (Vec<super::wiring_ext_reads::Holder>, bool) {
        (
            vec![super::wiring_ext_reads::Holder {
                uid: 1001,
                pid: 77,
                process: "/vendor/bin/modem_helper".to_owned(),
                socket: "qrtr",
            }],
            false,
        )
    }

    fn user_network_types(&self, slot: u8) -> Option<u64> {
        (slot == 0).then_some(0x1_0000)
    }
}
