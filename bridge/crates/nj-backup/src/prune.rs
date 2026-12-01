//! Retention of the backup folders.
//!
//! Each backup copies the modem partitions again (about 800 MB on the reference phone), so old
//! backups are removed. [`prune`] keeps the newest [`KEEP_COMPLETE_BACKUPS`] complete backups
//! (folders with a manifest that reads) and removes:
//!
//! * every older complete backup;
//! * every incomplete folder (no manifest: a run that failed, timed out or was killed), except
//!   the folder of the run that is active now.
//!
//! The rules that keep the removal inside the bridge's own backups:
//!
//! * Only direct child folders of the backup root are looked at, found by listing the root.
//!   A link, a file or a folder whose name is not a reader name (`<ts_unix_ms>` or
//!   `<ts_unix_ms>-<n>`) is never touched.
//! * Each removal uses the exact path `<root>/<name>`, and checks again that it is a folder and
//!   not a link.
//! * A folder is emptied file by file. Every entry must be a regular file (not a link) with a
//!   name that the reader writes: `<partition>.img`, `<partition>.img.part[<n>]`,
//!   `manifest.json` or `manifest.json.tmp`. A folder with any other entry is left as it is.
//! * No recursive removal is used.

use std::fs;
use std::path::{Path, PathBuf};

use log::{info, warn};

use crate::chunk::read_manifest;
use crate::gate::{MAX_LISTED_ENTRIES, folder_key};
use crate::is_partition_name;
use crate::manifest::MANIFEST_FILE;

/// The complete backups that [`prune`] keeps.
pub const KEEP_COMPLETE_BACKUPS: usize = 2;

/// The most entries that one backup folder may hold for [`prune`] to empty it: one image per
/// partition, its temporary copies and the manifest.
const MAX_FOLDER_ENTRIES: usize = 256;

/// What [`prune`] did. Names are folder names, never paths.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PruneReport {
    /// The complete backups that stay, newest first.
    pub kept: Vec<String>,
    /// The folders that were removed.
    pub removed: Vec<String>,
    /// The folders that should go but were left, because an entry was not a reader file or a
    /// removal failed.
    pub left: Vec<String>,
}

/// Removes old backups under `root`: see the module comment. `active` is the folder of a run
/// that is active now; it is never removed.
pub fn prune(root: &Path, keep: usize, active: Option<&Path>) -> PruneReport {
    let mut report = PruneReport::default();
    let Ok(entries) = fs::read_dir(root) else {
        return report;
    };
    let mut folders: Vec<((u8, u64, u64, String), String)> = Vec::new();
    for entry in entries.take(MAX_LISTED_ENTRIES).filter_map(Result::ok) {
        // file_type does not follow links, so a link to a folder is skipped.
        if !entry.file_type().is_ok_and(|t| t.is_dir()) {
            continue;
        }
        let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        let key = folder_key(&name);
        // Only reader names. Any other folder is not a backup of this bridge.
        if key.0 != 1 {
            continue;
        }
        folders.push((key, name));
    }
    folders.sort_unstable_by(|a, b| b.0.cmp(&a.0));

    for (_, name) in folders {
        let dir = root.join(&name);
        if active.is_some_and(|a| a == dir.as_path()) {
            continue;
        }
        let complete = read_manifest(&dir).is_ok();
        if complete && report.kept.len() < keep {
            report.kept.push(name);
            continue;
        }
        match remove_folder(root, &name) {
            Ok(()) => {
                info!("backup: removed old backup folder {name}");
                report.removed.push(name);
            }
            Err(why) => {
                warn!("backup: old backup folder {name} left: {why}");
                report.left.push(name);
            }
        }
    }
    report
}

/// True for a file name that the reader writes in a backup folder.
fn is_reader_file(name: &str) -> bool {
    if name == MANIFEST_FILE || name == "manifest.json.tmp" {
        return true;
    }
    if let Some(partition) = name.strip_suffix(".img") {
        return is_partition_name(partition);
    }
    if let Some((partition, rest)) = name.split_once(".img.part") {
        return is_partition_name(partition) && rest.bytes().all(|b| b.is_ascii_digit());
    }
    false
}

/// Removes the folder `<root>/<name>` and the reader files in it. Refuses a link, a folder
/// with more than [`MAX_FOLDER_ENTRIES`] entries, and any entry that is not a regular reader
/// file; then nothing is removed.
fn remove_folder(root: &Path, name: &str) -> Result<(), &'static str> {
    let dir = root.join(name);
    if dir.parent() != Some(root) {
        return Err("not a child of the backup root");
    }
    let meta = fs::symlink_metadata(&dir).map_err(|_| "cannot stat the folder")?;
    if !meta.file_type().is_dir() {
        return Err("not a folder");
    }
    let mut files: Vec<PathBuf> = Vec::new();
    let entries = fs::read_dir(&dir).map_err(|_| "cannot list the folder")?;
    for entry in entries {
        let entry = entry.map_err(|_| "cannot list the folder")?;
        if files.len() >= MAX_FOLDER_ENTRIES {
            return Err("too many entries");
        }
        let regular = entry.file_type().is_ok_and(|t| t.is_file());
        let known = entry.file_name().to_str().is_some_and(is_reader_file);
        if !regular || !known {
            return Err("an entry is not a backup file");
        }
        files.push(dir.join(entry.file_name()));
    }
    for file in &files {
        fs::remove_file(file).map_err(|_| "cannot remove a backup file")?;
    }
    fs::remove_dir(&dir).map_err(|_| "cannot remove the folder")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reader_file_names() {
        for name in [
            "manifest.json",
            "manifest.json.tmp",
            "modemst1.img",
            "modem_a.img.part",
            "modem_a.img.part2",
        ] {
            assert!(is_reader_file(name), "{name}");
        }
        for name in [
            "notes.txt",
            ".img",
            "../x.img",
            "a/b.img",
            "modem_a.img.partx",
            "modem_a.img.bak",
        ] {
            assert!(!is_reader_file(name), "{name}");
        }
    }
}
