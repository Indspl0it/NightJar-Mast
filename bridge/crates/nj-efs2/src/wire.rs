//! EFS2 request encoders and reply decoders (read and list only).
//!
//! A request is `4B 13 <u16 opcode LE> <payload>`: the DIAG subsystem dispatch opcode, the
//! file system subsystem and the EFS2 opcode. The reply echoes those four bytes, and its
//! payload starts right after the echo. The echo can sit behind reply wrappers, so the decoders
//! search for it in the first [`ECHO_SEARCH_WINDOW`] bytes instead of using a fixed offset.
//!
//! This module holds only the read-side messages: HELLO, OPEN read-only, READ, CLOSE, OPENDIR,
//! READDIR, CLOSEDIR and STAT. There is no encoder for a message that changes the file
//! system, and [`check_read_only`] refuses any request that is not one of these.
//!
//! Replies come from the modem and are untrusted. Every decoder checks each field against
//! the bytes that remain, never indexes, never panics, and refuses replies longer than
//! [`MAX_REPLY_LEN`].
//!
//! The READDIR reply header is 36 bytes: `u32 dirp | i32 seq | i32 errno | i32 entry_type |
//! i32 mode | i32 size | i32 atime | i32 mtime | i32 ctime`, then the NUL-terminated name.
//! The reference tool read the name at byte 24, inside the three time fields, so its names
//! began with 12 bytes of time values.
//!
//! Recorded on the reference device (SM8750, 2026-11-24), all read-only:
//!
//! * HELLO is 40 bytes of payload: ten u32 values (target, host and directory iterator packet
//!   and byte windows, version, minimum version, maximum version, feature bits). The modem
//!   echoes the ten values with feature bits 0. The older 32-byte form (eight values) is refused
//!   with DIAG error 0x15 (bad length).
//! * Without a HELLO session, OPENDIR fails for every directory, also `/`, with errno
//!   `0x40000007`. OPEN, READ, CLOSE and STAT work without a session. After the 40-byte HELLO,
//!   OPENDIR answers `u32 dirp | u32 errno` with errno 0.
//! * The READDIR reply header is the 36 bytes above. Entry type 0 is a regular file (mode
//!   `0x81A4`), 1 is a directory (mode `0x41FF`), and 0x0F is an item file (mode `0xE1FF`), which
//!   is how most `/nv/item_files` entries are stored. Each reply echoes `dirp` and `seq`.
//! * The STAT reply is 28 bytes: `errno | mode | size | nlink | atime | mtime | ctime`. A missing
//!   path answers errno 2.
//! * The CLOSE and CLOSEDIR replies are `i32 errno`.
//!
//! Not yet recorded: the end-of-directory reply (taken as errno 0 with an empty name) and the
//! entry type codes 2 (link) and 3.
//!
//! The golden tests hold these recorded frames.

use nj_core::BridgeError;

use crate::path::Efs2Path;

/// DIAG subsystem dispatch opcode.
pub const SUBSYS_CMD: u8 = 0x4B;
/// The file system (EFS2) subsystem id.
pub const SUBSYS_FS: u8 = 0x13;
/// Length of the request header and of its echo: dispatch, subsystem, u16 opcode.
pub const HEADER_LEN: usize = 4;

/// The echo must start in the first this many bytes of a reply. This covers the outer
/// header (4 bytes) and the non-HDLC packet header (4 bytes), with room to spare.
pub const ECHO_SEARCH_WINDOW: usize = 32;

/// DIAG error response codes (bad command, bad parameters, bad length, bad mode). Such a
/// response is the code followed by the refused request, so it holds the echo too. An echo
/// right after one of these bytes is taken as that error, not as a reply.
pub const DIAG_ERROR_CODES: [u8; 4] = [0x13, 0x14, 0x15, 0x18];

/// The longest reply the decoders accept: the DIAG frame limit.
pub const MAX_REPLY_LEN: usize = nj_core::MAX_FRAME_LEN;

/// The number of bytes one READ asks for. The reference tool uses the same size.
pub const READ_CHUNK: u32 = 256;

/// The Linux `O_RDONLY` open flag, the only flag this crate sends.
pub const O_RDONLY: i32 = 0;

/// The errno for a path that does not exist (not provisioned).
pub const ENOENT: u32 = 2;

/// The HELLO payload, ten u32 values (40 bytes): target packet and byte windows, host packet
/// and byte windows, directory iterator packet and byte windows, version, minimum version,
/// maximum version and feature bits. The reference device accepts it and echoes the values.
/// Without this session it refuses OPENDIR (errno `0x40000007`).
pub const HELLO_PARAMS: [u32; 10] = [
    0x0010_0000,
    0x0010_0000,
    0x0010_0000,
    0x0010_0000,
    0x0010_0000,
    0x0010_0000,
    1,
    1,
    1,
    0xFFFF_FFFF,
];

/// The length of the HELLO payload.
pub const HELLO_PAYLOAD_LEN: usize = 40;

/// A read-side EFS2 operation.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub enum Op {
    /// Starts a session and sets the windows.
    Hello,
    /// Opens a file read-only.
    Open,
    /// Closes a file.
    Close,
    /// Reads from an open file.
    Read,
    /// Opens a directory.
    Opendir,
    /// Reads one directory entry.
    Readdir,
    /// Closes a directory.
    Closedir,
    /// Reads the attributes of a path.
    Stat,
}

impl Op {
    /// All read-side operations.
    pub const ALL: [Op; 8] = [
        Op::Hello,
        Op::Open,
        Op::Close,
        Op::Read,
        Op::Opendir,
        Op::Readdir,
        Op::Closedir,
        Op::Stat,
    ];

    /// The EFS2 opcode.
    pub const fn code(self) -> u16 {
        match self {
            Op::Hello => 0x00,
            Op::Open => 0x02,
            Op::Close => 0x03,
            Op::Read => 0x04,
            Op::Opendir => 0x0B,
            Op::Readdir => 0x0C,
            Op::Closedir => 0x0D,
            Op::Stat => 0x0F,
        }
    }

    /// The operation for `code`, or `None` when the code is not a read-side operation.
    pub fn from_code(code: u16) -> Option<Op> {
        Op::ALL.into_iter().find(|op| op.code() == code)
    }

    /// The four header bytes that the request starts with and the reply echoes.
    pub const fn header(self) -> [u8; HEADER_LEN] {
        let [lo, hi] = self.code().to_le_bytes();
        [SUBSYS_CMD, SUBSYS_FS, lo, hi]
    }

    /// A short name for logs.
    pub const fn name(self) -> &'static str {
        match self {
            Op::Hello => "HELLO",
            Op::Open => "OPEN",
            Op::Close => "CLOSE",
            Op::Read => "READ",
            Op::Opendir => "OPENDIR",
            Op::Readdir => "READDIR",
            Op::Closedir => "CLOSEDIR",
            Op::Stat => "STAT",
        }
    }
}

// ---------------------------------------------------------------------------------------
// Requests
// ---------------------------------------------------------------------------------------

fn request(op: Op, payload_len: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(HEADER_LEN.saturating_add(payload_len));
    out.extend_from_slice(&op.header());
    out
}

fn push_path(out: &mut Vec<u8>, path: &Efs2Path) {
    out.extend_from_slice(path.as_str().as_bytes());
    out.push(0);
}

/// HELLO: `4B 13 00 00` and the ten u32 values of [`HELLO_PARAMS`].
pub fn encode_hello() -> Vec<u8> {
    let mut out = request(Op::Hello, HELLO_PAYLOAD_LEN);
    for value in HELLO_PARAMS {
        out.extend_from_slice(&value.to_le_bytes());
    }
    out
}

/// OPEN read-only: `i32 oflag (0) | i32 mode (0) | path\0`.
pub fn encode_open_read_only(path: &Efs2Path) -> Vec<u8> {
    let mut out = request(Op::Open, path.as_str().len().saturating_add(9));
    out.extend_from_slice(&O_RDONLY.to_le_bytes());
    out.extend_from_slice(&0i32.to_le_bytes());
    push_path(&mut out, path);
    out
}

/// READ: `i32 fd | u32 nbytes | u32 offset`.
pub fn encode_read(fd: i32, nbytes: u32, offset: u32) -> Vec<u8> {
    let mut out = request(Op::Read, 12);
    out.extend_from_slice(&fd.to_le_bytes());
    out.extend_from_slice(&nbytes.to_le_bytes());
    out.extend_from_slice(&offset.to_le_bytes());
    out
}

/// CLOSE: `i32 fd`.
pub fn encode_close(fd: i32) -> Vec<u8> {
    let mut out = request(Op::Close, 4);
    out.extend_from_slice(&fd.to_le_bytes());
    out
}

/// OPENDIR: `path\0`.
pub fn encode_opendir(path: &Efs2Path) -> Vec<u8> {
    let mut out = request(Op::Opendir, path.as_str().len().saturating_add(1));
    push_path(&mut out, path);
    out
}

/// READDIR: `u32 dirp | u32 seq`. The first entry has sequence number 1.
pub fn encode_readdir(dirp: u32, seq: u32) -> Vec<u8> {
    let mut out = request(Op::Readdir, 8);
    out.extend_from_slice(&dirp.to_le_bytes());
    out.extend_from_slice(&seq.to_le_bytes());
    out
}

/// CLOSEDIR: `u32 dirp`.
pub fn encode_closedir(dirp: u32) -> Vec<u8> {
    let mut out = request(Op::Closedir, 4);
    out.extend_from_slice(&dirp.to_le_bytes());
    out
}

/// STAT: `path\0`.
pub fn encode_stat(path: &Efs2Path) -> Vec<u8> {
    let mut out = request(Op::Stat, path.as_str().len().saturating_add(1));
    push_path(&mut out, path);
    out
}

/// Why [`check_read_only`] refused a request.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[non_exhaustive]
pub enum ReadOnlyRefusal {
    /// The request does not start with `4B 13 <u16 opcode>`.
    #[error("request is not an EFS2 request")]
    NotEfs2,
    /// The opcode is not a read-side operation.
    #[error("EFS2 opcode 0x{0:04X} is not a read-side operation")]
    Opcode(u16),
    /// OPEN is too short to hold its open flag.
    #[error("EFS2 OPEN without an open flag")]
    OpenTooShort,
    /// OPEN carries an open flag other than `O_RDONLY`.
    #[error("EFS2 OPEN with open flag {0:#x} is not read-only")]
    OpenFlag(i32),
}

/// Checks that `request` is a read-side EFS2 request, and that an OPEN is read-only.
///
/// The client runs this on every request before it reaches the port, so the plain request
/// path can never change the modem file system. An OPEN too short to hold its flag is refused.
///
/// # Errors
/// The [`ReadOnlyRefusal`] for the first check that fails.
pub fn check_read_only(request: &[u8]) -> Result<Op, ReadOnlyRefusal> {
    let Some((&[dispatch, subsystem, lo, hi], payload)) = request.split_first_chunk::<4>() else {
        return Err(ReadOnlyRefusal::NotEfs2);
    };
    if dispatch != SUBSYS_CMD || subsystem != SUBSYS_FS {
        return Err(ReadOnlyRefusal::NotEfs2);
    }
    let code = u16::from_le_bytes([lo, hi]);
    let op = Op::from_code(code).ok_or(ReadOnlyRefusal::Opcode(code))?;
    if op == Op::Open {
        let flag = payload
            .first_chunk::<4>()
            .map(|b| i32::from_le_bytes(*b))
            .ok_or(ReadOnlyRefusal::OpenTooShort)?;
        if flag != O_RDONLY {
            return Err(ReadOnlyRefusal::OpenFlag(flag));
        }
    }
    Ok(op)
}

// ---------------------------------------------------------------------------------------
// Replies
// ---------------------------------------------------------------------------------------

/// Finds the echo of `op` in `reply` and returns the payload after it.
///
/// The echo must start in the first [`ECHO_SEARCH_WINDOW`] bytes. Bytes before it (reply
/// wrappers) are skipped.
///
/// # Errors
/// * [`BridgeError::TooLong`]: the reply is longer than [`MAX_REPLY_LEN`].
/// * [`BridgeError::Malformed`]: the echo is not in the search window.
pub fn payload(reply: &[u8], op: Op) -> Result<&[u8], BridgeError> {
    if reply.len() > MAX_REPLY_LEN {
        return Err(BridgeError::TooLong {
            what: "efs2 reply",
            len: reply.len(),
            limit: MAX_REPLY_LEN,
        });
    }
    let echo = op.header();
    let mut rest = reply;
    let mut previous: Option<u8> = None;
    for _ in 0..=ECHO_SEARCH_WINDOW {
        if let Some(after) = rest.strip_prefix(echo.as_slice()) {
            if previous.is_some_and(|b| DIAG_ERROR_CODES.contains(&b)) {
                return Err(BridgeError::Malformed {
                    what: "efs2 reply",
                    detail: "diag error response that repeats the request",
                });
            }
            return Ok(after);
        }
        match rest.split_first() {
            Some((&first, tail)) => {
                previous = Some(first);
                rest = tail;
            }
            None => break,
        }
    }
    Err(BridgeError::Malformed {
        what: "efs2 reply",
        detail: "no echo of the request header",
    })
}

/// Reads little-endian fields from the front of a payload.
struct Fields<'a> {
    rest: &'a [u8],
    what: &'static str,
    needed: usize,
    available: usize,
}

impl<'a> Fields<'a> {
    fn new(rest: &'a [u8], what: &'static str, needed: usize) -> Result<Self, BridgeError> {
        if rest.len() < needed {
            return Err(BridgeError::Truncated {
                what,
                needed,
                available: rest.len(),
            });
        }
        Ok(Self {
            rest,
            what,
            needed,
            available: rest.len(),
        })
    }

    fn u32(&mut self) -> Result<u32, BridgeError> {
        let Some((head, tail)) = self.rest.split_first_chunk::<4>() else {
            return Err(BridgeError::Truncated {
                what: self.what,
                needed: self.needed,
                available: self.available,
            });
        };
        self.rest = tail;
        Ok(u32::from_le_bytes(*head))
    }

    fn i32(&mut self) -> Result<i32, BridgeError> {
        self.u32().map(|v| i32::from_le_bytes(v.to_le_bytes()))
    }

    fn rest(self) -> &'a [u8] {
        self.rest
    }
}

/// Checks that a reply holds the echo of HELLO. The HELLO reply fields are not used.
///
/// # Errors
/// The errors of [`payload`].
pub fn decode_hello(reply: &[u8]) -> Result<(), BridgeError> {
    payload(reply, Op::Hello).map(|_| ())
}

/// An OPEN reply: `i32 fd | u32 errno`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct OpenReply {
    /// The file descriptor. Valid only when `errno` is 0.
    pub fd: i32,
    /// The modem errno. 0 means success, [`ENOENT`] means the path does not exist.
    pub errno: u32,
}

/// Decodes an OPEN reply.
///
/// # Errors
/// The errors of [`payload`], [`BridgeError::Truncated`] for a short payload, and
/// [`BridgeError::Malformed`] when `errno` is 0 but `fd` is negative.
pub fn decode_open(reply: &[u8]) -> Result<OpenReply, BridgeError> {
    let mut f = Fields::new(payload(reply, Op::Open)?, "efs2 open reply", 8)?;
    let fd = f.i32()?;
    let errno = f.u32()?;
    if errno == 0 && fd < 0 {
        return Err(BridgeError::Malformed {
            what: "efs2 open reply",
            detail: "negative fd without an errno",
        });
    }
    Ok(OpenReply { fd, errno })
}

/// A READ reply: the 16-byte header `i32 fd | i32 offset | u32 bytes_read | u32 errno`, then
/// the data.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReadReply<'a> {
    /// The file descriptor the modem read from.
    pub fd: i32,
    /// The offset the modem read at.
    pub offset: i32,
    /// The modem errno. 0 means success.
    pub errno: u32,
    /// The data: exactly `bytes_read` bytes. Empty when `errno` is not 0.
    pub data: &'a [u8],
}

/// Decodes a READ reply to a request for `nbytes` bytes.
///
/// With `errno` 0, `bytes_read` must be at most `nbytes` and at most the bytes that follow
/// the header. Bytes after the data are ignored. With `errno` not 0 the data is empty.
///
/// # Errors
/// The errors of [`payload`], [`BridgeError::Truncated`] for a short header or less data
/// than `bytes_read`, and [`BridgeError::Malformed`] when `bytes_read` is more than `nbytes`.
pub fn decode_read(reply: &[u8], nbytes: u32) -> Result<ReadReply<'_>, BridgeError> {
    let mut f = Fields::new(payload(reply, Op::Read)?, "efs2 read reply", 16)?;
    let fd = f.i32()?;
    let offset = f.i32()?;
    let bytes_read = f.u32()?;
    let errno = f.u32()?;
    let rest = f.rest();
    if errno != 0 {
        return Ok(ReadReply {
            fd,
            offset,
            errno,
            data: &[],
        });
    }
    if bytes_read > nbytes {
        return Err(BridgeError::Malformed {
            what: "efs2 read reply",
            detail: "more bytes than requested",
        });
    }
    let len = usize::try_from(bytes_read).map_err(|_| BridgeError::Malformed {
        what: "efs2 read reply",
        detail: "byte count does not fit",
    })?;
    let data = rest.get(..len).ok_or(BridgeError::Truncated {
        what: "efs2 read data",
        needed: len,
        available: rest.len(),
    })?;
    Ok(ReadReply {
        fd,
        offset,
        errno,
        data,
    })
}

/// Decodes a CLOSE or CLOSEDIR reply (`i32 errno`) and returns the errno.
///
/// # Errors
/// The errors of [`payload`], [`BridgeError::Truncated`] for a short payload, and
/// [`BridgeError::Unsupported`] when `op` is not CLOSE or CLOSEDIR.
pub fn decode_close(reply: &[u8], op: Op) -> Result<u32, BridgeError> {
    if !matches!(op, Op::Close | Op::Closedir) {
        return Err(BridgeError::Unsupported {
            what: "close reply decoder for an operation that is not close or closedir",
        });
    }
    Fields::new(payload(reply, op)?, "efs2 close reply", 4)?.u32()
}

/// An OPENDIR reply: `u32 dirp | u32 errno`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct OpendirReply {
    /// The directory handle. Valid only when `errno` is 0.
    pub dirp: u32,
    /// The modem errno. 0 means success.
    pub errno: u32,
}

/// Decodes an OPENDIR reply.
///
/// # Errors
/// The errors of [`payload`] and [`BridgeError::Truncated`] for a short payload.
pub fn decode_opendir(reply: &[u8]) -> Result<OpendirReply, BridgeError> {
    let mut f = Fields::new(payload(reply, Op::Opendir)?, "efs2 opendir reply", 8)?;
    Ok(OpendirReply {
        dirp: f.u32()?,
        errno: f.u32()?,
    })
}

/// The type of a directory entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum EntryType {
    /// A regular file.
    File,
    /// A directory.
    Directory,
    /// A symbolic link.
    Link,
    /// A regular file that the modem file system does not move (type code 3, not yet recorded).
    ImmovableFile,
    /// An item file (type code 0x0F, mode `0xE1FF`): a small value file that the modem keeps in
    /// its item store. Most `/nv/item_files` entries are item files. It reads like a regular file.
    ItemFile,
    /// A type code this crate does not know. It is never treated as a file or directory.
    Unknown(u32),
}

impl EntryType {
    /// The type for a wire code.
    pub fn from_code(code: u32) -> Self {
        match code {
            0 => EntryType::File,
            1 => EntryType::Directory,
            2 => EntryType::Link,
            3 => EntryType::ImmovableFile,
            0x0F => EntryType::ItemFile,
            other => EntryType::Unknown(other),
        }
    }

    /// True for the file types that hold data: regular, immovable and item files.
    pub fn is_regular_file(self) -> bool {
        matches!(
            self,
            EntryType::File | EntryType::ImmovableFile | EntryType::ItemFile
        )
    }
}

/// The length of the READDIR reply header before the name.
pub const READDIR_HEADER_LEN: usize = 36;

/// A READDIR reply.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReaddirReply<'a> {
    /// The directory handle the modem read from.
    pub dirp: u32,
    /// The sequence number of this entry.
    pub seq: u32,
    /// The modem errno. 0 means success.
    pub errno: u32,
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
    /// The name bytes, up to the first NUL or the end of the reply. Empty at the end of the
    /// directory (device check pending, see the module documentation). Not checked here:
    /// see [`check_entry_name`].
    pub name: &'a [u8],
}

/// Decodes a READDIR reply.
///
/// # Errors
/// The errors of [`payload`], [`BridgeError::Truncated`] for a header shorter than
/// [`READDIR_HEADER_LEN`], and [`BridgeError::TooLong`] for a name longer than
/// [`crate::path::MAX_NAME_LEN`].
pub fn decode_readdir(reply: &[u8]) -> Result<ReaddirReply<'_>, BridgeError> {
    let mut f = Fields::new(
        payload(reply, Op::Readdir)?,
        "efs2 readdir reply",
        READDIR_HEADER_LEN,
    )?;
    let dirp = f.u32()?;
    let seq = f.u32()?;
    let errno = f.u32()?;
    let entry_type = EntryType::from_code(f.u32()?);
    let mode = f.u32()?;
    let size = f.u32()?;
    let atime = f.u32()?;
    let mtime = f.u32()?;
    let ctime = f.u32()?;
    let tail = f.rest();
    let name = match tail.iter().position(|b| *b == 0) {
        Some(end) => tail.get(..end).unwrap_or(tail),
        None => tail,
    };
    if name.len() > crate::path::MAX_NAME_LEN {
        return Err(BridgeError::TooLong {
            what: "efs2 entry name",
            len: name.len(),
            limit: crate::path::MAX_NAME_LEN,
        });
    }
    Ok(ReaddirReply {
        dirp,
        seq,
        errno,
        entry_type,
        mode,
        size,
        atime,
        mtime,
        ctime,
        name,
    })
}

/// Checks a directory entry name from the modem and returns it as text.
///
/// A valid name is a valid path component: printable ASCII without space, `/` and
/// backslash, not `.` or `..`, at most [`crate::path::MAX_NAME_LEN`] bytes.
///
/// # Errors
/// [`BridgeError::Malformed`] for a name that breaks a rule.
pub fn check_entry_name(name: &[u8]) -> Result<&str, BridgeError> {
    let bad = || BridgeError::Malformed {
        what: "efs2 entry name",
        detail: "not a valid path component",
    };
    let text = std::str::from_utf8(name).map_err(|_| bad())?;
    if text.is_empty() || text == "." || text == ".." || text.len() > crate::path::MAX_NAME_LEN {
        return Err(bad());
    }
    if text
        .bytes()
        .any(|b| !b.is_ascii_graphic() || b == b'/' || b == b'\\')
    {
        return Err(bad());
    }
    Ok(text)
}

/// A STAT reply: `i32 errno | i32 mode | i32 size | i32 nlink | i32 atime | i32 mtime |
/// i32 ctime`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StatReply {
    /// The modem errno. 0 means success.
    pub errno: u32,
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

/// Decodes a STAT reply.
///
/// # Errors
/// The errors of [`payload`] and [`BridgeError::Truncated`] for a short payload.
pub fn decode_stat(reply: &[u8]) -> Result<StatReply, BridgeError> {
    let mut f = Fields::new(payload(reply, Op::Stat)?, "efs2 stat reply", 28)?;
    Ok(StatReply {
        errno: f.u32()?,
        mode: f.u32()?,
        size: f.u32()?,
        nlink: f.u32()?,
        atime: f.u32()?,
        mtime: f.u32()?,
        ctime: f.u32()?,
    })
}
