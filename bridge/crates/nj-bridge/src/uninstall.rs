//! The clean-up after the app is uninstalled.
//!
//! The bridge runs as root and outlives the app. When the user uninstalls the app, nothing of
//! NightJar may stay: no modem change, no firewall chain, no blocked network type, no boot
//! module, no state folder, and no bridge process. The daemon watches the system package list
//! ([`PackageWatch`]): it reads it once at start, and again each time the package manager writes
//! it (an inotify event, so the watch sleeps in the kernel and costs no battery; there is no
//! poll). When one read of a valid list (it holds packages) does not hold the app package, the
//! app is gone. There is no wait and re-read: a timer would be a sleep-and-check, and the list
//! is rewritten as a whole by the package manager. The wiring
//! (`wiring/uninstall.rs`) then:
//!
//! 1. marks the boot module for removal ([`mark_module_for_removal`]), so the module supervisor
//!    never starts the bridge again and the module firewall watch removes its rules;
//! 2. runs the one restore plan: it reverts every open mutation log entry (modem, EFS, network
//!    types) and puts back the framework settings that the app changed through its
//!    root binder helper and root shell (packages, settings, toggles);
//! 3. removes every NightJar firewall chain, IPv4 and IPv6;
//! 4. records the outcome ([`mark_done`]) and stops the daemon.
//!
//! After the daemon stopped (and closed the `diag_mdlog` session), `main` calls [`finish`]: it deletes
//! the state folder. When a revert failed, the journal, the stock snapshot, the backups and the
//! restore reports stay (they hold the stock values and the state of the restore), the module is
//! still removed, and a new install finishes the restore; each failure is logged to logcat first.
//!
//! The package list can keep the package after the user removed the app, when the boot module
//! holds a priv-app copy: the package manager falls back to the system copy. [`refine_presence`]
//! counts "only the system copy is left and its data is cleared" as gone.
//!
//! A package list that cannot be read, or that holds no package at all, never counts as "the app
//! is gone": the bridge never cleans up on a guess. A new install with a new UID keeps the package
//! in the list, so it is not an uninstall.

use std::path::{Component, Path};
use std::sync::OnceLock;

use nj_peerauth::packages::{parse_packages_list, read_packages_list};

/// The folder of the boot module, as every root manager keeps it.
pub(crate) const MODULE_DIR: &str = "/data/adb/modules/nightjar_mast";

/// The file that tells the root manager to remove the module at the next boot. The module
/// supervisor and firewall watch also stop when it is there.
const REMOVE_MARKER: &str = "remove";

/// The folder that must hold the state folder before [`finish`] deletes it.
const STATE_PARENT: &str = "/data/adb";

/// What the system package list says about the app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum AppPresence {
    /// The app package is in the list.
    Installed,
    /// The list was read, holds packages, and the app package is not in it.
    Missing,
    /// The list cannot be read or holds no package.
    Unknown,
}

/// Reads the package list text and finds the app package in it.
pub(crate) fn presence_in(text: &str, package: &str) -> AppPresence {
    let entries = parse_packages_list(text);
    if entries.is_empty() {
        AppPresence::Unknown
    } else if entries.iter().any(|entry| entry.name == package) {
        AppPresence::Installed
    } else {
        AppPresence::Missing
    }
}

/// Reads the package list at `path` and finds the app package in it.
pub(crate) fn presence(path: &Path, package: &str) -> AppPresence {
    match read_packages_list(path) {
        Ok(text) => presence_in(&text, package),
        Err(err) => {
            log::debug!("uninstall watch: the package list was not read: {err}");
            AppPresence::Unknown
        }
    }
}

/// What the phone shows about a priv-app copy of the app. A priv-app copy of the app (from the
/// boot module) keeps the package in the package list after the user removed the app: the
/// package manager falls back to the system copy.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct SystemCopyEvidence {
    /// The data folder of the app exists.
    pub(crate) data_present: bool,
    /// A copy of the app that the user installed (an update) exists.
    pub(crate) user_copy_present: bool,
    /// The bridge state folder holds the journal or the stock snapshot, so the app ran before.
    pub(crate) app_ran_before: bool,
}

/// Counts "only the system copy is left and its data is cleared" as uninstalled. The package
/// list still names the package then, so [`presence`] says [`AppPresence::Installed`]. The app is
/// gone when it ran before (the state folder proves it), no user copy is left and no data folder
/// is left. A system copy that never ran has no data folder either, so without the state folder
/// evidence the app stays "installed": the bridge never cleans up on a guess.
pub(crate) fn refine_presence(presence: AppPresence, evidence: SystemCopyEvidence) -> AppPresence {
    if presence == AppPresence::Installed
        && evidence.app_ran_before
        && !evidence.data_present
        && !evidence.user_copy_present
    {
        AppPresence::Missing
    } else {
        presence
    }
}

/// Watches the package list for the app package.
pub(crate) struct PackageWatch<'a> {
    /// Reads the presence now.
    pub(crate) read: &'a dyn Fn() -> AppPresence,
    /// Blocks until the package list changed. False when the watch cannot go on (no inotify,
    /// a read error) or the daemon was asked to stop; the watch then ends.
    pub(crate) changed: &'a mut dyn FnMut() -> bool,
}

impl PackageWatch<'_> {
    /// Returns true when the app is gone: a read of a valid list does not hold it. Returns false
    /// when the watch ended first. The first read runs at once; later reads run only after a
    /// change of the list.
    pub(crate) fn wait_until_gone(&mut self) -> bool {
        loop {
            if (self.read)() == AppPresence::Missing {
                return true;
            }
            if !(self.changed)() {
                return false;
            }
        }
    }
}

/// Creates the remove marker in the module folder at `module_dir` when the folder exists. True
/// when the marker is there afterwards; false when there is no module.
pub(crate) fn mark_module_for_removal(module_dir: &Path) -> bool {
    if !module_dir.is_dir() {
        log::info!("uninstall: no boot module to remove");
        return false;
    }
    let marker = module_dir.join(REMOVE_MARKER);
    match std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&marker)
    {
        Ok(_) => {
            log::info!("uninstall: the boot module is marked for removal");
            true
        }
        Err(err) => {
            log::warn!("uninstall: the boot module was not marked for removal: {err}");
            false
        }
    }
}

/// The outcome of the clean-up, set once.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Cleanup {
    /// True when every revert worked. Then the state folder is deleted. Otherwise the journal, the
    /// stock snapshot, the backups and the restore reports stay.
    pub(crate) reverted: bool,
}

static DONE: OnceLock<Cleanup> = OnceLock::new();

/// Records the outcome of the clean-up. A second call is ignored.
pub(crate) fn mark_done(cleanup: Cleanup) {
    let _ = DONE.set(cleanup);
}

/// True when the state folder at `root` may be deleted: an absolute path inside
/// [`STATE_PARENT`], not that folder itself, with no `.` or `..` part.
pub(crate) fn deletable_state_root(root: &Path) -> bool {
    root.is_absolute()
        && root.starts_with(STATE_PARENT)
        && root != Path::new(STATE_PARENT)
        && root
            .components()
            .all(|part| matches!(part, Component::RootDir | Component::Normal(_)))
}

/// The folders that [`finish`] keeps when a revert failed: the backups and the journal hold the
/// only copy of the stock modem values, and without them there is no way back but a flash. The
/// stock snapshot and the restore reports stay too, so that a new install finds them and
/// finishes the restore.
const KEPT_ON_FAILURE: &[&str] = &["backup", "journal", "stock", "restore"];

/// Runs after the daemon stopped. When the app was uninstalled and every revert worked, it
/// deletes the state folder at `root`. When a revert failed, it deletes everything in the folder
/// except the backups and the journal (the clean-up logged each failure), so that a later
/// restore (the module action, or a new install) can still put the stock values back. Otherwise
/// (the app was not uninstalled) it changes nothing.
pub(crate) fn finish(root: &Path) {
    let Some(cleanup) = DONE.get() else {
        return;
    };
    remove_mdlog_folder(&nj_mdlog::MdlogPaths::system());
    if !deletable_state_root(root) {
        log::warn!("uninstall: the state folder is not inside /data/adb; it stays");
        return;
    }
    if cleanup.reverted {
        match std::fs::remove_dir_all(root) {
            Ok(()) => log::info!("uninstall: the state folder is deleted"),
            Err(err) => log::warn!("uninstall: the state folder was not deleted: {err}"),
        }
        return;
    }
    log::warn!(
        "uninstall: not every change was reverted (see the lines above); the journal, the stock snapshot, the backups and the restore reports stay"
    );
    delete_except(root, KEPT_ON_FAILURE);
    // A new install finds the marker and takes the snapshot as carried over.
    if let Err(err) = nj_restore::stock::service::mark_kept(root) {
        log::warn!("uninstall: the kept marker was not written: {err}");
    }
}

/// Removes the folder of the logger under `/data/local/tmp`: the RAM mount first, then the folder
/// `nightjar-mast` that holds the mask file. No link is followed: a link or a foreign folder in
/// the place of the logger folder stays, and the failure is logged once.
fn remove_mdlog_folder(paths: &nj_mdlog::MdlogPaths) {
    match nj_mdlog::remove_logger_folder(paths) {
        Ok(()) => log::info!("uninstall: the logger folder is deleted"),
        Err(err) => log::warn!("uninstall: the logger folder was not fully deleted: {err}"),
    }
}

/// Deletes every entry of the folder at `root` except the ones named in `keep`. A link is removed
/// as a link and never followed. Each failure is logged and does not stop the others.
fn delete_except(root: &Path, keep: &[&str]) {
    let entries = match std::fs::read_dir(root) {
        Ok(entries) => entries,
        Err(err) => {
            log::warn!("uninstall: the state folder cannot be listed: {err}");
            return;
        }
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        if keep.iter().any(|kept| name == *kept) {
            log::info!("uninstall: {} stays", name.to_string_lossy());
            continue;
        }
        let path = entry.path();
        let is_dir = entry.file_type().is_ok_and(|kind| kind.is_dir());
        let removed = if is_dir {
            std::fs::remove_dir_all(&path)
        } else {
            std::fs::remove_file(&path)
        };
        if let Err(err) = removed {
            log::warn!(
                "uninstall: {} was not deleted: {err}",
                name.to_string_lossy()
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use std::cell::{Cell, RefCell};
    use std::collections::VecDeque;
    use std::path::PathBuf;

    use super::*;

    const APP: &str = "dev.nightjar.mast";
    const LIST: &str = "dev.nightjar.mast 10123 0 /data/user/0/dev.nightjar.mast default:targetSdkVersion=35 3003 0 1 @system\n\
                        com.example.other 10200 0 /data/user/0/com.example.other default:targetSdkVersion=35 none 0 1 @null\n";
    const LIST_WITHOUT_APP: &str = "com.example.other 10200 0 /data/user/0/com.example.other default:targetSdkVersion=35 none 0 1 @null\n";

    #[test]
    fn presence_reads_the_list() {
        assert_eq!(presence_in(LIST, APP), AppPresence::Installed);
        assert_eq!(presence_in(LIST_WITHOUT_APP, APP), AppPresence::Missing);
        assert_eq!(presence_in("", APP), AppPresence::Unknown);
        assert_eq!(presence_in("garbage", APP), AppPresence::Unknown);
    }

    #[test]
    fn an_unreadable_list_is_unknown() {
        let path = PathBuf::from("/nonexistent/nightjar/packages.list");
        assert_eq!(presence(&path, APP), AppPresence::Unknown);
    }

    /// Runs the watch over `reads`. Each read after the first waits for one change; the watch
    /// ends after `changes` changes. Returns whether the app is gone and the number of reads.
    fn watch_with(reads: &[AppPresence], changes: usize) -> (bool, usize) {
        let queue = RefCell::new(reads.iter().copied().collect::<VecDeque<_>>());
        let count = Cell::new(0usize);
        let mut left = changes;
        let mut changed = || {
            if left == 0 {
                return false;
            }
            left = left.saturating_sub(1);
            true
        };
        let read = || {
            count.set(count.get().saturating_add(1));
            queue
                .borrow_mut()
                .pop_front()
                .unwrap_or(AppPresence::Installed)
        };
        let mut watch = PackageWatch {
            read: &read,
            changed: &mut changed,
        };
        let gone = watch.wait_until_gone();
        (gone, count.get())
    }

    #[test]
    fn one_read_of_a_valid_list_without_the_app_means_it_is_gone() {
        let (gone, reads) = watch_with(&[AppPresence::Missing, AppPresence::Missing], 10);
        assert!(gone);
        assert_eq!(reads, 1, "no wait and no second read");
    }

    #[test]
    fn an_unreadable_list_then_a_valid_one_without_the_app_is_gone_after_the_change() {
        let (gone, reads) = watch_with(&[AppPresence::Unknown, AppPresence::Missing], 3);
        assert!(gone);
        assert_eq!(reads, 2);
    }

    #[test]
    fn unknown_reads_never_mean_gone() {
        let (gone, _) = watch_with(&[AppPresence::Unknown; 8], 6);
        assert!(!gone);
    }

    #[test]
    fn a_late_uninstall_is_found() {
        let reads = [
            AppPresence::Installed,
            AppPresence::Installed,
            AppPresence::Missing,
            AppPresence::Missing,
        ];
        let (gone, _) = watch_with(&reads, 10);
        assert!(gone);
    }

    #[test]
    fn without_a_change_the_list_is_read_once() {
        // The app goes away later, but no change event comes: the watch reads only at start.
        let (gone, reads) = watch_with(&[AppPresence::Installed, AppPresence::Missing], 0);
        assert!(!gone);
        assert_eq!(reads, 1);
    }

    #[test]
    fn only_folders_inside_data_adb_are_deletable() {
        assert!(deletable_state_root(Path::new("/data/adb/nightjar-mast")));
        assert!(!deletable_state_root(Path::new("/data/adb")));
        assert!(!deletable_state_root(Path::new("/data/adb/")));
        assert!(!deletable_state_root(Path::new("/data/local/tmp/nightjar")));
        assert!(!deletable_state_root(Path::new("/data/adb/../system")));
        assert!(!deletable_state_root(Path::new("data/adb/nightjar-mast")));
    }

    #[test]
    fn a_missing_module_is_not_marked() {
        assert!(!mark_module_for_removal(Path::new(
            "/nonexistent/nightjar/modules/nightjar_mast"
        )));
    }

    #[test]
    fn the_marker_is_made_in_the_module_folder() -> Result<(), std::io::Error> {
        let dir = std::env::temp_dir().join(format!("nj-uninstall-{}", std::process::id()));
        std::fs::create_dir_all(&dir)?;
        assert!(mark_module_for_removal(&dir));
        assert!(dir.join(REMOVE_MARKER).is_file());
        std::fs::remove_dir_all(&dir)
    }

    #[test]
    fn a_failed_revert_keeps_the_backups_and_the_journal_and_deletes_the_rest()
    -> Result<(), std::io::Error> {
        let dir = std::env::temp_dir().join(format!("nj-uninstall-keep-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(dir.join("backup").join("1700000000000"))?;
        std::fs::create_dir_all(dir.join("journal"))?;
        std::fs::create_dir_all(dir.join("run"))?;
        std::fs::write(dir.join("journal").join("mutations.log"), b"x")?;
        std::fs::write(dir.join("app.pin"), b"pin")?;
        std::fs::write(dir.join("run").join("bridge.lock"), b"")?;

        delete_except(&dir, KEPT_ON_FAILURE);

        assert!(dir.join("backup").join("1700000000000").is_dir());
        assert!(dir.join("journal").join("mutations.log").is_file());
        assert!(!dir.join("run").exists());
        assert!(!dir.join("app.pin").exists());
        std::fs::remove_dir_all(&dir)
    }

    #[test]
    fn a_failed_revert_also_keeps_the_stock_snapshot_and_the_restore_reports()
    -> Result<(), std::io::Error> {
        let dir = std::env::temp_dir().join(format!("nj-uninstall-stock-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(dir.join("stock"))?;
        std::fs::create_dir_all(dir.join("restore"))?;
        std::fs::create_dir_all(dir.join("overlay"))?;
        std::fs::write(dir.join("stock").join("snapshot.json"), b"{}")?;
        std::fs::write(dir.join("restore").join("restore-1.json"), b"{}")?;

        delete_except(&dir, KEPT_ON_FAILURE);

        assert!(dir.join("stock").join("snapshot.json").is_file());
        assert!(dir.join("restore").join("restore-1.json").is_file());
        assert!(!dir.join("overlay").exists());
        std::fs::remove_dir_all(&dir)
    }

    fn evidence(data: bool, user_copy: bool, ran: bool) -> SystemCopyEvidence {
        SystemCopyEvidence {
            data_present: data,
            user_copy_present: user_copy,
            app_ran_before: ran,
        }
    }

    #[test]
    fn only_a_system_copy_with_cleared_data_counts_as_uninstalled() {
        let gone = refine_presence(AppPresence::Installed, evidence(false, false, true));
        assert_eq!(gone, AppPresence::Missing);
    }

    #[test]
    fn data_or_a_user_copy_or_no_history_keeps_the_app_installed() {
        for e in [
            evidence(true, false, true),
            evidence(false, true, true),
            // A system copy that never ran has no data folder either: not a guess to clean up.
            evidence(false, false, false),
        ] {
            assert_eq!(
                refine_presence(AppPresence::Installed, e),
                AppPresence::Installed
            );
        }
    }

    #[test]
    fn other_presences_pass_through_the_refinement() {
        for presence in [AppPresence::Missing, AppPresence::Unknown] {
            assert_eq!(
                refine_presence(presence, evidence(false, false, true)),
                presence
            );
        }
    }
}
