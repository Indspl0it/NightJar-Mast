//! The full peer check: UID first, then package, APK and signing certificate.

use std::fs::File;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU32, Ordering};

use crate::apk::{ApkError, apk_signer_certificates};
use crate::locate::{DATA_APP_DIR, find_installed_apks};
use crate::packages::{
    PACKAGES_LIST_PATH, PER_USER_RANGE, PackageError, app_id, read_packages_list,
    resolve_single_package,
};
use crate::pin::{CertPin, PinError};

/// App IDs that Android gives to installed apps (`FIRST_APPLICATION_UID` to
/// `LAST_APPLICATION_UID`). Root, system and other platform UIDs are outside this range.
pub const APP_ID_RANGE: std::ops::RangeInclusive<u32> = 10_000..=19_999;

/// Why a peer was rejected. The caller reports every variant as [`AuthReject::HEALTH_CODE`]
/// with [`AuthReject::reason`] as the detail.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum AuthReject {
    /// `SO_PEERCRED` could not be read.
    #[error("cannot read the peer credentials: {0:?}")]
    PeerCredentials(std::io::ErrorKind),
    /// The peer UID is not the app UID.
    #[error("peer UID {actual} is not the app UID {expected}")]
    UidMismatch {
        /// The app UID that the bridge got at start.
        expected: u32,
        /// The peer UID from `SO_PEERCRED`.
        actual: u32,
    },
    /// The UID is not an installed-app UID (for example root or system).
    #[error("UID {0} is not an app UID")]
    NotAppUid(u32),
    /// The package of the peer UID could not be found.
    #[error("package lookup failed: {0}")]
    Package(PackageError),
    /// The peer UID belongs to a package that is not the app package (for example another
    /// suite app signed with the same key).
    #[error("the peer UID belongs to another package")]
    WrongPackage,
    /// The install directory could not be listed.
    #[error("cannot list the installed APK files: {0:?}")]
    ApkLookup(std::io::ErrorKind),
    /// No installed base APK exists for the package.
    #[error("no installed APK file exists for the package")]
    NoApk,
    /// An installed `base.apk` is a symbolic link.
    #[error("the APK path is a symbolic link")]
    ApkIsSymlink,
    /// An installed `base.apk` is not a regular file (a directory, FIFO, socket or device).
    #[error("the APK path is not a regular file")]
    ApkNotRegularFile,
    /// An installed APK could not be opened.
    #[error("cannot open the APK file: {0:?}")]
    ApkOpen(std::io::ErrorKind),
    /// The signing block of an installed APK could not be read.
    #[error("cannot read the APK signing block: {0}")]
    Apk(ApkError),
    /// A signer certificate of an installed APK is not the pinned certificate.
    #[error("the APK signing certificate does not match the pin")]
    CertMismatch,
}

impl AuthReject {
    /// The code that the bridge reports in `Health` for every rejected peer.
    pub const HEALTH_CODE: &'static str = "AUTH_REJECT";

    /// A short, stable reason name for logs and `Health` details. It holds no identifiers.
    pub const fn reason(&self) -> &'static str {
        match self {
            Self::PeerCredentials(_) => "peer_credentials_unavailable",
            Self::UidMismatch { .. } => "uid_mismatch",
            Self::NotAppUid(_) => "not_app_uid",
            Self::Package(PackageError::NotFound) => "package_not_found",
            Self::Package(PackageError::SharedUid(_)) => "shared_uid",
            Self::Package(PackageError::MalformedMatch) => "package_list_ambiguous",
            Self::Package(_) => "package_list_unreadable",
            Self::WrongPackage => "package_mismatch",
            Self::ApkLookup(_) => "apk_lookup_failed",
            Self::NoApk => "apk_not_found",
            Self::ApkIsSymlink => "apk_is_symlink",
            Self::ApkNotRegularFile => "apk_not_regular_file",
            Self::ApkOpen(_) => "apk_unreadable",
            Self::Apk(_) => "signing_block_invalid",
            Self::CertMismatch => "certificate_mismatch",
        }
    }
}

/// The package of the NightJar Mast app, the only package whose new UID the bridge accepts.
pub const APP_PACKAGE: &str = "dev.nightjar.mast";

/// The app UID as the bridge knows it now. A reinstall gives the app a new UID while the bridge
/// keeps running: the bridge sets the new value when the package list says that the peer is the
/// app package. Clones share the value.
#[derive(Debug, Clone)]
pub struct SharedUid(Arc<AtomicU32>);

impl SharedUid {
    /// A shared value that starts as `uid`.
    pub fn new(uid: u32) -> Self {
        Self(Arc::new(AtomicU32::new(uid)))
    }

    /// The current app UID.
    pub fn get(&self) -> u32 {
        self.0.load(Ordering::Acquire)
    }

    /// Replaces the app UID.
    pub fn set(&self, uid: u32) {
        self.0.store(uid, Ordering::Release);
    }
}

impl PartialEq for SharedUid {
    fn eq(&self, other: &Self) -> bool {
        self.get() == other.get()
    }
}

impl Eq for SharedUid {}

/// What the bridge needs to check a peer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthConfig {
    /// The app UID that the bridge got at start.
    pub app_uid: u32,
    /// The app UID now. It starts as [`AuthConfig::app_uid`] and changes after a reinstall.
    pub live_uid: SharedUid,
    /// The only package whose new UID is accepted after a reinstall.
    pub app_package: String,
    /// The certificate digest that every signer of the app APK must have.
    pub pin: CertPin,
    /// Path of the package list. Tests point this to a fixture.
    pub packages_list: PathBuf,
    /// Root directory of installed apps. Tests point this to a fixture.
    pub data_app_dir: PathBuf,
}

impl AuthConfig {
    /// The production configuration: the pin compiled into this build and the Android system
    /// paths. The bridge uses only this constructor. A broken build pin already stops the
    /// build; the `Result` keeps this path free of panics as a second guard.
    pub fn from_build(app_uid: u32) -> Result<Self, PinError> {
        let pin = CertPin::compiled()?;
        Ok(Self::with_paths(
            app_uid,
            pin,
            PathBuf::from(PACKAGES_LIST_PATH),
            PathBuf::from(DATA_APP_DIR),
        ))
    }

    /// A configuration with explicit paths. Tests use it to point at fixtures.
    pub fn with_paths(
        app_uid: u32,
        pin: CertPin,
        packages_list: PathBuf,
        data_app_dir: PathBuf,
    ) -> Self {
        Self {
            app_uid,
            live_uid: SharedUid::new(app_uid),
            app_package: APP_PACKAGE.to_owned(),
            pin,
            packages_list,
            data_app_dir,
        }
    }
}

/// Opens an APK for reading without following a symbolic link in the last path component,
/// without blocking on a FIFO, and with close-on-exec. Then checks the opened file itself with
/// `fstat`: only a regular file passes. The signing block is read from this same file, so the
/// path cannot change between the check and the read.
fn open_regular_file(path: &Path) -> Result<File, AuthReject> {
    use rustix::fs::{FileType, Mode, OFlags};

    let flags = OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK;
    let fd = rustix::fs::open(path, flags, Mode::empty()).map_err(|errno| {
        if errno == rustix::io::Errno::LOOP {
            AuthReject::ApkIsSymlink
        } else {
            AuthReject::ApkOpen(std::io::Error::from(errno).kind())
        }
    })?;
    let stat =
        rustix::fs::fstat(&fd).map_err(|e| AuthReject::ApkOpen(std::io::Error::from(e).kind()))?;
    if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
        return Err(AuthReject::ApkNotRegularFile);
    }
    Ok(File::from(fd))
}

/// Checks the package that owns `uid`: the UID is an app UID, exactly one package has it, that
/// package is the app package ([`AuthConfig::app_package`]; another suite app signed with the
/// same key is refused), the package has at least one installed base APK, and every v2, v3 and
/// v3.1 signer of every such APK has the pinned certificate. Returns the package name.
pub fn verify_package_signature(config: &AuthConfig, uid: u32) -> Result<String, AuthReject> {
    if !APP_ID_RANGE.contains(&app_id(uid)) {
        return Err(AuthReject::NotAppUid(uid));
    }
    let text = read_packages_list(&config.packages_list).map_err(AuthReject::Package)?;
    let package = resolve_single_package(&text, uid).map_err(AuthReject::Package)?;
    if package != config.app_package {
        return Err(AuthReject::WrongPackage);
    }
    let apks = find_installed_apks(&config.data_app_dir, &package)
        .map_err(|e| AuthReject::ApkLookup(e.kind()))?;
    if apks.is_empty() {
        return Err(AuthReject::NoApk);
    }
    for path in &apks {
        let mut file = open_regular_file(path)?;
        let certificates = apk_signer_certificates(&mut file).map_err(AuthReject::Apk)?;
        let all_match = !certificates.is_empty()
            && certificates
                .iter()
                .all(|certificate| config.pin.matches(&certificate.sha256));
        if !all_match {
            return Err(AuthReject::CertMismatch);
        }
    }
    Ok(package)
}

/// Called when the peer UID is not the UID that the bridge knows. After a reinstall the app has a
/// new UID, and the old UID would lock the app out until a reboot. The package list is read once,
/// for this connection: the new UID is accepted only when the list says that exactly the app
/// package owns it, and only for the first Android user. A UID that merely carries the suite
/// certificate is never accepted (the SMS app has the same key). The signature check follows
/// in [`authenticate`], and only a peer that passes it changes [`AuthConfig::live_uid`]. A list
/// that cannot be read or does not match refuses the peer.
fn is_new_app_uid(config: &AuthConfig, peer_uid: u32) -> bool {
    if !APP_ID_RANGE.contains(&app_id(peer_uid)) || peer_uid >= PER_USER_RANGE {
        return false;
    }
    let Ok(text) = read_packages_list(&config.packages_list) else {
        return false;
    };
    matches!(
        resolve_single_package(&text, peer_uid),
        Ok(package) if package == config.app_package
    )
}

/// A peer that passed every check.
#[derive(Debug)]
pub struct AuthorizedPeer {
    /// The connected socket. Nothing was read from it yet.
    pub stream: std::os::unix::net::UnixStream,
    /// The peer credentials from `SO_PEERCRED`.
    pub credentials: crate::peer::PeerCred,
    /// The package that owns the peer UID.
    pub package: String,
}

/// Checks a newly accepted connection. The UID check runs first and reads nothing from the
/// socket. The package and certificate checks run next. When a check fails, the socket is
/// closed before this function returns.
pub fn authenticate(
    stream: std::os::unix::net::UnixStream,
    config: &AuthConfig,
) -> Result<AuthorizedPeer, AuthReject> {
    let credentials = match crate::peer::peer_credentials(&stream) {
        Ok(credentials) => credentials,
        Err(err) => {
            drop(stream);
            return Err(AuthReject::PeerCredentials(err.kind()));
        }
    };
    match authorize_uid(config, credentials.uid) {
        Ok(package) => Ok(AuthorizedPeer {
            stream,
            credentials,
            package,
        }),
        Err(reject) => {
            drop(stream);
            Err(reject)
        }
    }
}

/// The credential part of [`authenticate`], for a peer with UID `peer_uid`: the UID check first,
/// then the package and certificate checks. Returns the package that owns the UID.
///
/// A UID other than the known one ([`AuthConfig::live_uid`]) is checked as a reinstall of the
/// app, and it is remembered only after the package and signature checks passed. A refused
/// peer leaves the known UID as it was.
pub fn authorize_uid(config: &AuthConfig, peer_uid: u32) -> Result<String, AuthReject> {
    let expected = config.live_uid.get();
    let new_uid = peer_uid != expected;
    if new_uid && !is_new_app_uid(config, peer_uid) {
        return Err(AuthReject::UidMismatch {
            expected,
            actual: peer_uid,
        });
    }
    let package = verify_package_signature(config, peer_uid)?;
    if new_uid {
        config.live_uid.set(peer_uid);
    }
    Ok(package)
}
