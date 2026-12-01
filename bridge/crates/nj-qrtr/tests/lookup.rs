//! One-shot lookup: the request bytes, reply parsing, the end reply, time limits and the
//! handling of bad datagrams.

mod common;

use std::collections::BTreeSet;
use std::time::Duration;

use common::{
    DEL_LOOKUP_4097, DEL_SERVER_DIAG_CMD, FakeNet, LOCAL_NODE, LOOKUP_4097, LOOKUP_ALL,
    NEW_SERVER_DIAG_CMD, NEW_SERVER_DIAG_DCI, NEW_SERVER_END, from_addr, from_ns, ns_addr, pack5,
};
use nj_core::{BridgeError, MAX_FRAME_LEN};
use nj_qrtr::{DatagramSocket, MAX_SERVERS, QRTR_PORT_CTRL, QrtrAddr, Server, lookup};

const WAIT: Duration = Duration::from_secs(2);
const SHORT_WAIT: Duration = Duration::from_millis(50);

#[test]
fn lookup_sends_new_lookup_to_the_local_node_control_port() {
    let net = FakeNet::new();
    net.push(from_ns(&NEW_SERVER_END));
    let mut sock = net.socket().unwrap();
    lookup(&mut sock, 4097, WAIT).unwrap();
    // DEL_LOOKUP after the end reply stops further change messages to this socket.
    assert_eq!(
        net.sent(),
        vec![
            (LOOKUP_4097.to_vec(), ns_addr()),
            (DEL_LOOKUP_4097.to_vec(), ns_addr())
        ]
    );
    assert_eq!(ns_addr(), QrtrAddr::new(LOCAL_NODE, 0xFFFF_FFFE));
}

#[test]
fn lookup_uses_the_node_that_the_socket_reports() {
    let net = FakeNet::with_local_node(5);
    let mut sock = net.socket().unwrap();
    // The name service on node 5 answers from node 5.
    net.push(from_addr(
        &NEW_SERVER_END,
        Some(QrtrAddr::new(5, QRTR_PORT_CTRL)),
    ));
    lookup(&mut sock, 0, WAIT).unwrap();
    let ns5 = QrtrAddr::new(5, QRTR_PORT_CTRL);
    assert_eq!(
        net.sent(),
        vec![(LOOKUP_ALL.to_vec(), ns5), (pack5([11, 0, 0, 0, 0]), ns5)]
    );
}

#[test]
fn lookup_parses_replies_in_order_and_stops_at_the_terminator() {
    let net = FakeNet::new();
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_DIAG_DCI),
        from_ns(&NEW_SERVER_END),
        // This reply comes after the end. The lookup must not read it.
        from_ns(&pack5([4, 2, 1, 0, 10])),
    ]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    assert_eq!(
        result.map.servers(),
        &[
            Server::from_raw(4097, 1, 0, 35),
            Server::from_raw(4097, 3, 0, 38)
        ]
    );
    assert_eq!(result.drops.total(), 0);

    let mut buf = vec![0_u8; MAX_FRAME_LEN];
    let next = sock.recv_from(&mut buf, SHORT_WAIT).unwrap();
    assert_eq!(buf[..next.len], pack5([4, 2, 1, 0, 10])[..]);
}

#[test]
fn diag_servers_are_told_apart_by_version_not_instance() {
    let net = FakeNet::new();
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_DIAG_DCI),
        from_ns(&NEW_SERVER_END),
    ]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    let cmd = result.map.find(4097, 1).unwrap();
    let dci = result.map.find(4097, 3).unwrap();
    assert_eq!((cmd.instance, cmd.node, cmd.port), (0, 0, 35));
    assert_eq!((dci.instance, dci.node, dci.port), (0, 0, 38));
    assert_eq!(cmd.instance, dci.instance);
    assert_eq!(result.map.find(4097, 2), None);
}

#[test]
fn lookup_of_every_service_lists_the_modem_node_services() {
    let net = FakeNet::new();
    let mut steps = Vec::new();
    for (service, port) in [(2, 12), (3, 13), (11, 14), (21, 15), (36, 16)] {
        steps.push(from_ns(&pack5([4, service, 1, 0, port])));
    }
    // A service on another node.
    steps.push(from_ns(&pack5([4, 15, 1, 1, 0x4100])));
    steps.push(from_ns(&NEW_SERVER_END));
    net.push_all(steps);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 0, WAIT).unwrap();
    let modem: BTreeSet<u32> = result
        .map
        .servers()
        .iter()
        .filter(|s| s.node == 0)
        .map(|s| s.service)
        .collect();
    assert_eq!(modem, BTreeSet::from([2, 3, 11, 21, 36]));
    assert_eq!(result.map.len(), 6);
}

#[test]
fn oversized_and_short_replies_are_dropped_and_counted() {
    let net = FakeNet::new();
    let mut oversized = NEW_SERVER_DIAG_CMD.to_vec();
    oversized.resize(MAX_FRAME_LEN.saturating_add(1), 0);
    net.push_all(vec![
        from_ns(&oversized),
        from_ns(&NEW_SERVER_DIAG_CMD[..19]),
        from_ns(&[]),
        from_ns(&NEW_SERVER_DIAG_DCI),
        from_ns(&NEW_SERVER_END),
    ]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    assert_eq!(result.map.servers(), &[Server::from_raw(4097, 3, 0, 38)]);
    assert_eq!(result.drops.oversized, 1);
    assert_eq!(result.drops.short, 2);
    assert_eq!(result.drops.total(), 3);
}

#[test]
fn reply_exactly_at_the_frame_limit_is_accepted() {
    let net = FakeNet::new();
    let mut at_limit = NEW_SERVER_DIAG_CMD.to_vec();
    at_limit.resize(MAX_FRAME_LEN, 0);
    net.push_all(vec![from_ns(&at_limit), from_ns(&NEW_SERVER_END)]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    assert_eq!(result.map.servers(), &[Server::from_raw(4097, 1, 0, 35)]);
    assert_eq!(result.drops.total(), 0);
}

#[test]
fn replies_from_other_senders_are_dropped_and_counted() {
    let net = FakeNet::new();
    net.push_all(vec![
        from_addr(&NEW_SERVER_DIAG_CMD, Some(QrtrAddr::new(0, 99))),
        from_addr(&NEW_SERVER_DIAG_CMD, None),
        // A forged end reply from a normal port must not end the lookup.
        from_addr(&NEW_SERVER_END, Some(QrtrAddr::new(LOCAL_NODE, 7))),
        from_ns(&NEW_SERVER_DIAG_DCI),
        from_ns(&NEW_SERVER_END),
    ]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    assert_eq!(result.map.servers(), &[Server::from_raw(4097, 3, 0, 38)]);
    assert_eq!(result.drops.foreign, 3);
}

#[test]
fn unknown_commands_are_dropped_and_other_commands_are_ignored() {
    let net = FakeNet::new();
    net.push_all(vec![
        from_ns(&pack5([12, 4097, 1, 0, 35])),
        from_ns(&pack5([1, 0, 0, 0, 0])),
        from_ns(&pack5([9, 0, 0, 0, 0])),
        from_ns(&pack5([7, 0, 35, 0, 0])),
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_END),
    ]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    assert_eq!(result.map.servers(), &[Server::from_raw(4097, 1, 0, 35)]);
    assert_eq!(result.drops.unknown, 2);
}

#[test]
fn duplicate_replies_are_kept_once() {
    let net = FakeNet::new();
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_END),
    ]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    assert_eq!(result.map.len(), 1);
}

#[test]
fn del_server_during_lookup_removes_the_server() {
    let net = FakeNet::new();
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_DIAG_DCI),
        from_ns(&DEL_SERVER_DIAG_CMD),
        // A DEL_SERVER for an unknown server changes nothing.
        from_ns(&pack5([5, 4097, 1, 0, 77])),
        from_ns(&NEW_SERVER_END),
    ]);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 4097, WAIT).unwrap();
    assert_eq!(result.map.servers(), &[Server::from_raw(4097, 3, 0, 38)]);
}

#[test]
fn servers_beyond_the_map_limit_are_dropped_and_counted() {
    let net = FakeNet::new();
    let mut steps = Vec::new();
    for port in 1..=u32::try_from(MAX_SERVERS).unwrap().saturating_add(1) {
        steps.push(from_ns(&pack5([4, 3, 1, 0, port])));
    }
    steps.push(from_ns(&NEW_SERVER_END));
    net.push_all(steps);
    let mut sock = net.socket().unwrap();
    let result = lookup(&mut sock, 3, WAIT).unwrap();
    assert_eq!(result.map.len(), MAX_SERVERS);
    assert_eq!(result.drops.overflow, 1);
}

#[test]
fn lookup_without_terminator_times_out() {
    let net = FakeNet::new();
    net.push(from_ns(&NEW_SERVER_DIAG_CMD));
    let mut sock = net.socket().unwrap();
    let err = lookup(&mut sock, 4097, SHORT_WAIT).unwrap_err();
    assert!(
        matches!(
            err,
            BridgeError::Timeout {
                op: "qrtr lookup",
                limit_ms: 50
            }
        ),
        "{err:?}"
    );
}

#[test]
fn zero_timeout_sends_the_request_and_fails_at_once() {
    let net = FakeNet::new();
    net.push(from_ns(&NEW_SERVER_END));
    let mut sock = net.socket().unwrap();
    let err = lookup(&mut sock, 4097, Duration::ZERO).unwrap_err();
    assert!(matches!(err, BridgeError::Timeout { .. }), "{err:?}");
    // Only the request. A failed lookup sends no DEL_LOOKUP: closing the socket ends it.
    assert_eq!(net.sent().len(), 1);
}

#[test]
fn send_error_is_returned_and_nothing_is_read() {
    let net = FakeNet::new();
    net.fail_sends(1);
    net.push(from_ns(&NEW_SERVER_END));
    let mut sock = net.socket().unwrap();
    let err = lookup(&mut sock, 4097, WAIT).unwrap_err();
    assert!(matches!(err, BridgeError::Closed { .. }), "{err:?}");
    let mut buf = vec![0_u8; 64];
    assert!(sock.recv_from(&mut buf, SHORT_WAIT).is_ok());
}

#[test]
fn receive_error_is_returned() {
    let net = FakeNet::new();
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        common::Step::Fail(BridgeError::Closed { name: "fake" }),
    ]);
    let mut sock = net.socket().unwrap();
    let err = lookup(&mut sock, 4097, WAIT).unwrap_err();
    assert!(matches!(err, BridgeError::Closed { .. }), "{err:?}");
}
