//! VERNO and EXT_BUILD_ID: sent as one bare opcode byte, replies parsed.

use nj_core::BridgeError;
use nj_diag::cmd::info::{MAX_TEXT_LEN, parse_ext_build_id, parse_verno};
use nj_diag::cmd::{DiagChannel, DiagError};

use crate::fake::{BUILD, FakeTransport, Step, ext_build_id_body, verno_body, wrapped};

#[test]
fn ext_build_id_is_one_bare_byte_and_reports_the_build_string() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(wrapped(
        &ext_build_id_body(BUILD, Some("SM8750")),
    ))]));
    let id = channel.ext_build_id().unwrap();
    // No HDLC framing: no CRC, no 0x7E flag, no escape.
    assert_eq!(channel.transport().written, vec![vec![0x7C]]);
    assert_eq!(id.build_id, BUILD);
    assert_eq!(id.model.as_deref(), Some("SM8750"));
    assert_eq!(id.version, 2);
    assert_eq!(id.msm_hw_version, 0x0012_00E1);
    assert_eq!(id.mobile_model, 0x0000_1234);
}

#[test]
fn ext_build_id_in_a_bare_reply_also_parses() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(ext_build_id_body(
        BUILD, None,
    ))]));
    let id = channel.ext_build_id().unwrap();
    assert_eq!(id.build_id, BUILD);
    assert_eq!(id.model, None);
}

#[test]
fn ext_build_id_without_final_nul_keeps_the_string() {
    let mut body = ext_build_id_body(BUILD, None);
    body.pop();
    assert_eq!(parse_ext_build_id(&body).unwrap().build_id, BUILD);
}

#[test]
fn ext_build_id_with_empty_build_string_is_bad() {
    let body = ext_build_id_body("", None);
    assert!(matches!(
        parse_ext_build_id(&body),
        Err(BridgeError::Malformed { .. })
    ));
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(wrapped(&body))]));
    assert!(matches!(
        channel.ext_build_id(),
        Err(DiagError::BadReply(_))
    ));
}

#[test]
fn ext_build_id_with_short_header_is_truncated() {
    for len in 1..12 {
        let body = ext_build_id_body(BUILD, None);
        assert!(
            matches!(
                parse_ext_build_id(&body[..len]),
                Err(BridgeError::Truncated { .. })
            ),
            "len {len}"
        );
    }
    assert!(matches!(
        parse_ext_build_id(&[]),
        Err(BridgeError::Truncated { .. })
    ));
}

#[test]
fn ext_build_id_with_wrong_opcode_is_malformed() {
    let mut body = ext_build_id_body(BUILD, None);
    body[0] = 0x7D;
    assert!(matches!(
        parse_ext_build_id(&body),
        Err(BridgeError::Malformed { .. })
    ));
}

#[test]
fn unprintable_bytes_are_masked_and_long_text_is_cut() {
    let mut body = ext_build_id_body("", None);
    body.pop();
    body.extend_from_slice(b"MPSS\x01\xFF");
    body.extend(std::iter::repeat_n(b'A', 1000));
    let id = parse_ext_build_id(&body).unwrap();
    assert!(id.build_id.starts_with("MPSS??"));
    assert_eq!(id.build_id.len(), MAX_TEXT_LEN);
}

#[test]
fn verno_is_one_bare_byte_and_parses_the_baseline() {
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(wrapped(
        &verno_body(),
    ))]));
    let verno = channel.verno().unwrap();
    assert_eq!(channel.transport().written, vec![vec![0x00]]);
    assert_eq!(verno.comp_date, "Nov 07 2026");
    assert_eq!(verno.comp_time, "10:11:12");
    assert_eq!(verno.rel_date, "Nov 07 2026");
    assert_eq!(verno.rel_time, "10:11:12");
    assert_eq!(verno.ver_dir, "pakala");
}

#[test]
fn verno_without_numeric_tail_parses() {
    let body = verno_body();
    assert_eq!(parse_verno(&body[..47]).unwrap().ver_dir, "pakala");
}

#[test]
fn verno_short_reply_is_truncated() {
    let body = verno_body();
    for len in 0..47 {
        assert!(
            matches!(
                parse_verno(&body[..len]),
                Err(BridgeError::Truncated { .. })
            ),
            "len {len}"
        );
    }
}

#[test]
fn verno_reply_to_another_opcode_is_not_taken() {
    // An EXT_BUILD_ID reply while VERNO waits is unrelated, so VERNO times out.
    let mut channel = DiagChannel::new(FakeTransport::with(vec![Step::Reply(wrapped(
        &ext_build_id_body(BUILD, None),
    ))]))
    .with_timeout(crate::fake::SHORT);
    assert!(matches!(
        channel.verno(),
        Err(DiagError::Timeout { opcode: 0x00, .. })
    ));
    assert_eq!(channel.stats().unrelated, 1);
}
