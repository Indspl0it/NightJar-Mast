//! The server over a real Unix socket: authentication, framing limits, set-up, batching,
//! replay after a reconnect, the client killed mid-batch, busy, unsupported types and drain.
#![cfg(any(target_os = "linux", target_os = "android"))]

mod support;

use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::thread;
use std::time::{Duration, Instant};

use nj_ipc::limits::{
    BATCH_MAX_EVENTS, JOB_QUEUE_LEN, MAX_FRAME_BYTES, MIN_API_LEVEL, WRITE_TIMEOUT,
};
use nj_ipc::session::UNSUPPORTED_MESSAGE;
use nj_ipc::{IpcServer, ListenAddr, PeerAuthenticator, ServerConfig};
use nj_peerauth::{AuthConfig, CertPin};
use nj_proto::v1::{
    BackupRequest, Command, ExtStatus, FileRead, Frame, OfflineDecodeRequest, ProbeRequest,
    RestoreAll, RingClear, RingDrain, RingEvents, RingReplay, StreamKind, WriteRequest, command,
    command_result, frame, hello_ack, hello_reject, normalized_event, offline_decode_request,
    write_result,
};
use nj_ringbuf::ring::{Ring, RingConfig};

use support::{
    AnyResult, Client, Harness, TEST_PIN, TempDir, TestResult, WAIT, configure, event_seqs, hello,
    own_uid, socket_name, subscribe, wrap,
};

fn wait_for(mut check: impl FnMut() -> bool) -> TestResult {
    let deadline = Instant::now().checked_add(WAIT).ok_or("time overflow")?;
    while !check() {
        if Instant::now() >= deadline {
            return Err("condition not met before the time limit".into());
        }
        thread::sleep(Duration::from_millis(10));
    }
    Ok(())
}

fn goodbye_reason(frame: Option<Frame>) -> Option<String> {
    match frame {
        Some(Frame {
            body: Some(frame::Body::Goodbye(bye)),
        }) => Some(bye.reason),
        _ => None,
    }
}

// ---------------------------------------------------------------------------------------------
// Authentication
// ---------------------------------------------------------------------------------------------

#[test]
fn peer_with_another_uid_is_closed_before_any_read() -> TestResult {
    // The production check, with an app UID that is not ours: the UID check fails first.
    let dir = TempDir::new("auth-uid")?;
    let (ring, _) = Ring::open(
        dir.path(),
        RingConfig::with_capacity_bytes(support::RING_BYTES)?,
    )?;
    let other_uid = own_uid()?.wrapping_add(1);
    let config = AuthConfig::with_paths(
        other_uid,
        CertPin::release()?,
        PathBuf::from("/nonexistent/packages.list"),
        PathBuf::from("/nonexistent/app"),
    );
    let name = socket_name("auth-uid");
    let server = IpcServer::start(
        ServerConfig::new(ListenAddr::Abstract(name.clone()), TEST_PIN, || 1),
        ring,
        Box::new(support::Recorder::default()),
        Box::new(PeerAuthenticator::new(config)),
    )?;
    let mut client = Client::connect(&name)?;
    // The hello is never read: the server closes the socket and answers nothing.
    let _ = client.send(&hello(MIN_API_LEVEL));
    assert!(client.is_closed_within(WAIT)?);
    wait_for(|| server.auth_rejects() == 1)?;
    assert!(!server.has_session());
    let report = server.shutdown();
    assert!(!report.session_was_active);
    Ok(())
}

#[test]
fn auth_reject_is_counted_in_health() -> TestResult {
    let harness = Harness::start("auth-health")?;
    harness.reject.store(true, Ordering::SeqCst);
    let mut rejected = harness.connect()?;
    assert!(rejected.is_closed_within(WAIT)?);
    wait_for(|| harness.server().is_ok_and(|s| s.auth_rejects() == 1))?;

    harness.reject.store(false, Ordering::SeqCst);
    let mut client = harness.connect()?;
    client.send(&hello(MIN_API_LEVEL))?;
    let _ = client.recv_message(WAIT)?;
    client.send(&configure(harness.uid))?;
    client.send(&subscribe(&[StreamKind::Health], None))?;
    let health = loop {
        match client.recv(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::Health(health)),
            }) => break health,
            Some(_) => {}
            None => return Err("closed before Health".into()),
        }
    };
    assert_eq!(health.auth_rejects, 1);
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Framing and hello
// ---------------------------------------------------------------------------------------------

#[test]
fn length_above_one_mib_closes_the_connection() -> TestResult {
    let harness = Harness::start("too-large")?;
    let mut client = harness.connect()?;
    let len = u32::try_from(MAX_FRAME_BYTES)?.saturating_add(1);
    client.send_raw(&len.to_be_bytes())?;
    assert!(client.is_closed_within(WAIT)?);
    harness.wait_no_session()?;
    Ok(())
}

#[test]
fn api_level_outside_the_range_gets_hello_reject_then_close() -> TestResult {
    let harness = Harness::start("api-level")?;
    let mut client = harness.connect()?;
    client.send(&hello(99))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::HelloReject(reject)),
        }) => assert_eq!(reject.reason(), hello_reject::Reason::ApiLevel),
        other => return Err(format!("expected HelloReject, got {other:?}").into()),
    }
    assert!(client.is_closed_within(WAIT)?);
    Ok(())
}

#[test]
fn second_connection_gets_busy() -> TestResult {
    let harness = Harness::start("busy")?;
    let mut first = harness.connect()?;
    let _ = first.setup(harness.uid, None)?;
    wait_for(|| harness.server().is_ok_and(IpcServer::has_session))?;
    let mut second = harness.connect()?;
    match second.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::HelloReject(reject)),
        }) => assert_eq!(reject.reason(), hello_reject::Reason::Busy),
        other => return Err(format!("expected HelloReject, got {other:?}").into()),
    }
    assert!(second.is_closed_within(WAIT)?);
    Ok(())
}

/// The app restarts while its old session's worker still runs a long request. The new
/// connection gets its session at once, and its requests wait for the old worker.
///
/// Two threads meet here: the old worker is held inside a command, and the test thread
/// connects again. On the old code the session counted as running until the worker ended, so
/// `wait_no_session` hung until its time limit and the connect got `REASON_BUSY`.
#[test]
fn an_app_restart_during_a_long_request_reconnects_at_once() -> TestResult {
    let harness = Harness::start("restart-reconnect")?;
    let mut first = harness.connect()?;
    let _ = first.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    // The worker of the first session is held inside a command.
    harness.recorder.hold.store(true, Ordering::SeqCst);
    first.send(&wrap(frame::Body::Command(Command {
        id: 1,
        kind: command::Kind::Verno as i32,
        read_only: true,
        ..Command::default()
    })))?;
    wait_for(|| harness.recorder.calls().contains(&"command:1".to_owned()))?;
    // The app dies: its socket closes while the command still runs.
    drop(first);
    harness.wait_no_session()?;
    assert!(harness.recorder.hold.load(Ordering::SeqCst));

    let mut second = harness.connect()?;
    let _ = second.setup(harness.uid, None)?;
    wait_for(|| harness.server().is_ok_and(IpcServer::has_session))?;
    second.send(&wrap(frame::Body::WriteRequest(WriteRequest {
        txn_id: 9,
        ..WriteRequest::default()
    })))?;
    // The write of the new session waits behind the old worker: nothing of the new session
    // reaches the handler while the old command runs.
    thread::sleep(Duration::from_millis(200));
    let calls = harness.recorder.calls();
    assert!(!calls.contains(&"write:9".to_owned()), "{calls:?}");
    assert_eq!(
        calls.iter().filter(|c| c.starts_with("configure")).count(),
        1,
        "{calls:?}"
    );

    harness.recorder.hold.store(false, Ordering::SeqCst);
    loop {
        match second.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::WriteResult(result)),
            }) => {
                assert_eq!(result.txn_id, 9);
                break;
            }
            Some(_) => {}
            None => return Err("closed before the WriteResult".into()),
        }
    }
    // The handler saw, in this order: the old command, the end of the old session, the start
    // of the new one, its configure, its write.
    let calls = harness.recorder.calls();
    let nth = |prefix: &str, n: usize| {
        calls
            .iter()
            .enumerate()
            .filter(|(_, c)| c.starts_with(prefix))
            .nth(n)
            .map(|(i, _)| i)
    };
    let order = [
        nth("command:1", 0),
        nth("session_ended", 0),
        nth("session_started", 1),
        nth("configure", 1),
        nth("write:9", 0),
    ];
    assert!(order.iter().all(Option::is_some), "{calls:?}");
    assert!(
        order.windows(2).all(|pair| pair.first() < pair.get(1)),
        "{calls:?}"
    );
    assert!(!harness.recorder.overlap.load(Ordering::SeqCst));
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Message types
// ---------------------------------------------------------------------------------------------

#[test]
fn unknown_frame_gets_unsupported_and_the_session_goes_on() -> TestResult {
    let harness = Harness::start("unsupported")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&Frame { body: None })?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::CommandResult(result)),
        }) => {
            assert_eq!(result.status(), command_result::Status::Unsupported);
            assert_eq!(result.error_code, UNSUPPORTED_MESSAGE);
        }
        other => return Err(format!("expected CommandResult, got {other:?}").into()),
    }
    // The session still works: a command reaches the handler and gets its own id back.
    client.send(&wrap(frame::Body::Command(Command {
        id: 42,
        kind: command::Kind::Verno as i32,
        read_only: true,
        ..Command::default()
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::CommandResult(result)),
        }) => {
            assert_eq!(result.id, 42);
            assert_eq!(result.status(), command_result::Status::Ok);
        }
        other => return Err(format!("expected CommandResult, got {other:?}").into()),
    }
    let calls = harness.recorder.calls();
    assert!(calls.contains(&format!("configure:{}", harness.uid)));
    assert!(calls.contains(&"subscribed:None".to_owned()));
    assert!(calls.contains(&"command:42".to_owned()));
    Ok(())
}

#[test]
fn probe_and_backup_requests_reach_the_handler_and_get_their_own_answers() -> TestResult {
    let harness = Harness::start("ext-routing")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&wrap(frame::Body::ProbeRequest(ProbeRequest {
        request_id: 51,
        version: 1,
        timeout_ms: 2_000,
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::ProbeResult(result)),
        }) => {
            assert_eq!(result.request_id, 51);
            assert_eq!(result.status(), ExtStatus::Ok);
        }
        other => return Err(format!("expected ProbeResult, got {other:?}").into()),
    }
    // The recorder keeps the default backup body: unsupported, with the request id.
    client.send(&wrap(frame::Body::BackupRequest(BackupRequest {
        request_id: 52,
        version: 1,
        partitions: vec!["modemst1".to_owned()],
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::BackupResult(result)),
        }) => {
            assert_eq!(result.request_id, 52);
            assert_eq!(result.status(), ExtStatus::Unsupported);
            assert!(result.items.is_empty());
        }
        other => return Err(format!("expected BackupResult, got {other:?}").into()),
    }
    // An unknown command kind is refused by the session and never reaches the handler.
    client.send(&wrap(frame::Body::Command(Command {
        id: 53,
        kind: 9_999,
        read_only: true,
        ..Command::default()
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::CommandResult(result)),
        }) => {
            assert_eq!(result.id, 53);
            assert_eq!(result.status(), command_result::Status::Unsupported);
            assert_eq!(result.error_code, "unknown_kind");
        }
        other => return Err(format!("expected CommandResult, got {other:?}").into()),
    }
    let calls = harness.recorder.calls();
    assert!(calls.contains(&"probe:51:2000".to_owned()));
    assert!(!calls.contains(&"command:53".to_owned()));
    Ok(())
}

#[test]
fn writes_wait_for_setup_and_restore_is_always_accepted() -> TestResult {
    let harness = Harness::start("setup-write")?;
    let mut client = harness.connect()?;
    client.send(&hello(MIN_API_LEVEL))?;
    let _ = client.recv_message(WAIT)?;
    // Before set-up: refused, and the handler never sees the write.
    client.send(&wrap(frame::Body::WriteRequest(WriteRequest {
        txn_id: 5,
        ..WriteRequest::default()
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::WriteResult(result)),
        }) => {
            assert_eq!(result.txn_id, 5);
            assert_eq!(result.status(), write_result::Status::RefusedAllowlist);
        }
        other => return Err(format!("expected WriteResult, got {other:?}").into()),
    }
    client.send(&wrap(frame::Body::RestoreAll(RestoreAll { request_id: 6 })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::RestoreReport(report)),
        }) => assert_eq!(report.request_id, 6),
        other => return Err(format!("expected RestoreReport, got {other:?}").into()),
    }
    // After set-up, the write reaches the handler with its own txn id.
    client.send(&configure(harness.uid))?;
    client.send(&subscribe(&[StreamKind::Health], None))?;
    client.send(&wrap(frame::Body::WriteRequest(WriteRequest {
        txn_id: 7,
        ..WriteRequest::default()
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::WriteResult(result)),
        }) => {
            assert_eq!(result.txn_id, 7);
            assert_eq!(result.status(), write_result::Status::Written);
        }
        other => return Err(format!("expected WriteResult, got {other:?}").into()),
    }
    let calls = harness.recorder.calls();
    assert!(!calls.contains(&"write:5".to_owned()));
    assert!(calls.contains(&"write:7".to_owned()));
    assert!(calls.contains(&"restore:6".to_owned()));
    Ok(())
}

#[test]
fn restore_all_gets_a_real_report_when_the_request_queue_is_full() -> TestResult {
    let harness = Harness::start("restore-full")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    // The first command holds the worker. The next ones fill the queue, the rest are busy.
    harness.recorder.hold.store(true, Ordering::SeqCst);
    let extra = 5_u64;
    let total = u64::try_from(JOB_QUEUE_LEN)?
        .saturating_add(1)
        .saturating_add(extra);
    for id in 1..=total {
        client.send(&wrap(frame::Body::Command(Command {
            id,
            kind: command::Kind::Verno as i32,
            read_only: true,
            ..Command::default()
        })))?;
    }
    client.send(&wrap(frame::Body::RestoreAll(RestoreAll {
        request_id: 77,
    })))?;
    // Busy answers prove that the queue is full.
    let mut busy = 0_u64;
    while busy < extra {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::CommandResult(result)),
            }) if result.status() == command_result::Status::Refused => {
                assert_eq!(result.error_code, "busy");
                busy = busy.saturating_add(1);
            }
            Some(_) => {}
            None => return Err("closed while the queue was full".into()),
        }
    }
    // Give the session time to take the restore, then free the worker.
    thread::sleep(Duration::from_millis(200));
    harness.recorder.hold.store(false, Ordering::SeqCst);
    let report = loop {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::RestoreReport(report)),
            }) => break report,
            Some(_) => {}
            None => return Err("closed before the RestoreReport".into()),
        }
    };
    assert_eq!(report.request_id, 77);
    assert!(report.items.iter().all(|item| item.target != "busy"));
    wait_for(|| harness.recorder.calls().contains(&"restore:77".to_owned()))?;
    let runs = harness
        .recorder
        .calls()
        .iter()
        .filter(|c| c.starts_with("restore:"))
        .count();
    assert_eq!(runs, 1);
    Ok(())
}

#[test]
fn refused_configure_is_answered_and_the_session_goes_on() -> TestResult {
    let harness = Harness::start("configure-refused")?;
    let mut client = harness.connect()?;
    client.send(&hello(MIN_API_LEVEL))?;
    let _ = client.recv_message(WAIT)?;
    client.send(&wrap(frame::Body::Configure(nj_proto::v1::Configure {
        profile_bytes: b"bad".to_vec(),
        app_uid: harness.uid,
        cert_pin: TEST_PIN.to_vec(),
        ..nj_proto::v1::Configure::default()
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::CommandResult(result)),
        }) => {
            assert_eq!(result.id, 0);
            assert_eq!(result.status(), command_result::Status::Refused);
            assert_eq!(result.error_code, "profile_too_large");
        }
        other => return Err(format!("expected CommandResult, got {other:?}").into()),
    }
    // The connection stays open: set-up goes on and events still flow.
    client.send(&subscribe(&[StreamKind::Events], None))?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    harness.publish_range(1..=3)?;
    let batches = client.collect_events(3)?;
    assert_eq!(event_seqs(&batches), vec![1, 2, 3]);
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Event batches
// ---------------------------------------------------------------------------------------------

#[test]
fn events_arrive_in_order_in_batches_of_at_most_256() -> TestResult {
    let harness = Harness::start("batches")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    // Wait until the subscription is active, then publish.
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    harness.publish_range(1..=600)?;
    let batches = client.collect_events(600)?;
    let mut expected_ring_seq = None;
    for batch in &batches {
        assert!(batch.events.len() <= BATCH_MAX_EVENTS);
        assert_eq!(batch.dropped, 0);
        let first = batch.first_seq.ok_or("batch without first_seq")?;
        let last = batch.last_seq.ok_or("batch without last_seq")?;
        assert_eq!(
            last.checked_sub(first).and_then(|d| d.checked_add(1)),
            Some(u64::try_from(batch.events.len())?)
        );
        if let Some(expected) = expected_ring_seq {
            assert_eq!(first, expected, "a gap between batches");
        }
        expected_ring_seq = last.checked_add(1);
    }
    assert_eq!(event_seqs(&batches), (1..=600).collect::<Vec<u64>>());
    Ok(())
}

#[test]
fn a_single_event_is_sent_without_waiting_for_more() -> TestResult {
    let harness = Harness::start("latency")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    let start = Instant::now();
    harness.publish_range(1..=1)?;
    let batch = client.recv_batch(WAIT)?;
    // The session sends in the turn that the publish wakes. There is no batch age to wait for. A
    // loaded test machine adds scheduling delay, so this checks a loose bound.
    assert!(start.elapsed() < Duration::from_millis(500));
    assert_eq!(batch.events.len(), 1);
    Ok(())
}

#[test]
fn drops_are_reported_in_the_next_batch() -> TestResult {
    let harness = Harness::start("drops")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    harness.server()?.note_dropped(3);
    let batch = client.recv_batch(WAIT)?;
    assert_eq!(batch.dropped, 3);
    assert!(batch.events.is_empty());
    assert_eq!(harness.server()?.dropped_total(), 3);
    Ok(())
}

#[test]
fn events_published_while_no_app_is_connected_are_replayed() -> TestResult {
    let harness = Harness::start("offline")?;
    harness.publish_range(1..=50)?;
    let mut client = harness.connect()?;
    // from_seq 0 means "from the oldest record", without a gap.
    let ack = client.setup(harness.uid, Some(0))?;
    let first = ack.ring_first_seq.ok_or("empty ring")?;
    let last = ack.ring_last_seq.ok_or("empty ring")?;
    assert_eq!(last.checked_sub(first), Some(49));
    let batches = client.collect_events(50)?;
    assert!(batches.iter().all(|b| {
        b.events
            .iter()
            .all(|e| !matches!(e.body, Some(normalized_event::Body::MonitoringGap(_))))
    }));
    assert_eq!(event_seqs(&batches), (1..=50).collect::<Vec<u64>>());
    Ok(())
}

#[test]
fn client_killed_mid_batch_loses_no_event_after_reconnect() -> TestResult {
    let harness = Harness::start("killed")?;
    let mut first = harness.connect()?;
    let _ = first.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    harness.publish_range(1..=300)?;
    // Read one batch only, then die without Goodbye.
    let batch = first.recv_batch(WAIT)?;
    let last_seen = batch.last_seq.ok_or("first batch without last_seq")?;
    let seen = event_seqs(&[batch]);
    drop(first);
    // Events keep coming while the app is gone.
    harness.publish_range(301..=500)?;
    harness.wait_no_session()?;

    let mut second = harness.connect()?;
    let _ = second.setup(harness.uid, last_seen.checked_add(1))?;
    let want = 500_usize.saturating_sub(seen.len());
    let batches = second.collect_events(want)?;
    assert!(
        !batches
            .iter()
            .flat_map(|b| b.events.iter())
            .any(|e| matches!(e.body, Some(normalized_event::Body::MonitoringGap(_)))),
        "the ring still holds every event, so no gap may be reported"
    );
    let mut all = seen;
    all.extend(event_seqs(&batches));
    assert_eq!(all, (1..=500).collect::<Vec<u64>>());
    Ok(())
}

#[test]
fn from_seq_that_the_ring_lost_gets_monitoring_gap_first() -> TestResult {
    // A 16 KiB ring holds a few hundred small events. Publish many more.
    let harness = Harness::start_with("gap", 16_384)?;
    harness.publish_range(1..=2_000)?;
    let mut client = harness.connect()?;
    let ack = client.setup(harness.uid, Some(1))?;
    let oldest = ack.ring_first_seq.ok_or("empty ring")?;
    assert!(oldest > 1, "the ring must have overwritten seq 1");
    let batch = client.recv_batch(WAIT)?;
    assert!(matches!(
        batch.events.first().and_then(|e| e.body.as_ref()),
        Some(normalized_event::Body::MonitoringGap(_))
    ));
    assert_eq!(batch.first_seq, Some(oldest));
    // After the marker the events continue without a hole up to the newest one.
    let mut batches = vec![batch];
    let left = usize::try_from(2_000_u64.saturating_sub(oldest).saturating_add(1))?;
    let have = event_seqs(&batches).len();
    batches.extend(client.collect_events(left.saturating_sub(have))?);
    assert_eq!(event_seqs(&batches), (oldest..=2_000).collect::<Vec<u64>>());
    Ok(())
}

/// Reads the parts of one ring replay answer: the events and the last part.
fn collect_ring_replay(client: &mut Client) -> AnyResult<(Vec<u64>, RingEvents)> {
    let mut seqs = Vec::new();
    loop {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::RingEvents(part)),
            }) => {
                seqs.extend(part.events.iter().map(|e| e.seq));
                if part.last {
                    return Ok((seqs, part));
                }
            }
            other => return Err(format!("expected RingEvents, got {other:?}").into()),
        }
    }
}

#[test]
fn ring_replay_sends_the_range_in_parts_and_ring_clear_empties_the_ring() -> TestResult {
    let harness = Harness::start("ring-replay")?;
    harness.publish_range(1..=600)?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&wrap(frame::Body::RingReplay(RingReplay {
        request_id: 7,
        version: 1,
        from_seq: 0,
        to_seq: 400,
        max_events: 0,
    })))?;
    let (seqs, last) = collect_ring_replay(&mut client)?;
    assert_eq!(seqs, (1..=400).collect::<Vec<u64>>());
    assert_eq!(last.request_id, 7);
    assert_eq!(last.status(), ExtStatus::Ok);
    assert_eq!(last.missing, 0);

    // A clear below the newest record removes the oldest events only.
    client.send(&wrap(frame::Body::RingClear(RingClear {
        request_id: 8,
        version: 1,
        up_to_seq: 500,
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::ExtAck(ack)),
        }) => {
            assert_eq!(ack.request_id, 8);
            assert_eq!(ack.status(), ExtStatus::Ok);
        }
        other => return Err(format!("expected ExtAck, got {other:?}").into()),
    }
    client.send(&wrap(frame::Body::RingReplay(RingReplay {
        request_id: 11,
        version: 1,
        from_seq: 0,
        to_seq: u64::MAX,
        max_events: 0,
    })))?;
    let (seqs, last) = collect_ring_replay(&mut client)?;
    assert_eq!(seqs, (501..=600).collect::<Vec<u64>>());
    assert_eq!(last.status(), ExtStatus::Ok);
    // A clear up to the newest record empties the ring.
    client.send(&wrap(frame::Body::RingClear(RingClear {
        request_id: 9,
        version: 1,
        up_to_seq: u64::MAX,
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::ExtAck(ack)),
        }) => {
            assert_eq!(ack.request_id, 9);
            assert_eq!(ack.status(), ExtStatus::Ok);
        }
        other => return Err(format!("expected ExtAck, got {other:?}").into()),
    }
    client.send(&wrap(frame::Body::RingReplay(RingReplay {
        request_id: 10,
        version: 1,
        from_seq: 0,
        to_seq: u64::MAX,
        max_events: 0,
    })))?;
    let (seqs, last) = collect_ring_replay(&mut client)?;
    assert!(seqs.is_empty());
    assert_eq!(last.status(), ExtStatus::Ok);
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Shutdown
// ---------------------------------------------------------------------------------------------

#[test]
fn shutdown_sends_every_ring_event_then_goodbye() -> TestResult {
    let mut harness = Harness::start("drain")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    harness.publish_range(1..=1_000)?;
    let server = harness.server.take().ok_or("server stopped")?;
    let stopper = thread::spawn(move || server.shutdown());

    let mut seqs = Vec::new();
    let bye = loop {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::EventBatch(batch)),
            }) => seqs.extend(event_seqs(&[batch])),
            other => break other,
        }
    };
    assert_eq!(goodbye_reason(bye).as_deref(), Some("shutdown"));
    assert_eq!(seqs, (1..=1_000).collect::<Vec<u64>>());
    let report = stopper.join().map_err(|_| "the shutdown thread panicked")?;
    assert!(report.session_was_active);
    assert_eq!(report.threads_left, 0);
    assert!(report.ring_synced);
    Ok(())
}

#[test]
fn shutdown_without_a_session_stops_quickly() -> AnyResult<()> {
    let mut harness = Harness::start("idle-stop")?;
    let start = Instant::now();
    let report = harness.shutdown()?;
    assert!(!report.session_was_active);
    assert_eq!(report.threads_left, 0);
    assert!(start.elapsed() < Duration::from_secs(5));
    // The name is free again after the stop.
    assert!(Client::connect(&harness.name).is_err());
    Ok(())
}

#[test]
fn shutdown_ends_a_silent_connection_without_waiting_for_the_read_timeout() -> AnyResult<()> {
    let mut harness = Harness::start("silent-stop")?;
    // A client that connected and says nothing keeps the reader thread blocked in a read.
    let _silent = harness.connect()?;
    wait_for(|| harness.server().is_ok_and(IpcServer::has_session))?;
    let start = Instant::now();
    let report = harness.shutdown()?;
    assert_eq!(report.threads_left, 0);
    assert!(
        start.elapsed() < Duration::from_secs(5),
        "{:?}",
        start.elapsed()
    );
    Ok(())
}

#[test]
fn an_idle_session_wakes_for_a_published_event_and_for_a_second_one() -> TestResult {
    let harness = Harness::start("wake")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    // Let the session fall asleep with nothing to do, then publish twice with a pause between.
    thread::sleep(Duration::from_millis(300));
    for seq in 1..=2_u64 {
        let start = Instant::now();
        harness.publish_range(seq..=seq)?;
        let batch = client.recv_batch(WAIT)?;
        assert!(start.elapsed() < Duration::from_millis(500), "seq {seq}");
        assert_eq!(event_seqs(&[batch]), vec![seq]);
        thread::sleep(Duration::from_millis(200));
    }
    Ok(())
}

#[test]
fn a_restore_does_not_wait_behind_a_long_command() -> TestResult {
    let harness = Harness::start_with_restorer("restore-own-thread")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    // A read-only command holds the worker thread.
    harness.recorder.hold.store(true, Ordering::SeqCst);
    client.send(&wrap(frame::Body::Command(Command {
        id: 1,
        kind: command::Kind::Verno as i32,
        read_only: true,
        ..Command::default()
    })))?;
    wait_for(|| harness.recorder.calls().contains(&"command:1".to_owned()))?;
    client.send(&wrap(frame::Body::RestoreAll(RestoreAll {
        request_id: 31,
    })))?;
    // The report comes while the command still runs.
    let report = loop {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::RestoreReport(report)),
            }) => break report,
            Some(_) => {}
            None => return Err("closed before the RestoreReport".into()),
        }
    };
    assert_eq!(report.request_id, 31);
    assert!(harness.recorder.hold.load(Ordering::SeqCst));
    assert!(harness.recorder.calls().contains(&"restorer:31".to_owned()));
    assert!(!harness.recorder.calls().contains(&"restore:31".to_owned()));
    harness.recorder.hold.store(false, Ordering::SeqCst);
    Ok(())
}

#[test]
fn a_write_and_a_restore_never_run_at_the_same_time() -> TestResult {
    let harness = Harness::start_with_restorer("restore-journal-lock")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    for round in 0..5_u64 {
        client.send(&wrap(frame::Body::WriteRequest(WriteRequest {
            txn_id: 100_u64.saturating_add(round),
            ..WriteRequest::default()
        })))?;
        client.send(&wrap(frame::Body::RestoreAll(RestoreAll {
            request_id: 200_u64.saturating_add(round),
        })))?;
    }
    let mut writes = 0_u32;
    let mut reports = 0_u32;
    while writes < 5 || reports < 1 {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::WriteResult(_)),
            }) => writes = writes.saturating_add(1),
            Some(Frame {
                body: Some(frame::Body::RestoreReport(_)),
            }) => reports = reports.saturating_add(1),
            Some(_) => {}
            None => return Err("closed before the answers".into()),
        }
    }
    assert!(
        !harness.recorder.overlap.load(Ordering::SeqCst),
        "a write and a restore ran at the same time"
    );
    Ok(())
}

#[test]
fn ring_drain_sends_the_events_from_a_seq_to_the_newest() -> TestResult {
    let harness = Harness::start("ring-drain")?;
    harness.publish_range(1..=300)?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&wrap(frame::Body::RingDrain(RingDrain {
        request_id: 21,
        version: 1,
        from_seq: 101,
        max_events: 0,
    })))?;
    let (seqs, last) = collect_ring_replay(&mut client)?;
    assert_eq!(seqs, (101..=300).collect::<Vec<u64>>());
    assert_eq!(last.request_id, 21);
    assert_eq!(last.status(), ExtStatus::Ok);
    Ok(())
}

#[test]
fn file_read_reaches_the_handler_and_gets_the_request_id() -> TestResult {
    let harness = Harness::start("file-read")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&wrap(frame::Body::FileRead(FileRead {
        request_id: 31,
        version: 1,
        path: "/data/adb/nightjar/x.conf".to_owned(),
        offset: 0,
        max_bytes: 10,
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::FileReadResult(result)),
        }) => {
            assert_eq!(result.request_id, 31);
            assert_eq!(result.status(), ExtStatus::Ok);
            assert_eq!(result.data, vec![7, 8, 9]);
            assert!(result.eof);
        }
        other => return Err(format!("expected FileReadResult, got {other:?}").into()),
    }
    assert!(
        harness
            .recorder
            .calls()
            .contains(&"file_read:/data/adb/nightjar/x.conf".to_owned())
    );
    // A path with a dot-dot part never reaches the handler.
    client.send(&wrap(frame::Body::FileRead(FileRead {
        request_id: 32,
        version: 1,
        path: "/data/../etc/x".to_owned(),
        offset: 0,
        max_bytes: 10,
    })))?;
    match client.recv_message(WAIT)? {
        Some(Frame {
            body: Some(frame::Body::FileReadResult(result)),
        }) => {
            assert_eq!(result.status(), ExtStatus::Refused);
            assert_eq!(result.error_code, "path_refused");
        }
        other => return Err(format!("expected FileReadResult, got {other:?}").into()),
    }
    assert!(!harness.recorder.calls().iter().any(|c| c.contains("..")));
    Ok(())
}

#[test]
fn offline_decode_sends_every_result_of_the_handler_with_the_request_id() -> TestResult {
    let harness = Harness::start("offline-decode")?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&wrap(frame::Body::OfflineDecodeRequest(
        OfflineDecodeRequest {
            request_id: 41,
            version: 1,
            format: offline_decode_request::Format::Qmdl as i32,
            index: 0,
            data: vec![1, 2, 3],
            last: true,
        },
    )))?;
    let mut lasts = Vec::new();
    for _ in 0..2 {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::OfflineDecodeResult(result)),
            }) => {
                assert_eq!(result.request_id, 41);
                lasts.push(result.last);
            }
            other => return Err(format!("expected OfflineDecodeResult, got {other:?}").into()),
        }
    }
    assert_eq!(lasts, vec![false, true]);
    Ok(())
}

#[test]
fn ring_stats_command_is_answered_by_the_server_with_the_ring_counters() -> TestResult {
    use prost::Message;

    let harness = Harness::start("ring-stats")?;
    harness.publish_range(1..=40)?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&wrap(frame::Body::Command(Command {
        id: 61,
        kind: command::Kind::RingStats as i32,
        read_only: true,
        ..Command::default()
    })))?;
    let result = loop {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::CommandResult(result)),
            }) if result.id == 61 => break result,
            Some(_) => {}
            None => return Err("closed before the CommandResult".into()),
        }
    };
    assert_eq!(result.status(), command_result::Status::Ok);
    let stats = nj_proto::v1::RingStatsResult::decode(result.payload.as_slice())?;
    assert_eq!(stats.newest_seq, 40);
    assert_eq!(stats.oldest_seq, 1);
    assert!(stats.events_total >= 40);
    assert!(stats.capacity_bytes > 0);
    assert!(stats.fill_pct <= 100);
    // The handler never saw the command.
    assert!(!harness.recorder.calls().contains(&"command:61".to_owned()));
    Ok(())
}

/// The app reader stalls longer than the old 5 s write limit while the ring holds about a
/// megabyte of events (far more than the socket buffer), then reads again. The link survives,
/// the replies come back in their order and before the end of the event backlog, and every
/// event arrives once, in order.
/// Waits until the server has no session, for at most `limit`.
fn wait_for_no_session(harness: &Harness, limit: Duration) -> TestResult {
    let deadline = Instant::now().checked_add(limit).ok_or("time overflow")?;
    while harness.server()?.has_session() {
        if Instant::now() >= deadline {
            return Err("the session did not end before the time limit".into());
        }
        thread::sleep(Duration::from_millis(50));
    }
    Ok(())
}

#[test]
fn the_next_hello_ack_tells_how_the_previous_session_ended() -> TestResult {
    const EVENTS: u64 = 40_000;
    let harness = Harness::start_with("session-end", 16 * 1024 * 1024)?;
    let mut first = harness.connect()?;
    let ack = first.setup(harness.uid, None)?;
    assert_eq!(
        ack.previous_session_end(),
        hello_ack::SessionEnd::Unspecified,
        "no earlier session in this bridge run"
    );
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    harness.publish_range(1..=EVENTS)?;
    // The app reads nothing (frozen): the bridge ends the session after its write time limit.
    let limit = WRITE_TIMEOUT
        .checked_add(Duration::from_secs(15))
        .ok_or("time overflow")?;
    wait_for_no_session(&harness, limit)?;
    drop(first);

    let mut second = harness.connect()?;
    let ack = second.setup(harness.uid, None)?;
    assert_eq!(
        ack.previous_session_end(),
        hello_ack::SessionEnd::ClientStalled
    );
    // A session that the app closes reads as closed, not as a stall.
    drop(second);
    wait_for_no_session(&harness, WAIT)?;
    let mut third = harness.connect()?;
    let ack = third.setup(harness.uid, None)?;
    assert_eq!(ack.previous_session_end(), hello_ack::SessionEnd::Closed);
    Ok(())
}

#[test]
fn a_reader_that_stalls_then_resumes_keeps_the_link_and_gets_replies_in_order() -> TestResult {
    const EVENTS: u64 = 40_000;
    let harness = Harness::start_with("stall", 16 * 1024 * 1024)?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .any(|c| c.starts_with("subscribed"))
    })?;
    harness.publish_range(1..=EVENTS)?;
    // The app reads nothing now. Its requests still go out: the bridge reader keeps reading.
    for id in [71_u64, 72, 73] {
        client.send(&wrap(frame::Body::Command(Command {
            id,
            kind: command::Kind::Verno as i32,
            read_only: true,
            ..Command::default()
        })))?;
    }
    thread::sleep(Duration::from_millis(6_500));
    assert!(
        harness.server()?.has_session(),
        "the stall must not end the session"
    );

    let mut replies = Vec::new();
    let mut seqs = Vec::new();
    let mut events_before_last_reply = 0_usize;
    while replies.len() < 3 || u64::try_from(seqs.len())? < EVENTS {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::CommandResult(result)),
            }) => {
                assert_eq!(result.status(), command_result::Status::Ok);
                replies.push(result.id);
                events_before_last_reply = seqs.len();
            }
            Some(Frame {
                body: Some(frame::Body::EventBatch(batch)),
            }) => {
                assert_eq!(batch.dropped, 0);
                seqs.extend(batch.events.iter().map(|event| event.seq));
            }
            Some(other) => return Err(format!("unexpected frame {other:?}").into()),
            None => return Err("the bridge closed the link after the stall".into()),
        }
    }
    assert_eq!(replies, vec![71, 72, 73]);
    assert_eq!(seqs, (1..=EVENTS).collect::<Vec<u64>>());
    assert!(
        u64::try_from(events_before_last_reply)? < EVENTS,
        "a reply does not wait behind the whole event backlog"
    );
    assert!(harness.server()?.has_session());
    Ok(())
}
