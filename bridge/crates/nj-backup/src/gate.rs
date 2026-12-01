//! Checks whether a backup is valid. It gates nothing: the writer never reads it, and the result
//! only feeds the backup status that the app shows.
//!
//! A manifest is valid only when:
//!
//! * its modem build equals the `EXT_BUILD_ID` that the modem reports now (padding ignored),
//!   and neither is empty;
//! * it has the modem file system partitions of the device profile (`modemst1` and `modemst2`
//!   on the generic layout), each marked verified at creation;
//! * the files of those partitions are regular files with the manifest size, and their
//!   SHA-256, computed again now, is equal to the manifest hash.
//!
//! Anything unknown makes the backup not valid: an unknown modem build, a missing manifest, a
//! manifest that does not parse, an unverified entry, a file that cannot be read.

use std::fs;
use std::path::{Path, PathBuf};

use crate::chunk::read_manifest;
use crate::manifest::{Manifest, normalize_build};
use crate::reader::hash_file;
use crate::{BackupError, modem_fs_partitions};

/// The most backup folders that a search checks, newest first.
pub const MAX_BACKUP_FOLDERS: usize = 256;

/// The most entries of the backup root that a search lists.
pub const MAX_LISTED_ENTRIES: usize = 65_536;

/// Why a backup is not valid.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum GateRefusal {
    /// The modem did not report a build ID.
    #[error("the modem build is unknown")]
    ModemBuildUnknown,
    /// The manifest has no modem build.
    #[error("the manifest has no modem build")]
    ManifestBuildMissing,
    /// The manifest was made for another modem build.
    #[error("the manifest is for another modem build")]
    BuildMismatch,
    /// A `modemst` partition is not in the manifest.
    #[error("a modemst partition is not in the manifest")]
    ModemstMissing,
    /// A `modemst` partition was not verified at creation.
    #[error("a modemst partition was not verified at creation")]
    ModemstUnverified,
    /// A `modemst` backup file is missing, is not a regular file, or has another size or hash.
    #[error("a modemst backup file is missing or changed")]
    ModemstFileBad,
    /// No backup folder has a valid manifest.
    #[error("no valid backup")]
    NoValidBackup,
}

/// Checks the manifest fields against the current modem build, with the generic modem file
/// system partitions ([`crate::MODEMST_PARTITIONS`]).
pub fn check_manifest(manifest: &Manifest, current_build: Option<&str>) -> Result<(), GateRefusal> {
    check_manifest_with(manifest, current_build, &modem_fs_partitions(&[]))
}

/// [`check_manifest`] with the modem file system partitions `modem_fs` of the device profile.
/// An empty `modem_fs` is never a pass: it gives [`GateRefusal::ModemstMissing`].
pub fn check_manifest_with(
    manifest: &Manifest,
    current_build: Option<&str>,
    modem_fs: &[String],
) -> Result<(), GateRefusal> {
    if modem_fs.is_empty() {
        return Err(GateRefusal::ModemstMissing);
    }
    let current = current_build
        .map(normalize_build)
        .filter(|b| !b.is_empty())
        .ok_or(GateRefusal::ModemBuildUnknown)?;
    let recorded = normalize_build(&manifest.modem_build);
    if recorded.is_empty() {
        return Err(GateRefusal::ManifestBuildMissing);
    }
    if recorded != current {
        return Err(GateRefusal::BuildMismatch);
    }
    for name in modem_fs {
        let entry = manifest.entry(name).ok_or(GateRefusal::ModemstMissing)?;
        if !entry.verified {
            return Err(GateRefusal::ModemstUnverified);
        }
    }
    Ok(())
}

/// Checks a backup folder with the generic modem file system partitions.
pub fn check_folder(dir: &Path, current_build: Option<&str>) -> Result<Manifest, GateRefusal> {
    check_folder_with(dir, current_build, &modem_fs_partitions(&[]))
}

/// Checks a backup folder: its manifest fields and the files of the modem file system
/// partitions `modem_fs`. Each such file must be a regular file (not a link) of the manifest
/// size, and its SHA-256 is computed again and compared with the manifest, so a file changed
/// after the backup makes it not valid.
pub fn check_folder_with(
    dir: &Path,
    current_build: Option<&str>,
    modem_fs: &[String],
) -> Result<Manifest, GateRefusal> {
    let manifest = read_manifest(dir).map_err(|_| GateRefusal::NoValidBackup)?;
    check_manifest_with(&manifest, current_build, modem_fs)?;
    for name in modem_fs {
        let entry = manifest.entry(name).ok_or(GateRefusal::ModemstMissing)?;
        let path = dir.join(format!("{name}.img"));
        let regular = fs::symlink_metadata(&path)
            .is_ok_and(|m| m.file_type().is_file() && m.len() == entry.size);
        if !regular {
            return Err(GateRefusal::ModemstFileBad);
        }
        match hash_file(&path, entry.size) {
            Ok(sha256) if sha256 == entry.sha256 => {}
            _ => return Err(GateRefusal::ModemstFileBad),
        }
    }
    Ok(manifest)
}

/// The sort key of a backup folder name. The reader names folders `<ts_unix_ms>` or
/// `<ts_unix_ms>-<n>`, so the key is (1, time, number, name) for such a name. Any other name
/// gets (0, 0, 0, name) and sorts after every reader name.
pub fn folder_key(name: &str) -> (u8, u64, u64, String) {
    let (ts, number) = match name.split_once('-') {
        Some((ts, number)) => (ts, Some(number)),
        None => (name, None),
    };
    // Only ASCII digits: `parse` alone would also take a leading `+`.
    let number_of = |text: &str| -> Option<u64> {
        if text.is_empty() || !text.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        text.parse().ok()
    };
    let parsed = match (number_of(ts), number) {
        (Some(ts), None) => Some((ts, 0)),
        (Some(ts), Some(n)) => number_of(n).map(|n| (ts, n)),
        (None, _) => None,
    };
    match parsed {
        Some((ts, n)) => (1, ts, n, name.to_owned()),
        None => (0, 0, 0, name.to_owned()),
    }
}

type FolderEntry = ((u8, u64, u64, String), PathBuf);

/// Sorts the folders newest first and keeps the first [`MAX_BACKUP_FOLDERS`].
fn keep_newest(folders: &mut Vec<FolderEntry>) {
    folders.sort_unstable_by(|a, b| b.0.cmp(&a.0));
    folders.truncate(MAX_BACKUP_FOLDERS);
}

/// The newest valid backup folder under `backup_root`.
///
/// The folders are sorted by name, newest first ([`folder_key`]), before the search keeps the
/// first [`MAX_BACKUP_FOLDERS`]. The first of those that is valid is the result. At most
/// [`MAX_LISTED_ENTRIES`] entries of the root are listed, and memory stays bounded while the
/// list is read. Links and files in the root are skipped.
pub fn latest_valid(
    backup_root: &Path,
    current_build: Option<&str>,
) -> Result<(PathBuf, Manifest), GateRefusal> {
    latest_valid_with(backup_root, current_build, &modem_fs_partitions(&[]))
}

/// [`latest_valid`] with the modem file system partitions `modem_fs` of the device profile.
pub fn latest_valid_with(
    backup_root: &Path,
    current_build: Option<&str>,
    modem_fs: &[String],
) -> Result<(PathBuf, Manifest), GateRefusal> {
    if current_build.map(normalize_build).is_none_or(str::is_empty) {
        return Err(GateRefusal::ModemBuildUnknown);
    }
    let entries = fs::read_dir(backup_root).map_err(|_| GateRefusal::NoValidBackup)?;
    let mut folders: Vec<FolderEntry> = Vec::new();
    let high_water = MAX_BACKUP_FOLDERS.saturating_mul(2);
    for entry in entries.take(MAX_LISTED_ENTRIES).filter_map(Result::ok) {
        // file_type does not follow links, so a link to a folder is skipped.
        if !entry.file_type().is_ok_and(|t| t.is_dir()) {
            continue;
        }
        let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        folders.push((folder_key(&name), entry.path()));
        if folders.len() >= high_water {
            keep_newest(&mut folders);
        }
    }
    keep_newest(&mut folders);
    folders
        .into_iter()
        .find_map(|(_, dir)| {
            let manifest = check_folder_with(&dir, current_build, modem_fs).ok()?;
            Some((dir, manifest))
        })
        .ok_or(GateRefusal::NoValidBackup)
}

impl From<GateRefusal> for BackupError {
    fn from(refusal: GateRefusal) -> Self {
        Self::Gate(refusal)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn folder_keys_parse_reader_names_only() {
        assert_eq!(
            folder_key("1763600000000"),
            (1, 1_763_600_000_000, 0, "1763600000000".into())
        );
        assert_eq!(folder_key("17-3"), (1, 17, 3, "17-3".into()));
        let others = [
            "",
            "-",
            "-1",
            "17-",
            "17-x",
            "+17",
            "17-+3",
            "abc",
            "17-3-4",
            "99999999999999999999",
        ];
        for other in others {
            assert_eq!(folder_key(other).0, 0, "{other}");
        }
    }

    #[test]
    fn folders_sort_newest_first_and_are_bounded() {
        let mut folders: Vec<FolderEntry> = ["9", "10", "10-2", "10-1", "junk", "100"]
            .iter()
            .map(|n| (folder_key(n), PathBuf::from(n)))
            .collect();
        keep_newest(&mut folders);
        let order: Vec<&Path> = folders.iter().map(|(_, p)| p.as_path()).collect();
        let expected: Vec<&Path> = ["100", "10-2", "10-1", "10", "9", "junk"]
            .iter()
            .map(Path::new)
            .collect();
        assert_eq!(order, expected);

        let mut many: Vec<FolderEntry> = (0..MAX_BACKUP_FOLDERS.saturating_add(5))
            .map(|i| {
                let name = i.to_string();
                (folder_key(&name), PathBuf::from(name))
            })
            .collect();
        keep_newest(&mut many);
        assert_eq!(many.len(), MAX_BACKUP_FOLDERS);
        let newest = MAX_BACKUP_FOLDERS.saturating_add(4).to_string();
        assert_eq!(
            many.first().map(|(_, p)| p.clone()),
            Some(PathBuf::from(newest))
        );
    }
}
