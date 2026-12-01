//! Fuzzes the raw data ring: the DIAG frame classifier, the ring itself, the stream reads, the
//! frame reads by reference, the HDLC window writer and the QMI indication encoder.
//!
//! The input is a list of operations. Each operation is one op byte, a little-endian `u16`
//! length and that many bytes; a short last operation takes what is left. No input may panic,
//! every read must stay inside its limits, and every HDLC frame must decode back to its payload.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_ipc::raw::{
    HDLC_ESCAPE, HDLC_ESCAPE_XOR, HDLC_FLAG, MAX_ENTRY_BYTES, RawRing, classify_diag, crc16_x25,
    encode_indication, hdlc_frame,
};
use nj_proto::v1::{RawSource, StreamKind};

/// The most operations that one input runs.
const MAX_OPS: usize = 2048;

/// Undoes [`hdlc_frame`] for one frame and checks the CRC. `None` when the bytes are not one
/// valid frame.
fn unframe(bytes: &[u8]) -> Option<Vec<u8>> {
    let (&last, body) = bytes.split_last()?;
    if last != HDLC_FLAG {
        return None;
    }
    let mut out = Vec::new();
    let mut escaped = false;
    for &byte in body {
        if byte == HDLC_FLAG {
            return None;
        }
        if escaped {
            out.push(byte ^ HDLC_ESCAPE_XOR);
            escaped = false;
        } else if byte == HDLC_ESCAPE {
            escaped = true;
        } else {
            out.push(byte);
        }
    }
    if escaped {
        return None;
    }
    let split = out.len().checked_sub(2)?;
    let (payload, crc) = out.split_at(split);
    let crc = u16::from_le_bytes(<[u8; 2]>::try_from(crc).ok()?);
    (crc16_x25(payload) == crc).then(|| payload.to_vec())
}

fuzz_target!(|data: &[u8]| {
    let ring = RawRing::new();
    let mut rest = data;
    let mut time: i64 = 0;
    let streams = [
        StreamKind::RawF3,
        StreamKind::RawMeta,
        StreamKind::QmiIndications,
        StreamKind::RawFrames,
        StreamKind::Events,
    ];

    for _ in 0..MAX_OPS {
        let Some((&op, after)) = rest.split_first() else {
            break;
        };
        let Some((len, after)) = after.split_first_chunk::<2>() else {
            break;
        };
        let len = usize::from(u16::from_le_bytes(*len));
        let take = len.min(after.len());
        let (bytes, next) = after.split_at(take);
        rest = next;
        time = time.saturating_add(i64::from(op & 0x0F));

        match op >> 4 {
            0 | 1 | 2 => {
                let seq = ring.push_frame(time, bytes);
                assert_eq!(
                    seq.is_some(),
                    !bytes.is_empty() && bytes.len() <= MAX_ENTRY_BYTES
                );
                if let Some(seq) = seq {
                    let found = ring.get(seq).map(|frame| (frame.source, frame.bytes));
                    assert_eq!(found, Some((classify_diag(bytes), bytes.to_vec())));
                }
            }
            3 => {
                let text = String::from_utf8_lossy(bytes);
                let _ = ring.push_f3_text(time, &text);
            }
            4 => {
                let (head, tlvs) = bytes.split_at(bytes.len().min(5));
                let service = head.first().copied().unwrap_or(0);
                let encoded = encode_indication(service, 1, 2, tlvs);
                assert!(encoded.len() <= MAX_ENTRY_BYTES);
                let _ = ring.push_indication(time, &encoded);
            }
            5 | 6 => {
                let stream = streams
                    .get(usize::from(op & 0x07) % streams.len())
                    .copied()
                    .unwrap_or(StreamKind::RawF3);
                let cursor = bytes.first_chunk::<8>().map_or(1, |b| {
                    u64::from_le_bytes(*b) % ring.live_cursor().saturating_add(1)
                });
                let max_records = usize::from(op & 0x0F).saturating_add(1);
                let max_bytes = bytes.len().saturating_mul(64);
                let read = ring.read(stream, cursor, max_records, max_bytes);
                assert!(read.records.len() <= max_records);
                assert!(read.next_cursor >= cursor || read.records.is_empty());
                let mut last = 0u64;
                for record in &read.records {
                    assert!(record.seq > last);
                    assert!(record.seq >= cursor);
                    last = record.seq;
                }
            }
            7 => {
                let refs = bytes
                    .chunks_exact(8)
                    .map(|b| u64::from_le_bytes(<[u8; 8]>::try_from(b).unwrap_or_default()));
                for raw_ref in refs {
                    let _ = ring.get(raw_ref);
                }
            }
            8 => {
                let from = time.saturating_sub(i64::from(op & 0x0F));
                let max = u64::try_from(bytes.len()).unwrap_or(0).saturating_mul(16);
                if let Ok(window) = ring.window(from, time, max) {
                    if max != 0 {
                        assert!(u64::try_from(window.len()).unwrap_or(u64::MAX) <= max);
                    }
                }
            }
            _ => {
                let mut framed = Vec::new();
                hdlc_frame(bytes, &mut framed);
                assert_eq!(unframe(&framed), Some(bytes.to_vec()));
                assert_ne!(classify_diag(bytes), RawSource::QmiIndication);
            }
        }
    }
});
