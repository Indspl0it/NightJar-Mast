//! Request and response over a scripted transport: timeouts, stray frames, closes.

use std::sync::Arc;
use std::time::{Duration, Instant};

use nj_core::BridgeError;
use nj_diag::allow::{Refusal, refused_requests};
use nj_diag::cmd::{
    DIAG_CMD_VERSION, DIAG_SERVICE, DRAIN_MAX_FRAMES, DiagChannel, DiagError,
    MAX_FRAMES_PER_REQUEST, MAX_REQUEST_TIMEOUT, MIN_REQUEST_TIMEOUT, REQUEST_TIMEOUT,
    is_diag_cmd_server,
};
use nj_qrtr::{Server, SocketFactory};

use crate::fake::{FakeTransport, RECEIVED_NS, SHORT, Step, wrapped};

const STAT: [u8; 6] = [0x4B, 0x13, 0x0F, 0x00, b'/', 0x00];

fn stat_reply() -> Vec<u8> {
    wrapped(&[0x4B, 0x13, 0x0F, 0x00, 0x00, 0x00, 0x00, 0x00])
}

#[test]
fn default_timeout_is_three_seconds() {
    assert_eq!(REQUEST_TIMEOUT, Duration::from_secs(3));
    let channel = DiagChannel::new(FakeTransport::default());
    assert_eq!(channel.timeout(), REQUEST_TIMEOUT);
}

#[test]
fn timeout_is_kept_in_range() {
    let channel = DiagChannel::new(FakeTransport::default()).with_timeout(Duration::ZERO);
    assert_eq!(channel.timeout(), MIN_REQUEST_TIMEOUT);
    let channel = DiagChannel::new(FakeTransport::default()).with_timeout(Duration::MAX);
    assert_eq!(channel.timeout(), MAX_REQUEST_TIMEOUT);
}

#[test]
fn request_is_sent_raw_and_response_starts_at_the_echo() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(stat_reply())]));
    let response = channel.request(&STAT).unwrap();
    assert_eq!(channel.transport().written, vec![STAT.to_vec()]);
    assert_eq!(response.bytes()[..4], STAT[..4]);
    assert_eq!(response.offset(), 8);
    assert_eq!(response.received_ns(), RECEIVED_NS);
    assert_eq!(channel.transport().opens, 1);
    let stats = channel.stats();
    assert_eq!((stats.sent, stats.responses), (1, 1));
}

#[test]
fn transport_opens_once_for_many_requests() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![
        Step::Reply(stat_reply()),
        Step::Reply(stat_reply()),
    ]));
    channel.request(&STAT).unwrap();
    channel.request(&STAT).unwrap();
    assert_eq!(channel.transport().opens, 1);
}

#[test]
fn each_read_is_limited_by_the_time_left_for_the_request() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![
        Step::Timeout,
        Step::Reply(stat_reply()),
    ]));
    channel.request(&STAT).unwrap();
    let limits = &channel.transport().limits;
    assert!(!limits.is_empty());
    // Every read has a limit, never longer than the request limit, and the limit only shrinks.
    let mut previous = REQUEST_TIMEOUT;
    for limit in limits.iter().rev().take(2).rev() {
        let limit = limit.expect("a request read has a limit");
        assert!(limit <= previous, "{limit:?} > {previous:?}");
        previous = limit;
    }
}

#[test]
fn no_reply_times_out_within_the_limit() {
    let mut channel = DiagChannel::new(FakeTransport::default()).with_timeout(SHORT);
    let start = Instant::now();
    let err = channel.request(&STAT).unwrap_err();
    let waited = start.elapsed();
    assert!(matches!(
        err,
        DiagError::Timeout {
            opcode: 0x4B,
            limit_ms: 40
        }
    ));
    assert!(waited >= SHORT);
    assert!(
        waited < SHORT.saturating_add(Duration::from_secs(1)),
        "waited {waited:?}"
    );
    assert_eq!(channel.stats().timeouts, 1);
}

#[test]
fn stray_frames_are_skipped_and_counted() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![
        // A late reply to an earlier EXT_BUILD_ID request.
        Step::Reply(wrapped(&[0x7C, 0x02, 0x00, 0x00])),
        Step::Timeout,
        // A reply with a broken wrapper.
        Step::Reply(vec![0x07, 0x00, 0xFF, 0x00, 0x4B]),
        Step::Reply(stat_reply()),
    ]));
    let response = channel.request(&STAT).unwrap();
    assert_eq!(response.bytes()[..4], STAT[..4]);
    let stats = channel.stats();
    assert_eq!(stats.unrelated, 1);
    assert_eq!(stats.malformed, 1);
    assert_eq!(stats.responses, 1);
}

#[test]
fn endless_stray_frames_still_time_out() {
    let strays: Vec<Step> = (0..100_000)
        .map(|_| Step::Reply(wrapped(&[0x7C, 0x00])))
        .collect();
    let mut channel = DiagChannel::new(FakeTransport::with(strays)).with_timeout(SHORT);
    let start = Instant::now();
    // Whichever bound comes first ends the request: the deadline or the frame budget.
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::Timeout { .. } | DiagError::FrameBudgetExhausted { .. })
    ));
    assert!(start.elapsed() < SHORT.saturating_add(Duration::from_secs(1)));
    assert!(channel.stats().unrelated > 0);
}

#[test]
fn modem_error_code_is_reported_as_rejected() {
    let mut body = vec![0x13];
    body.extend_from_slice(&STAT);
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(wrapped(&body))]));
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::Rejected {
            opcode: 0x4B,
            code: 0x13
        })
    ));
    assert_eq!(channel.stats().rejected, 1);
}

#[test]
fn peer_close_closes_the_transport_and_next_request_reopens() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![
        Step::Closed,
        Step::Reply(stat_reply()),
    ]));
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::Transport(BridgeError::Closed { .. }))
    ));
    assert_eq!(channel.transport().closes, 1);
    channel.request(&STAT).unwrap();
    assert_eq!(channel.transport().opens, 2);
}

#[test]
fn write_failure_is_reported_and_nothing_is_read() {
    let mut transport = FakeTransport::with(vec![Step::Reply(stat_reply())]);
    transport.fail_write = true;
    let mut channel = DiagChannel::new(transport);
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::Transport(BridgeError::Io { .. }))
    ));
    assert_eq!(channel.transport().steps.len(), 1);
    assert_eq!(channel.stats().sent, 0);
}

#[test]
fn open_failure_is_reported_and_nothing_is_written() {
    let transport = FakeTransport {
        fail_open: true,
        ..FakeTransport::default()
    };
    let mut channel = DiagChannel::new(transport);
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::Transport(BridgeError::Io { .. }))
    ));
    assert!(channel.transport().written.is_empty());
}

#[test]
fn oversize_request_is_refused_before_sending() {
    let mut request = vec![0x4B, 0x13, 0x05, 0x00];
    request.resize(nj_core::MAX_FRAME_LEN.saturating_add(1), 0);
    let mut channel = DiagChannel::new(FakeTransport::default());
    let refused_before = refused_requests();
    assert!(matches!(
        channel.request(&request),
        Err(DiagError::Refused(Refusal::TooLong { opcode: 0x4B, .. }))
    ));
    assert!(channel.transport().written.is_empty());
    assert_eq!(channel.stats().refused, 1);
    assert!(refused_requests() > refused_before);
}

#[test]
fn refused_request_never_reaches_the_transport() {
    let mut channel = DiagChannel::new(FakeTransport::default());
    // An empty request, a request that is shorter than its header, and a write of the IMEI item.
    let mut imei_write = vec![0x27, 0x26, 0x02];
    imei_write.resize(133, 0);
    for request in [&[][..], &[0x4B, 0x12][..], imei_write.as_slice()] {
        assert!(matches!(
            channel.request(request),
            Err(DiagError::Refused(_))
        ));
    }
    assert!(channel.transport().written.is_empty());
    assert_eq!(channel.transport().opens, 0);
    assert_eq!(channel.stats().refused, 3);
}

#[test]
fn close_is_safe_more_than_once() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(stat_reply())]));
    channel.request(&STAT).unwrap();
    channel.close().unwrap();
    channel.close().unwrap();
    assert_eq!(channel.transport().closes, 2);
}

/// A server at node 0, port 35, instance 0. Server is non-exhaustive, so it is built from the
/// raw words: with instance 0 the raw instance word is the version itself.
fn server(service: u32, version: u32) -> Server {
    assert!(
        version <= 0xFF,
        "the version is the low 8 bits of the raw instance word"
    );
    Server::from_raw(service, version, 0, 35)
}

fn no_socket() -> SocketFactory {
    Arc::new(|| {
        Err(BridgeError::Unsupported {
            what: "no socket in this test",
        })
    })
}

#[test]
fn only_the_diag_command_port_is_accepted() {
    assert!(is_diag_cmd_server(&server(DIAG_SERVICE, DIAG_CMD_VERSION)));
    // DCI command port: service 4097 version 3.
    assert!(!is_diag_cmd_server(&server(DIAG_SERVICE, 3)));
    assert!(!is_diag_cmd_server(&server(2, DIAG_CMD_VERSION)));

    assert!(DiagChannel::over_qrtr(&server(DIAG_SERVICE, DIAG_CMD_VERSION), no_socket()).is_ok());
    assert!(matches!(
        DiagChannel::over_qrtr(&server(DIAG_SERVICE, 3), no_socket()),
        Err(BridgeError::Unsupported { .. })
    ));
}

#[test]
fn socket_failure_over_qrtr_is_a_transport_error() {
    let mut channel =
        DiagChannel::over_qrtr(&server(DIAG_SERVICE, DIAG_CMD_VERSION), no_socket()).unwrap();
    assert!(matches!(
        channel.ext_build_id(),
        Err(DiagError::Transport(BridgeError::Unsupported { .. }))
    ));
}

#[test]
fn frame_budget_ends_a_request_flooded_with_unrelated_frames() {
    let budget = usize::try_from(MAX_FRAMES_PER_REQUEST).unwrap();
    let strays: Vec<Step> = (0..budget.saturating_add(10))
        .map(|_| Step::Reply(wrapped(&[0x7C, 0x00])))
        .collect();
    let mut channel =
        DiagChannel::new(FakeTransport::with(strays)).with_timeout(MAX_REQUEST_TIMEOUT);
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::FrameBudgetExhausted {
            opcode: 0x4B,
            frames: MAX_FRAMES_PER_REQUEST
        })
    ));
    let stats = channel.stats();
    assert_eq!(stats.frame_budget_exhausted, 1);
    assert_eq!(stats.timeouts, 0);
    assert_eq!(stats.unrelated, u64::from(MAX_FRAMES_PER_REQUEST));
    assert_eq!(channel.transport().steps.len(), 10);
}

#[test]
fn transport_timeouts_do_not_use_the_frame_budget() {
    // One frame short of the budget, then transport timeouts, then the reply. The request
    // succeeds only if the timeouts do not count against the budget.
    let mut steps: Vec<Step> = (1..MAX_FRAMES_PER_REQUEST)
        .map(|_| Step::Reply(wrapped(&[0x7C, 0x00])))
        .collect();
    steps.extend((0..50).map(|_| Step::Timeout));
    steps.push(Step::Reply(stat_reply()));
    let mut channel =
        DiagChannel::new(FakeTransport::with(steps)).with_timeout(MAX_REQUEST_TIMEOUT);
    channel.request(&STAT).unwrap();
    assert_eq!(channel.stats().frame_budget_exhausted, 0);
}

/// A STAT reply with a marker byte, to tell a late reply from a fresh one.
fn stat_reply_marked(marker: u8) -> Vec<u8> {
    wrapped(&[0x4B, 0x13, 0x0F, 0x00, marker])
}

#[test]
fn late_reply_after_a_timeout_is_not_taken_by_the_next_request() {
    let mut channel = DiagChannel::new(FakeTransport::default()).with_timeout(SHORT);
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::Timeout { .. })
    ));
    // The reply to the timed-out request arrives late, then the queue is empty, then the
    // reply to the next request.
    channel.transport_mut().steps.extend([
        Step::Reply(stat_reply_marked(0xAA)),
        Step::Timeout,
        Step::Reply(stat_reply_marked(0xBB)),
    ]);
    let response = channel.request(&STAT).unwrap();
    assert_eq!(response.bytes().last(), Some(&0xBB));
    let stats = channel.stats();
    assert_eq!(stats.drained, 1);
    assert_eq!(stats.unrelated, 1);
    // The drain ran before the second request was written.
    assert_eq!(channel.transport().written.len(), 2);
}

#[test]
fn drain_is_bounded_by_its_frame_count() {
    let mut channel = DiagChannel::new(FakeTransport::default()).with_timeout(SHORT);
    assert!(channel.request(&STAT).is_err());
    let flood = usize::try_from(DRAIN_MAX_FRAMES).unwrap().saturating_add(5);
    channel
        .transport_mut()
        .steps
        .extend((0..flood).map(|_| Step::Reply(wrapped(&[0x7C, 0x00]))));
    channel
        .transport_mut()
        .steps
        .push_back(Step::Reply(stat_reply()));
    // The drain stops after its budget; the request then skips the rest as unrelated.
    channel.request(&STAT).unwrap();
    let stats = channel.stats();
    assert_eq!(stats.drained, u64::from(DRAIN_MAX_FRAMES));
    assert_eq!(stats.unrelated, u64::try_from(flood).unwrap());
}

#[test]
fn no_drain_after_a_request_that_got_its_response() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![
        Step::Reply(stat_reply()),
        Step::Reply(stat_reply_marked(0xCC)),
    ]));
    channel.request(&STAT).unwrap();
    let second = channel.request(&STAT).unwrap();
    assert_eq!(second.bytes().last(), Some(&0xCC));
    assert_eq!(channel.stats().drained, 0);
}

#[test]
fn drain_that_sees_the_peer_close_reports_it() {
    let mut channel = DiagChannel::new(FakeTransport::default()).with_timeout(SHORT);
    assert!(channel.request(&STAT).is_err());
    channel.transport_mut().steps.push_back(Step::Closed);
    assert!(matches!(
        channel.request(&STAT),
        Err(DiagError::Transport(BridgeError::Closed { .. }))
    ));
    // Only the first request was written.
    assert_eq!(channel.transport().written.len(), 1);
    assert_eq!(channel.transport().closes, 1);
}
