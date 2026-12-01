//! Fuzzes the carrier configuration decoder.
//!
//! Byte 0 selects the mode. Bit 0 clear: the rest is fed to the decoder as it is. Bit 0 set: the
//! rest is wrapped as the segment of a valid 32-bit ELF header, so the item parser is reached on
//! most inputs. No input may panic, and the items must agree with the declared limits.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_mcfg::{MAX_ITEMS, MAX_PATH_BYTES, parse};

/// A 32-bit little endian ELF header with one program header that covers the rest of the file.
fn wrap(segment: &[u8]) -> Vec<u8> {
    let mut elf = vec![0_u8; 84];
    elf[0..7].copy_from_slice(&[0x7F, b'E', b'L', b'F', 1, 1, 1]);
    elf[0x1C..0x20].copy_from_slice(&52_u32.to_le_bytes());
    elf[0x2A..0x2C].copy_from_slice(&32_u16.to_le_bytes());
    elf[0x2C..0x2E].copy_from_slice(&1_u16.to_le_bytes());
    let size = u32::try_from(segment.len()).unwrap_or(0).to_le_bytes();
    elf[52 + 4..52 + 8].copy_from_slice(&84_u32.to_le_bytes());
    elf[52 + 16..52 + 20].copy_from_slice(&size);
    elf.extend_from_slice(segment);
    elf
}

fuzz_target!(|data: &[u8]| {
    let Some((&mode, rest)) = data.split_first() else {
        return;
    };
    let wrapped;
    let input = if mode & 1 == 1 {
        wrapped = wrap(rest);
        wrapped.as_slice()
    } else {
        rest
    };
    if let Ok(image) = parse(input) {
        assert!(image.items.len() <= MAX_ITEMS);
        for item in &image.items {
            if let nj_mcfg::ItemKind::File(path) = &item.kind {
                assert!(path.len() <= MAX_PATH_BYTES);
            }
        }
        if let Some(name) = &image.name {
            assert!(image.matches_id(name.as_bytes()) || name.is_empty());
        }
    }
});
