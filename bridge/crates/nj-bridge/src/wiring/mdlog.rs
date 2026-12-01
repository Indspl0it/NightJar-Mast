//! Wiring of the `diag_mdlog` log transport.
//!
//! [`register`] adds the `mdlog` transport. Its frames are HDLC frames from the QMDL files, one
//! frame per read, so it needs no codec. The F3 and log-packet decoders already list `mdlog`
//! next to `diag`, so the frames reach the same decoders and the app gets the same events.
//!
//! The factory asks the `diag` wiring first ([`super::wiring_diag::admit_mdlog`]). It refuses while
//! the profile selects another log transport or none, and while another tool runs
//! `diag_mdlog`; the reader thread then waits for the next device event. The made
//! transport is wrapped in the flood counter tap ([`super::wiring_diag::FloodTap`]).
//!
//! The mask comes from the active profile: the `standard` set, or the `minimal` set at a boot
//! without a stored signed profile. The set has SSID levels, log codes and the Mtrace client
//! table. The mdlog transport writes it to the `mask.cfg` file that `diag_mdlog` reads before it
//! starts the logger, and the stop of the logger clears every mask it set. Each mask command is
//! checked against the DIAG allow-list before it is used: a hard-banned opcode refuses the whole
//! set. Without a valid mask the factory refuses, so the logger never runs with an unchecked
//! or missing mask.
//!
//! The log stream never touches flash. The bridge mounts a RAM filesystem on the output folder,
//! `diag_mdlog` writes its files there, and the bridge reads and deletes each one. A refused
//! mount fails the open. There is no fallback to a folder on flash.

use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::Ordering;

use nj_core::{BridgeError, Frame, Transport};
use nj_exec::command::MDLOG_OUTPUT_DIR;
use nj_exec::{MdlogFileSizeMb, Runner, SystemBackend};
use nj_health::{HealthBoard, global_board};
use nj_mdlog::{
    IdleMode, MdlogConfig, MdlogPaths, MdlogTransport, SHELL_DATA_FILE_LABEL, TRANSPORT_NAME,
    stop_orphan_logger,
};
use nj_remoteproc::boottime_ns;

use super::wiring_diag::{FloodTap, active_mask, admit_mdlog};
use super::wiring_mask::{restart_cause_slot, restart_counter};
use super::{Registry, TransportEntry};

/// Length of one DIAG modem tick in nanoseconds: 1.25 ms per 65536 ticks. The clock fit
/// corrects the value from the data.
const DIAG_NS_PER_TICK: f64 = 19.073_486_328_125;

/// Registers the mdlog transport. The logger writes to the fixed folder [`MDLOG_OUTPUT_DIR`]
/// under `/data/local/tmp`, which user `shell` can reach (`/data/adb` is `0700` root). The
/// folder does not depend on the state folder of the daemon.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_transport(TransportEntry {
        name: TRANSPORT_NAME,
        factory: open_mdlog,
        codec: None,
        nominal_ns_per_tick: DIAG_NS_PER_TICK,
    });
}

/// The process folder that the orphan search reads.
const PROC_ROOT: &str = "/proc";

/// The size of one QMDL file in the RAM folder, in MB.
const RAM_FILE_MB: u32 = 4;

fn open_mdlog() -> Result<Box<dyn Transport>, BridgeError> {
    // A logger that an earlier bridge run left behind would look like another tool's logger and
    // keep the log stream off. Ask it to stop first. A logger of another tool is never touched.
    if nj_mdlog::fallback_selected() {
        let runner = Runner::new(SystemBackend);
        let _ = stop_orphan_logger(
            &runner,
            &nj_exec::SystemClock,
            Path::new(PROC_ROOT),
            std::process::id(),
            MDLOG_OUTPUT_DIR,
        );
    }
    // The mask is the set that the app chose, else the set of the active profile. The transport
    // writes it to the mask file before it starts the logger. Without a valid mask the factory
    // refuses, so the logger never runs with an unchecked or missing mask. The counter is read
    // before the choice is read: a choice that comes later ends this session.
    let restart = restart_counter();
    let seen = restart.load(Ordering::Acquire);
    let mask = active_mask(admit_mdlog()?)?;
    let set = mask.name();
    let config = MdlogConfig {
        idle: IdleMode::Block(crate::uevents::mdlog_hub()),
        paths: MdlogPaths::system(),
        out_in_memory: true,
        restart,
        restart_cause: restart_cause_slot(),
        // RAM logging: a small file keeps the resident size at a few files of 4 MB.
        file_size_mb: MdlogFileSizeMb::new(RAM_FILE_MB).unwrap_or(MdlogFileSizeMb::DEFAULT),
        label: Some(SHELL_DATA_FILE_LABEL),
        mask,
        clock_ns: boottime_ns,
    };
    let mut inner = MdlogTransport::new(config, Runner::new(SystemBackend));
    inner.set_restart_baseline(seen);
    Ok(Box::new(FloodTap::daemon(
        BoardTracked::new(inner, global_board()),
        set,
    )))
}

/// Wraps a transport and keeps the health board's transport name true.
///
/// The name is set only after [`Transport::open`] succeeds. It is cleared on close, on drop,
/// on a failed open and when a read reports [`BridgeError::Closed`] (the logger ended). It
/// clears only its own name, so it never clears the name of a transport that opened later.
struct BoardTracked<T: Transport> {
    inner: T,
    board: Arc<HealthBoard>,
    published: bool,
    /// True after the hole punch refusal was put on the board.
    hole_reported: bool,
}

impl<T: Transport> BoardTracked<T> {
    fn new(inner: T, board: Arc<HealthBoard>) -> Self {
        Self {
            inner,
            board,
            published: false,
            hole_reported: false,
        }
    }

    fn publish(&mut self) {
        self.board.set_transport(Some(self.inner.name()));
        self.published = true;
    }

    fn unpublish(&mut self) {
        if self.published {
            self.board.clear_transport(self.inner.name());
            self.published = false;
        }
    }
}

impl<T: Transport> Transport for BoardTracked<T> {
    fn name(&self) -> &'static str {
        self.inner.name()
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        match self.inner.open() {
            Ok(()) => {
                self.publish();
                Ok(())
            }
            Err(err) => {
                self.unpublish();
                // Health shows the reason when the RAM folder is refused.
                if matches!(&err, BridgeError::Io { op, .. } if *op == nj_mdlog::RAM_MOUNT_OP) {
                    self.board.add_unsupported_request("mdlog_ram_mount_refused");
                }
                // A link or a foreign folder in the logger folder path: the logger does not start.
                if matches!(&err, BridgeError::Io { op, .. } if *op == nj_mdlog::FOLDER_UNSAFE_OP) {
                    self.board.add_unsupported_request("mdlog_folder_unsafe");
                }
                Err(err)
            }
        }
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        let result = self.inner.read(frame);
        // Reported once: the log folder cannot free the bytes that were read, so each file stays
        // whole in RAM until the logger ends it, and the mount size is the only cap.
        if !self.hole_reported && nj_mdlog::hole_punch_unsupported() {
            self.hole_reported = true;
            self.board.add_unsupported_request("mdlog_hole_punch_unsupported");
        }
        if matches!(result, Err(BridgeError::Closed { .. })) {
            self.unpublish();
            super::wiring_meta::session_ended();
        }
        result
    }

    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        self.inner.write(frame)
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        // Clear the name first: after a failed close the logger state is not known, so the
        // board must not say that the transport is active.
        self.unpublish();
        super::wiring_meta::session_ended();
        self.inner.close()
    }
}

impl<T: Transport> Drop for BoardTracked<T> {
    fn drop(&mut self) {
        self.unpublish();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn register_adds_the_mdlog_transport_without_a_codec() {
        let mut registry = Registry::default();
        register(&mut registry);
        let entry = registry
            .transports()
            .iter()
            .find(|t| t.entry.name == TRANSPORT_NAME);
        assert!(entry.is_some_and(|t| t.entry.codec.is_none()));
        assert!(registry.errors().is_empty());
    }

    #[test]
    fn the_factory_refuses_without_a_profile_mask_and_starts_no_logger() {
        // The generic profile selects mdlog but has no mask sets (or, on a phone, another
        // logger holds the logs), so the open is refused before any logger starts.
        assert!(matches!(open_mdlog(), Err(BridgeError::Unsupported { .. })));
    }

    /// A transport whose open and read results the test sets.
    struct FakeTransport {
        open_ok: bool,
        read_closed: bool,
    }

    impl Transport for FakeTransport {
        fn name(&self) -> &'static str {
            TRANSPORT_NAME
        }

        fn open(&mut self) -> Result<(), BridgeError> {
            if self.open_ok {
                Ok(())
            } else {
                Err(BridgeError::Unsupported { what: "fake" })
            }
        }

        fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
            if self.read_closed {
                return Err(BridgeError::Closed {
                    name: TRANSPORT_NAME,
                });
            }
            frame.clear();
            Ok(())
        }

        fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
            Ok(())
        }

        fn close(&mut self) -> Result<(), BridgeError> {
            Ok(())
        }
    }

    type Tracked = (BoardTracked<FakeTransport>, Arc<HealthBoard>);

    fn tracked(open_ok: bool, read_closed: bool) -> Tracked {
        let board = Arc::new(HealthBoard::new());
        let fake = FakeTransport {
            open_ok,
            read_closed,
        };
        (BoardTracked::new(fake, Arc::clone(&board)), board)
    }

    fn board_transport(board: &HealthBoard) -> Option<String> {
        use nj_health::HealthSource;
        board.sample().transport
    }

    #[test]
    fn the_board_names_the_transport_only_after_open_and_until_close() {
        let (mut t, board) = tracked(true, false);
        assert_eq!(board_transport(&board), None);
        assert!(t.open().is_ok());
        assert_eq!(board_transport(&board).as_deref(), Some(TRANSPORT_NAME));
        let mut frame = Frame::new();
        assert!(t.read(&mut frame).is_ok());
        assert_eq!(board_transport(&board).as_deref(), Some(TRANSPORT_NAME));
        assert!(t.close().is_ok());
        assert_eq!(board_transport(&board), None);
    }

    #[test]
    fn a_failed_open_leaves_the_board_empty() {
        let (mut t, board) = tracked(false, false);
        assert!(t.open().is_err());
        assert_eq!(board_transport(&board), None);
    }

    #[test]
    fn a_logger_exit_and_a_drop_clear_the_board() {
        let (mut t, board) = tracked(true, true);
        assert!(t.open().is_ok());
        let mut frame = Frame::new();
        assert!(matches!(
            t.read(&mut frame),
            Err(BridgeError::Closed { .. })
        ));
        assert_eq!(board_transport(&board), None);

        let (mut t, board) = tracked(true, false);
        assert!(t.open().is_ok());
        drop(t);
        assert_eq!(board_transport(&board), None);
    }

    #[test]
    fn a_close_does_not_clear_the_name_of_another_transport() {
        let (mut t, board) = tracked(true, false);
        assert!(t.open().is_ok());
        board.set_transport(Some("diag"));
        assert!(t.close().is_ok());
        assert_eq!(board_transport(&board).as_deref(), Some("diag"));
    }

    #[test]
    fn a_profile_without_mask_sets_gives_no_mask_and_so_no_logger() {
        use nj_diag::mask::MaskSetName;

        let profile = nj_profile::Profile::generic();
        assert!(profile.mask_sets.is_none());
        for name in [MaskSetName::Minimal, MaskSetName::Standard] {
            assert!(matches!(
                super::super::wiring_diag::profile_mask(&profile, name),
                Err(BridgeError::Unsupported { .. })
            ));
        }
    }
}
