//! Fixed numbers of the app protocol and the hard caps of the server.
//!
//! The protocol values copy the constants of the contract module (`IpcConstants`). A change to a
//! protocol value is a protocol change and needs a new API level.

use std::time::Duration;

/// Lowest protocol API level that the bridge accepts in `Hello`.
pub const MIN_API_LEVEL: u32 = 1;

/// Highest protocol API level that the bridge accepts in `Hello`.
pub const MAX_API_LEVEL: u32 = 1;

/// Minor version of the event schema that the bridge produces.
pub const SCHEMA_MINOR: u32 = 0;

/// Size of the length prefix in front of each frame: an unsigned 32-bit big-endian integer.
pub const FRAME_LENGTH_PREFIX_BYTES: usize = 4;

/// Largest permitted encoded `Frame`, in bytes (1 MiB). The length prefix is not included.
pub const MAX_FRAME_BYTES: usize = 1_048_576;

/// Largest number of events in one `EventBatch`. When this many events wait, the bridge sends.
pub const BATCH_MAX_EVENTS: usize = 256;

/// Exact length of `Hello.identifier_salt`, in bytes.
pub const IDENTIFIER_SALT_BYTES: usize = 32;

/// Exact length of a SHA-256 digest, in bytes.
pub const SHA256_BYTES: usize = 32;

/// Largest encoded `NormalizedEvent` that the ring keeps (64 KiB). A larger event is dropped and
/// counted.
pub const MAX_EVENT_BYTES: usize = 65_536;

/// Largest number of bytes that the length delimiter and field tag add to one event inside an
/// `EventBatch`: one tag byte and a varint length of at most five bytes.
pub const EVENT_DELIMITER_MAX_BYTES: usize = 6;

/// Byte budget for the events of one `EventBatch` (960 KiB). The rest of the 1 MiB frame limit
/// is room for the batch header fields and the frame wrapper.
pub const BATCH_BYTE_BUDGET: usize = 983_040;

/// Largest number of delimiter bytes of a full batch: [`BATCH_MAX_EVENTS`] times
/// [`EVENT_DELIMITER_MAX_BYTES`].
pub const BATCH_DELIMITER_RESERVE: usize = 1_536;

/// Smallest free byte budget in a batch before the session reads more records from the ring:
/// one event of the largest size with its delimiter, plus the delimiters of a full batch.
pub const BATCH_READ_RESERVE: usize = 67_078;

/// Largest number of ring reads in one session poll. This bounds the time of one poll.
pub const MAX_RING_READS_PER_POLL: usize = 16;

/// Longest time that a write to the app socket may make no progress (20 s). The writer waits
/// for the socket to take bytes, so an app that reads slowly for a moment keeps its link; an app
/// that reads nothing for this long is disconnected. 20 s is the longest time that the app waits
/// for one bridge answer by default (a ring replay window), so every request of such an app has
/// timed out already. Its events stay in the ring, and it catches up with `Subscribe.from_seq`
/// after it connects again.
pub const WRITE_TIMEOUT: Duration = Duration::from_secs(20);

/// Capacity of the control lane of the writer thread: replies and protocol frames waiting to be
/// written. The session thread waits while it is full; a reply is never dropped. The replies in
/// flight are bounded by the request queues, so the lane fills only when the app reads nothing.
pub const CONTROL_QUEUE_LEN: usize = 256;

/// Time limit of a wait of the session threads for a full queue to drain. A closed socket ends a
/// blocked read at once, so no thread polls with this interval while idle.
pub const READ_POLL: Duration = Duration::from_millis(200);

/// Size of the read buffer of the reader thread.
pub const READ_CHUNK_BYTES: usize = 65_536;

/// Capacity of the queue from the reader and worker threads to the session thread.
pub const SESSION_QUEUE_LEN: usize = 256;

/// Capacity of the request queue from the session thread to the worker thread. A request that
/// does not fit is refused at once with a busy answer.
pub const JOB_QUEUE_LEN: usize = 32;

/// Number of appended events after which the ring map is written to storage. The ring map is also
/// written when an app session ends, when an app connects, and at shutdown. Nothing writes it on
/// a timer, so a quiet phone makes no storage write.
pub const RING_SYNC_RECORDS: u64 = 512;

/// Default time limit for the drain at shutdown.
pub const DEFAULT_DRAIN_TIMEOUT: Duration = Duration::from_secs(2);

/// Time limit for the write of the busy answer to a second connection.
pub const BUSY_WRITE_TIMEOUT: Duration = Duration::from_secs(1);

/// Longest wait of a closing session for its worker thread. A worker that runs longer is left
/// to finish alone, so a slow handler cannot block new connections for ever.
pub const WORKER_EXIT_WAIT: Duration = Duration::from_secs(10);

/// Most sessions whose connection closed while their threads still finish. A new connection
/// starts at once while fewer are finishing; one more is refused as busy, which bounds the
/// threads that app restarts during long requests can leave behind.
pub const MAX_ENDING_SESSIONS: usize = 4;

/// Ring record kind of one encoded `NormalizedEvent`. Other kinds in the ring are skipped.
pub const EVENT_RECORD_KIND: u16 = 0x0E01;

/// Capability ID that the bridge always reports in `HelloAck`.
pub const CAPABILITY_BRIDGE_RUNNING: &str = "bridge.running";
