//! Crash-consistent ring buffer in a memory-mapped file.
//!
//! The ring keeps raw frames and decoded records in `<state dir>/ring/ring.bin`.
//! The file has a fixed size (64 MiB by default, 16 to 256 MiB from the
//! profile) and mode `0600`. It never grows, and the in-memory state has hard
//! caps, so disk and memory use are bounded.
//!
//! # Overwrite policy
//!
//! When the ring is full, an append overwrites the oldest records. This is the
//! only policy. Each overwritten record adds to
//! [`RingStats::overwritten_records`] and its payload length to
//! [`RingStats::overwritten_bytes`]. A replay that asks for an overwritten
//! seq gets a [`ReplayGap`] first, and the caller sends a monitoring gap
//! event before the records.
//!
//! # Crash consistency
//!
//! The file is a shared memory map, so every store reaches the kernel page
//! cache at once and survives the death of the process. An append makes its
//! stores in this order:
//!
//! 1. If the record does not fit before the end of the data region, a wrap
//!    marker at the write position, then zeros from the marker to the end of
//!    the data region.
//! 2. The record bytes, with a CRC-32C that a per-ring salt seeds.
//! 3. `commit_seq` in the header (an atomic 8-byte store with release order).
//! 4. `write_off` in the header (also atomic, release order).
//!
//! A kill can stop this sequence at any point. When the ring opens again, the
//! recovery scan keeps every committed record, drops at most the one
//! uncommitted record (and clears its bytes), and the next seq is
//! `commit_seq + 1`. Records that the interrupted append already overwrote
//! are counted as overwritten, as they would be after a complete append.
//!
//! # Flush policy and power loss
//!
//! An append never calls `msync`, so it stays fast. The page cache keeps the
//! data through a crash of the bridge, but power loss or a kernel crash can
//! lose pages that were not written back, in any order. [`Ring::sync`]
//! writes the map back to storage. The code that owns the ring (the bridge
//! wiring) must call it at a fixed interval and on shutdown. A header
//! rewrite (create, clear, wipe) syncs by itself.
//!
//! After power loss the header page can be older than data pages. Recovery
//! then clears every valid entry with a seq above the header `commit_seq`,
//! so no seq appears twice when appends use those seqs again. The recovery
//! scan accepts any file content without a panic: it keeps the records that
//! pass their checksums and skips the rest.
//!
//! # Concurrency
//!
//! One [`Ring`] value is the only writer. An exclusive `flock` on the file
//! stops a second ring on the same file, also from another process. To share
//! one ring between threads, put it in a mutex. A replay copies a bounded
//! batch out, so it holds such a mutex only for a short time.

mod error;
mod index;
mod layout;
mod recover;

use std::fs::{DirBuilder, File, Permissions};
use std::io::ErrorKind;
use std::os::unix::fs::{DirBuilderExt, FileExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering, fence};

use memmap2::MmapMut;
use rustix::fs::{FlockOperation, Mode, OFlags};

pub use error::RingError;
pub use layout::{
    ENTRY_HEADER_LEN, HEADER_LEN, MAGIC, MAX_PAYLOAD_LEN, MIN_ENTRY_LEN, VERSION, WRAP_KIND,
};

use index::SeqIndex;
use layout::{
    HEADER_FIELDS_LEN, OFF_COMMIT_SEQ, OFF_WRITE_OFF, decode_header, encode_entry,
    encode_header_body, entry_len, is_aligned, new_salt, parse_entry, wraps_here, write_magic,
};
use recover::{Scan, ScanInput};

/// Name of the ring directory inside the bridge state directory.
pub const RING_DIR: &str = "ring";
/// Name of the ring file inside [`RING_DIR`].
pub const RING_FILE: &str = "ring.bin";
/// One MiB in bytes.
const MIB: u64 = 1_048_576;
/// Default ring size: 64 MiB.
pub const DEFAULT_CAPACITY_BYTES: u64 = 67_108_864;
/// Smallest ring size that a profile can ask for, in MiB.
pub const MIN_PROFILE_MIB: u32 = 16;
/// Largest ring size that a profile can ask for, in MiB.
pub const MAX_PROFILE_MIB: u32 = 256;
/// Smallest ring size in bytes. Profiles use [`MIN_PROFILE_MIB`]. Smaller
/// rings exist for tests and crash snapshots.
pub const MIN_CAPACITY_BYTES: u64 = 8192;
/// Largest ring size in bytes (256 MiB).
pub const MAX_CAPACITY_BYTES: u64 = 268_435_456;
/// The ring size must be a multiple of this many bytes.
const CAPACITY_GRANULE_MASK: u64 = 4095;
/// `write_off` value while the data region is being cleared. It is never a
/// valid offset, so a kill during a wipe makes the next open clear the ring
/// again.
const WIPE_PENDING: u64 = u64::MAX;
/// Size of the zero buffer for clearing the file.
const ZERO_CHUNK: usize = 1_048_576;

/// Size settings of a ring.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RingConfig {
    capacity_bytes: u64,
}

impl Default for RingConfig {
    fn default() -> Self {
        Self {
            capacity_bytes: DEFAULT_CAPACITY_BYTES,
        }
    }
}

impl RingConfig {
    /// The ring size from the profile. `None` gives the default of 64 MiB.
    ///
    /// # Errors
    ///
    /// [`RingError::InvalidProfileSize`] when the size is outside 16 to 256 MiB.
    pub fn from_profile_mib(mib: Option<u32>) -> Result<Self, RingError> {
        let Some(mib) = mib else {
            return Ok(Self::default());
        };
        if !(MIN_PROFILE_MIB..=MAX_PROFILE_MIB).contains(&mib) {
            return Err(RingError::InvalidProfileSize { mib });
        }
        let capacity_bytes = u64::from(mib)
            .checked_mul(MIB)
            .ok_or(RingError::InvalidProfileSize { mib })?;
        Ok(Self { capacity_bytes })
    }

    /// A ring size in bytes.
    ///
    /// # Errors
    ///
    /// [`RingError::InvalidCapacity`] when the size is outside
    /// [`MIN_CAPACITY_BYTES`] to [`MAX_CAPACITY_BYTES`] or not a multiple of 4096.
    pub fn with_capacity_bytes(bytes: u64) -> Result<Self, RingError> {
        let in_range = (MIN_CAPACITY_BYTES..=MAX_CAPACITY_BYTES).contains(&bytes);
        if !in_range || bytes & CAPACITY_GRANULE_MASK != 0 {
            return Err(RingError::InvalidCapacity { bytes });
        }
        Ok(Self {
            capacity_bytes: bytes,
        })
    }

    /// The file size in bytes, header included.
    pub fn capacity_bytes(&self) -> u64 {
        self.capacity_bytes
    }
}

/// Why the ring was set up again and its old content dropped.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReinitReason {
    /// Magic, version, header checksum or data length did not match.
    HeaderInvalid,
    /// The header identity was valid, but `write_off` was not a valid offset.
    /// A wipe that a kill stopped also gives this reason.
    MutableFieldsInvalid,
    /// The file had a different size from the configured capacity.
    SizeChanged {
        /// The old file size.
        old_len: u64,
    },
}

/// What [`Ring::open`] found.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OpenOutcome {
    /// No ring file was there. A new one was made.
    Created,
    /// The existing ring was recovered.
    Recovered,
    /// The existing ring could not be used and was cleared.
    Reinitialized(ReinitReason),
}

/// Result of opening a ring.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RecoveryReport {
    /// What the open found.
    pub outcome: OpenOutcome,
    /// Number of records kept.
    pub records_kept: u64,
    /// Seq of the oldest kept record.
    pub oldest_seq: Option<u64>,
    /// Seq of the newest kept record.
    pub newest_seq: Option<u64>,
    /// Seq that the next append gets.
    pub next_seq: u64,
    /// True when complete entries with a seq above the header `commit_seq`
    /// were found and cleared (an uncommitted record after a kill, or newer
    /// pages after power loss).
    pub uncommitted_tail_dropped: bool,
    /// Bytes skipped inside the live region because they were corrupt.
    pub corrupt_bytes_skipped: u64,
}

/// Counters since this ring was opened. All counters saturate.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct RingStats {
    /// Records appended.
    pub appended: u64,
    /// Old records overwritten to make room.
    pub overwritten_records: u64,
    /// Payload bytes of the overwritten records.
    pub overwritten_bytes: u64,
    /// Appends refused because the payload was too long.
    pub rejected_too_large: u64,
    /// Appends refused because the kind is reserved.
    pub rejected_reserved_kind: u64,
    /// Entries with a seq above the header `commit_seq` that recovery cleared.
    pub uncommitted_tail_dropped: u64,
    /// Bytes skipped as corrupt by the recovery scan at open and by appends
    /// that found a bad entry while they evicted old records.
    pub corrupt_bytes_skipped: u64,
    /// Reads that skipped a corrupt entry inside the live region.
    pub read_bad_entries_skipped: u64,
    /// Wrap markers written.
    pub wraps: u64,
    /// Times the ring was cleared because the file could not be used.
    pub reinitialized: u64,
    /// Wipes that the app asked for.
    pub wipes: u64,
}

/// One record, copied out of the ring.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RingRecord {
    /// Sequence number.
    pub seq: u64,
    /// `CLOCK_BOOTTIME` nanoseconds that the writer gave.
    pub ts_elapsed_ns: u64,
    /// Record kind.
    pub kind: u16,
    /// Record payload.
    pub payload: Vec<u8>,
}

/// Records between the requested seq and the oldest kept record are lost.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReplayGap {
    /// The seq that the reader asked for.
    pub requested_from: u64,
    /// The oldest seq that the ring still has. `None` when the ring is empty.
    pub oldest_kept: Option<u64>,
}

/// One batch of a replay.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReplayBatch {
    /// Set when records were lost before this batch. The caller sends a
    /// monitoring gap event before the records of this batch.
    pub gap: Option<ReplayGap>,
    /// Records in seq order.
    pub records: Vec<RingRecord>,
    /// The `from_seq` for the next batch.
    pub next_seq: u64,
}

/// Result of the header check in [`Ring::open`].
enum HeaderCheck {
    /// The ring can be recovered with these header values.
    Usable {
        salt: u64,
        write_off: usize,
        commit_seq: u64,
    },
    /// The ring must be cleared. `seed` becomes the new `commit_seq`.
    Reinit { reason: ReinitReason, seed: u64 },
}

/// A crash-consistent ring buffer in a memory-mapped file.
#[derive(Debug)]
pub struct Ring {
    /// Holds the descriptor and the `flock`. The lock goes when this closes.
    file: File,
    map: MmapMut,
    path: PathBuf,
    capacity: u64,
    data_len: usize,
    max_payload: usize,
    salt: u64,
    write_off: usize,
    commit_seq: u64,
    head_off: usize,
    head_seq: u64,
    tail_seq: u64,
    live_records: u64,
    index: SeqIndex,
    stats: RingStats,
}

fn rustix_err(e: rustix::io::Errno) -> RingError {
    RingError::Io(std::io::Error::from(e))
}

/// Makes `dir` with mode `0700` if it is missing. Refuses a symbolic link.
fn ensure_private_dir(dir: &Path) -> Result<(), RingError> {
    match DirBuilder::new().mode(0o700).create(dir) {
        Ok(()) => {}
        Err(e) if e.kind() == ErrorKind::AlreadyExists => {}
        Err(e) => return Err(RingError::Io(e)),
    }
    let meta = std::fs::symlink_metadata(dir)?;
    if meta.file_type().is_symlink() || !meta.is_dir() {
        return Err(RingError::NotRegular);
    }
    std::fs::set_permissions(dir, Permissions::from_mode(0o700))?;
    Ok(())
}

/// Writes zeros to the file range `[from, to)`. Writing, not a sparse hole,
/// makes the file system give the blocks now, so a full disk shows as an
/// error here and never as a fault when the map is written later.
fn zero_fill(file: &File, from: u64, to: u64) -> Result<(), RingError> {
    let span = to.saturating_sub(from);
    let zeros = vec![0u8; usize::try_from(span).unwrap_or(ZERO_CHUNK).min(ZERO_CHUNK)];
    let mut off = from;
    while off < to {
        let left = to.checked_sub(off).ok_or(RingError::Layout)?;
        let n = usize::try_from(left)
            .unwrap_or(zeros.len())
            .min(zeros.len());
        let chunk = zeros.get(..n).ok_or(RingError::Layout)?;
        file.write_all_at(chunk, off)?;
        off = off
            .checked_add(u64::try_from(n).map_err(|_| RingError::Layout)?)
            .ok_or(RingError::Layout)?;
    }
    Ok(())
}

/// Reads the seed `commit_seq` from an old header (see `Header::seed`), else 0.
fn read_seed(file: &File, len: u64) -> u64 {
    let Ok(fields_len) = u64::try_from(HEADER_FIELDS_LEN) else {
        return 0;
    };
    if len < fields_len {
        return 0;
    }
    let mut buf = [0u8; HEADER_FIELDS_LEN];
    if file.read_exact_at(&mut buf, 0).is_err() {
        return 0;
    }
    decode_header(&buf).map_or(0, |h| h.seed())
}

impl Ring {
    /// Opens or makes the ring at `<state_dir>/ring/ring.bin` and recovers it.
    ///
    /// `state_dir` must exist. The ring directory gets mode `0700` and the
    /// file mode `0600`. Symbolic links are refused. A file of another size
    /// than `config` asks for is cleared and set to the new size.
    ///
    /// # Errors
    ///
    /// [`RingError::Locked`] when another ring has the file open,
    /// [`RingError::NotRegular`] for a symbolic link or wrong file type, and
    /// [`RingError::Io`] for file system errors (for example a full disk).
    pub fn open(state_dir: &Path, config: RingConfig) -> Result<(Ring, RecoveryReport), RingError> {
        let capacity = config.capacity_bytes;
        let cap_usize = usize::try_from(capacity)
            .map_err(|_| RingError::InvalidCapacity { bytes: capacity })?;
        let data_len = cap_usize
            .checked_sub(HEADER_LEN)
            .filter(|&d| d >= MIN_ENTRY_LEN)
            .ok_or(RingError::InvalidCapacity { bytes: capacity })?;
        let max_payload = MAX_PAYLOAD_LEN.min(data_len.saturating_sub(MIN_ENTRY_LEN));

        let dir = state_dir.join(RING_DIR);
        ensure_private_dir(&dir)?;
        let path = dir.join(RING_FILE);
        let mode = Mode::RUSR | Mode::WUSR;
        let flags = OFlags::RDWR | OFlags::CREATE | OFlags::NOFOLLOW | OFlags::CLOEXEC;
        let fd = rustix::fs::open(&path, flags, mode).map_err(rustix_err)?;
        match rustix::fs::flock(&fd, FlockOperation::NonBlockingLockExclusive) {
            Ok(()) => {}
            Err(e) if e == rustix::io::Errno::WOULDBLOCK => return Err(RingError::Locked),
            Err(e) => return Err(rustix_err(e)),
        }
        rustix::fs::fchmod(&fd, mode).map_err(rustix_err)?;
        let file = File::from(fd);
        let meta = file.metadata()?;
        if !meta.is_file() {
            return Err(RingError::NotRegular);
        }

        let old_len = meta.len();
        let fresh = if old_len == capacity {
            None
        } else {
            let seed = read_seed(&file, old_len);
            file.set_len(capacity)?;
            // Keep the old header page. Its data_len no longer matches, so a
            // kill before the new header is written makes the next open clear
            // the ring again, seeded from the old commit_seq. Bytes past the
            // old length are written too, so no page of the file is a hole.
            let header_len = u64::try_from(HEADER_LEN).map_err(|_| RingError::Layout)?;
            zero_fill(&file, old_len.min(header_len), capacity)?;
            file.sync_all()?;
            let outcome = if old_len == 0 {
                OpenOutcome::Created
            } else {
                OpenOutcome::Reinitialized(ReinitReason::SizeChanged { old_len })
            };
            Some((seed, outcome))
        };

        // The file length was just checked or set. The file sits in a 0700 directory with mode
        // 0600 and this process holds an exclusive flock on it, so no other ring maps or
        // resizes it while the map lives. The ring never truncates the file while mapped. All
        // reads of the map treat its content as untrusted.
        let map = nj_qrtr::mapping::map_file(&file, cap_usize)?;
        if map.as_ptr().align_offset(std::mem::align_of::<AtomicU64>()) != 0 {
            return Err(RingError::MapMisaligned);
        }

        let mut ring = Ring {
            file,
            map,
            path,
            capacity,
            data_len,
            max_payload,
            salt: 0,
            write_off: 0,
            commit_seq: 0,
            head_off: 0,
            head_seq: 0,
            tail_seq: 0,
            live_records: 0,
            index: SeqIndex::new(data_len),
            stats: RingStats::default(),
        };

        let mut tail_dropped = false;
        let mut corrupt = 0;
        let outcome = if let Some((seed, outcome)) = fresh {
            ring.write_header(seed)?;
            if outcome != OpenOutcome::Created {
                ring.stats.reinitialized = ring.stats.reinitialized.saturating_add(1);
            }
            outcome
        } else {
            match ring.validate_header()? {
                HeaderCheck::Usable {
                    salt,
                    write_off,
                    commit_seq,
                } => {
                    ring.salt = salt;
                    ring.write_off = write_off;
                    ring.commit_seq = commit_seq;
                    let (salt, max_payload) = (ring.salt, ring.max_payload);
                    let cleared = recover::clear_newer_entries(
                        ring.data_mut(),
                        salt,
                        max_payload,
                        commit_seq,
                    );
                    tail_dropped = cleared > 0;
                    if tail_dropped {
                        // Make the clearing durable before any append reuses those seqs.
                        ring.sync()?;
                    }
                    let scan = ring.run_scan();
                    corrupt = scan.corrupt_bytes;
                    if scan.write_off != write_off {
                        ring.store_header_u64(OFF_WRITE_OFF, scan.write_off as u64)?;
                    }
                    ring.apply_scan(&scan);
                    ring.stats.uncommitted_tail_dropped =
                        ring.stats.uncommitted_tail_dropped.saturating_add(cleared);
                    ring.stats.corrupt_bytes_skipped =
                        ring.stats.corrupt_bytes_skipped.saturating_add(corrupt);
                    OpenOutcome::Recovered
                }
                HeaderCheck::Reinit { reason, seed } => {
                    ring.reset(seed)?;
                    ring.stats.reinitialized = ring.stats.reinitialized.saturating_add(1);
                    OpenOutcome::Reinitialized(reason)
                }
            }
        };

        let report = RecoveryReport {
            outcome,
            records_kept: ring.live_records,
            oldest_seq: ring.oldest_seq(),
            newest_seq: ring.newest_seq(),
            next_seq: ring.commit_seq.saturating_add(1),
            uncommitted_tail_dropped: tail_dropped,
            corrupt_bytes_skipped: corrupt,
        };
        Ok((ring, report))
    }

    /// Checks the header of an existing file of the right size.
    fn validate_header(&self) -> Result<HeaderCheck, RingError> {
        let fields = self.map.get(..HEADER_FIELDS_LEN).ok_or(RingError::Layout)?;
        let h = decode_header(fields).ok_or(RingError::Layout)?;
        if !h.identity_ok() || usize::try_from(h.data_len).ok() != Some(self.data_len) {
            return Ok(HeaderCheck::Reinit {
                reason: ReinitReason::HeaderInvalid,
                seed: h.seed(),
            });
        }
        let write_off = usize::try_from(h.write_off)
            .ok()
            .filter(|&w| w <= self.data_len && is_aligned(w) && !wraps_here(self.data_len, w));
        Ok(match write_off {
            Some(write_off) => HeaderCheck::Usable {
                salt: h.salt,
                write_off,
                commit_seq: h.commit_seq,
            },
            None => HeaderCheck::Reinit {
                reason: ReinitReason::MutableFieldsInvalid,
                seed: h.commit_seq,
            },
        })
    }

    /// The data region of the map.
    fn data(&self) -> &[u8] {
        self.map.get(HEADER_LEN..).unwrap_or_default()
    }

    /// The data region of the map, writable.
    fn data_mut(&mut self) -> &mut [u8] {
        self.map.get_mut(HEADER_LEN..).unwrap_or_default()
    }

    fn parse(&self, off: usize, max_seq: u64) -> Option<layout::Entry> {
        parse_entry(self.data(), off, self.salt, self.max_payload, max_seq)
    }

    /// Stores one mutable header field as one atomic 8-byte store with release order.
    fn store_header_u64(&mut self, field_off: usize, value: u64) -> Result<(), RingError> {
        if field_off != OFF_WRITE_OFF && field_off != OFF_COMMIT_SEQ {
            return Err(RingError::Layout);
        }
        // `field_off` is 8 or 16, inside the header page. The store checks the range and the
        // alignment again. `&mut self` makes this the only access to the map in this process,
        // and the flock keeps other rings off the file.
        nj_qrtr::mapping::store_u64_release(&mut self.map, field_off, value).map_err(|refused| {
            match refused {
                nj_qrtr::mapping::StoreRefused::OutOfRange => RingError::Layout,
                nj_qrtr::mapping::StoreRefused::Misaligned => RingError::MapMisaligned,
            }
        })
    }

    /// Writes a new header for an empty ring with seq `seed` as `commit_seq`
    /// and a new salt. The data region must already be zero.
    fn write_header(&mut self, seed: u64) -> Result<(), RingError> {
        let salt = new_salt();
        let data_len = u64::try_from(self.data_len).map_err(|_| RingError::Layout)?;
        {
            let header = self.map.get_mut(..HEADER_LEN).ok_or(RingError::Layout)?;
            header
                .get_mut(HEADER_FIELDS_LEN..)
                .ok_or(RingError::Layout)?
                .fill(0);
            encode_header_body(header, data_len, salt, seed, WIPE_PENDING)
                .ok_or(RingError::Layout)?;
            fence(Ordering::SeqCst);
            write_magic(header).ok_or(RingError::Layout)?;
        }
        fence(Ordering::SeqCst);
        self.store_header_u64(OFF_WRITE_OFF, 0)?;
        self.map.flush_range(0, HEADER_LEN)?;
        self.salt = salt;
        self.write_off = 0;
        self.commit_seq = seed;
        self.clear_live(0);
        Ok(())
    }

    /// Clears the whole file and writes a new header with `commit_seq = seed`.
    ///
    /// `write_off` is set to an invalid value first, so a kill during the
    /// clearing makes the next open clear the ring again.
    fn reset(&mut self, seed: u64) -> Result<(), RingError> {
        self.store_header_u64(OFF_WRITE_OFF, WIPE_PENDING)?;
        self.map.flush_range(0, HEADER_LEN)?;
        let header_len = u64::try_from(HEADER_LEN).map_err(|_| RingError::Layout)?;
        zero_fill(&self.file, header_len, self.capacity)?;
        self.file.sync_all()?;
        self.write_header(seed)
    }

    /// Sets the data range `[off, off + len)` to zero.
    fn clear_data(&mut self, off: usize, len: usize) -> Result<(), RingError> {
        let end = off.checked_add(len).ok_or(RingError::Layout)?;
        self.data_mut()
            .get_mut(off..end)
            .ok_or(RingError::Layout)?
            .fill(0);
        Ok(())
    }

    /// Marks the ring as empty with the head at `write_off`.
    fn clear_live(&mut self, write_off: usize) {
        self.head_off = write_off;
        self.head_seq = 0;
        self.tail_seq = 0;
        self.live_records = 0;
        self.index.clear();
    }

    fn scan_input(&self) -> ScanInput<'_> {
        ScanInput {
            data: self.data(),
            salt: self.salt,
            max_payload: self.max_payload,
            write_off: self.write_off,
            commit_seq: self.commit_seq,
        }
    }

    fn run_scan(&mut self) -> Scan {
        let input = ScanInput {
            data: self.map.get(HEADER_LEN..).unwrap_or_default(),
            salt: self.salt,
            max_payload: self.max_payload,
            write_off: self.write_off,
            commit_seq: self.commit_seq,
        };
        recover::scan(&input, &mut self.index)
    }

    fn apply_scan(&mut self, scan: &Scan) {
        self.write_off = scan.write_off;
        self.head_off = scan.head_off;
        self.head_seq = scan.head_seq;
        self.tail_seq = scan.tail_seq;
        self.live_records = scan.live_records;
    }

    /// Moves the head to the record `seq` at `pos`.
    fn set_head(&mut self, pos: usize, seq: u64) {
        self.head_off = pos;
        self.head_seq = seq;
        self.index.evict_below(seq);
    }

    /// Evicts the oldest record and moves the head to the next record.
    ///
    /// A bad entry at the head or after it (the file was changed from outside)
    /// is skipped to the next valid record, as the recovery scan does. The
    /// records lost in the skip leave the live count, by their seq distance.
    fn evict_head(&mut self) {
        let head = self.head_off;
        let head_entry = self
            .parse(head, self.commit_seq)
            .filter(|e| !e.is_marker() && e.seq == self.head_seq);
        let (bad_pos, prev_seq) = match head_entry {
            Some(e) => {
                self.stats.overwritten_records = self.stats.overwritten_records.saturating_add(1);
                self.stats.overwritten_bytes = self
                    .stats
                    .overwritten_bytes
                    .saturating_add(u64::try_from(e.payload_len).unwrap_or(u64::MAX));
                self.live_records = self.live_records.saturating_sub(1);
                if self.live_records == 0 {
                    self.clear_live(self.write_off);
                    return;
                }
                let mut next = layout::next_off(self.data_len, head, &e);
                if self
                    .parse(next, self.commit_seq)
                    .is_some_and(|m| m.is_marker())
                {
                    next = 0;
                }
                let next_record = self
                    .parse(next, self.commit_seq)
                    .filter(|r| !r.is_marker() && r.seq > e.seq);
                if let Some(r) = next_record {
                    self.set_head(next, r.seq);
                    return;
                }
                (next, e.seq)
            }
            None => (head, self.head_seq.saturating_sub(1)),
        };
        let (found, stepped) = recover::resync(&self.scan_input(), bad_pos, prev_seq);
        self.stats.corrupt_bytes_skipped = self.stats.corrupt_bytes_skipped.saturating_add(stepped);
        let found = found.and_then(|p| self.parse(p, self.commit_seq).map(|r| (p, r)));
        match found {
            Some((p, r)) => {
                let lost = r.seq.saturating_sub(prev_seq).saturating_sub(1);
                self.live_records = self.live_records.saturating_sub(lost).max(1);
                self.set_head(p, r.seq);
            }
            None => self.clear_live(self.write_off),
        }
    }

    /// Evicts records until `[start, start + size)` holds no live record.
    /// `start + size` must not pass the end of the data region.
    fn make_room(&mut self, start: usize, size: usize) -> Result<(), RingError> {
        let end = start.checked_add(size).ok_or(RingError::Layout)?;
        // Each pass evicts one record or ends, so the record count bounds the loop.
        let mut passes = self
            .data_len
            .checked_div(MIN_ENTRY_LEN)
            .unwrap_or(0)
            .saturating_add(2);
        while self.live_records > 0 && self.head_off >= start && self.head_off < end {
            if passes == 0 {
                return Err(RingError::Layout);
            }
            passes = passes.saturating_sub(1);
            self.evict_head();
        }
        if self.live_records == 0 {
            self.clear_live(start);
        }
        Ok(())
    }

    /// Writes a wrap marker at the write position and moves it to offset 0.
    fn write_marker(&mut self, ts_elapsed_ns: u64) -> Result<(), RingError> {
        let w = self.write_off;
        if !wraps_here(self.data_len, w) {
            let to_end = self.data_len.checked_sub(w).ok_or(RingError::Layout)?;
            self.make_room(w, to_end)?;
            let size = entry_len(0).ok_or(RingError::Layout)?;
            let end = w.checked_add(size).ok_or(RingError::Layout)?;
            let (salt, seq) = (self.salt, self.commit_seq);
            let slot = self.data_mut().get_mut(w..end).ok_or(RingError::Layout)?;
            encode_entry(slot, salt, seq, ts_elapsed_ns, WRAP_KIND, &[])
                .ok_or(RingError::Layout)?;
            // Clear the evicted bytes after the marker. Old records there
            // would otherwise stay valid, and a later recovery scan could take
            // them for live records. The span is shorter than one entry.
            let tail = self.data_len.checked_sub(end).ok_or(RingError::Layout)?;
            self.clear_data(end, tail)?;
            self.stats.wraps = self.stats.wraps.saturating_add(1);
        }
        self.write_off = 0;
        if self.live_records == 0 {
            self.clear_live(0);
        }
        Ok(())
    }

    /// Appends one record and returns its seq.
    ///
    /// The record is committed when this returns `Ok`. When the ring is full,
    /// the oldest records are overwritten and counted in [`RingStats`].
    ///
    /// # Errors
    ///
    /// [`RingError::ReservedKind`] for kind [`WRAP_KIND`],
    /// [`RingError::PayloadTooLarge`] for a payload over [`Ring::max_payload`],
    /// [`RingError::SeqExhausted`] when `commit_seq` is `u64::MAX`. The ring
    /// does not change on these errors.
    pub fn append(
        &mut self,
        kind: u16,
        ts_elapsed_ns: u64,
        payload: &[u8],
    ) -> Result<u64, RingError> {
        if kind == WRAP_KIND {
            self.stats.rejected_reserved_kind = self.stats.rejected_reserved_kind.saturating_add(1);
            return Err(RingError::ReservedKind(kind));
        }
        if payload.len() > self.max_payload {
            self.stats.rejected_too_large = self.stats.rejected_too_large.saturating_add(1);
            return Err(RingError::PayloadTooLarge {
                len: payload.len(),
                max: self.max_payload,
            });
        }
        let seq = self
            .commit_seq
            .checked_add(1)
            .ok_or(RingError::SeqExhausted)?;
        let size = entry_len(payload.len()).ok_or(RingError::Layout)?;
        if self
            .write_off
            .checked_add(size)
            .is_none_or(|end| end > self.data_len)
        {
            self.write_marker(ts_elapsed_ns)?;
        }
        let start = self.write_off;
        self.make_room(start, size)?;
        let end = start.checked_add(size).ok_or(RingError::Layout)?;
        let salt = self.salt;
        let slot = self
            .data_mut()
            .get_mut(start..end)
            .ok_or(RingError::Layout)?;
        encode_entry(slot, salt, seq, ts_elapsed_ns, kind, payload).ok_or(RingError::Layout)?;
        self.store_header_u64(OFF_COMMIT_SEQ, seq)?;
        let next = if wraps_here(self.data_len, end) {
            0
        } else {
            end
        };
        self.store_header_u64(OFF_WRITE_OFF, next as u64)?;

        self.commit_seq = seq;
        self.write_off = next;
        if self.live_records == 0 {
            self.head_off = start;
            self.head_seq = seq;
        }
        self.live_records = self.live_records.saturating_add(1);
        self.tail_seq = seq;
        self.index.note(seq, start);
        self.stats.appended = self.stats.appended.saturating_add(1);
        Ok(seq)
    }

    /// Reads up to `max_records` records with seq of at least `from_seq`.
    ///
    /// The batch holds at least one record when one is available and
    /// `max_records > 0`, and stops before the payload total passes
    /// `max_bytes`. Read the next batch with `from_seq = next_seq`.
    ///
    /// Gap rules:
    ///
    /// * `from_seq == 0` means "no resume point": start at the oldest kept record, no gap.
    /// * `from_seq` below the oldest kept seq: gap, start at the oldest kept record.
    /// * `from_seq` above `commit_seq + 1` (the reader saw seqs this ring
    ///   does not have): gap, start at the oldest kept record.
    /// * `from_seq` at or below `commit_seq` for records that are gone
    ///   (empty ring after a wipe, or records lost to corruption): gap, no records.
    /// * `from_seq == commit_seq + 1`: no records, no gap.
    /// * The first record found is above `from_seq` (records lost to
    ///   corruption): gap. A batch ends before any later seq hole, so the
    ///   next batch reports that gap.
    pub fn read_batch(
        &mut self,
        from_seq: u64,
        max_records: usize,
        max_bytes: usize,
    ) -> ReplayBatch {
        // `None` when `commit_seq` is `u64::MAX`: no seq comes after it.
        let after_newest = self.commit_seq.checked_add(1);
        let empty_next = self.commit_seq.saturating_add(1);
        let caught_up = from_seq != 0 && after_newest == Some(from_seq);
        let ahead = after_newest.is_some_and(|n| from_seq > n);
        let oldest = self.oldest_seq();
        let gap = |requested_from| {
            Some(ReplayGap {
                requested_from,
                oldest_kept: oldest,
            })
        };
        let (gap, start_seq) = match oldest {
            _ if caught_up => {
                return ReplayBatch {
                    gap: None,
                    records: Vec::new(),
                    next_seq: from_seq,
                };
            }
            None => {
                let gap = if from_seq == 0 { None } else { gap(from_seq) };
                return ReplayBatch {
                    gap,
                    records: Vec::new(),
                    next_seq: empty_next,
                };
            }
            Some(oldest_seq) if from_seq == 0 => (None, oldest_seq),
            Some(oldest_seq) if ahead || from_seq < oldest_seq => (gap(from_seq), oldest_seq),
            Some(_) if from_seq > self.tail_seq => {
                return ReplayBatch {
                    gap: gap(from_seq),
                    records: Vec::new(),
                    next_seq: empty_next,
                };
            }
            Some(_) => (None, from_seq),
        };

        let (mut pos, mut prev_seq) = match self.index.lookup(start_seq) {
            Some((seq, off)) if seq >= self.head_seq => (off, seq.saturating_sub(1)),
            _ => (self.head_off, self.head_seq.saturating_sub(1)),
        };
        let mut records = Vec::new();
        let mut bytes: usize = 0;
        let mut steps = self
            .data_len
            .checked_div(MIN_ENTRY_LEN)
            .unwrap_or(0)
            .saturating_add(2);
        let mut skipped_bad = false;
        while records.len() < max_records && steps > 0 {
            steps = steps.saturating_sub(1);
            let parsed = self
                .parse(pos, self.commit_seq)
                .filter(|e| e.is_marker() || e.seq > prev_seq);
            let Some(e) = parsed else {
                // A bad entry inside the live region: skip to the next valid
                // record, as the recovery scan does.
                skipped_bad = true;
                match recover::resync(&self.scan_input(), pos, prev_seq).0 {
                    Some(next) => {
                        pos = next;
                        continue;
                    }
                    None => break,
                }
            };
            if e.is_marker() {
                pos = 0;
                continue;
            }
            prev_seq = e.seq;
            if e.seq >= start_seq {
                // A seq hole means records were lost to corruption. End the
                // batch before it, so the next batch starts with a gap.
                let hole = records
                    .last()
                    .is_some_and(|r: &RingRecord| r.seq.checked_add(1) != Some(e.seq));
                if hole {
                    break;
                }
                let over = bytes.saturating_add(e.payload_len) > max_bytes;
                if over && !records.is_empty() {
                    break;
                }
                let payload_end = e.payload_start.checked_add(e.payload_len);
                let Some(payload) =
                    payload_end.and_then(|end| self.data().get(e.payload_start..end))
                else {
                    break;
                };
                records.push(RingRecord {
                    seq: e.seq,
                    ts_elapsed_ns: e.ts_elapsed_ns,
                    kind: e.kind,
                    payload: payload.to_vec(),
                });
                bytes = bytes.saturating_add(e.payload_len);
            }
            if e.seq >= self.tail_seq {
                break;
            }
            pos = layout::next_off(self.data_len, pos, &e);
        }
        if skipped_bad {
            self.stats.read_bad_entries_skipped =
                self.stats.read_bad_entries_skipped.saturating_add(1);
        }
        let mut gap = gap;
        if gap.is_none() && from_seq != 0 && records.first().is_some_and(|r| r.seq > start_seq) {
            // The first records at or after `from_seq` were lost to corruption.
            gap = Some(ReplayGap {
                requested_from: from_seq,
                oldest_kept: self.oldest_seq(),
            });
        }
        let next_seq = records
            .last()
            .map_or(start_seq, |r| r.seq.saturating_add(1));
        ReplayBatch {
            gap,
            records,
            next_seq,
        }
    }

    /// Removes the oldest records with a seq of at most `through_seq` and returns how many it
    /// removed. The bytes of each removed record are set to zero, so the payload cannot be read
    /// from the file and the recovery scan cannot bring the record back (it skips zero bytes
    /// and starts at the first valid record). The newer records stay. Seq numbers do not go back.
    ///
    /// The removal does not count as an overwrite in [`RingStats`]: nothing was lost to a full ring.
    /// The caller syncs the ring afterwards when the removal must reach storage at once.
    ///
    /// # Errors
    ///
    /// [`RingError::Layout`] when the ring state does not fit its own data region. Records that
    /// were removed before the error stay removed.
    pub fn discard_through(&mut self, through_seq: u64) -> Result<u64, RingError> {
        let saved = (self.stats.overwritten_records, self.stats.overwritten_bytes);
        let mut removed: u64 = 0;
        // Each pass evicts one record or ends, so the record count bounds the loop.
        let mut passes = self
            .data_len
            .checked_div(MIN_ENTRY_LEN)
            .unwrap_or(0)
            .saturating_add(2);
        let mut outcome = Ok(());
        while self.live_records > 0 && self.head_seq <= through_seq {
            if passes == 0 {
                outcome = Err(RingError::Layout);
                break;
            }
            passes = passes.saturating_sub(1);
            let head = self.head_off;
            let entry = self
                .parse(head, self.commit_seq)
                .filter(|e| !e.is_marker() && e.seq == self.head_seq);
            self.evict_head();
            if let Some(e) = entry {
                if let Err(err) = self.clear_data(head, e.size) {
                    outcome = Err(err);
                    break;
                }
                removed = removed.saturating_add(1);
            }
        }
        (self.stats.overwritten_records, self.stats.overwritten_bytes) = saved;
        outcome.map(|()| removed)
    }

    /// Clears the ring: the whole file is set to zero and a new header with a
    /// new salt is written. Seq numbers continue after the last committed
    /// seq, so a reader that resumes from an old seq gets a gap.
    ///
    /// # Errors
    ///
    /// [`RingError::Io`] when writing or syncing the file fails. The next
    /// open then clears the ring again.
    pub fn wipe(&mut self) -> Result<(), RingError> {
        self.reset(self.commit_seq)?;
        self.stats.wipes = self.stats.wipes.saturating_add(1);
        Ok(())
    }

    /// Writes the map back to storage, for power loss.
    ///
    /// Appends do not sync. The owner of the ring calls this at a fixed
    /// interval and on shutdown (see the flush policy in the module docs).
    ///
    /// # Errors
    ///
    /// [`RingError::Io`] when `msync` fails.
    pub fn sync(&self) -> Result<(), RingError> {
        self.map.flush()?;
        Ok(())
    }

    /// Path of the ring file.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// File size in bytes, header included.
    pub fn capacity_bytes(&self) -> u64 {
        self.capacity
    }

    /// The largest payload that [`Ring::append`] accepts.
    pub fn max_payload(&self) -> usize {
        self.max_payload
    }

    /// Number of live records.
    pub fn len(&self) -> u64 {
        self.live_records
    }

    /// True when the ring has no live records.
    pub fn is_empty(&self) -> bool {
        self.live_records == 0
    }

    /// Seq of the oldest live record.
    pub fn oldest_seq(&self) -> Option<u64> {
        (self.live_records > 0).then_some(self.head_seq)
    }

    /// Seq of the newest live record.
    pub fn newest_seq(&self) -> Option<u64> {
        (self.live_records > 0).then_some(self.tail_seq)
    }

    /// Seq of the last committed record (0 before the first record).
    pub fn commit_seq(&self) -> u64 {
        self.commit_seq
    }

    /// Counters since open.
    pub fn stats(&self) -> RingStats {
        self.stats
    }
}

#[cfg(test)]
mod tests {
    // Test code: an overflow panic here fails the test, which is wanted.
    #![allow(clippy::arithmetic_side_effects)]
    use super::*;

    #[test]
    fn profile_sizes_are_bounded() {
        assert_eq!(
            RingConfig::from_profile_mib(None).unwrap().capacity_bytes(),
            DEFAULT_CAPACITY_BYTES
        );
        assert_eq!(
            RingConfig::from_profile_mib(Some(16))
                .unwrap()
                .capacity_bytes(),
            16 * MIB
        );
        assert_eq!(
            RingConfig::from_profile_mib(Some(256))
                .unwrap()
                .capacity_bytes(),
            256 * MIB
        );
        assert!(matches!(
            RingConfig::from_profile_mib(Some(15)),
            Err(RingError::InvalidProfileSize { mib: 15 })
        ));
        assert!(matches!(
            RingConfig::from_profile_mib(Some(257)),
            Err(RingError::InvalidProfileSize { mib: 257 })
        ));
        assert!(RingConfig::from_profile_mib(Some(0)).is_err());
        assert!(RingConfig::from_profile_mib(Some(u32::MAX)).is_err());
    }

    #[test]
    fn byte_capacity_must_be_granular_and_in_range() {
        assert!(RingConfig::with_capacity_bytes(MIN_CAPACITY_BYTES).is_ok());
        assert!(RingConfig::with_capacity_bytes(MAX_CAPACITY_BYTES).is_ok());
        assert!(RingConfig::with_capacity_bytes(4096).is_err());
        assert!(RingConfig::with_capacity_bytes(MIN_CAPACITY_BYTES + 1).is_err());
        assert!(RingConfig::with_capacity_bytes(MAX_CAPACITY_BYTES + 4096).is_err());
        assert!(RingConfig::with_capacity_bytes(0).is_err());
        assert!(RingConfig::with_capacity_bytes(u64::MAX).is_err());
    }
}
