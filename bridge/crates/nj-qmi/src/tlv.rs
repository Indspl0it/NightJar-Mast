//! QMI TLVs: `u8 type | u16 len (little-endian) | value`.
//!
//! The TLV area of a message from the modem is untrusted. [`TlvList::parse`] checks every length
//! against the remaining bytes and refuses a TLV type that comes two times, so that no reader
//! can see a different value from the one that a check saw.

use nj_core::BridgeError;

use crate::frame::MAX_TLV_AREA_LEN;
use crate::wire::Reader;

/// The length of a TLV header: one type byte and a two-byte length.
pub const TLV_HEADER_LEN: usize = 3;

/// The TLV type of the result in every response: `u16 result | u16 error`.
pub const RESULT_TLV: u8 = 0x02;

/// One TLV that a request carries. The value is borrowed.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Tlv<'a> {
    /// The TLV type.
    pub ty: u8,
    /// The value bytes.
    pub value: &'a [u8],
}

impl<'a> Tlv<'a> {
    /// Makes a TLV.
    pub const fn new(ty: u8, value: &'a [u8]) -> Self {
        Self { ty, value }
    }
}

/// The TLVs of one received message, in wire order, each type at most one time.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TlvList {
    items: Vec<(u8, Vec<u8>)>,
}

impl TlvList {
    /// Parses a TLV area.
    ///
    /// # Errors
    /// - [`BridgeError::TooLong`] when the area is longer than [`MAX_TLV_AREA_LEN`].
    /// - [`BridgeError::Truncated`] when a header or a value goes past the end of the area,
    ///   including one or two stray bytes at the end.
    /// - [`BridgeError::Malformed`] when a TLV type comes more than one time.
    pub fn parse(area: &[u8]) -> Result<Self, BridgeError> {
        if area.len() > MAX_TLV_AREA_LEN {
            return Err(BridgeError::TooLong {
                what: "qmi tlv area",
                len: area.len(),
                limit: MAX_TLV_AREA_LEN,
            });
        }
        let mut r = Reader::new(area, "qmi tlv");
        let mut items: Vec<(u8, Vec<u8>)> = Vec::new();
        while !r.is_empty() {
            let ty = r.u8()?;
            let len = usize::from(r.u16_le()?);
            let value = r.bytes(len)?;
            if items.iter().any(|(t, _)| *t == ty) {
                return Err(BridgeError::Malformed {
                    what: "qmi tlv",
                    detail: "duplicate tlv type",
                });
            }
            items.push((ty, value.to_vec()));
        }
        Ok(Self { items })
    }

    /// The value of TLV `ty`, or `None` when the message has no such TLV.
    pub fn get(&self, ty: u8) -> Option<&[u8]> {
        self.items
            .iter()
            .find(|(t, _)| *t == ty)
            .map(|(_, v)| v.as_slice())
    }

    /// The TLV types in wire order.
    pub fn types(&self) -> Vec<u8> {
        self.items.iter().map(|(t, _)| *t).collect()
    }

    /// Every TLV as `(type, value)`, in wire order.
    pub fn iter(&self) -> impl Iterator<Item = (u8, &[u8])> {
        self.items.iter().map(|(t, v)| (*t, v.as_slice()))
    }

    /// The number of TLVs.
    pub fn len(&self) -> usize {
        self.items.len()
    }

    /// True when there is no TLV.
    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }
}

/// Encodes TLVs into one TLV area.
///
/// # Errors
/// [`BridgeError::TooLong`] when one value is longer than `u16::MAX` bytes or the area is longer
/// than [`MAX_TLV_AREA_LEN`].
pub fn encode_tlvs(tlvs: &[Tlv<'_>]) -> Result<Vec<u8>, BridgeError> {
    let mut total: usize = 0;
    for tlv in tlvs {
        let len = tlv.value.len();
        if len > usize::from(u16::MAX) {
            return Err(BridgeError::TooLong {
                what: "qmi tlv value",
                len,
                limit: usize::from(u16::MAX),
            });
        }
        total = total
            .checked_add(TLV_HEADER_LEN)
            .and_then(|t| t.checked_add(len))
            .ok_or(BridgeError::TooLong {
                what: "qmi tlv area",
                len: usize::MAX,
                limit: MAX_TLV_AREA_LEN,
            })?;
        if total > MAX_TLV_AREA_LEN {
            return Err(BridgeError::TooLong {
                what: "qmi tlv area",
                len: total,
                limit: MAX_TLV_AREA_LEN,
            });
        }
    }
    let mut out = Vec::with_capacity(total);
    for tlv in tlvs {
        // The loop above proved that every length fits in a u16.
        let len = u16::try_from(tlv.value.len()).map_err(|_| BridgeError::TooLong {
            what: "qmi tlv value",
            len: tlv.value.len(),
            limit: usize::from(u16::MAX),
        })?;
        out.push(tlv.ty);
        out.extend_from_slice(&len.to_le_bytes());
        out.extend_from_slice(tlv.value);
    }
    Ok(out)
}

/// The TLVs of a request area, as owned `(type, value)` pairs in wire order, or `None` when
/// `area` is not exactly a list of whole TLVs.
///
/// A request area comes from the app, so it is untrusted like a message from the modem. This is
/// stricter than [`TlvList::parse`]: the area must encode back to the same bytes, so no stray
/// byte can follow the last TLV, no type comes two times and the area is at most
/// [`MAX_TLV_AREA_LEN`] bytes long. The read path and the research write gate both use it.
pub fn strict_tlvs(area: &[u8]) -> Option<Vec<(u8, Vec<u8>)>> {
    let list = TlvList::parse(area).ok()?;
    let owned: Vec<(u8, Vec<u8>)> = list
        .iter()
        .map(|(ty, value)| (ty, value.to_vec()))
        .collect();
    let borrowed: Vec<Tlv<'_>> = owned
        .iter()
        .map(|(ty, value)| Tlv::new(*ty, value))
        .collect();
    let again = encode_tlvs(&borrowed).ok()?;
    (again.as_slice() == area).then_some(owned)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strict_tlvs_take_only_whole_tlvs() {
        assert_eq!(strict_tlvs(&[]), Some(Vec::new()));
        assert_eq!(
            strict_tlvs(&[0x01, 0x01, 0x00, 7, 0x02, 0x00, 0x00]),
            Some(vec![(0x01, vec![7]), (0x02, Vec::new())])
        );
        assert_eq!(strict_tlvs(&[0x01, 0x02, 0x00, 7]), None);
        assert_eq!(strict_tlvs(&[0x01, 0x01, 0x00, 7, 0x09]), None);
    }

    #[test]
    fn strict_tlvs_refuse_a_duplicate_type_and_an_area_over_the_cap() {
        assert_eq!(
            strict_tlvs(&[0x01, 0x01, 0x00, 7, 0x01, 0x01, 0x00, 8]),
            None
        );
        let over = vec![0_u8; MAX_TLV_AREA_LEN.saturating_add(1)];
        assert_eq!(strict_tlvs(&over), None);
    }

    #[test]
    fn round_trip_keeps_order_and_values() -> Result<(), BridgeError> {
        let area = encode_tlvs(&[Tlv::new(0x01, b"abc"), Tlv::new(0x10, &[])])?;
        assert_eq!(area, [0x01, 0x03, 0x00, b'a', b'b', b'c', 0x10, 0x00, 0x00]);
        let list = TlvList::parse(&area)?;
        assert_eq!(list.types(), vec![0x01, 0x10]);
        assert_eq!(list.get(0x01), Some(&b"abc"[..]));
        assert_eq!(list.get(0x10), Some(&[][..]));
        assert_eq!(list.get(0x02), None);
        assert_eq!(list.len(), 2);
        Ok(())
    }

    #[test]
    fn empty_area_is_an_empty_list() -> Result<(), BridgeError> {
        let list = TlvList::parse(&[])?;
        assert!(list.is_empty());
        assert_eq!(encode_tlvs(&[])?, Vec::<u8>::new());
        Ok(())
    }

    #[test]
    fn value_past_the_end_is_truncated() {
        assert!(matches!(
            TlvList::parse(&[0x01, 0x05, 0x00, 0xAA]),
            Err(BridgeError::Truncated {
                needed: 5,
                available: 1,
                ..
            })
        ));
    }

    #[test]
    fn stray_trailing_bytes_are_truncated() {
        assert!(TlvList::parse(&[0x01, 0x00, 0x00, 0x02]).is_err());
        assert!(TlvList::parse(&[0x01, 0x00, 0x00, 0x02, 0x00]).is_err());
    }

    #[test]
    fn huge_length_field_does_not_allocate_past_the_input() {
        let parsed = TlvList::parse(&[0x01, 0xFF, 0xFF]);
        assert!(parsed.is_err_and(|e| e.is_input_error()));
    }

    #[test]
    fn duplicate_type_is_malformed() {
        assert!(matches!(
            TlvList::parse(&[0x02, 0x00, 0x00, 0x02, 0x00, 0x00]),
            Err(BridgeError::Malformed { .. })
        ));
    }

    #[test]
    fn oversized_value_or_area_is_refused_before_encoding() {
        let big = vec![0_u8; 65_536];
        assert!(matches!(
            encode_tlvs(&[Tlv::new(1, &big)]),
            Err(BridgeError::TooLong { .. })
        ));
        let max = vec![0_u8; usize::from(u16::MAX)];
        assert!(matches!(
            encode_tlvs(&[Tlv::new(1, &max), Tlv::new(2, &max)]),
            Err(BridgeError::TooLong { .. })
        ));
        let over = MAX_TLV_AREA_LEN.saturating_add(1);
        assert!(TlvList::parse(&vec![0_u8; over]).is_err());
    }
}
