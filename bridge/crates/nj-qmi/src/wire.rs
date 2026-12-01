//! A bounds-checked little-endian reader for untrusted bytes.
//!
//! Every read checks the remaining length first and returns [`BridgeError::Truncated`] when the
//! input is too short. Nothing here panics, indexes or does unchecked arithmetic.

use nj_core::BridgeError;

/// Reads fields from the front of a byte slice.
#[derive(Debug, Clone)]
pub(crate) struct Reader<'a> {
    rest: &'a [u8],
    what: &'static str,
}

impl<'a> Reader<'a> {
    /// Makes a reader. `what` names the item in error messages.
    pub(crate) fn new(bytes: &'a [u8], what: &'static str) -> Self {
        Self { rest: bytes, what }
    }

    /// True when every byte is read.
    pub(crate) fn is_empty(&self) -> bool {
        self.rest.is_empty()
    }

    /// Reads `n` bytes.
    pub(crate) fn bytes(&mut self, n: usize) -> Result<&'a [u8], BridgeError> {
        if n > self.rest.len() {
            return Err(BridgeError::Truncated {
                what: self.what,
                needed: n,
                available: self.rest.len(),
            });
        }
        let (head, tail) = self.rest.split_at(n);
        self.rest = tail;
        Ok(head)
    }

    /// Reads one byte.
    pub(crate) fn u8(&mut self) -> Result<u8, BridgeError> {
        let [b] = self.array::<1>()?;
        Ok(b)
    }

    /// Reads a little-endian u16.
    pub(crate) fn u16_le(&mut self) -> Result<u16, BridgeError> {
        Ok(u16::from_le_bytes(self.array::<2>()?))
    }

    /// Reads a big-endian u16.
    pub(crate) fn u16_be(&mut self) -> Result<u16, BridgeError> {
        Ok(u16::from_be_bytes(self.array::<2>()?))
    }

    /// Reads `N` bytes into an array.
    fn array<const N: usize>(&mut self) -> Result<[u8; N], BridgeError> {
        let head = self.bytes(N)?;
        let mut out = [0_u8; N];
        out.copy_from_slice(head);
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_fields_in_order() -> Result<(), BridgeError> {
        let mut r = Reader::new(&[0x01, 0x34, 0x12, 0x12, 0x34, 0xAA], "test");
        assert_eq!(r.u8()?, 0x01);
        assert_eq!(r.u16_le()?, 0x1234);
        assert_eq!(r.u16_be()?, 0x1234);
        assert_eq!(r.bytes(1)?, &[0xAA]);
        assert!(r.is_empty());
        Ok(())
    }

    #[test]
    fn short_input_is_truncated_and_reader_is_unchanged() -> Result<(), BridgeError> {
        let mut r = Reader::new(&[0x01], "test");
        assert!(matches!(
            r.u16_le(),
            Err(BridgeError::Truncated {
                needed: 2,
                available: 1,
                ..
            })
        ));
        assert!(r.bytes(usize::MAX).is_err());
        assert_eq!(r.u8()?, 0x01);
        assert!(Reader::new(&[], "test").u8().is_err());
        Ok(())
    }
}
