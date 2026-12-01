//! Shared helpers: golden fixtures, database tables, HDLC framing and frame builders.

use std::error::Error;
use std::sync::Arc;

use nj_f3::decode::F3Decoder;
use nj_f3::qdb::{QdbGuid, QdbIndex, QdbSet, sha256};

/// GUID of the main database of the reference modem image.
pub const MAIN_GUID: &str = "8832e367-ca1d-7400-0bd0-3e2fc76d6172";
/// GUID of the OEM protection-domain database of the same image.
pub const OEM_GUID: &str = "45a17203-b31e-55e2-bd71-c37dfaea651f";

/// Selector bytes of the main database in a `0x99` frame.
pub const MAIN_SELECTOR: [u8; 2] = [0x72, 0x61];
/// Selector bytes of the OEM database in a `0x99` frame.
pub const OEM_SELECTOR: [u8; 2] = [0x1f, 0x65];

/// Subset of the main database: only the rows that the golden frames use, plus synthetic edge
/// rows (file `synthetic_edge.c`, hashes from 4000000000).
pub const MAIN_TEXT: &[u8] = include_bytes!("golden/main.qdb.txt");
/// Subset of the OEM database.
pub const OEM_TEXT: &[u8] = include_bytes!("golden/oem.qdb.txt");

/// Well-formed frames with synthetic arguments and times, HDLC framed with CRC.
pub const VALID_QMDL: &[u8] = include_bytes!("golden/valid.qmdl");
/// Malformed frames, and frames where this decoder differs from the reference on purpose.
pub const EDGES_QMDL: &[u8] = include_bytes!("golden/edges.qmdl");
/// Output of the reference decoder `f3dec.py` on `valid.qmdl` with `main.qdb.txt`.
pub const VALID_F3DEC: &str = include_str!("golden/valid.f3dec.txt");
/// The count line that `f3dec.py` printed for the same run.
pub const VALID_F3DEC_COUNTS: &str = include_str!("golden/valid.f3dec.counts.txt");
/// One JSON object per expected record (valid file first, then edges).
pub const EXPECTED_JSONL: &str = include_str!("golden/expected.jsonl");
/// Expected counters after the valid file and after the edges file.
pub const EXPECTED_STATS: &str = include_str!("golden/expected.stats.json");
/// Render vectors from Python's `%` operator: format, argument, expected text.
pub const RENDER_VECTORS: &str = include_str!("golden/render_vectors.tsv");

/// Synthetic hashes in the golden database subsets.
pub const SYN_STAR: u32 = 4_000_000_001;
pub const SYN_STRIPPED_CONTENT: u32 = 4_000_000_008;
pub const SYN_COLONS: u32 = 4_000_000_010;
pub const SYN_MT_UNRESOLVED: u32 = 4_000_000_020;
pub const SYN_MT_THREE: u32 = 4_000_000_021;
pub const SYN_MT_NO_TAG: u32 = 4_000_000_022;
pub const SYN_MT_STRIPPED: u32 = 4_000_000_023;
pub const SYN_STRING: u32 = 4_100_000_000;
pub const SYN_STRING_COLONS: u32 = 4_100_000_001;

/// Hashes of rows in the golden subsets whose text is invented (same conversions as the
/// device rows).
pub const NBR_HASH: u32 = 3_171_321_340;
pub const STORE_HASH: u32 = 0x3800;
pub const BUS_HASH: u32 = 3_637_482_076;
pub const MT_STRING_HASH: u32 = 4_197_899_592;

/// An index built from a database text, with the SHA-256 of the text standing in for the
/// SHA-256 of the `.qdb` file.
pub fn index_from_text(guid: &str, text: &[u8]) -> TestResult<QdbIndex> {
    Ok(QdbIndex::from_text(
        QdbGuid::parse(guid)?,
        sha256(text),
        text.to_vec(),
    )?)
}

/// The golden database set: main subset first, then the OEM subset.
pub fn golden_set() -> TestResult<QdbSet> {
    Ok(QdbSet::new(vec![
        index_from_text(MAIN_GUID, MAIN_TEXT)?,
        index_from_text(OEM_GUID, OEM_TEXT)?,
    ])?)
}

/// A decoder over the golden tables.
pub fn golden_decoder() -> TestResult<F3Decoder> {
    Ok(F3Decoder::new(Arc::new(golden_set()?))?)
}

/// CRC-16/X.25 as DIAG HDLC uses it.
pub fn crc16_x25(data: &[u8]) -> u16 {
    let mut crc: u16 = 0xFFFF;
    for &byte in data {
        crc ^= u16::from(byte);
        for _ in 0..8 {
            let shifted = crc.wrapping_shr(1);
            crc = if crc & 1 != 0 {
                shifted ^ 0x8408
            } else {
                shifted
            };
        }
    }
    crc ^ 0xFFFF
}

/// Splits an HDLC byte stream into frame bodies: unescapes, checks and removes the CRC.
///
/// Like the reference decoder, a run of 2 bytes or fewer between flags is not a frame. Returns
/// the bodies and the number of frames with a bad CRC (dropped).
pub fn hdlc_frames(stream: &[u8]) -> (Vec<Vec<u8>>, usize) {
    let mut frames = Vec::new();
    let mut bad_crc: usize = 0;
    let mut current = Vec::new();
    let mut escaped = false;
    for &byte in stream {
        if escaped {
            current.push(byte ^ 0x20);
            escaped = false;
        } else if byte == 0x7D {
            escaped = true;
        } else if byte == 0x7E {
            if current.len() > 2
                && let Some((body, crc_bytes)) = current.split_last_chunk::<2>()
            {
                if crc16_x25(body) == u16::from_le_bytes(*crc_bytes) {
                    frames.push(body.to_vec());
                } else {
                    bad_crc = bad_crc.saturating_add(1);
                }
            }
            current.clear();
        } else {
            current.push(byte);
        }
    }
    (frames, bad_crc)
}

/// The frame bodies of a golden stream. Golden streams have no bad CRC.
pub fn golden_frames(stream: &[u8]) -> Vec<Vec<u8>> {
    let (frames, bad_crc) = hdlc_frames(stream);
    assert_eq!(bad_crc, 0, "golden stream has a bad CRC");
    frames
}

/// Builds a `0x99` frame: width `width`, the arguments in `width` bytes each. Give at most 15
/// arguments: the count field has 4 bits.
pub fn compact(diag_time: u64, hash: u32, selector: [u8; 2], width: u8, args: &[u32]) -> Vec<u8> {
    let count = u8::try_from(args.len()).unwrap_or(u8::MAX) & 0x0F;
    let mut frame = vec![0x99, 0x00, width.wrapping_shl(4) | count, 0x00];
    frame.extend_from_slice(&diag_time.to_le_bytes());
    frame.extend_from_slice(&hash.to_le_bytes());
    frame.extend_from_slice(&selector);
    for arg in args {
        let bytes = arg.to_le_bytes();
        frame.extend_from_slice(bytes.get(..usize::from(width)).unwrap_or(&bytes));
    }
    frame
}

/// Builds a `0x9D` text frame with Mtrace client id `client` and a 48-bit tick. Give at most 236
/// arguments: the count byte is 0x13 plus the count.
pub fn mtrace(tick: u64, hash: u32, client: u16, args: &[u32]) -> Vec<u8> {
    let count = u8::try_from(args.len()).unwrap_or(u8::MAX);
    let [c0, c1] = client.wrapping_shl(6).to_le_bytes();
    let mut frame = vec![0x9D, 0xE5, c0, c1, 0x13u8.saturating_add(count), 0x80];
    let [t0, t1, t2, t3, t4, t5, _, _] = tick.to_le_bytes();
    frame.extend_from_slice(&[t4, t5]);
    frame.extend_from_slice(&[t0, t1, t2, t3]);
    frame.extend_from_slice(&hash.to_le_bytes());
    for arg in args {
        frame.extend_from_slice(&arg.to_le_bytes());
    }
    frame
}

/// Builds a `0x9D` clock record.
pub fn clock_record(tick: u64, diag_time: u64) -> Vec<u8> {
    let mut frame = vec![0x9D, 0x0D, 0x00, 0x00];
    frame.extend_from_slice(&tick.to_le_bytes());
    frame.extend_from_slice(&diag_time.to_le_bytes());
    frame
}

/// A copy of `frame` with the byte at `at` set to `value`.
pub fn with_byte(frame: &[u8], at: usize, value: u8) -> TestResult<Vec<u8>> {
    let mut copy = frame.to_vec();
    *copy.get_mut(at).must()? = value;
    Ok(copy)
}

/// A DIAG time from 1.25 ms units and the sub-unit count.
pub fn diag_time(units: u64, sub: u16) -> u64 {
    units.wrapping_shl(16) | u64::from(sub)
}

/// The result of a test or test helper. Any error fails the test with its message.
pub type TestResult<T = ()> = Result<T, Box<dyn Error>>;

/// Turns a missing value or an error into a test failure that `?` returns.
pub trait Must<T> {
    /// The value, or an error that names what was missing.
    fn must(self) -> TestResult<T>;
}

impl<T> Must<T> for Option<T> {
    fn must(self) -> TestResult<T> {
        self.ok_or_else(|| "expected a value, found none".into())
    }
}

impl<T, E: Error + 'static> Must<T> for Result<T, E> {
    fn must(self) -> TestResult<T> {
        self.map_err(Into::into)
    }
}

/// A test failure with a message.
pub fn fail<T>(message: impl Into<String>) -> TestResult<T> {
    Err(message.into().into())
}
