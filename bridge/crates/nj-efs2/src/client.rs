//! The read-only EFS2 client: read a file, list a directory, stat a path.
//!
//! The client sends requests through an [`Efs2Port`]. In the bridge the port is the DIAG
//! command channel, which checks its own opcode allow-list, matches the reply by its echo,
//! drains late replies and applies the request time limit. The client adds the EFS2 rules:
//!
//! * every request passes [`check_read_only`] before it reaches the port, so this client can
//!   never change the modem file system;
//! * every path is checked for its shape in [`crate::path`] before any request is sent;
//!   there is no allow-list, so any valid path can be read;
//! * below [`ITEM_FILES_ROOT`], each path component is looked up in its parent directory
//!   first. A symbolic link or an entry of unknown type is refused there;
//! * HELLO runs before the first request, and again after any port error or after
//!   [`Efs2Client::notify_modem_restart`], because a restarted modem has no session;
//! * every file and directory the client opens is closed again, also after a refused or bad
//!   reply. After a lost link the client does not try, because the modem dropped the handles;
//! * every loop is bounded: file size ([`MAX_FILE_LEN`]), entries per listing
//!   ([`MAX_DIR_ENTRIES`]) and READDIR requests per operation ([`MAX_SCAN_STEPS`]).

use std::sync::atomic::{AtomicBool, Ordering};

use nj_core::BridgeError;
use thiserror::Error;

use crate::path::{Efs2Path, ITEM_FILES_ROOT, PathError};
use crate::wire::{
    self, ENOENT, EntryType, Op, READ_CHUNK, ReadOnlyRefusal, check_entry_name, check_read_only,
};

/// The largest file the client reads, in bytes.
pub const MAX_FILE_LEN: usize = 64 * 1024;

/// The most entries one listing returns. A longer directory is cut and marked truncated.
pub const MAX_DIR_ENTRIES: usize = 1024;

/// The most READDIR requests one operation sends: for the component checks together, and
/// again for the listing itself.
pub const MAX_SCAN_STEPS: u32 = 4096;

/// A way to send one raw EFS2 request and get the reply.
///
/// The reply may start at the echoed request header or hold reply wrappers before it. The
/// bridge implements this on the DIAG command channel.
pub trait Efs2Port {
    /// Sends `request` and returns the reply.
    ///
    /// # Errors
    /// A [`PortError`] when no reply came.
    fn request(&mut self, request: &[u8]) -> Result<Vec<u8>, PortError>;
}

/// Why the port returned no reply.
#[derive(Debug, Error)]
#[non_exhaustive]
pub enum PortError {
    /// No reply came in the time limit.
    #[error("no EFS2 reply in the time limit")]
    Timeout,
    /// The modem refused the request with a DIAG error code.
    #[error("modem refused the EFS2 request with DIAG error code 0x{code:02X}")]
    Rejected {
        /// The DIAG error code.
        code: u8,
    },
    /// The DIAG allow-list refused the request. Nothing was sent.
    #[error("the DIAG allow-list refused the EFS2 request")]
    Refused,
    /// The link to the modem closed, for example after a modem restart.
    #[error("the DIAG link closed")]
    Closed,
    /// The transport failed.
    #[error(transparent)]
    Transport(BridgeError),
}

/// An error from the EFS2 client.
#[derive(Debug, Error)]
#[non_exhaustive]
pub enum Efs2Error {
    /// The path breaks a path rule or the allow-list. Nothing was sent.
    #[error(transparent)]
    Path(#[from] PathError),
    /// The request is not read-only. Nothing was sent.
    #[error(transparent)]
    NotReadOnly(#[from] ReadOnlyRefusal),
    /// The port returned no reply.
    #[error("EFS2 {}: {source}", .op.name())]
    Port {
        /// The operation.
        op: Op,
        /// The port error.
        #[source]
        source: PortError,
    },
    /// The reply is not valid.
    #[error("bad EFS2 {} reply: {source}", .op.name())]
    BadReply {
        /// The operation.
        op: Op,
        /// What is wrong with the reply.
        #[source]
        source: BridgeError,
    },
    /// The modem answered with an errno.
    #[error("EFS2 {} failed with errno {errno}", .op.name())]
    Errno {
        /// The operation.
        op: Op,
        /// The modem errno.
        errno: u32,
    },
    /// A path component is not in its parent directory.
    #[error("EFS2 path does not exist")]
    NotFound,
    /// A path component has a type that the operation does not allow, for example a link.
    #[error("EFS2 path component is {found:?}, expected {expected}")]
    WrongType {
        /// The type that was found.
        found: EntryType,
        /// The type that was expected.
        expected: &'static str,
    },
    /// The file is longer than the read limit.
    #[error("EFS2 file is longer than {limit} bytes")]
    TooLarge {
        /// The read limit in bytes.
        limit: usize,
    },
    /// The component checks needed more than [`MAX_SCAN_STEPS`] READDIR requests.
    #[error("EFS2 path check needed more than {} directory reads", MAX_SCAN_STEPS)]
    ScanBudget,
}

impl Efs2Error {
    /// True when the path does not exist: [`Efs2Error::NotFound`], or an errno of
    /// [`ENOENT`] (a path that is not provisioned).
    pub fn is_not_found(&self) -> bool {
        matches!(
            self,
            Efs2Error::NotFound | Efs2Error::Errno { errno: ENOENT, .. }
        )
    }
}

/// One directory entry.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DirEntry {
    /// The name, a valid path component.
    pub name: String,
    /// The entry type.
    pub entry_type: EntryType,
    /// The mode bits.
    pub mode: u32,
    /// The size in bytes.
    pub size: u32,
    /// The access time, in modem seconds.
    pub atime: u32,
    /// The change time of the data, in modem seconds.
    pub mtime: u32,
    /// The change time of the attributes, in modem seconds.
    pub ctime: u32,
}

/// The result of a directory listing.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DirListing {
    /// The entries in modem order, without `.` and `..`.
    pub entries: Vec<DirEntry>,
    /// Entries whose names are not valid path components. They are not in `entries`.
    pub skipped: u32,
    /// True when the listing stopped at [`MAX_DIR_ENTRIES`] entries or [`MAX_SCAN_STEPS`]
    /// requests before the end of the directory.
    pub truncated: bool,
}

/// The attributes of a path.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Stat {
    /// The mode bits.
    pub mode: u32,
    /// The size in bytes.
    pub size: u32,
    /// The number of links.
    pub nlink: u32,
    /// The access time, in modem seconds.
    pub atime: u32,
    /// The change time of the data, in modem seconds.
    pub mtime: u32,
    /// The change time of the attributes, in modem seconds.
    pub ctime: u32,
}

/// Counters of one client. All counters saturate.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Efs2Stats {
    /// Requests given to the port.
    pub requests: u64,
    /// HELLO exchanges that succeeded.
    pub hellos: u64,
    /// HELLO exchanges that the modem refused with a DIAG error code. The client went on
    /// without a session.
    pub hellos_refused: u64,
    /// Requests that got no reply from the port.
    pub port_errors: u64,
    /// Replies that did not decode or did not match the request.
    pub bad_replies: u64,
    /// Requests that [`check_read_only`] refused.
    pub refused: u64,
    /// Directory entries skipped because of a bad name.
    pub skipped_entries: u64,
    /// CLOSE or CLOSEDIR requests that failed.
    pub close_failures: u64,
}

/// What a path component must be.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Expect {
    Directory,
    RegularFile,
    FileOrDirectory,
}

impl Expect {
    fn allows(self, found: EntryType) -> bool {
        match self {
            Expect::Directory => found == EntryType::Directory,
            Expect::RegularFile => found.is_regular_file(),
            Expect::FileOrDirectory => found == EntryType::Directory || found.is_regular_file(),
        }
    }

    fn name(self) -> &'static str {
        match self {
            Expect::Directory => "a directory",
            Expect::RegularFile => "a regular file",
            Expect::FileOrDirectory => "a regular file or a directory",
        }
    }
}

/// How a directory scan ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ScanEnd {
    /// The modem reported the end of the directory.
    End,
    /// The visitor asked to stop.
    Stopped,
    /// The READDIR budget ran out first.
    Budget,
}

fn bump(count: &mut u64) {
    *count = count.saturating_add(1);
}

/// True when the error means the modem dropped its handles, so closing them is useless.
fn link_lost<T>(result: &Result<T, Efs2Error>) -> bool {
    matches!(
        result,
        Err(Efs2Error::Port {
            source: PortError::Closed | PortError::Transport(_),
            ..
        })
    )
}

/// The read-only EFS2 client.
#[derive(Debug)]
pub struct Efs2Client<P: Efs2Port> {
    port: P,
    hello_needed: bool,
    stats: Efs2Stats,
}

/// True after the first accepted HELLO of the process was logged at info.
static HELLO_LOGGED: AtomicBool = AtomicBool::new(false);

impl<P: Efs2Port> Efs2Client<P> {
    /// Makes a client over `port`. The first request runs HELLO first.
    pub fn new(port: P) -> Self {
        Self {
            port,
            hello_needed: true,
            stats: Efs2Stats::default(),
        }
    }

    /// Makes a client over `port` whose session is already set up: an earlier client on the
    /// same DIAG channel ran HELLO, and no port error or modem restart came since. The first
    /// request runs no HELLO. A port error still makes the next request run HELLO.
    pub fn with_session(port: P) -> Self {
        Self {
            port,
            hello_needed: false,
            stats: Efs2Stats::default(),
        }
    }

    /// The port.
    pub fn port(&self) -> &P {
        &self.port
    }

    /// The port, for changes that the client does not make itself.
    pub fn port_mut(&mut self) -> &mut P {
        &mut self.port
    }

    /// The counters of this client.
    pub fn stats(&self) -> Efs2Stats {
        self.stats
    }

    /// True when the next request runs HELLO first.
    pub fn hello_needed(&self) -> bool {
        self.hello_needed
    }

    /// Records a modem restart. The next request runs HELLO first.
    pub fn notify_modem_restart(&mut self) {
        self.hello_needed = true;
    }

    /// Runs HELLO now, also when the session is already set up.
    ///
    /// # Errors
    /// [`Efs2Error::Port`] or [`Efs2Error::BadReply`]. The next request tries HELLO again.
    pub fn hello(&mut self) -> Result<(), Efs2Error> {
        self.hello_needed = true;
        self.ensure_hello()
    }

    /// Reads the whole file at `path`, at most `limit` bytes (cut to [`MAX_FILE_LEN`]).
    ///
    /// READ requests of [`READ_CHUNK`] bytes repeat until a reply holds fewer bytes than
    /// requested.
    ///
    /// # Errors
    /// * [`Efs2Error::NotFound`] or [`Efs2Error::Errno`] with [`ENOENT`]: the path does not
    ///   exist. [`Efs2Error::is_not_found`] is true for both.
    /// * [`Efs2Error::WrongType`]: a component is a link, a file where a directory must be,
    ///   or of unknown type, or the path is not a regular file.
    /// * [`Efs2Error::TooLarge`]: the file is longer than the limit. No data is returned.
    /// * [`Efs2Error::Errno`], [`Efs2Error::Port`], [`Efs2Error::BadReply`],
    ///   [`Efs2Error::ScanBudget`].
    pub fn read_file(&mut self, path: &Efs2Path, limit: usize) -> Result<Vec<u8>, Efs2Error> {
        let limit = limit.min(MAX_FILE_LEN);
        let mut budget = MAX_SCAN_STEPS;
        self.check_components(path, Expect::RegularFile, &mut budget)?;

        let reply = self.call(&wire::encode_open_read_only(path))?;
        let open = wire::decode_open(&reply).map_err(|e| self.bad(Op::Open, e))?;
        if open.errno != 0 {
            return Err(Efs2Error::Errno {
                op: Op::Open,
                errno: open.errno,
            });
        }
        let result = self.read_open(open.fd, limit);
        if !link_lost(&result) {
            self.close_quietly(Op::Close, &wire::encode_close(open.fd));
        }
        result
    }

    /// Lists the directory at `path`, without `.` and `..`.
    ///
    /// # Errors
    /// * [`Efs2Error::NotFound`], [`Efs2Error::WrongType`]: as for [`Self::read_file`], with
    ///   a directory as the last component.
    /// * [`Efs2Error::Errno`], [`Efs2Error::Port`], [`Efs2Error::BadReply`],
    ///   [`Efs2Error::ScanBudget`].
    pub fn list_dir(&mut self, path: &Efs2Path) -> Result<DirListing, Efs2Error> {
        if path.in_item_files() {
            let mut budget = MAX_SCAN_STEPS;
            self.check_components(path, Expect::Directory, &mut budget)?;
        }
        let mut listing = DirListing::default();
        let mut budget = MAX_SCAN_STEPS;
        let end = self.scan_dir(path, &mut budget, &mut |item| match item {
            None => {
                listing.skipped = listing.skipped.saturating_add(1);
                true
            }
            Some(entry) => {
                if listing.entries.len() >= MAX_DIR_ENTRIES {
                    listing.truncated = true;
                    false
                } else {
                    listing.entries.push(entry);
                    true
                }
            }
        })?;
        if end == ScanEnd::Budget {
            listing.truncated = true;
        }
        Ok(listing)
    }

    /// Reads the attributes of the file or directory at `path`.
    ///
    /// # Errors
    /// As for [`Self::read_file`], except that the last component may also be a directory.
    pub fn stat(&mut self, path: &Efs2Path) -> Result<Stat, Efs2Error> {
        let mut budget = MAX_SCAN_STEPS;
        self.check_components(path, Expect::FileOrDirectory, &mut budget)?;
        let reply = self.call(&wire::encode_stat(path))?;
        let stat = wire::decode_stat(&reply).map_err(|e| self.bad(Op::Stat, e))?;
        if stat.errno != 0 {
            return Err(Efs2Error::Errno {
                op: Op::Stat,
                errno: stat.errno,
            });
        }
        Ok(Stat {
            mode: stat.mode,
            size: stat.size,
            nlink: stat.nlink,
            atime: stat.atime,
            mtime: stat.mtime,
            ctime: stat.ctime,
        })
    }

    // -----------------------------------------------------------------------------------

    /// Checks, gives the request to the port and returns the reply. Runs HELLO first when
    /// needed. Any port error makes the next request run HELLO first.
    fn call(&mut self, request: &[u8]) -> Result<Vec<u8>, Efs2Error> {
        let op = match check_read_only(request) {
            Ok(op) => op,
            Err(refusal) => {
                bump(&mut self.stats.refused);
                return Err(Efs2Error::NotReadOnly(refusal));
            }
        };
        if op != Op::Hello {
            self.ensure_hello()?;
        }
        bump(&mut self.stats.requests);
        self.port.request(request).map_err(|source| {
            bump(&mut self.stats.port_errors);
            self.hello_needed = true;
            Efs2Error::Port { op, source }
        })
    }

    fn ensure_hello(&mut self) -> Result<(), Efs2Error> {
        if !self.hello_needed {
            return Ok(());
        }
        let reply = match self.call(&wire::encode_hello()) {
            Ok(reply) => reply,
            // The modem answered HELLO with a DIAG error code. OPEN, READ and STAT still work
            // without a session on the reference device, so go on without one; directory
            // listings then fail with their own errno. When the file system service is really
            // absent, the next request gets the error too and reports it.
            Err(Efs2Error::Port {
                source: PortError::Rejected { code },
                ..
            }) => {
                log::warn!("efs2: modem refused HELLO with DIAG error 0x{code:02X}; going on");
                self.hello_needed = false;
                bump(&mut self.stats.hellos_refused);
                return Ok(());
            }
            Err(err) => return Err(err),
        };
        wire::decode_hello(&reply).map_err(|e| self.bad(Op::Hello, e))?;
        // The first accepted HELLO of the process is logged at info, later ones at debug: a
        // caller that opens many sessions must not flood the log.
        if HELLO_LOGGED.swap(true, Ordering::Relaxed) {
            log::debug!("efs2: modem accepted HELLO ({} reply bytes)", reply.len());
        } else {
            log::info!("efs2: modem accepted HELLO ({} reply bytes)", reply.len());
        }
        self.hello_needed = false;
        bump(&mut self.stats.hellos);
        Ok(())
    }

    fn bad(&mut self, op: Op, source: BridgeError) -> Efs2Error {
        bump(&mut self.stats.bad_replies);
        Efs2Error::BadReply { op, source }
    }

    fn stale(&mut self, op: Op, detail: &'static str) -> Efs2Error {
        self.bad(
            op,
            BridgeError::Malformed {
                what: "efs2 reply",
                detail,
            },
        )
    }

    /// Reads from an open file until a reply holds fewer bytes than requested.
    fn read_open(&mut self, fd: i32, limit: usize) -> Result<Vec<u8>, Efs2Error> {
        let mut data = Vec::new();
        let mut offset: u32 = 0;
        loop {
            let reply = self.call(&wire::encode_read(fd, READ_CHUNK, offset))?;
            let read = wire::decode_read(&reply, READ_CHUNK).map_err(|e| self.bad(Op::Read, e))?;
            if read.errno != 0 {
                return Err(Efs2Error::Errno {
                    op: Op::Read,
                    errno: read.errno,
                });
            }
            if read.fd != fd {
                return Err(self.stale(Op::Read, "reply for another file"));
            }
            if i64::from(read.offset) != i64::from(offset) {
                return Err(self.stale(Op::Read, "reply for another offset"));
            }
            let fits = data
                .len()
                .checked_add(read.data.len())
                .is_some_and(|total| total <= limit);
            if !fits {
                return Err(Efs2Error::TooLarge { limit });
            }
            data.extend_from_slice(read.data);
            // decode_read keeps the data at most READ_CHUNK bytes, so this always fits.
            let got = u32::try_from(read.data.len()).unwrap_or(u32::MAX);
            if got < READ_CHUNK {
                return Ok(data);
            }
            offset = offset
                .checked_add(got)
                .ok_or(Efs2Error::TooLarge { limit })?;
        }
    }

    /// Opens `dir`, gives each entry to `visit` until it returns false, and closes `dir`.
    /// `visit` gets `None` for an entry with a bad name. `.` and `..` are not given.
    fn scan_dir(
        &mut self,
        dir: &Efs2Path,
        budget: &mut u32,
        visit: &mut dyn FnMut(Option<DirEntry>) -> bool,
    ) -> Result<ScanEnd, Efs2Error> {
        let reply = self.call(&wire::encode_opendir(dir))?;
        let open = wire::decode_opendir(&reply).map_err(|e| self.bad(Op::Opendir, e))?;
        if open.errno != 0 {
            return Err(Efs2Error::Errno {
                op: Op::Opendir,
                errno: open.errno,
            });
        }
        let result = self.scan_open(open.dirp, budget, visit);
        if !link_lost(&result) {
            self.close_quietly(Op::Closedir, &wire::encode_closedir(open.dirp));
        }
        result
    }

    fn scan_open(
        &mut self,
        dirp: u32,
        budget: &mut u32,
        visit: &mut dyn FnMut(Option<DirEntry>) -> bool,
    ) -> Result<ScanEnd, Efs2Error> {
        let mut seq: u32 = 1;
        loop {
            let Some(left) = budget.checked_sub(1) else {
                return Ok(ScanEnd::Budget);
            };
            *budget = left;
            let reply = self.call(&wire::encode_readdir(dirp, seq))?;
            let entry = wire::decode_readdir(&reply).map_err(|e| self.bad(Op::Readdir, e))?;
            if entry.errno != 0 {
                return Err(Efs2Error::Errno {
                    op: Op::Readdir,
                    errno: entry.errno,
                });
            }
            if entry.dirp != dirp {
                return Err(self.stale(Op::Readdir, "reply for another directory"));
            }
            if entry.seq != seq {
                return Err(self.stale(Op::Readdir, "reply for another entry"));
            }
            if entry.name.is_empty() {
                return Ok(ScanEnd::End);
            }
            let keep_going = if entry.name == b"." || entry.name == b".." {
                true
            } else {
                match check_entry_name(entry.name) {
                    Ok(name) => visit(Some(DirEntry {
                        name: name.to_owned(),
                        entry_type: entry.entry_type,
                        mode: entry.mode,
                        size: entry.size,
                        atime: entry.atime,
                        mtime: entry.mtime,
                        ctime: entry.ctime,
                    })),
                    Err(_) => {
                        bump(&mut self.stats.skipped_entries);
                        visit(None)
                    }
                }
            };
            if !keep_going {
                return Ok(ScanEnd::Stopped);
            }
            let Some(next) = seq.checked_add(1) else {
                return Ok(ScanEnd::Budget);
            };
            seq = next;
        }
    }

    /// Finds `name` in `dir`.
    fn find_entry(
        &mut self,
        dir: &Efs2Path,
        name: &str,
        budget: &mut u32,
    ) -> Result<DirEntry, Efs2Error> {
        let mut found = None;
        let end = self.scan_dir(dir, budget, &mut |item| match item {
            Some(entry) if entry.name == name => {
                found = Some(entry);
                false
            }
            _ => true,
        })?;
        match (found, end) {
            (Some(entry), _) => Ok(entry),
            (None, ScanEnd::Budget) => Err(Efs2Error::ScanBudget),
            (None, ScanEnd::End | ScanEnd::Stopped) => Err(Efs2Error::NotFound),
        }
    }

    /// Looks up each component below [`ITEM_FILES_ROOT`] in its parent directory. Every
    /// component before the last must be a directory, and the last must match `last`. A path
    /// outside [`ITEM_FILES_ROOT`] is not walked: the modem answers for it.
    fn check_components(
        &mut self,
        path: &Efs2Path,
        last: Expect,
        budget: &mut u32,
    ) -> Result<(), Efs2Error> {
        let Some(components) = path.components_below_item_files() else {
            return Ok(());
        };
        let components: Vec<&str> = components.collect();
        let Some((final_name, parents)) = components.split_last() else {
            return Ok(());
        };
        let mut dir = Efs2Path::parse(ITEM_FILES_ROOT)?;
        for name in parents {
            let entry = self.find_entry(&dir, name, budget)?;
            if !Expect::Directory.allows(entry.entry_type) {
                return Err(Efs2Error::WrongType {
                    found: entry.entry_type,
                    expected: Expect::Directory.name(),
                });
            }
            dir = dir.join(name)?;
        }
        let entry = self.find_entry(&dir, final_name, budget)?;
        if !last.allows(entry.entry_type) {
            return Err(Efs2Error::WrongType {
                found: entry.entry_type,
                expected: last.name(),
            });
        }
        Ok(())
    }

    /// Sends CLOSE or CLOSEDIR. A failure is logged and counted, never returned, so it does
    /// not hide the result of the operation before it.
    fn close_quietly(&mut self, op: Op, request: &[u8]) {
        let result = self
            .call(request)
            .and_then(|reply| wire::decode_close(&reply, op).map_err(|e| self.bad(op, e)));
        match result {
            Ok(0) => {}
            Ok(errno) => {
                bump(&mut self.stats.close_failures);
                log::warn!("EFS2 {} failed with errno {errno}", op.name());
            }
            Err(e) => {
                bump(&mut self.stats.close_failures);
                log::warn!("EFS2 {} failed: {e}", op.name());
            }
        }
    }
}
