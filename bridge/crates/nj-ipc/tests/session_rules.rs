//! Protocol rules of one connection, checked without a socket.

use std::time::Instant;

use nj_ipc::chunks::{CHUNK_INVALID, split_command};
use nj_ipc::limits::{IDENTIFIER_SALT_BYTES, MAX_API_LEVEL, MIN_API_LEVEL};
use nj_ipc::session::{Phase, RingRange, UNSUPPORTED_MESSAGE};
use nj_ipc::{Job, Session, SessionParams, Step, StreamPlan};
use nj_proto::v1::{
    Command, CommandResult, Configure, EventBatch, Frame, Health, Heartbeat, Hello, HelloAck,
    RestoreAll, StreamKind, Subscribe, WriteRequest, command, command_result, frame, hello_reject,
    write_result,
};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const PEER_UID: u32 = 10_234;
const PIN: [u8; 32] = [0xBA; 32];

fn params() -> SessionParams {
    SessionParams {
        peer_uid: PEER_UID,
        cert_pin: PIN,
        session_id: 77,
        bridge_version: "test".to_owned(),
        capabilities: vec!["bridge.running".to_owned()],
    }
}

fn new_session() -> Session {
    Session::new(params())
}

fn wrap(body: frame::Body) -> Frame {
    Frame { body: Some(body) }
}

fn hello(api_level: u32) -> Frame {
    wrap(frame::Body::Hello(Hello {
        api_level,
        identifier_salt: vec![1; IDENTIFIER_SALT_BYTES],
        ..Hello::default()
    }))
}

fn configure() -> Frame {
    wrap(frame::Body::Configure(Configure {
        profile_bytes: vec![1],
        profile_sig: vec![0; 64],
        app_uid: PEER_UID,
        cert_pin: PIN.to_vec(),
        ..Configure::default()
    }))
}

fn subscribe(from_seq: Option<u64>) -> Frame {
    wrap(frame::Body::Subscribe(Subscribe {
        streams: vec![StreamKind::Events as i32, StreamKind::Health as i32],
        from_seq,
        ..Subscribe::default()
    }))
}

fn write(txn_id: u64) -> Frame {
    wrap(frame::Body::WriteRequest(WriteRequest {
        txn_id,
        action_id: "block_2g".to_owned(),
        ..WriteRequest::default()
    }))
}

fn command_frame(id: u64, kind: i32, read_only: bool) -> Frame {
    wrap(frame::Body::Command(Command {
        id,
        kind,
        read_only,
        ..Command::default()
    }))
}

/// A session after Hello, Configure and Subscribe at `now`.
fn active_session(now: Instant) -> Session {
    let mut session = new_session();
    let ring = RingRange::default();
    let _ = session.on_frame(hello(MIN_API_LEVEL), now, ring);
    let _ = session.on_frame(configure(), now, ring);
    let _ = session.on_frame(subscribe(None), now, ring);
    session
}

fn sent_body(steps: &[Step]) -> Option<&frame::Body> {
    steps.iter().find_map(|step| match step {
        Step::Send(frame) => frame.body.as_ref(),
        _ => None,
    })
}

fn closes(steps: &[Step]) -> bool {
    steps.iter().any(|step| matches!(step, Step::Close))
}

fn hello_reject_reason(steps: &[Step]) -> Option<hello_reject::Reason> {
    match sent_body(steps) {
        Some(frame::Body::HelloReject(reject)) => Some(reject.reason()),
        _ => None,
    }
}

fn command_status(steps: &[Step]) -> Option<(u64, command_result::Status, String)> {
    match sent_body(steps) {
        Some(frame::Body::CommandResult(result)) => {
            Some((result.id, result.status(), result.error_code.clone()))
        }
        _ => None,
    }
}

fn write_status(steps: &[Step]) -> Option<write_result::Status> {
    match sent_body(steps) {
        Some(frame::Body::WriteResult(result)) => Some(result.status()),
        _ => None,
    }
}

// ---------------------------------------------------------------------------------------------
// Hello and API level
// ---------------------------------------------------------------------------------------------

#[test]
fn accepted_hello_gets_hello_ack_with_the_ring_range() -> TestResult {
    let now = Instant::now();
    let mut session = new_session();
    let ring = RingRange {
        first: Some(10),
        last: Some(20),
    };
    let steps = session.on_frame(hello(MAX_API_LEVEL), now, ring);
    assert!(!closes(&steps));
    match sent_body(&steps) {
        Some(frame::Body::HelloAck(HelloAck {
            min_api,
            max_api,
            session_id,
            ring_first_seq,
            ring_last_seq,
            capabilities,
            ..
        })) => {
            assert_eq!((*min_api, *max_api), (MIN_API_LEVEL, MAX_API_LEVEL));
            assert_eq!(*session_id, 77);
            assert_eq!((*ring_first_seq, *ring_last_seq), (Some(10), Some(20)));
            assert_eq!(capabilities, &vec!["bridge.running".to_owned()]);
        }
        other => return Err(format!("expected HelloAck, got {other:?}").into()),
    }
    assert_eq!(session.phase(), Phase::AwaitConfigure);
    Ok(())
}

#[test]
fn api_level_outside_the_range_gets_hello_reject_and_close() {
    let now = Instant::now();
    for level in [0, MAX_API_LEVEL.saturating_add(1), u32::MAX] {
        let mut session = new_session();
        let steps = session.on_frame(hello(level), now, RingRange::default());
        assert_eq!(
            hello_reject_reason(&steps),
            Some(hello_reject::Reason::ApiLevel),
            "{level}"
        );
        assert!(closes(&steps));
        assert_eq!(session.phase(), Phase::Closed);
        // Nothing more is handled after the close.
        assert!(
            session
                .on_frame(configure(), now, RingRange::default())
                .is_empty()
        );
    }
}

#[test]
fn first_frame_that_is_not_hello_gets_not_hello() {
    let now = Instant::now();
    for first in [configure(), Frame { body: None }, write(1)] {
        let mut session = new_session();
        let steps = session.on_frame(first, now, RingRange::default());
        assert_eq!(
            hello_reject_reason(&steps),
            Some(hello_reject::Reason::NotHello)
        );
        assert!(closes(&steps));
    }
}

#[test]
fn hello_with_a_salt_of_the_wrong_length_is_rejected() {
    let now = Instant::now();
    for len in [0, 31, 33] {
        let mut session = new_session();
        let frame = wrap(frame::Body::Hello(Hello {
            api_level: MIN_API_LEVEL,
            identifier_salt: vec![1; len],
            ..Hello::default()
        }));
        let steps = session.on_frame(frame, now, RingRange::default());
        assert_eq!(
            hello_reject_reason(&steps),
            Some(hello_reject::Reason::Unspecified)
        );
        assert!(closes(&steps));
    }
}

// ---------------------------------------------------------------------------------------------
// Set-up order
// ---------------------------------------------------------------------------------------------

#[test]
fn setup_in_order_reaches_active_and_hands_requests_to_the_handler() {
    let now = Instant::now();
    let mut session = new_session();
    let ring = RingRange::default();
    let _ = session.on_frame(hello(MIN_API_LEVEL), now, ring);
    let steps = session.on_frame(configure(), now, ring);
    assert!(matches!(steps.as_slice(), [Step::Run(Job::Configure(_))]));
    let steps = session.on_frame(subscribe(Some(5)), now, ring);
    assert_eq!(
        steps.first(),
        Some(&Step::Subscribe(StreamPlan {
            events: true,
            health: true,
            from_seq: Some(5),
            raw_f3: false,
            raw_meta: false,
            qmi_indications: false,
            raw_frames: false,
        }))
    );
    assert!(matches!(steps.get(1), Some(Step::Run(Job::Subscribed(_)))));
    assert_eq!(session.phase(), Phase::Active);
}

#[test]
fn setup_messages_out_of_order_get_goodbye() {
    let now = Instant::now();
    let ring = RingRange::default();
    // Subscribe before Configure.
    let mut session = new_session();
    let _ = session.on_frame(hello(MIN_API_LEVEL), now, ring);
    let steps = session.on_frame(subscribe(None), now, ring);
    assert!(matches!(sent_body(&steps), Some(frame::Body::Goodbye(_))));
    assert!(closes(&steps));
    // A second Configure and a second Hello.
    let mut session = active_session(now);
    assert!(closes(&session.on_frame(configure(), now, ring)));
    let mut session = active_session(now);
    assert!(closes(&session.on_frame(hello(MIN_API_LEVEL), now, ring)));
}

#[test]
fn subscribe_may_repeat_after_setup() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = active_session(now);
    assert!(matches!(
        session.on_frame(write(1), now, ring).as_slice(),
        [Step::Run(Job::Write(_))]
    ));
    let steps = session.on_frame(subscribe(Some(1)), now, ring);
    assert!(!closes(&steps));
    assert!(matches!(steps.first(), Some(Step::Subscribe(_))));
}

#[test]
fn configure_for_another_uid_or_pin_ends_the_session() {
    let now = Instant::now();
    let ring = RingRange::default();
    let wrong_uid = wrap(frame::Body::Configure(Configure {
        app_uid: PEER_UID.saturating_add(1),
        cert_pin: PIN.to_vec(),
        ..Configure::default()
    }));
    let wrong_pin = wrap(frame::Body::Configure(Configure {
        app_uid: PEER_UID,
        cert_pin: vec![0; 32],
        ..Configure::default()
    }));
    for bad in [wrong_uid, wrong_pin] {
        let mut session = new_session();
        let _ = session.on_frame(hello(MIN_API_LEVEL), now, ring);
        let steps = session.on_frame(bad, now, ring);
        assert!(matches!(sent_body(&steps), Some(frame::Body::Goodbye(_))));
        assert!(closes(&steps));
        assert!(!steps.iter().any(|s| matches!(s, Step::Run(_))));
    }
}

// ---------------------------------------------------------------------------------------------
// Every message type reaches its handler; unknown types get Unsupported
// ---------------------------------------------------------------------------------------------

#[test]
fn every_app_request_type_reaches_its_handler() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = active_session(now);
    let steps = session.on_frame(
        command_frame(5, command::Kind::Verno as i32, true),
        now,
        ring,
    );
    assert!(matches!(steps.as_slice(), [Step::Run(Job::Command(c))] if c.id == 5));
    let steps = session.on_frame(write(9), now, ring);
    assert!(matches!(steps.as_slice(), [Step::Run(Job::Write(w))] if w.txn_id == 9));
    let restore = wrap(frame::Body::RestoreAll(RestoreAll { request_id: 3 }));
    let steps = session.on_frame(restore, now, ring);
    assert!(matches!(steps.as_slice(), [Step::Run(Job::Restore(r))] if r.request_id == 3));
    let beat = wrap(frame::Body::Heartbeat(Heartbeat {
        seq: 1,
        sent_elapsed_ns: 1,
    }));
    assert!(session.on_frame(beat, now, ring).is_empty());
    let bye = wrap(frame::Body::Goodbye(nj_proto::v1::Goodbye::default()));
    assert!(closes(&session.on_frame(bye, now, ring)));
}

#[test]
fn unknown_and_bridge_only_types_get_unsupported_and_stay_open() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = active_session(now);
    let cases = [
        Frame { body: None },
        wrap(frame::Body::EventBatch(EventBatch::default())),
        wrap(frame::Body::Health(Health::default())),
        wrap(frame::Body::HelloAck(HelloAck::default())),
        wrap(frame::Body::CommandResult(CommandResult::default())),
    ];
    for case in cases {
        let steps = session.on_frame(case, now, ring);
        assert!(!closes(&steps));
        let status = command_status(&steps);
        assert_eq!(
            status,
            Some((
                0,
                command_result::Status::Unsupported,
                UNSUPPORTED_MESSAGE.to_owned()
            ))
        );
    }
    assert_eq!(session.phase(), Phase::Active);
}

#[test]
fn commands_are_checked_before_the_handler() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = active_session(now);
    let verno = command::Kind::Verno as i32;
    let id_zero = session.on_frame(command_frame(0, verno, false), now, ring);
    assert_eq!(
        command_status(&id_zero).map(|s| s.1),
        Some(command_result::Status::Error)
    );
    let unknown = session.on_frame(command_frame(1, 9_999, false), now, ring);
    assert_eq!(
        command_status(&unknown).map(|s| s.1),
        Some(command_result::Status::Unsupported)
    );
    let unspecified = session.on_frame(command_frame(2, 0, false), now, ring);
    assert_eq!(
        command_status(&unspecified).map(|s| s.1),
        Some(command_result::Status::Unsupported)
    );
    // Number 21 belonged to a removed kind. It is now an unknown kind.
    let removed = session.on_frame(command_frame(3, 21, false), now, ring);
    assert_eq!(
        command_status(&removed).map(|s| (s.1, s.2)),
        Some((
            command_result::Status::Unsupported,
            "unknown_kind".to_owned()
        ))
    );
    let mask = command::Kind::MaskApply as i32;
    let read_only = session.on_frame(command_frame(4, mask, true), now, ring);
    assert_eq!(
        command_status(&read_only).map(|s| s.1),
        Some(command_result::Status::Refused)
    );
    for steps in [id_zero, unknown, unspecified, removed, read_only] {
        assert!(!closes(&steps));
    }
}

// ---------------------------------------------------------------------------------------------
// Writes and restore
// ---------------------------------------------------------------------------------------------

#[test]
fn write_before_setup_is_refused() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = new_session();
    let _ = session.on_frame(hello(MIN_API_LEVEL), now, ring);
    let steps = session.on_frame(write(4), now, ring);
    assert_eq!(
        write_status(&steps),
        Some(write_result::Status::RefusedAllowlist)
    );
}

#[test]
fn write_with_txn_zero_is_refused_without_a_transaction() {
    let now = Instant::now();
    let mut session = active_session(now);
    let steps = session.on_frame(write(0), now, RingRange::default());
    assert_eq!(
        write_status(&steps),
        Some(write_result::Status::RefusedNoTxn)
    );
}

#[test]
fn state_changes_before_setup_is_complete_are_refused() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = new_session();
    let _ = session.on_frame(hello(MIN_API_LEVEL), now, ring);
    let _ = session.on_frame(configure(), now, ring);
    // Subscribe has not come yet.
    assert_eq!(session.phase(), Phase::AwaitSubscribe);
    for kind in [
        command::Kind::MaskApply,
        command::Kind::Shutdown,
        command::Kind::JournalSync,
        command::Kind::PartitionBackup,
    ] {
        let steps = session.on_frame(command_frame(9, kind as i32, false), now, ring);
        assert_eq!(
            command_status(&steps),
            Some((
                9,
                command_result::Status::Refused,
                "setup_incomplete".to_owned()
            )),
            "{kind:?}"
        );
        assert!(!closes(&steps));
    }
    // A read-only kind is fine before set-up.
    let verno = command_frame(10, command::Kind::Verno as i32, true);
    let verno = session.on_frame(verno, now, ring);
    assert!(matches!(verno.as_slice(), [Step::Run(Job::Command(_))]));
    // Every write changes state.
    let steps = session.on_frame(write(11), now, ring);
    assert_eq!(
        write_status(&steps),
        Some(write_result::Status::RefusedAllowlist)
    );
    // After Subscribe the same requests reach the handler.
    let _ = session.on_frame(subscribe(None), now, ring);
    let mask = command_frame(12, command::Kind::MaskApply as i32, false);
    let mask = session.on_frame(mask, now, ring);
    assert!(matches!(mask.as_slice(), [Step::Run(Job::Command(_))]));
    assert!(matches!(
        session.on_frame(write(13), now, ring).as_slice(),
        [Step::Run(Job::Write(_))]
    ));
}

#[test]
fn restore_all_runs_in_every_phase_after_hello() {
    let now = Instant::now();
    let ring = RingRange::default();
    let restore = || wrap(frame::Body::RestoreAll(RestoreAll { request_id: 8 }));
    let mut session = new_session();
    let _ = session.on_frame(hello(MIN_API_LEVEL), now, ring);
    let setup = [configure(), subscribe(None)];
    for next in setup {
        assert!(matches!(
            session.on_frame(restore(), now, ring).as_slice(),
            [Step::Run(Job::Restore(_))]
        ));
        let _ = session.on_frame(next, now, ring);
    }
    assert_eq!(session.phase(), Phase::Active);
    assert!(matches!(
        session.on_frame(restore(), now, ring).as_slice(),
        [Step::Run(Job::Restore(_))]
    ));
}

#[test]
fn uptime_parses_to_nanoseconds() {
    use nj_ipc::session::parse_uptime_ns;
    assert_eq!(parse_uptime_ns("12.34 56.78\n"), Some(12_340_000_000));
    assert_eq!(parse_uptime_ns("7"), Some(7_000_000_000));
    assert_eq!(parse_uptime_ns("1.0000000019"), Some(1_000_000_001));
    assert_eq!(parse_uptime_ns(""), None);
    assert_eq!(parse_uptime_ns("-1.00"), None);
    assert_eq!(parse_uptime_ns(".5"), None);
    assert_eq!(parse_uptime_ns("1.x"), None);
    assert_eq!(parse_uptime_ns("99999999999999999999.0"), None);
}

#[test]
fn export_and_decode_commands_count_as_state_changes() {
    let now = Instant::now();
    let ring = RingRange::default();
    for kind in [command::Kind::BackupExport, command::Kind::DecodeCapture] {
        // A read-only command of these kinds is refused.
        let mut session = active_session(now);
        let steps = session.on_frame(command_frame(5, kind as i32, true), now, ring);
        assert_eq!(
            command_status(&steps).map(|s| (s.1, s.2)),
            Some((command_result::Status::Refused, "read_only".to_owned())),
            "{kind:?}"
        );
        // Before the set-up is complete they are refused too.
        let mut early = new_session();
        let _ = early.on_frame(hello(MIN_API_LEVEL), now, ring);
        let steps = early.on_frame(command_frame(6, kind as i32, false), now, ring);
        assert_eq!(
            command_status(&steps).map(|s| (s.1, s.2)),
            Some((
                command_result::Status::Refused,
                "setup_incomplete".to_owned()
            )),
            "{kind:?}"
        );
        // A normal command reaches the worker.
        let mut ready = active_session(now);
        let steps = ready.on_frame(command_frame(7, kind as i32, false), now, ring);
        assert!(
            steps
                .iter()
                .any(|s| matches!(s, Step::Run(Job::Command(_)))),
            "{kind:?}"
        );
    }
}

fn chunked(id: u64, payload: Vec<u8>, part: usize) -> Vec<Frame> {
    let command = Command {
        id,
        kind: command::Kind::DecodeCapture as i32,
        payload,
        ..Command::default()
    };
    split_command(&command, part)
        .into_iter()
        .map(|c| wrap(frame::Body::Command(c)))
        .collect()
}

fn run_commands(steps: &[Step]) -> Vec<&Command> {
    steps
        .iter()
        .filter_map(|s| match s {
            Step::Run(Job::Command(c)) => Some(c),
            _ => None,
        })
        .collect()
}

#[test]
fn the_parts_of_a_chunked_command_run_as_one_command() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = active_session(now);
    let payload: Vec<u8> = (0..2500_u32).map(|n| (n % 251) as u8).collect();
    let frames = chunked(9, payload.clone(), 1000);
    assert_eq!(frames.len(), 3);
    let mut ran = Vec::new();
    for (i, frame) in frames.into_iter().enumerate() {
        let steps = session.on_frame(frame, now, ring);
        if i < 2 {
            assert!(steps.is_empty(), "part {i} waits");
        } else {
            ran.extend(run_commands(&steps).into_iter().cloned());
        }
    }
    assert_eq!(ran.len(), 1);
    let command = ran.first().cloned().unwrap_or_default();
    assert_eq!(command.id, 9);
    assert_eq!(command.payload, payload);
    assert!(command.chunk.is_none());
}

#[test]
fn a_chunked_command_with_a_wrong_hash_size_order_or_start_gets_chunk_invalid() {
    let now = Instant::now();
    let ring = RingRange::default();
    let payload = vec![7_u8; 3000];
    let check = |frames: Vec<Frame>| -> (usize, Option<(u64, command_result::Status, String)>) {
        let mut session = active_session(now);
        let mut ran: usize = 0;
        let mut last = None;
        for frame in frames {
            let steps = session.on_frame(frame, now, ring);
            ran = ran.saturating_add(run_commands(&steps).len());
            if let Some(status) = command_status(&steps) {
                last = Some(status);
            }
        }
        (ran, last)
    };
    let invalid = Some((3, command_result::Status::Error, CHUNK_INVALID.to_owned()));

    // A wrong hash.
    let mut frames = chunked(3, payload.clone(), 1000);
    if let Some(frame::Body::Command(c)) = frames.last_mut().and_then(|f| f.body.as_mut())
        && let Some(chunk) = c.chunk.as_mut()
    {
        chunk.sha256 = vec![0; 32];
    }
    assert_eq!(check(frames), (0, invalid.clone()));

    // A wrong total size.
    let mut frames = chunked(3, payload.clone(), 1000);
    if let Some(frame::Body::Command(c)) = frames.last_mut().and_then(|f| f.body.as_mut())
        && let Some(chunk) = c.chunk.as_mut()
    {
        chunk.total_bytes = 2999;
    }
    assert_eq!(check(frames), (0, invalid.clone()));

    // A gap: the middle part is missing.
    let mut frames = chunked(3, payload.clone(), 1000);
    frames.remove(1);
    assert_eq!(check(frames), (0, invalid.clone()));

    // A repeated part.
    let mut frames = chunked(3, payload.clone(), 1000);
    let again = frames.get(1).cloned();
    if let Some(again) = again {
        frames.insert(2, again);
    }
    assert_eq!(check(frames), (0, invalid.clone()));

    // Parts out of order.
    let mut frames = chunked(3, payload.clone(), 1000);
    frames.swap(1, 2);
    assert_eq!(check(frames), (0, invalid.clone()));

    // A part without a first part.
    let frames = chunked(3, payload, 1000).into_iter().skip(1).collect();
    assert_eq!(check(frames), (0, invalid));
}

#[test]
fn a_chunked_command_over_sixteen_mebibytes_is_refused() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = active_session(now);
    // The first part claims no size. Parts add up past the cap and the next part is refused.
    let part = vec![1_u8; 900_000];
    let frames = chunked(4, vec![1_u8; 18 * 1_000_000], part.len());
    let mut answered = None;
    for frame in frames {
        let steps = session.on_frame(frame, now, ring);
        if let Some(status) = command_status(&steps) {
            answered = Some(status);
            break;
        }
    }
    assert_eq!(
        answered.map(|s| (s.0, s.1, s.2)),
        Some((4, command_result::Status::Error, CHUNK_INVALID.to_owned()))
    );
}

#[test]
fn a_chunked_command_gets_the_same_checks_as_a_whole_one() {
    let now = Instant::now();
    let ring = RingRange::default();
    // A read-only chunked export is refused once joined.
    let mut session = active_session(now);
    let command = Command {
        id: 8,
        kind: command::Kind::BackupExport as i32,
        read_only: true,
        payload: vec![2_u8; 2000],
        ..Command::default()
    };
    let mut status = None;
    for part in split_command(&command, 1000) {
        let steps = session.on_frame(wrap(frame::Body::Command(part)), now, ring);
        if let Some(found) = command_status(&steps) {
            status = Some((found.0, found.1, found.2));
        }
    }
    assert_eq!(
        status,
        Some((8, command_result::Status::Refused, "read_only".to_owned()))
    );
}
