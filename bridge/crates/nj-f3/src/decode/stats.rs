//! Counters of the F3 decoder.

use std::collections::BTreeMap;

use crate::decode::render::ArgMatch;

/// Counters for one F3 frame type (`0x99` or `0x9D` text).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct TypeStats {
    /// Well-formed frames of this type that gave a record.
    pub frames: u64,
    /// Frames whose hash has a row with text (a hit).
    pub hits: u64,
    /// Frames whose hash has a stripped row (no text in the image).
    pub stripped: u64,
    /// Frames whose hash has no row in the section that serves this type.
    pub misses: u64,
    /// Hits where each conversion took one argument and none was left over.
    pub args_equal: u64,
    /// Hits where each conversion took one argument and arguments were left over.
    pub args_extra: u64,
    /// Hits where at least one conversion had no argument (rendered as `?`).
    pub args_missing: u64,
    /// Hits whose format has a conversion with an unknown slot layout.
    pub slot_layout_unknown: u64,
}

impl TypeStats {
    /// Hits where no conversion lacked an argument: the pass rule for argument decoding.
    pub fn hits_without_missing_args(&self) -> u64 {
        self.hits.saturating_sub(self.args_missing)
    }

    pub(crate) fn count_hit(&mut self, arg_match: ArgMatch) {
        bump(&mut self.hits);
        match arg_match {
            ArgMatch::Equal => bump(&mut self.args_equal),
            ArgMatch::Extra => bump(&mut self.args_extra),
            ArgMatch::Missing => bump(&mut self.args_missing),
            ArgMatch::SlotLayoutUnknown => bump(&mut self.slot_layout_unknown),
        }
    }
}

/// Counters of the F3 decoder since it was made. All counters saturate.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct DecodeStats {
    /// `0x99` compact messages.
    pub compact: TypeStats,
    /// `0x9D` text messages.
    pub mtrace: TypeStats,
    /// Frames shorter than their header. Dropped.
    pub truncated: u64,
    /// Frames whose length does not match their argument count, and clock records that are
    /// not 20 bytes. Dropped.
    pub malformed: u64,
    /// `0x99` frames with header bytes never seen (unknown version). Dropped.
    pub unknown_version: u64,
    /// `0x9D` blob frames (variant `0xE9`). Skipped: not F3 text.
    pub blobs: u64,
    /// `0x9D` clock records (variant `0x0D`). Used to pair the clocks.
    pub clock_records: u64,
    /// `0x9D` frames with any other variant byte, per variant. Skipped.
    pub unknown_variants: BTreeMap<u8, u64>,
    /// `0x99` frames whose selector names no database (or more than one). Kept raw.
    pub unknown_selector: u64,
    /// Records emitted raw because F3 decoding is off.
    pub raw_only: u64,
    /// Modem restarts: a backward step of more than one second in the `0x9D` tick or in the
    /// `0x99` DIAG time.
    pub restarts: u64,
    /// `0x9D` frames whose hash has an Mtrace row in more than one database. They are decoded
    /// with the first database in set order (main database first).
    pub mtrace_ambiguous: u64,
}

impl DecodeStats {
    /// Every F3 record the decoder emitted.
    pub fn f3_total(&self) -> u64 {
        self.compact.frames.saturating_add(self.mtrace.frames)
    }

    /// Records with a stripped row.
    pub fn f3_stripped(&self) -> u64 {
        self.compact.stripped.saturating_add(self.mtrace.stripped)
    }

    /// Records with text.
    pub fn f3_hits(&self) -> u64 {
        self.compact.hits.saturating_add(self.mtrace.hits)
    }

    /// The sum of the per-variant unknown-variant counts.
    pub fn unknown_variant_total(&self) -> u64 {
        self.unknown_variants
            .values()
            .fold(0u64, |total, count| total.saturating_add(*count))
    }

    pub(crate) fn count_unknown_variant(&mut self, variant: u8) {
        bump(self.unknown_variants.entry(variant).or_insert(0));
    }
}

/// Adds one to a counter, saturating.
pub(crate) fn bump(counter: &mut u64) {
    *counter = counter.saturating_add(1);
}
