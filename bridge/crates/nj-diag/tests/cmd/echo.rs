//! Finding the response by the echo of the request, not by fixed offsets.

use nj_core::BridgeError;
use nj_diag::cmd::reply::{ECHO_SEARCH_WINDOW, Located, locate, unwrap_reply};

use crate::fake::{non_hdlc, wrapped};

/// An EFS2 STAT reply body: echo `4B 13 0F 00`, then result fields.
const STAT_ECHO: [u8; 4] = [0x4B, 0x13, 0x0F, 0x00];

fn stat_body() -> Vec<u8> {
    let mut body = STAT_ECHO.to_vec();
    body.extend_from_slice(&[0x00, 0x00, 0x00, 0x00, 0xED, 0x41, 0x00, 0x00]);
    body
}

#[test]
fn locates_echo_inside_outer_and_non_hdlc_wrappers() {
    let body = stat_body();
    let reply = wrapped(&body);
    // 07 00 len (4 bytes), then 7E 01 len (4 bytes), then the body.
    assert_eq!(
        locate(&reply, &STAT_ECHO).unwrap(),
        Located::Response {
            bytes: &body,
            offset: 8
        }
    );
}

#[test]
fn trailing_end_flag_is_not_part_of_the_response() {
    let body = stat_body();
    let reply = wrapped(&body);
    assert_eq!(*reply.last().unwrap(), 0x7E);
    let Located::Response { bytes, .. } = locate(&reply, &STAT_ECHO).unwrap() else {
        panic!("no response");
    };
    assert_eq!(bytes.last(), body.last());
}

#[test]
fn locates_echo_with_only_the_non_hdlc_wrapper() {
    let body = stat_body();
    let reply = non_hdlc(&body);
    assert_eq!(
        locate(&reply, &STAT_ECHO).unwrap(),
        Located::Response {
            bytes: &body,
            offset: 4
        }
    );
}

#[test]
fn locates_echo_in_a_bare_reply() {
    let body = stat_body();
    assert_eq!(
        locate(&body, &STAT_ECHO).unwrap(),
        Located::Response {
            bytes: &body,
            offset: 0
        }
    );
}

#[test]
fn locates_echo_after_an_unknown_header_of_any_length() {
    let body = stat_body();
    for prefix_len in [1_usize, 3, 6, 13] {
        let mut reply = vec![0xA5; prefix_len];
        reply.extend_from_slice(&body);
        assert_eq!(
            locate(&reply, &STAT_ECHO).unwrap(),
            Located::Response {
                bytes: &body,
                offset: prefix_len
            },
            "prefix {prefix_len}"
        );
    }
}

#[test]
fn one_byte_echo_must_start_the_body() {
    // VERNO echoes only 0x00, which occurs in the length bytes of almost every reply.
    let reply = wrapped(&[0x7C, 0x00, 0x00]);
    assert_eq!(locate(&reply, &[0x00]).unwrap(), Located::Unrelated);
    let reply = wrapped(&[0x00, 0x41]);
    assert_eq!(
        locate(&reply, &[0x00]).unwrap(),
        Located::Response {
            bytes: &[0x00, 0x41],
            offset: 8
        }
    );
}

#[test]
fn reply_for_another_request_is_unrelated() {
    let reply = wrapped(&[0x4B, 0x13, 0x02, 0x00, 0x01]);
    assert_eq!(locate(&reply, &STAT_ECHO).unwrap(), Located::Unrelated);
}

#[test]
fn diag_error_code_with_echo_is_a_rejection() {
    for code in [0x13_u8, 0x14, 0x15, 0x18] {
        let mut body = vec![code];
        body.extend_from_slice(&STAT_ECHO);
        assert_eq!(
            locate(&wrapped(&body), &STAT_ECHO).unwrap(),
            Located::Rejected { code }
        );
    }
    // A shorter echo of the refused request counts when it has at least two bytes.
    assert_eq!(
        locate(&[0x13, 0x4B, 0x13], &STAT_ECHO).unwrap(),
        Located::Rejected { code: 0x13 }
    );
    // The reference device answers PEEK with 0x13 and the request; for VERNO the same form.
    assert_eq!(
        locate(&[0x13, 0x00], &[0x00]).unwrap(),
        Located::Rejected { code: 0x13 }
    );
}

#[test]
fn error_code_for_another_request_is_unrelated() {
    assert_eq!(locate(&[0x13, 0x7C], &[0x00]).unwrap(), Located::Unrelated);
    assert_eq!(locate(&[0x13], &[0x00]).unwrap(), Located::Unrelated);
}

#[test]
fn wrapper_that_promises_too_many_bytes_is_an_error() {
    let mut reply = vec![0x07, 0x00, 0x40, 0x00];
    reply.extend_from_slice(&STAT_ECHO);
    assert!(matches!(
        locate(&reply, &STAT_ECHO),
        Err(BridgeError::Truncated {
            needed: 0x40,
            available: 4,
            ..
        })
    ));
    let reply = [0x7E, 0x01, 0xFF, 0xFF, 0x4B];
    assert!(matches!(
        unwrap_reply(&reply),
        Err(BridgeError::Truncated { .. })
    ));
}

#[test]
fn zero_length_wrapper_has_an_empty_body() {
    assert_eq!(
        unwrap_reply(&[0x07, 0x00, 0x00, 0x00]).unwrap(),
        &[] as &[u8]
    );
    assert_eq!(
        locate(&[0x07, 0x00, 0x00, 0x00], &STAT_ECHO).unwrap(),
        Located::Unrelated
    );
}

#[test]
fn short_or_empty_replies_are_unrelated_not_errors() {
    for reply in [
        &[][..],
        &[0x07][..],
        &[0x07, 0x00, 0x05][..],
        &[0x4B, 0x13][..],
    ] {
        assert_eq!(locate(reply, &STAT_ECHO).unwrap(), Located::Unrelated);
    }
}

#[test]
fn empty_echo_is_refused() {
    assert!(matches!(
        locate(&[0x00], &[]),
        Err(BridgeError::Malformed { .. })
    ));
}

#[test]
fn error_code_with_only_the_opcode_of_a_longer_echo_is_unrelated() {
    // 0x13 then 0x4B alone could be a refusal of any subsystem request.
    assert_eq!(
        locate(&[0x13, 0x4B], &STAT_ECHO).unwrap(),
        Located::Unrelated
    );
    // 0x13 then a different subsystem command is a refusal of another request.
    assert_eq!(
        locate(&[0x13, 0x4B, 0x13, 0x02, 0x00], &STAT_ECHO).unwrap(),
        Located::Unrelated
    );
}

#[test]
fn echo_must_start_inside_the_header_window() {
    let body = stat_body();
    let mut reply = vec![0xA5; ECHO_SEARCH_WINDOW - 1];
    reply.extend_from_slice(&body);
    assert!(matches!(
        locate(&reply, &STAT_ECHO).unwrap(),
        Located::Response { offset, .. } if offset == ECHO_SEARCH_WINDOW - 1
    ));

    let mut reply = vec![0xA5; ECHO_SEARCH_WINDOW];
    reply.extend_from_slice(&body);
    assert_eq!(locate(&reply, &STAT_ECHO).unwrap(), Located::Unrelated);
}

#[test]
fn echo_bytes_deep_in_a_log_payload_are_unrelated() {
    // A log frame (0x10) whose payload happens to hold the request header far from the start.
    let mut log = vec![0x10, 0x00, 0x40, 0x00, 0x40, 0x00, 0xC0, 0xB0];
    log.extend_from_slice(&[0x00; 24]);
    log.extend_from_slice(&STAT_ECHO);
    log.extend_from_slice(&[0x00; 8]);
    assert_eq!(
        locate(&wrapped(&log), &STAT_ECHO).unwrap(),
        Located::Unrelated
    );
    assert_eq!(locate(&log, &STAT_ECHO).unwrap(), Located::Unrelated);
}
