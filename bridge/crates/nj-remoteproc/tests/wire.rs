//! The watcher frame: round trip, refused frames and the decoder.

use nj_core::{BridgeError, Decoder, Frame, Record, RecordTime, RemoteprocEvent, RemoteprocState};
use nj_remoteproc::RemoteprocDecoder;
use nj_remoteproc::wire::{MAGIC, MAX_NAME_LEN, VERSION, decode, encode};

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn event(from: RemoteprocState, to: RemoteprocState, devcd: bool) -> RemoteprocEvent {
    let mut event = RemoteprocEvent::new(RecordTime::received(5_000));
    event.name = "mss".to_owned();
    event.from = from;
    event.to = to;
    event.devcoredump_seen = devcd;
    event
}

#[test]
fn every_state_pair_round_trips() -> TestResult {
    let states = [
        RemoteprocState::Unknown,
        RemoteprocState::Running,
        RemoteprocState::Offline,
        RemoteprocState::Crashed,
    ];
    for from in states {
        for to in states {
            for devcd in [false, true] {
                let original = event(from, to, devcd);
                let mut frame = Frame::new();
                encode(&original, &mut frame)?;
                assert_eq!(frame.received_ns(), 5_000);
                assert_eq!(decode(frame.bytes(), frame.received_ns())?, original);
            }
        }
    }
    Ok(())
}

#[test]
fn frame_layout_is_fixed() -> TestResult {
    let mut frame = Frame::new();
    encode(
        &event(RemoteprocState::Running, RemoteprocState::Crashed, true),
        &mut frame,
    )?;
    assert_eq!(
        frame.bytes(),
        &[b'N', b'J', b'R', b'P', 1, 1, 3, 1, 3, b'm', b's', b's'][..]
    );
    Ok(())
}

#[test]
fn long_or_odd_names_are_cut_to_printable_ascii() -> TestResult {
    let mut original = event(RemoteprocState::Offline, RemoteprocState::Running, false);
    original.name = format!("m s\u{e9}{}", "x".repeat(100));
    let mut frame = Frame::new();
    encode(&original, &mut frame)?;
    let back = decode(frame.bytes(), 1)?;
    assert_eq!(back.name.len(), MAX_NAME_LEN);
    // The space and the accented letter are left out; `m` and `s` stay.
    let xs = MAX_NAME_LEN.checked_sub(2).ok_or("name limit below 2")?;
    assert_eq!(back.name, format!("ms{}", "x".repeat(xs)));
    Ok(())
}

fn header(from: u8, to: u8, flags: u8, name: &[u8]) -> Vec<u8> {
    let mut bytes = MAGIC.to_vec();
    bytes.extend_from_slice(&[VERSION, from, to, flags]);
    bytes.push(u8::try_from(name.len()).unwrap_or(u8::MAX));
    bytes.extend_from_slice(name);
    bytes
}

fn is_malformed(result: Result<RemoteprocEvent, BridgeError>) -> bool {
    matches!(
        result,
        Err(BridgeError::Malformed { .. }
            | BridgeError::Truncated { .. }
            | BridgeError::TooLong { .. })
    )
}

#[test]
fn bad_frames_are_refused() {
    let good = header(1, 3, 0, b"mss");
    assert!(decode(&good, 0).is_ok());

    let mut bad_magic = good.clone();
    if let Some(byte) = bad_magic.first_mut() {
        *byte = b'X';
    }
    assert!(is_malformed(decode(&bad_magic, 0)));

    let mut bad_version = good.clone();
    if let Some(byte) = bad_version.get_mut(4) {
        *byte = 2;
    }
    assert!(is_malformed(decode(&bad_version, 0)));

    assert!(is_malformed(decode(&header(4, 1, 0, b"mss"), 0)));
    assert!(is_malformed(decode(&header(1, 9, 0, b"mss"), 0)));
    assert!(is_malformed(decode(&header(1, 3, 2, b"mss"), 0)));
    assert!(is_malformed(decode(&header(1, 3, 0, b"m s"), 0)));
    assert!(is_malformed(decode(
        &header(1, 3, 0, &[b'm', 0xC3, 0xA9]),
        0
    )));
    assert!(is_malformed(decode(&header(1, 3, 0, &[b'x'; 40]), 0)));

    let mut short_name = header(1, 3, 0, b"mss");
    short_name.pop();
    assert!(is_malformed(decode(&short_name, 0)));

    let mut trailing = header(1, 3, 0, b"mss");
    trailing.push(b'!');
    assert!(is_malformed(decode(&trailing, 0)));

    for end in 0..9 {
        assert!(is_malformed(decode(good.get(..end).unwrap_or_default(), 0)));
    }
}

#[test]
fn empty_name_is_allowed() -> TestResult {
    let back = decode(&header(2, 1, 0, b""), 7)?;
    assert_eq!(back.name, "");
    assert_eq!(back.time, RecordTime::received(7));
    Ok(())
}

#[test]
fn decoder_turns_watcher_frames_into_records_and_ignores_others() -> TestResult {
    let mut decoder = RemoteprocDecoder::new();
    assert_eq!(decoder.name(), "remoteproc");
    let mut out = Vec::new();

    let mut frame = Frame::new();
    encode(
        &event(RemoteprocState::Crashed, RemoteprocState::Offline, true),
        &mut frame,
    )?;
    assert_eq!(decoder.decode(&frame, &mut out)?, 1);
    assert!(matches!(
        out.first(),
        Some(Record::Remoteproc(e)) if e.to == RemoteprocState::Offline && e.devcoredump_seen
    ));

    let other = Frame::from_bytes(&[0x7E, 0x9D, 0x00], 1)?;
    assert_eq!(decoder.decode(&other, &mut out)?, 0);
    let empty = Frame::from_bytes(&[], 1)?;
    assert_eq!(decoder.decode(&empty, &mut out)?, 0);
    assert_eq!(out.len(), 1);

    let broken = Frame::from_bytes(&header(1, 7, 0, b"mss"), 1)?;
    let err = decoder
        .decode(&broken, &mut out)
        .err()
        .ok_or("bad frame decoded")?;
    assert!(err.is_input_error());
    assert_eq!(out.len(), 1);
    Ok(())
}

#[test]
fn decoder_never_panics_on_any_prefix_or_byte_flip() {
    let good = header(1, 3, 1, b"mss");
    let mut decoder = RemoteprocDecoder::new();
    let mut out = Vec::new();
    for end in 0..=good.len() {
        if let Ok(frame) = Frame::from_bytes(good.get(..end).unwrap_or_default(), 0) {
            let _ = decoder.decode(&frame, &mut out);
        }
    }
    for index in 0..good.len() {
        for value in [0x00u8, 0x7F, 0x80, 0xFF] {
            let mut bytes = good.clone();
            if let Some(byte) = bytes.get_mut(index) {
                *byte = value;
            }
            if let Ok(frame) = Frame::from_bytes(&bytes, 0) {
                let _ = decoder.decode(&frame, &mut out);
            }
        }
    }
}
