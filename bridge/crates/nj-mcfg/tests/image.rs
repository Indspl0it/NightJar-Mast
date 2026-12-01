//! The carrier configuration decoder on a trimmed synthetic image. The items of the image are
//! copied from a real operator configuration of the reference phone; the trailer is synthetic.

use nj_mcfg::{ItemKind, MAX_IMAGE_BYTES, McfgError, config_segment, parse};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const GOLDEN: &[u8] = include_bytes!("golden/synthetic.mbn");
const CW_STATUS: &str = "/nv/item_files/modem/mmode/ue_based_cw_status";
const EPLMNS: &str = "/nv/item_files/modem/nas/mm5g_rej27_eplmns";

#[test]
fn the_golden_image_decodes_every_item_and_the_trailer() -> TestResult {
    let image = parse(GOLDEN)?;
    assert_eq!(image.items.len(), 5);
    assert_eq!(image.name.as_deref(), Some("Synthetic_volte"));
    assert_eq!(image.versions, vec![[0x32, 0x1A, 0x01, 0x0A]; 2]);
    assert_eq!(
        image.items.first().map(|i| i.kind.clone()),
        Some(ItemKind::File("/mcfg_ftb".to_owned()))
    );
    assert_eq!(
        image.items.get(1).map(|i| i.kind.clone()),
        Some(ItemKind::NvItem(0x0370))
    );
    assert_eq!(
        image.items.get(1).map(|i| i.data.clone()),
        Some(vec![0x07, 0x01])
    );
    Ok(())
}

#[test]
fn a_file_value_is_the_bytes_of_the_item() -> TestResult {
    let image = parse(GOLDEN)?;
    assert_eq!(image.file_value(CW_STATUS), Some([0x07, 0x01].as_slice()));
    let eplmns = image.file_value(EPLMNS).ok_or("eplmns missing")?;
    assert_eq!(eplmns.len(), 0x4A);
    assert_eq!(
        eplmns.get(..5),
        Some([0x07, 0x18, 0x04, 0xF4, 0x00].as_slice())
    );
    assert_eq!(image.file_value("/nv/item_files/modem/none"), None);
    Ok(())
}

#[test]
fn the_image_is_found_by_name_or_by_version() -> TestResult {
    let image = parse(GOLDEN)?;
    assert!(image.matches_id(b"Synthetic_volte"));
    assert!(image.matches_id(&[0x32, 0x1A, 0x01, 0x0A]));
    assert!(!image.matches_id(b"Other"));
    assert!(!image.matches_id(&[]));
    Ok(())
}

#[test]
fn every_cut_of_the_image_gives_a_result_and_no_panic() {
    for len in 0..GOLDEN.len() {
        let _ = parse(GOLDEN.get(..len).unwrap_or(&[]));
    }
}

#[test]
fn a_flipped_byte_never_panics() {
    for at in 0..GOLDEN.len() {
        let mut bytes = GOLDEN.to_vec();
        if let Some(byte) = bytes.get_mut(at) {
            *byte ^= 0xFF;
        }
        let _ = parse(&bytes);
    }
}

#[test]
fn input_that_is_not_an_image_is_refused() {
    assert_eq!(parse(&[]), Err(McfgError::NotElf));
    assert_eq!(parse(b"MCFG not an elf file"), Err(McfgError::NotElf));
    assert_eq!(
        parse(&vec![0_u8; MAX_IMAGE_BYTES.saturating_add(1)]),
        Err(McfgError::TooLarge)
    );
}

#[test]
fn an_elf_file_without_the_segment_is_refused() {
    // The first 52 bytes are the ELF header, the table follows right after.
    let mut bytes = GOLDEN.to_vec();
    if let Some(range) = bytes.get_mut(0x200..0x204) {
        range.copy_from_slice(b"XXXX");
    }
    assert_eq!(config_segment(&bytes), Err(McfgError::NoConfigSegment));
}

#[test]
fn an_item_count_over_the_limit_is_a_bad_header() {
    let mut bytes = GOLDEN.to_vec();
    if let Some(range) = bytes.get_mut(0x208..0x20C) {
        range.copy_from_slice(&u32::MAX.to_le_bytes());
    }
    assert_eq!(parse(&bytes), Err(McfgError::BadHeader));
}

#[test]
fn an_item_length_that_is_too_short_is_a_bad_item() {
    let mut bytes = GOLDEN.to_vec();
    // The first item starts after the 24-byte header.
    if let Some(range) = bytes.get_mut(0x218..0x21C) {
        range.copy_from_slice(&3_u32.to_le_bytes());
    }
    assert_eq!(parse(&bytes), Err(McfgError::BadItem { index: 0 }));
}
