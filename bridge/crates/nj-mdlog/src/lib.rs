//! diag_mdlog fallback transport.
//!
//! When no direct log transport works, the bridge runs the vendor logger instead:
//! `/vendor/bin/diag_mdlog -f <mask.cfg> -o <dir> -c -s 50`, through the fixed command
//! `FixedCommand::DiagMdlog` of `nj-exec`. The logger writes QMDL files (HDLC frames) into the
//! output folder. [`MdlogTransport`] tails those files and gives one HDLC frame per read, so
//! the frames reach the same decoders as the frames of a direct transport. The app sees the
//! same events in the same order. Only the transport name in `Health` (`mdlog`) differs.
//!
//! * [`paths`]: the folders (`0770`, SELinux label `shell_data_file`), the mask file and the
//!   removal of QMDL files.
//! * [`tailer`]: reads the QMDL files in name order and deletes each file once it is read to
//!   the end and a newer file exists.
//! * [`orphan`]: stops a logger that an earlier bridge run left behind.
//! * [`transport`]: starts and stops the logger and turns the file bytes into frames.
//!
//! On stop, on close and on drop the transport runs `diag_mdlog -k`, so the logger clears the
//! masks it set, and then deletes every QMDL file. No QMDL file stays behind.
//!
//! The crate opens no socket and runs no command other than `FixedCommand::DiagMdlog`.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

pub mod dirwatch;
pub mod error;
pub mod orphan;
pub mod paths;
pub mod tailer;
pub mod transport;

pub use dirwatch::DirWatch;
pub use error::MdlogError;
pub use orphan::{ORPHAN_STOP_WAIT, OrphanStop, stop_orphan_logger};
pub use paths::{
    FOLDER_UNSAFE_OP, MDLOG_DIR_MODE, MdlogPaths, QMDL_EXT, RAM_MOUNT_OP, SHELL_DATA_FILE_LABEL,
    STATE_FOLDER_NAME, mask_bytes, mount_out_dir, prepare_dirs, purge_qmdl, remove_logger_folder,
    selinux_label, unmount_out_dir, write_mask,
};
pub use tailer::{MAX_DIR_ENTRIES, QmdlTailer, TailStats, hole_punch_unsupported};
pub use transport::{
    IdleMode, MdlogConfig, MdlogStats, MdlogTransport, READ_CHUNK, RestartCause, TRANSPORT_NAME,
    fallback_selected, set_fallback_selected,
};

#[cfg(test)]
mod tests {
    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-mdlog");
    }
}
