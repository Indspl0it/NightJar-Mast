//! Boot mode: the daemon that the boot module starts before the first unlock.
//!
//! `nightjar-mast-bridge daemon --level l2 --boot` runs before the user unlocks the phone, so the
//! credential-encrypted storage of the app is not readable yet, and the app is not there to send
//! its UID or its profile. [`prepare`] runs once, before the daemon starts its components:
//!
//! * The state folder must be inside [`BOOT_STATE_ROOT`] (`/data/adb`), the root-only folder that
//!   is readable before the first unlock. Any other state folder refuses the boot start, so the
//!   bridge never reads app storage at boot. The bridge reads its stored profile, mask files and
//!   ring from that folder only.
//! * The app UID comes from the command line (`--app-uid`) when the starter gives it. Otherwise,
//!   in boot mode, it comes from `profile/app.json`, which the bridge wrote at the last
//!   `Configure`. [`app_uid`] checks that UID again against the system package list: when the
//!   app was installed again and got a new UID, the list wins; when the app is not installed,
//!   there is no UID and the app socket does not start.
//!
//! The stored signed profile is loaded by the IPC wiring at start, as in every mode, so lookup,
//! profile, database match and the `standard` mask run, and events wait in the ring until the app
//! connects. Without a usable stored profile, the boot daemon logs with the `minimal` mask only
//! ([`minimal_mask_only`]) and makes no write (writes need a signed profile and the app).

use std::fmt;
use std::path::{Component, Path, PathBuf};
use std::sync::OnceLock;

use nj_peerauth::packages::{parse_packages_list, read_packages_list};
use nj_profile::ProfileStore;

use crate::cli::{DaemonOptions, Level};

/// The folder that holds the state folder in boot mode.
pub(crate) const BOOT_STATE_ROOT: &str = "/data/adb";

/// What [`prepare`] found. Set once per process.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct BootSetup {
    /// Started at boot, before the first unlock.
    pub(crate) boot: bool,
    /// The install level of the start.
    pub(crate) level: Level,
    /// The app UID from the command line.
    pub(crate) cli_app_uid: Option<u32>,
    /// The app UID from `profile/app.json`, read in boot mode only.
    pub(crate) stored_app_uid: Option<u32>,
}

/// Why the boot start was refused.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum BootError {
    /// The state folder is not inside [`BOOT_STATE_ROOT`].
    StateDirOutside(PathBuf),
    /// [`prepare`] ran twice.
    AlreadyPrepared,
}

impl fmt::Display for BootError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::StateDirOutside(path) => write!(
                f,
                "boot mode needs a state folder inside {BOOT_STATE_ROOT}, not {}",
                path.display()
            ),
            Self::AlreadyPrepared => f.write_str("boot setup ran twice"),
        }
    }
}

static SETUP: OnceLock<BootSetup> = OnceLock::new();

/// Checks the boot start and records its setup. Runs once, before the daemon components start.
///
/// # Errors
///
/// [`BootError::StateDirOutside`] in boot mode when `state_root` is not inside
/// [`BOOT_STATE_ROOT`], and [`BootError::AlreadyPrepared`] on a second call.
pub(crate) fn prepare(options: &DaemonOptions, state_root: &Path) -> Result<(), BootError> {
    let setup = plan(options, state_root)?;
    log::info!(
        "boot: level {}, boot {}, app uid from {}",
        setup.level.word(),
        setup.boot,
        match (setup.cli_app_uid, setup.stored_app_uid) {
            (Some(_), _) => "the command line",
            (None, Some(_)) => "the stored profile",
            (None, None) => "the package list",
        }
    );
    SETUP.set(setup).map_err(|_| BootError::AlreadyPrepared)
}

/// The setup for `options` and `state_root`, without recording it.
fn plan(options: &DaemonOptions, state_root: &Path) -> Result<BootSetup, BootError> {
    if options.boot && !inside(state_root, Path::new(BOOT_STATE_ROOT)) {
        return Err(BootError::StateDirOutside(state_root.to_path_buf()));
    }
    let stored_app_uid = if options.boot && options.app_uid.is_none() {
        stored_uid(state_root)
    } else {
        None
    };
    Ok(BootSetup {
        boot: options.boot,
        level: options.level,
        cli_app_uid: options.app_uid,
        stored_app_uid,
    })
}

/// True when `path` is an absolute path inside `root` (not `root` itself) with no `..` or `.`
/// part, so it cannot point out of `root`.
fn inside(path: &Path, root: &Path) -> bool {
    if !path.is_absolute() {
        return false;
    }
    if path
        .components()
        .any(|c| matches!(c, Component::ParentDir | Component::CurDir))
    {
        return false;
    }
    path != root && path.starts_with(root)
}

/// The app UID that `profile/app.json` in `state_root` names, or `None` when there is no stored
/// profile or it cannot be read. A read problem is logged.
fn stored_uid(state_root: &Path) -> Option<u32> {
    match ProfileStore::new(state_root).load() {
        Ok(Some(stored)) => Some(stored.app.app_uid),
        Ok(None) => None,
        Err(err) => {
            log::warn!("boot: the stored app binding cannot be read: {err}");
            None
        }
    }
}

/// True when the daemon was started in boot mode.
pub(crate) fn is_boot() -> bool {
    SETUP.get().is_some_and(|setup| setup.boot)
}

/// True when the log transport must use the `minimal` mask only: boot mode without a usable
/// stored signed profile.
pub(crate) fn minimal_mask_only(signed_profile: bool) -> bool {
    is_boot() && !signed_profile
}

/// The app UID that the setup gives, checked against the package list at `packages_list` for
/// `package`. `None` when the setup gives none: the caller then reads the package list itself.
pub(crate) fn app_uid(package: &str, packages_list: &Path) -> Option<u32> {
    let setup = SETUP.get()?;
    resolve(setup, package, packages_list)
}

fn resolve(setup: &BootSetup, package: &str, packages_list: &Path) -> Option<u32> {
    if let Some(uid) = setup.cli_app_uid {
        return Some(uid);
    }
    let stored = setup.stored_app_uid?;
    let text = match read_packages_list(packages_list) {
        Ok(text) => text,
        Err(_) => {
            log::warn!("boot: the package list cannot be read; the stored app UID is used");
            return Some(stored);
        }
    };
    let mut listed = parse_packages_list(&text)
        .into_iter()
        .filter(|entry| entry.name == package)
        .map(|entry| entry.uid);
    match (listed.next(), listed.next()) {
        (Some(uid), None) if uid == stored => Some(uid),
        (Some(uid), None) => {
            log::warn!(
                "boot: the app has a new UID since the last Configure; the package list wins"
            );
            Some(uid)
        }
        (None, _) => {
            log::warn!("boot: the app is not installed; the app socket does not start");
            None
        }
        (Some(_), Some(_)) => {
            log::warn!("boot: the app is listed more than once; the stored app UID is not used");
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn options(boot: bool, app_uid: Option<u32>) -> DaemonOptions {
        DaemonOptions {
            level: if boot { Level::L2 } else { Level::L1 },
            boot,
            app_uid,
        }
    }

    fn setup(cli: Option<u32>, stored: Option<u32>) -> BootSetup {
        BootSetup {
            boot: true,
            level: Level::L2,
            cli_app_uid: cli,
            stored_app_uid: stored,
        }
    }

    fn temp_dir(name: &str) -> Result<PathBuf, std::io::Error> {
        let dir = std::env::temp_dir().join(format!("nj-boot-{name}-{}", std::process::id()));
        fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    #[test]
    fn boot_needs_a_state_folder_inside_data_adb() {
        let ok = plan(&options(true, None), Path::new("/data/adb/nightjar-mast"));
        assert!(ok.is_ok());
        for bad in [
            "/data/user/0/dev.nightjar.mast/files",
            "/data/data/dev.nightjar.mast",
            "/sdcard/nightjar",
            "/data/adb",
            "/data/adb/../user/0",
            "data/adb/nightjar-mast",
            "/data/adbx/nightjar",
        ] {
            assert_eq!(
                plan(&options(true, None), Path::new(bad)),
                Err(BootError::StateDirOutside(PathBuf::from(bad))),
                "{bad}"
            );
        }
    }

    #[test]
    fn a_start_that_is_not_at_boot_takes_any_state_folder() {
        let setup = plan(&options(false, Some(10_234)), Path::new("/tmp/nightjar"));
        assert_eq!(
            setup,
            Ok(BootSetup {
                boot: false,
                level: Level::L1,
                cli_app_uid: Some(10_234),
                stored_app_uid: None,
            })
        );
    }

    #[test]
    fn the_command_line_uid_wins() {
        let uid = resolve(
            &setup(Some(10_001), Some(10_002)),
            "dev.nightjar.mast",
            Path::new("/nonexistent/packages.list"),
        );
        assert_eq!(uid, Some(10_001));
    }

    #[test]
    fn no_stored_uid_leaves_the_package_list_to_the_caller() {
        let uid = resolve(
            &setup(None, None),
            "dev.nightjar.mast",
            Path::new("/nonexistent/packages.list"),
        );
        assert_eq!(uid, None);
    }

    #[test]
    fn the_stored_uid_is_checked_against_the_package_list() -> Result<(), std::io::Error> {
        let dir = temp_dir("packages")?;
        let list = dir.join("packages.list");
        let line = |uid: u32| {
            format!(
                "dev.nightjar.mast {uid} 0 /data/user/0/dev.nightjar.mast default:targetSdkVersion=35 3003 0 1 @null\n"
            )
        };

        fs::write(&list, line(10_002))?;
        assert_eq!(
            resolve(&setup(None, Some(10_002)), "dev.nightjar.mast", &list),
            Some(10_002)
        );
        // Installed again with a new UID: the list wins.
        fs::write(&list, line(10_077))?;
        assert_eq!(
            resolve(&setup(None, Some(10_002)), "dev.nightjar.mast", &list),
            Some(10_077)
        );
        // Not installed: no UID.
        fs::write(
            &list,
            "com.example.other 10100 0 /data/user/0/x default 3003 0 1 @null\n",
        )?;
        assert_eq!(
            resolve(&setup(None, Some(10_002)), "dev.nightjar.mast", &list),
            None
        );
        // Listed twice: no UID.
        fs::write(&list, format!("{}{}", line(10_002), line(10_003)))?;
        assert_eq!(
            resolve(&setup(None, Some(10_002)), "dev.nightjar.mast", &list),
            None
        );
        // An unreadable list keeps the stored UID.
        assert_eq!(
            resolve(
                &setup(None, Some(10_002)),
                "dev.nightjar.mast",
                &dir.join("missing.list")
            ),
            Some(10_002)
        );
        let _ = fs::remove_file(&list);
        let _ = fs::remove_dir(&dir);
        Ok(())
    }

    #[test]
    fn no_stored_profile_gives_no_stored_uid() -> Result<(), std::io::Error> {
        let dir = temp_dir("nostore")?;
        assert_eq!(stored_uid(&dir), None);
        let _ = fs::remove_dir(&dir);
        Ok(())
    }

    #[test]
    fn minimal_only_needs_boot_mode() {
        // This test process never ran `prepare`, so it is not in boot mode.
        assert!(!minimal_mask_only(false));
        assert!(!minimal_mask_only(true));
    }
}
