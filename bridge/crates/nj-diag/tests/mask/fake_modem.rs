//! Helpers that build DIAG mask requests and mask files byte by byte, not with the crate's
//! encoders, so a layout mistake in the crate shows up as a failed test.

// Each test file uses a different part of this module.
#![allow(dead_code)]

use std::path::PathBuf;

pub type TestResult = Result<(), Box<dyn std::error::Error>>;

/// A fresh test directory under the Cargo test temporary directory.
pub fn test_dir(name: &str) -> Result<PathBuf, Box<dyn std::error::Error>> {
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR"))
        .join("nj-diag-mask")
        .join(format!("{name}-{}", std::process::id()));
    if dir.exists() {
        std::fs::remove_dir_all(&dir)?;
    }
    std::fs::create_dir_all(&dir)?;
    Ok(dir)
}

/// The test mask file built by the reference tool.
pub const NJ_FULL_CFG: &[u8] = include_bytes!("golden/nj_full.cfg");

/// Encodes raw requests as a mask file.
pub fn mask_file(frames: &[Vec<u8>]) -> Vec<u8> {
    let mut out = Vec::new();
    for frame in frames {
        nj_hdlc::encode_into(frame, &mut out);
    }
    out
}

/// A log set-mask request.
pub fn log_set(equip: u32, items: u32, mask: &[u8]) -> Vec<u8> {
    let mut out = vec![0x73, 0, 0, 0, 3, 0, 0, 0];
    out.extend_from_slice(&equip.to_le_bytes());
    out.extend_from_slice(&items.to_le_bytes());
    out.extend_from_slice(mask);
    out
}

/// A message set-range request.
pub fn msg_set(first: u16, masks: &[u32]) -> Vec<u8> {
    let last = first.saturating_add(masks.len() as u16).saturating_sub(1);
    let mut out = vec![0x7D, 0x04];
    out.extend_from_slice(&first.to_le_bytes());
    out.extend_from_slice(&last.to_le_bytes());
    out.extend_from_slice(&[0, 0]);
    for m in masks {
        out.extend_from_slice(&m.to_le_bytes());
    }
    out
}

/// An event set-mask request.
pub fn event_set(bits: u16, mask: &[u8]) -> Vec<u8> {
    let mut out = vec![0x82, 0, 0, 0];
    out.extend_from_slice(&bits.to_le_bytes());
    out.extend_from_slice(mask);
    out
}

/// A small `minimal`-style mask file: one message range.
pub fn small_minimal_file() -> Vec<u8> {
    mask_file(&[msg_set(5, &[0x01])])
}
