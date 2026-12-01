//! Mask file parsing: every CRC validates, the file encodes back to the same bytes, and a
//! damaged file is refused as a whole.

use nj_diag::mask::file::{MAX_MASK_FILE_FRAMES, MAX_MASK_FILE_LEN};
use nj_diag::mask::{MaskError, MaskFile};

use crate::fake_modem::{NJ_FULL_CFG, TestResult, mask_file};

/// Frames in the reference mask file (the device mask plus the frames the reference tool
/// adds).
const NJ_FULL_FRAMES: usize = 86;

#[test]
fn reference_mask_file_every_crc_validates() -> TestResult {
    let file = MaskFile::parse(NJ_FULL_CFG)?;
    assert_eq!(file.frames().len(), NJ_FULL_FRAMES);
    assert!(file.frames().iter().all(|f| !f.is_empty()));
    Ok(())
}

#[test]
fn reference_mask_file_encodes_back_to_the_same_bytes() -> TestResult {
    let file = MaskFile::parse(NJ_FULL_CFG)?;
    assert_eq!(file.to_bytes(), NJ_FULL_CFG);
    Ok(())
}

#[test]
fn reference_mask_file_first_and_last_frames() -> TestResult {
    let file = MaskFile::parse(NJ_FULL_CFG)?;
    assert_eq!(file.frames().first(), Some(&vec![0x1D]));
    let last = file.frames().last().ok_or("no last frame")?;
    // Set-message-mask for SSIDs 9500..=9520: 7D 04 <start> <end> <0>, then 21 masks.
    assert_eq!(last.len(), 8 + 21 * 4);
    assert_eq!(
        &last[..8],
        &[0x7D, 0x04, 0x1C, 0x25, 0x30, 0x25, 0x00, 0x00]
    );
    Ok(())
}

#[test]
fn bad_crc_refuses_the_whole_file() {
    let mut damaged = NJ_FULL_CFG.to_vec();
    // Byte 1 is the first CRC byte of the first frame (1D 1C 3B 7E).
    damaged[1] ^= 0x01;
    match MaskFile::parse(&damaged) {
        Err(MaskError::BadFrames {
            dropped,
            crc_errors,
        }) => {
            assert_eq!(dropped, 1);
            assert_eq!(crc_errors, 1);
        }
        other => panic!("expected BadFrames, got {other:?}"),
    }
}

#[test]
fn file_that_ends_inside_a_frame_is_refused() {
    let mut cut = NJ_FULL_CFG.to_vec();
    cut.truncate(cut.len().saturating_sub(1));
    assert!(matches!(
        MaskFile::parse(&cut),
        Err(MaskError::Unterminated { .. })
    ));
}

#[test]
fn empty_file_is_refused() {
    assert!(matches!(MaskFile::parse(&[]), Err(MaskError::EmptyFile)));
    // Flags alone are idle fill, not frames.
    assert!(matches!(
        MaskFile::parse(&[0x7E, 0x7E]),
        Err(MaskError::EmptyFile)
    ));
}

#[test]
fn file_over_the_length_limit_is_refused_before_decoding() {
    let big = vec![0x7E; MAX_MASK_FILE_LEN.saturating_add(1)];
    assert!(matches!(
        MaskFile::parse(&big),
        Err(MaskError::FileTooLong { .. })
    ));
}

#[test]
fn file_over_the_frame_limit_is_refused() {
    let frames = vec![vec![0x1D]; MAX_MASK_FILE_FRAMES.saturating_add(1)];
    assert!(matches!(
        MaskFile::parse(&mask_file(&frames)),
        Err(MaskError::TooManyFrames { .. })
    ));
}

#[test]
fn escaped_bytes_are_unescaped() -> TestResult {
    let frames = vec![vec![0x7D, 0x7E, 0x01]];
    let file = MaskFile::parse(&mask_file(&frames))?;
    assert_eq!(file.frames(), frames.as_slice());
    Ok(())
}
