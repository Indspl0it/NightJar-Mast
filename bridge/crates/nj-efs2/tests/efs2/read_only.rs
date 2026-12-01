//! The plain request path is read-only: no write, unlink or other changing message passes.

use nj_efs2::Efs2Path;
use nj_efs2::wire::{self, Op, ReadOnlyRefusal};

use crate::fake::UE_USAGE;

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn efs2(code: u16, payload: &[u8]) -> Vec<u8> {
    let [lo, hi] = code.to_le_bytes();
    let mut out = vec![0x4B, 0x13, lo, hi];
    out.extend_from_slice(payload);
    out
}

#[test]
fn every_encoder_output_passes_the_read_only_check() -> TestResult {
    let path = Efs2Path::parse(UE_USAGE)?;
    // Same order as `Op::ALL`, which is opcode order: CLOSE (0x03) comes before READ (0x04).
    let frames = [
        wire::encode_hello(),
        wire::encode_open_read_only(&path),
        wire::encode_close(3),
        wire::encode_read(3, 256, 0),
        wire::encode_opendir(&path),
        wire::encode_readdir(7, 1),
        wire::encode_closedir(7),
        wire::encode_stat(&path),
    ];
    let ops: Vec<Op> = frames
        .iter()
        .map(|f| wire::check_read_only(f))
        .collect::<Result<_, _>>()?;
    assert_eq!(ops, Op::ALL.to_vec());
    Ok(())
}

#[test]
fn write_unlink_and_every_other_opcode_are_refused() {
    let read_side: Vec<u16> = Op::ALL.iter().map(|op| op.code()).collect();
    // WRITE 0x05, UNLINK 0x08, MKDIR, RMDIR, RENAME, CHMOD and the rest of the u16 range.
    for code in 0..=u16::MAX {
        if read_side.contains(&code) {
            continue;
        }
        assert_eq!(
            wire::check_read_only(&efs2(code, &[0; 16])),
            Err(ReadOnlyRefusal::Opcode(code)),
            "opcode {code:#06x}"
        );
    }
}

#[test]
fn open_with_any_write_flag_is_refused() {
    // O_WRONLY, O_RDWR, O_CREAT, O_EXCL, O_TRUNC, O_APPEND, and combinations.
    for flag in [0x1i32, 0x2, 0x40, 0x80, 0x200, 0x400, 0x241, -1] {
        let mut payload = flag.to_le_bytes().to_vec();
        payload.extend_from_slice(&0i32.to_le_bytes());
        payload.extend_from_slice(b"/nv/item_files/x\0");
        assert_eq!(
            wire::check_read_only(&efs2(0x02, &payload)),
            Err(ReadOnlyRefusal::OpenFlag(flag)),
            "flag {flag:#x}"
        );
    }
}

#[test]
fn open_too_short_to_hold_a_flag_is_refused() {
    for len in 0..4 {
        let payload = vec![0u8; len];
        assert_eq!(
            wire::check_read_only(&efs2(0x02, &payload)),
            Err(ReadOnlyRefusal::OpenTooShort)
        );
    }
}

#[test]
fn requests_that_are_not_efs2_are_refused() {
    let requests: [&[u8]; 6] = [
        &[],
        &[0x4B],
        &[0x4B, 0x13, 0x00],
        &[0x4B, 0x12, 0x00, 0x00],
        &[0x80, 0x13, 0x00, 0x00],
        &[0x29, 0x00, 0x00, 0x00],
    ];
    for request in requests {
        assert_eq!(
            wire::check_read_only(request),
            Err(ReadOnlyRefusal::NotEfs2),
            "{request:?}"
        );
    }
}
