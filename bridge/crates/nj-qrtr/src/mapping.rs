//! Memory map and atomic store for the ring buffer file.
//!
//! This crate is the one place of the bridge that holds `unsafe` code, so the two calls that the
//! ring buffer needs sit here, behind safe functions that check what they can:
//!
//! * [`map_file`] maps a whole regular file for reading and writing.
//! * [`store_u64_release`] stores one little-endian `u64` into a map with one atomic release
//!   store, after it checked the range and the alignment.
//!
//! The ring buffer crate keeps its own `#![deny(unsafe_code)]` and calls only these functions.

use std::fs::File;
use std::io;
use std::sync::atomic::{AtomicU64, Ordering};

use memmap2::{MmapMut, MmapOptions};

/// Why [`store_u64_release`] stored nothing.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StoreRefused {
    /// The eight bytes at the offset do not lie inside the map.
    OutOfRange,
    /// The address of the field is not a multiple of eight.
    Misaligned,
}

/// Maps the first `len` bytes of `file` for reading and writing.
///
/// The file must be a regular file of exactly `len` bytes: a different length, a directory or a
/// device is refused with an `InvalidInput` error, so the map never covers bytes past the end of
/// the file.
///
/// A map of a file stays valid only while no process makes the file shorter. The caller keeps
/// that promise: the ring buffer holds an exclusive `flock` on a file in a private directory
/// (mode 0700, file 0600), and its own code never truncates the file while the map lives.
pub fn map_file(file: &File, len: usize) -> io::Result<MmapMut> {
    let meta = file.metadata()?;
    let wanted = u64::try_from(len).map_err(|_| io::ErrorKind::InvalidInput)?;
    if !meta.is_file() || meta.len() != wanted {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "the file is not a regular file of the map length",
        ));
    }
    #[allow(unsafe_code, reason = "the one memory map of the bridge")]
    // SAFETY: the mapping covers exactly the file length, which was checked above. The file
    // sits in a private directory and the caller holds an exclusive flock on it, so no other
    // process maps or resizes it while the map lives (see the function comment). All reads of
    // the map by the caller treat its content as untrusted.
    let map = unsafe { MmapOptions::new().len(len).map_mut(file)? };
    Ok(map)
}

/// Stores `value` as little-endian at byte `offset` of `map` with one atomic 8-byte store in
/// release order, so a reader that loads the field with acquire order sees every earlier write.
///
/// Refuses an offset whose eight bytes are not inside `map` and an address that is not aligned
/// for an 8-byte atomic. The exclusive borrow of `map` makes this call the only access to the
/// bytes in this process while it runs.
pub fn store_u64_release(map: &mut [u8], offset: usize, value: u64) -> Result<(), StoreRefused> {
    let end = offset.checked_add(8).ok_or(StoreRefused::OutOfRange)?;
    let field = map.get_mut(offset..end).ok_or(StoreRefused::OutOfRange)?;
    let ptr = field.as_mut_ptr();
    if ptr.align_offset(std::mem::align_of::<AtomicU64>()) != 0 {
        return Err(StoreRefused::Misaligned);
    }
    #[allow(unsafe_code, reason = "the one atomic store into a map")]
    // SAFETY: `field` is exactly eight bytes inside the slice and `ptr` is aligned for
    // `AtomicU64` (both checked above). `map` is borrowed mutably, so no Rust reference to
    // these bytes exists while the atomic reference lives, and the cast to `*mut u64` keeps
    // the provenance of the slice.
    let cell = unsafe { AtomicU64::from_ptr(ptr.cast::<u64>()) };
    cell.store(value.to_le(), Ordering::Release);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Thirty-two bytes at an address that is a multiple of eight.
    #[repr(align(8))]
    struct Aligned([u8; 32]);

    #[test]
    fn a_store_writes_eight_little_endian_bytes() {
        let mut buffer = Aligned([0; 32]);
        let map = buffer.0.as_mut_slice();
        assert_eq!(store_u64_release(map, 8, 0x0102_0304_0506_0708), Ok(()));
        assert_eq!(map.get(8..16), Some([8_u8, 7, 6, 5, 4, 3, 2, 1].as_slice()));
        assert_eq!(map.get(..8), Some([0_u8; 8].as_slice()));
        assert_eq!(map.get(16..), Some([0_u8; 16].as_slice()));
    }

    #[test]
    fn a_store_past_the_end_is_refused() {
        let mut buffer = Aligned([0; 32]);
        let map = buffer.0.as_mut_slice();
        assert_eq!(store_u64_release(map, 32, 1), Err(StoreRefused::OutOfRange));
        assert_eq!(store_u64_release(map, 28, 1), Err(StoreRefused::OutOfRange));
        assert_eq!(
            store_u64_release(map, usize::MAX, 1),
            Err(StoreRefused::OutOfRange)
        );
    }

    #[test]
    fn a_store_at_a_misaligned_offset_is_refused() {
        let mut buffer = Aligned([0; 32]);
        let map = buffer.0.as_mut_slice();
        assert_eq!(store_u64_release(map, 4, 1), Err(StoreRefused::Misaligned));
        assert_eq!(map.get(..32), Some([0_u8; 32].as_slice()));
    }

    #[test]
    fn a_map_needs_a_file_of_exactly_the_map_length() -> io::Result<()> {
        let path = std::env::temp_dir().join(format!("nj-qrtr-mapping-{}", std::process::id()));
        let file = std::fs::OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(true)
            .open(&path)?;
        file.set_len(4096)?;
        let wrong = map_file(&file, 8192);
        assert_eq!(
            wrong.err().map(|err| err.kind()),
            Some(io::ErrorKind::InvalidInput)
        );
        let mut map = map_file(&file, 4096)?;
        assert_eq!(map.len(), 4096);
        assert_eq!(store_u64_release(&mut map, 16, 7), Ok(()));
        drop(map);
        drop(file);
        std::fs::remove_file(&path)?;
        Ok(())
    }
}
