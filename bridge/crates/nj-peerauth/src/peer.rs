//! Peer credentials of a connected `AF_UNIX` socket through `SO_PEERCRED`.
//!
//! The kernel records the credentials of the peer when it connects, so the peer cannot change
//! them later. This module uses the safe `rustix` wrapper and holds no `unsafe` code.
//!
//! Only the UID and GID are kept. The peer process ID is not used for any decision, so it is
//! not read into this type and can never cause a reject or a panic.

use std::os::fd::AsFd;
use std::os::unix::net::UnixStream;

use crate::auth::AuthReject;

/// Credentials of the process at the other end of a Unix socket.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PeerCred {
    /// User ID.
    pub uid: u32,
    /// Group ID.
    pub gid: u32,
}

/// Reads `SO_PEERCRED` of a connected Unix socket.
pub fn peer_credentials<Fd: AsFd>(socket: Fd) -> std::io::Result<PeerCred> {
    let cred = rustix::net::sockopt::socket_peercred(socket)?;
    Ok(PeerCred {
        uid: cred.uid.as_raw(),
        gid: cred.gid.as_raw(),
    })
}

/// Checks that the peer UID equals `expected_uid`.
///
/// This function reads nothing from the socket. When the check fails, or the credentials
/// cannot be read, the socket is closed before the function returns.
pub fn check_peer_uid(
    stream: UnixStream,
    expected_uid: u32,
) -> Result<(UnixStream, PeerCred), AuthReject> {
    let cred = match peer_credentials(&stream) {
        Ok(cred) => cred,
        Err(err) => {
            drop(stream);
            return Err(AuthReject::PeerCredentials(err.kind()));
        }
    };
    if cred.uid != expected_uid {
        drop(stream);
        return Err(AuthReject::UidMismatch {
            expected: expected_uid,
            actual: cred.uid,
        });
    }
    Ok((stream, cred))
}
