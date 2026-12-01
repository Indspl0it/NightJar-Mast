//! The QRTR transport to one server: open and close rules, peer filtering, size limits, time
//! limits and the detection of a server that left.

mod common;

use std::time::Duration;

use common::{FakeNet, LOCAL_NODE, RECEIVED_NS, Step, from_addr, from_ns, pack5};
use nj_core::{BridgeError, Frame, MAX_FRAME_LEN, Transport};
use nj_qrtr::{QRTR_NODE_BCAST, QRTR_PORT_CTRL, QrtrAddr, QrtrTransport, Server};

const PEER_NODE: u32 = 0;
const PEER_PORT: u32 = 40;
const SHORT_WAIT: Duration = Duration::from_millis(50);

fn peer() -> QrtrAddr {
    QrtrAddr::new(PEER_NODE, PEER_PORT)
}

fn from_peer(bytes: &[u8]) -> Step {
    from_addr(bytes, Some(peer()))
}

fn open_transport(net: &std::sync::Arc<FakeNet>) -> Result<QrtrTransport, BridgeError> {
    let server = Server::from_raw(3, 1, PEER_NODE, PEER_PORT);
    let mut transport = QrtrTransport::new(&server, net.factory(), SHORT_WAIT)?;
    transport.open()?;
    Ok(transport)
}

#[test]
fn control_port_and_broadcast_node_are_refused() {
    let net = FakeNet::new();
    let ctrl = Server::from_raw(0, 0, 0, QRTR_PORT_CTRL);
    let bcast = Server::from_raw(3, 1, QRTR_NODE_BCAST, 9);
    for server in [ctrl, bcast] {
        let err = QrtrTransport::new(&server, net.factory(), SHORT_WAIT).unwrap_err();
        assert!(matches!(err, BridgeError::Unsupported { .. }), "{err:?}");
    }
    assert_eq!(net.opens(), 0);
}

#[test]
fn read_and_write_before_open_fail_with_not_open() {
    let net = FakeNet::new();
    let server = Server::from_raw(3, 1, PEER_NODE, PEER_PORT);
    let mut transport = QrtrTransport::new(&server, net.factory(), SHORT_WAIT).unwrap();
    assert_eq!(transport.name(), "qrtr");
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::NotOpen { name: "qrtr" })
    ));
    let out = Frame::from_bytes(&[1, 2, 3], 0).unwrap();
    assert!(matches!(
        transport.write(&out),
        Err(BridgeError::NotOpen { name: "qrtr" })
    ));
    assert_eq!(net.opens(), 0);
}

#[test]
fn open_twice_keeps_one_socket() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    transport.open().unwrap();
    assert_eq!(net.opens(), 1);
}

#[test]
fn open_error_is_returned_and_the_transport_stays_closed() {
    let net = FakeNet::new();
    net.fail_opens(1);
    let server = Server::from_raw(3, 1, PEER_NODE, PEER_PORT);
    let mut transport = QrtrTransport::new(&server, net.factory(), SHORT_WAIT).unwrap();
    assert!(matches!(transport.open(), Err(BridgeError::Io { .. })));
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::NotOpen { .. })
    ));
    transport.open().unwrap();
    assert_eq!(net.opens(), 1);
}

#[test]
fn write_sends_the_frame_to_the_peer() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    let out = Frame::from_bytes(&[0x00, 0x01, 0x00, 0x24, 0x00, 0x00, 0x00], 0).unwrap();
    transport.write(&out).unwrap();
    assert_eq!(net.sent(), vec![(out.bytes().to_vec(), peer())]);
}

#[test]
fn empty_frame_is_refused() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    let err = transport.write(&Frame::new()).unwrap_err();
    assert!(matches!(err, BridgeError::Malformed { .. }), "{err:?}");
    assert!(net.sent().is_empty());
}

#[test]
fn read_returns_the_peer_datagram_with_its_receive_time() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    net.push(from_peer(&[0x02, 0x01, 0x00]));
    let mut frame = Frame::from_bytes(&[9, 9, 9, 9], 5).unwrap();
    transport.read(&mut frame).unwrap();
    assert_eq!(frame.bytes(), &[0x02, 0x01, 0x00]);
    assert_eq!(frame.received_ns(), RECEIVED_NS);
}

#[test]
fn read_drops_foreign_empty_and_oversized_datagrams() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    let oversized = vec![0_u8; MAX_FRAME_LEN.saturating_add(1)];
    net.push_all(vec![
        from_addr(&[1], Some(QrtrAddr::new(PEER_NODE, 41))),
        from_addr(&[1], None),
        from_peer(&[]),
        from_peer(&oversized),
        // A control packet that is not about the peer.
        from_ns(&pack5([5, 3, 1, 0, 99])),
        from_peer(&[7, 7]),
    ]);
    let mut frame = Frame::new();
    transport.read(&mut frame).unwrap();
    assert_eq!(frame.bytes(), &[7, 7]);
    let drops = transport.drops();
    assert_eq!(drops.foreign, 3);
    assert_eq!(drops.short, 1);
    assert_eq!(drops.oversized, 1);
}

#[test]
fn read_accepts_a_datagram_exactly_at_the_frame_limit() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    net.push(from_peer(&vec![0xA5_u8; MAX_FRAME_LEN]));
    let mut frame = Frame::new();
    transport.read(&mut frame).unwrap();
    assert_eq!(frame.len(), MAX_FRAME_LEN);
}

#[test]
fn del_server_for_the_peer_closes_the_transport() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    net.push(from_ns(&pack5([5, 3, 1, PEER_NODE, PEER_PORT])));
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::Closed { name: "qrtr" })
    ));
}

#[test]
fn del_client_for_the_peer_closes_the_transport() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    net.push(from_ns(&pack5([6, PEER_NODE, PEER_PORT, 0, 0])));
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::Closed { .. })
    ));
}

#[test]
fn bye_from_the_peer_node_closes_and_bye_from_another_node_is_ignored() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    net.push_all(vec![
        from_addr(
            &pack5([3, 0, 0, 0, 0]),
            Some(QrtrAddr::new(7, QRTR_PORT_CTRL)),
        ),
        from_addr(
            &pack5([3, 0, 0, 0, 0]),
            Some(QrtrAddr::new(PEER_NODE, QRTR_PORT_CTRL)),
        ),
    ]);
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::Closed { .. })
    ));
    assert_eq!(transport.drops().foreign, 1);
}

#[test]
fn control_packet_about_the_peer_from_a_normal_port_is_ignored() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    net.push(from_addr(
        &pack5([5, 3, 1, PEER_NODE, PEER_PORT]),
        Some(QrtrAddr::new(LOCAL_NODE, 1234)),
    ));
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::Timeout {
            op: "qrtr read",
            ..
        })
    ));
    assert_eq!(transport.drops().foreign, 1);
}

#[test]
fn read_without_data_times_out_and_leaves_the_frame_empty() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    let mut frame = Frame::from_bytes(&[1, 2], 3).unwrap();
    let err = transport.read(&mut frame).unwrap_err();
    assert!(
        matches!(
            err,
            BridgeError::Timeout {
                op: "qrtr read",
                limit_ms: 50
            }
        ),
        "{err:?}"
    );
    assert!(frame.is_empty());
}

#[test]
fn receive_error_is_returned() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    net.push(Step::Fail(BridgeError::Closed { name: "fake" }));
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::Closed { .. })
    ));
}

#[test]
fn close_is_idempotent_and_open_after_close_makes_a_new_socket() {
    let net = FakeNet::new();
    let mut transport = open_transport(&net).unwrap();
    transport.close().unwrap();
    transport.close().unwrap();
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::NotOpen { .. })
    ));
    transport.open().unwrap();
    assert_eq!(net.opens(), 2);

    let server = Server::from_raw(3, 1, PEER_NODE, PEER_PORT);
    let mut never_opened = QrtrTransport::new(&server, net.factory(), SHORT_WAIT).unwrap();
    never_opened.close().unwrap();
}
