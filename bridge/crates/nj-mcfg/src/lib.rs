//! Decoder for the carrier configuration image (MCFG) of the modem.
//!
//! A carrier configuration is a `mcfg_sw.mbn` file in the modem image folder of the phone. It is an
//! ELF container (32 or 64 bit, little endian). One program segment holds the configuration: it
//! starts with the bytes `MCFG`, a 24-byte header, a list of items and a trailer item.
//!
//! ```text
//! header:  "MCFG" | u16 format | u16 type | u32 item count | 12 more bytes
//! item:    u32 length (counts these four bytes) | u8 kind | u8 attribute | u16 spare | payload
//! kind 1:  payload = u16 NV item number | u16 data length | data
//! kind 2:  payload = u16 tag 1 | u16 path length | path | u16 tag 2 | u16 data length | data
//!          (a modem file; kind 4 has the same layout and is a file the modem keeps open)
//! kind 10: the trailer: "MCFG_TRL" and a list of tag-length-value records. Tag 3 is the
//!          configuration name; tags 1 and 5 are four-byte version numbers.
//! ```
//!
//! The layout was derived from a real image of the reference phone: every item of that image
//! decodes and the lengths add up exactly.
//!
//! The image is untrusted data. No input can cause a panic, every length is checked against the
//! bytes that are left and against a hard cap, and the work is bounded by the input size.
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects
)]
#![forbid(unsafe_code)]

/// The largest image that [`parse`] accepts, in bytes.
pub const MAX_IMAGE_BYTES: usize = 4 * 1024 * 1024;

/// The most items that [`parse`] reads from one image.
pub const MAX_ITEMS: usize = 65_536;

/// The longest file path of an item that [`parse`] keeps, in bytes.
pub const MAX_PATH_BYTES: usize = 512;

/// The most program segments that [`config_segment`] looks at.
const MAX_SEGMENTS: usize = 64;

const MAGIC: &[u8; 4] = b"MCFG";
const HEADER_LEN: usize = 24;
const ITEM_HEAD_LEN: usize = 8;
const KIND_NV_ITEM: u8 = 1;
const KIND_FILE: u8 = 2;
const KIND_OPEN_FILE: u8 = 4;
const KIND_TRAILER: u8 = 10;
const TRAILER_NAME: &[u8] = b"MCFG_TRL\0";
const TRAILER_SKIP: usize = 4;
const TAG_PATH: u16 = 1;
const TAG_DATA: u16 = 2;

/// Why an image was not decoded.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum McfgError {
    /// The input is longer than [`MAX_IMAGE_BYTES`].
    #[error("the image is larger than the limit")]
    TooLarge,
    /// The input is not a little endian ELF file.
    #[error("the image is not a little endian ELF file")]
    NotElf,
    /// No program segment starts with the MCFG header.
    #[error("the image has no configuration segment")]
    NoConfigSegment,
    /// The header of the configuration segment is not valid.
    #[error("the configuration header is not valid")]
    BadHeader,
    /// An item runs past the end of the segment or has a length that cannot be right.
    #[error("item {index} is not valid")]
    BadItem {
        /// The position of the item in the list.
        index: usize,
    },
}

/// What an item sets.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ItemKind {
    /// A numbered NV item.
    NvItem(u16),
    /// A modem file, by its path, for example `/nv/item_files/modem/nas/mm5g_rej27_eplmns`.
    File(String),
}

/// One item of the image: what it sets and the bytes it sets it to.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Item {
    /// What the item sets.
    pub kind: ItemKind,
    /// The value.
    pub data: Vec<u8>,
}

/// A decoded carrier configuration.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Image {
    /// The configuration name from the trailer, for example `Carrier_volte`.
    pub name: Option<String>,
    /// The four-byte version numbers of the trailer (tags 1 and 5), in order of appearance.
    pub versions: Vec<[u8; 4]>,
    /// The items in file order.
    pub items: Vec<Item>,
}

impl Image {
    /// The value that the image sets for the modem file `path`, or `None` when it does not set
    /// it. When an item names the path twice the last one wins, as the modem applies them in order.
    #[must_use]
    pub fn file_value(&self, path: &str) -> Option<&[u8]> {
        self.items.iter().rev().find_map(|item| match &item.kind {
            ItemKind::File(name) if name == path => Some(item.data.as_slice()),
            _ => None,
        })
    }

    /// True when `id` names this configuration: it is the name, or one of the version numbers.
    /// An empty `id` matches nothing.
    #[must_use]
    pub fn matches_id(&self, id: &[u8]) -> bool {
        if id.is_empty() {
            return false;
        }
        self.name
            .as_deref()
            .is_some_and(|name| name.as_bytes() == id)
            || self.versions.iter().any(|version| version.as_slice() == id)
    }
}

fn bytes_at(buf: &[u8], offset: usize, len: usize) -> Option<&[u8]> {
    buf.get(offset..offset.checked_add(len)?)
}

fn u16_at(buf: &[u8], offset: usize) -> Option<u16> {
    bytes_at(buf, offset, 2)
        .and_then(|raw| raw.try_into().ok())
        .map(u16::from_le_bytes)
}

fn u32_at(buf: &[u8], offset: usize) -> Option<u32> {
    bytes_at(buf, offset, 4)
        .and_then(|raw| raw.try_into().ok())
        .map(u32::from_le_bytes)
}

fn u64_at(buf: &[u8], offset: usize) -> Option<u64> {
    bytes_at(buf, offset, 8)
        .and_then(|raw| raw.try_into().ok())
        .map(u64::from_le_bytes)
}

fn usize_of(value: u64) -> Option<usize> {
    usize::try_from(value).ok()
}

fn wide_u32(buf: &[u8], offset: usize) -> Option<usize> {
    u32_at(buf, offset).and_then(|v| usize_of(u64::from(v)))
}

/// The bytes of the configuration segment of the ELF file `elf`.
///
/// # Errors
/// [`McfgError::TooLarge`], [`McfgError::NotElf`] or [`McfgError::NoConfigSegment`].
pub fn config_segment(elf: &[u8]) -> Result<&[u8], McfgError> {
    if elf.len() > MAX_IMAGE_BYTES {
        return Err(McfgError::TooLarge);
    }
    if bytes_at(elf, 0, 4) != Some(&[0x7F, b'E', b'L', b'F']) || elf.get(5) != Some(&1) {
        return Err(McfgError::NotElf);
    }
    let wide = match elf.get(4) {
        Some(1) => false,
        Some(2) => true,
        _ => return Err(McfgError::NotElf),
    };
    let (table, entry, count) = if wide {
        (
            u64_at(elf, 0x20).and_then(usize_of),
            u16_at(elf, 0x36),
            u16_at(elf, 0x38),
        )
    } else {
        (wide_u32(elf, 0x1C), u16_at(elf, 0x2A), u16_at(elf, 0x2C))
    };
    let (Some(table), Some(entry), Some(count)) = (table, entry, count) else {
        return Err(McfgError::NotElf);
    };
    let entry = usize::from(entry);
    let count = usize::from(count).min(MAX_SEGMENTS);
    for index in 0..count {
        let Some(at) = index
            .checked_mul(entry)
            .and_then(|rel| table.checked_add(rel))
        else {
            break;
        };
        let (offset, size) = if wide {
            (
                u64_at(elf, at.saturating_add(8)).and_then(usize_of),
                u64_at(elf, at.saturating_add(32)).and_then(usize_of),
            )
        } else {
            (
                wide_u32(elf, at.saturating_add(4)),
                wide_u32(elf, at.saturating_add(16)),
            )
        };
        let (Some(offset), Some(size)) = (offset, size) else {
            continue;
        };
        if let Some(segment) = bytes_at(elf, offset, size)
            && segment.len() >= HEADER_LEN
            && segment.get(..4) == Some(MAGIC.as_slice())
        {
            return Ok(segment);
        }
    }
    Err(McfgError::NoConfigSegment)
}

/// Decodes the carrier configuration image in `elf`.
///
/// A trailer that does not decode is not an error: the image is returned without a name and
/// versions, because the trailer only identifies the image.
///
/// # Errors
/// See [`McfgError`].
pub fn parse(elf: &[u8]) -> Result<Image, McfgError> {
    let segment = config_segment(elf)?;
    let declared = wide_u32(segment, 8).ok_or(McfgError::BadHeader)?;
    if declared > MAX_ITEMS {
        return Err(McfgError::BadHeader);
    }
    let mut image = Image::default();
    let mut offset = HEADER_LEN;
    let mut index = 0_usize;
    while index < declared {
        let bad = McfgError::BadItem { index };
        let length = wide_u32(segment, offset).ok_or(bad)?;
        if length < ITEM_HEAD_LEN {
            return Err(bad);
        }
        let body = bytes_at(segment, offset, length).ok_or(bad)?;
        let kind = *body.get(4).ok_or(bad)?;
        let payload = body.get(ITEM_HEAD_LEN..).ok_or(bad)?;
        match kind {
            KIND_NV_ITEM => {
                let number = u16_at(payload, 0).ok_or(bad)?;
                let size = usize::from(u16_at(payload, 2).ok_or(bad)?);
                let data = bytes_at(payload, 4, size).ok_or(bad)?;
                image.items.push(Item {
                    kind: ItemKind::NvItem(number),
                    data: data.to_vec(),
                });
            }
            KIND_FILE | KIND_OPEN_FILE => image.items.push(file_item(payload).ok_or(bad)?),
            KIND_TRAILER => read_trailer(body, &mut image),
            // A kind that this decoder does not know is skipped, not an error: its length is valid.
            _ => {}
        }
        offset = offset.checked_add(length).ok_or(bad)?;
        index = index.saturating_add(1);
    }
    Ok(image)
}

fn file_item(payload: &[u8]) -> Option<Item> {
    if u16_at(payload, 0)? != TAG_PATH {
        return None;
    }
    let path_len = usize::from(u16_at(payload, 2)?);
    if path_len > MAX_PATH_BYTES {
        return None;
    }
    let raw = bytes_at(payload, 4, path_len)?;
    let path = raw.split(|byte| *byte == 0).next()?;
    let path = core::str::from_utf8(path).ok()?;
    let next = 4_usize.checked_add(path_len)?;
    if u16_at(payload, next)? != TAG_DATA {
        return None;
    }
    let data_len = usize::from(u16_at(payload, next.checked_add(2)?)?);
    let data = bytes_at(payload, next.checked_add(4)?, data_len)?;
    Some(Item {
        kind: ItemKind::File(path.to_owned()),
        data: data.to_vec(),
    })
}

/// Reads the name and the versions from the trailer. A trailer that does not decode leaves the
/// image as it is.
fn read_trailer(body: &[u8], image: &mut Image) {
    let Some(at) = body
        .windows(TRAILER_NAME.len())
        .position(|window| window == TRAILER_NAME)
    else {
        return;
    };
    let Some(mut offset) = at
        .checked_add(TRAILER_NAME.len())
        .and_then(|v| v.checked_add(TRAILER_SKIP))
    else {
        return;
    };
    let mut name = None;
    let mut versions = Vec::new();
    while let Some(tag) = body.get(offset).copied() {
        let Some(len) = offset.checked_add(1).and_then(|v| u16_at(body, v)) else {
            break;
        };
        let Some(start) = offset.checked_add(3) else {
            break;
        };
        let Some(value) = bytes_at(body, start, usize::from(len)) else {
            break;
        };
        match tag {
            3 if name.is_none() => {
                name = core::str::from_utf8(value).ok().map(str::to_owned);
            }
            1 | 5 => {
                if let Ok(version) = <[u8; 4]>::try_from(value) {
                    versions.push(version);
                }
            }
            _ => {}
        }
        let Some(next) = start.checked_add(usize::from(len)) else {
            break;
        };
        offset = next;
    }
    image.name = name;
    image.versions = versions;
}
