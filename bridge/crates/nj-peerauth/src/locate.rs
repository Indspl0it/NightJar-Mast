//! Finds the installed base APK of a package under `/data/app`.
//!
//! Android 11 and later install an app to `/data/app/~~<random>/<package>-<random>/base.apk`.
//! Android 10 and earlier use `/data/app/<package>-<random>/base.apk`. Both layouts are read.
//! While an update installs, two directories can exist for one package. The caller checks every
//! APK that this module returns, so each one must carry the pinned certificate.
//!
//! This module returns paths only. It does not decide whether a path is safe to read: the
//! caller opens each path without following symbolic links and checks the opened file
//! (see `auth`). That removes the gap between a check here and the open there.
//!
//! Install directories that are symbolic links are not entered. A package name must pass
//! [`is_valid_package_name`](crate::packages::is_valid_package_name), so it cannot hold a path
//! separator. Package names cannot hold `-`, so the prefix `<package>-` matches one package only.
//!
//! Only `base.apk` is checked. The package manager requires every split APK of a package to
//! have the same signer as the base APK, so the base APK names the signer of the whole app.
//!
//! An app can be removed while the scan runs. An entry that disappears (`NotFound`) is
//! skipped. Only an error on the top-level directory, or any other error, fails the scan.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use crate::packages::is_valid_package_name;

/// Root directory of installed apps on Android.
pub const DATA_APP_DIR: &str = "/data/app";
/// File name of the base APK inside an install directory.
pub const BASE_APK: &str = "base.apk";
/// Largest number of entries read from one directory.
pub const MAX_DIR_ENTRIES: usize = 100_000;

fn too_many_entries() -> io::Error {
    io::Error::other("too many directory entries")
}

/// Converts a `NotFound` error to `None` (the entry disappeared) and keeps any other result.
fn skip_vanished<T>(result: io::Result<T>) -> io::Result<Option<T>> {
    match result {
        Ok(value) => Ok(Some(value)),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(err) => Err(err),
    }
}

/// Adds `install_dir/base.apk` when an entry with that name exists, of any file type. The
/// caller rejects anything that is not a regular file when it opens the path.
fn push_base_apk(install_dir: &Path, found: &mut Vec<PathBuf>) -> io::Result<()> {
    let apk = install_dir.join(BASE_APK);
    if skip_vanished(fs::symlink_metadata(&apk))?.is_some() {
        found.push(apk);
    }
    Ok(())
}

/// True when `entry` is a real directory (not a symbolic link). `None` when it disappeared.
fn is_real_dir(entry: &fs::DirEntry) -> io::Result<Option<bool>> {
    Ok(skip_vanished(entry.file_type())?.map(|file_type| file_type.is_dir()))
}

/// Scans one `~~<random>` directory for `<package>-*` install directories.
fn scan_random_dir(dir: &Path, prefix: &str, found: &mut Vec<PathBuf>) -> io::Result<()> {
    let Some(entries) = skip_vanished(fs::read_dir(dir))? else {
        return Ok(());
    };
    for (index, inner) in entries.enumerate() {
        if index >= MAX_DIR_ENTRIES {
            return Err(too_many_entries());
        }
        let Some(inner) = skip_vanished(inner)? else {
            continue;
        };
        if is_real_dir(&inner)? != Some(true) {
            continue;
        }
        if inner
            .file_name()
            .to_str()
            .is_some_and(|n| n.starts_with(prefix))
        {
            push_base_apk(&inner.path(), found)?;
        }
    }
    Ok(())
}

/// Returns the path of every installed `base.apk` of `package` under `data_app`.
///
/// Returns an empty list for a package name that is not valid. Fails when `data_app` cannot be
/// read.
pub fn find_installed_apks(data_app: &Path, package: &str) -> io::Result<Vec<PathBuf>> {
    let mut found = Vec::new();
    if !is_valid_package_name(package) {
        return Ok(found);
    }
    let prefix = format!("{package}-");
    for (index, entry) in fs::read_dir(data_app)?.enumerate() {
        if index >= MAX_DIR_ENTRIES {
            return Err(too_many_entries());
        }
        let Some(entry) = skip_vanished(entry)? else {
            continue;
        };
        if is_real_dir(&entry)? != Some(true) {
            continue;
        }
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        if name.starts_with(&prefix) {
            push_base_apk(&entry.path(), &mut found)?;
        } else if name.starts_with("~~") {
            scan_random_dir(&entry.path(), &prefix, &mut found)?;
        }
    }
    found.sort();
    Ok(found)
}
