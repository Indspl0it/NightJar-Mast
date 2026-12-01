//! Property tests: encode then decode gives back the payloads, for any split
//! of the stream into chunks; any input decodes without a panic; a flipped
//! bit is always caught by the CRC.

use nj_hdlc::{CRC_LEN, Deframer, ESCAPE, ESCAPE_XOR, FLAG, crc16_x25, encode_into};
use proptest::collection::vec;
use proptest::prelude::*;
use proptest::sample::Index;

const ROUND_TRIP_CASES: u32 = 10_000;

/// One mask per bit position inside a byte.
const BIT_MASKS: [u8; 8] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80];

/// Bitwise CRC-16/X.25, written the same way as the reference Python tool.
fn reference_crc(data: &[u8]) -> u16 {
    let mut crc: u16 = 0xFFFF;
    for &byte in data {
        crc ^= u16::from(byte);
        for _ in 0..8 {
            crc = if crc & 1 == 1 {
                (crc / 2) ^ 0x8408
            } else {
                crc / 2
            };
        }
    }
    !crc
}

/// Escapes raw bytes and appends a flag, without adding a CRC.
fn escape_raw(raw: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    for &byte in raw {
        if byte == FLAG || byte == ESCAPE {
            out.push(ESCAPE);
            out.push(byte ^ ESCAPE_XOR);
        } else {
            out.push(byte);
        }
    }
    out.push(FLAG);
    out
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(ROUND_TRIP_CASES))]

    #[test]
    fn round_trip_any_payloads_any_chunking(
        payloads in vec(vec(any::<u8>(), 0..300), 1..6),
        first_cut in any::<Index>(),
        second_cut in any::<Index>(),
    ) {
        let mut wire = Vec::new();
        for payload in &payloads {
            encode_into(payload, &mut wire);
        }
        let len_plus_one = wire.len().saturating_add(1);
        let mut cuts = [first_cut.index(len_plus_one), second_cut.index(len_plus_one)];
        cuts.sort_unstable();
        let [a, b] = cuts;

        let mut deframer = Deframer::new();
        let mut frames = Vec::new();
        deframer.push(&wire[..a], &mut frames);
        deframer.push(&wire[a..b], &mut frames);
        deframer.push(&wire[b..], &mut frames);

        prop_assert_eq!(&frames, &payloads);
        prop_assert_eq!(deframer.stats().frames, payloads.len() as u64);
        prop_assert_eq!(deframer.stats().dropped(), 0);
        prop_assert_eq!(deframer.pending_len(), 0);
    }
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(2_000))]

    #[test]
    fn table_crc_matches_bitwise_reference(data in vec(any::<u8>(), 0..512)) {
        prop_assert_eq!(crc16_x25(&data), reference_crc(&data));
    }

    #[test]
    fn arbitrary_input_never_panics_and_respects_cap(
        input in vec(any::<u8>(), 0..4096),
        max_len in 0usize..256,
    ) {
        let mut deframer = Deframer::with_max_len(max_len);
        let mut frames = Vec::new();
        deframer.push(&input, &mut frames);
        prop_assert!(deframer.pending_len() <= deframer.max_len());
        for frame in &frames {
            prop_assert!(frame.len().saturating_add(CRC_LEN) <= deframer.max_len());
        }
        prop_assert_eq!(deframer.stats().frames, frames.len() as u64);
    }

    #[test]
    fn single_bit_flip_is_dropped_and_counted(
        payload in vec(any::<u8>(), 1..256),
        bit in any::<Index>(),
    ) {
        let mut raw = payload.clone();
        raw.extend_from_slice(&crc16_x25(&payload).to_le_bytes());
        let bit = bit.index(raw.len().saturating_mul(8));
        raw[bit / 8] ^= BIT_MASKS[bit % 8];

        let mut deframer = Deframer::new();
        let mut frames = Vec::new();
        deframer.push(&escape_raw(&raw), &mut frames);

        prop_assert!(frames.is_empty());
        prop_assert_eq!(deframer.stats().crc_errors, 1);
        prop_assert_eq!(deframer.stats().frames, 0);
    }
}
