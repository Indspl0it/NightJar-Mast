//! Wiring of the signed profile cache.
//!
//! The profile component adds no transport, decoder, normalizer or sink, so [`register`] adds
//! nothing to the registry. The component is used through [`PROFILE`]:
//!
//! * The daemon start calls [`ProfileService::boot`] with the bridge state directory. It loads
//!   `profile/` and checks the stored signature again.
//! * The `Configure` handler calls [`ProfileService::configure`]. A refused message leaves the
//!   previous profile active, and the handler reports the error to the app.
//! * Readers, for example the F3 setup and the guarded writer, call [`ProfileService::active`].
//!   Before the boot load, it is the generic profile with writes disabled.
//!
//! The data signing key is the compiled-in key, unless the root-written file [`DATA_KEY_FILE`]
//! in the state directory holds another one. The app's launcher writes that file from the
//! installed app, so a debug build, whose data files carry a per-checkout debug key, can
//! configure the bridge. Only root can write the state directory. No path reads app storage.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};

use nj_profile::{
    ActiveProfile, AppBinding, BootOutcome, ConfigureOutcome, ProfileCache, ProfileError,
    ProfileStore, ProfileVerifier,
};
use nj_proto::v1::Configure;

use super::Registry;

/// The profile component adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// Gives the package rules of the runner the device facts of `active`: the uploader packages
/// that the log-upload shield may disable. Called each time the active profile changes, also
/// for the generic profile, so an unknown phone has no listed uploader.
fn publish_package_policy(active: &ActiveProfile) {
    nj_exec::set_package_policy(nj_exec::PackagePolicy::new(
        active.profile.log_uploader_packages.clone(),
    ));
}

/// The profile service of the daemon.
#[allow(
    dead_code,
    reason = "used by the daemon start and the Configure handler, which the IPC task adds"
)]
pub(crate) static PROFILE: ProfileService = ProfileService::new();

/// Holds the profile cache behind a lock.
#[derive(Debug)]
pub(crate) struct ProfileService {
    inner: Mutex<Option<Booted>>,
}

/// A cache and the state directory it was loaded from.
#[derive(Debug)]
struct Booted {
    state_dir: PathBuf,
    cache: ProfileCache,
}

/// What [`ProfileService::configure`] can refuse with besides a profile error.
#[derive(Debug, thiserror::Error)]
#[allow(
    dead_code,
    reason = "returned to the Configure handler, which the IPC task adds"
)]
pub(crate) enum ServiceError {
    /// `Configure` came before the boot load.
    #[error("the profile cache is not loaded yet")]
    NotBooted,
    /// The profile cache refused the message or could not store it.
    #[error(transparent)]
    Profile(#[from] ProfileError),
}

#[allow(
    dead_code,
    reason = "used by the daemon start and the Configure handler, which the IPC task adds"
)]
impl ProfileService {
    /// An empty service. Nothing is loaded until [`ProfileService::boot`].
    pub(crate) const fn new() -> Self {
        Self {
            inner: Mutex::new(None),
        }
    }

    /// Loads the profile cache from `state_dir` with the data signing key. A second call with
    /// the same directory changes nothing and reports [`BootOutcome::Loaded`] or
    /// [`BootOutcome::NothingStored`] for what is active. A call with another directory loads
    /// that directory instead.
    pub(crate) fn boot(&self, state_dir: &Path) -> BootOutcome {
        match data_verifier(state_dir) {
            Ok(verifier) => self.boot_with(state_dir, verifier),
            // The compiled-in key is a fixed valid point and a unit test checks it. This arm
            // keeps the generic profile with writes disabled if that ever breaks.
            Err(err) => {
                *self.lock() = None;
                publish_package_policy(&ActiveProfile::no_profile(Vec::new()));
                BootOutcome::Refused(format!("the data signing key is not usable: {err}"))
            }
        }
    }

    /// [`ProfileService::boot`] with another verifier, for tests and for the launcher's key.
    pub(crate) fn boot_with(&self, state_dir: &Path, verifier: ProfileVerifier) -> BootOutcome {
        let mut inner = self.lock();
        if let Some(booted) = inner.as_ref()
            && booted.state_dir == state_dir
        {
            return if booted.cache.app().is_some() {
                BootOutcome::Loaded
            } else {
                BootOutcome::NothingStored
            };
        }
        let (cache, outcome) = ProfileCache::boot(verifier, ProfileStore::new(state_dir));
        publish_package_policy(&cache.active());
        *inner = Some(Booted {
            state_dir: state_dir.to_path_buf(),
            cache,
        });
        outcome
    }

    /// Handles a `Configure` message. On any error the previous profile stays active.
    pub(crate) fn configure(&self, configure: &Configure) -> Result<ConfigureOutcome, ServiceError> {
        let mut inner = self.lock();
        let booted = inner.as_mut().ok_or(ServiceError::NotBooted)?;
        let outcome = booted.cache.configure(configure)?;
        publish_package_policy(outcome.profile());
        Ok(outcome)
    }

    /// The active profile. The generic profile with writes disabled before the boot load.
    pub(crate) fn active(&self) -> Arc<ActiveProfile> {
        self.lock().as_ref().map_or_else(
            || Arc::new(ActiveProfile::no_profile(Vec::new())),
            |booted| booted.cache.active(),
        )
    }

    /// The app that sent the active profile, or `None`.
    pub(crate) fn app(&self) -> Option<AppBinding> {
        self.lock().as_ref().and_then(|booted| booted.cache.app())
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Option<Booted>> {
        // Every change to the cache replaces whole values, so a panic while the lock was held
        // cannot leave a half-written profile. A poisoned lock still holds a valid value.
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

// The signed paths (valid signature, store, reload) are tested in the nj-profile crate with test
// keys. These tests cover the service around the cache.
/// The file, in the state directory, that holds the app's data signing public key as 64 hex
/// digits (the raw Ed25519 key). See the module notes.
pub const DATA_KEY_FILE: &str = "data.pub";

/// The verifier for profiles: the key in [`DATA_KEY_FILE`] when that file holds a valid key,
/// else the compiled-in key. A file that is present but not a valid key is logged and ignored.
fn data_verifier(state_dir: &Path) -> Result<ProfileVerifier, ProfileError> {
    if let Some(text) = super::wiring_ipc::read_pin_file(&state_dir.join(DATA_KEY_FILE)) {
        match parse_key_hex(&text).map(|key| ProfileVerifier::from_public_key(&key)) {
            Some(Ok(verifier)) => {
                log::info!("profile: the data signing key comes from the installed app");
                return Ok(verifier);
            }
            _ => log::warn!("profile: the data key file is not a valid key and is not used"),
        }
    }
    ProfileVerifier::data_key()
}

/// The 32 bytes of `text`, which must be exactly 64 hex digits.
fn parse_key_hex(text: &str) -> Option<[u8; 32]> {
    let digits = text.as_bytes();
    if digits.len() != 64 {
        return None;
    }
    let mut key = [0u8; 32];
    for (byte, [high, low]) in key.iter_mut().zip(digits.as_chunks::<2>().0) {
        let high = char::from(*high).to_digit(16)?;
        let low = char::from(*low).to_digit(16)?;
        *byte = u8::try_from(high.checked_mul(16)?.checked_add(low)?).ok()?;
    }
    Some(key)
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::sync::atomic::{AtomicU64, Ordering};

    use nj_profile::Origin;
    use nj_profile::store::{ACTIVE_FILE, PROFILE_DIR};

    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    fn temp_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "nj-bridge-profile-{tag}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        if dir.exists() {
            fs::remove_dir_all(&dir)?;
        }
        fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    #[test]
    fn the_data_key_file_replaces_the_built_in_key() -> TestResult {
        let dir = temp_dir("data-key")?;
        let built = ProfileVerifier::data_key()?.public_key();
        assert_eq!(data_verifier(&dir)?.public_key(), built);
        // A valid Ed25519 point that is not the built-in key: the debug key of a test checkout.
        let other = "e22bcf73ab1f5fb0dd89a6dc64888f0df9cd4416f68d1549c546ad08474eae00";
        fs::write(dir.join(DATA_KEY_FILE), format!("{other}\n"))?;
        let key = parse_key_hex(other).ok_or("test key")?;
        assert_eq!(data_verifier(&dir)?.public_key(), key);
        Ok(())
    }

    #[test]
    fn a_broken_data_key_file_keeps_the_built_in_key() -> TestResult {
        let dir = temp_dir("data-key-bad")?;
        let built = ProfileVerifier::data_key()?.public_key();
        for text in ["xyz", "abcd", &"g".repeat(64), &"a".repeat(66)] {
            fs::write(dir.join(DATA_KEY_FILE), text)?;
            assert_eq!(data_verifier(&dir)?.public_key(), built, "{text}");
        }
        Ok(())
    }

    /// A message whose signature is not valid for any key.
    fn forged(profile: &[u8]) -> Configure {
        Configure {
            profile_bytes: profile.to_vec(),
            profile_sig: vec![0; 64],
            qdb_sha256: Vec::new(),
            app_uid: 10_123,
            cert_pin: vec![0xAB; 32],
            qdbs: Vec::new(),
        }
    }

    #[test]
    fn register_adds_nothing() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.transports().is_empty());
        assert!(registry.decoders().is_empty());
        assert!(registry.normalizers().is_empty());
        assert!(registry.sinks().is_empty());
        assert!(registry.errors().is_empty());
    }

    #[test]
    fn before_boot_the_profile_is_generic_and_configure_is_refused() {
        let service = ProfileService::new();
        assert_eq!(service.active().origin, Origin::NoProfile);
        assert!(!service.active().writes_enabled());
        assert!(matches!(
            service.configure(&forged(b"{}")),
            Err(ServiceError::NotBooted)
        ));
        assert_eq!(service.app(), None);
    }

    #[test]
    fn production_boot_refuses_a_bad_signature_and_keeps_the_generic_profile() -> TestResult {
        let state = temp_dir("prodkey")?;
        let service = ProfileService::new();
        assert_eq!(service.boot(&state), BootOutcome::NothingStored);
        assert!(matches!(
            service.configure(&forged(b"{\"profile\":\"x\"}")),
            Err(ServiceError::Profile(ProfileError::BadSignature))
        ));
        let mut unsigned = forged(b"{\"profile\":\"x\"}");
        unsigned.profile_sig.clear();
        assert!(matches!(
            service.configure(&unsigned),
            Err(ServiceError::Profile(ProfileError::Unsigned))
        ));
        assert_eq!(service.active().origin, Origin::NoProfile);
        assert!(!service.active().writes_enabled());
        assert!(!state.join(PROFILE_DIR).join(ACTIVE_FILE).exists());
        Ok(())
    }

    #[test]
    fn boot_refuses_a_stored_profile_that_the_data_key_did_not_sign() -> TestResult {
        let state = temp_dir("stored-forged")?;
        let app = AppBinding {
            app_uid: 10_123,
            cert_pin: [0xAB; 32],
        };
        ProfileStore::new(&state).save(b"{\"profile\":\"x\"}", &[0x5A; 64], &app)?;
        let service = ProfileService::new();
        assert!(matches!(service.boot(&state), BootOutcome::Refused(_)));
        assert_eq!(service.active().origin, Origin::NoProfile);
        assert_eq!(service.app(), None);
        Ok(())
    }

    #[test]
    fn second_boot_with_the_same_directory_keeps_the_cache() -> TestResult {
        let state = temp_dir("twice")?;
        let service = ProfileService::new();
        assert_eq!(service.boot(&state), BootOutcome::NothingStored);
        assert_eq!(service.boot(&state), BootOutcome::NothingStored);
        let other = temp_dir("twice-other")?;
        assert_eq!(service.boot(&other), BootOutcome::NothingStored);
        assert_eq!(service.active().origin, Origin::NoProfile);
        Ok(())
    }
}
