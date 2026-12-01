//! The raw data ring: a bounded memory ring of raw modem data, for the research streams, the
//! evidence frame reads and the modem log window export.
//!
//! The decode threads of the bridge put three kinds of data into the one process-wide ring
//! ([`global`]):
//!
//! * [`RawKind::Frame`]: every DIAG frame of a DIAG transport, as the codec gives it (one HDLC
//!   payload without the CRC). Each frame gets a ring seq, which is also its raw reference: the
//!   bridge puts it into `raw_refs` of the events that come from the frame. `RawFrameRead` reads
//!   frames back by that reference, and `QmdlWindowRequest` writes the frames of a time window in
//!   the vendor log file format (HDLC framing with CRC, [`hdlc_frame`]).
//! * [`RawKind::F3Text`]: the text of each decoded debug message (F3), for the research live log.
//! * [`RawKind::Qmi`]: each QMI indication, encoded by [`encode_indication`].
//!
//! The research streams map onto the ring like this: `STREAM_KIND_RAW_F3` sends the F3 text
//! entries, `STREAM_KIND_RAW_META` the frames whose source is the encrypted-log metadata header
//! (command `0x9E`), `STREAM_KIND_QMI_INDICATIONS` the QMI entries and `STREAM_KIND_RAW_FRAMES`
//! every frame. The server sends them only while research mode is on ([`RawRing::streaming`]).
//!
//! The ring holds at most [`MAX_ENTRIES`] entries and [`MAX_BYTES`] payload bytes. A new entry
//! removes the oldest entries until it fits. An entry longer than [`MAX_ENTRY_BYTES`] is not kept.
//! Nothing here can panic on input: every read is bounded and every count saturates.

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock, PoisonError};

use crossbeam_channel::Sender;
use nj_proto::v1::{
    ExtStatus, QmdlChunk, QmdlWindowRequest, RawFrameRead, RawFrameReadResult, RawSource,
    StreamKind, raw_batch, raw_frame_read_result,
};

use crate::session::EXT_RESULT_VERSION;

/// The most entries that the ring holds.
pub const MAX_ENTRIES: usize = 131_072;

/// The most payload bytes that the ring holds, over all entries.
pub const MAX_BYTES: usize = 16_777_216;

/// The longest entry that the ring keeps, in bytes.
pub const MAX_ENTRY_BYTES: usize = 65_536;

/// The most references in one `RawFrameRead`. A longer list is refused.
pub const MAX_READ_REFS: usize = 1024;

/// The largest modem log window that one `QmdlWindowRequest` can ask for, in bytes. A request
/// with `max_bytes` 0 or above this value uses this value.
pub const MAX_WINDOW_BYTES: u64 = 67_108_864;

/// The data bytes in one `QmdlChunk`.
pub const WINDOW_CHUNK_BYTES: usize = 262_144;

/// The most entries that one step of a window read takes from the ring under its lock.
const WINDOW_BATCH_ENTRIES: usize = 256;

/// A step of a window read stops after this many payload bytes, so the ring lock is never held
/// for a long copy and the DIAG reader that fills the ring is never held up.
const WINDOW_BATCH_BYTES: usize = 262_144;

/// The most bytes of frame data in one `RawFrameReadResult`, so the encoded reply stays well
/// under the frame size limit. References that do not fit get no item and must be asked again.
pub const READ_REPLY_BUDGET: usize = 786_432;

/// What one item of a `RawFrameReadResult` adds besides its data: the reference, the status, the
/// source and the field and length prefixes. A generous upper bound.
const READ_ITEM_OVERHEAD: usize = 40;

/// The most records in one `RawBatch`.
pub const MAX_BATCH_RECORDS: usize = 512;

/// The most record payload bytes in one `RawBatch`. With the record overhead it stays well under
/// the frame size limit.
pub const MAX_BATCH_BYTES: usize = 524_288;

/// The HDLC frame end flag.
pub const HDLC_FLAG: u8 = 0x7E;

/// The HDLC escape byte. The byte after it is XORed with [`HDLC_ESCAPE_XOR`].
pub const HDLC_ESCAPE: u8 = 0x7D;

/// The value that an escaped byte is XORed with.
pub const HDLC_ESCAPE_XOR: u8 = 0x20;

/// The file that holds the kernel boot ID.
pub const BOOT_ID_PATH: &str = "/proc/sys/kernel/random/boot_id";

/// DIAG command codes of debug messages (F3): the extended message, the compact message and the
/// Mtrace frame.
const F3_COMMANDS: [u8; 3] = [0x79, 0x99, 0x9D];

/// DIAG command code of the encrypted-log metadata header.
const META_COMMAND: u8 = 0x9E;

/// The kind of one ring entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RawKind {
    /// One DIAG frame.
    Frame,
    /// The text of one decoded debug message.
    F3Text,
    /// One QMI indication.
    Qmi,
}

/// One ring entry.
#[derive(Debug, Clone, PartialEq, Eq)]
struct Entry {
    seq: u64,
    ts_elapsed_ns: i64,
    kind: RawKind,
    source: RawSource,
    bytes: Vec<u8>,
}

/// One frame that [`RawRing::get`] found.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FoundFrame {
    /// Where the frame came from.
    pub source: RawSource,
    /// The frame bytes.
    pub bytes: Vec<u8>,
}

/// What one [`RawRing::read`] gives.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct RawRead {
    /// The records of the asked stream, oldest first.
    pub records: Vec<raw_batch::Record>,
    /// The cursor for the next read.
    pub next_cursor: u64,
}

/// Why a modem log window was not made.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WindowError {
    /// The window is larger than the asked size limit.
    TooLarge {
        /// The size of the whole window.
        total: u64,
    },
    /// The window end is before its start.
    BadRange,
}

#[derive(Debug)]
struct Inner {
    entries: VecDeque<Entry>,
    bytes: usize,
    next_seq: u64,
}

/// The bounded raw data ring. See the module comment.
#[derive(Debug)]
pub struct RawRing {
    inner: Mutex<Inner>,
    streaming: AtomicBool,
    /// Wakes the session thread when an entry is pushed while the research streams run.
    waker: Mutex<Option<Sender<()>>>,
    /// True while `waker` is set, so a push that nobody waits for takes no lock.
    wake_armed: AtomicBool,
    refused: AtomicU64,
    evicted: AtomicU64,
}

impl Default for RawRing {
    fn default() -> Self {
        Self::new()
    }
}

/// The ring of the bridge process.
static GLOBAL: RawRing = RawRing::new();

/// The ring that the decode threads fill and the IPC server reads.
pub fn global() -> &'static RawRing {
    &GLOBAL
}

impl RawRing {
    /// Makes an empty ring. Research streaming is off.
    pub const fn new() -> Self {
        Self {
            inner: Mutex::new(Inner {
                entries: VecDeque::new(),
                bytes: 0,
                next_seq: 1,
            }),
            streaming: AtomicBool::new(false),
            waker: Mutex::new(None),
            wake_armed: AtomicBool::new(false),
            refused: AtomicU64::new(0),
            evicted: AtomicU64::new(0),
        }
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        // Every change keeps the ring whole, so a poisoned lock still holds a usable ring.
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Turns the research streams on or off. Research mode turns them on.
    pub fn set_streaming(&self, on: bool) {
        self.streaming.store(on, Ordering::SeqCst);
    }

    /// Sets the sender that a push wakes while the research streams run, or clears it with
    /// `None`. The session sets it while it has research streams and clears it at its end. A full
    /// one-slot sender means a wake is already waiting, so a push never blocks on it.
    pub fn set_waker(&self, waker: Option<Sender<()>>) {
        let armed = waker.is_some();
        *self.waker.lock().unwrap_or_else(PoisonError::into_inner) = waker;
        self.wake_armed.store(armed, Ordering::SeqCst);
    }

    fn wake(&self) {
        if !self.wake_armed.load(Ordering::Relaxed) || !self.streaming() {
            return;
        }
        self.wake_session();
    }

    /// Wakes the session thread when a session armed the waker (it has research streams), also
    /// while the streams are off. A full one-slot sender means a wake is already waiting.
    fn wake_session(&self) {
        if !self.wake_armed.load(Ordering::Relaxed) {
            return;
        }
        let waker = self.waker.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(waker) = waker.as_ref() {
            let _ = waker.try_send(());
        }
    }

    /// Tells the session that research mode changed (a push, or a reset at a connection end), so
    /// that it reads [`crate::ServerConfig::raw_streaming`] again. No timer asks for this.
    pub fn notify_research_change(&self) {
        self.wake_session();
    }

    /// True while the server may send the research streams.
    pub fn streaming(&self) -> bool {
        self.streaming.load(Ordering::SeqCst)
    }

    /// Entries that were too long to keep.
    pub fn refused(&self) -> u64 {
        self.refused.load(Ordering::Relaxed)
    }

    /// Entries that newer entries pushed out.
    pub fn evicted(&self) -> u64 {
        self.evicted.load(Ordering::Relaxed)
    }

    /// Puts one DIAG frame into the ring and returns its raw reference. `None` when the frame is
    /// empty or too long.
    pub fn push_frame(&self, ts_elapsed_ns: i64, bytes: &[u8]) -> Option<u64> {
        self.push(RawKind::Frame, classify_diag(bytes), ts_elapsed_ns, bytes)
    }

    /// Puts the text of one decoded debug message into the ring.
    pub fn push_f3_text(&self, ts_elapsed_ns: i64, text: &str) -> Option<u64> {
        self.push(
            RawKind::F3Text,
            RawSource::F3,
            ts_elapsed_ns,
            text.as_bytes(),
        )
    }

    /// Puts one QMI indication into the ring. See [`encode_indication`].
    pub fn push_indication(&self, ts_elapsed_ns: i64, encoded: &[u8]) -> Option<u64> {
        self.push(
            RawKind::Qmi,
            RawSource::QmiIndication,
            ts_elapsed_ns,
            encoded,
        )
    }

    /// Puts one entry into the ring and returns its seq.
    pub fn push(
        &self,
        kind: RawKind,
        source: RawSource,
        ts_elapsed_ns: i64,
        bytes: &[u8],
    ) -> Option<u64> {
        if bytes.is_empty() || bytes.len() > MAX_ENTRY_BYTES {
            self.refused.fetch_add(1, Ordering::Relaxed);
            return None;
        }
        let mut inner = self.lock();
        // The buffer of an evicted entry is reused for the new one, so a full ring allocates
        // nothing per frame. Only a ring that still fills up allocates.
        let mut recycled: Option<Vec<u8>> = None;
        while inner.entries.len() >= MAX_ENTRIES
            || inner.bytes.saturating_add(bytes.len()) > MAX_BYTES
        {
            let Some(old) = inner.entries.pop_front() else {
                inner.bytes = 0;
                break;
            };
            inner.bytes = inner.bytes.saturating_sub(old.bytes.len());
            self.evicted.fetch_add(1, Ordering::Relaxed);
            recycled = Some(old.bytes);
        }
        let mut owned = recycled.unwrap_or_default();
        owned.clear();
        owned.extend_from_slice(bytes);
        let seq = inner.next_seq;
        inner.next_seq = seq.saturating_add(1);
        inner.bytes = inner.bytes.saturating_add(bytes.len());
        inner.entries.push_back(Entry {
            seq,
            ts_elapsed_ns,
            kind,
            source,
            bytes: owned,
        });
        drop(inner);
        self.wake();
        Some(seq)
    }

    /// The seq that the next entry gets: the cursor of a live-only stream.
    pub fn live_cursor(&self) -> u64 {
        self.lock().next_seq
    }

    /// The number of entries in the ring.
    pub fn len(&self) -> usize {
        self.lock().entries.len()
    }

    /// True when the ring holds no entry.
    pub fn is_empty(&self) -> bool {
        self.lock().entries.is_empty()
    }

    /// Reads the records of `stream` from `cursor` (a seq, inclusive), up to `max_records`
    /// records and `max_bytes` payload bytes. The first record is always taken when it fits in
    /// [`MAX_ENTRY_BYTES`], so a read always moves on. An unknown stream gives no records and
    /// keeps the cursor.
    pub fn read(
        &self,
        stream: StreamKind,
        cursor: u64,
        max_records: usize,
        max_bytes: usize,
    ) -> RawRead {
        let inner = self.lock();
        let mut out = RawRead {
            records: Vec::new(),
            next_cursor: cursor.max(inner.entries.front().map_or(cursor, |e| e.seq)),
        };
        if !is_raw_stream(stream) {
            out.next_cursor = cursor;
            return out;
        }
        let start = inner.entries.partition_point(|entry| entry.seq < cursor);
        let mut bytes = 0usize;
        for entry in inner.entries.range(start..) {
            if out.records.len() >= max_records {
                break;
            }
            if matches_stream(entry, stream) {
                let after = bytes.saturating_add(entry.bytes.len());
                if after > max_bytes && !out.records.is_empty() {
                    break;
                }
                bytes = after;
                out.records.push(raw_batch::Record {
                    seq: entry.seq,
                    ts_elapsed_ns: entry.ts_elapsed_ns,
                    bytes: entry.bytes.clone(),
                });
            }
            out.next_cursor = entry.seq.saturating_add(1);
        }
        out
    }

    /// The frame with raw reference `raw_ref`, or `None` when the ring no longer holds it. Only
    /// [`RawKind::Frame`] entries count as frames.
    pub fn get(&self, raw_ref: u64) -> Option<FoundFrame> {
        let inner = self.lock();
        let index = inner
            .entries
            .binary_search_by_key(&raw_ref, |entry| entry.seq)
            .ok()?;
        let entry = inner.entries.get(index)?;
        (entry.kind == RawKind::Frame).then(|| FoundFrame {
            source: entry.source,
            bytes: entry.bytes.clone(),
        })
    }

    /// Writes the frames from `from_ns` to `to_ns` (both inclusive, elapsed-realtime
    /// nanoseconds) in the vendor log file format: each frame HDLC framed with its CRC, in ring
    /// order. `max_bytes` 0 means [`MAX_WINDOW_BYTES`]; a larger value is cut to it.
    ///
    /// The ring lock is held for one small step at a time, and the frames are framed straight
    /// into the result, so the ring never gets copied as a whole. A window over the limit is
    /// only counted, not kept.
    ///
    /// # Errors
    ///
    /// [`WindowError::TooLarge`] when the window is larger than the limit, and
    /// [`WindowError::BadRange`] when `to_ns` is before `from_ns`.
    pub fn window(&self, from_ns: i64, to_ns: i64, max_bytes: u64) -> Result<Vec<u8>, WindowError> {
        if to_ns < from_ns {
            return Err(WindowError::BadRange);
        }
        let limit = window_limit(max_bytes);
        let mut out = Vec::new();
        let mut cursor = 0;
        let mut size: u64 = 0;
        loop {
            let before = out.len();
            let more = self.window_batch(&mut cursor, from_ns, to_ns, &mut out);
            let added = out.len().saturating_sub(before);
            size = size.saturating_add(u64::try_from(added).unwrap_or(u64::MAX));
            if size > limit {
                out = Vec::new();
            }
            if !more {
                break;
            }
        }
        if size > limit {
            return Err(WindowError::TooLarge { total: size });
        }
        Ok(out)
    }

    /// The size in bytes of the window, as [`RawRing::window`] would write it. Nothing is kept.
    fn window_size(&self, from_ns: i64, to_ns: i64) -> u64 {
        let mut scratch = Vec::new();
        let mut cursor = 0;
        let mut size: u64 = 0;
        loop {
            scratch.clear();
            let more = self.window_batch(&mut cursor, from_ns, to_ns, &mut scratch);
            size = size.saturating_add(u64::try_from(scratch.len()).unwrap_or(u64::MAX));
            if !more {
                return size;
            }
        }
    }

    /// One step of a window read. Takes the entries from the ring seq `cursor` on, at most
    /// [`WINDOW_BATCH_ENTRIES`] entries and about [`WINDOW_BATCH_BYTES`] bytes, and appends the
    /// frames of the time range to `out`, HDLC framed. Moves `cursor` past the entries it took.
    /// Returns false when the ring has no more entries after the cursor. Entries that newer
    /// entries pushed out since the last step are not in the window.
    fn window_batch(&self, cursor: &mut u64, from_ns: i64, to_ns: i64, out: &mut Vec<u8>) -> bool {
        let inner = self.lock();
        let start = inner.entries.partition_point(|entry| entry.seq < *cursor);
        let mut taken = 0usize;
        let mut payload = 0usize;
        for entry in inner.entries.range(start..) {
            if taken >= WINDOW_BATCH_ENTRIES || payload >= WINDOW_BATCH_BYTES {
                return true;
            }
            taken = taken.saturating_add(1);
            *cursor = entry.seq.saturating_add(1);
            if entry.kind == RawKind::Frame
                && entry.ts_elapsed_ns >= from_ns
                && entry.ts_elapsed_ns <= to_ns
            {
                payload = payload.saturating_add(entry.bytes.len());
                hdlc_frame(&entry.bytes, out);
            }
        }
        false
    }
}

/// The size limit of a modem log window for a request that asks for `max_bytes`.
fn window_limit(max_bytes: u64) -> u64 {
    if max_bytes == 0 {
        MAX_WINDOW_BYTES
    } else {
        max_bytes.min(MAX_WINDOW_BYTES)
    }
}

/// The answer to one `RawFrameRead` from `ring`: one item for each reference, in order, until the
/// data of the items reaches [`READ_REPLY_BUDGET`]. The references after that point get no item,
/// so the reply never goes over the frame size limit. The app asks for them again. The first
/// reference always gets an item. A reference that the ring no longer holds, and every reference
/// of another boot than `current_boot`, gets `EXT_STATUS_NOT_FOUND`. The caller caps the
/// reference count ([`MAX_READ_REFS`]).
pub fn read_result(
    ring: &RawRing,
    request: &RawFrameRead,
    current_boot: &str,
) -> RawFrameReadResult {
    let this_boot = same_boot(&request.boot_id, current_boot);
    let mut items = Vec::new();
    let mut used = 0usize;
    for &raw_ref in request.raw_refs.iter().take(MAX_READ_REFS) {
        let found = if this_boot { ring.get(raw_ref) } else { None };
        let item = match found {
            Some(frame) => raw_frame_read_result::Item {
                raw_ref,
                status: ExtStatus::Ok as i32,
                source: frame.source as i32,
                data: frame.bytes,
            },
            None => raw_frame_read_result::Item {
                raw_ref,
                status: ExtStatus::NotFound as i32,
                source: RawSource::Unspecified as i32,
                data: Vec::new(),
            },
        };
        let size = item.data.len().saturating_add(READ_ITEM_OVERHEAD);
        // The first item always goes in, so a read always moves on. The references after the
        // budget get no item: the app asks for them again.
        if !items.is_empty() && used.saturating_add(size) > READ_REPLY_BUDGET {
            break;
        }
        used = used.saturating_add(size);
        items.push(item);
    }
    RawFrameReadResult {
        request_id: request.request_id,
        version: EXT_RESULT_VERSION,
        status: ExtStatus::Ok as i32,
        error_code: String::new(),
        items,
    }
}

/// One `QmdlChunk` of the answer to a window request.
fn qmdl_chunk(
    request_id: u64,
    status: ExtStatus,
    code: &str,
    index: u32,
    data: Vec<u8>,
    last: bool,
    total_bytes: u64,
) -> QmdlChunk {
    QmdlChunk {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: code.to_owned(),
        index,
        data,
        last,
        total_bytes,
    }
}

/// The answer to one `QmdlWindowRequest` from `ring`: the window in chunks of
/// [`WINDOW_CHUNK_BYTES`], the last one with `last` set and `total_bytes`. An empty window gives
/// one empty last chunk. A window over the limit gives one last chunk with
/// `EXT_STATUS_TOO_LARGE` and the window size in `total_bytes`.
///
/// The chunks are made one at a time while the caller sends them, from small steps over the ring,
/// so the memory in use is about two chunks and not the size of the window.
pub fn window_chunks<'a>(ring: &'a RawRing, request: &QmdlWindowRequest) -> WindowChunks<'a> {
    WindowChunks::new(ring, request)
}

/// The chunks of one window answer. See [`window_chunks`].
#[derive(Debug)]
pub struct WindowChunks<'a> {
    ring: &'a RawRing,
    request_id: u64,
    from_ns: i64,
    to_ns: i64,
    /// The most bytes the window may have.
    limit: u64,
    /// The ring seq where the next step starts.
    cursor: u64,
    /// True when the ring has no more entries for this window.
    exhausted: bool,
    /// Framed bytes that did not fit in the last chunk.
    carry: Vec<u8>,
    /// The next chunk, made before the current one goes out, so the current one knows whether it
    /// is the last.
    ahead: Option<Vec<u8>>,
    /// The index of the next chunk.
    index: u32,
    /// The bytes in the chunks given so far.
    sent: u64,
    /// The one chunk of an answer without data (an error or an empty window), not given yet.
    single: Option<QmdlChunk>,
}

impl<'a> WindowChunks<'a> {
    fn new(ring: &'a RawRing, request: &QmdlWindowRequest) -> Self {
        let mut chunks = Self {
            ring,
            request_id: request.request_id,
            from_ns: request.from_elapsed_ns,
            to_ns: request.to_elapsed_ns,
            limit: window_limit(request.max_bytes),
            cursor: 0,
            exhausted: false,
            carry: Vec::new(),
            ahead: None,
            index: 0,
            sent: 0,
            single: None,
        };
        if request.to_elapsed_ns < request.from_elapsed_ns {
            chunks.single = Some(chunks.error_chunk(ExtStatus::Error, "bad_range", 0));
            return chunks;
        }
        let total = ring.window_size(request.from_elapsed_ns, request.to_elapsed_ns);
        if total > chunks.limit {
            chunks.single = Some(chunks.error_chunk(ExtStatus::TooLarge, "too_large", total));
            return chunks;
        }
        let first = chunks.fill();
        if first.is_empty() {
            chunks.single = Some(chunks.error_chunk(ExtStatus::Ok, "", 0));
        } else {
            chunks.ahead = Some(first);
        }
        chunks
    }

    /// A last chunk without data.
    fn error_chunk(&self, status: ExtStatus, code: &str, total: u64) -> QmdlChunk {
        qmdl_chunk(self.request_id, status, code, 0, Vec::new(), true, total)
    }

    /// Makes the data of the next chunk: up to [`WINDOW_CHUNK_BYTES`] framed bytes. Empty only
    /// when the window has no more data.
    fn fill(&mut self) -> Vec<u8> {
        let mut buf = std::mem::take(&mut self.carry);
        while buf.len() < WINDOW_CHUNK_BYTES && !self.exhausted {
            let more = self
                .ring
                .window_batch(&mut self.cursor, self.from_ns, self.to_ns, &mut buf);
            self.exhausted = !more;
        }
        if buf.len() > WINDOW_CHUNK_BYTES {
            self.carry = buf.split_off(WINDOW_CHUNK_BYTES);
        }
        buf
    }
}

impl Iterator for WindowChunks<'_> {
    type Item = QmdlChunk;

    fn next(&mut self) -> Option<QmdlChunk> {
        if let Some(single) = self.single.take() {
            return Some(single);
        }
        let mut current = self.ahead.take()?;
        // Frames that came into the ring after the size was counted can take the window over
        // its limit. The window then ends at the limit.
        let room = usize::try_from(self.limit.saturating_sub(self.sent)).unwrap_or(usize::MAX);
        let cut = current.len() > room;
        if cut {
            current.truncate(room);
        }
        let upcoming = if cut { Vec::new() } else { self.fill() };
        let last = upcoming.is_empty();
        if !last {
            self.ahead = Some(upcoming);
        }
        self.sent = self
            .sent
            .saturating_add(u64::try_from(current.len()).unwrap_or(u64::MAX));
        let index = self.index;
        self.index = self.index.saturating_add(1);
        let total = if last { self.sent } else { 0 };
        Some(qmdl_chunk(
            self.request_id,
            ExtStatus::Ok,
            "",
            index,
            current,
            last,
            total,
        ))
    }
}

/// True for the four research streams.
pub fn is_raw_stream(stream: StreamKind) -> bool {
    matches!(
        stream,
        StreamKind::RawF3
            | StreamKind::RawMeta
            | StreamKind::QmiIndications
            | StreamKind::RawFrames
    )
}

fn matches_stream(entry: &Entry, stream: StreamKind) -> bool {
    match stream {
        StreamKind::RawF3 => entry.kind == RawKind::F3Text,
        StreamKind::RawMeta => entry.kind == RawKind::Frame && entry.source == RawSource::Meta,
        StreamKind::QmiIndications => entry.kind == RawKind::Qmi,
        StreamKind::RawFrames => entry.kind == RawKind::Frame,
        _ => false,
    }
}

/// The source of one DIAG frame, from its command code: a debug message (F3), the encrypted-log
/// metadata header, or `RAW_SOURCE_UNSPECIFIED` for every other frame (log packets, responses).
pub fn classify_diag(frame: &[u8]) -> RawSource {
    match frame.first() {
        Some(&META_COMMAND) => RawSource::Meta,
        Some(code) if F3_COMMANDS.contains(code) => RawSource::F3,
        _ => RawSource::Unspecified,
    }
}

/// Encodes one QMI indication for the research stream: the service (1 byte), the transaction
/// ID (2 bytes, little-endian), the message ID (2 bytes, little-endian), then the TLV bytes.
/// The TLV bytes are cut so that the whole entry fits in [`MAX_ENTRY_BYTES`].
pub fn encode_indication(service: u8, txn: u16, message_id: u16, tlvs: &[u8]) -> Vec<u8> {
    let room = MAX_ENTRY_BYTES.saturating_sub(5);
    let tlvs = tlvs.get(..room).unwrap_or(tlvs);
    let mut out = Vec::with_capacity(tlvs.len().saturating_add(5));
    out.push(service);
    out.extend_from_slice(&txn.to_le_bytes());
    out.extend_from_slice(&message_id.to_le_bytes());
    out.extend_from_slice(tlvs);
    out
}

/// The CRC-16/X.25 of `data` (reflected polynomial 0x8408, start 0xFFFF, final XOR 0xFFFF), the
/// CRC of DIAG HDLC frames.
pub fn crc16_x25(data: &[u8]) -> u16 {
    let mut crc: u16 = 0xFFFF;
    for &byte in data {
        crc ^= u16::from(byte);
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                crc.wrapping_shr(1) ^ 0x8408
            } else {
                crc.wrapping_shr(1)
            };
        }
    }
    !crc
}

/// Appends `payload` to `out` as one DIAG HDLC frame: the payload and its CRC (little-endian),
/// with [`HDLC_FLAG`] and [`HDLC_ESCAPE`] escaped, then [`HDLC_FLAG`].
pub fn hdlc_frame(payload: &[u8], out: &mut Vec<u8>) {
    let crc = crc16_x25(payload).to_le_bytes();
    for &byte in payload.iter().chain(crc.iter()) {
        if byte == HDLC_FLAG || byte == HDLC_ESCAPE {
            out.push(HDLC_ESCAPE);
            out.push(byte ^ HDLC_ESCAPE_XOR);
        } else {
            out.push(byte);
        }
    }
    out.push(HDLC_FLAG);
}

/// The kernel boot ID of this boot, trimmed and in lower case, read once. Empty when it cannot
/// be read.
pub fn boot_id() -> &'static str {
    static BOOT_ID: OnceLock<String> = OnceLock::new();
    BOOT_ID.get_or_init(|| {
        std::fs::read_to_string(BOOT_ID_PATH)
            .map(|text| text.trim().to_ascii_lowercase())
            .unwrap_or_default()
    })
}

/// True when `asked` names the boot `current`: both not empty and equal after trim and case.
pub fn same_boot(asked: &str, current: &str) -> bool {
    let asked = asked.trim();
    !asked.is_empty() && !current.is_empty() && asked.eq_ignore_ascii_case(current)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crc_check_value() {
        assert_eq!(crc16_x25(b"123456789"), 0x906E);
    }

    #[test]
    fn hdlc_golden_frames() {
        // Golden bytes from an independent CRC-16/X.25 and HDLC encoder.
        let mut out = Vec::new();
        hdlc_frame(&[0x9E, 0x7E, 0x7D, 0x01], &mut out);
        assert_eq!(
            out,
            [0x9E, 0x7D, 0x5E, 0x7D, 0x5D, 0x01, 0xA5, 0x7D, 0x5D, 0x7E]
        );
        out.clear();
        hdlc_frame(&[0x4B, 0x12, 0x00, 0x00], &mut out);
        assert_eq!(out, [0x4B, 0x12, 0x00, 0x00, 0x51, 0x1A, 0x7E]);
    }

    #[test]
    fn classify_by_command_code() {
        assert_eq!(classify_diag(&[0x9E, 1]), RawSource::Meta);
        assert_eq!(classify_diag(&[0x79]), RawSource::F3);
        assert_eq!(classify_diag(&[0x99, 0]), RawSource::F3);
        assert_eq!(classify_diag(&[0x9D]), RawSource::F3);
        assert_eq!(classify_diag(&[0x10, 0]), RawSource::Unspecified);
        assert_eq!(classify_diag(&[]), RawSource::Unspecified);
    }

    #[test]
    fn frames_get_references_and_read_back() {
        let ring = RawRing::new();
        let meta = ring.push_frame(10, &[0x9E, 1, 2]);
        let log = ring.push_frame(20, &[0x10, 0, 0]);
        assert_eq!(meta, Some(1));
        assert_eq!(log, Some(2));
        assert_eq!(
            ring.get(1),
            Some(FoundFrame {
                source: RawSource::Meta,
                bytes: vec![0x9E, 1, 2]
            })
        );
        assert_eq!(ring.get(3), None);
        let text = ring.push_f3_text(30, "hello");
        assert_eq!(text, Some(3));
        // An F3 text entry is not a frame.
        assert_eq!(ring.get(3), None);
    }

    #[test]
    fn streams_pick_their_entries() {
        let ring = RawRing::new();
        ring.push_frame(1, &[0x9E, 1]);
        ring.push_frame(2, &[0x10, 1]);
        ring.push_f3_text(3, "f3");
        ring.push_indication(4, &encode_indication(3, 7, 0x24, &[1, 2]));

        let meta = ring.read(StreamKind::RawMeta, 1, 10, 1024);
        assert_eq!(meta.records.len(), 1);
        assert_eq!(meta.next_cursor, 5);
        let f3 = ring.read(StreamKind::RawF3, 1, 10, 1024);
        assert_eq!(
            f3.records.first().map(|r| r.bytes.clone()),
            Some(b"f3".to_vec())
        );
        let qmi = ring.read(StreamKind::QmiIndications, 1, 10, 1024);
        assert_eq!(
            qmi.records.first().map(|r| r.bytes.clone()),
            Some(vec![3, 7, 0, 0x24, 0, 1, 2])
        );
        let frames = ring.read(StreamKind::RawFrames, 1, 10, 1024);
        assert_eq!(frames.records.len(), 2);
        let none = ring.read(StreamKind::Events, 1, 10, 1024);
        assert!(none.records.is_empty());
        assert_eq!(none.next_cursor, 1);
        // Read from the live cursor: nothing new.
        let live = ring.read(StreamKind::RawF3, ring.live_cursor(), 10, 1024);
        assert!(live.records.is_empty());
    }

    #[test]
    fn read_respects_record_and_byte_limits() {
        let ring = RawRing::new();
        for _ in 0..10 {
            ring.push_f3_text(1, "abcd");
        }
        let first = ring.read(StreamKind::RawF3, 1, 3, 1024);
        assert_eq!(first.records.len(), 3);
        assert_eq!(first.next_cursor, 4);
        let bytes = ring.read(StreamKind::RawF3, first.next_cursor, 100, 9);
        assert_eq!(bytes.records.len(), 2);
        assert_eq!(bytes.next_cursor, 6);
        // One record larger than the byte limit still moves the read on.
        let big = ring.read(StreamKind::RawF3, 6, 100, 1);
        assert_eq!(big.records.len(), 1);
    }

    #[test]
    fn old_entries_are_evicted_by_count() {
        let ring = RawRing::new();
        for _ in 0..MAX_ENTRIES {
            ring.push_frame(1, &[0x10]);
        }
        assert_eq!(ring.len(), MAX_ENTRIES);
        ring.push_frame(2, &[0x10]);
        assert_eq!(ring.len(), MAX_ENTRIES);
        assert_eq!(ring.evicted(), 1);
        assert_eq!(ring.get(1), None);
        // A cursor before the oldest entry starts at the oldest entry.
        let read = ring.read(StreamKind::RawFrames, 1, 1, 1024);
        assert_eq!(read.records.first().map(|r| r.seq), Some(2));
    }

    #[test]
    fn old_entries_are_evicted_by_bytes() {
        let ring = RawRing::new();
        let big = vec![0x10u8; MAX_ENTRY_BYTES];
        let fit = MAX_BYTES.checked_div(MAX_ENTRY_BYTES).unwrap_or(0);
        for _ in 0..fit {
            ring.push_frame(1, &big);
        }
        assert_eq!(ring.evicted(), 0);
        ring.push_frame(1, &big);
        assert_eq!(ring.evicted(), 1);
        assert_eq!(ring.len(), fit);
    }

    #[test]
    fn empty_and_long_entries_are_refused() {
        let ring = RawRing::new();
        assert_eq!(ring.push_frame(1, &[]), None);
        assert_eq!(
            ring.push_frame(1, &vec![0u8; MAX_ENTRY_BYTES.saturating_add(1)]),
            None
        );
        assert_eq!(ring.refused(), 2);
        assert!(ring.is_empty());
    }

    #[test]
    fn window_frames_the_time_range() {
        let ring = RawRing::new();
        ring.push_frame(5, &[0x10, 0x00]);
        ring.push_frame(10, &[0x9E, 0x7E, 0x7D, 0x01]);
        ring.push_f3_text(12, "not a frame");
        ring.push_frame(15, &[0x4B, 0x12, 0x00, 0x00]);
        ring.push_frame(20, &[0x10, 0x01]);
        let window = ring.window(10, 15, 0);
        let mut expected = Vec::new();
        hdlc_frame(&[0x9E, 0x7E, 0x7D, 0x01], &mut expected);
        hdlc_frame(&[0x4B, 0x12, 0x00, 0x00], &mut expected);
        assert_eq!(window, Ok(expected.clone()));
        let total = u64::try_from(expected.len()).unwrap_or(u64::MAX);
        assert_eq!(ring.window(10, 15, 3), Err(WindowError::TooLarge { total }));
        assert_eq!(ring.window(15, 10, 0), Err(WindowError::BadRange));
        assert_eq!(ring.window(100, 200, 0), Ok(Vec::new()));
    }

    #[test]
    fn indication_encoding_is_capped() {
        let long = vec![0u8; MAX_ENTRY_BYTES.saturating_mul(2)];
        assert_eq!(encode_indication(1, 2, 3, &long).len(), MAX_ENTRY_BYTES);
    }

    #[test]
    fn boot_match_needs_both_ids() {
        assert!(same_boot(" ABC-1 \n", "abc-1"));
        assert!(!same_boot("", "abc"));
        assert!(!same_boot("abc", ""));
        assert!(!same_boot("abc", "abd"));
    }

    #[test]
    fn read_result_answers_each_reference() {
        let ring = RawRing::new();
        let first = ring.push_frame(1, &[0x9E, 9]).unwrap_or(0);
        let request = RawFrameRead {
            request_id: 4,
            version: 1,
            boot_id: "boot-a".to_owned(),
            raw_refs: vec![first, 99],
        };
        let result = read_result(&ring, &request, "boot-a");
        assert_eq!(result.request_id, 4);
        assert_eq!(result.status, ExtStatus::Ok as i32);
        assert_eq!(result.items.len(), 2);
        let found = result.items.first().cloned().unwrap_or_default();
        assert_eq!(found.status, ExtStatus::Ok as i32);
        assert_eq!(found.source, RawSource::Meta as i32);
        assert_eq!(found.data, vec![0x9E, 9]);
        let missing = result.items.get(1).cloned().unwrap_or_default();
        assert_eq!(missing.status, ExtStatus::NotFound as i32);
        assert_eq!(missing.raw_ref, 99);
        // Another boot finds nothing.
        let other = read_result(&ring, &request, "boot-b");
        assert!(
            other
                .items
                .iter()
                .all(|item| item.status == ExtStatus::NotFound as i32)
        );
    }

    #[test]
    fn window_chunks_split_and_mark_the_last() {
        let ring = RawRing::new();
        let frame = vec![0x10u8; 60_000];
        for ts in 0..10 {
            ring.push_frame(ts, &frame);
        }
        let request = QmdlWindowRequest {
            request_id: 8,
            version: 1,
            from_elapsed_ns: 0,
            to_elapsed_ns: 9,
            max_bytes: 0,
        };
        let chunks: Vec<QmdlChunk> = window_chunks(&ring, &request).collect();
        assert!(chunks.len() > 1);
        let total: usize = chunks.iter().map(|c| c.data.len()).sum();
        let last = chunks.last().cloned().unwrap_or_default();
        assert!(last.last);
        assert_eq!(last.total_bytes, u64::try_from(total).unwrap_or(0));
        assert!(
            chunks
                .iter()
                .rev()
                .skip(1)
                .all(|c| !c.last && c.total_bytes == 0)
        );
        assert!(
            chunks
                .iter()
                .enumerate()
                .all(|(i, c)| c.index == u32::try_from(i).unwrap_or(0))
        );
        assert!(
            chunks
                .iter()
                .all(|c| c.request_id == 8 && c.status == ExtStatus::Ok as i32)
        );

        let small = QmdlWindowRequest {
            max_bytes: 10,
            ..request
        };
        let refused: Vec<QmdlChunk> = window_chunks(&ring, &small).collect();
        assert_eq!(refused.len(), 1);
        let only = refused.first().cloned().unwrap_or_default();
        assert_eq!(only.status, ExtStatus::TooLarge as i32);
        assert!(only.last);
        assert_eq!(only.total_bytes, last.total_bytes);

        let empty = QmdlWindowRequest {
            from_elapsed_ns: 100,
            to_elapsed_ns: 200,
            ..request
        };
        let none: Vec<QmdlChunk> = window_chunks(&ring, &empty).collect();
        assert_eq!(none.len(), 1);
        assert!(none.first().is_some_and(|c| c.last && c.data.is_empty()));
    }

    #[test]
    fn a_read_reply_stops_at_the_byte_budget_and_leaves_the_rest_without_items() {
        use prost::Message;

        let ring = RawRing::new();
        let frame = vec![0x10u8; MAX_ENTRY_BYTES];
        let refs: Vec<u64> = (0..MAX_READ_REFS)
            .filter_map(|_| ring.push_frame(1, &frame))
            .collect();
        // The ring keeps 256 of these frames, so the oldest references are gone: ask for the
        // newest ones, which the ring holds.
        let held: Vec<u64> = refs.iter().rev().take(64).rev().copied().collect();
        let request = RawFrameRead {
            request_id: 5,
            version: 1,
            boot_id: "boot-a".to_owned(),
            raw_refs: held.clone(),
        };
        let result = read_result(&ring, &request, "boot-a");
        assert!(!result.items.is_empty());
        assert!(result.items.len() < held.len(), "the budget cut the reply");
        // The items are the first references, in order, and the cut leaves the later ones out.
        let answered: Vec<u64> = result.items.iter().map(|item| item.raw_ref).collect();
        assert_eq!(
            answered,
            held.iter()
                .copied()
                .take(answered.len())
                .collect::<Vec<_>>()
        );
        assert!(
            result
                .items
                .iter()
                .all(|item| item.status == ExtStatus::Ok as i32)
        );
        let data: usize = result.items.iter().map(|item| item.data.len()).sum();
        assert!(data <= READ_REPLY_BUDGET);
        assert!(result.encoded_len() < crate::limits::MAX_FRAME_BYTES);
        // A reply with the largest number of references that all fit stays under the limit too.
        let many = RawFrameRead {
            raw_refs: vec![u64::MAX; MAX_READ_REFS],
            ..request.clone()
        };
        let none = read_result(&ring, &many, "boot-a");
        assert_eq!(none.items.len(), MAX_READ_REFS);
        assert!(none.encoded_len() < crate::limits::MAX_FRAME_BYTES);
    }

    #[test]
    fn the_first_reference_always_gets_an_item() {
        let ring = RawRing::new();
        let frame = vec![0x10u8; MAX_ENTRY_BYTES];
        let first = ring.push_frame(1, &frame).unwrap_or(0);
        let request = RawFrameRead {
            request_id: 6,
            version: 1,
            boot_id: "boot-a".to_owned(),
            raw_refs: vec![first],
        };
        let result = read_result(&ring, &request, "boot-a");
        assert_eq!(result.items.len(), 1);
        assert_eq!(
            result.items.first().map(|item| item.data.len()),
            Some(MAX_ENTRY_BYTES)
        );
    }

    #[test]
    fn the_chunks_of_a_window_join_to_the_whole_window_with_escaped_bytes() {
        let ring = RawRing::new();
        // Bytes 0x7E and 0x7D need escapes, so the framed size differs from the raw size.
        let frame: Vec<u8> = (0..40_000u32)
            .map(|n| match n % 4 {
                0 => 0x7E,
                1 => 0x7D,
                _ => 0x11,
            })
            .collect();
        for ts in 0..12 {
            ring.push_frame(ts, &frame);
        }
        let request = QmdlWindowRequest {
            request_id: 9,
            version: 1,
            from_elapsed_ns: 2,
            to_elapsed_ns: 10,
            max_bytes: 0,
        };
        let whole = ring.window(2, 10, 0).unwrap_or_default();
        let chunks: Vec<QmdlChunk> = window_chunks(&ring, &request).collect();
        let joined: Vec<u8> = chunks.iter().flat_map(|c| c.data.iter().copied()).collect();
        assert_eq!(joined, whole);
        assert!(chunks.iter().all(|c| c.data.len() <= WINDOW_CHUNK_BYTES));
        assert!(
            chunks
                .iter()
                .rev()
                .skip(1)
                .all(|c| c.data.len() == WINDOW_CHUNK_BYTES)
        );
        let last = chunks.last().cloned().unwrap_or_default();
        assert!(last.last);
        assert_eq!(last.total_bytes, u64::try_from(whole.len()).unwrap_or(0));
    }

    #[test]
    fn a_window_read_takes_the_ring_in_small_steps() {
        let ring = RawRing::new();
        // More entries than one step takes: the read still finds them all.
        for ts in 0..1000 {
            ring.push_frame(ts, &[0x10, 0x00, 0x01]);
        }
        let whole = ring.window(0, 999, 0).unwrap_or_default();
        let mut expected = Vec::new();
        for _ in 0..1000 {
            hdlc_frame(&[0x10, 0x00, 0x01], &mut expected);
        }
        assert_eq!(whole, expected);
        let request = QmdlWindowRequest {
            request_id: 1,
            version: 1,
            from_elapsed_ns: 0,
            to_elapsed_ns: 999,
            max_bytes: 0,
        };
        let total: usize = window_chunks(&ring, &request).map(|c| c.data.len()).sum();
        assert_eq!(total, expected.len());
        // A reversed range gives one error chunk.
        let reversed = QmdlWindowRequest {
            from_elapsed_ns: 5,
            to_elapsed_ns: 1,
            ..request
        };
        let only: Vec<QmdlChunk> = window_chunks(&ring, &reversed).collect();
        assert_eq!(only.len(), 1);
        assert_eq!(
            only.first().map(|c| c.error_code.as_str()),
            Some("bad_range")
        );
    }

    #[test]
    fn one_read_groups_every_waiting_record_up_to_the_batch_limit() {
        // The session sends what waits in the ring when it wakes. With the records already in the
        // ring (no session running), one read takes all of them in one batch: this is the
        // grouping that replaced the throttle window, and it does not depend on timing.
        let ring = RawRing::new();
        let start = ring.live_cursor();
        for n in 0..200_i64 {
            assert!(ring.push_frame(2_000 + n, &[0x10, 0x00, 0x02]).is_some());
        }
        let read = ring.read(
            StreamKind::RawFrames,
            start,
            MAX_BATCH_RECORDS,
            MAX_BATCH_BYTES,
        );
        assert_eq!(read.records.len(), 200);
        assert_ne!(read.next_cursor, start);
        // Nothing is left for a second batch.
        let again = ring.read(
            StreamKind::RawFrames,
            read.next_cursor,
            MAX_BATCH_RECORDS,
            MAX_BATCH_BYTES,
        );
        assert!(again.records.is_empty());
        assert_eq!(again.next_cursor, read.next_cursor);
    }

    #[test]
    fn streaming_flag_switches() {
        let ring = RawRing::new();
        assert!(!ring.streaming());
        ring.set_streaming(true);
        assert!(ring.streaming());
    }

    #[test]
    fn a_push_wakes_the_session_only_while_streaming_and_armed() {
        let ring = RawRing::new();
        let (tx, rx) = crossbeam_channel::bounded::<()>(1);
        // Not armed: no wake, even while streaming.
        ring.set_streaming(true);
        assert!(ring.push_frame(1, &[0x10, 0x00]).is_some());
        assert!(rx.try_recv().is_err());
        // Armed but not streaming: no wake.
        ring.set_waker(Some(tx));
        ring.set_streaming(false);
        assert!(ring.push_frame(2, &[0x10, 0x00]).is_some());
        assert!(rx.try_recv().is_err());
        // Armed and streaming: one wake, and a second push does not block on the full slot.
        ring.set_streaming(true);
        assert!(ring.push_frame(3, &[0x10, 0x00]).is_some());
        assert!(ring.push_frame(4, &[0x10, 0x00]).is_some());
        assert!(rx.try_recv().is_ok());
        assert!(rx.try_recv().is_err());
        // Cleared: no wake again.
        ring.set_waker(None);
        assert!(ring.push_frame(5, &[0x10, 0x00]).is_some());
        assert!(rx.try_recv().is_err());
    }
}
