//! Round trips of the research-mode command. The Kotlin contract tests
//! (`ResearchModeRoundTripTest`) check the same bytes, so both sides agree on the wire form.

use nj_proto::v1::{Command, ResearchModePayload, command};
use prost::Message;

type TestResult = Result<(), Box<dyn std::error::Error>>;

/// Encodes `message`, checks the bytes against `expected`, and decodes them again.
fn round_trip<M: Message + Default + PartialEq + std::fmt::Debug>(
    message: &M,
    expected: &[u8],
) -> TestResult {
    let bytes = message.encode_to_vec();
    assert_eq!(bytes.as_slice(), expected, "wire bytes of {message:?}");
    let decoded = M::decode(bytes.as_slice())?;
    assert_eq!(&decoded, message);
    Ok(())
}

#[test]
fn on_encodes_all_three_fields() -> TestResult {
    let payload = ResearchModePayload {
        on: true,
        sent_elapsed_ns: 1_000_000_000,
        valid_ms: 30_000,
    };
    round_trip(
        &payload,
        &[
            0x08, 0x01, 0x10, 0x80, 0x94, 0xeb, 0xdc, 0x03, 0x18, 0xb0, 0xea, 0x01,
        ],
    )
}

#[test]
fn off_omits_the_flag() -> TestResult {
    let payload = ResearchModePayload {
        on: false,
        sent_elapsed_ns: 1_000_000_000,
        valid_ms: 30_000,
    };
    round_trip(
        &payload,
        &[0x10, 0x80, 0x94, 0xeb, 0xdc, 0x03, 0x18, 0xb0, 0xea, 0x01],
    )
}

#[test]
fn empty_bytes_read_as_off() -> TestResult {
    let payload = ResearchModePayload::decode([].as_slice())?;
    assert!(!payload.on);
    assert_eq!(payload.sent_elapsed_ns, 0);
    assert_eq!(payload.valid_ms, 0);
    round_trip(&ResearchModePayload::default(), &[])
}

#[test]
fn largest_values_round_trip() -> TestResult {
    let payload = ResearchModePayload {
        on: true,
        sent_elapsed_ns: i64::MAX,
        valid_ms: u32::MAX,
    };
    round_trip(
        &payload,
        &[
            0x08, 0x01, 0x10, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x7f, 0x18, 0xff,
            0xff, 0xff, 0xff, 0x0f,
        ],
    )
}

#[test]
fn command_kind_is_twenty_two() -> TestResult {
    assert_eq!(command::Kind::ResearchMode as i32, 22);
    let message = Command {
        id: 1,
        kind: command::Kind::ResearchMode.into(),
        ..Default::default()
    };
    round_trip(&message, &[0x08, 0x01, 0x10, 0x16])
}
