//! Field layout, gaps, metadata-only default, and dropped frames.

use nj_core::{BridgeError, Decoder, Frame, Record};
use nj_meta::MetaDecoder;
use nj_meta::header::{self, HEADER_LEN};

use crate::support::{TestResult, frame, set_len};

fn decode(decoder: &mut MetaDecoder, bytes: &[u8]) -> Result<Vec<Record>, BridgeError> {
    let mut out = Vec::new();
    decoder.decode_bytes(bytes, 5_000, &mut out)?;
    Ok(out)
}

#[test]
fn every_header_field_is_read_from_its_offset() -> TestResult {
    let mut bytes = frame(
        0x0403_0201,
        0x1122_3344_5566_7788,
        0xB821,
        0x0102_0304_0506_0708,
        20,
    );
    // A distinct value at offset 8.
    if let Some(reserved) = bytes.get_mut(8..12) {
        reserved.copy_from_slice(&[0xAA, 0xBB, 0xCC, 0xDD]);
    }
    let parsed = header::parse(&bytes)?.ok_or("not parsed")?;
    assert_eq!(parsed.sub_id, 0x0403_0201);
    assert_eq!(parsed.reserved, [0xAA, 0xBB, 0xCC, 0xDD]);
    assert_eq!(parsed.seq, 0x1122_3344_5566_7788);
    assert_eq!(parsed.len, 32);
    assert_eq!(parsed.log_code, 0xB821);
    assert_eq!(parsed.ts, 0x0102_0304_0506_0708);
    assert_eq!(parsed.ciphertext.len(), 20);
    assert_eq!(parsed.trailing, 0);

    let records = decode(&mut MetaDecoder::new(false), &bytes)?;
    let [Record::Meta(meta)] = records.as_slice() else {
        return Err("expected one meta record".into());
    };
    assert_eq!(meta.sub_id, 0x0403_0201);
    assert_eq!(meta.seq, 0x1122_3344_5566_7788);
    assert_eq!(meta.len, 32);
    assert_eq!(meta.log_code, 0xB821);
    assert_eq!(meta.time.modem_ts, Some(0x0102_0304_0506_0708));
    assert_eq!(meta.time.received_ns, 5_000);
    assert_eq!(bytes.get(..HEADER_LEN), Some(meta.header.as_slice()));
    Ok(())
}

#[test]
fn ciphertext_is_discarded_by_default_and_kept_in_research_mode() -> TestResult {
    let bytes = frame(1, 10, 0xB821, 7, 100);
    let mut default = MetaDecoder::new(false);
    let records = decode(&mut default, &bytes)?;
    let [Record::Meta(meta)] = records.as_slice() else {
        return Err("expected one meta record".into());
    };
    assert!(meta.ciphertext.is_none());
    assert_eq!(default.stats().ciphertext_discarded, 100);

    let mut research = MetaDecoder::new(true);
    let records = decode(&mut research, &bytes)?;
    let [Record::Meta(meta)] = records.as_slice() else {
        return Err("expected one meta record".into());
    };
    assert_eq!(meta.ciphertext.as_deref(), bytes.get(HEADER_LEN..));
    assert_eq!(research.stats().ciphertext_discarded, 0);
    Ok(())
}

#[test]
fn frame_of_exactly_the_header_is_decoded() -> TestResult {
    let bytes = frame(1, 10, 0xB821, 7, 0);
    assert_eq!(bytes.len(), HEADER_LEN);
    let records = decode(&mut MetaDecoder::new(true), &bytes)?;
    let [Record::Meta(meta)] = records.as_slice() else {
        return Err("expected one meta record".into());
    };
    assert_eq!(meta.ciphertext.as_deref(), Some(&[][..]));
    Ok(())
}

#[test]
fn seq_skip_gives_a_gap_record_before_the_frame() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    assert_eq!(decode(&mut decoder, &frame(1, 100, 0xB821, 1, 4))?.len(), 1);
    assert_eq!(decode(&mut decoder, &frame(1, 101, 0xB821, 2, 4))?.len(), 1);
    let records = decode(&mut decoder, &frame(1, 105, 0xB821, 3, 4))?;
    let [Record::MetaGap(gap), Record::Meta(meta)] = records.as_slice() else {
        return Err("expected a gap then a meta record".into());
    };
    assert_eq!((gap.sub_id, gap.from, gap.to), (1, 102, 104));
    assert_eq!(gap.time.modem_ts, Some(3));
    assert_eq!(meta.seq, 105);
    let stats = decoder.stats();
    assert_eq!(stats.gaps, 1);
    assert_eq!(stats.missing_seq, 3);
    Ok(())
}

#[test]
fn gaps_are_tracked_per_subscription() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    decode(&mut decoder, &frame(1, 10, 0xB821, 1, 4))?;
    decode(&mut decoder, &frame(2, 50, 0xB821, 2, 4))?;
    // Interleaved: each subscription continues without a skip.
    assert_eq!(decode(&mut decoder, &frame(1, 11, 0xB821, 3, 4))?.len(), 1);
    assert_eq!(decode(&mut decoder, &frame(2, 51, 0xB821, 4, 4))?.len(), 1);
    let records = decode(&mut decoder, &frame(2, 53, 0xB821, 5, 4))?;
    let [Record::MetaGap(gap), _] = records.as_slice() else {
        return Err("expected a gap".into());
    };
    assert_eq!((gap.sub_id, gap.from, gap.to), (2, 52, 52));
    Ok(())
}

#[test]
fn first_frame_repeat_and_backward_step_give_no_gap() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    assert_eq!(
        decode(&mut decoder, &frame(1, 1_000, 0xB821, 1, 4))?.len(),
        1
    );
    assert_eq!(
        decode(&mut decoder, &frame(1, 1_000, 0xB821, 2, 4))?.len(),
        1
    );
    assert_eq!(decode(&mut decoder, &frame(1, 10, 0xB821, 3, 4))?.len(), 1);
    // The next gap is measured from the new number.
    let records = decode(&mut decoder, &frame(1, 12, 0xB821, 4, 4))?;
    let [Record::MetaGap(gap), _] = records.as_slice() else {
        return Err("expected a gap".into());
    };
    assert_eq!((gap.from, gap.to), (11, 11));
    let stats = decoder.stats();
    assert_eq!(stats.repeats, 1);
    assert_eq!(stats.backward, 1);
    assert_eq!(stats.gaps, 1);
    Ok(())
}

#[test]
fn reset_forgets_sequence_numbers_but_keeps_counters() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    decode(&mut decoder, &frame(1, 10, 0xB821, 1, 4))?;
    decoder.reset_gaps();
    assert_eq!(decode(&mut decoder, &frame(1, 500, 0xB821, 2, 4))?.len(), 1);
    assert_eq!(decoder.stats().frames, 2);
    Ok(())
}

#[test]
fn many_subscriptions_are_bounded() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    for sub in 0..20u32 {
        decode(&mut decoder, &frame(sub, 1, 0xB821, 1, 0))?;
    }
    // Subscriptions beyond the limit are decoded without a gap check.
    let records = decode(&mut decoder, &frame(19, 9, 0xB821, 1, 0))?;
    assert_eq!(records.len(), 1);
    assert_eq!(decoder.stats().untracked, 13);
    assert_eq!(decoder.stats().frames, 21);
    Ok(())
}

#[test]
fn other_frames_give_nothing() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    for bytes in [&[][..], &[0x9D, 0x01][..], &[0x10; 40][..]] {
        assert!(decode(&mut decoder, bytes)?.is_empty());
    }
    assert_eq!(decoder.stats(), nj_meta::MetaStats::default());
    Ok(())
}

#[test]
fn frame_shorter_than_the_header_is_dropped_and_counted() {
    let mut decoder = MetaDecoder::new(false);
    let full = frame(1, 10, 0xB821, 1, 0);
    for cut in [1usize, 4, 20, 31] {
        let bytes = full.get(..cut).unwrap_or_default();
        let result = decode(&mut decoder, bytes);
        let truncated = matches!(
            result,
            Err(BridgeError::Truncated { needed: 32, available, .. }) if available == cut
        );
        assert!(truncated, "{cut}");
    }
    assert_eq!(decoder.stats().truncated, 4);
    assert_eq!(decoder.stats().frames, 0);
}

#[test]
fn len_larger_than_the_frame_is_dropped_and_counted() {
    let mut decoder = MetaDecoder::new(false);
    let mut bytes = frame(1, 10, 0xB821, 1, 8);
    set_len(&mut bytes, 21);
    assert!(matches!(
        decode(&mut decoder, &bytes),
        Err(BridgeError::Truncated { .. })
    ));
    set_len(&mut bytes, u16::MAX);
    assert!(matches!(
        decode(&mut decoder, &bytes),
        Err(BridgeError::Truncated { .. })
    ));
    assert_eq!(decoder.stats().truncated, 2);
}

#[test]
fn len_smaller_than_the_log_header_is_dropped_and_counted() {
    let mut decoder = MetaDecoder::new(false);
    for len in [0u16, 1, 11] {
        let mut bytes = frame(1, 10, 0xB821, 1, 8);
        set_len(&mut bytes, len);
        assert!(matches!(
            decode(&mut decoder, &bytes),
            Err(BridgeError::Malformed { .. })
        ));
    }
    assert_eq!(decoder.stats().malformed, 3);
}

#[test]
fn unknown_header_bytes_are_dropped_and_counted() {
    let mut decoder = MetaDecoder::new(false);
    for at in 1..4usize {
        let mut bytes = frame(1, 10, 0xB821, 1, 8);
        if let Some(byte) = bytes.get_mut(at) {
            *byte ^= 0xFF;
        }
        assert!(matches!(
            decode(&mut decoder, &bytes),
            Err(BridgeError::Unsupported { .. })
        ));
    }
    assert_eq!(decoder.stats().unknown_header, 3);
}

#[test]
fn dropped_frame_changes_no_sequence_state() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    decode(&mut decoder, &frame(1, 10, 0xB821, 1, 4))?;
    let mut bad = frame(1, 50, 0xB821, 2, 4);
    set_len(&mut bad, 5);
    assert!(decode(&mut decoder, &bad).is_err());
    // Seq 11 follows 10 directly: the dropped frame left no trace.
    assert_eq!(decode(&mut decoder, &frame(1, 11, 0xB821, 3, 4))?.len(), 1);
    Ok(())
}

#[test]
fn bytes_after_the_length_are_counted_and_not_kept() -> TestResult {
    let mut decoder = MetaDecoder::new(true);
    let mut bytes = frame(1, 10, 0xB821, 1, 8);
    bytes.extend_from_slice(&[0xEE; 5]);
    let records = decode(&mut decoder, &bytes)?;
    let [Record::Meta(meta)] = records.as_slice() else {
        return Err("expected one meta record".into());
    };
    assert_eq!(meta.ciphertext.as_ref().map(Vec::len), Some(8));
    assert_eq!(decoder.stats().trailing_bytes, 1);
    Ok(())
}

#[test]
fn decoder_trait_uses_the_frame_receive_time() -> TestResult {
    let mut decoder = MetaDecoder::new(false);
    assert_eq!(Decoder::name(&decoder), "meta");
    let frame = Frame::from_bytes(&frame(1, 10, 0xB821, 9, 4), 77)?;
    let mut out = Vec::new();
    assert_eq!(Decoder::decode(&mut decoder, &frame, &mut out)?, 1);
    let [Record::Meta(meta)] = out.as_slice() else {
        return Err("expected one meta record".into());
    };
    assert_eq!(meta.time.received_ns, 77);
    Ok(())
}
