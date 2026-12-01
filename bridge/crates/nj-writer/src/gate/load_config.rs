//! The check of a research PDC `LoadConfig` request.
//!
//! `LoadConfig` hands the modem a carrier configuration image (an MCFG file) in chunks. The image
//! sets NV items and modem files, so it can set the IMEI. The one ban of the bridge covers it:
//! an image that names the IMEI NV item (number 550), or a modem file path that the path ban
//! refuses ([`crate::bans::check_path`]), is never sent.
//!
//! The bridge reads the image with the shared MCFG decoder (`nj_mcfg`). A load that the bridge
//! cannot check is refused, never sent: an image that does not decode, an image with an item of a
//! kind that the decoder does not know (the decoder skips it, so the bridge could not see what it
//! sets), a chunk that does not belong to a load that the bridge saw from its first chunk, and a
//! request that does not follow the layout below.
//!
//! Request layout (TLV `0x01`, the config chunk), as the libqmi definition of the service gives
//! it. It was not checked on a device. When a real request differs, it does not decode, and the
//! bridge refuses it; it never lets an unchecked image through:
//!
//! ```text
//! u32 type | u8 id length | id | u32 total size | u16 chunk length | chunk
//! ```
//!
//! The chunk must fill the rest of the TLV. One request that carries the whole image
//! (`chunk length == total size`) is checked at once. A longer image comes in several requests
//! with the same type and ID: [`LoadBuffer`] keeps the chunks of each load, bounded by
//! [`MAX_PENDING_LOADS`] and by the image limit, and checks the whole image before the last chunk
//! is sent. The earlier chunks are sent as they come: the modem applies nothing until the image
//! is complete.
//!
//! Limits, stated plainly: the bridge decodes the first configuration segment of the image, as
//! the decoder does. A chunk sequence that the modem reads in a different way than the bridge
//! (a load that restarts in the middle, bytes that the modem skips) can differ from what was
//! checked. This check stops a mistake and a plain IMEI image. It is not a defence against a
//! request that a user builds to fool it.

use nj_mcfg::{MAX_IMAGE_BYTES, MAX_ITEMS};
use nj_qmi::TlvList;

use crate::bans::{self, Ban};

/// The PDC `LoadConfig` message ID.
pub const LOAD_CONFIG: u16 = 0x0026;

/// The request TLV that carries the config chunk.
pub const CONFIG_CHUNK_TLV: u8 = 0x01;

/// The most loads that [`LoadBuffer`] keeps open at one time. The oldest one is dropped first.
pub const MAX_PENDING_LOADS: usize = 2;

/// The start of every image: an ELF file.
const ELF_MAGIC: [u8; 4] = [0x7F, b'E', b'L', b'F'];

/// The configuration types that a request may name: platform (0) and software (1).
const KNOWN_CONFIG_TYPES: [u32; 2] = [0, 1];

/// The length of the segment header, where the first item starts. Same as in `nj_mcfg`.
const SEGMENT_HEADER_LEN: usize = 24;

/// Where the item count of the segment header is.
const ITEM_COUNT_AT: usize = 8;

/// The item kinds that `nj_mcfg` decodes: an NV item, a modem file, a modem file that stays
/// open, and the trailer. An item of any other kind is skipped by the decoder.
const KNOWN_ITEM_KINDS: [u8; 4] = [1, 2, 4, 10];

/// Why a load is not sent.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ImageRefusal {
    /// The image sets something that the ban covers.
    Banned(Ban),
    /// The bridge cannot check the load. A fixed text without request data.
    CannotCheck(&'static str),
}

/// One decoded `LoadConfig` request.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Chunk {
    /// The configuration type number.
    pub config_type: u32,
    /// The configuration ID.
    pub id: Vec<u8>,
    /// The size of the whole image, in bytes.
    pub total: usize,
    /// The bytes of this chunk.
    pub data: Vec<u8>,
}

impl Chunk {
    /// True when this one request carries the whole image.
    pub fn is_whole(&self) -> bool {
        self.data.len() == self.total
    }
}

const fn cannot(why: &'static str) -> ImageRefusal {
    ImageRefusal::CannotCheck(why)
}

/// Decodes the TLV area of a `LoadConfig` request.
///
/// # Errors
/// [`ImageRefusal::CannotCheck`] when the area does not follow the layout in the module comment.
pub fn decode_chunk(area: &[u8]) -> Result<Chunk, ImageRefusal> {
    let tlvs =
        TlvList::parse(area).map_err(|_| cannot("the load request TLV area is malformed"))?;
    if tlvs.iter().any(|(ty, _)| ty != CONFIG_CHUNK_TLV) {
        return Err(cannot("the load request carries a TLV that is not allowed"));
    }
    let value = tlvs
        .get(CONFIG_CHUNK_TLV)
        .ok_or(cannot("the load request has no configuration chunk"))?;
    let bad = cannot("the load request chunk does not follow the known layout");
    let (type_bytes, rest) = value.split_first_chunk::<4>().ok_or(bad)?;
    let (id_len, rest) = rest.split_first().ok_or(bad)?;
    let (id, rest) = rest.split_at_checked(usize::from(*id_len)).ok_or(bad)?;
    let (total_bytes, rest) = rest.split_first_chunk::<4>().ok_or(bad)?;
    let (len_bytes, data) = rest.split_first_chunk::<2>().ok_or(bad)?;
    if data.len() != usize::from(u16::from_le_bytes(*len_bytes)) {
        return Err(bad);
    }
    let config_type = u32::from_le_bytes(*type_bytes);
    if !KNOWN_CONFIG_TYPES.contains(&config_type) {
        return Err(cannot("the configuration type is not known"));
    }
    if id.is_empty() {
        return Err(cannot("the configuration ID is empty"));
    }
    let total = usize::try_from(u32::from_le_bytes(*total_bytes))
        .map_err(|_| cannot("the image is larger than the limit"))?;
    if total == 0 || total > MAX_IMAGE_BYTES {
        return Err(cannot("the image size is zero or larger than the limit"));
    }
    if data.is_empty() || data.len() > total {
        return Err(cannot("the chunk is empty or larger than the image"));
    }
    Ok(Chunk {
        config_type,
        id: id.to_vec(),
        total,
        data: data.to_vec(),
    })
}

/// Checks a whole image: it must decode, it must not set the IMEI and it must hold only items of
/// the kinds that the decoder reads.
///
/// # Errors
/// [`ImageRefusal::Banned`] when an item names the IMEI NV item or a banned path.
/// [`ImageRefusal::CannotCheck`] when the image does not decode or has an unknown item kind.
pub fn check_image(image: &[u8]) -> Result<(), ImageRefusal> {
    let parsed = nj_mcfg::parse(image).map_err(|_| cannot("the image cannot be decoded"))?;
    if let Some(ban) = parsed
        .items
        .iter()
        .find_map(|item| bans::check_image_item(&item.kind))
    {
        return Err(ImageRefusal::Banned(ban));
    }
    let segment =
        nj_mcfg::config_segment(image).map_err(|_| cannot("the image cannot be decoded"))?;
    if item_kinds_known(segment) != Some(true) {
        return Err(cannot("the image has an item of a kind that is not known"));
    }
    Ok(())
}

/// `Some(true)` when every item of the segment has a kind that the decoder reads. `None` when the
/// item list cannot be walked.
fn item_kinds_known(segment: &[u8]) -> Option<bool> {
    let count = u32_at(segment, ITEM_COUNT_AT)?;
    let count = usize::try_from(count)
        .ok()
        .filter(|count| *count <= MAX_ITEMS)?;
    let mut offset = SEGMENT_HEADER_LEN;
    for _ in 0..count {
        let length = usize::try_from(u32_at(segment, offset)?).ok()?;
        if length < 8 {
            return None;
        }
        let kind = *segment.get(offset.checked_add(4)?)?;
        if !KNOWN_ITEM_KINDS.contains(&kind) {
            return Some(false);
        }
        offset = offset.checked_add(length)?;
    }
    Some(true)
}

fn u32_at(buf: &[u8], offset: usize) -> Option<u32> {
    let bytes = buf.get(offset..offset.checked_add(4)?)?;
    bytes.try_into().ok().map(u32::from_le_bytes)
}

/// The first look at a `LoadConfig` request, with no state: the layout must decode, and a request
/// that carries the whole image is checked at once. A chunk of a longer image passes here and is
/// checked by [`LoadBuffer::accept`] when the load is complete.
///
/// # Errors
/// See [`decode_chunk`] and [`check_image`].
pub fn check_request(area: &[u8]) -> Result<(), ImageRefusal> {
    let chunk = decode_chunk(area)?;
    if chunk.is_whole() {
        check_image(&chunk.data)?;
    }
    Ok(())
}

/// One load that has come in part.
#[derive(Debug)]
struct Pending {
    config_type: u32,
    id: Vec<u8>,
    total: usize,
    bytes: Vec<u8>,
}

impl Pending {
    fn is_for(&self, chunk: &Chunk) -> bool {
        self.config_type == chunk.config_type && self.id == chunk.id
    }
}

/// The chunks of the loads that are not complete yet. The research executor owns one.
#[derive(Debug, Default)]
pub struct LoadBuffer {
    pending: Vec<Pending>,
}

impl LoadBuffer {
    /// An empty buffer.
    pub const fn new() -> Self {
        Self {
            pending: Vec::new(),
        }
    }

    /// The number of loads that are open.
    pub fn open_loads(&self) -> usize {
        self.pending.len()
    }

    /// Forgets every open load.
    pub fn clear(&mut self) {
        self.pending.clear();
    }

    /// Forgets the open load of this chunk's type and ID. The executor calls it when the modem did
    /// not accept a chunk, so the next load starts from its first chunk.
    pub fn forget(&mut self, chunk: &Chunk) {
        self.pending.retain(|pending| !pending.is_for(chunk));
    }

    /// Decides whether `chunk` may be sent now.
    ///
    /// - A request with the whole image: the image is checked, and an open load of the same type
    ///   and ID is dropped.
    /// - The first chunk of a longer image (it starts with the ELF magic, and no load is open for
    ///   its type and ID): kept, then sent.
    /// - A later chunk: added to its load. The chunk that completes the image is sent only when
    ///   the whole image passes [`check_image`]. A chunk that would make the load longer than its
    ///   total size, or that names another total size, ends the load and is refused.
    /// - A chunk that is not the first and has no open load: refused. The bridge did not see the
    ///   start of the image, so it cannot check it.
    ///
    /// # Errors
    /// An [`ImageRefusal`]. The load of the chunk is closed on every refusal.
    pub fn accept(&mut self, chunk: &Chunk) -> Result<(), ImageRefusal> {
        if chunk.is_whole() {
            self.forget(chunk);
            return check_image(&chunk.data);
        }
        let Some(index) = self
            .pending
            .iter()
            .position(|pending| pending.is_for(chunk))
        else {
            return self.start(chunk);
        };
        let Some(pending) = self.pending.get_mut(index) else {
            return Err(cannot("the load state is not available"));
        };
        if pending.total != chunk.total {
            self.pending.remove(index);
            return Err(cannot("the image size changed between chunks"));
        }
        let have = pending.bytes.len();
        match have.checked_add(chunk.data.len()) {
            Some(sum) if sum < pending.total => {
                pending.bytes.extend_from_slice(&chunk.data);
                Ok(())
            }
            Some(sum) if sum == pending.total => {
                pending.bytes.extend_from_slice(&chunk.data);
                let done = self.pending.remove(index);
                check_image(&done.bytes)
            }
            _ => {
                self.pending.remove(index);
                Err(cannot("the chunks are longer than the image size"))
            }
        }
    }

    fn start(&mut self, chunk: &Chunk) -> Result<(), ImageRefusal> {
        if !chunk.data.starts_with(&ELF_MAGIC) {
            return Err(cannot(
                "the chunk does not start an image and no load is open for it",
            ));
        }
        if self.pending.len() >= MAX_PENDING_LOADS {
            self.pending.remove(0);
        }
        self.pending.push(Pending {
            config_type: chunk.config_type,
            id: chunk.id.clone(),
            total: chunk.total,
            bytes: chunk.data.clone(),
        });
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The TLV area of one request: type 1, ID `ab`, total size 6, chunk `xyz`.
    fn sample_area() -> Vec<u8> {
        let value = [
            1, 0, 0, 0, // type
            2, b'a', b'b', // ID
            6, 0, 0, 0, // total size
            3, 0, b'x', b'y', b'z', // chunk
        ];
        let mut area = vec![CONFIG_CHUNK_TLV, u8::try_from(value.len()).unwrap_or(0), 0];
        area.extend_from_slice(&value);
        area
    }

    #[test]
    fn the_layout_is_type_id_total_size_chunk() {
        assert_eq!(
            decode_chunk(&sample_area()),
            Ok(Chunk {
                config_type: 1,
                id: b"ab".to_vec(),
                total: 6,
                data: b"xyz".to_vec(),
            })
        );
    }

    #[test]
    fn a_chunk_that_does_not_fill_its_tlv_is_not_decoded() {
        let mut longer = sample_area();
        longer.push(0);
        // The TLV length no longer matches the value, so the area is not whole TLVs.
        assert!(decode_chunk(&longer).is_err());
        // A chunk length that is shorter than the bytes that follow.
        let mut short_chunk = sample_area();
        if let Some(len) = short_chunk.get_mut(14) {
            *len = 2;
        }
        assert!(decode_chunk(&short_chunk).is_err());
        // A chunk length that is longer than the bytes that follow.
        let mut long_chunk = sample_area();
        if let Some(len) = long_chunk.get_mut(14) {
            *len = 9;
        }
        assert!(decode_chunk(&long_chunk).is_err());
    }

    /// A segment header with `count` items, then `items`.
    fn segment(count: u32, items: &[u8]) -> Vec<u8> {
        let mut out = b"MCFG".to_vec();
        out.extend_from_slice(&[1, 0, 0, 0]);
        out.extend_from_slice(&count.to_le_bytes());
        out.extend_from_slice(&[0; 12]);
        out.extend_from_slice(items);
        out
    }

    /// One item: the length, the kind, three bytes and no payload.
    fn bare_item(kind: u8) -> [u8; 8] {
        [8, 0, 0, 0, kind, 0, 0, 0]
    }

    #[test]
    fn item_kinds_are_known_only_for_the_kinds_of_the_decoder() {
        for kind in KNOWN_ITEM_KINDS {
            assert_eq!(
                item_kinds_known(&segment(1, &bare_item(kind))),
                Some(true),
                "{kind}"
            );
        }
        for kind in [0_u8, 3, 5, 9, 11, 255] {
            assert_eq!(
                item_kinds_known(&segment(1, &bare_item(kind))),
                Some(false),
                "{kind}"
            );
        }
    }

    #[test]
    fn an_item_list_that_cannot_be_walked_is_not_known() {
        // Two items declared, one present.
        assert_eq!(item_kinds_known(&segment(2, &bare_item(1))), None);
        // An item length below the item header.
        assert_eq!(
            item_kinds_known(&segment(1, &[4, 0, 0, 0, 1, 0, 0, 0])),
            None
        );
        // An item count over the limit.
        let too_many = u32::try_from(MAX_ITEMS.saturating_add(1)).unwrap_or(u32::MAX);
        assert_eq!(item_kinds_known(&segment(too_many, &[])), None);
        assert_eq!(item_kinds_known(&[]), None);
    }

    #[test]
    fn a_second_complete_chunk_of_the_same_id_replaces_an_open_load() {
        let mut buffer = LoadBuffer::new();
        let first = Chunk {
            config_type: 1,
            id: b"id".to_vec(),
            total: 100,
            data: [ELF_MAGIC.to_vec(), vec![0; 6]].concat(),
        };
        assert_eq!(buffer.accept(&first), Ok(()));
        assert_eq!(buffer.open_loads(), 1);
        // A whole image of the same ID ends the open load, and its own check decides.
        let whole = Chunk {
            config_type: 1,
            id: b"id".to_vec(),
            total: 4,
            data: ELF_MAGIC.to_vec(),
        };
        assert!(buffer.accept(&whole).is_err());
        assert_eq!(buffer.open_loads(), 0);
    }
}
