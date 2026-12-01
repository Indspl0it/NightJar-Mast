//! Frame builders and the record text form that the golden files use.

use nj_core::Record;

/// The result type of the tests.
pub type TestResult = Result<(), Box<dyn std::error::Error>>;

/// Builds a `0x9E` frame with a ciphertext of `ciphertext_len` bytes and a matching `len`.
pub fn frame(sub_id: u32, seq: u64, log_code: u16, ts: u64, ciphertext_len: usize) -> Vec<u8> {
    let len = u16::try_from(ciphertext_len.saturating_add(12)).unwrap_or(u16::MAX);
    let mut bytes = vec![0x9E, 0x01, 0xC7, 0x00];
    bytes.extend_from_slice(&sub_id.to_le_bytes());
    bytes.extend_from_slice(&[0x01, 0x02, 0x00, 0x00]);
    bytes.extend_from_slice(&seq.to_le_bytes());
    bytes.extend_from_slice(&len.to_le_bytes());
    bytes.extend_from_slice(&log_code.to_le_bytes());
    bytes.extend_from_slice(&ts.to_le_bytes());
    bytes.extend(
        (0..ciphertext_len).map(|i| u8::try_from(i.checked_rem(251).unwrap_or(0)).unwrap_or(0)),
    );
    bytes
}

/// Overwrites the `len` field of a frame.
pub fn set_len(frame: &mut [u8], len: u16) {
    for (slot, byte) in frame.iter_mut().skip(20).zip(len.to_le_bytes()) {
        *slot = byte;
    }
}

/// The golden text form of one record, or `None` for another record kind.
pub fn line(record: &Record) -> Option<String> {
    match record {
        Record::Meta(meta) => Some(format!(
            "meta sub={} seq={} len={} code=0x{:04x} ts={} reserved={}",
            meta.sub_id,
            meta.seq,
            meta.len,
            meta.log_code,
            meta.time.modem_ts.unwrap_or_default(),
            hex(&meta.reserved)
        )),
        Record::MetaGap(gap) => Some(format!(
            "gap sub={} from={} to={}",
            gap.sub_id, gap.from, gap.to
        )),
        _ => None,
    }
}

/// Lower case hexadecimal text.
pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Parses lower case or upper case hexadecimal text.
pub fn unhex(text: &str) -> Option<Vec<u8>> {
    let (pairs, rest) = text.as_bytes().as_chunks::<2>();
    if !rest.is_empty() {
        return None;
    }
    pairs
        .iter()
        .map(|[high, low]| {
            let text = std::str::from_utf8(&[*high, *low]).ok()?.to_owned();
            u8::from_str_radix(&text, 16).ok()
        })
        .collect()
}
