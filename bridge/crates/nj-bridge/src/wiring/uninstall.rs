//! Wiring of the clean-up after the app is uninstalled.
//!
//! [`register`] adds one start step, `uninstall`. It starts the watch thread and returns at
//! once. The thread reads the system package list once, then sleeps in an inotify read on its
//! folder and reads the list again only when the package manager replaces it (`IN_MOVED_TO`)
//! or writes it in place (`IN_CLOSE_WRITE`) ([`crate::uninstall::PackageWatch`]). There is no
//! poll. Without inotify the list is checked at start only. When the app package is gone, it:
//!
//! 1. marks the boot module for removal, so the module never starts the bridge again;
//! 2. runs the one restore that `restore-all` runs ([`super::wiring_restore`]): it reverts every
//!    open mutation log entry through the guarded writer by the restore plan (modem and EFS
//!    values first, then allowed network types; a value that a person changed
//!    after NightJar stays; a firmware change is reported), writes the report, and then puts back
//!    every framework setting that the app changed through its root helper and shell
//!    ([`super::wiring_framework`]: allowed network types of each reason, null ciphering,
//!    transparency, 5G standalone, IMS, settings, packages) and clears the `persist.nightjar.mast`
//!    properties;
//! 3. removes every NightJar firewall chain, also the chains of the module, IPv4 and IPv6;
//! 4. records the outcome and stops the daemon. `main` then runs [`crate::uninstall::finish`]: it
//!    deletes the state folder when every revert worked. When one failed, it keeps `journal/`,
//!    `stock/`, `backup/` and `restore/` and deletes the rest, so that a new install finds them
//!    and finishes the restore.
//!
//! The 2G network types are not turned on for every SIM at uninstall: that would change a setting
//! that NightJar never changed. The journal and the framework revert store hold what NightJar did.
//!
//! Reverts never wait for a call. A failed step does not stop the next
//! one. The bridge never restarts after the clean-up: the module is marked for removal, and
//! nothing else starts the bridge without the app.

use std::mem::MaybeUninit;
use std::os::fd::OwnedFd;
use std::path::Path;

use log::{info, warn};
use nj_core::BridgeError;
use nj_peerauth::packages::PACKAGES_LIST_PATH;
use rustix::fs::inotify::{self, CreateFlags, Reader, WatchFlags};

use super::wiring_firewall::daemon_service;
use super::wiring_ipc::APP_PACKAGE;
use super::wiring_restore::restore_all_command;
use super::{Registry, SinkContext};
use super::wiring_framework::installed_package;
use crate::uninstall::{
    AppPresence, Cleanup, MODULE_DIR, PackageWatch, SystemCopyEvidence, mark_done,
    mark_module_for_removal, presence, refine_presence,
};

/// The name of the start step.
const STEP_NAME: &str = "uninstall";

/// Registers the uninstall watch start step.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_start(STEP_NAME, start);
}

fn start(ctx: &SinkContext) -> Result<(), BridgeError> {
    let state_dir = ctx.state_dir.clone();
    let shutdown = ctx.shutdown.clone();
    std::thread::Builder::new()
        .name("nj-uninstall".to_owned())
        .spawn(move || {
            let read = || {
                let listed = presence(Path::new(PACKAGES_LIST_PATH), APP_PACKAGE);
                if listed == AppPresence::Installed {
                    // The boot module can hold a priv-app copy that keeps the package listed.
                    refine_presence(listed, system_copy_evidence(&state_dir))
                } else {
                    listed
                }
            };
            let list = Path::new(PACKAGES_LIST_PATH);
            let watch_fd = open_list_watch(list);
            let mut buf = vec![MaybeUninit::<u8>::uninit(); EVENT_BUF_LEN];
            let mut changed = || match &watch_fd {
                Some(fd) => {
                    let again = wait_list_change(fd, &mut buf, list) && !shutdown.is_triggered();
                    if again {
                        // A package was installed, updated or removed: scan the modem clients.
                        nj_sockaudit::scan_hub().notify();
                    }
                    again
                }
                None => false,
            };
            let mut watch = PackageWatch {
                read: &read,
                changed: &mut changed,
            };
            if !watch.wait_until_gone() {
                return;
            }
            let cleanup = clean_up(&state_dir);
            mark_done(cleanup);
            shutdown.trigger("app uninstalled");
        })
        .map(|_| ())
        .map_err(|err| BridgeError::io("start the uninstall watch", err))
}

/// What the phone shows about a system copy of the app, read when the package list still names the
/// app: its data folder, a copy that the user installed, and the state folder history.
fn system_copy_evidence(state_dir: &Path) -> SystemCopyEvidence {
    let data_folders = [
        format!("/data/data/{APP_PACKAGE}"),
        format!("/data/user/0/{APP_PACKAGE}"),
    ];
    SystemCopyEvidence {
        data_present: data_folders.iter().any(|folder| Path::new(folder).exists()),
        user_copy_present: installed_package().is_some(),
        app_ran_before: state_dir.join("stock").exists() || state_dir.join("journal").exists(),
    }
}

/// The size of the inotify event buffer: room for many events with a file name.
const EVENT_BUF_LEN: usize = 4096;

/// Opens an inotify watch on the folder of the package list, for files moved into it and files
/// closed after a write. `None` when inotify is not available; the list is then checked at start
/// only.
fn open_list_watch(list: &Path) -> Option<OwnedFd> {
    let dir = list.parent()?;
    let fd = match inotify::init(CreateFlags::CLOEXEC) {
        Ok(fd) => fd,
        Err(err) => {
            warn!("uninstall watch: no inotify ({err}); the app is checked at start only");
            return None;
        }
    };
    match inotify::add_watch(&fd, dir, WatchFlags::MOVED_TO | WatchFlags::CLOSE_WRITE) {
        Ok(_) => Some(fd),
        Err(err) => {
            warn!("uninstall watch: the package folder is not watched ({err}); start check only");
            None
        }
    }
}

/// Blocks until an event names the package list file. False on a read error, which ends the
/// watch.
fn wait_list_change(fd: &OwnedFd, buf: &mut [MaybeUninit<u8>], list: &Path) -> bool {
    let Some(name) = list.file_name() else {
        return false;
    };
    let name = name.as_encoded_bytes();
    let mut reader = Reader::new(fd, buf);
    loop {
        match reader.next() {
            Ok(event) => {
                if event
                    .file_name()
                    .is_some_and(|file| file.to_bytes() == name)
                {
                    return true;
                }
            }
            Err(rustix::io::Errno::INTR) => {}
            Err(err) => {
                warn!("uninstall watch: the inotify read failed ({err}); the watch ends");
                return false;
            }
        }
    }
}

/// Runs every clean-up step. Each step runs also when an earlier one failed.
fn clean_up(state_dir: &Path) -> Cleanup {
    warn!("uninstall: the app is not installed any more; NightJar removes all its changes");
    // The module is removed also when the restore is incomplete: the journal, the stock
    // snapshot, the backups and the restore reports stay for a later run.
    mark_module_for_removal(Path::new(MODULE_DIR));

    // One restore for every path: the open mutation log entries by the plan (modem layer first,
    // a value that a person changed later left alone), then the framework revert store and the
    // hook kill switch properties. Nothing waits for a call.
    let reverted = match restore_all_command(state_dir) {
        Ok(()) => true,
        Err(err) => {
            warn!("uninstall: not every change was reverted: {err}");
            false
        }
    };

    if daemon_service(state_dir).teardown_all() {
        info!("uninstall: every NightJar firewall chain is removed");
    } else {
        warn!("uninstall: not every NightJar firewall chain was removed");
    }

    Cleanup { reverted }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn register_adds_the_uninstall_start_step() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty());
        assert_eq!(registry.starts().len(), 1);
    }
}
