//! Sparse index from sequence number to data offset.
//!
//! The index keeps one entry for about every `stride` bytes of live records,
//! in ring order, so its seq values increase. A replay looks up the last
//! entry at or before the wanted seq and walks forward from there. The index
//! has a hard entry cap, so its memory stays bounded.

use std::collections::VecDeque;

/// The most index entries kept.
pub const INDEX_CAP: usize = 1024;
/// The smallest distance in bytes between two index entries.
const MIN_STRIDE: usize = 4096;
/// The data region is split into about this many index strides.
const STRIDES_PER_RING: usize = 256;

/// Sparse seq to offset index with a hard entry cap.
#[derive(Debug, Clone)]
pub struct SeqIndex {
    entries: VecDeque<(u64, usize)>,
    stride: usize,
}

impl SeqIndex {
    /// An empty index for a data region of `data_len` bytes.
    pub fn new(data_len: usize) -> Self {
        let stride = data_len
            .checked_div(STRIDES_PER_RING)
            .unwrap_or(0)
            .max(MIN_STRIDE);
        Self {
            entries: VecDeque::new(),
            stride,
        }
    }

    /// Notes the record `seq` at data offset `off`. Records must be noted in ring order.
    pub fn note(&mut self, seq: u64, off: usize) {
        if let Some(&(last_seq, last_off)) = self.entries.back() {
            if seq <= last_seq {
                return;
            }
            let near = off >= last_off && off.saturating_sub(last_off) < self.stride;
            if near {
                return;
            }
        }
        self.entries.push_back((seq, off));
        while self.entries.len() > INDEX_CAP {
            self.entries.pop_front();
        }
    }

    /// Drops entries for records older than `head_seq`.
    pub fn evict_below(&mut self, head_seq: u64) {
        while self.entries.front().is_some_and(|&(seq, _)| seq < head_seq) {
            self.entries.pop_front();
        }
    }

    /// Drops all entries.
    pub fn clear(&mut self) {
        self.entries.clear();
    }

    /// The last entry with seq at or before `seq`, if any.
    pub fn lookup(&self, seq: u64) -> Option<(u64, usize)> {
        let after = self.entries.partition_point(|&(s, _)| s <= seq);
        self.entries.get(after.checked_sub(1)?).copied()
    }

    /// Number of entries.
    #[cfg(test)]
    pub fn entry_count(&self) -> usize {
        self.entries.len()
    }
}

#[cfg(test)]
mod tests {
    // Test code: an overflow panic here fails the test, which is wanted.
    #![allow(clippy::arithmetic_side_effects)]
    use super::*;

    #[test]
    fn lookup_finds_last_entry_at_or_before() {
        let mut index = SeqIndex::new(4096 * 256);
        index.note(10, 0);
        index.note(20, 8192);
        index.note(30, 16384);
        assert_eq!(index.lookup(5), None);
        assert_eq!(index.lookup(10), Some((10, 0)));
        assert_eq!(index.lookup(25), Some((20, 8192)));
        assert_eq!(index.lookup(u64::MAX), Some((30, 16384)));
    }

    #[test]
    fn near_entries_are_skipped_and_wrap_is_kept() {
        let mut index = SeqIndex::new(4096 * 256);
        index.note(1, 0);
        index.note(2, 100);
        assert_eq!(index.entry_count(), 1);
        index.note(3, 8192);
        index.note(4, 0);
        assert_eq!(index.entry_count(), 3);
    }

    #[test]
    fn stale_or_duplicate_seq_is_ignored() {
        let mut index = SeqIndex::new(4096 * 256);
        index.note(5, 0);
        index.note(5, 8192);
        index.note(4, 16384);
        assert_eq!(index.entry_count(), 1);
    }

    #[test]
    fn cap_bounds_memory() {
        let mut index = SeqIndex::new(4096 * 256);
        for i in 0..(INDEX_CAP as u64 + 10) {
            index.note(i + 1, (i as usize % 2) * 8192);
        }
        assert_eq!(index.entry_count(), INDEX_CAP);
    }

    #[test]
    fn evict_below_drops_old_entries() {
        let mut index = SeqIndex::new(4096 * 256);
        index.note(1, 0);
        index.note(2, 8192);
        index.note(3, 16384);
        index.evict_below(3);
        assert_eq!(index.lookup(2), None);
        assert_eq!(index.lookup(3), Some((3, 16384)));
    }
}
