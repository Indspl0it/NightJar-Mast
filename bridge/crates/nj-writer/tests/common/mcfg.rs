//! Builds synthetic carrier configuration images (MCFG items inside a 32-bit ELF file) and the TLV
//! area of a PDC `LoadConfig` request. The test binaries `gate` and `exec` include this file.
//! Nothing here is a real image: the items and paths are made up.

// Each test binary uses a different part of this module.
#![allow(dead_code)]

/// One item of a synthetic image.
pub enum Item<'a> {
    /// An NV item: its number and its data.
    Nv(u16, &'a [u8]),
    /// A modem file: its path and its data.
    File(&'a str, &'a [u8]),
    /// An item of a kind that the decoder does not know.
    Other(u8, &'a [u8]),
}

fn le16(value: usize) -> [u8; 2] {
    u16::try_from(value).unwrap_or(u16::MAX).to_le_bytes()
}

fn le32(value: usize) -> [u8; 4] {
    u32::try_from(value).unwrap_or(u32::MAX).to_le_bytes()
}

fn item_bytes(item: &Item<'_>) -> Vec<u8> {
    let (kind, payload) = match item {
        Item::Nv(number, data) => {
            let mut payload = number.to_le_bytes().to_vec();
            payload.extend_from_slice(&le16(data.len()));
            payload.extend_from_slice(data);
            (1_u8, payload)
        }
        Item::File(path, data) => {
            let mut payload = 1_u16.to_le_bytes().to_vec();
            payload.extend_from_slice(&le16(path.len()));
            payload.extend_from_slice(path.as_bytes());
            payload.extend_from_slice(&2_u16.to_le_bytes());
            payload.extend_from_slice(&le16(data.len()));
            payload.extend_from_slice(data);
            (2_u8, payload)
        }
        Item::Other(kind, payload) => (*kind, payload.to_vec()),
    };
    let mut out = le32(payload.len().saturating_add(8)).to_vec();
    out.extend_from_slice(&[kind, 0, 0, 0]);
    out.extend_from_slice(&payload);
    out
}

/// A synthetic image: one ELF program segment that holds the items.
pub fn image(items: &[Item<'_>]) -> Vec<u8> {
    let mut segment = b"MCFG".to_vec();
    segment.extend_from_slice(&[1, 0, 0, 0]);
    segment.extend_from_slice(&le32(items.len()));
    segment.extend_from_slice(&[0; 12]);
    for item in items {
        segment.extend_from_slice(&item_bytes(item));
    }
    // A 52-byte ELF header and one 32-byte program header, written field by field in order.
    let mut elf = Vec::with_capacity(segment.len().saturating_add(84));
    elf.extend_from_slice(&[0x7F, b'E', b'L', b'F', 1, 1]);
    elf.extend_from_slice(&[0; 0x1C - 6]);
    elf.extend_from_slice(&le32(52)); // program header offset at 0x1C
    elf.extend_from_slice(&[0; 0x2A - 0x20]);
    elf.extend_from_slice(&le16(32)); // program header size at 0x2A
    elf.extend_from_slice(&le16(1)); // program header count at 0x2C
    elf.extend_from_slice(&[0; 56 - 0x2E]);
    // The program header at 52: file offset at +4, file size at +16.
    elf.extend_from_slice(&le32(84));
    elf.extend_from_slice(&[0; 68 - 60]);
    elf.extend_from_slice(&le32(segment.len()));
    elf.extend_from_slice(&[0; 84 - 72]);
    elf.extend_from_slice(&segment);
    elf
}

/// A clean synthetic image: one modem file and one NV item that is not the IMEI.
pub fn clean_image() -> Vec<u8> {
    image(&[
        Item::File("/nv/item_files/modem/test/flag", &[1]),
        Item::Nv(1943, &[0, 1]),
    ])
}

/// The TLV area of one `LoadConfig` request, in the layout of `nj_writer::gate::load_config`.
pub fn load_request(config_type: u32, id: &[u8], total: usize, chunk: &[u8]) -> Vec<u8> {
    let mut value = config_type.to_le_bytes().to_vec();
    value.push(u8::try_from(id.len()).unwrap_or(u8::MAX));
    value.extend_from_slice(id);
    value.extend_from_slice(&le32(total));
    value.extend_from_slice(&le16(chunk.len()));
    value.extend_from_slice(chunk);
    let mut area = vec![0x01];
    area.extend_from_slice(&le16(value.len()));
    area.extend_from_slice(&value);
    area
}

/// The request that carries a whole image in one chunk. The type is software (1).
pub fn whole_request(image: &[u8]) -> Vec<u8> {
    load_request(1, b"cfg-test", image.len(), image)
}
