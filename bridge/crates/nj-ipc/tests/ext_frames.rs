//! The extension frames that the session routes to the worker: `RingDrain`, `FileRead` and
//! `OfflineDecodeRequest`. Checked without a socket.

use std::time::Instant;

use nj_ipc::limits::{IDENTIFIER_SALT_BYTES, MIN_API_LEVEL};
use nj_ipc::session::{
    MAX_FILE_PATH_BYTES, MAX_OFFLINE_CHUNK_BYTES, RingRange, file_path_is_plain,
};
use nj_ipc::{Job, Session, SessionParams, Step};
use nj_proto::v1::{
    Configure, ExtStatus, FileRead, Frame, Hello, OfflineDecodeRequest, RingDrain, StreamKind,
    Subscribe, frame, offline_decode_request,
};

const PEER_UID: u32 = 10_234;
const PIN: [u8; 32] = [0xBA; 32];

fn wrap(body: frame::Body) -> Frame {
    Frame { body: Some(body) }
}

fn session_params() -> SessionParams {
    SessionParams {
        peer_uid: PEER_UID,
        cert_pin: PIN,
        session_id: 5,
        bridge_version: "test".to_owned(),
        capabilities: Vec::new(),
    }
}

fn early_session(now: Instant) -> Session {
    let mut session = Session::new(session_params());
    let _ = session.on_frame(
        wrap(frame::Body::Hello(Hello {
            api_level: MIN_API_LEVEL,
            identifier_salt: vec![1; IDENTIFIER_SALT_BYTES],
            ..Hello::default()
        })),
        now,
        RingRange::default(),
    );
    session
}

fn active_session(now: Instant) -> Session {
    let mut session = early_session(now);
    let ring = RingRange::default();
    let _ = session.on_frame(
        wrap(frame::Body::Configure(Configure {
            profile_bytes: vec![1],
            profile_sig: vec![0; 64],
            app_uid: PEER_UID,
            cert_pin: PIN.to_vec(),
            ..Configure::default()
        })),
        now,
        ring,
    );
    let _ = session.on_frame(
        wrap(frame::Body::Subscribe(Subscribe {
            streams: vec![StreamKind::Events as i32],
            ..Subscribe::default()
        })),
        now,
        ring,
    );
    session
}

/// The one answer frame of `steps`, when the steps are only that answer.
fn answer(steps: &[Step]) -> Option<&frame::Body> {
    match steps {
        [Step::Send(Frame { body: Some(body) })] => Some(body),
        _ => None,
    }
}

fn file_read(path: &str) -> Frame {
    wrap(frame::Body::FileRead(FileRead {
        request_id: 4,
        version: 1,
        path: path.to_owned(),
        offset: 0,
        max_bytes: 100,
    }))
}

fn file_status(steps: &[Step]) -> Option<(ExtStatus, String)> {
    match answer(steps) {
        Some(frame::Body::FileReadResult(r)) => Some((r.status(), r.error_code.clone())),
        _ => None,
    }
}

#[test]
fn a_ring_drain_runs_as_a_replay_to_the_newest_event() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut session = active_session(now);
    let steps = session.on_frame(
        wrap(frame::Body::RingDrain(RingDrain {
            request_id: 9,
            version: 1,
            from_seq: 12,
            max_events: 50,
        })),
        now,
        ring,
    );
    match steps.as_slice() {
        [Step::Run(Job::RingReplay(replay))] => {
            assert_eq!(replay.request_id, 9);
            assert_eq!(replay.from_seq, 12);
            assert_eq!(replay.to_seq, u64::MAX);
            assert_eq!(replay.max_events, 50);
        }
        other => panic!("expected a replay job, got {other:?}"),
    }
}

#[test]
fn a_ring_drain_needs_an_id_and_the_complete_set_up() {
    let now = Instant::now();
    let ring = RingRange::default();
    let drain = |id| {
        wrap(frame::Body::RingDrain(RingDrain {
            request_id: id,
            ..RingDrain::default()
        }))
    };
    let mut session = active_session(now);
    let steps = session.on_frame(drain(0), now, ring);
    assert!(matches!(
        answer(&steps),
        Some(frame::Body::RingEvents(e)) if e.error_code == "invalid_id" && e.last
    ));
    let mut early = early_session(now);
    let steps = early.on_frame(drain(3), now, ring);
    assert!(matches!(
        answer(&steps),
        Some(frame::Body::RingEvents(e))
            if e.status() == ExtStatus::Refused && e.error_code == "setup_incomplete"
    ));
}

#[test]
fn a_file_read_with_a_plain_path_reaches_the_worker() {
    let now = Instant::now();
    let mut session = active_session(now);
    let steps = session.on_frame(
        file_read("/data/adb/nightjar/gnss.conf"),
        now,
        RingRange::default(),
    );
    assert!(matches!(
        steps.as_slice(),
        [Step::Run(Job::FileRead(r))] if r.path == "/data/adb/nightjar/gnss.conf"
    ));
}

#[test]
fn a_file_read_refuses_paths_that_are_not_plain() {
    let now = Instant::now();
    let ring = RingRange::default();
    let long = format!("/{}", "a".repeat(MAX_FILE_PATH_BYTES));
    for path in [
        "relative/path",
        "",
        "/",
        "/data/../etc/passwd",
        "/data/./x",
        "/data//x",
        "/data/x/",
        "/data/x\0y",
        long.as_str(),
    ] {
        let mut session = active_session(now);
        let steps = session.on_frame(file_read(path), now, ring);
        assert_eq!(
            file_status(&steps),
            Some((ExtStatus::Refused, "path_refused".to_owned())),
            "{path:?}"
        );
    }
}

#[test]
fn a_file_read_needs_an_id_and_the_complete_set_up() {
    let now = Instant::now();
    let ring = RingRange::default();
    let mut early = early_session(now);
    let steps = early.on_frame(file_read("/data/x"), now, ring);
    assert_eq!(
        file_status(&steps),
        Some((ExtStatus::Refused, "setup_incomplete".to_owned()))
    );
    let mut session = active_session(now);
    let steps = session.on_frame(
        wrap(frame::Body::FileRead(FileRead {
            request_id: 0,
            ..FileRead::default()
        })),
        now,
        ring,
    );
    assert_eq!(
        file_status(&steps),
        Some((ExtStatus::Error, "invalid_id".to_owned()))
    );
}

#[test]
fn the_path_check_is_exact() {
    assert!(file_path_is_plain("/a"));
    assert!(file_path_is_plain("/a/b.c/d-e"));
    assert!(!file_path_is_plain("/a/.."));
    assert!(!file_path_is_plain("/.."));
    assert!(!file_path_is_plain("a"));
    assert!(file_path_is_plain(&format!(
        "/{}",
        "a".repeat(MAX_FILE_PATH_BYTES - 1)
    )));
    assert!(!file_path_is_plain(&format!(
        "/{}",
        "a".repeat(MAX_FILE_PATH_BYTES)
    )));
}

fn decode(id: u64, format: i32, data: Vec<u8>) -> Frame {
    wrap(frame::Body::OfflineDecodeRequest(OfflineDecodeRequest {
        request_id: id,
        version: 1,
        format,
        index: 0,
        data,
        last: false,
    }))
}

fn decode_status(steps: &[Step]) -> Option<(ExtStatus, String, bool)> {
    match answer(steps) {
        Some(frame::Body::OfflineDecodeResult(r)) => {
            Some((r.status(), r.error_code.clone(), r.last))
        }
        _ => None,
    }
}

#[test]
fn an_offline_decode_chunk_reaches_the_worker_when_it_is_valid() {
    let now = Instant::now();
    let mut session = active_session(now);
    let format = offline_decode_request::Format::Qmdl as i32;
    let steps = session.on_frame(decode(6, format, vec![1, 2, 3]), now, RingRange::default());
    assert!(matches!(
        steps.as_slice(),
        [Step::Run(Job::OfflineDecode(d))] if d.request_id == 6 && d.data == [1, 2, 3]
    ));
}

#[test]
fn an_offline_decode_chunk_is_checked_before_the_worker() {
    let now = Instant::now();
    let ring = RingRange::default();
    let qmdl = offline_decode_request::Format::Qmdl as i32;
    let mut session = active_session(now);
    let steps = session.on_frame(decode(0, qmdl, Vec::new()), now, ring);
    assert_eq!(
        decode_status(&steps),
        Some((ExtStatus::Error, "invalid_id".to_owned(), true))
    );
    for format in [0, 99] {
        let steps = session.on_frame(decode(1, format, Vec::new()), now, ring);
        assert_eq!(
            decode_status(&steps),
            Some((
                ExtStatus::Unsupported,
                "format_not_supported".to_owned(),
                true
            ))
        );
    }
    let big = vec![0; MAX_OFFLINE_CHUNK_BYTES + 1];
    let steps = session.on_frame(decode(1, qmdl, big), now, ring);
    assert_eq!(
        decode_status(&steps),
        Some((ExtStatus::Error, "chunk_too_large".to_owned(), true))
    );
    let mut early = early_session(now);
    let steps = early.on_frame(decode(1, qmdl, Vec::new()), now, ring);
    assert_eq!(
        decode_status(&steps),
        Some((ExtStatus::Refused, "setup_incomplete".to_owned(), true))
    );
}
