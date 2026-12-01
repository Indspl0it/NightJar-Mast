//! The `.qdb` container: a 64-byte header and one zlib stream.
//!
//! Header layout, as the modem uploads it and as the modem partition holds it:
//!
//! | Offset | Size | Content |
//! |---|---|---|
//! | 0 | 4 | magic `7F 51 44 42` (`\x7FQDB`) |
//! | 4 | 16 | image GUID, in the byte order of its text form |
//! | 20 | 44 | reserved (zero in every known file, not checked) |
//! | 64 | rest | zlib stream (RFC 1950) of the text table |

use std::fmt;

use flate2::{Decompress, FlushDecompress, Status};

use crate::qdb::error::QdbError;

/// The four bytes at the start of every message database file.
pub const QDB_MAGIC: [u8; 4] = [0x7F, b'Q', b'D', b'B'];

/// The length of the header in front of the zlib stream.
pub const QDB_HEADER_LEN: usize = 64;

/// The largest `.qdb` file the bridge reads (the device file is 7.8 MB).
pub const MAX_QDB_FILE_BYTES: usize = 64 * 1024 * 1024;

/// The largest text table the bridge inflates (the device table is 40 MB).
/// The index stores text offsets as `u32`, so this cap must stay below 4 GiB.
pub const MAX_QDB_TEXT_BYTES: usize = 256 * 1024 * 1024;

/// The output buffer grows by at least this much while it inflates.
const INFLATE_STEP: usize = 1024 * 1024;

/// The GUID of the modem image a message database belongs to.
///
/// The bytes are in the order of the text form, so
/// `8832e367-ca1d-7400-0bd0-3e2fc76d6172` starts with byte `0x88`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct QdbGuid(pub [u8; 16]);

impl QdbGuid {
    /// The two-byte selector that a `0x99` frame carries at offset 16 to name
    /// its database: the last two GUID bytes, in reverse order. For
    /// `8832e367-ca1d-7400-0bd0-3e2fc76d6172` it is `72 61`.
    pub fn selector(&self) -> [u8; 2] {
        let [.., second_last, last] = self.0;
        [last, second_last]
    }

    /// Parses the text form `xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx`
    /// (hex digits in upper or lower case, surrounding white space allowed).
    pub fn parse(text: &str) -> Result<Self, QdbError> {
        let text = text.trim();
        if text.len() != 36 {
            return Err(QdbError::BadGuid("length is not 36"));
        }
        let mut digits = [0u8; 32];
        let mut count = 0usize;
        for (position, byte) in text.bytes().enumerate() {
            if matches!(position, 8 | 13 | 18 | 23) {
                if byte != b'-' {
                    return Err(QdbError::BadGuid("dash missing"));
                }
                continue;
            }
            let value = hex_value(byte).ok_or(QdbError::BadGuid("not a hex digit"))?;
            let slot = digits
                .get_mut(count)
                .ok_or(QdbError::BadGuid("too many digits"))?;
            *slot = value;
            count = count
                .checked_add(1)
                .ok_or(QdbError::BadGuid("too many digits"))?;
        }
        if count != 32 {
            return Err(QdbError::BadGuid("digit count is not 32"));
        }
        let mut bytes = [0u8; 16];
        let (pairs, _) = digits.as_chunks::<2>();
        for (out, &[high, low]) in bytes.iter_mut().zip(pairs) {
            // `high` and `low` are both below 16, so this cannot overflow.
            *out = high.wrapping_mul(16).wrapping_add(low);
        }
        Ok(Self(bytes))
    }
}

impl fmt::Display for QdbGuid {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        for (position, byte) in self.0.iter().enumerate() {
            if matches!(position, 4 | 6 | 8 | 10) {
                f.write_str("-")?;
            }
            write!(f, "{byte:02x}")?;
        }
        Ok(())
    }
}

/// The value of one ASCII hex digit.
fn hex_value(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => byte.checked_sub(b'0'),
        b'a'..=b'f' => byte.checked_sub(b'a').and_then(|v| v.checked_add(10)),
        b'A'..=b'F' => byte.checked_sub(b'A').and_then(|v| v.checked_add(10)),
        _ => None,
    }
}

/// A decoded message database: the image GUID and the inflated text table.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct QdbContainer {
    /// The image GUID from the header.
    pub guid: QdbGuid,
    /// The inflated text table, exactly as the zlib stream holds it.
    pub text: Vec<u8>,
}

/// Checks the header of a `.qdb` file and inflates its text table.
///
/// The file must not be larger than [`MAX_QDB_FILE_BYTES`] and the table must
/// not be larger than [`MAX_QDB_TEXT_BYTES`]. A zlib stream that ends early
/// is an error, so a cut file never gives a partial table. Bytes after the
/// end of the zlib stream are ignored.
pub fn decode_container(bytes: &[u8]) -> Result<QdbContainer, QdbError> {
    if bytes.len() > MAX_QDB_FILE_BYTES {
        return Err(QdbError::TooLarge {
            what: "message database file",
            limit: MAX_QDB_FILE_BYTES,
        });
    }
    let magic = bytes.get(0..4).ok_or(QdbError::Truncated {
        what: "message database header",
    })?;
    if magic != QDB_MAGIC {
        return Err(QdbError::BadMagic);
    }
    let guid: [u8; 16] = bytes
        .get(4..20)
        .and_then(|slice| slice.try_into().ok())
        .ok_or(QdbError::Truncated {
            what: "message database header",
        })?;
    let stream = bytes
        .get(QDB_HEADER_LEN..)
        .filter(|stream| !stream.is_empty())
        .ok_or(QdbError::Truncated {
            what: "message database stream",
        })?;
    let text = inflate_bounded(stream, MAX_QDB_TEXT_BYTES)?;
    Ok(QdbContainer {
        guid: QdbGuid(guid),
        text,
    })
}

/// Inflates one zlib stream into at most `limit` bytes.
///
/// Returns an error if the stream is corrupt, ends before its end marker, or
/// inflates to more than `limit` bytes.
pub(crate) fn inflate_bounded(stream: &[u8], limit: usize) -> Result<Vec<u8>, QdbError> {
    let mut inflater = Decompress::new(true);
    // One byte of room above the limit lets a table of exactly `limit`
    // bytes reach its end marker. One byte more than that is an error.
    let hard = limit.saturating_add(1);
    // The device table inflates about 5 times, so start near that size.
    let first = stream.len().saturating_mul(6).max(INFLATE_STEP).min(hard);
    let mut out: Vec<u8> = Vec::new();
    out.try_reserve_exact(first)
        .map_err(|_| QdbError::TooLarge {
            what: "message database text",
            limit,
        })?;
    loop {
        if out.len() == out.capacity() {
            let room = hard.saturating_sub(out.len());
            if room == 0 {
                return Err(QdbError::TooLarge {
                    what: "message database text",
                    limit,
                });
            }
            let step = out.len().max(INFLATE_STEP).min(room);
            out.try_reserve_exact(step)
                .map_err(|_| QdbError::TooLarge {
                    what: "message database text",
                    limit,
                })?;
        }
        let consumed = usize::try_from(inflater.total_in()).map_err(|_| QdbError::Truncated {
            what: "message database stream",
        })?;
        let input = stream.get(consumed..).ok_or(QdbError::Truncated {
            what: "message database stream",
        })?;
        let in_before = inflater.total_in();
        let out_before = inflater.total_out();
        let status = inflater
            .decompress_vec(input, &mut out, FlushDecompress::None)
            .map_err(|error| QdbError::Inflate(error.to_string()))?;
        if out.len() > limit {
            return Err(QdbError::TooLarge {
                what: "message database text",
                limit,
            });
        }
        match status {
            Status::StreamEnd => return Ok(out),
            Status::Ok | Status::BufError => {
                let progress =
                    inflater.total_in() != in_before || inflater.total_out() != out_before;
                // No progress with free output space means the input ran out
                // before the end of the stream.
                if !progress && out.len() < out.capacity() {
                    return Err(QdbError::Truncated {
                        what: "message database stream",
                    });
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn guid_text_round_trips() {
        let text = "8832e367-ca1d-7400-0bd0-3e2fc76d6172";
        let guid = QdbGuid::parse(text).unwrap();
        assert_eq!(guid.0[0], 0x88);
        assert_eq!(guid.0[15], 0x72);
        assert_eq!(guid.to_string(), text);
        assert_eq!(
            QdbGuid::parse(" 8832E367-CA1D-7400-0BD0-3E2FC76D6172\n").unwrap(),
            guid
        );
    }

    #[test]
    fn selector_is_the_last_two_guid_bytes_reversed() {
        let main = QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d6172").unwrap();
        assert_eq!(main.selector(), [0x72, 0x61]);
        let oem = QdbGuid::parse("45a17203-b31e-55e2-bd71-c37dfaea651f").unwrap();
        assert_eq!(oem.selector(), [0x1f, 0x65]);
    }

    #[test]
    fn guid_rejects_bad_text() {
        assert!(QdbGuid::parse("").is_err());
        assert!(QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d617").is_err());
        assert!(QdbGuid::parse("8832e367xca1d-7400-0bd0-3e2fc76d6172").is_err());
        assert!(QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d617g").is_err());
        assert!(QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d61723").is_err());
    }

    #[test]
    fn header_checks_reject_short_and_foreign_files() {
        assert!(matches!(
            decode_container(&[]),
            Err(QdbError::Truncated { .. })
        ));
        assert!(matches!(
            decode_container(b"PK\x03\x04"),
            Err(QdbError::BadMagic)
        ));
        let mut header_only = vec![0u8; QDB_HEADER_LEN];
        header_only[..4].copy_from_slice(&QDB_MAGIC);
        assert!(matches!(
            decode_container(&header_only),
            Err(QdbError::Truncated { .. })
        ));
    }

    fn zlib(data: &[u8]) -> Vec<u8> {
        use std::io::Write;
        let mut encoder =
            flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::default());
        encoder.write_all(data).unwrap();
        encoder.finish().unwrap()
    }

    #[test]
    fn inflate_stops_at_the_limit() {
        let data = vec![b'a'; 10_000];
        let stream = zlib(&data);
        assert_eq!(inflate_bounded(&stream, 10_000).unwrap(), data);
        assert!(matches!(
            inflate_bounded(&stream, 9_999),
            Err(QdbError::TooLarge { .. })
        ));
        assert!(matches!(
            inflate_bounded(&stream, 0),
            Err(QdbError::TooLarge { .. })
        ));
    }

    #[test]
    fn inflate_grows_past_the_first_buffer() {
        // Highly compressible: the output is far above six times the input
        // and above the first buffer step.
        let data = vec![b'z'; 3 * INFLATE_STEP];
        let stream = zlib(&data);
        assert_eq!(inflate_bounded(&stream, MAX_QDB_TEXT_BYTES).unwrap(), data);
    }

    #[test]
    fn bytes_after_the_stream_are_ignored() {
        let mut stream = zlib(b"1:a:b:2:f.c:x\n");
        stream.extend_from_slice(b"trailing bytes");
        assert_eq!(inflate_bounded(&stream, 1024).unwrap(), b"1:a:b:2:f.c:x\n");
    }

    #[test]
    fn cut_stream_is_truncated_not_partial() {
        let stream = zlib(&vec![b'q'; 50_000]);
        let cut = &stream[..stream.len() / 2];
        assert!(inflate_bounded(cut, MAX_QDB_TEXT_BYTES).is_err());
    }

    #[test]
    fn empty_table_is_valid() {
        let mut file = QDB_MAGIC.to_vec();
        file.extend_from_slice(&[0x11; 16]);
        file.resize(QDB_HEADER_LEN, 0);
        file.extend_from_slice(&zlib(b""));
        let container = decode_container(&file).unwrap();
        assert!(container.text.is_empty());
        assert_eq!(container.guid, QdbGuid([0x11; 16]));
    }

    #[test]
    fn oversize_file_is_rejected_before_inflate() {
        let mut file = QDB_MAGIC.to_vec();
        file.resize(MAX_QDB_FILE_BYTES + 1, 0);
        assert!(matches!(
            decode_container(&file),
            Err(QdbError::TooLarge { .. })
        ));
    }

    #[test]
    fn inflate_rejects_garbage_stream() {
        assert!(inflate_bounded(&[0x78, 0xDA, 0xFF, 0xFF, 0xFF], 1024).is_err());
        assert!(inflate_bounded(&[], 1024).is_err());
    }
}
