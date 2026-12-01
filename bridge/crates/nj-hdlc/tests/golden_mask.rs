//! Golden test against a DIAG mask file built by the reference `mkmask.py`
//! tool: the device's stock mask plus extra message masks. The expected
//! values come from the Python reference decoder.

use std::collections::BTreeMap;

use nj_hdlc::{DeframeStats, Deframer, decode_all, encode_into};

const MASK: &[u8] = include_bytes!("golden/nj_full.cfg");
const MASK_FRAME_COUNT: usize = 86;
const MASK_FRAME_COUNT_WITHOUT_ONE: usize = MASK_FRAME_COUNT - 1;

#[test]
fn mask_file_every_crc_validates() {
    let (frames, stats, pending) = decode_all(MASK);
    assert_eq!(frames.len(), MASK_FRAME_COUNT);
    assert_eq!(
        stats,
        DeframeStats {
            frames: MASK_FRAME_COUNT as u64,
            ..DeframeStats::default()
        }
    );
    assert_eq!(stats.dropped(), 0);
    assert_eq!(pending, 0);
}

#[test]
fn mask_file_reencodes_to_identical_bytes() {
    let (frames, _, _) = decode_all(MASK);
    let mut wire = Vec::with_capacity(MASK.len());
    for frame in &frames {
        encode_into(frame, &mut wire);
    }
    assert_eq!(wire.len(), MASK.len());
    assert_eq!(wire, MASK);
}

#[test]
fn mask_file_opcode_counts_match_reference_decoder() {
    let (frames, _, _) = decode_all(MASK);
    let mut opcodes: Vec<u8> = frames.iter().map(|frame| frame[0]).collect();
    opcodes.sort_unstable();
    opcodes.dedup();
    let counts: BTreeMap<u8, usize> = opcodes
        .into_iter()
        .map(|op| (op, frames.iter().filter(|frame| frame[0] == op).count()))
        .collect();
    let expected: BTreeMap<u8, usize> = [
        (0x00, 1),
        (0x0C, 1),
        (0x1C, 1),
        (0x1D, 1),
        (0x4B, 18),
        (0x60, 2),
        (0x63, 1),
        (0x73, 7),
        (0x7C, 1),
        (0x7D, 52),
        (0x82, 1),
    ]
    .into_iter()
    .collect();
    assert_eq!(counts, expected);
}

#[test]
fn mask_file_first_and_last_frames_match_reference_decoder() {
    let (frames, _, _) = decode_all(MASK);
    assert_eq!(frames.first().unwrap(), &vec![0x1D]);

    // Set-message-mask frame added by mkmask.py for SSIDs 9500..=9520:
    // 7D 04 <u16 start> <u16 end> <u16 0> then 21 masks of 0xFFFFFFFF.
    let last = frames.last().unwrap();
    assert_eq!(last.len(), 8 + 21 * 4);
    assert_eq!(
        &last[..8],
        &[0x7D, 0x04, 0x1C, 0x25, 0x30, 0x25, 0x00, 0x00]
    );
    assert!(last[8..].iter().all(|&b| b == 0xFF));
}

#[test]
fn mask_file_byte_at_a_time_gives_same_frames() {
    let (whole, _, _) = decode_all(MASK);
    let mut deframer = Deframer::new();
    let mut frames = Vec::new();
    for byte in MASK {
        deframer.push(std::slice::from_ref(byte), &mut frames);
    }
    assert_eq!(frames, whole);
    assert_eq!(deframer.stats().frames, MASK_FRAME_COUNT as u64);
    assert_eq!(deframer.stats().dropped(), 0);
}

#[test]
fn mask_file_with_one_corrupt_frame_drops_and_counts_only_that_frame() {
    let mut corrupt = MASK.to_vec();
    // Byte 1 is the first CRC byte of the first frame (1D 1C 3B 7E).
    assert_eq!(&corrupt[..4], &[0x1D, 0x1C, 0x3B, 0x7E]);
    corrupt[1] ^= 0x01;
    let (frames, stats, _) = decode_all(&corrupt);
    assert_eq!(frames.len(), MASK_FRAME_COUNT_WITHOUT_ONE);
    assert_eq!(stats.crc_errors, 1);
    assert_eq!(stats.frames, MASK_FRAME_COUNT_WITHOUT_ONE as u64);
}
