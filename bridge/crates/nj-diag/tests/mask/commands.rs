//! Mask command layouts and their limits.

use nj_core::BridgeError;
use nj_diag::mask::command::{Classified, EventMask, LogMask, MaskCommand, MsgRangeMask, classify};

use crate::fake_modem::{TestResult, event_set, log_set, msg_set};

#[test]
fn every_command_encodes_and_classifies_back() -> TestResult {
    let commands = [
        MaskCommand::LogDisableAll,
        MaskCommand::LogSet(LogMask::new(5, 10, vec![0xFF, 0x03])?),
        MaskCommand::LogSet(LogMask::new(0, 0, Vec::new())?),
        MaskCommand::MsgSetRange(MsgRangeMask::new(9500, 9502, vec![1, 2, 0xFFFF_FFFF])?),
        MaskCommand::MsgSetAll { mask: 0x1F },
        MaskCommand::EventReportControl { enable: true },
        MaskCommand::EventReportControl { enable: false },
        MaskCommand::EventSet(EventMask::new(9, vec![0xFF, 0x01])?),
    ];
    for cmd in commands {
        let raw = cmd.encode();
        assert_eq!(classify(&raw)?, Classified::Command(cmd.clone()), "{cmd:?}");
    }
    Ok(())
}

#[test]
fn encoded_layouts_match_the_reference_bytes() -> TestResult {
    assert_eq!(
        MaskCommand::LogDisableAll.encode(),
        vec![0x73, 0, 0, 0, 0, 0, 0, 0]
    );
    let log = LogMask::new(1, 12, vec![0xAB, 0x0C])?;
    assert_eq!(
        MaskCommand::LogSet(log).encode(),
        log_set(1, 12, &[0xAB, 0x0C])
    );
    let msg = MsgRangeMask::new(3000, 3001, vec![7, 8])?;
    assert_eq!(
        MaskCommand::MsgSetRange(msg).encode(),
        msg_set(3000, &[7, 8])
    );
    let event = EventMask::new(12, vec![0x01, 0x08])?;
    assert_eq!(
        MaskCommand::EventSet(event).encode(),
        event_set(12, &[0x01, 0x08])
    );
    assert_eq!(
        MaskCommand::MsgSetAll { mask: 0x0102_0304 }.encode(),
        vec![0x7D, 0x05, 0, 0, 0x04, 0x03, 0x02, 0x01]
    );
    assert_eq!(
        MaskCommand::EventReportControl { enable: true }.encode(),
        vec![0x60, 0x01]
    );
    Ok(())
}

#[test]
fn read_only_queries_are_classified_read_only() -> TestResult {
    let read_only: [&[u8]; 10] = [
        &[0x00],
        &[0x1C],
        &[0x1D],
        &[0x7C],
        &[0x81, 0, 0, 0],
        &[0x73, 0, 0, 0, 1, 0, 0, 0],
        &[0x73, 0, 0, 0, 4, 0, 0, 0, 1, 0, 0, 0],
        &[0x7D, 0x01],
        &[0x7D, 0x02, 0, 0, 0, 0],
        &[0x7D, 0x03, 0, 0, 2, 0],
    ];
    for frame in read_only {
        assert_eq!(classify(frame)?, Classified::ReadOnly, "{frame:02X?}");
    }
    Ok(())
}

#[test]
fn other_frames_are_not_mask_commands() -> TestResult {
    let other: [&[u8]; 4] = [
        &[0x4B, 0x13, 0x00, 0x00],
        &[0x0C],
        &[0x73, 0, 0, 0, 9, 0, 0, 0],
        &[0x7D, 0x09],
    ];
    for frame in other {
        assert_eq!(classify(frame)?, Classified::NotMask, "{frame:02X?}");
    }
    Ok(())
}

#[test]
fn broken_mask_commands_are_errors_not_skips() {
    let mut log_extra = log_set(1, 8, &[0xFF]);
    log_extra.push(0);
    let mut too_many_items = vec![0x73, 0, 0, 0, 3, 0, 0, 0, 1, 0, 0, 0];
    too_many_items.extend_from_slice(&4097_u32.to_le_bytes());
    let broken: Vec<Vec<u8>> = vec![
        Vec::new(),
        vec![0x60],
        vec![0x60, 0x01, 0x00],
        vec![0x73, 0, 0],
        vec![0x73, 0, 0, 0, 0, 0, 0, 0, 0],
        log_extra,
        too_many_items,
        // Equipment id 16 does not exist.
        log_set(16, 0, &[]),
        // First SSID after the last SSID.
        vec![0x7D, 0x04, 0x02, 0x00, 0x01, 0x00, 0x00, 0x00],
        vec![0x7D, 0x05, 0x00, 0x00, 0x01],
        vec![0x82, 0, 0, 0, 0x10, 0x00, 0xFF],
    ];
    for frame in broken {
        assert!(classify(&frame).is_err(), "{frame:02X?}");
    }
}

#[test]
fn mask_constructors_check_their_lengths() {
    assert!(LogMask::new(16, 0, Vec::new()).is_err());
    assert!(LogMask::new(1, 9, vec![0xFF]).is_err());
    assert!(LogMask::new(1, 4097, vec![0; 513]).is_err());
    assert!(LogMask::new(15, 4096, vec![0; 512]).is_ok());
    assert!(MsgRangeMask::new(2, 1, Vec::new()).is_err());
    assert!(MsgRangeMask::new(1, 2, vec![0]).is_err());
    // 65536 masks do not fit in one frame.
    assert!(matches!(
        MsgRangeMask::new(0, u16::MAX, vec![0; 65_536]),
        Err(BridgeError::TooLong { .. })
    ));
    assert!(EventMask::new(9, vec![0xFF]).is_err());
    assert!(EventMask::new(0, Vec::new()).is_ok());
}
