//! The profile cache in the bridge state directory, read at boot.
//!
//! Layout, inside `<state_dir>/profile/` (mode `0700` on Unix, files `0600`):
//!
//! * `active.json`: the signed profile bytes, exactly as received.
//! * `active.json.sig`: the 64-byte Ed25519 signature of `active.json`.
//! * `app.json`: the app UID, the app certificate pin and the SHA-256 of `active.json`.
//!
//! A save writes all three files to temporary names, syncs them, renames each one over its final
//! name and then syncs the directory. Each rename is atomic, so after a process kill or a power
//! loss each file is either the old or the new version, never a mix of both. The three files can
//! still come from different saves when the power fails between two renames. The load step finds
//! that case: the signature does not match `active.json`, or the digest in `app.json` does not
//! match it. The bridge then uses no stored profile, with writes disabled, until the app sends
//! `Configure` again.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::error::ProfileError;
use crate::parse::{parse_hex, to_hex};
use crate::verify::{MAX_PROFILE_BYTES, SIGNATURE_LEN};

/// The directory name inside the bridge state directory.
pub const PROFILE_DIR: &str = "profile";
/// The signed profile file.
pub const ACTIVE_FILE: &str = "active.json";
/// The signature file.
pub const SIGNATURE_FILE: &str = "active.json.sig";
/// The app binding file.
pub const APP_FILE: &str = "app.json";

/// The largest `app.json` the loader reads.
const MAX_APP_FILE_BYTES: usize = 4096;

/// The app that sent the active profile.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AppBinding {
    /// The Linux UID of the app.
    pub app_uid: u32,
    /// SHA-256 of the app signing certificate.
    pub cert_pin: [u8; 32],
}

/// The cache files, read back.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredProfile {
    /// The signed profile bytes.
    pub profile: Vec<u8>,
    /// The signature bytes.
    pub signature: Vec<u8>,
    /// The app that sent the profile.
    pub app: AppBinding,
}

/// The `app.json` content.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct AppFile {
    app_uid: u32,
    cert_pin: String,
    profile_sha256: String,
}

/// Reads and writes the profile cache.
#[derive(Clone, Debug)]
pub struct ProfileStore {
    dir: PathBuf,
}

impl ProfileStore {
    /// The store inside the bridge state directory `state_dir`. Touches no file.
    pub fn new(state_dir: &Path) -> Self {
        Self {
            dir: state_dir.join(PROFILE_DIR),
        }
    }

    /// The `profile/` directory.
    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// Stores a verified profile with its signature and app binding. See the module comment
    /// for what survives a crash. The caller checks the signature first. This function does not.
    pub fn save(
        &self,
        profile: &[u8],
        signature: &[u8],
        app: &AppBinding,
    ) -> Result<(), ProfileError> {
        make_private_dir(&self.dir)
            .map_err(|e| ProfileError::io("create the profile directory", e))?;
        let digest: [u8; 32] = Sha256::digest(profile).into();
        let app_json = serde_json::to_vec(&AppFile {
            app_uid: app.app_uid,
            cert_pin: to_hex(&app.cert_pin),
            profile_sha256: to_hex(&digest),
        })
        .map_err(|e| ProfileError::io("encode app.json", io::Error::other(e)))?;

        let files: [(&str, &[u8]); 3] = [
            (SIGNATURE_FILE, signature),
            (ACTIVE_FILE, profile),
            (APP_FILE, &app_json),
        ];
        // All temporary files first, so that no rename starts before every file is on disk.
        for (name, bytes) in files {
            write_synced(&self.temp_path(name), bytes)
                .map_err(|e| ProfileError::io("write a temporary profile file", e))?;
        }
        for (name, _) in files {
            fs::rename(self.temp_path(name), self.dir.join(name))
                .map_err(|e| ProfileError::io("rename a profile file into place", e))?;
        }
        sync_dir(&self.dir).map_err(|e| ProfileError::io("sync the profile directory", e))
    }

    /// Reads the cache. `Ok(None)` when no profile was ever stored (`active.json` is absent).
    /// Removes temporary files that a crash during a save left behind.
    ///
    /// The result is not verified. The caller checks the signature, and this function checks
    /// that `app.json` names the SHA-256 of `active.json`.
    pub fn load(&self) -> Result<Option<StoredProfile>, ProfileError> {
        self.remove_temp_files();
        let profile = match read_bounded(&self.dir.join(ACTIVE_FILE), MAX_PROFILE_BYTES) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(read_error(e)),
        };
        let signature =
            read_bounded(&self.dir.join(SIGNATURE_FILE), SIGNATURE_LEN).map_err(read_error)?;
        let app_bytes =
            read_bounded(&self.dir.join(APP_FILE), MAX_APP_FILE_BYTES).map_err(read_error)?;
        let app_file: AppFile =
            serde_json::from_slice(&app_bytes).map_err(|_| ProfileError::BadStore {
                detail: "app.json is not valid",
            })?;
        let cert_pin = parse_hex::<32>(&app_file.cert_pin).ok_or(ProfileError::BadStore {
            detail: "app.json has a bad certificate pin",
        })?;
        let stored_digest =
            parse_hex::<32>(&app_file.profile_sha256).ok_or(ProfileError::BadStore {
                detail: "app.json has a bad profile digest",
            })?;
        let digest: [u8; 32] = Sha256::digest(&profile).into();
        if digest != stored_digest {
            return Err(ProfileError::BadStore {
                detail: "app.json belongs to another profile",
            });
        }
        Ok(Some(StoredProfile {
            profile,
            signature,
            app: AppBinding {
                app_uid: app_file.app_uid,
                cert_pin,
            },
        }))
    }

    fn temp_path(&self, name: &str) -> PathBuf {
        self.dir.join(format!(".{name}.tmp"))
    }

    /// Removes the fixed temporary file names. Errors are ignored: a left-over temporary file
    /// is overwritten by the next save and never read.
    fn remove_temp_files(&self) {
        for name in [SIGNATURE_FILE, ACTIVE_FILE, APP_FILE] {
            let _ = fs::remove_file(self.temp_path(name));
        }
    }
}

/// Maps a read error. A file that is too large is a damaged store, not an I/O fault.
fn read_error(e: io::Error) -> ProfileError {
    match e.kind() {
        io::ErrorKind::InvalidData => ProfileError::BadStore {
            detail: "a profile file is larger than its limit",
        },
        io::ErrorKind::NotFound => ProfileError::BadStore {
            detail: "a profile file is missing",
        },
        _ => ProfileError::io("read a profile file", e),
    }
}

/// Reads at most `limit` bytes. A longer file is an `InvalidData` error. The read stops at
/// `limit + 1` bytes, so a file that grows during the read cannot use more memory.
fn read_bounded(path: &Path, limit: usize) -> io::Result<Vec<u8>> {
    let file = File::open(path)?;
    let cap = u64::try_from(limit)
        .map_err(io::Error::other)?
        .saturating_add(1);
    let mut bytes = Vec::new();
    file.take(cap).read_to_end(&mut bytes)?;
    if bytes.len() > limit {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "file is larger than its limit",
        ));
    }
    Ok(bytes)
}

/// Writes `bytes` to `path`, replacing any old file, and syncs it.
fn write_synced(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut options = OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path)?;
    file.write_all(bytes)?;
    file.sync_all()
}

/// Creates `dir` with its parents. On Unix the directory gets mode `0700`.
fn make_private_dir(dir: &Path) -> io::Result<()> {
    let mut builder = fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.create(dir)
}

/// Syncs a directory, so that renames inside it survive a power loss. Windows cannot open a
/// directory as a file, and the bridge runs only on Android, so there it does nothing.
fn sync_dir(dir: &Path) -> io::Result<()> {
    #[cfg(unix)]
    File::open(dir)?.sync_all()?;
    #[cfg(not(unix))]
    let _ = dir;
    Ok(())
}
