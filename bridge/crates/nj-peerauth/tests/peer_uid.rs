//! Peer UID check through SO_PEERCRED: a wrong UID closes the socket before any read.
#![cfg(any(target_os = "linux", target_os = "android"))]

use std::io::{Read, Write};
use std::os::unix::net::UnixStream;
use std::time::Duration;

use nj_peerauth::{AuthReject, check_peer_uid, peer_credentials};

fn own_uid(stream: &UnixStream) -> std::io::Result<u32> {
    peer_credentials(stream).map(|cred| cred.uid)
}

#[test]
fn peer_credentials_of_a_socket_pair_are_this_process() {
    let (server, client) = UnixStream::pair().unwrap();
    let from_server = peer_credentials(&server).unwrap();
    let from_client = peer_credentials(&client).unwrap();
    assert_eq!(from_server, from_client);
}

#[test]
fn a_peer_with_the_app_uid_is_accepted() {
    let (server, mut client) = UnixStream::pair().unwrap();
    let uid = own_uid(&server).unwrap();
    let (mut server, cred) = check_peer_uid(server, uid).unwrap();
    assert_eq!(cred.uid, uid);

    client.write_all(b"ping").unwrap();
    let mut buf = [0u8; 4];
    server.read_exact(&mut buf).unwrap();
    assert_eq!(&buf, b"ping");
}

#[test]
fn a_peer_with_another_uid_is_rejected_and_the_socket_is_closed() {
    let (server, mut client) = UnixStream::pair().unwrap();
    let uid = own_uid(&server).unwrap();
    let other = uid.wrapping_add(1);

    // The client sends data first. A rejected peer's data must never be read.
    client.write_all(b"frame").unwrap();

    let reject = check_peer_uid(server, other).unwrap_err();
    assert_eq!(
        reject,
        AuthReject::UidMismatch {
            expected: other,
            actual: uid
        }
    );
    assert_eq!(reject.reason(), "uid_mismatch");

    // The server end is closed: the client sees end of file, or a reset because its data was
    // never read. A timeout would mean the socket is still open.
    client
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    let mut buf = [0u8; 8];
    match client.read(&mut buf) {
        Ok(read) => assert_eq!(read, 0),
        Err(err) => assert_eq!(err.kind(), std::io::ErrorKind::ConnectionReset),
    }
}

#[test]
fn every_reject_is_reported_with_the_health_code() {
    assert_eq!(AuthReject::HEALTH_CODE, "AUTH_REJECT");
}
