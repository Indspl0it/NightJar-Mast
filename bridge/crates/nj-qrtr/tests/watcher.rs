//! The persistent watcher: servers that leave and come back across a modem restart, socket
//! resets, subscribers and stop.

mod common;

use std::sync::mpsc::{Receiver, RecvTimeoutError};
use std::thread;
use std::time::{Duration, Instant};

use common::{
    DEL_SERVER_DIAG_CMD, EVENT_WAIT, FakeNet, LOOKUP_4097, NEW_SERVER_DIAG_CMD,
    NEW_SERVER_DIAG_DCI, NEW_SERVER_END, Step, from_addr, from_ns, ns_addr, pack5,
};
use nj_core::{BridgeError, MAX_FRAME_LEN};
use nj_qrtr::{QRTR_PORT_CTRL, QrtrAddr, SUBSCRIBER_QUEUE_LEN, Server, ServiceEvent, Watcher};

fn diag_cmd(port: u32) -> Server {
    Server::from_raw(4097, 1, 0, port)
}

fn next(rx: &Receiver<ServiceEvent>) -> Option<ServiceEvent> {
    rx.recv_timeout(EVENT_WAIT).ok()
}

/// Waits until `cond` is true, at most `EVENT_WAIT`.
fn wait_until(cond: impl Fn() -> bool) -> bool {
    let Some(deadline) = Instant::now().checked_add(EVENT_WAIT) else {
        return cond();
    };
    while Instant::now() < deadline {
        if cond() {
            return true;
        }
        thread::sleep(Duration::from_millis(10));
    }
    cond()
}

/// Starts a watcher for DIAG service 4097 and waits for the first list with the command
/// server on port 35.
fn synced_watcher(net: &std::sync::Arc<FakeNet>) -> Option<(Watcher, Receiver<ServiceEvent>)> {
    let watcher = Watcher::start(4097, net.factory()).ok()?;
    let rx = watcher.subscribe();
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_END),
    ]);
    if next(&rx)? != ServiceEvent::Added(diag_cmd(35)) {
        return None;
    }
    if next(&rx)? != ServiceEvent::Synced {
        return None;
    }
    Some((watcher, rx))
}

#[test]
fn modem_restart_delivers_del_then_new_server_and_the_port_is_resolved_again() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();
    assert!(watcher.is_synced());
    assert_eq!(watcher.find(4097, 1).unwrap().port, 35);

    // The modem goes down: the name service removes its servers.
    net.push(from_ns(&DEL_SERVER_DIAG_CMD));
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert_eq!(watcher.find(4097, 1), None);

    // The modem is back with a new port.
    net.push(from_ns(&pack5([4, 4097, 1, 0, 41])));
    assert_eq!(next(&rx), Some(ServiceEvent::Added(diag_cmd(41))));
    assert_eq!(watcher.find(4097, 1).unwrap().port, 41);
    assert_eq!(watcher.find_on_node(4097, 1, 0).unwrap().port, 41);

    // One persistent lookup on one socket covered the whole restart.
    assert_eq!(net.sent(), vec![(LOOKUP_4097.to_vec(), ns_addr())]);
    assert_eq!(watcher.opens(), 1);
}

#[test]
fn socket_reset_starts_a_new_lookup_and_resyncs_the_map() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();

    net.push(Step::Fail(BridgeError::Closed { name: "fake" }));
    // The new socket opens when the phone reports a change, as a modem uevent does.
    watcher.notify_retry();
    assert!(wait_until(|| net.sent().len() == 2));
    // No port from before the reset is handed out until the new list is complete.
    assert!(!watcher.is_synced());
    assert_eq!(watcher.find(4097, 1), None);

    net.push_all(vec![
        from_ns(&pack5([4, 4097, 1, 0, 44])),
        from_ns(&NEW_SERVER_END),
    ]);
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert_eq!(next(&rx), Some(ServiceEvent::Added(diag_cmd(44))));
    assert_eq!(next(&rx), Some(ServiceEvent::Synced));
    assert_eq!(watcher.find(4097, 1).unwrap().port, 44);
    assert_eq!(watcher.opens(), 2);
    assert_eq!(net.opens(), 2);
    for (bytes, to) in net.sent() {
        assert_eq!(bytes, LOOKUP_4097.to_vec());
        assert_eq!(to, ns_addr());
    }
}

#[test]
fn a_socket_reset_with_no_device_event_opens_the_new_socket_by_itself() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();

    // No notice follows the reset: a modem restart can reset the lookup socket without any
    // event that the bridge watches. The watcher must not stay stale.
    net.push(Step::Fail(BridgeError::Closed { name: "fake" }));
    assert!(wait_until(|| net.sent().len() == 2));
    assert!(!watcher.is_synced());

    net.push_all(vec![
        from_ns(&pack5([4, 4097, 1, 0, 44])),
        from_ns(&NEW_SERVER_END),
    ]);
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert_eq!(next(&rx), Some(ServiceEvent::Added(diag_cmd(44))));
    assert_eq!(next(&rx), Some(ServiceEvent::Synced));
    assert_eq!(watcher.opens(), 2);
}

#[test]
fn a_second_failure_in_a_row_waits_for_a_device_event() {
    let net = FakeNet::new();
    let (watcher, _rx) = synced_watcher(&net).unwrap();

    // The first socket fails after its lookup, and so does the one that opens at once. After
    // that the watcher waits: no loop of opens.
    net.push(Step::Fail(BridgeError::Closed { name: "fake" }));
    assert!(wait_until(|| net.sent().len() == 2));
    net.push(Step::Fail(BridgeError::Closed { name: "fake" }));
    assert!(wait_until(|| net.opens() == 2));
    thread::sleep(Duration::from_millis(200));
    assert_eq!(net.opens(), 2, "no third socket without a change notice");

    watcher.notify_retry();
    assert!(wait_until(|| net.opens() == 3));
}

#[test]
fn reset_followed_by_a_failed_open_removes_every_server() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();
    net.fail_opens(1);
    net.push(Step::Fail(BridgeError::Closed { name: "fake" }));
    // The reset opens one new socket at once. That open is the one that fails.
    watcher.notify_retry();
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert!(watcher.snapshot().is_empty());
    // The failed open waits for a change of the phone. A device event tells the watcher.
    assert!(wait_until(|| {
        watcher.notify_retry();
        net.sent().len() == 2
    }));
    net.push(from_ns(&NEW_SERVER_END));
    assert_eq!(next(&rx), Some(ServiceEvent::Synced));
    assert_eq!(watcher.find(4097, 1), None);
}

#[test]
fn bye_from_a_node_removes_only_that_node() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();
    let remote = Server::from_raw(4097, 1, 1, 0x4100);
    net.push(from_ns(&pack5([4, 4097, 1, 1, 0x4100])));
    assert_eq!(next(&rx), Some(ServiceEvent::Added(remote)));

    let bye = pack5([3, 0, 0, 0, 0]);
    // A BYE from a normal port is not from the name service and is dropped.
    net.push(from_addr(&bye, Some(QrtrAddr::new(0, 99))));
    net.push(from_addr(&bye, Some(QrtrAddr::new(0, QRTR_PORT_CTRL))));
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert_eq!(watcher.find_on_node(4097, 1, 0), None);
    assert_eq!(watcher.find_on_node(4097, 1, 1), Some(remote));
    assert_eq!(watcher.drops().foreign, 1);
}

#[test]
fn requested_resync_corrects_a_missed_del_server() {
    let net = FakeNet::new();
    let watcher = Watcher::start(4097, net.factory()).unwrap();
    let rx = watcher.subscribe();
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_END),
    ]);
    assert_eq!(next(&rx), Some(ServiceEvent::Added(diag_cmd(35))));
    assert_eq!(next(&rx), Some(ServiceEvent::Synced));

    // The DEL_SERVER for port 35 never arrived. The fresh list shows only the DCI server. The
    // owner asks for the re-sync, as it does after a modem restart.
    net.push_private_replies(vec![
        from_ns(&NEW_SERVER_DIAG_DCI),
        from_ns(&NEW_SERVER_END),
    ]);
    watcher.request_resync();
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert_eq!(
        next(&rx),
        Some(ServiceEvent::Added(Server::from_raw(4097, 3, 0, 38)))
    );
    assert_eq!(watcher.find(4097, 1), None);
    assert_eq!(watcher.find(4097, 3).unwrap().port, 38);
    // The re-sync used its own socket. The persistent lookup socket is still the first one.
    assert_eq!(watcher.opens(), 1);
}

#[test]
fn dropped_datagram_triggers_a_resync() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();
    net.push_private_replies(vec![from_ns(&NEW_SERVER_END)]);
    // A short datagram can be a lost DEL_SERVER.
    net.push(from_ns(&DEL_SERVER_DIAG_CMD[..10]));
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert!(watcher.snapshot().is_empty());
    assert_eq!(watcher.drops().short, 1);
}

#[test]
fn failed_opens_and_sends_wait_for_a_device_event_and_then_try_again() {
    let net = FakeNet::new();
    net.fail_opens(2);
    net.fail_sends(1);
    let watcher = Watcher::start(4097, net.factory()).unwrap();
    let rx = watcher.subscribe();
    // Each failure waits for a change of the phone; the test sends one as the uevent would.
    assert!(wait_until(|| {
        watcher.notify_retry();
        net.sent().len() == 1
    }));
    net.push_all(vec![
        from_ns(&NEW_SERVER_DIAG_DCI),
        from_ns(&NEW_SERVER_END),
    ]);
    assert_eq!(
        next(&rx),
        Some(ServiceEvent::Added(Server::from_raw(4097, 3, 0, 38)))
    );
    assert_eq!(next(&rx), Some(ServiceEvent::Synced));
    // Two opens failed, the first good socket failed to send, the second good socket worked.
    assert_eq!(net.opens(), 2);
}

#[test]
fn late_subscriber_gets_a_snapshot_first() {
    let net = FakeNet::new();
    let (watcher, _rx) = synced_watcher(&net).unwrap();
    let late = watcher.subscribe();
    assert_eq!(next(&late), Some(ServiceEvent::Added(diag_cmd(35))));
    assert_eq!(next(&late), Some(ServiceEvent::Synced));
    net.push(from_ns(&DEL_SERVER_DIAG_CMD));
    assert_eq!(next(&late), Some(ServiceEvent::Removed(diag_cmd(35))));
}

#[test]
fn new_server_on_a_used_address_replaces_the_old_server() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();
    // Same node and port, now version 3.
    net.push(from_ns(&pack5([4, 4097, 3, 0, 35])));
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    assert_eq!(
        next(&rx),
        Some(ServiceEvent::Added(Server::from_raw(4097, 3, 0, 35)))
    );
    assert_eq!(watcher.find(4097, 1), None);
    assert_eq!(watcher.snapshot().len(), 1);
}

#[test]
fn repeated_new_server_sends_no_event() {
    let net = FakeNet::new();
    let (_watcher, rx) = synced_watcher(&net).unwrap();
    net.push(from_ns(&NEW_SERVER_DIAG_CMD));
    net.push(from_ns(&DEL_SERVER_DIAG_CMD));
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
}

#[test]
fn bad_datagrams_are_dropped_and_counted_and_never_stop_the_watcher() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();
    // The oversized and the short datagram cause a re-sync on a second socket when the socket
    // queue is empty: one per burst, and a burst can split. The first still sees port 35. The
    // second comes after the DEL_SERVER and sees nothing.
    net.push_private_replies(vec![
        from_ns(&NEW_SERVER_DIAG_CMD),
        from_ns(&NEW_SERVER_END),
    ]);
    net.push_private_replies(vec![from_ns(&NEW_SERVER_END)]);
    let mut oversized = NEW_SERVER_DIAG_DCI.to_vec();
    oversized.resize(MAX_FRAME_LEN.saturating_add(1), 0);
    net.push_all(vec![
        from_ns(&oversized),
        from_ns(&NEW_SERVER_DIAG_DCI[..3]),
        from_addr(&NEW_SERVER_DIAG_DCI, Some(QrtrAddr::new(0, 12))),
        from_ns(&pack5([0xFFFF, 0, 0, 0, 0])),
        from_ns(&DEL_SERVER_DIAG_CMD),
    ]);
    assert_eq!(next(&rx), Some(ServiceEvent::Removed(diag_cmd(35))));
    let drops = watcher.drops();
    assert_eq!(drops.oversized, 1);
    assert_eq!(drops.short, 1);
    assert_eq!(drops.foreign, 1);
    assert_eq!(drops.unknown, 1);
    assert_eq!(watcher.opens(), 1);
}

#[test]
fn slow_subscriber_is_disconnected_after_its_queue_fills() {
    let net = FakeNet::new();
    let (watcher, fast) = synced_watcher(&net).unwrap();
    drop(fast);
    let slow = watcher.subscribe();
    // The snapshot puts two events in the queue.
    // Each pair sends two events, so this sends twice the queue length.
    let mut steps = Vec::new();
    for _ in 0..SUBSCRIBER_QUEUE_LEN {
        steps.push(from_ns(&DEL_SERVER_DIAG_CMD));
        steps.push(from_ns(&NEW_SERVER_DIAG_CMD));
    }
    // A marker at the end: when it is applied, every earlier step is applied too.
    steps.push(from_ns(&NEW_SERVER_DIAG_DCI));
    net.push_all(steps);
    assert!(wait_until(|| watcher.find(4097, 3).is_some()));

    let mut count = 0_usize;
    loop {
        match slow.recv_timeout(EVENT_WAIT) {
            Ok(_) => count = count.saturating_add(1),
            Err(RecvTimeoutError::Disconnected) => break,
            Err(RecvTimeoutError::Timeout) => panic!("the slow subscriber was not disconnected"),
        }
    }
    assert_eq!(count, SUBSCRIBER_QUEUE_LEN);
    assert_eq!(watcher.drops().subscribers_dropped, 1);
}

#[test]
fn stop_disconnects_subscribers_and_clears_the_map() {
    let net = FakeNet::new();
    let (mut watcher, rx) = synced_watcher(&net).unwrap();
    watcher.stop();
    loop {
        match rx.recv_timeout(EVENT_WAIT) {
            Ok(ServiceEvent::Removed(_)) => {}
            Ok(other) => panic!("unexpected event after stop: {other:?}"),
            Err(RecvTimeoutError::Disconnected) => break,
            Err(RecvTimeoutError::Timeout) => panic!("subscriber was not disconnected"),
        }
    }
    assert!(watcher.snapshot().is_empty());
    assert!(!watcher.is_synced());
    // A second stop does nothing.
    watcher.stop();
    // A subscriber after stop gets a closed receiver.
    let after = watcher.subscribe();
    assert!(matches!(
        after.recv_timeout(EVENT_WAIT),
        Err(RecvTimeoutError::Disconnected)
    ));
}

#[test]
fn dropping_the_watcher_stops_the_thread() {
    let net = FakeNet::new();
    let (watcher, rx) = synced_watcher(&net).unwrap();
    drop(watcher);
    loop {
        match rx.recv_timeout(EVENT_WAIT) {
            Ok(_) => {}
            Err(RecvTimeoutError::Disconnected) => break,
            Err(RecvTimeoutError::Timeout) => panic!("subscriber was not disconnected"),
        }
    }
}
