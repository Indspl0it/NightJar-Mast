//! Mask sets: names and the allow-list check of each frame.

use nj_diag::mask::command::MaskCommand;
use nj_diag::mask::{MaskError, MaskFile, MaskSet, MaskSetName};

use crate::fake_modem::{NJ_FULL_CFG, TestResult, event_set, log_set, mask_file, msg_set};

#[test]
fn set_names_are_the_profile_names() {
    assert_eq!(MaskSetName::Minimal.as_str(), "minimal");
    assert_eq!(MaskSetName::Standard.as_str(), "standard");
    assert_eq!(MaskSetName::Research.as_str(), "research");
    for name in MaskSetName::ALL {
        assert_eq!(MaskSetName::from_name(name.as_str()), Some(name));
        assert_eq!(name.to_string(), name.as_str());
    }
}

#[test]
fn unknown_or_old_set_names_are_refused() {
    for name in [
        "",
        "baseline",
        "extended",
        "capture",
        "Standard",
        " standard",
    ] {
        assert_eq!(MaskSetName::from_name(name), None, "{name:?}");
    }
}

#[test]
fn reference_file_keeps_only_mask_commands() -> TestResult {
    let set = MaskSet::from_mask_file(MaskSetName::Research, NJ_FULL_CFG)?;
    assert_eq!(set.name(), MaskSetName::Research);
    // 7D 05 (1), 7D 04 (51), 73 disable (1), 73 set (6), 60 (2), 82 (1), Mtrace client table (1).
    assert_eq!(set.entries().len(), 63);
    // Time stamp, version, build id and DIAG version.
    assert_eq!(set.skipped_read_only(), 4);
    // No frame writes the IMEI, so the check refuses none.
    assert_eq!(set.skipped_not_allowed(), 0);
    // 17 subsystem commands outside the Mtrace client table, 0x0C and 0x63 are not mask
    // commands.
    assert_eq!(set.skipped_not_mask(), 19);

    let count =
        |f: fn(&MaskCommand) -> bool| set.entries().iter().filter(|e| f(e.command())).count();
    assert_eq!(count(|c| matches!(c, MaskCommand::MsgSetRange(_))), 51);
    assert_eq!(count(|c| matches!(c, MaskCommand::MsgSetAll { .. })), 1);
    assert_eq!(count(|c| matches!(c, MaskCommand::LogSet(_))), 6);
    assert_eq!(count(|c| matches!(c, MaskCommand::LogDisableAll)), 1);
    assert_eq!(
        count(|c| matches!(c, MaskCommand::EventReportControl { .. })),
        2
    );
    assert_eq!(count(|c| matches!(c, MaskCommand::EventSet(_))), 1);
    assert_eq!(count(|c| matches!(c, MaskCommand::MtraceClients(_))), 1);
    Ok(())
}

#[test]
fn every_entry_is_the_unescaped_frame_in_file_order() -> TestResult {
    let file = MaskFile::parse(NJ_FULL_CFG)?;
    let set = MaskSet::from_file(MaskSetName::Standard, &file)?;
    let mask_frames: Vec<&Vec<u8>> = file
        .frames()
        .iter()
        .filter(|f| {
            matches!(f.first(), Some(0x73 | 0x7D | 0x60 | 0x82))
                || f.starts_with(&[0x4B, 0x44, 0x01, 0x90])
        })
        .collect();
    let raws: Vec<&[u8]> = set.entries().iter().map(|e| e.raw()).collect();
    assert_eq!(raws.len(), mask_frames.len());
    for (raw, frame) in raws.iter().zip(&mask_frames) {
        assert_eq!(raw, &frame.as_slice());
    }
    Ok(())
}

#[test]
fn set_message_mask_frames_have_the_documented_layout() -> TestResult {
    let set = MaskSet::from_mask_file(MaskSetName::Standard, NJ_FULL_CFG)?;
    for entry in set.entries() {
        if let MaskCommand::MsgSetRange(m) = entry.command() {
            let raw = entry.raw();
            assert_eq!(&raw[..2], &[0x7D, 0x04]);
            assert_eq!(u16::from_le_bytes([raw[2], raw[3]]), m.first());
            assert_eq!(u16::from_le_bytes([raw[4], raw[5]]), m.last());
            assert_eq!(&raw[6..8], &[0, 0]);
            let n = usize::from(m.last().saturating_sub(m.first())).saturating_add(1);
            assert_eq!(raw.len(), n.saturating_mul(4).saturating_add(8));
            assert_eq!(m.masks().len(), n);
            // The typed command encodes to the same bytes.
            assert_eq!(entry.command().encode(), raw);
        }
    }
    Ok(())
}

#[test]
fn a_memory_access_or_nv_write_frame_is_skipped_and_never_kept() {
    for skipped in [0x02_u8, 0x03, 0x04, 0x05, 0x06, 0x07, 0x27, 0x29, 0x3A] {
        let bytes = mask_file(&[
            msg_set(0, &[1, 1, 1]),
            vec![skipped, 0x00, 0x00, 0x00],
            log_set(1, 20, &[0, 0, 0]),
        ]);
        let Ok(set) = MaskSet::from_mask_file(MaskSetName::Standard, &bytes) else {
            panic!("the set with frame 0x{skipped:02X} was refused");
        };
        assert_eq!(set.entries().len(), 2, "0x{skipped:02X}");
        assert!(
            set.entries()
                .iter()
                .all(|e| e.raw().first() != Some(&skipped)),
            "0x{skipped:02X}"
        );
        assert_eq!(
            set.skipped_not_allowed()
                .saturating_add(set.skipped_not_mask()),
            1,
            "0x{skipped:02X}"
        );
    }
}

#[test]
fn broken_mask_frame_refuses_the_whole_set() {
    // 20 items need 3 mask bytes. This frame has 2.
    let bytes = mask_file(&[msg_set(0, &[1, 1, 1]), log_set(1, 20, &[0xFF, 0xFF])]);
    match MaskSet::from_mask_file(MaskSetName::Standard, &bytes) {
        Err(MaskError::BadCommand { index, .. }) => assert_eq!(index, 1),
        other => panic!("expected BadCommand, got {other:?}"),
    }
    // A message range whose length does not match its SSIDs.
    let mut short = msg_set(0, &[1, 1, 1]);
    short.truncate(short.len().saturating_sub(1));
    assert!(matches!(
        MaskSet::from_mask_file(MaskSetName::Standard, &mask_file(&[short])),
        Err(MaskError::BadCommand { index: 0, .. })
    ));
    // An event mask with extra bytes.
    let mut long = event_set(8, &[0xFF]);
    long.push(0);
    assert!(matches!(
        MaskSet::from_mask_file(MaskSetName::Standard, &mask_file(&[long])),
        Err(MaskError::BadCommand { index: 0, .. })
    ));
}

#[test]
fn file_without_mask_commands_is_an_empty_set() {
    let bytes = mask_file(&[vec![0x1D], vec![0x00], vec![0x4B, 0x32, 0x06, 0x00]]);
    assert!(matches!(
        MaskSet::from_mask_file(MaskSetName::Minimal, &bytes),
        Err(MaskError::EmptySet {
            name: MaskSetName::Minimal
        })
    ));
}
