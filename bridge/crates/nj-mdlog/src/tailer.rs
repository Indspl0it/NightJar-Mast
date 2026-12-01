//! Reads the QMDL files of `diag_mdlog` in order and deletes each one after use.
//!
//! The logger writes one file at a time and starts a new file when the current one reaches its
//! size limit. File names hold the start time, so name order is write order. The tailer reads
//! the oldest file. At its end it looks for a newer file: when one exists, the logger has moved
//! on, so the old file is complete; the tailer deletes it and goes on with the next one. When
//! no newer file exists, the logger may still write, so the tailer waits for more bytes.
//!
//! The folder is listed once, and again only when a flag says that a file was created. The
//! folder watch raises that flag. A tailer with no flag lists the folder at every look.

use std::collections::VecDeque;
use std::fs::{self, File, OpenOptions};
use std::io::{ErrorKind, Read};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use rustix::fs::FallocateFlags;
use rustix::io::Errno;

use crate::error::MdlogError;
use crate::paths::is_qmdl;

/// Most folder entries looked at by one listing.
pub const MAX_DIR_ENTRIES: usize = 1024;

/// The tailer frees the bytes it has read when this many (at least) wait to be freed. The count
/// is the only trigger: nothing runs on a timer.
const PUNCH_STEP: u64 = 1024 * 1024;

/// The block size that a freed range is aligned to.
const PUNCH_ALIGN: u64 = 4096;

/// Set when the file system refused to free file ranges. Set once; the tailers then stop trying.
static HOLE_PUNCH_UNSUPPORTED: AtomicBool = AtomicBool::new(false);

/// True when the file system of the log folder refused to free the bytes that were read. The
/// RAM folder then holds each file until the logger ends it, and the mount size is the only cap.
pub fn hole_punch_unsupported() -> bool {
    HOLE_PUNCH_UNSUPPORTED.load(Ordering::Acquire)
}

/// Counters of the tailer. All counters saturate.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct TailStats {
    /// Bytes read from QMDL files.
    pub bytes_read: u64,
    /// Files read to the end and deleted.
    pub files_consumed: u64,
    /// Files that could not be opened and were skipped.
    pub files_skipped: u64,
    /// Bytes of read data that were freed from the files (hole punch).
    pub bytes_freed: u64,
}

/// The file being read.
#[derive(Debug)]
struct Current {
    path: PathBuf,
    file: File,
    /// Bytes read from the file so far.
    offset: u64,
    /// Bytes from the start that are freed already.
    freed: u64,
    /// False when the file is open for reading only: it cannot free ranges.
    writable: bool,
}

impl Current {
    /// Frees the bytes that were read and are not freed yet, when at least [`PUNCH_STEP`] wait.
    /// The data is in the caller's buffer already. `freed` is the counter to add to.
    fn free_read_bytes(&mut self, freed_total: &mut u64) {
        if !self.writable || hole_punch_unsupported() {
            return;
        }
        let end = self.offset.saturating_sub(self.offset % PUNCH_ALIGN);
        let len = end.saturating_sub(self.freed);
        if len < PUNCH_STEP {
            return;
        }
        let flags = FallocateFlags::KEEP_SIZE | FallocateFlags::PUNCH_HOLE;
        match rustix::fs::fallocate(&self.file, flags, self.freed, len) {
            Ok(()) => {
                self.freed = end;
                *freed_total = freed_total.saturating_add(len);
            }
            Err(Errno::OPNOTSUPP | Errno::NOSYS) => {
                if !HOLE_PUNCH_UNSUPPORTED.swap(true, Ordering::AcqRel) {
                    log::warn!("mdlog: the log folder cannot free read bytes; files stay whole");
                }
            }
            Err(err) => log::debug!("mdlog: freeing read bytes failed: {err}"),
        }
    }
}

/// Tails the QMDL files in one folder.
#[derive(Debug)]
pub struct QmdlTailer {
    dir: PathBuf,
    current: Option<Current>,
    /// Files that come after `current`, in name order. Filled by a listing of the folder.
    pending: VecDeque<PathBuf>,
    /// True after the first listing.
    listed: bool,
    /// Raised by the folder watch when a file is created. `None`: list at every look.
    created: Option<Arc<AtomicBool>>,
    stats: TailStats,
}

/// The QMDL files in `dir`, in name order. A missing folder has no files.
fn qmdl_files(dir: &Path) -> Result<Vec<PathBuf>, MdlogError> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == ErrorKind::NotFound => return Ok(Vec::new()),
        Err(err) => return Err(MdlogError::io("mdlog folder read", err)),
    };
    let mut files: Vec<PathBuf> = entries
        .take(MAX_DIR_ENTRIES)
        .filter_map(Result::ok)
        .filter(|entry| entry.file_type().is_ok_and(|t| t.is_file()))
        .map(|entry| entry.path())
        .filter(|path| is_qmdl(path))
        .collect();
    files.sort();
    Ok(files)
}

impl QmdlTailer {
    /// A tailer for the folder `dir`.
    pub fn new(dir: &Path) -> Self {
        Self {
            dir: dir.to_path_buf(),
            current: None,
            pending: VecDeque::new(),
            listed: false,
            created: None,
            stats: TailStats::default(),
        }
    }

    /// A tailer that lists the folder only when `created` was raised since the last listing.
    pub fn with_created_flag(dir: &Path, created: Arc<AtomicBool>) -> Self {
        let mut tailer = Self::new(dir);
        tailer.created = Some(created);
        tailer
    }

    /// Lists the folder when that is needed: the first time, at every look when there is no
    /// watch flag, or when the flag was raised. The flag is cleared before the listing, so a file
    /// that is created during the listing raises it again.
    fn refresh(&mut self) -> Result<(), MdlogError> {
        let needed = !self.listed
            || self
                .created
                .as_ref()
                .is_none_or(|flag| flag.swap(false, Ordering::AcqRel));
        if !needed {
            return Ok(());
        }
        let mut files = qmdl_files(&self.dir)?;
        if let Some(current) = self.current.as_ref() {
            files.retain(|path| path.as_path() > current.path.as_path());
        }
        self.pending = files.into();
        self.listed = true;
        Ok(())
    }

    /// The counters.
    pub fn stats(&self) -> TailStats {
        self.stats
    }

    /// The file being read, if any.
    pub fn current_path(&self) -> Option<&Path> {
        self.current.as_ref().map(|c| c.path.as_path())
    }

    /// Reads the next bytes into `buf`. Returns 0 when no new byte is available now.
    ///
    /// Each call looks at a bounded number of files: it finishes at most
    /// [`MAX_DIR_ENTRIES`] complete files before it returns 0.
    ///
    /// # Errors
    ///
    /// [`MdlogError::Io`] when the folder cannot be read, or a read or a delete fails.
    pub fn read_chunk(&mut self, buf: &mut [u8]) -> Result<usize, MdlogError> {
        if buf.is_empty() {
            return Ok(0);
        }
        for _ in 0..MAX_DIR_ENTRIES {
            if self.current.is_none() && !self.open_oldest()? {
                return Ok(0);
            }
            let Some(current) = self.current.as_mut() else {
                return Ok(0);
            };
            let n = match current.file.read(buf) {
                Ok(n) => n,
                Err(err) if err.kind() == ErrorKind::Interrupted => continue,
                Err(err) => return Err(MdlogError::io("mdlog file read", err)),
            };
            if n > 0 {
                let n64 = u64::try_from(n).unwrap_or(u64::MAX);
                self.stats.bytes_read = self.stats.bytes_read.saturating_add(n64);
                current.offset = current.offset.saturating_add(n64);
                current.free_read_bytes(&mut self.stats.bytes_freed);
                return Ok(n);
            }
            // End of the file. It is complete only when the logger has started a newer file.
            if !self.newer_file_exists()? {
                return Ok(0);
            }
            self.finish_current()?;
        }
        Ok(0)
    }

    /// Opens the oldest QMDL file. Returns false when there is none. A file that cannot be
    /// opened (for example deleted in between) is skipped and counted.
    fn open_oldest(&mut self) -> Result<bool, MdlogError> {
        self.refresh()?;
        while let Some(path) = self.pending.pop_front() {
            // Opened for writing too, so the read bytes can be freed. A file that refuses a
            // write open is read without freeing.
            let opened = OpenOptions::new()
                .read(true)
                .write(true)
                .open(&path)
                .map(|file| (file, true))
                .or_else(|_| File::open(&path).map(|file| (file, false)));
            match opened {
                Ok((file, writable)) => {
                    self.current = Some(Current {
                        path,
                        file,
                        offset: 0,
                        freed: 0,
                        writable,
                    });
                    return Ok(true);
                }
                Err(err) => {
                    log::warn!("mdlog: skipping {}: {err}", path.display());
                    self.stats.files_skipped = self.stats.files_skipped.saturating_add(1);
                    if err.kind() != ErrorKind::NotFound {
                        // A file that stays unreadable would block the queue: remove it.
                        let _ = fs::remove_file(&path);
                    }
                }
            }
        }
        Ok(false)
    }

    fn newer_file_exists(&mut self) -> Result<bool, MdlogError> {
        if self.current.is_none() {
            return Ok(false);
        }
        self.refresh()?;
        Ok(!self.pending.is_empty())
    }

    /// Deletes the current file and forgets it.
    fn finish_current(&mut self) -> Result<(), MdlogError> {
        let Some(current) = self.current.take() else {
            return Ok(());
        };
        drop(current.file);
        match fs::remove_file(&current.path) {
            Ok(()) => {}
            Err(err) if err.kind() == ErrorKind::NotFound => {}
            Err(err) => return Err(MdlogError::io("mdlog file delete", err)),
        }
        self.stats.files_consumed = self.stats.files_consumed.saturating_add(1);
        Ok(())
    }

    /// Forgets the current file without reading more. The caller deletes the files.
    pub fn reset(&mut self) {
        self.current = None;
        self.pending.clear();
        self.listed = false;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn read_bytes_are_freed_and_the_file_keeps_its_size() {
        let dir = std::env::temp_dir().join(format!("nj-tailer-punch-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("a test folder");
        let path = dir.join("a.qmdl");
        let data = vec![0xAB_u8; 3 * 1024 * 1024];
        fs::File::create(&path)
            .and_then(|mut f| f.write_all(&data))
            .expect("a test file");

        let mut tailer = QmdlTailer::new(&dir);
        let mut buf = vec![0_u8; 64 * 1024];
        let mut total = 0_usize;
        loop {
            let n = tailer.read_chunk(&mut buf).expect("a read");
            if n == 0 {
                break;
            }
            assert!(
                buf.iter().take(n).all(|b| *b == 0xAB),
                "the bytes are intact"
            );
            total = total.saturating_add(n);
        }

        assert_eq!(total, data.len());
        // The size stays (KEEP_SIZE). Whether the file system freed the bytes depends on it; a
        // refusal sets the flag and the stats stay at 0.
        assert_eq!(
            fs::metadata(&path).expect("metadata").len(),
            data.len() as u64
        );
        assert!(tailer.stats().bytes_freed > 0 || hole_punch_unsupported());
        let _ = fs::remove_dir_all(&dir);
    }
}
