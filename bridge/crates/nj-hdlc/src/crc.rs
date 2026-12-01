//! CRC-16/X.25: reflected polynomial `0x8408` (`0x1021` normal form),
//! init `0xFFFF`, xorout `0xFFFF`. The check value of `"123456789"` is
//! `0x906E`. The `crc` crate catalogues this algorithm as
//! `CRC_16_IBM_SDLC`, which is the same parameter set.

use crc::{CRC_16_IBM_SDLC, Crc};

/// Table-driven CRC-16/X.25 engine. Use [`Crc::digest`] to checksum data
/// that arrives in parts.
pub const X25: Crc<u16> = Crc::<u16>::new(&CRC_16_IBM_SDLC);

/// Returns the CRC-16/X.25 of `data`.
#[must_use]
pub fn crc16_x25(data: &[u8]) -> u16 {
    X25.checksum(data)
}

#[cfg(test)]
mod tests {
    use super::crc16_x25;

    #[test]
    fn check_value() {
        assert_eq!(crc16_x25(b"123456789"), 0x906E);
    }

    #[test]
    fn digest_in_parts_matches_one_shot() {
        let mut digest = super::X25.digest();
        digest.update(b"1234");
        digest.update(b"56789");
        assert_eq!(digest.finalize(), 0x906E);
    }
}
