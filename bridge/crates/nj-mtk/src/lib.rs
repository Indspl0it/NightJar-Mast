//! MediaTek transport and codec slots.
//!
//! This crate holds the places where MediaTek support goes, so that a later task fills them
//! without a change to the bridge core:
//!
//! * [`MtkTransport`] opens and closes the modem log node of the CCCI driver. It reads no data:
//!   each read blocks on the shutdown wait that the caller gives and then reports a timeout.
//! * [`EltCodec`] is the slot for the modem log (ELT) format and [`AtCodec`] is the slot for the
//!   AT command channel. Every decode and every encode returns [`BridgeError::Unsupported`].
//!
//! The device profile has no field for the CCCI node yet. Until it has one, [`find_node`] uses
//! the first path of [`CANDIDATE_NODES`] that exists. A caller with a node from a profile uses
//! [`MtkTransport::new`] with that path.
//!
//! The stub never writes to the node, gives no frames and so gives no events. It is never listed
//! as a running transport. The health report lists [`UNSUPPORTED_REQUEST`] with the requests that
//! this phone does not support: a neutral limit, never a fault. The log names it
//! [`HEALTH_LABEL`].

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

use std::fs::{File, OpenOptions};
use std::path::{Path, PathBuf};

use nj_core::{BridgeError, Frame, IdleWait, ProtocolCodec, Transport};

/// The transport name in the bridge registry.
pub const TRANSPORT_NAME: &str = "mtk";

/// The name of the modem log codec.
pub const ELT_CODEC_NAME: &str = "elt";

/// The name of the AT command codec.
pub const AT_CODEC_NAME: &str = "at";

/// The text of the log line when the node is found, while this crate reads no modem logs.
pub const HEALTH_LABEL: &str = "mtk (not supported on this chipset)";

/// The name in the health list of requests that this phone does not support
/// (`Health.unsupported_requests`), while this crate reads no modem logs: modem log reading is
/// not supported on this chipset.
pub const UNSUPPORTED_REQUEST: &str = "chipset_modem_log";

/// CCCI modem log nodes, in the order of preference. No MediaTek device has confirmed them
/// yet. A device profile value replaces this list when the profile gets a field for it.
pub const CANDIDATE_NODES: &[&str] = &["/dev/ccci_md1_mdl", "/dev/ccci_mdl_monitor"];

/// The first node of `candidates` for which `exists` is true.
pub fn find_node_in(candidates: &[&str], exists: impl Fn(&Path) -> bool) -> Option<PathBuf> {
    candidates
        .iter()
        .map(Path::new)
        .find(|path| exists(path))
        .map(Path::to_path_buf)
}

/// The first of [`CANDIDATE_NODES`] that exists on this device.
pub fn find_node() -> Option<PathBuf> {
    find_node_in(CANDIDATE_NODES, Path::exists)
}

/// Opens and closes the CCCI modem log node. Reads give no data.
pub struct MtkTransport {
    node: PathBuf,
    file: Option<File>,
    /// Blocks until the bridge shuts down. A read waits on it and has no timer.
    waiter: IdleWait,
}

impl std::fmt::Debug for MtkTransport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MtkTransport")
            .field("node", &self.node)
            .field("open", &self.file.is_some())
            .finish_non_exhaustive()
    }
}

impl MtkTransport {
    /// A closed transport for the node at `node`. `waiter` is the wait that a read makes. It
    /// blocks until the bridge shuts down, so a read has no timer at all. The bridge gives it a
    /// wait on its shutdown hub.
    pub fn new(node: impl Into<PathBuf>, waiter: IdleWait) -> Self {
        Self {
            node: node.into(),
            file: None,
            waiter,
        }
    }

    /// The node path.
    pub fn node(&self) -> &Path {
        &self.node
    }

    /// True while the node is open.
    pub fn is_open(&self) -> bool {
        self.file.is_some()
    }
}

impl Transport for MtkTransport {
    fn name(&self) -> &'static str {
        TRANSPORT_NAME
    }

    /// Opens the node read-only. A second call on an open transport changes nothing.
    fn open(&mut self) -> Result<(), BridgeError> {
        if self.file.is_some() {
            return Ok(());
        }
        // Read-only: the stub never writes to the modem. The standard library sets O_CLOEXEC.
        let file = OpenOptions::new()
            .read(true)
            .open(&self.node)
            .map_err(|err| BridgeError::io("mtk open", err))?;
        self.file = Some(file);
        Ok(())
    }

    /// Clears `frame`, blocks on the shutdown wait and reports a timeout. The stub reads no data.
    /// The timeout has no limit of its own, so `limit_ms` is zero.
    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        if self.file.is_none() {
            return Err(BridgeError::NotOpen {
                name: TRANSPORT_NAME,
            });
        }
        (self.waiter)();
        Err(BridgeError::Timeout {
            op: "mtk read",
            limit_ms: 0,
        })
    }

    /// Refuses every write. The stub never sends anything to the modem.
    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        if self.file.is_none() {
            return Err(BridgeError::NotOpen {
                name: TRANSPORT_NAME,
            });
        }
        Err(BridgeError::Unsupported { what: "mtk write" })
    }

    /// Closes the node. Safe to call more than one time and on a transport that never opened.
    fn close(&mut self) -> Result<(), BridgeError> {
        // Dropping the file closes the descriptor.
        self.file = None;
        Ok(())
    }
}

/// The slot for the MediaTek modem log format. Every decode and encode is unsupported.
#[derive(Debug, Default)]
pub struct EltCodec {
    dropped: u64,
}

impl EltCodec {
    /// A new codec with a dropped count of zero.
    pub fn new() -> Self {
        Self::default()
    }

    /// The codec name, [`ELT_CODEC_NAME`].
    pub fn name(&self) -> &'static str {
        ELT_CODEC_NAME
    }
}

/// The slot for the MediaTek AT command channel. Every decode and encode is unsupported.
#[derive(Debug, Default)]
pub struct AtCodec {
    dropped: u64,
}

impl AtCodec {
    /// A new codec with a dropped count of zero.
    pub fn new() -> Self {
        Self::default()
    }

    /// The codec name, [`AT_CODEC_NAME`].
    pub fn name(&self) -> &'static str {
        AT_CODEC_NAME
    }
}

/// Counts non-empty input as one dropped frame and refuses it.
fn refuse(dropped: &mut u64, input: &[u8], what: &'static str) -> Result<usize, BridgeError> {
    if input.is_empty() {
        return Ok(0);
    }
    *dropped = dropped.saturating_add(1);
    Err(BridgeError::Unsupported { what })
}

impl ProtocolCodec for EltCodec {
    /// Appends no frame. Non-empty input counts as one dropped frame, and the call returns
    /// [`BridgeError::Unsupported`]. Empty input appends nothing and returns zero.
    fn decode(
        &mut self,
        input: &[u8],
        _received_ns: i64,
        _frames: &mut Vec<Frame>,
    ) -> Result<usize, BridgeError> {
        refuse(&mut self.dropped, input, "elt decode")
    }

    /// Builds nothing and returns [`BridgeError::Unsupported`]. `out` stays unchanged.
    fn encode(&self, _payload: &[u8], _out: &mut Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported { what: "elt encode" })
    }

    fn dropped_frames(&self) -> u64 {
        self.dropped
    }

    /// The codec holds no bytes, so there is nothing to drop. The dropped count stays.
    fn reset(&mut self) {}
}

impl ProtocolCodec for AtCodec {
    /// Appends no frame. Non-empty input counts as one dropped frame, and the call returns
    /// [`BridgeError::Unsupported`]. Empty input appends nothing and returns zero.
    fn decode(
        &mut self,
        input: &[u8],
        _received_ns: i64,
        _frames: &mut Vec<Frame>,
    ) -> Result<usize, BridgeError> {
        refuse(&mut self.dropped, input, "at decode")
    }

    /// Builds nothing and returns [`BridgeError::Unsupported`]. `out` stays unchanged. The stub
    /// never sends an AT command.
    fn encode(&self, _payload: &[u8], _out: &mut Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported { what: "at encode" })
    }

    fn dropped_frames(&self) -> u64 {
        self.dropped
    }

    /// The codec holds no bytes, so there is nothing to drop. The dropped count stays.
    fn reset(&mut self) {}
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-mtk");
    }

    #[test]
    fn names_follow_the_registry_rule() {
        for name in [TRANSPORT_NAME, ELT_CODEC_NAME, AT_CODEC_NAME] {
            assert!(
                name.bytes().all(|b| b.is_ascii_lowercase()),
                "{name} has a byte outside a-z"
            );
        }
        assert!(HEALTH_LABEL.starts_with(TRANSPORT_NAME));
        assert!(
            UNSUPPORTED_REQUEST
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b == b'_'),
            "{UNSUPPORTED_REQUEST} has a byte outside a-z and _"
        );
    }

    #[test]
    fn empty_decode_input_is_not_a_drop() -> Result<(), BridgeError> {
        let mut frames = Vec::new();
        let mut elt = EltCodec::new();
        let mut at = AtCodec::new();
        assert_eq!(elt.decode(&[], 1, &mut frames)?, 0);
        assert_eq!(at.decode(&[], 1, &mut frames)?, 0);
        assert_eq!(elt.dropped_frames(), 0);
        assert_eq!(at.dropped_frames(), 0);
        Ok(())
    }
}
