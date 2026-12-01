//! A reader for unaligned packed encoding rules (UPER, ITU-T X.691), as RRC uses it.
//!
//! The reader has a start and an end bit. Every read checks that the bits are there and
//! returns [`OtaError::Malformed`] when they are not, so a short or broken PDU never panics.
//! A field wider than 32 bits is never read in one call.

use crate::OtaError;

/// The most extension additions that one extension bitmap may name. A normally small length
/// can name at most 64.
pub const MAX_EXTENSIONS: usize = 64;

/// The index of a CHOICE alternative.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Alternative {
    /// An alternative of the extension root.
    Root(u32),
    /// An extension alternative. Its value was an open type, and the reader has passed it.
    Extension(u32),
}

/// Reads bits, most significant bit first, from a byte slice.
#[derive(Debug, Clone)]
pub struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
    end: usize,
}

const MALFORMED_END: OtaError = OtaError::Malformed("the PDU ends inside a field");

/// The number of bits for a constrained whole number with `values` possible values.
fn width_for(values: u64) -> u32 {
    if values <= 1 {
        0
    } else {
        64u32.saturating_sub(values.saturating_sub(1).leading_zeros())
    }
}

impl<'a> BitReader<'a> {
    /// A reader over all bits of `data`.
    pub fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            pos: 0,
            end: data.len().saturating_mul(8),
        }
    }

    /// The bits that remain.
    pub fn remaining(&self) -> usize {
        self.end.saturating_sub(self.pos)
    }

    /// The current bit position from the start of the PDU.
    pub fn position(&self) -> usize {
        self.pos
    }

    /// Reads one bit.
    pub fn bit(&mut self) -> Result<bool, OtaError> {
        if self.pos >= self.end {
            return Err(MALFORMED_END);
        }
        let index = self.pos.checked_div(8).unwrap_or(0);
        let byte = self.data.get(index).copied().ok_or(MALFORMED_END)?;
        let in_byte = u32::try_from(self.pos.checked_rem(8).unwrap_or(0)).unwrap_or(0);
        let shift = 7u32.saturating_sub(in_byte);
        self.pos = self.pos.saturating_add(1);
        Ok(byte.checked_shr(shift).unwrap_or(0) & 1 == 1)
    }

    /// Reads `n` bits (at most 32) as a whole number.
    pub fn bits(&mut self, n: u32) -> Result<u32, OtaError> {
        if n > 32 {
            return Err(OtaError::Malformed("field wider than 32 bits"));
        }
        if self.remaining() < usize::try_from(n).unwrap_or(usize::MAX) {
            return Err(MALFORMED_END);
        }
        let mut value: u64 = 0;
        for _ in 0..n {
            value = value.wrapping_shl(1) | u64::from(self.bit()?);
        }
        u32::try_from(value).map_err(|_| OtaError::Malformed("field wider than 32 bits"))
    }

    /// Passes `n` bits.
    pub fn skip(&mut self, n: usize) -> Result<(), OtaError> {
        if self.remaining() < n {
            return Err(MALFORMED_END);
        }
        self.pos = self.pos.saturating_add(n);
        Ok(())
    }

    /// Reads a constrained whole number in `lo..=hi`.
    pub fn int(&mut self, lo: i64, hi: i64) -> Result<i64, OtaError> {
        if hi < lo {
            return Err(OtaError::Malformed("empty value range"));
        }
        let span = i128::from(hi)
            .checked_sub(i128::from(lo))
            .and_then(|span| span.checked_add(1));
        let values = span
            .and_then(|span| u64::try_from(span).ok())
            .ok_or(OtaError::Malformed("value range too large"))?;
        let offset = self.bits(width_for(values))?;
        if u64::from(offset) >= values {
            return Err(OtaError::Malformed("value out of range"));
        }
        lo.checked_add(i64::from(offset))
            .ok_or(OtaError::Malformed("value out of range"))
    }

    /// Reads a constrained whole number in `0..=hi`.
    pub fn uint(&mut self, hi: u32) -> Result<u32, OtaError> {
        let value = self.int(0, i64::from(hi))?;
        u32::try_from(value).map_err(|_| OtaError::Malformed("value out of range"))
    }

    /// Reads the size of a SEQUENCE OF or a string with the constraint `lo..=hi`.
    pub fn size(&mut self, lo: u32, hi: u32) -> Result<usize, OtaError> {
        let value = self.int(i64::from(lo), i64::from(hi))?;
        usize::try_from(value).map_err(|_| OtaError::Malformed("size out of range"))
    }

    /// Reads an ENUMERATED value without an extension marker, with `count` values.
    pub fn enumerated(&mut self, count: u32) -> Result<u32, OtaError> {
        self.uint(count.saturating_sub(1))
    }

    /// Reads an ENUMERATED value with an extension marker and `root` root values.
    pub fn enumerated_ext(&mut self, root: u32) -> Result<Alternative, OtaError> {
        if self.bit()? {
            return self.normally_small().map(Alternative::Extension);
        }
        self.enumerated(root).map(Alternative::Root)
    }

    /// Reads the index of a CHOICE without an extension marker, with `count` alternatives.
    pub fn choice(&mut self, count: u32) -> Result<u32, OtaError> {
        self.uint(count.saturating_sub(1))
    }

    /// Reads the index of a CHOICE with an extension marker and `root` root alternatives. For
    /// an extension alternative, the value (an open type) is passed.
    pub fn choice_ext(&mut self, root: u32) -> Result<Alternative, OtaError> {
        if self.bit()? {
            let index = self.normally_small()?;
            self.open_type()?;
            return Ok(Alternative::Extension(index));
        }
        self.choice(root).map(Alternative::Root)
    }

    /// Reads the index of a CHOICE with an extension marker. For an extension alternative the
    /// reader of its value is returned, so that the caller can decode it.
    pub fn choice_ext_open(
        &mut self,
        root: u32,
    ) -> Result<(Alternative, Option<BitReader<'a>>), OtaError> {
        if self.bit()? {
            let index = self.normally_small()?;
            let value = self.open_type_reader()?;
            return Ok((Alternative::Extension(index), Some(value)));
        }
        Ok((self.choice(root).map(Alternative::Root)?, None))
    }

    /// Reads the presence bits of `N` optional or default components.
    pub fn presence<const N: usize>(&mut self) -> Result<[bool; N], OtaError> {
        let mut bits = [false; N];
        for bit in &mut bits {
            *bit = self.bit()?;
        }
        Ok(bits)
    }

    /// Reads a normally small non-negative whole number.
    pub fn normally_small(&mut self) -> Result<u32, OtaError> {
        if !self.bit()? {
            return self.bits(6);
        }
        // A large value: a length in octets, then the value. RRC never needs one.
        let len = self.length()?;
        if len == 0 || len > 4 {
            return Err(OtaError::Malformed("normally small number too large"));
        }
        let bits = u32::try_from(len.saturating_mul(8)).unwrap_or(u32::MAX);
        self.bits(bits)
    }

    /// Reads an unconstrained length determinant. A fragmented length is refused.
    pub fn length(&mut self) -> Result<usize, OtaError> {
        if !self.bit()? {
            return self
                .bits(7)
                .map(|v| usize::try_from(v).unwrap_or(usize::MAX));
        }
        if !self.bit()? {
            return self
                .bits(14)
                .map(|v| usize::try_from(v).unwrap_or(usize::MAX));
        }
        Err(OtaError::Unsupported("fragmented length"))
    }

    /// Passes an open type: a length in octets and that many octets.
    pub fn open_type(&mut self) -> Result<(), OtaError> {
        let octets = self.length()?;
        self.skip(octets.checked_mul(8).ok_or(MALFORMED_END)?)
    }

    /// Reads an open type and returns a reader over its octets.
    pub fn open_type_reader(&mut self) -> Result<BitReader<'a>, OtaError> {
        let octets = self.length()?;
        let bits = octets.checked_mul(8).ok_or(MALFORMED_END)?;
        if self.remaining() < bits {
            return Err(MALFORMED_END);
        }
        let inner = BitReader {
            data: self.data,
            pos: self.pos,
            end: self.pos.saturating_add(bits),
        };
        self.pos = self.pos.saturating_add(bits);
        Ok(inner)
    }

    /// Reads the extension bitmap after the root components of a SEQUENCE whose extension bit
    /// was set. Returns which additions are present.
    pub fn extension_bitmap(&mut self) -> Result<Vec<bool>, OtaError> {
        let count = usize::try_from(self.normally_small()?)
            .unwrap_or(usize::MAX)
            .saturating_add(1);
        if count > MAX_EXTENSIONS {
            return Err(OtaError::Malformed("too many extension additions"));
        }
        let mut present = Vec::with_capacity(count);
        for _ in 0..count {
            present.push(self.bit()?);
        }
        Ok(present)
    }

    /// Reads the extension additions of a SEQUENCE whose extension bit was set. Returns a
    /// reader for each present addition, in order, with its index.
    pub fn extensions(&mut self) -> Result<Vec<(usize, BitReader<'a>)>, OtaError> {
        let present = self.extension_bitmap()?;
        let mut additions = Vec::new();
        for (index, here) in present.into_iter().enumerate() {
            if here {
                additions.push((index, self.open_type_reader()?));
            }
        }
        Ok(additions)
    }

    /// Passes the extension additions of a SEQUENCE when its extension bit was set.
    pub fn skip_extensions(&mut self, extended: bool) -> Result<(), OtaError> {
        if extended {
            self.extensions()?;
        }
        Ok(())
    }

    /// Passes an OCTET STRING with the size constraint `lo..=hi`.
    pub fn skip_octets(&mut self, lo: u32, hi: u32) -> Result<(), OtaError> {
        let len = self.size(lo, hi)?;
        self.skip(len.checked_mul(8).ok_or(MALFORMED_END)?)
    }

    /// Passes an unconstrained OCTET STRING.
    pub fn skip_octets_unconstrained(&mut self) -> Result<(), OtaError> {
        self.open_type()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn widths() {
        assert_eq!(width_for(0), 0);
        assert_eq!(width_for(1), 0);
        assert_eq!(width_for(2), 1);
        assert_eq!(width_for(8), 3);
        assert_eq!(width_for(9), 4);
        assert_eq!(width_for(16384), 14);
        assert_eq!(width_for(65536), 16);
        assert_eq!(width_for(262_144), 18);
    }

    #[test]
    fn bits_and_ends() -> Result<(), OtaError> {
        let mut r = BitReader::new(&[0b1010_0000, 0xFF]);
        assert!(r.bit()?);
        assert_eq!(r.bits(3)?, 0b010);
        assert_eq!(r.bits(12)?, 0x0FF);
        assert_eq!(r.remaining(), 0);
        assert_eq!(r.bit(), Err(MALFORMED_END));
        let mut empty = BitReader::new(&[]);
        assert_eq!(empty.bits(1), Err(MALFORMED_END));
        assert_eq!(empty.bits(0)?, 0);
        assert!(BitReader::new(&[0; 8]).bits(33).is_err());
        Ok(())
    }

    #[test]
    fn constrained_numbers() -> Result<(), OtaError> {
        // -70..-22 is 49 values, 6 bits: 6 gives -64.
        let mut r = BitReader::new(&[0b0001_1000]);
        assert_eq!(r.int(-70, -22)?, -64);
        // A value past the range is malformed: 63 in 6 bits for 49 values.
        let mut r = BitReader::new(&[0b1111_1100]);
        assert!(r.int(-70, -22).is_err());
        // One value takes no bits.
        let mut r = BitReader::new(&[]);
        assert_eq!(r.int(5, 5)?, 5);
        Ok(())
    }

    #[test]
    fn lengths_and_open_types() -> Result<(), OtaError> {
        // Length 2, then two octets, then one bit.
        let mut r = BitReader::new(&[0x02, 0xAB, 0xCD, 0x80]);
        let mut inner = r.open_type_reader()?;
        assert_eq!(inner.bits(16)?, 0xABCD);
        assert!(inner.bit().is_err());
        assert!(r.bit()?);
        // A long form length: 10 then 14 bits.
        let mut r = BitReader::new(&[0x80, 0x03]);
        assert_eq!(r.length()?, 3);
        // A fragmented length is refused.
        let mut r = BitReader::new(&[0xC1]);
        assert!(r.length().is_err());
        // An open type longer than the PDU is malformed.
        let mut r = BitReader::new(&[0x05, 0x00]);
        assert!(r.open_type().is_err());
        Ok(())
    }

    #[test]
    fn extension_bitmaps() -> Result<(), OtaError> {
        // Small form, count 2 (n - 1 = 1), bitmap 01.
        let mut r = BitReader::new(&[0b0000_0010, 0b1000_0000]);
        assert_eq!(r.extension_bitmap()?, [false, true]);
        Ok(())
    }
}
