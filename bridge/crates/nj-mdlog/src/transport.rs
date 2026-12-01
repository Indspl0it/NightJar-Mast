//! The mdlog transport: starts `diag_mdlog`, tails its files and gives HDLC frames.

use std::collections::VecDeque;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering};
use std::thread::JoinHandle;

use nj_core::{BridgeError, ChangeHub, Frame, MAX_FRAME_LEN, Transport, Wait};
use nj_diag::mask::MaskSet;
use nj_exec::{Clock, ExecBackend, LoggerProcess, MdlogFileSizeMb, Runner};
use nj_hdlc::Deframer;

use crate::dirwatch::DirWatch;
use crate::error::MdlogError;
use crate::paths::{
    MdlogPaths, mount_out_dir, prepare_dirs, purge_qmdl, unmount_out_dir, write_mask,
};
use crate::tailer::QmdlTailer;

/// The transport name. The F3 and log-packet decoders list it next to `diag`.
pub const TRANSPORT_NAME: &str = "mdlog";

/// Bytes read from a QMDL file per read.
pub const READ_CHUNK: usize = 65_536;

/// How many log files of `-s` size the RAM filesystem can hold: the mount size is the hard cap
/// and a backstop. On the CPH2649 (OxygenOS 16.0.10.501) `diag_mdlog` does not split files by
/// `-s` (`-c -s 4 -n 3` gave one 24 MB file in 40 s), so the tailer frees the bytes it has read
/// (hole punch) and RAM holds only unread bytes. The mount size is `-s` times this number, 64 MB
/// with the 4 MB file size. A full mount ends the logger, and the reader opens the transport
/// again.
const OUT_RAM_FILES: u32 = 16;

/// Set by the transport order logic when no direct log transport works.
static FALLBACK_SELECTED: AtomicBool = AtomicBool::new(false);

/// Selects or deselects the fallback. The wiring opens the mdlog transport only while it is
/// selected, so `diag_mdlog` never runs next to a direct transport.
pub fn set_fallback_selected(selected: bool) {
    FALLBACK_SELECTED.store(selected, Ordering::Release);
}

/// True while the fallback is selected.
pub fn fallback_selected() -> bool {
    FALLBACK_SELECTED.load(Ordering::Acquire)
}

/// Why a request ends the logger session. The requester stores it in
/// [`MdlogConfig::restart_cause`] before it adds one to [`MdlogConfig::restart`]; the reader log
/// names it. It carries no other meaning.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RestartCause {
    /// The app chose another mask set.
    MaskChange,
    /// The modem restarted and starts with no mask.
    ModemRestart,
}

impl RestartCause {
    /// The value for [`MdlogConfig::restart_cause`].
    pub const fn code(self) -> u8 {
        match self {
            Self::MaskChange => 1,
            Self::ModemRestart => 2,
        }
    }

    /// The cause of a stored value. A value that no cause has gives `None`.
    pub const fn from_code(code: u8) -> Option<Self> {
        match code {
            1 => Some(Self::MaskChange),
            2 => Some(Self::ModemRestart),
            _ => None,
        }
    }

    /// A fixed text for the log.
    pub const fn label(self) -> &'static str {
        match self {
            Self::MaskChange => "mask change",
            Self::ModemRestart => "modem restart",
        }
    }
}

/// What a read does when no byte is there yet.
#[derive(Debug, Clone)]
pub enum IdleMode {
    /// Gives an empty frame at once. For tests only: a reader thread that calls this in a loop
    /// spins.
    Return,
    /// Blocks until the logger writes a file in the log folder, the logger ends, or the hub is
    /// notified or closed (the shutdown). Nothing reads on a timer.
    Block(Arc<ChangeHub>),
}

/// What the transport needs.
#[derive(Debug, Clone)]
pub struct MdlogConfig {
    /// What a read does when no byte is there.
    pub idle: IdleMode,
    /// The folders and the mask file.
    pub paths: MdlogPaths,
    /// The size of one QMDL file (`-s`).
    pub file_size_mb: MdlogFileSizeMb,
    /// True: the bridge mounts a RAM filesystem on the output folder, and the logger writes there,
    /// so the log stream never touches flash. A refused mount fails the open: there is no fallback
    /// to a folder on flash. False only in tests, which have no right to mount.
    pub out_in_memory: bool,
    /// The SELinux label for the folders. `None` sets no label (tests).
    pub label: Option<&'static [u8]>,
    /// The mask set that the logger applies.
    pub mask: MaskSet,
    /// Counts the requests to end the logger session. The mask is the `diag_mdlog` cfg file, so a
    /// new mask or a modem restart means a new session. A request adds one to the counter and
    /// notifies the hub of [`IdleMode::Block`]. A read that sees a new value ends the session with
    /// [`BridgeError::Restart`], and the reader opens the transport again with the mask that is
    /// wanted then.
    pub restart: Arc<AtomicU64>,
    /// The [`RestartCause`] code of the last request, for the log. A value that no cause has
    /// names no cause.
    pub restart_cause: Arc<AtomicU8>,
    /// The `CLOCK_BOOTTIME` time in nanoseconds, for the frame receive time.
    pub clock_ns: fn() -> i64,
}

/// Counters of the transport. All counters saturate.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct MdlogStats {
    /// Frames given to the reader.
    pub frames: u64,
    /// Times the logger was started.
    pub logger_starts: u64,
    /// Times the logger ended by itself while the transport was open.
    pub logger_exits: u64,
    /// Times the logger did not stop on request and was killed.
    pub forced_stops: u64,
    /// QMDL files deleted at open and close (left over or not read to the end).
    pub files_purged: u64,
    /// Frames that were decoded but not read before a close.
    pub frames_lost_on_close: u64,
    /// Times the folders could not be labelled.
    pub label_failures: u64,
}

/// The `diag_mdlog` fallback transport.
///
/// [`Transport::open`] prepares the folders, deletes left-over QMDL files, writes the mask
/// file and starts the logger. [`Transport::read`] gives one HDLC frame per call. When no byte is
/// available yet it blocks ([`IdleMode::Block`]) until the log folder changes or the logger ends,
/// and then gives an empty frame so that the reader reads again. When the logger ends
/// by itself, `read` returns [`BridgeError::Closed`] and the reader thread opens the
/// transport again. [`Transport::close`] (and drop) stops the logger with `diag_mdlog -k` and
/// deletes every QMDL file.
pub struct MdlogTransport<B: ExecBackend, C: Clock> {
    config: MdlogConfig,
    runner: Runner<B, C>,
    logger: Option<LoggerProcess<B::Process>>,
    tailer: QmdlTailer,
    deframer: Deframer,
    /// Frames that the last chunk held and that no `read` has given yet: all bytes in one buffer,
    /// and the length of each frame. Both keep their allocation between chunks.
    queue: Vec<u8>,
    queue_lens: VecDeque<usize>,
    /// Offset in `queue` of the next frame to give.
    queue_head: usize,
    buf: Vec<u8>,
    stats: MdlogStats,
    /// The kernel watch on the log folder, while the logger runs in [`IdleMode::Block`].
    watch: Option<DirWatch>,
    /// The thread that notifies the hub when the logger ends.
    exit_thread: Option<JoinHandle<()>>,
    /// True while this transport has the RAM filesystem mounted.
    mounted: bool,
    /// The value of [`MdlogConfig::restart`] that this session counts from.
    restart_seen: u64,
}

impl<B: ExecBackend, C: Clock> MdlogTransport<B, C> {
    /// A closed transport.
    pub fn new(config: MdlogConfig, runner: Runner<B, C>) -> Self {
        let tailer = QmdlTailer::new(&config.paths.out_dir);
        let config_restart_now = config.restart.load(Ordering::Acquire);
        Self {
            config,
            runner,
            logger: None,
            tailer,
            deframer: Deframer::with_max_len(MAX_FRAME_LEN),
            queue: Vec::new(),
            queue_lens: VecDeque::new(),
            queue_head: 0,
            buf: vec![0; READ_CHUNK],
            stats: MdlogStats::default(),
            watch: None,
            exit_thread: None,
            mounted: false,
            restart_seen: config_restart_now,
        }
    }

    /// Sets the value of [`MdlogConfig::restart`] that this session counts from. A caller that
    /// chooses the mask reads the counter before it chooses, and passes that value here, so a
    /// request that comes between the choice and the logger start still ends the session.
    pub fn set_restart_baseline(&mut self, seen: u64) {
        self.restart_seen = seen;
    }

    /// The counters.
    pub fn stats(&self) -> MdlogStats {
        self.stats
    }

    /// True while the logger runs.
    pub fn is_open(&self) -> bool {
        self.logger.is_some()
    }

    /// The runner, for tests that look at the fake backend.
    pub fn runner(&self) -> &Runner<B, C> {
        &self.runner
    }

    fn start(&mut self) -> Result<(), MdlogError> {
        let labelled = prepare_dirs(&self.config.paths, self.config.label)?;
        if !labelled {
            self.stats.label_failures = self.stats.label_failures.saturating_add(1);
        }
        if self.config.out_in_memory {
            self.mounted = true;
            let size =
                u32::from(self.config.file_size_mb.megabytes()).saturating_mul(OUT_RAM_FILES);
            mount_out_dir(&self.config.paths, size, self.config.label)?;
        }
        self.purge()?;
        write_mask(&self.config.paths, &self.config.mask)?;
        self.tailer.reset();
        self.deframer.reset();
        self.clear_queue();
        let logger = self.runner.start_logger(self.config.file_size_mb)?;
        // Keep the logger first: a failed step below ends in `stop`, which must find it.
        let exit = logger.exit_watch();
        self.logger = Some(logger);
        self.stats.logger_starts = self.stats.logger_starts.saturating_add(1);
        if let IdleMode::Block(hub) = &self.config.idle {
            let created = Arc::new(AtomicBool::new(false));
            let watch = DirWatch::start(
                &self.config.paths.out_dir,
                Arc::clone(hub),
                Some(Arc::clone(&created)),
            )
            .map_err(|err| MdlogError::io("mdlog folder watch", err))?;
            self.watch = Some(watch);
            self.tailer = QmdlTailer::with_created_flag(&self.config.paths.out_dir, created);
            match exit {
                Some(exit) => {
                    let hub = Arc::clone(hub);
                    let thread = std::thread::Builder::new()
                        .name("nj-mdlog-exit".to_owned())
                        .spawn(move || {
                            let _ = exit.wait(None);
                            hub.notify();
                        })
                        .map_err(|err| MdlogError::io("mdlog exit watch", err))?;
                    self.exit_thread = Some(thread);
                }
                None => log::warn!(
                    "mdlog: no exit handle for the logger; an end of the logger shows at the next folder change"
                ),
            }
        }
        Ok(())
    }

    fn purge(&mut self) -> Result<(), MdlogError> {
        let removed = purge_qmdl(&self.config.paths.out_dir)?;
        let removed = u64::try_from(removed).unwrap_or(u64::MAX);
        self.stats.files_purged = self.stats.files_purged.saturating_add(removed);
        Ok(())
    }

    /// Stops the logger (when it runs) and deletes every QMDL file.
    fn stop(&mut self) -> Result<(), MdlogError> {
        if let Some(logger) = self.logger.take() {
            let stop = self.runner.stop_logger(logger);
            if stop.forced {
                self.stats.forced_stops = self.stats.forced_stops.saturating_add(1);
            }
        }
        // The logger ended, so the exit thread ends too.
        if let Some(thread) = self.exit_thread.take()
            && thread.join().is_err()
        {
            log::warn!("mdlog: the exit watch thread ended with a panic");
        }
        if let Some(mut watch) = self.watch.take() {
            watch.stop();
        }
        let lost = u64::try_from(self.queue_lens.len()).unwrap_or(u64::MAX);
        self.stats.frames_lost_on_close = self.stats.frames_lost_on_close.saturating_add(lost);
        self.clear_queue();
        self.deframer.reset();
        self.tailer.reset();
        let purged = self.purge();
        // Unmount last: the files are gone and the logger has ended.
        let unmounted = if self.mounted {
            self.mounted = false;
            unmount_out_dir(&self.config.paths)
        } else {
            Ok(())
        };
        purged.and(unmounted)
    }

    fn clear_queue(&mut self) {
        self.queue.clear();
        self.queue_lens.clear();
        self.queue_head = 0;
    }

    /// Gives the next queued frame, if any, and returns whether there was one.
    fn give_queued(&mut self, frame: &mut Frame) -> Result<bool, BridgeError> {
        let Some(len) = self.queue_lens.pop_front() else {
            return Ok(false);
        };
        let end = self.queue_head.saturating_add(len);
        frame.clear();
        frame.extend(self.queue.get(self.queue_head..end).unwrap_or_default())?;
        self.queue_head = end;
        if self.queue_lens.is_empty() {
            self.clear_queue();
        }
        self.stamp(frame);
        Ok(true)
    }

    fn stamp(&mut self, frame: &mut Frame) {
        frame.set_received_ns((self.config.clock_ns)());
        self.stats.frames = self.stats.frames.saturating_add(1);
    }
}

impl<B, C> Transport for MdlogTransport<B, C>
where
    B: ExecBackend + Send,
    B::Process: Send,
    C: Clock + Send,
{
    fn name(&self) -> &'static str {
        TRANSPORT_NAME
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        if self.logger.is_some() {
            return Ok(());
        }
        if let Err(err) = self.start() {
            // Leave nothing behind after a failed start.
            let _ = self.stop();
            return Err(err.into());
        }
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        if self.logger.is_none() {
            return Err(BridgeError::NotOpen {
                name: TRANSPORT_NAME,
            });
        }
        if self.give_queued(frame)? {
            return Ok(());
        }
        // A new mask or a modem restart ends this session. The reader opens a new one. This is a
        // planned end, not a failure, so it has its own error.
        if self.config.restart.load(Ordering::Acquire) != self.restart_seen {
            let cause = RestartCause::from_code(self.config.restart_cause.load(Ordering::Acquire))
                .map_or("restart request", RestartCause::label);
            log::info!("mdlog: the logger session ends for a planned restart ({cause})");
            return Err(BridgeError::Restart {
                name: TRANSPORT_NAME,
                cause,
            });
        }
        // Read the epoch before the folder, so that a write during the read is not lost.
        let seen = match &self.config.idle {
            IdleMode::Block(hub) => Some(hub.epoch()),
            IdleMode::Return => None,
        };
        let n = self
            .tailer
            .read_chunk(&mut self.buf)
            .map_err(BridgeError::from)?;
        if n > 0 {
            let chunk = self.buf.get(..n).unwrap_or_default();
            let (queue, lens) = (&mut self.queue, &mut self.queue_lens);
            self.deframer.push_with(chunk, |payload| {
                queue.extend_from_slice(payload);
                lens.push_back(payload.len());
            });
            if self.give_queued(frame)? {
                return Ok(());
            }
            frame.clear();
            return Ok(());
        }
        // No new byte. A logger that ended by itself gives no more files.
        let exited = match self.logger.as_mut().map(LoggerProcess::check_exited) {
            Some(Ok(state)) => state.is_some(),
            Some(Err(err)) => {
                log::warn!("mdlog: could not read the logger state: {err}");
                false
            }
            None => false,
        };
        if exited {
            log::warn!("mdlog: diag_mdlog ended by itself");
            self.stats.logger_exits = self.stats.logger_exits.saturating_add(1);
            return Err(BridgeError::Closed {
                name: TRANSPORT_NAME,
            });
        }
        frame.clear();
        if let (IdleMode::Block(hub), Some(seen)) = (&self.config.idle, seen) {
            // Nothing to read and the logger runs: block until the folder changes, the logger
            // ends or the shutdown closes the hub. The caller then reads again.
            if hub.wait_after(seen, None) == Wait::Closed {
                return Err(BridgeError::Closed {
                    name: TRANSPORT_NAME,
                });
            }
            // The wake can be a restart request. The next read sees it.
        }
        Ok(())
    }

    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported {
            what: "the mdlog transport only reads",
        })
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        self.stop().map_err(BridgeError::from)
    }
}

impl<B: ExecBackend, C: Clock> Drop for MdlogTransport<B, C> {
    fn drop(&mut self) {
        if self.logger.is_some()
            && let Err(err) = self.stop()
        {
            log::warn!("mdlog: cleanup at drop failed: {err}");
        }
    }
}

impl<B: ExecBackend, C: Clock> std::fmt::Debug for MdlogTransport<B, C> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MdlogTransport")
            .field("paths", &self.config.paths)
            .field("open", &self.logger.is_some())
            .field("pending", &self.queue_lens.len())
            .field("stats", &self.stats)
            .finish()
    }
}
