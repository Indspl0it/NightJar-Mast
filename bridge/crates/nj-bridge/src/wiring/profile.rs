//! Wiring of the profile cache.
//!
//! The profile component adds no transport, decoder, normalizer or sink, so [`register`] adds
//! nothing to the registry. The component is used through [`PROFILE`]:
//!
//! * The daemon start calls [`ProfileService::boot`] with the bridge state directory. It loads
//!   `profile/` and parses the stored profile again.
//! * The `Configure` handler calls [`ProfileService::configure`]. A refused message leaves the
//!   previous profile active, and the handler reports the error to the app.
//! * Readers, for example the F3 setup and the guarded writer, call [`ProfileService::active`].
//!   Before the boot load, it is the generic profile with writes disabled.
//!
//! The bridge accepts a profile only from the app connection that passed the peer UID and
//! signing certificate checks. Only root can write the state directory. No path reads app
//! storage.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};

use nj_profile::{
    ActiveProfile, AppBinding, BootOutcome, ConfigureOutcome, ProfileCache, ProfileError,
    ProfileStore,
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

    /// Loads the profile cache from `state_dir`. A second call with the same directory changes
    /// nothing and reports [`BootOutcome::Loaded`] or [`BootOutcome::NothingStored`] for what is
    /// active. A call with another directory loads that directory instead.
    pub(crate) fn boot(&self, state_dir: &Path) -> BootOutcome {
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
        let (cache, outcome) = ProfileCache::boot(ProfileStore::new(state_dir));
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

// The cache paths (parse, store, reload) are tested in the nj-profile crate. These tests cover the
// service around the cache.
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

    /// A message with the given profile bytes and an otherwise valid app binding.
    fn message(profile: &[u8]) -> Configure {
        Configure {
            profile_bytes: profile.to_vec(),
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
            service.configure(&message(b"{}")),
            Err(ServiceError::NotBooted)
        ));
        assert_eq!(service.app(), None);
    }

    #[test]
    fn an_empty_profile_is_refused_and_keeps_the_generic_profile() -> TestResult {
        let state = temp_dir("empty-profile")?;
        let service = ProfileService::new();
        assert_eq!(service.boot(&state), BootOutcome::NothingStored);
        assert!(matches!(
            service.configure(&message(b"")),
            Err(ServiceError::Profile(ProfileError::EmptyProfile))
        ));
        assert_eq!(service.active().origin, Origin::NoProfile);
        assert!(!service.active().writes_enabled());
        assert!(!state.join(PROFILE_DIR).join(ACTIVE_FILE).exists());
        Ok(())
    }

    #[test]
    fn a_profile_with_missing_fields_is_stored_but_gives_the_generic_profile() -> TestResult {
        let state = temp_dir("fallback-profile")?;
        let service = ProfileService::new();
        assert_eq!(service.boot(&state), BootOutcome::NothingStored);
        assert!(matches!(
            service.configure(&message(b"{\"profile\":\"x\"}")),
            Ok(ConfigureOutcome::Applied(_))
        ));
        assert_eq!(service.active().origin, Origin::Fallback);
        assert!(!service.active().writes_enabled());
        assert!(state.join(PROFILE_DIR).join(ACTIVE_FILE).exists());
        Ok(())
    }

    #[test]
    fn boot_loads_a_stored_profile_and_its_app_binding() -> TestResult {
        let state = temp_dir("stored-profile")?;
        let app = AppBinding {
            app_uid: 10_123,
            cert_pin: [0xAB; 32],
        };
        ProfileStore::new(&state).save(b"{\"profile\":\"x\"}", &app)?;
        let service = ProfileService::new();
        assert_eq!(service.boot(&state), BootOutcome::Loaded);
        assert_eq!(service.active().origin, Origin::Fallback);
        assert_eq!(service.app(), Some(app));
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
