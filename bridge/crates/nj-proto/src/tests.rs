//! Tests for the generated types.
//!
//! The golden files in `contract/golden/events` hold the bytes that Wire (Kotlin) writes for one
//! sample event per body type. Prost must decode each file and write the same bytes again.

use std::error::Error;
use std::fs;
use std::path::PathBuf;

use prost::Message;

use crate::v1::{self, frame, hello_reject};

type TestResult = Result<(), Box<dyn Error>>;

/// One golden file: its file stem and its bytes.
type GoldenFile = (String, Vec<u8>);

fn golden_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../../contract/golden/events")
}

/// All golden files as (file stem, bytes), sorted by name.
fn golden_files() -> Result<Vec<GoldenFile>, Box<dyn Error>> {
    let dir = golden_dir();
    if !dir.is_dir() {
        return Err(format!("golden directory not found: {}", dir.display()).into());
    }
    let mut files = Vec::new();
    for entry in fs::read_dir(&dir)? {
        let path = entry?.path();
        if path.extension().and_then(|ext| ext.to_str()) != Some("bin") {
            continue;
        }
        let stem = path
            .file_stem()
            .and_then(|stem| stem.to_str())
            .ok_or("golden file name is not valid text")?
            .to_owned();
        files.push((stem, fs::read(&path)?));
    }
    files.sort();
    Ok(files)
}

#[test]
fn crate_name_is_stable() {
    assert_eq!(env!("CARGO_PKG_NAME"), "nj-proto");
}

/// One top-level field of an encoded message: its field number and its bytes (key included).
type TopField<'a> = (u32, &'a [u8]);

/// Reads a base-128 varint at the start of `input`. Returns the value and the bytes after it.
fn read_varint(input: &[u8]) -> Result<(u64, &[u8]), Box<dyn Error>> {
    let mut value = 0_u64;
    for (index, byte) in input.iter().enumerate().take(10) {
        let shift = u32::try_from(index)?.checked_mul(7).ok_or("varint shift")?;
        value |= u64::from(byte & 0x7F)
            .checked_shl(shift)
            .ok_or("varint shift")?;
        if byte & 0x80 == 0 {
            let rest = input.get(index.checked_add(1).ok_or("varint end")?..);
            return Ok((value, rest.ok_or("varint end")?));
        }
    }
    Err("varint is longer than 10 bytes or cut off".into())
}

/// Splits an encoded message into its top-level fields, in stream order. Nested messages stay
/// whole inside the field bytes.
fn top_level_fields(bytes: &[u8]) -> Result<Vec<TopField<'_>>, Box<dyn Error>> {
    let mut fields = Vec::new();
    let mut rest = bytes;
    while !rest.is_empty() {
        let (key, after_key) = read_varint(rest)?;
        let body_len = match key & 0x7 {
            0 => {
                let (_, after_value) = read_varint(after_key)?;
                after_key
                    .len()
                    .checked_sub(after_value.len())
                    .ok_or("varint")?
            }
            1 => 8,
            2 => {
                let (len, after_len) = read_varint(after_key)?;
                let len_size = after_key.len().checked_sub(after_len.len()).ok_or("len")?;
                len_size.checked_add(usize::try_from(len)?).ok_or("len")?
            }
            5 => 4,
            other => return Err(format!("wire type {other} is not used here").into()),
        };
        let key_len = rest.len().checked_sub(after_key.len()).ok_or("key")?;
        let field_len = key_len.checked_add(body_len).ok_or("field")?;
        let field = rest.get(..field_len).ok_or("field runs past the end")?;
        let number = u32::try_from(key >> 3)?;
        fields.push((number, field));
        rest = rest.get(field_len..).ok_or("field runs past the end")?;
    }
    Ok(fields)
}

#[test]
fn golden_files_round_trip_to_the_same_fields() -> TestResult {
    // Wire writes the regular envelope fields first and the body oneof last, so `raw_refs`
    // (field 100) comes before the body (fields 10 to 99). prost always writes fields in field
    // number order, so the body comes first. Both orders are valid protobuf, and each side
    // reads the other. So the check is: every top-level field, nested bytes included, is the
    // same byte for byte; prost writes them in field number order; and both byte strings
    // decode to the same event. A file without `raw_refs` re-encodes to identical bytes.
    let files = golden_files()?;
    assert!(!files.is_empty(), "no golden files");
    for (stem, bytes) in &files {
        let event = v1::NormalizedEvent::decode(bytes.as_slice())
            .map_err(|err| format!("{stem}: {err}"))?;
        assert!(event.body.is_some(), "{stem}: no body was decoded");
        let encoded = event.encode_to_vec();
        assert_eq!(encoded.len(), bytes.len(), "{stem}: length differs");

        let golden = top_level_fields(bytes).map_err(|err| format!("{stem}: {err}"))?;
        let ours = top_level_fields(&encoded).map_err(|err| format!("{stem}: {err}"))?;
        assert!(
            ours.windows(2).all(|pair| match pair {
                [(first, _), (second, _)] => first <= second,
                _ => true,
            }),
            "{stem}: prost did not write fields in number order"
        );
        let mut golden_sorted = golden.clone();
        golden_sorted.sort_by_key(|(number, _)| *number);
        assert_eq!(ours, golden_sorted, "{stem}: fields differ");
        if !golden.iter().any(|(number, _)| *number == 100) {
            assert_eq!(encoded, *bytes, "{stem}: bytes differ");
        }
        assert_eq!(
            v1::NormalizedEvent::decode(encoded.as_slice())?,
            event,
            "{stem}: re-encoded bytes decode to another event"
        );
    }
    Ok(())
}

#[test]
fn field_splitter_reads_every_wire_type_used() -> TestResult {
    // seq 1 (varint), raw_refs [1, 300] (packed), a fixed64 and a fixed32 field.
    let bytes = [
        0x08, 0x01, 0xA2, 0x06, 0x03, 0x01, 0xAC, 0x02, 0x09, 1, 2, 3, 4, 5, 6, 7, 8, 0x15, 1, 2,
        3, 4,
    ];
    let fields = top_level_fields(&bytes)?;
    let numbers: Vec<u32> = fields.iter().map(|(number, _)| *number).collect();
    assert_eq!(numbers, vec![1, 100, 1, 2]);
    let lengths: Vec<usize> = fields.iter().map(|(_, field)| field.len()).collect();
    assert_eq!(lengths, vec![2, 6, 9, 5]);
    assert!(top_level_fields(&[0xA2, 0x06, 0x05, 0x01]).is_err());
    assert!(top_level_fields(&[0x0B]).is_err());
    Ok(())
}

#[test]
fn truncated_golden_files_never_panic() -> TestResult {
    // Every prefix of every golden file is either a valid message or a decode error.
    for (_, bytes) in golden_files()? {
        for len in 0..bytes.len() {
            let prefix = bytes.get(..len).ok_or("prefix is out of range")?;
            let _ = v1::NormalizedEvent::decode(prefix);
        }
    }
    Ok(())
}

#[test]
fn golden_event_survives_an_event_batch() -> TestResult {
    let files = golden_files()?;
    let mut events = Vec::new();
    for (stem, bytes) in &files {
        events.push(
            v1::NormalizedEvent::decode(bytes.as_slice())
                .map_err(|err| format!("{stem}: {err}"))?,
        );
    }
    let batch = v1::EventBatch {
        first_seq: Some(1),
        last_seq: Some(u64::try_from(events.len())?),
        events: events.clone(),
        dropped: 3,
    };
    let frame = v1::Frame {
        body: Some(frame::Body::EventBatch(batch)),
    };
    let decoded = v1::Frame::decode(frame.encode_to_vec().as_slice())?;
    assert_eq!(decoded, frame);
    match decoded.body {
        Some(frame::Body::EventBatch(batch)) => {
            assert_eq!(batch.events, events);
            assert_eq!(batch.dropped, 3);
        }
        other => return Err(format!("wrong body: {other:?}").into()),
    }
    Ok(())
}

#[test]
fn hello_round_trips_with_every_field() -> TestResult {
    let frame = v1::Frame {
        body: Some(frame::Body::Hello(v1::Hello {
            api_level: 1,
            schema_minor: 7,
            app_version: "test".to_owned(),
            identifier_salt: vec![1, 2, 3, 4],
            session_nonce: vec![9; 16],
        })),
    };
    let decoded = v1::Frame::decode(frame.encode_to_vec().as_slice())?;
    assert_eq!(decoded, frame);
    Ok(())
}

#[test]
fn hello_reject_carries_the_api_level_reason() -> TestResult {
    let frame = v1::Frame {
        body: Some(frame::Body::HelloReject(v1::HelloReject {
            reason: hello_reject::Reason::ApiLevel as i32,
        })),
    };
    let decoded = v1::Frame::decode(frame.encode_to_vec().as_slice())?;
    match decoded.body {
        Some(frame::Body::HelloReject(reject)) => {
            assert_eq!(reject.reason(), hello_reject::Reason::ApiLevel);
        }
        other => return Err(format!("wrong body: {other:?}").into()),
    }
    Ok(())
}

#[test]
fn unknown_enum_value_reads_as_the_unspecified_value() -> TestResult {
    // A newer peer may send a value that this build does not know. The accessor must not panic.
    let reject = v1::HelloReject { reason: 9999 };
    let decoded = v1::HelloReject::decode(reject.encode_to_vec().as_slice())?;
    assert_eq!(decoded.reason, 9999);
    assert_eq!(decoded.reason(), hello_reject::Reason::Unspecified);
    Ok(())
}

#[test]
fn subscribe_tells_absent_from_seq_from_zero() -> TestResult {
    let absent = v1::Subscribe {
        streams: vec![v1::StreamKind::Events as i32],
        from_seq: None,
        ..Default::default()
    };
    let zero = v1::Subscribe {
        from_seq: Some(0),
        ..absent.clone()
    };
    let absent_bytes = absent.encode_to_vec();
    let zero_bytes = zero.encode_to_vec();
    assert_ne!(absent_bytes, zero_bytes);
    assert_eq!(
        v1::Subscribe::decode(absent_bytes.as_slice())?.from_seq,
        None
    );
    assert_eq!(
        v1::Subscribe::decode(zero_bytes.as_slice())?.from_seq,
        Some(0)
    );
    Ok(())
}

#[test]
fn heartbeat_keeps_extreme_values() -> TestResult {
    let heartbeat = v1::Heartbeat {
        seq: u64::MAX,
        sent_elapsed_ns: i64::MIN,
    };
    let decoded = v1::Heartbeat::decode(heartbeat.encode_to_vec().as_slice())?;
    assert_eq!(decoded, heartbeat);
    Ok(())
}

#[test]
fn empty_input_decodes_to_a_frame_without_body() -> TestResult {
    let frame = v1::Frame::decode(&[][..])?;
    assert_eq!(frame.body, None);
    Ok(())
}

#[test]
fn frame_ignores_unknown_fields() -> TestResult {
    // A newer peer may add fields. Field 100 with wire type 0 (varint) and value 1.
    let mut bytes = v1::Frame {
        body: Some(frame::Body::Heartbeat(v1::Heartbeat {
            seq: 5,
            sent_elapsed_ns: 6,
        })),
    }
    .encode_to_vec();
    bytes.extend_from_slice(&[0xA0, 0x06, 0x01]);
    let decoded = v1::Frame::decode(bytes.as_slice())?;
    assert_eq!(
        decoded.body,
        Some(frame::Body::Heartbeat(v1::Heartbeat {
            seq: 5,
            sent_elapsed_ns: 6,
        }))
    );
    Ok(())
}

#[test]
fn bad_input_is_an_error_not_a_panic() {
    // A length that runs past the buffer, an invalid wire type and a broken varint.
    let cases: [&[u8]; 3] = [&[0x0A, 0xFF, 0x01], &[0x0F], &[0x08, 0xFF, 0xFF, 0xFF]];
    for case in cases {
        assert!(v1::Frame::decode(case).is_err(), "case {case:?} must fail");
    }
}
