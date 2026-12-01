//! The active profile: loaded at boot, replaced only by a valid `Configure`.

use std::sync::Arc;

use nj_proto::v1::Configure;

use crate::error::ProfileError;
use crate::model::{ActiveProfile, Origin};
use crate::parse::parse_verified;
use crate::store::{AppBinding, ProfileStore};
use crate::verify::ProfileVerifier;

/// The first Android app UID (`Process.FIRST_APPLICATION_UID`).
pub const FIRST_APP_ID: u32 = 10_000;
/// The last Android app UID (`Process.LAST_APPLICATION_UID`).
pub const LAST_APP_ID: u32 = 19_999;
/// UIDs per Android user (`UserHandle.PER_USER_RANGE`).
pub const PER_USER_RANGE: u32 = 100_000;

/// The most message database digests one `Configure` may carry. A profile names at most 8.
pub const MAX_QDB_DIGESTS: usize = 8;

/// What a successful `Configure` did.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ConfigureOutcome {
    /// The profile was stored and is active now.
    Applied(Arc<ActiveProfile>),
    /// The same profile, signature and app binding were already active and stored. Nothing was
    /// written, so a reconnecting app does not wear the flash.
    AlreadyActive(Arc<ActiveProfile>),
}

impl ConfigureOutcome {
    /// The profile that is active after the call.
    pub fn profile(&self) -> &Arc<ActiveProfile> {
        match self {
            Self::Applied(profile) | Self::AlreadyActive(profile) => profile,
        }
    }
}

/// What the boot load found.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum BootOutcome {
    /// No profile was ever stored. The generic profile is active with writes disabled.
    NothingStored,
    /// The stored profile passed the signature check and is active. It can still be the
    /// generic fallback when its fields are not valid.
    Loaded,
    /// The stored profile could not be used. The generic profile is active with writes
    /// disabled until the app sends `Configure` again.
    Refused(String),
}

/// The active profile and its cache.
///
/// Every method takes `&mut self`, so the owner serializes calls, for example with a mutex.
/// Readers take an [`Arc`] snapshot with [`ProfileCache::active`] and never block a change.
#[derive(Debug)]
pub struct ProfileCache {
    verifier: ProfileVerifier,
    store: ProfileStore,
    active: Arc<ActiveProfile>,
    stored: Option<Stored>,
}

/// What is on disk now, as far as this cache knows.
#[derive(Clone, Debug, PartialEq, Eq)]
struct Stored {
    profile: Vec<u8>,
    signature: Vec<u8>,
    app: AppBinding,
}

impl ProfileCache {
    /// Loads the stored profile, checks its signature again and makes it active. Any problem
    /// gives the generic profile with writes disabled. Never fails.
    pub fn boot(verifier: ProfileVerifier, store: ProfileStore) -> (Self, BootOutcome) {
        let mut cache = Self {
            verifier,
            store,
            active: Arc::new(ActiveProfile::no_profile(Vec::new())),
            stored: None,
        };
        let outcome = match cache.store.load() {
            Ok(None) => BootOutcome::NothingStored,
            Ok(Some(stored)) => match cache.verifier.verify(&stored.profile, &stored.signature) {
                Ok(()) => {
                    cache.active = Arc::new(parse_verified(&stored.profile));
                    cache.stored = Some(Stored {
                        profile: stored.profile,
                        signature: stored.signature,
                        app: stored.app,
                    });
                    BootOutcome::Loaded
                }
                Err(err) => cache.refuse_stored(&err),
            },
            Err(err) => cache.refuse_stored(&err),
        };
        (cache, outcome)
    }

    fn refuse_stored(&mut self, err: &ProfileError) -> BootOutcome {
        let message = format!("the stored profile is not used: {err}");
        self.active = Arc::new(ActiveProfile::no_profile(vec![message.clone()]));
        BootOutcome::Refused(message)
    }

    /// The active profile.
    pub fn active(&self) -> Arc<ActiveProfile> {
        Arc::clone(&self.active)
    }

    /// The app that sent the active profile, or `None` when no stored profile is active.
    pub fn app(&self) -> Option<AppBinding> {
        self.stored.as_ref().map(|stored| stored.app)
    }

    /// Handles a `Configure` message.
    ///
    /// The checks run in this order: the app UID, the certificate pin and the database digest
    /// shapes; then the signature, before any byte of the profile is parsed; then the parse;
    /// then that every database digest in the message is one the signed profile lists. Then the
    /// cache files are written and the new profile becomes active.
    ///
    /// On any error the previous profile stays active. When a write fails part way, the next
    /// boot finds the mixed files and starts without a stored profile, with writes disabled.
    pub fn configure(&mut self, configure: &Configure) -> Result<ConfigureOutcome, ProfileError> {
        let app = check_app(configure)?;
        check_digest_shapes(configure)?;
        self.verifier
            .verify(&configure.profile_bytes, &configure.profile_sig)?;

        let unchanged = self.stored.as_ref().is_some_and(|stored| {
            stored.profile == configure.profile_bytes
                && stored.signature == configure.profile_sig
                && stored.app == app
        });
        if unchanged {
            return Ok(ConfigureOutcome::AlreadyActive(self.active()));
        }

        let parsed = parse_verified(&configure.profile_bytes);
        check_digests_in_profile(configure, &parsed)?;

        self.store
            .save(&configure.profile_bytes, &configure.profile_sig, &app)?;
        self.active = Arc::new(parsed);
        self.stored = Some(Stored {
            profile: configure.profile_bytes.clone(),
            signature: configure.profile_sig.clone(),
            app,
        });
        Ok(ConfigureOutcome::Applied(self.active()))
    }
}

/// Checks the app UID and the certificate pin.
fn check_app(configure: &Configure) -> Result<AppBinding, ProfileError> {
    let uid = configure.app_uid;
    let app_id = uid.checked_rem(PER_USER_RANGE).unwrap_or(0);
    if !(FIRST_APP_ID..=LAST_APP_ID).contains(&app_id) {
        return Err(ProfileError::BadAppUid { uid });
    }
    let cert_pin: [u8; 32] =
        configure
            .cert_pin
            .as_slice()
            .try_into()
            .map_err(|_| ProfileError::CertPinLength {
                len: configure.cert_pin.len(),
            })?;
    if cert_pin == [0u8; 32] {
        return Err(ProfileError::CertPinUnset);
    }
    Ok(AppBinding {
        app_uid: uid,
        cert_pin,
    })
}

/// Checks the shape of every database digest in the message.
fn check_digest_shapes(configure: &Configure) -> Result<(), ProfileError> {
    if !configure.qdb_sha256.is_empty() && configure.qdb_sha256.len() != 32 {
        return Err(ProfileError::BadQdbDigest {
            detail: "qdb_sha256 is not 32 bytes",
        });
    }
    if configure.qdbs.len() > MAX_QDB_DIGESTS {
        return Err(ProfileError::BadQdbDigest {
            detail: "more than 8 database digests",
        });
    }
    for digest in &configure.qdbs {
        if digest.guid.len() != 16 {
            return Err(ProfileError::BadQdbDigest {
                detail: "a database GUID is not 16 bytes",
            });
        }
        if digest.sha256.len() != 32 {
            return Err(ProfileError::BadQdbDigest {
                detail: "a database digest is not 32 bytes",
            });
        }
    }
    Ok(())
}

/// Checks that every database digest in the message is one that the signed profile lists. A
/// profile that is not fully valid (the generic fallback) lists no database, so it accepts no
/// digest: the unsigned fields of the message can never choose a database by themselves. Empty
/// digest fields are always accepted.
fn check_digests_in_profile(
    configure: &Configure,
    parsed: &ActiveProfile,
) -> Result<(), ProfileError> {
    if parsed.origin != Origin::Signed {
        if !configure.qdb_sha256.is_empty() {
            return Err(ProfileError::QdbNotInProfile { index: 0 });
        }
        if !configure.qdbs.is_empty() {
            return Err(ProfileError::QdbNotInProfile { index: 1 });
        }
        return Ok(());
    }
    let listed = parsed
        .profile
        .qdb
        .as_ref()
        .map(|qdb| qdb.qdbs.as_slice())
        .unwrap_or_default();
    if !configure.qdb_sha256.is_empty()
        && !listed
            .iter()
            .any(|entry| entry.sha256.as_slice() == configure.qdb_sha256.as_slice())
    {
        return Err(ProfileError::QdbNotInProfile { index: 0 });
    }
    for (position, digest) in configure.qdbs.iter().enumerate() {
        let found = listed.iter().any(|entry| {
            entry.guid.as_slice() == digest.guid.as_slice()
                && entry.sha256.as_slice() == digest.sha256.as_slice()
        });
        if !found {
            return Err(ProfileError::QdbNotInProfile {
                index: position.saturating_add(1),
            });
        }
    }
    Ok(())
}
