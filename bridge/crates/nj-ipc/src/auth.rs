//! Authentication of a new connection before the server reads from it.

use std::os::unix::net::UnixStream;

use nj_peerauth::{AuthConfig, AuthReject};

/// A peer that passed authentication.
#[derive(Debug)]
pub struct AuthenticatedPeer {
    /// The connected socket. Nothing was read from it yet.
    pub stream: UnixStream,
    /// The peer UID from `SO_PEERCRED`.
    pub uid: u32,
}

/// Why a peer was refused. The server counts it as `AUTH_REJECT` in `Health`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Rejected {
    /// A short, stable reason name without identifiers.
    pub reason: &'static str,
}

/// Checks a newly accepted connection.
///
/// An implementation must not read from the stream. When it refuses the peer, it closes the
/// stream before it returns (dropping the stream closes it).
pub trait Authenticate: Send + Sync {
    /// Checks the peer of `stream`.
    ///
    /// # Errors
    ///
    /// [`Rejected`] when the peer is not the app.
    fn authenticate(&self, stream: UnixStream) -> Result<AuthenticatedPeer, Rejected>;
}

/// The production check: the `SO_PEERCRED` UID must be the app UID, and every signer of the
/// installed APK of that UID must have the pinned certificate.
#[derive(Debug, Clone)]
pub struct PeerAuthenticator {
    config: AuthConfig,
}

impl PeerAuthenticator {
    /// Makes the check from a peer authentication configuration.
    pub fn new(config: AuthConfig) -> Self {
        Self { config }
    }

    /// The pinned certificate digest, for the check of `Configure.cert_pin`.
    pub fn pin_bytes(&self) -> [u8; 32] {
        *self.config.pin.as_bytes()
    }

    /// The app UID that the bridge got at start.
    pub fn app_uid(&self) -> u32 {
        self.config.live_uid.get()
    }
}

impl Authenticate for PeerAuthenticator {
    fn authenticate(&self, stream: UnixStream) -> Result<AuthenticatedPeer, Rejected> {
        match nj_peerauth::authenticate(stream, &self.config) {
            Ok(peer) => Ok(AuthenticatedPeer {
                stream: peer.stream,
                uid: peer.credentials.uid,
            }),
            Err(reject) => Err(rejected(&reject)),
        }
    }
}

/// Maps a peer authentication failure to its reason name.
fn rejected(reject: &AuthReject) -> Rejected {
    Rejected {
        reason: reject.reason(),
    }
}
