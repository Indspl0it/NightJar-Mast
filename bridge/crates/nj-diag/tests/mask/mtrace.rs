//! The Mtrace client table command: layout, golden frame from the lab phone, refusals.

use nj_core::BridgeError;
use nj_diag::mask::command::{
    Classified, MAX_MTRACE_CLIENTS, MaskCommand, MtraceClient, MtraceTable, classify,
};
use nj_diag::mask::{MaskFile, MaskSet, MaskSetName};

use crate::fake_modem::{TestResult, mask_file};

/// The mask file that the lab phone ran (needed-only set): 8 message mask commands, 5 log
/// mask commands and the Mtrace client table with the 28 stock entries.
const LAB_NEEDED_ONLY: &[u8] = include_bytes!("golden/lab_needed_only.cfg");

/// The 28 stock entries of the reference phone, with the level masks of the needed-only set:
/// clients 13, 47, 76 and 87 keep their stock masks and every other client is 0.
const LAB_TABLE: [(u16, u16); 28] = [
    (9, 0),
    (11, 0),
    (13, 3),
    (18, 0),
    (42, 0),
    (45, 0),
    (47, 7),
    (52, 0),
    (54, 0),
    (61, 0),
    (73, 0),
    (76, 127),
    (78, 0),
    (83, 0),
    (84, 0),
    (85, 0),
    (86, 0),
    (87, 3),
    (88, 0),
    (89, 0),
    (94, 0),
    (96, 0),
    (97, 0),
    (98, 0),
    (99, 0),
    (103, 0),
    (104, 0),
    (105, 0),
];

fn table(entries: &[(u16, u16)]) -> Result<MtraceTable, BridgeError> {
    MtraceTable::new(
        entries
            .iter()
            .map(|&(client, level_mask)| MtraceClient { client, level_mask })
            .collect(),
    )
}

/// The command header and the three fixed words, then a count.
fn header(count: u32) -> Vec<u8> {
    let mut out = vec![0x4B, 0x44, 0x01, 0x90];
    for word in [0x1F_u32, 1, 1, count] {
        out.extend_from_slice(&word.to_le_bytes());
    }
    out
}

#[test]
fn the_lab_frame_decodes_to_the_stock_table_in_stock_order() -> TestResult {
    let file = MaskFile::parse(LAB_NEEDED_ONLY)?;
    let frame = file
        .frames()
        .iter()
        .find(|f| f.starts_with(&[0x4B, 0x44]))
        .ok_or("no Mtrace frame in the lab file")?;
    assert_eq!(frame.len(), 132);
    let Classified::Command(MaskCommand::MtraceClients(parsed)) = classify(frame)? else {
        return Err("the lab frame is not an Mtrace client table".into());
    };
    let got: Vec<(u16, u16)> = parsed
        .entries()
        .iter()
        .map(|e| (e.client, e.level_mask))
        .collect();
    assert_eq!(got, LAB_TABLE);
    // The clients that no detector reads are switched off, the four that rules read are on.
    let on: Vec<u16> = got
        .iter()
        .filter(|(_, mask)| *mask != 0)
        .map(|(client, _)| *client)
        .collect();
    assert_eq!(on, [13, 47, 76, 87]);
    Ok(())
}

#[test]
fn the_typed_command_encodes_to_the_lab_frame_byte_for_byte() -> TestResult {
    let file = MaskFile::parse(LAB_NEEDED_ONLY)?;
    let frame = file
        .frames()
        .iter()
        .find(|f| f.starts_with(&[0x4B, 0x44]))
        .ok_or("no Mtrace frame in the lab file")?;
    let encoded = MaskCommand::MtraceClients(table(&LAB_TABLE)?).encode();
    assert_eq!(&encoded, frame);
    assert_eq!(
        encoded.get(..20),
        Some(
            &[
                0x4B, 0x44, 0x01, 0x90, 0x1F, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 0x1C, 0, 0, 0
            ][..]
        )
    );
    Ok(())
}

#[test]
fn the_lab_mask_file_becomes_a_set_with_the_table_and_nothing_skipped() -> TestResult {
    let set = MaskSet::from_mask_file(MaskSetName::Standard, LAB_NEEDED_ONLY)?;
    assert_eq!(set.entries().len(), 14);
    assert_eq!(set.skipped_not_allowed(), 0);
    assert_eq!(set.skipped_not_mask(), 0);
    assert_eq!(set.skipped_read_only(), 0);
    let tables = set
        .entries()
        .iter()
        .filter(|e| matches!(e.command(), MaskCommand::MtraceClients(_)))
        .count();
    assert_eq!(tables, 1);
    // Every entry keeps the raw bytes of the file and encodes to them.
    for entry in set.entries() {
        assert_eq!(entry.command().encode(), entry.raw());
    }
    Ok(())
}

#[test]
fn another_subsystem_command_is_not_a_mask_command() -> TestResult {
    for frame in [
        vec![0x4B, 0x13, 0x00, 0x00],
        vec![0x4B, 0x44, 0x00, 0x90],
        vec![0x4B, 0x44],
        vec![0x4B],
    ] {
        assert_eq!(classify(&frame)?, Classified::NotMask, "{frame:02X?}");
    }
    Ok(())
}

#[test]
fn a_broken_table_is_an_error_and_never_skipped() -> TestResult {
    // Another header word: an unknown variant.
    let mut other_word = header(1);
    if let Some(byte) = other_word.get_mut(4) {
        *byte = 0x0F;
    }
    other_word.extend_from_slice(&[9, 0, 1, 0]);
    assert!(matches!(
        classify(&other_word),
        Err(BridgeError::Unsupported { .. })
    ));
    // The count says 2, one entry follows.
    let mut short = header(2);
    short.extend_from_slice(&[9, 0, 1, 0]);
    assert!(matches!(
        classify(&short),
        Err(BridgeError::Truncated { .. })
    ));
    // The count says 1, two entries follow.
    let mut long = header(1);
    long.extend_from_slice(&[9, 0, 1, 0, 11, 0, 1, 0]);
    assert!(matches!(
        classify(&long),
        Err(BridgeError::Malformed { .. })
    ));
    // An empty table.
    assert!(matches!(
        classify(&header(0)),
        Err(BridgeError::Malformed { .. })
    ));
    // A count above the cap fails before any allocation.
    let over = u32::try_from(MAX_MTRACE_CLIENTS.saturating_add(1))?;
    assert!(matches!(
        classify(&header(over)),
        Err(BridgeError::TooLong { .. })
    ));
    assert!(matches!(
        classify(&header(u32::MAX)),
        Err(BridgeError::TooLong { .. })
    ));
    // A header cut inside the fixed words.
    assert!(classify(header(1).get(..10).unwrap_or_default()).is_err());
    Ok(())
}

#[test]
fn a_set_with_a_broken_table_is_refused_as_a_whole() -> TestResult {
    let mut broken = header(2);
    broken.extend_from_slice(&[9, 0, 1, 0]);
    let bytes = mask_file(&[vec![0x7D, 0x05, 0, 0, 1, 0, 0, 0], broken]);
    assert!(matches!(
        MaskSet::from_mask_file(MaskSetName::Standard, &bytes),
        Err(nj_diag::mask::MaskError::BadCommand { index: 1, .. })
    ));
    Ok(())
}

#[test]
fn the_table_has_an_entry_cap() -> TestResult {
    assert!(MtraceTable::new(Vec::new()).is_err());
    let at_cap = vec![
        MtraceClient {
            client: 1,
            level_mask: 0
        };
        MAX_MTRACE_CLIENTS
    ];
    assert!(MtraceTable::new(at_cap.clone()).is_ok());
    let mut over = at_cap;
    over.push(MtraceClient {
        client: 2,
        level_mask: 0,
    });
    assert!(matches!(
        MtraceTable::new(over),
        Err(BridgeError::TooLong { .. })
    ));
    Ok(())
}
