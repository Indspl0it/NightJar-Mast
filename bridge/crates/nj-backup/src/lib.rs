//! Partition backup reader and manifest.
//!
//! A backup of the modem partitions, for the user to keep. The guarded writer does not need it.
//! This crate makes and checks that backup:
//!
//! - [`run_backup`] copies the partitions of the profile list (or [`DEFAULT_PARTITIONS`]) from
//!   `/dev/block/by-name` to `backup/<ts>/`, read-only, and writes `manifest.json` with each
//!   partition's size and SHA-256, the modem build and the time.
//! - [`ChunkReader`] gives a backup file in 256 KiB pieces with the file hash, for the app to
//!   store in app-private storage.
//! - [`gate`] tells whether a manifest is valid (it gates no write): the modem build must equal
//!   the current `EXT_BUILD_ID`, the hashes of the modem file system partitions (from the
//!   device profile, else `modemst1` and `modemst2`) must have been verified at creation, and
//!   the stored files of those partitions must still give the manifest hashes.
//!
//! Sources open with `File::open`, which is `O_RDONLY`. No code path opens a block device for
//! writing. The crate opens no socket and runs no command.

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]

pub mod chunk;
pub mod gate;
pub mod json;
pub mod manifest;
pub mod reader;

pub use chunk::{CHUNK_LEN, Chunk, ChunkReader, read_manifest};
pub use gate::{
    GateRefusal, check_folder, check_folder_with, check_manifest, check_manifest_with,
    latest_valid, latest_valid_with,
};
pub use manifest::{MANIFEST_FILE, Manifest, PartitionEntry, hex, normalize_build};
pub use reader::{
    BackupOutcome, NOTIFY_PERCENT_STEP, Progress, ProgressObserver, ProgressSnapshot, ReaderConfig,
    hash_partition, open_read_only, run_backup, run_backup_with_progress,
};

/// The partitions copied when no profile is loaded. The device facts live in the profile: the
/// generic Qualcomm profile lists the same partitions in `backup_partitions`, and this list is
/// only the last resort for a bridge that has no profile yet.
pub const DEFAULT_PARTITIONS: &[&str] = &[
    "modemst1", "modemst2", "fsg", "fsc", "persist", "devinfo", "modem_a", "modem_b",
];

/// The modem file system partitions of the generic Qualcomm layout. A valid backup needs each of them
/// verified when the device profile names none ([`modem_fs_partitions`]).
pub const MODEMST_PARTITIONS: [&str; 2] = ["modemst1", "modemst2"];

/// The modem file system partitions of this phone: the profile list when it has entries, else
/// the generic default [`MODEMST_PARTITIONS`]. A valid backup needs each of them verified.
pub fn modem_fs_partitions(profile_list: &[String]) -> Vec<String> {
    if profile_list.is_empty() {
        MODEMST_PARTITIONS.iter().map(|p| (*p).to_owned()).collect()
    } else {
        profile_list.to_vec()
    }
}

/// The most partitions in one backup.
pub const MAX_PARTITIONS: usize = 32;

/// True for a partition name: 1 to 32 bytes of A-Z, a-z, 0-9, `_` and `-`. Such a name has no
/// path separator and no `..`.
pub fn is_partition_name(text: &str) -> bool {
    (1..=32).contains(&text.len())
        && text
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// The partitions to copy: the profile list when it has entries, else the default list.
pub fn partitions_to_copy(profile_list: &[String]) -> Vec<String> {
    if profile_list.is_empty() {
        DEFAULT_PARTITIONS.iter().map(|p| (*p).to_owned()).collect()
    } else {
        profile_list.to_vec()
    }
}

/// An error of the backup reader. The text never holds file content.
#[derive(Debug, thiserror::Error)]
pub enum BackupError {
    /// An operating-system call failed.
    #[error("{op}: {source}")]
    Io {
        /// The operation.
        op: &'static str,
        /// The error.
        #[source]
        source: std::io::Error,
    },
    /// No partition was named.
    #[error("no partition to copy")]
    NoPartitions,
    /// More than [`MAX_PARTITIONS`] partitions were named.
    #[error("too many partitions")]
    TooManyPartitions,
    /// A name is not a partition name.
    #[error("bad partition name")]
    BadPartitionName,
    /// A partition was named twice.
    #[error("duplicate partition")]
    DuplicatePartition,
    /// A source is not a block device.
    #[error("the source is not a block device")]
    NotBlockDevice,
    /// A partition is larger than the limit.
    #[error("partition too large")]
    PartitionTooLarge,
    /// The backup is larger than the limit.
    #[error("backup too large")]
    BackupTooLarge,
    /// The storage does not have room for the backup and the margin.
    #[error("not enough free space")]
    NoSpace,
    /// Every folder name for this time is taken.
    #[error("backup folder name taken")]
    FolderTaken,
    /// A source or file ended before its size.
    #[error("read ended early")]
    ShortRead,
    /// A source or file is not the size it had before.
    #[error("size changed")]
    SizeChanged,
    /// The copy on storage does not hash to the value of the read.
    #[error("copy does not match")]
    CopyMismatch,
    /// The run passed its time limit. The folder has no manifest.
    #[error("backup time limit passed")]
    TimedOut,
    /// The partition is not in the manifest.
    #[error("partition not in the manifest")]
    NotInManifest,
    /// The manifest breaks a rule.
    #[error("bad manifest: {0}")]
    BadManifest(&'static str),
    /// The gate stays closed.
    #[error("backup gate closed: {0}")]
    Gate(GateRefusal),
    /// A state that should not happen.
    #[error("internal error: {0}")]
    Internal(&'static str),
}

impl BackupError {
    /// Wraps an operating-system error.
    pub fn io(op: &'static str, source: std::io::Error) -> Self {
        Self::Io { op, source }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crate_name_is_stable() {
        assert_eq!(env!("CARGO_PKG_NAME"), "nj-backup");
    }

    #[test]
    fn partition_names() {
        assert!(is_partition_name("modem_a"));
        assert!(is_partition_name("oplus-nv"));
        assert!(!is_partition_name(""));
        assert!(!is_partition_name("../modemst1"));
        assert!(!is_partition_name("a/b"));
        assert!(!is_partition_name(&"a".repeat(33)));
        for name in DEFAULT_PARTITIONS.iter().chain(MODEMST_PARTITIONS.iter()) {
            assert!(is_partition_name(name), "{name}");
        }
    }

    #[test]
    fn the_profile_list_wins_when_it_has_entries() {
        assert_eq!(partitions_to_copy(&[]).len(), DEFAULT_PARTITIONS.len());
        assert_eq!(partitions_to_copy(&["fsg".to_owned()]), ["fsg"]);
    }

    #[test]
    fn the_modem_fs_list_is_the_profile_list_or_the_generic_default() {
        assert_eq!(modem_fs_partitions(&[]), ["modemst1", "modemst2"]);
        assert_eq!(modem_fs_partitions(&["efs_a".to_owned()]), ["efs_a"]);
    }
}
