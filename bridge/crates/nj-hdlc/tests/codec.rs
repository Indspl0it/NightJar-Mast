//! Framing rules: the flag ends a frame, the escape byte XORs the next byte
//! with 0x20, and the last two unescaped bytes are a little-endian
//! CRC-16/X.25. Expected bytes come from the Python reference tools.

use nj_hdlc::{
    CRC_LEN, DEFAULT_MAX_FRAME_LEN, DeframeStats, Deframer, MAX_FRAME_LEN_LIMIT, X25, crc16_x25,
    decode_all, encode,
};

fn push_all(deframer: &mut Deframer, input: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    deframer.push(input, &mut out);
    out
}

// CRC-16/X.25

#[test]
fn crc_check_value_of_123456789_is_906e() {
    assert_eq!(crc16_x25(b"123456789"), 0x906E);
}

#[test]
fn crc_matches_reference_vectors() {
    assert_eq!(crc16_x25(b""), 0x0000);
    assert_eq!(crc16_x25(&[0x00]), 0xF078);
    assert_eq!(crc16_x25(&[0x00, 0x7C]), 0xB6AC);
    assert_eq!(crc16_x25(&[0x7D, 0x7E, 0x01]), 0xC236);
    assert_eq!(crc16_x25(&[0x28, 0x18]), 0x7E7D);
}

#[test]
fn crc_digest_in_parts_matches_one_shot() {
    let mut digest = X25.digest();
    digest.update(&[0x7D]);
    digest.update(&[0x7E, 0x01]);
    assert_eq!(digest.finalize(), 0xC236);
}

// Encoder

#[test]
fn encode_matches_reference_tool() {
    assert_eq!(
        encode(b"123456789"),
        [b"123456789".as_slice(), &[0x6E, 0x90, 0x7E]].concat()
    );
    assert_eq!(encode(&[]), vec![0x00, 0x00, 0x7E]);
    assert_eq!(encode(&[0x00, 0x7C]), vec![0x00, 0x7C, 0xAC, 0xB6, 0x7E]);
}

#[test]
fn encode_escapes_flag_and_escape_in_payload() {
    assert_eq!(
        encode(&[0x7D, 0x7E, 0x01]),
        vec![0x7D, 0x5D, 0x7D, 0x5E, 0x01, 0x36, 0xC2, 0x7E]
    );
}

#[test]
fn encode_escapes_flag_and_escape_in_crc_trailer() {
    assert_eq!(
        encode(&[0x28, 0x18]),
        vec![0x28, 0x18, 0x7D, 0x5D, 0x7D, 0x5E, 0x7E]
    );
}

// Deframer: flag, escape, CRC

#[test]
fn flag_ends_frame_and_crc_is_stripped() {
    let wire = [b"123456789".as_slice(), &[0x6E, 0x90, 0x7E]].concat();
    let mut deframer = Deframer::new();
    assert_eq!(push_all(&mut deframer, &wire), vec![b"123456789".to_vec()]);
    assert_eq!(deframer.stats().frames, 1);
    assert_eq!(deframer.pending_len(), 0);
}

#[test]
fn push_with_gives_the_same_payloads_without_a_copy_per_frame() {
    let one = [b"123456789".as_slice(), &[0x6E, 0x90, 0x7E]].concat();
    let wire = [one.clone(), one].concat();
    let mut deframer = Deframer::new();
    let mut seen: Vec<Vec<u8>> = Vec::new();
    // Split the stream in the middle of the second frame.
    let (head, tail) = wire.split_at(15);
    deframer.push_with(head, |payload| seen.push(payload.to_vec()));
    deframer.push_with(tail, |payload| seen.push(payload.to_vec()));
    assert_eq!(seen, vec![b"123456789".to_vec(), b"123456789".to_vec()]);
    assert_eq!(deframer.stats().frames, 2);
    assert_eq!(deframer.pending_len(), 0);
}

#[test]
fn escape_xors_next_byte_with_0x20() {
    let wire = [0x7D, 0x5D, 0x7D, 0x5E, 0x01, 0x36, 0xC2, 0x7E];
    let mut deframer = Deframer::new();
    assert_eq!(push_all(&mut deframer, &wire), vec![vec![0x7D, 0x7E, 0x01]]);
}

#[test]
fn escaped_crc_trailer_is_unescaped_before_check() {
    let wire = [0x28, 0x18, 0x7D, 0x5D, 0x7D, 0x5E, 0x7E];
    let mut deframer = Deframer::new();
    assert_eq!(push_all(&mut deframer, &wire), vec![vec![0x28, 0x18]]);
    assert_eq!(deframer.stats().crc_errors, 0);
}

#[test]
fn crc_trailer_is_little_endian() {
    // Same frame as above with the CRC bytes swapped to big-endian.
    let wire = [0x00, 0x7C, 0xB6, 0xAC, 0x7E];
    let mut deframer = Deframer::new();
    assert!(push_all(&mut deframer, &wire).is_empty());
    assert_eq!(deframer.stats().crc_errors, 1);
}

#[test]
fn bad_crc_frame_is_dropped_and_counted_and_next_frame_survives() {
    let mut wire = encode(&[0x00, 0x7C]);
    wire[0] ^= 0x01;
    wire.extend(encode(&[0x7C]));
    let mut deframer = Deframer::new();
    assert_eq!(push_all(&mut deframer, &wire), vec![vec![0x7C]]);
    assert_eq!(
        deframer.stats(),
        DeframeStats {
            frames: 1,
            crc_errors: 1,
            ..DeframeStats::default()
        }
    );
    assert_eq!(deframer.stats().dropped(), 1);
}

#[test]
fn repeated_flags_are_idle_fill_and_not_counted() {
    let mut deframer = Deframer::new();
    assert!(push_all(&mut deframer, &[0x7E, 0x7E, 0x7E]).is_empty());
    assert_eq!(deframer.stats(), DeframeStats::default());
}

#[test]
fn leading_flag_before_frame_is_ignored() {
    let mut wire = vec![0x7E];
    wire.extend(encode(&[0x00]));
    let (frames, stats, _) = decode_all(&wire);
    assert_eq!(frames, vec![vec![0x00]]);
    assert_eq!(stats.dropped(), 0);
}

#[test]
fn frame_shorter_than_crc_is_dropped_and_counted() {
    let mut deframer = Deframer::new();
    assert!(push_all(&mut deframer, &[0x01, 0x7E]).is_empty());
    assert_eq!(deframer.stats().too_short, 1);
}

#[test]
fn empty_payload_with_valid_crc_round_trips() {
    let mut deframer = Deframer::new();
    assert_eq!(
        push_all(&mut deframer, &[0x00, 0x00, 0x7E]),
        vec![Vec::<u8>::new()]
    );
}

#[test]
fn flag_right_after_escape_aborts_frame() {
    let mut wire = vec![0x01, 0x02, 0x7D, 0x7E];
    wire.extend(encode(&[0x00]));
    let mut deframer = Deframer::new();
    assert_eq!(push_all(&mut deframer, &wire), vec![vec![0x00]]);
    assert_eq!(deframer.stats().aborted, 1);
    assert_eq!(deframer.stats().frames, 1);
}

// Deframer: streaming state

#[test]
fn frame_split_across_pushes_is_joined() {
    let wire = encode(b"123456789");
    let mut deframer = Deframer::new();
    assert!(push_all(&mut deframer, &wire[..5]).is_empty());
    assert_eq!(deframer.pending_len(), 5);
    assert_eq!(
        push_all(&mut deframer, &wire[5..]),
        vec![b"123456789".to_vec()]
    );
}

#[test]
fn escape_split_across_pushes_is_kept() {
    let wire = [0x7D, 0x5D, 0x7D, 0x5E, 0x01, 0x36, 0xC2, 0x7E];
    let mut deframer = Deframer::new();
    assert!(push_all(&mut deframer, &wire[..1]).is_empty());
    assert_eq!(
        push_all(&mut deframer, &wire[1..]),
        vec![vec![0x7D, 0x7E, 0x01]]
    );
}

#[test]
fn unterminated_frame_is_not_emitted() {
    let wire = encode(&[0x00, 0x7C]);
    let (_flag, without_flag) = wire.split_last().unwrap();
    let (frames, stats, pending) = decode_all(without_flag);
    assert!(frames.is_empty());
    assert_eq!(stats, DeframeStats::default());
    assert_eq!(pending, 4);
}

#[test]
fn reset_drops_partial_frame_and_pending_escape() {
    let mut deframer = Deframer::new();
    assert!(push_all(&mut deframer, &[0x01, 0x02, 0x7D]).is_empty());
    deframer.reset();
    assert_eq!(deframer.pending_len(), 0);
    // Without the reset, 0x00 would be read as an escaped 0x20.
    assert_eq!(push_all(&mut deframer, &encode(&[0x00])), vec![vec![0x00]]);
    assert_eq!(deframer.stats().dropped(), 0);
}

// Deframer: length cap

#[test]
fn oversize_frame_is_dropped_counted_and_next_frame_survives() {
    let mut deframer = Deframer::with_max_len(8);
    let mut wire = encode(&[0x11; 7]); // 7 + 2 CRC = 9 bytes, over the cap.
    wire.extend(encode(&[0x22; 6])); // 6 + 2 CRC = 8 bytes, at the cap.
    assert_eq!(push_all(&mut deframer, &wire), vec![vec![0x22; 6]]);
    assert_eq!(deframer.stats().oversize, 1);
    assert_eq!(deframer.stats().frames, 1);
}

#[test]
fn buffer_never_grows_past_cap_on_endless_frame() {
    let mut deframer = Deframer::with_max_len(64);
    let junk = vec![0x55; 10_000];
    assert!(push_all(&mut deframer, &junk).is_empty());
    assert!(deframer.pending_len() <= 64);
    assert_eq!(deframer.stats().oversize, 1);
    // The flag ends the discarded frame without a second count.
    assert!(push_all(&mut deframer, &[0x7E]).is_empty());
    assert_eq!(deframer.stats().oversize, 1);
    assert_eq!(deframer.pending_len(), 0);
}

#[test]
fn max_len_is_clamped() {
    assert_eq!(Deframer::new().max_len(), DEFAULT_MAX_FRAME_LEN);
    assert_eq!(Deframer::with_max_len(0).max_len(), CRC_LEN);
    assert_eq!(
        Deframer::with_max_len(usize::MAX).max_len(),
        MAX_FRAME_LEN_LIMIT
    );
}

#[test]
fn default_cap_accepts_largest_frame_and_rejects_one_more_byte() {
    const LARGEST_PAYLOAD: usize = DEFAULT_MAX_FRAME_LEN - CRC_LEN;
    let payload = vec![0x01; LARGEST_PAYLOAD];
    let (frames, stats, _) = decode_all(&encode(&payload));
    assert_eq!(frames, vec![payload.clone()]);
    assert_eq!(stats.oversize, 0);

    let mut longer = payload;
    longer.push(0x01);
    let (frames, stats, _) = decode_all(&encode(&longer));
    assert!(frames.is_empty());
    assert_eq!(stats.oversize, 1);
}
