//! Routing of the probe and partition backup requests through the session, checked without a
//! socket. The session hands the probe and backup command kinds to the request handler as
//! command jobs, and `ProbeRequest` and `BackupRequest` as probe and backup jobs. The session
//! caps the backup list; the handler applies the time limits and the other caps.

use std::time::Instant;

use nj_ipc::limits::{IDENTIFIER_SALT_BYTES, MIN_API_LEVEL};
use nj_ipc::session::{
    MAX_BACKUP_PARTITIONS, MAX_PARTITION_NAME_BYTES, RingRange, UNSUPPORTED_MESSAGE,
};
use nj_ipc::{Job, Session, SessionParams, Step};
use nj_proto::v1::{
    BackupRequest, Command, Configure, ExtAck, ExtStatus, Frame, Hello, ProbeRequest, StreamKind,
    Subscribe, command, command_result, frame,
};

const PEER_UID: u32 = 10_234;
const PIN: [u8; 32] = [0xBA; 32];

/// A kind number that no contract version defines.
const UNKNOWN_KIND: i32 = 9_999;

fn params() -> SessionParams {
    SessionParams {
        peer_uid: PEER_UID,
        cert_pin: PIN,
        session_id: 77,
        bridge_version: "test".to_owned(),
        capabilities: vec!["bridge.running".to_owned()],
    }
}

fn wrap(body: frame::Body) -> Frame {
    Frame { body: Some(body) }
}

fn hello() -> Frame {
    wrap(frame::Body::Hello(Hello {
        api_level: MIN_API_LEVEL,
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

fn subscribe() -> Frame {
    wrap(frame::Body::Subscribe(Subscribe {
        streams: vec![StreamKind::Events as i32],
        ..Subscribe::default()
    }))
}

fn command_frame(id: u64, kind: i32, read_only: bool, payload: Vec<u8>) -> Frame {
    wrap(frame::Body::Command(Command {
        id,
        kind,
        read_only,
        payload,
        timeout_ms: 5_000,
        ..Command::default()
    }))
}

/// A session after Hello only: setup is not complete.
fn hello_session(now: Instant) -> Session {
    let mut session = Session::new(params());
    let _ = session.on_frame(hello(), now, RingRange::default());
    session
}

/// A session after Hello, Configure and Subscribe.
fn active_session(now: Instant) -> Session {
    let mut session = hello_session(now);
    let ring = RingRange::default();
    let _ = session.on_frame(configure(), now, ring);
    let _ = session.on_frame(subscribe(), now, ring);
    session
}

/// The command job of `steps`, if the session handed one to the handler.
fn command_job(steps: &[Step]) -> Option<&Command> {
    steps.iter().find_map(|step| match step {
        Step::Run(Job::Command(command)) => Some(command),
        _ => None,
    })
}

/// The id, status and code of the `CommandResult` that the session sent itself.
fn answer(steps: &[Step]) -> Option<(u64, command_result::Status, String)> {
    steps.iter().find_map(|step| match step {
        Step::Send(Frame {
            body: Some(frame::Body::CommandResult(result)),
        }) => Some((result.id, result.status(), result.error_code.clone())),
        _ => None,
    })
}

fn closes(steps: &[Step]) -> bool {
    steps.iter().any(|step| matches!(step, Step::Close))
}

#[test]
fn a_probe_command_reaches_the_handler_with_its_time_limit() {
    let now = Instant::now();
    let mut session = active_session(now);
    let frame = command_frame(5, command::Kind::Probe as i32, true, Vec::new());
    let steps = session.on_frame(frame, now, RingRange::default());
    let job = command_job(&steps);
    assert!(
        job.is_some(),
        "the probe command did not reach the handler: {steps:?}"
    );
    if let Some(job) = job {
        assert_eq!(job.id, 5);
        assert_eq!(job.kind(), command::Kind::Probe);
        assert_eq!(job.timeout_ms, 5_000);
    }
    assert_eq!(answer(&steps), None);
    assert!(!closes(&steps));
}

#[test]
fn a_probe_command_runs_before_setup_is_complete_because_it_only_reads() {
    let now = Instant::now();
    let mut session = hello_session(now);
    let frame = command_frame(6, command::Kind::Probe as i32, true, Vec::new());
    let steps = session.on_frame(frame, now, RingRange::default());
    assert!(command_job(&steps).is_some(), "{steps:?}");
}

#[test]
fn a_backup_command_reaches_the_handler_with_its_payload_when_active() {
    let now = Instant::now();
    let mut session = active_session(now);
    let payload = vec![0x0A, 0x08, b'm', b'o', b'd', b'e', b'm', b's', b't', b'1'];
    let frame = command_frame(
        7,
        command::Kind::PartitionBackup as i32,
        false,
        payload.clone(),
    );
    let steps = session.on_frame(frame, now, RingRange::default());
    let job = command_job(&steps);
    assert!(
        job.is_some(),
        "the backup command did not reach the handler: {steps:?}"
    );
    if let Some(job) = job {
        assert_eq!(job.kind(), command::Kind::PartitionBackup);
        assert_eq!(job.payload, payload);
    }
}

#[test]
fn a_backup_command_is_refused_before_setup_and_when_read_only() {
    let now = Instant::now();

    let mut early = hello_session(now);
    let frame = command_frame(8, command::Kind::PartitionBackup as i32, false, Vec::new());
    let steps = early.on_frame(frame, now, RingRange::default());
    assert!(command_job(&steps).is_none());
    assert_eq!(
        answer(&steps),
        Some((
            8,
            command_result::Status::Refused,
            "setup_incomplete".to_owned()
        ))
    );

    let mut active = active_session(now);
    let frame = command_frame(9, command::Kind::PartitionBackup as i32, true, Vec::new());
    let steps = active.on_frame(frame, now, RingRange::default());
    assert!(command_job(&steps).is_none());
    assert_eq!(
        answer(&steps),
        Some((9, command_result::Status::Refused, "read_only".to_owned()))
    );
}

#[test]
fn an_unknown_kind_is_refused_and_never_reaches_the_handler() {
    let now = Instant::now();
    let mut session = active_session(now);
    for (id, kind) in [
        (10, UNKNOWN_KIND),
        (11, command::Kind::Unspecified as i32),
        (12, -1),
    ] {
        let frame = command_frame(id, kind, true, Vec::new());
        let steps = session.on_frame(frame, now, RingRange::default());
        assert!(
            command_job(&steps).is_none(),
            "kind {kind} reached the handler"
        );
        assert_eq!(
            answer(&steps),
            Some((
                id,
                command_result::Status::Unsupported,
                "unknown_kind".to_owned()
            )),
            "kind {kind}"
        );
        assert!(!closes(&steps), "kind {kind} closed the session");
    }
}

fn probe_request(request_id: u64) -> Frame {
    wrap(frame::Body::ProbeRequest(ProbeRequest {
        request_id,
        version: 1,
        timeout_ms: 3_000,
    }))
}

fn backup_request(request_id: u64, partitions: Vec<String>) -> Frame {
    wrap(frame::Body::BackupRequest(BackupRequest {
        request_id,
        version: 1,
        partitions,
    }))
}

/// The id, status and code of the `ProbeResult` that the session sent itself.
fn probe_answer(steps: &[Step]) -> Option<(u64, ExtStatus, String)> {
    steps.iter().find_map(|step| match step {
        Step::Send(Frame {
            body: Some(frame::Body::ProbeResult(result)),
        }) => Some((
            result.request_id,
            result.status(),
            result.error_code.clone(),
        )),
        _ => None,
    })
}

/// The id, status and code of the `BackupResult` that the session sent itself.
fn backup_answer(steps: &[Step]) -> Option<(u64, ExtStatus, String)> {
    steps.iter().find_map(|step| match step {
        Step::Send(Frame {
            body: Some(frame::Body::BackupResult(result)),
        }) => {
            assert!(result.items.is_empty(), "a session answer never has items");
            Some((
                result.request_id,
                result.status(),
                result.error_code.clone(),
            ))
        }
        _ => None,
    })
}

#[test]
fn a_probe_request_reaches_the_handler_in_every_phase_after_hello() {
    let now = Instant::now();
    for (label, mut session) in [
        ("hello", hello_session(now)),
        ("active", active_session(now)),
    ] {
        let steps = session.on_frame(probe_request(61), now, RingRange::default());
        let job = steps.iter().find_map(|step| match step {
            Step::Run(Job::Probe(probe)) => Some(probe),
            _ => None,
        });
        assert!(
            job.is_some(),
            "{label}: the probe request did not reach the handler"
        );
        if let Some(probe) = job {
            assert_eq!(probe.request_id, 61);
            assert_eq!(probe.timeout_ms, 3_000);
        }
        assert_eq!(probe_answer(&steps), None);
        assert!(!closes(&steps));
    }
}

#[test]
fn a_probe_request_with_id_zero_is_answered_by_the_session() {
    let now = Instant::now();
    let mut session = active_session(now);
    let steps = session.on_frame(probe_request(0), now, RingRange::default());
    assert!(!steps.iter().any(|step| matches!(step, Step::Run(_))));
    assert_eq!(
        probe_answer(&steps),
        Some((0, ExtStatus::Error, "invalid_id".to_owned()))
    );
    assert!(!closes(&steps));
}

#[test]
fn a_backup_request_reaches_the_handler_only_after_setup() {
    let now = Instant::now();
    let names = vec!["modemst1".to_owned(), "modemst2".to_owned()];

    let mut early = hello_session(now);
    let steps = early.on_frame(backup_request(71, names.clone()), now, RingRange::default());
    assert!(!steps.iter().any(|step| matches!(step, Step::Run(_))));
    assert_eq!(
        backup_answer(&steps),
        Some((71, ExtStatus::Refused, "setup_incomplete".to_owned()))
    );

    let mut active = active_session(now);
    let steps = active.on_frame(backup_request(72, names.clone()), now, RingRange::default());
    let job = steps.iter().find_map(|step| match step {
        Step::Run(Job::Backup(backup)) => Some(backup),
        _ => None,
    });
    assert!(
        job.is_some(),
        "the backup request did not reach the handler: {steps:?}"
    );
    if let Some(backup) = job {
        assert_eq!(backup.request_id, 72);
        assert_eq!(backup.partitions, names);
    }
}

#[test]
fn a_backup_request_over_the_size_caps_is_refused_by_the_session() {
    let now = Instant::now();
    let mut session = active_session(now);
    let too_many = vec!["modemst1".to_owned(); MAX_BACKUP_PARTITIONS.saturating_add(1)];
    let too_long = vec!["m".repeat(MAX_PARTITION_NAME_BYTES.saturating_add(1))];
    let cases = [
        (81, too_many, ExtStatus::Refused, "too_many_partitions"),
        (82, too_long, ExtStatus::Refused, "partition_invalid"),
        (
            0,
            vec!["modemst1".to_owned()],
            ExtStatus::Error,
            "invalid_id",
        ),
    ];
    for (id, names, status, code) in cases {
        let steps = session.on_frame(backup_request(id, names), now, RingRange::default());
        assert!(
            !steps.iter().any(|step| matches!(step, Step::Run(_))),
            "{code}"
        );
        assert_eq!(backup_answer(&steps), Some((id, status, code.to_owned())));
        assert!(!closes(&steps), "{code}");
    }
    // The largest accepted list still reaches the handler.
    let full = vec!["modemst1".to_owned(); MAX_BACKUP_PARTITIONS];
    let steps = session.on_frame(backup_request(83, full), now, RingRange::default());
    assert!(
        steps
            .iter()
            .any(|step| matches!(step, Step::Run(Job::Backup(_))))
    );
}

#[test]
fn other_extension_messages_stay_unsupported() {
    let now = Instant::now();
    let mut session = active_session(now);
    let body = frame::Body::ExtAck(ExtAck::default());
    let steps = session.on_frame(wrap(body), now, RingRange::default());
    assert!(!steps.iter().any(|step| matches!(step, Step::Run(_))));
    assert_eq!(
        answer(&steps),
        Some((
            0,
            command_result::Status::Unsupported,
            UNSUPPORTED_MESSAGE.to_owned()
        ))
    );
    assert!(!closes(&steps));
}
