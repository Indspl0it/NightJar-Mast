//! APK Signing Block reader for signature schemes v2, v3 and v3.1.
//!
//! The reader extracts only the SHA-256 digest of the first certificate of each signer. It does
//! not verify the signatures. The package manager verifies them when it installs the APK, and
//! only the system can write the installed APK under `/data/app`.
//!
//! Key rotation: the reader returns the current signer of every v2, v3 and v3.1 block and does
//! not read the proof-of-rotation lineage attribute. The caller requires every current signer
//! to equal the pin, so an APK whose key was rotated (in either direction) is rejected. v3.1
//! rotation stays fail-closed until the pin set holds both the old and the new certificate,
//! which needs a new bridge build. The suite APK key does not rotate.
//!
//! File layout (all integers little-endian):
//!
//! ```text
//! [ZIP entries][APK Signing Block][Central Directory][End of Central Directory]
//!
//! APK Signing Block:
//!   u64 size            size of the block without this field
//!   pairs:              repeated { u64 len, u32 id, value[len - 4] }
//!   u64 size            same value as the first field
//!   "APK Sig Block 42"  16-byte magic
//! ```
//!
//! The v2, v3 and v3.1 values start with a u32-prefixed sequence of u32-prefixed signers. Each
//! signer starts with u32-prefixed signed data, which starts with a u32-prefixed sequence of
//! digests and then a u32-prefixed sequence of u32-prefixed DER certificates.
//!
//! Every length field is checked against the bytes that remain and against a hard cap before
//! the reader allocates or reads.

use std::io::{Read, Seek, SeekFrom};

use crate::digest::certificate_sha256;

/// Pair ID of the APK Signature Scheme v2 block.
pub const V2_BLOCK_ID: u32 = 0x7109_871a;
/// Pair ID of the APK Signature Scheme v3 block.
pub const V3_BLOCK_ID: u32 = 0xf053_68c0;
/// Pair ID of the APK Signature Scheme v3.1 block.
pub const V31_BLOCK_ID: u32 = 0x1b93_ad61;
/// Magic at the end of the APK Signing Block.
pub const SIGNING_BLOCK_MAGIC: [u8; 16] = *b"APK Sig Block 42";

/// Largest APK Signing Block the reader accepts (16 MiB).
pub const MAX_SIGNING_BLOCK_LEN: u64 = 0x0100_0000;
/// Largest number of ID-value pairs the reader accepts in one signing block.
pub const MAX_PAIRS: usize = 1024;
/// Largest number of signers the reader accepts in one scheme block.
pub const MAX_SIGNERS: usize = 16;

const EOCD_SIGNATURE: [u8; 4] = [0x50, 0x4b, 0x05, 0x06];
const EOCD_MIN_LEN: usize = 22;
const MAX_ZIP_COMMENT_LEN: usize = 0xffff;
/// `EOCD_MIN_LEN + MAX_ZIP_COMMENT_LEN`.
const MAX_EOCD_SEARCH_LEN: u64 = 0x1_0015;
const EOCD_CD_SIZE_OFFSET: usize = 12;
const EOCD_CD_OFFSET_OFFSET: usize = 16;
const EOCD_COMMENT_LEN_OFFSET: usize = 20;
const ZIP64_LOCATOR_SIGNATURE: [u8; 4] = [0x50, 0x4b, 0x06, 0x07];
const ZIP64_LOCATOR_LEN: u64 = 20;
/// The trailing u64 size and the 16-byte magic.
const FOOTER_LEN: u64 = 24;
/// The leading u64 size.
const HEADER_LEN: u64 = 8;
/// The u32 ID inside each pair.
const PAIR_ID_LEN: usize = 4;

/// Why the reader could not get the signer certificates of an APK.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ApkError {
    /// Reading the file failed.
    #[error("cannot read the APK file: {0:?}")]
    Io(std::io::ErrorKind),
    /// The file has no ZIP End of Central Directory record.
    #[error("the file is not a ZIP archive")]
    NoEndOfCentralDirectory,
    /// The file is a ZIP64 archive. APK signature schemes v2 and later do not allow ZIP64.
    #[error("ZIP64 archives are not accepted")]
    Zip64,
    /// The Central Directory offset and size do not end at the End of Central Directory record.
    #[error("the central directory position is not valid")]
    BadCentralDirectory,
    /// No APK Signing Block magic sits before the Central Directory.
    #[error("the APK has no signing block")]
    NoSigningBlock,
    /// The signing block size fields are out of range or do not agree.
    #[error("the signing block size is not valid")]
    BadSigningBlockSize,
    /// A length field points past the end of its buffer.
    #[error("a length field points past the end of its buffer")]
    Truncated,
    /// A limit on pairs or signers was exceeded.
    #[error("the signing block holds too many entries")]
    TooManyEntries,
    /// A scheme block holds no signer.
    #[error("a signature scheme block holds no signer")]
    NoSigner,
    /// A signer holds no certificate, or an empty one.
    #[error("a signer holds no certificate")]
    NoCertificate,
    /// The signing block holds no v2, v3 or v3.1 block (for example a v1-only APK).
    #[error("the APK has no v2 or v3 signature")]
    NoV2OrV3Signature,
    /// A scheme block value holds bytes after its signer sequence.
    #[error("a signature scheme block holds data after its signers")]
    TrailingData,
}

/// The APK signature scheme that named a certificate.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SignatureScheme {
    /// APK Signature Scheme v2.
    V2,
    /// APK Signature Scheme v3.
    V3,
    /// APK Signature Scheme v3.1.
    V31,
}

impl SignatureScheme {
    /// The scheme for a signing block pair ID, or `None` for other pairs.
    pub const fn from_block_id(id: u32) -> Option<Self> {
        match id {
            V2_BLOCK_ID => Some(Self::V2),
            V3_BLOCK_ID => Some(Self::V3),
            V31_BLOCK_ID => Some(Self::V31),
            _ => None,
        }
    }
}

/// The certificate digest of one signer.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SignerCertificate {
    /// The scheme block that held the signer.
    pub scheme: SignatureScheme,
    /// SHA-256 of the signer's first certificate (DER).
    pub sha256: [u8; 32],
}

/// A bounds-checked reader over a byte slice. Every read fails with [`ApkError::Truncated`]
/// instead of reading past the end.
struct ByteReader<'a> {
    rest: &'a [u8],
}

impl<'a> ByteReader<'a> {
    const fn new(bytes: &'a [u8]) -> Self {
        Self { rest: bytes }
    }

    const fn is_empty(&self) -> bool {
        self.rest.is_empty()
    }

    fn take(&mut self, len: usize) -> Result<&'a [u8], ApkError> {
        let (head, tail) = self.rest.split_at_checked(len).ok_or(ApkError::Truncated)?;
        self.rest = tail;
        Ok(head)
    }

    fn u32_le(&mut self) -> Result<u32, ApkError> {
        let bytes: [u8; 4] = self.take(4)?.try_into().map_err(|_| ApkError::Truncated)?;
        Ok(u32::from_le_bytes(bytes))
    }

    fn u64_le(&mut self) -> Result<u64, ApkError> {
        let bytes: [u8; 8] = self.take(8)?.try_into().map_err(|_| ApkError::Truncated)?;
        Ok(u64::from_le_bytes(bytes))
    }

    /// Reads a u32 length and then that many bytes, and returns a reader over those bytes.
    fn u32_prefixed(&mut self) -> Result<ByteReader<'a>, ApkError> {
        let len = usize::try_from(self.u32_le()?).map_err(|_| ApkError::Truncated)?;
        Ok(ByteReader::new(self.take(len)?))
    }

    const fn into_rest(self) -> &'a [u8] {
        self.rest
    }
}

fn le_u16_at(bytes: &[u8], offset: usize) -> Option<u16> {
    let end = offset.checked_add(2)?;
    let field: [u8; 2] = bytes.get(offset..end)?.try_into().ok()?;
    Some(u16::from_le_bytes(field))
}

fn le_u32_at(bytes: &[u8], offset: usize) -> Option<u32> {
    let end = offset.checked_add(4)?;
    let field: [u8; 4] = bytes.get(offset..end)?.try_into().ok()?;
    Some(u32::from_le_bytes(field))
}

/// Finds the ZIP End of Central Directory record in the last bytes of a file.
///
/// Returns the offset of the record inside `tail`. The search starts with an empty ZIP comment
/// and accepts the first record whose comment length field reaches exactly to the end of
/// `tail`, as the Android `apksig` library does.
pub fn find_end_of_central_directory(tail: &[u8]) -> Option<usize> {
    let last_start = tail.len().checked_sub(EOCD_MIN_LEN)?;
    for comment_len in 0..=MAX_ZIP_COMMENT_LEN {
        let Some(pos) = last_start.checked_sub(comment_len) else {
            break;
        };
        let Some(record) = tail.get(pos..) else {
            continue;
        };
        if record.get(..EOCD_SIGNATURE.len()) != Some(EOCD_SIGNATURE.as_slice()) {
            continue;
        }
        if le_u16_at(record, EOCD_COMMENT_LEN_OFFSET).map(usize::from) == Some(comment_len) {
            return Some(pos);
        }
    }
    None
}

fn io_error(err: &std::io::Error) -> ApkError {
    if err.kind() == std::io::ErrorKind::UnexpectedEof {
        ApkError::Truncated
    } else {
        ApkError::Io(err.kind())
    }
}

/// Reads `len` bytes at `offset`. Callers bound `len` before they call this.
fn read_at<R: Read + Seek>(reader: &mut R, offset: u64, len: u64) -> Result<Vec<u8>, ApkError> {
    let len = usize::try_from(len).map_err(|_| ApkError::Truncated)?;
    reader
        .seek(SeekFrom::Start(offset))
        .map_err(|e| io_error(&e))?;
    let mut buf = vec![0u8; len];
    reader.read_exact(&mut buf).map_err(|e| io_error(&e))?;
    Ok(buf)
}

/// Reads the APK Signing Block and returns its ID-value pair area (the bytes between the leading
/// size field and the trailing size field).
pub fn read_signing_block<R: Read + Seek>(reader: &mut R) -> Result<Vec<u8>, ApkError> {
    let file_len = reader.seek(SeekFrom::End(0)).map_err(|e| io_error(&e))?;
    let tail_len = file_len.min(MAX_EOCD_SEARCH_LEN);
    let tail_start = file_len
        .checked_sub(tail_len)
        .ok_or(ApkError::NoEndOfCentralDirectory)?;
    let tail = read_at(reader, tail_start, tail_len)?;
    let eocd_in_tail =
        find_end_of_central_directory(&tail).ok_or(ApkError::NoEndOfCentralDirectory)?;
    let eocd_offset = u64::try_from(eocd_in_tail)
        .ok()
        .and_then(|pos| tail_start.checked_add(pos))
        .ok_or(ApkError::NoEndOfCentralDirectory)?;

    if let Some(locator_offset) = eocd_offset.checked_sub(ZIP64_LOCATOR_LEN) {
        let signature = read_at(reader, locator_offset, 4)?;
        if signature == ZIP64_LOCATOR_SIGNATURE {
            return Err(ApkError::Zip64);
        }
    }

    let eocd = tail
        .get(eocd_in_tail..)
        .ok_or(ApkError::NoEndOfCentralDirectory)?;
    let cd_size = le_u32_at(eocd, EOCD_CD_SIZE_OFFSET).ok_or(ApkError::Truncated)?;
    let cd_offset = le_u32_at(eocd, EOCD_CD_OFFSET_OFFSET).ok_or(ApkError::Truncated)?;
    let cd_offset = u64::from(cd_offset);
    if cd_offset.checked_add(u64::from(cd_size)) != Some(eocd_offset) {
        return Err(ApkError::BadCentralDirectory);
    }

    let footer_start = cd_offset
        .checked_sub(FOOTER_LEN)
        .ok_or(ApkError::NoSigningBlock)?;
    let footer = read_at(reader, footer_start, FOOTER_LEN)?;
    let mut footer = ByteReader::new(&footer);
    let size = footer.u64_le()?;
    if footer.into_rest() != SIGNING_BLOCK_MAGIC {
        return Err(ApkError::NoSigningBlock);
    }
    if !(FOOTER_LEN..=MAX_SIGNING_BLOCK_LEN).contains(&size) {
        return Err(ApkError::BadSigningBlockSize);
    }
    let total = size
        .checked_add(HEADER_LEN)
        .ok_or(ApkError::BadSigningBlockSize)?;
    let block_start = cd_offset
        .checked_sub(total)
        .ok_or(ApkError::BadSigningBlockSize)?;
    let block = read_at(reader, block_start, total)?;
    let mut block = ByteReader::new(&block);
    if block.u64_le()? != size {
        return Err(ApkError::BadSigningBlockSize);
    }
    let pairs_len = size
        .checked_sub(FOOTER_LEN)
        .and_then(|len| usize::try_from(len).ok())
        .ok_or(ApkError::BadSigningBlockSize)?;
    Ok(block.take(pairs_len)?.to_vec())
}

/// Splits the pair area of a signing block into `(id, value)` pairs.
pub fn signing_block_pairs(pairs: &[u8]) -> Result<Vec<(u32, &[u8])>, ApkError> {
    let mut reader = ByteReader::new(pairs);
    let mut out = Vec::new();
    while !reader.is_empty() {
        if out.len() >= MAX_PAIRS {
            return Err(ApkError::TooManyEntries);
        }
        let len = usize::try_from(reader.u64_le()?).map_err(|_| ApkError::Truncated)?;
        let value_len = len.checked_sub(PAIR_ID_LEN).ok_or(ApkError::Truncated)?;
        let mut entry = ByteReader::new(reader.take(len)?);
        let id = entry.u32_le()?;
        let value = entry.take(value_len)?;
        out.push((id, value));
    }
    Ok(out)
}

/// Returns the first-certificate digest of every signer in one v2, v3 or v3.1 block value.
///
/// The three schemes share the leading layout that this function reads: signers, signed data,
/// digests, certificates.
pub fn scheme_signer_certificates(
    scheme: SignatureScheme,
    value: &[u8],
) -> Result<Vec<SignerCertificate>, ApkError> {
    let mut outer = ByteReader::new(value);
    let mut signers = outer.u32_prefixed()?;
    if !outer.is_empty() {
        return Err(ApkError::TrailingData);
    }
    let mut out = Vec::new();
    while !signers.is_empty() {
        if out.len() >= MAX_SIGNERS {
            return Err(ApkError::TooManyEntries);
        }
        let mut signer = signers.u32_prefixed()?;
        let mut signed_data = signer.u32_prefixed()?;
        let _digests = signed_data.u32_prefixed()?;
        let mut certificates = signed_data.u32_prefixed()?;
        if certificates.is_empty() {
            return Err(ApkError::NoCertificate);
        }
        let first = certificates.u32_prefixed()?.into_rest();
        if first.is_empty() {
            return Err(ApkError::NoCertificate);
        }
        out.push(SignerCertificate {
            scheme,
            sha256: certificate_sha256(first),
        });
    }
    if out.is_empty() {
        return Err(ApkError::NoSigner);
    }
    Ok(out)
}

/// Reads an APK and returns the certificate digest of every signer in its v2, v3 and v3.1
/// blocks. Fails if the APK has none of these blocks.
pub fn apk_signer_certificates<R: Read + Seek>(
    reader: &mut R,
) -> Result<Vec<SignerCertificate>, ApkError> {
    let pairs = read_signing_block(reader)?;
    let mut out = Vec::new();
    for (id, value) in signing_block_pairs(&pairs)? {
        if let Some(scheme) = SignatureScheme::from_block_id(id) {
            out.extend(scheme_signer_certificates(scheme, value)?);
        }
    }
    if out.is_empty() {
        return Err(ApkError::NoV2OrV3Signature);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::{ApkError, ByteReader, find_end_of_central_directory};

    #[test]
    fn byte_reader_refuses_to_read_past_the_end() {
        let mut reader = ByteReader::new(&[1, 0, 0]);
        assert_eq!(reader.u32_le(), Err(ApkError::Truncated));
    }

    #[test]
    fn prefixed_length_larger_than_the_buffer_is_truncated() {
        let mut reader = ByteReader::new(&[0xff, 0xff, 0xff, 0xff, 0x00]);
        assert!(matches!(reader.u32_prefixed(), Err(ApkError::Truncated)));
    }

    #[test]
    fn eocd_without_comment_is_found_at_the_end() {
        let mut tail = vec![0u8; 10];
        tail.extend_from_slice(&[0x50, 0x4b, 0x05, 0x06]);
        tail.extend_from_slice(&[0u8; 18]);
        assert_eq!(find_end_of_central_directory(&tail), Some(10));
    }

    #[test]
    fn eocd_search_on_short_input_returns_none() {
        assert_eq!(
            find_end_of_central_directory(&[0x50, 0x4b, 0x05, 0x06]),
            None
        );
    }
}
