//! Crash markers and crash snapshots.
//!
//! When the modem crashes, the bridge keeps the evidence of the 60 s before the crash in a
//! separate file, `<state dir>/crash/<ts>.njr`, so that it survives when the main ring wraps.
//! The app fetches these files with `RingDrain` (`kind=crash_snapshot`).
//!
//! # Rules
//!
//! * Each crash gets its own [`CrashMarker`] (seq, time, state before the crash) and its own
//!   snapshot file. The marker is in the file header. The owner of the main ring can also
//!   append it there with kind [`CRASH_MARKER_KIND`].
//! * A snapshot holds the records of the 60 s before the crash ([`WINDOW_NS`]) with a seq below
//!   the marker seq.
//! * Each record is copied into at most one snapshot. When a crash comes less than 60 s after
//!   the previous one, its snapshot starts after the last record of the previous snapshot.
//! * A snapshot file is at most [`MAX_SNAPSHOT_BYTES`]. When the window holds more, the oldest
//!   records are left out and counted.
//! * The directory keeps the newest [`KEEP_SNAPSHOTS`] files. Older files are deleted.
//!
//! # File format (little-endian)
//!
//! ```text
//! offset size field
//!   0    4    magic "NJCS"
//!   4    4    version (1)
//!   8    8    marker seq
//!  16    8    marker ts, CLOCK_BOOTTIME ns
//!  24    1    state before the crash (0 unknown, 1 running, 2 offline, 3 crashed)
//!  25    3    zero
//!  28    4    record count
//!  32    8    first record seq (0 when there is no record)
//!  40    8    last record seq (0 when there is no record)
//!  48    ...  records: seq u64, ts u64, kind u16, payload length u32, payload
//!  end-4 4    CRC-32C of every byte before it
//! ```
//!
//! A file is written to a temporary name, synced and then renamed, so a crash of the bridge
//! leaves a complete file or no file. Readers check the size limit, the magic, the version, the
//! CRC and every length before they use a byte.

mod file;
mod window;
mod writer;

pub use file::{
    FILE_HEADER_LEN, FILE_TRAILER_LEN, MAGIC, RECORD_HEADER_LEN, Snapshot, VERSION,
    decode_snapshot, encode_snapshot,
};
pub use window::{RecordWindow, ring_window};
pub use writer::{CrashWriter, SnapshotInfo, WriteOutcome, list_snapshots, read_snapshot};

/// Name of the snapshot directory inside the bridge state directory.
pub const CRASH_DIR: &str = "crash";

/// File name extension of a snapshot.
pub const SNAPSHOT_EXT: &str = "njr";

/// Largest snapshot file, header and CRC included: 8 MiB.
pub const MAX_SNAPSHOT_BYTES: usize = 8_388_608;

/// Snapshots kept in the directory.
pub const KEEP_SNAPSHOTS: usize = 8;

/// The time before a crash that a snapshot covers: 60 s.
pub const WINDOW_NS: u64 = 60_000_000_000;

/// Ring record kind of an encoded [`CrashMarker`].
pub const CRASH_MARKER_KIND: u16 = 0x0C01;

/// Length of an encoded [`CrashMarker`].
pub const MARKER_LEN: usize = 17;

/// The modem state before a crash.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum FromState {
    /// Not known.
    #[default]
    Unknown,
    /// The modem ran.
    Running,
    /// The modem was off.
    Offline,
    /// The modem had crashed already.
    Crashed,
}

impl FromState {
    /// The file code of the state.
    pub const fn code(self) -> u8 {
        match self {
            Self::Unknown => 0,
            Self::Running => 1,
            Self::Offline => 2,
            Self::Crashed => 3,
        }
    }

    /// The state of a file code. An unknown code reads as [`FromState::Unknown`].
    pub const fn from_code(code: u8) -> Self {
        match code {
            1 => Self::Running,
            2 => Self::Offline,
            3 => Self::Crashed,
            _ => Self::Unknown,
        }
    }
}

/// The marker of one modem crash.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CrashMarker {
    /// The seq of the crash record. Records of the snapshot have a lower seq.
    pub seq: u64,
    /// When the crash was seen, `CLOCK_BOOTTIME` ns.
    pub ts_elapsed_ns: u64,
    /// The modem state before the crash.
    pub from_state: FromState,
}

impl CrashMarker {
    /// The ring payload of the marker: seq u64, ts u64, state u8, little-endian.
    pub fn encode(&self) -> [u8; MARKER_LEN] {
        let mut out = [0u8; MARKER_LEN];
        let (seq, rest) = out.split_at_mut(8);
        seq.copy_from_slice(&self.seq.to_le_bytes());
        let (ts, state) = rest.split_at_mut(8);
        ts.copy_from_slice(&self.ts_elapsed_ns.to_le_bytes());
        if let Some(byte) = state.first_mut() {
            *byte = self.from_state.code();
        }
        out
    }

    /// Reads a marker payload. `None` when the length is not [`MARKER_LEN`].
    pub fn decode(bytes: &[u8]) -> Option<Self> {
        let bytes: &[u8; MARKER_LEN] = bytes.try_into().ok()?;
        let (seq, rest) = bytes.split_first_chunk::<8>()?;
        let (ts, state) = rest.split_first_chunk::<8>()?;
        Some(Self {
            seq: u64::from_le_bytes(*seq),
            ts_elapsed_ns: u64::from_le_bytes(*ts),
            from_state: FromState::from_code(*state.first()?),
        })
    }

    /// The first time inside the snapshot window of this crash.
    pub fn window_start_ns(&self) -> u64 {
        self.ts_elapsed_ns.saturating_sub(WINDOW_NS)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn marker_round_trips() {
        let marker = CrashMarker {
            seq: 0x0102_0304_0506_0708,
            ts_elapsed_ns: 99,
            from_state: FromState::Running,
        };
        let bytes = marker.encode();
        assert_eq!(bytes.first(), Some(&0x08));
        assert_eq!(bytes.last(), Some(&1));
        assert_eq!(CrashMarker::decode(&bytes), Some(marker));
        assert_eq!(CrashMarker::decode(&bytes[..16]), None);
        assert_eq!(CrashMarker::decode(&[0; 18]), None);
    }

    #[test]
    fn state_codes_round_trip_and_unknown_codes_stay_unknown() {
        for state in [
            FromState::Unknown,
            FromState::Running,
            FromState::Offline,
            FromState::Crashed,
        ] {
            assert_eq!(FromState::from_code(state.code()), state);
        }
        assert_eq!(FromState::from_code(200), FromState::Unknown);
    }

    #[test]
    fn window_start_never_goes_below_zero() {
        let early = CrashMarker {
            seq: 1,
            ts_elapsed_ns: 5,
            from_state: FromState::Unknown,
        };
        assert_eq!(early.window_start_ns(), 0);
        let late = CrashMarker {
            ts_elapsed_ns: 61_000_000_000,
            ..early
        };
        assert_eq!(late.window_start_ns(), 1_000_000_000);
    }
}
