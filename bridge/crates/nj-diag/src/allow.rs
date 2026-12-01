//! The outbound DIAG check.
//!
//! Every DIAG request that the bridge sends passes [`check`] first. There is no allow-list of
//! opcodes and no list of banned subsystems: peek, poke, crash and coredump commands are not
//! refused. Three things are checked:
//!
//! * the request is not empty and fits one frame ([`MAX_FRAME_LEN`]);
//! * the request is long enough for the header that its reply echoes, so the bridge can match
//!   the reply;
//! * the request does not write the IMEI. This is the one write ban of the bridge. An NV item
//!   write ([`NV_WRITE`]) is refused for item [`IMEI_NV_ITEM`] whatever bytes follow it. A
//!   subsystem request is checked the same way behind both dispatch opcodes ([`SUBSYS_CMD`] with
//!   a 4-byte header and [`SUBSYS_CMD_V2`] with a [`SUBSYS_V2_HEADER_LEN`]-byte header):
//!   - an NV subsystem ([`SUBSYS_NV`]) extended write of the IMEI item, in any context, is
//!     refused; an NV subsystem command other than the extended read and write is refused,
//!     because its layout is not known;
//!   - an EFS2 command ([`SUBSYS_FS`] or [`SUBSYS_FS_ALT`]) that writes by path is read by its
//!     own layout (PUT: the path after the data; RENAME and SYMLINK: two paths; UNLINK, RMDIR,
//!     MKDIR, CHMOD, CHOWN, DELTREE, TRUNCATE: one path at a fixed offset; OPEN unless it is
//!     read-only). It is refused when a target path, read from the root with empty, `.` and
//!     `..` parts resolved, names the IMEI item, or when its path field cannot be found. A
//!     folder operation (RMDIR, DELTREE, RENAME, SYMLINK) is also refused on the root, on an
//!     ancestor of a numbered NV folder, and on anything inside one, because moving, deleting
//!     or linking a whole folder reaches the item too. A SYMLINK with a relative link text is
//!     refused when the text has a `..` part or names `nv`, `num`, `nvm` or the item, because
//!     the link can be moved after the check. File data is never read as a path.
//!
//! Limit: the check sees one request at a time and not the modem file system. A symbolic link
//! that already exists on the modem (made before the bridge ran, or by the modem itself) cannot
//! be seen, so a write through such a link is not caught. EFS2 commands that write nothing by path (reads, stats,
//!     lists, the factory image read, quota and benchmark commands) pass by name. An EFS2 command
//!     code that the bridge does not know is refused: it cannot be proven not to write the IMEI.
//!
//! The header table [`KNOWN`] only gives the echo length of an opcode that the bridge knows. An
//! opcode that is not in it is sent, with an echo of its first byte. No profile, IPC message or
//! runtime call changes the IMEI check.

use std::fmt;
use std::sync::atomic::{AtomicU64, Ordering};

use nj_core::MAX_FRAME_LEN;

/// What [`check`] found for a request that it passed.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Checked {
    /// The first byte of the request.
    pub opcode: u8,
    /// The DIAG name of the command, or `"other"` for an opcode that the bridge does not know.
    pub name: &'static str,
    /// The number of leading request bytes that the reply echoes.
    pub header_len: usize,
}

/// An opcode that the bridge knows, with the length of the header that its reply echoes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KnownOpcode {
    /// The first byte of the request.
    pub opcode: u8,
    /// The DIAG name of the command.
    pub name: &'static str,
    /// Why the bridge sends it.
    pub purpose: &'static str,
    /// The number of leading request bytes that the reply echoes. A request shorter than this
    /// is refused, because the bridge could not match its reply.
    pub header_len: usize,
}

/// The DIAG opcode that writes one NV item.
pub const NV_WRITE: u8 = 0x27;
/// The NV item that holds the IMEI. No request may write it.
pub const IMEI_NV_ITEM: u16 = 550;
/// DIAG subsystem dispatch opcode.
pub const SUBSYS_CMD: u8 = 0x4B;
/// DIAG subsystem dispatch opcode, version 2 (delayed replies).
pub const SUBSYS_CMD_V2: u8 = 0x80;
/// The file system (EFS2) subsystem id.
pub const SUBSYS_FS: u8 = 0x13;
/// The alternate file system subsystem id. It takes the same EFS2 command set as
/// [`SUBSYS_FS`], so the IMEI check reads it the same way.
pub const SUBSYS_FS_ALT: u8 = 0x3E;
/// The NV subsystem id: NV item access with a context (per-SIM NV), as QPST uses it.
pub const SUBSYS_NV: u8 = 0x30;
/// The NV subsystem extended read: `item u16 | context u16 | data`.
pub const NV_READ_EXT: u16 = 0x0001;
/// The NV subsystem extended write: `item u16 | context u16 | data`.
pub const NV_WRITE_EXT: u16 = 0x0002;
/// The length of the version 2 subsystem request header: opcode, subsystem id, command code
/// (u16), status (u32), delayed reply id (u16) and reply count (u16). The command payload
/// follows it.
pub const SUBSYS_V2_HEADER_LEN: usize = 12;
/// The DIAG service subsystem id.
pub const SUBSYS_DIAG_SERV: u8 = 0x12;
/// The QSR4 (QShrink 4) message-database file operation in the DIAG service subsystem.
///
/// Device check pending: this code and [`SUBSYS_DIAG_SERV`] follow the published DIAG
/// layouts. No capture from the reference device confirms them yet.
pub const QSR4_FILE_OP: u16 = 0x0816;
/// The Mtrace (message trace) subsystem id.
pub const SUBSYS_MTRACE: u8 = 0x44;
/// The Mtrace client table command in [`SUBSYS_MTRACE`]. It sets the level mask of each Mtrace
/// client, the way the stock `Diag.cfg` of the reference phone does. Seen in the lab on the
/// reference phone: the modem answers it with status 0 for the stock 28-entry table.
pub const MTRACE_CLIENT_TABLE: u16 = 0x9001;

/// The echo length of an opcode that the bridge does not know: the opcode byte.
const UNKNOWN_HEADER_LEN: usize = 1;
/// The echo length of a subsystem dispatch opcode that the bridge does not know: the opcode, the
/// subsystem id and the command code.
const SUBSYS_HEADER_LEN: usize = 4;

/// The EFS2 command codes that write nothing by path, by name, in the published EFS2 DIAG
/// numbering. They pass the IMEI check whatever path they name. WRITE, FTRUNCATE, FTRUNCATE64 and
/// LSEEK64 name an open file by its descriptor, not a path: the OPEN that made the descriptor was
/// checked. The factory image and file system image commands read a dump of the file system.
/// The quota and benchmark commands change file system accounting or run the modem's own test
/// files; they write no item by path.
pub const FS_NO_PATH_WRITE: &[(u16, &str)] = &[
    (0x00, "HELLO"),
    (0x01, "QUERY"),
    (0x03, "CLOSE"),
    (0x04, "READ"),
    (0x05, "WRITE"),
    (0x07, "READLINK"),
    (0x0B, "OPENDIR"),
    (0x0C, "READDIR"),
    (0x0D, "CLOSEDIR"),
    (0x0F, "STAT"),
    (0x10, "LSTAT"),
    (0x11, "FSTAT"),
    (0x13, "STATFS"),
    (0x14, "ACCESS"),
    (0x15, "DEV_INFO"),
    (0x16, "FACT_IMAGE_START"),
    (0x17, "FACT_IMAGE_READ"),
    (0x18, "FACT_IMAGE_END"),
    (0x19, "PREP_FACT_IMAGE"),
    (0x1B, "GET_DEPRECATED"),
    (0x1D, "EXTENDED_INFO"),
    (0x1F, "BENCHMARK_START_TEST"),
    (0x20, "BENCHMARK_GET_RESULTS"),
    (0x21, "BENCHMARK_INIT"),
    (0x22, "SET_RESERVATION"),
    (0x23, "SET_QUOTA"),
    (0x24, "GET_GROUP_INFO"),
    (0x27, "GET"),
    (0x29, "FTRUNCATE"),
    (0x2A, "STATVFS_V2"),
    (0x2B, "MD5SUM"),
    (0x30, "SYNC_NO_WAIT"),
    (0x31, "SYNC_GET_STATUS"),
    (0x33, "FTRUNCATE64"),
    (0x34, "LSEEK64"),
    (0x36, "FILESYSTEM_IMAGE_OPEN"),
    (0x37, "FILESYSTEM_IMAGE_READ"),
    (0x38, "FILESYSTEM_IMAGE_CLOSE"),
];
/// The EFS2 OPEN command code: `oflag i32 | mode i32 | path`.
const FS_OPEN: u16 = 0x02;
/// The EFS2 SYMLINK command code: `old path | new path`.
const FS_SYMLINK: u16 = 0x06;
/// The EFS2 UNLINK command code: `path`.
const FS_UNLINK: u16 = 0x08;
/// The EFS2 MKDIR command code: `mode i16 | path`.
const FS_MKDIR: u16 = 0x09;
/// The EFS2 RMDIR command code: `path`.
const FS_RMDIR: u16 = 0x0A;
/// The EFS2 RENAME command code: `old path | new path`.
const FS_RENAME: u16 = 0x0E;
/// The EFS2 CHMOD command code: `mode i16 | path`.
const FS_CHMOD: u16 = 0x12;
/// The EFS2 CHOWN command code: `uid i32 | gid i32 | path`.
const FS_CHOWN: u16 = 0x1E;
/// The EFS2 DELTREE command code: `sequence u16 | path`.
const FS_DELTREE: u16 = 0x25;
/// The EFS2 PUT command code: `data_length u32 | path_length u32 | flags i32 | sequence u16 |
/// data | path`.
const FS_PUT: u16 = 0x26;
/// The EFS2 TRUNCATE command code: `sequence u16 | length u32 | path`.
const FS_TRUNCATE: u16 = 0x28;
/// The EFS2 open flag of a read-only OPEN.
const O_RDONLY: i32 = 0;
/// Bytes of an EFS2 OPEN request between the header and the path: the flag and the mode.
const FS_OPEN_PATH_OFFSET: usize = 8;
/// Bytes of an EFS2 PUT request between the header and the data.
const FS_PUT_FIXED_LEN: usize = 14;

/// The numbered NV folders of the modem file system: the legacy `/nv/num` folder and the `/nvm`
/// tree. The IMEI item lives below one of them. The same folders as the writer ban.
const NUMBERED_NV_ROOTS: [&[&[u8]]; 2] = [&[b"nv", b"num"], &[b"nvm"]];
/// The longest decimal item number that is read from a path part.
const MAX_ITEM_DIGITS: usize = 9;

/// The opcodes that the bridge knows. Fixed at build time.
pub const KNOWN: &[KnownOpcode] = &[
    KnownOpcode {
        opcode: 0x00,
        name: "VERNO",
        purpose: "read the modem build date and baseline (read-only)",
        header_len: 1,
    },
    KnownOpcode {
        opcode: 0x1C,
        name: "DIAG_VER",
        purpose: "read the DIAG protocol version, sent first by the device mask files (read-only)",
        header_len: 1,
    },
    KnownOpcode {
        opcode: 0x1D,
        name: "TIMESTAMP",
        purpose: "read the modem time for the modem-to-boot-time clock fit, sent by the device \
                  mask files (read-only)",
        header_len: 1,
    },
    KnownOpcode {
        opcode: SUBSYS_CMD,
        name: "SUBSYS_CMD",
        purpose: "EFS2 file system commands and the Mtrace client table command",
        header_len: SUBSYS_HEADER_LEN,
    },
    KnownOpcode {
        opcode: NV_WRITE,
        name: "NV_WRITE",
        purpose: "write one NV item (writes reach this only through the guarded writer); the IMEI item is always refused",
        header_len: 3,
    },
    KnownOpcode {
        opcode: 0x60,
        name: "EVENT_REPORT_CONTROL",
        purpose: "switch event reports on or off for the log stream",
        header_len: 1,
    },
    KnownOpcode {
        opcode: 0x73,
        name: "LOG_CONFIG",
        purpose: "read, set and restore the log mask",
        header_len: 8,
    },
    KnownOpcode {
        opcode: 0x7C,
        name: "EXT_BUILD_ID",
        purpose: "read the modem build string (read-only)",
        header_len: 1,
    },
    KnownOpcode {
        opcode: 0x7D,
        name: "EXT_MSG_CONFIG",
        purpose: "read, set and restore the F3 message mask",
        header_len: 2,
    },
    KnownOpcode {
        opcode: SUBSYS_CMD_V2,
        name: "SUBSYS_CMD_VER_2",
        purpose: "fetch the QSR4 message database (read-only), device check pending",
        header_len: SUBSYS_HEADER_LEN,
    },
    KnownOpcode {
        opcode: 0x81,
        name: "EVENT_MASK_GET",
        purpose: "read the event mask before the bridge changes it, so that it can restore it \
                  (read-only)",
        header_len: 1,
    },
    KnownOpcode {
        opcode: 0x82,
        name: "EVENT_MASK_SET",
        purpose: "set and restore the event mask",
        header_len: 1,
    },
];

/// Why [`check`] refused a request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Refusal {
    /// The request has no bytes.
    Empty,
    /// The request writes the IMEI.
    ImeiWrite {
        /// The refused opcode.
        opcode: u8,
    },
    /// The request is a write-side subsystem command that the IMEI check cannot read: its
    /// command code has no known layout, or its path field is missing or malformed. It is
    /// refused because it could write the IMEI.
    UncheckableWrite {
        /// The dispatch opcode.
        opcode: u8,
        /// The subsystem id.
        subsystem: u8,
        /// The subsystem command code.
        command: u16,
    },
    /// The request is longer than one frame.
    TooLong {
        /// The opcode.
        opcode: u8,
        /// The request length.
        len: usize,
        /// The frame limit.
        limit: usize,
    },
    /// The request is shorter than the header that its reply echoes.
    TooShort {
        /// The opcode.
        opcode: u8,
        /// The minimum length.
        needed: usize,
        /// The request length.
        len: usize,
    },
}

impl fmt::Display for Refusal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match *self {
            Self::Empty => write!(f, "empty DIAG request"),
            Self::ImeiWrite { opcode } => {
                write!(f, "DIAG opcode 0x{opcode:02X} would write the IMEI")
            }
            Self::UncheckableWrite {
                opcode,
                subsystem,
                command,
            } => write!(
                f,
                "DIAG opcode 0x{opcode:02X} subsystem 0x{subsystem:02X} command 0x{command:04X} \
                 refused: unknown EFS2 or NV command code, or a bad path field; it cannot be \
                 proven not to write the IMEI"
            ),
            Self::TooLong { opcode, len, limit } => write!(
                f,
                "DIAG request 0x{opcode:02X} is {len} bytes, the limit is {limit}"
            ),
            Self::TooShort {
                opcode,
                needed,
                len,
            } => write!(
                f,
                "DIAG request 0x{opcode:02X} is {len} bytes, it needs at least {needed}"
            ),
        }
    }
}

impl std::error::Error for Refusal {}

static REFUSED_REQUESTS: AtomicU64 = AtomicU64::new(0);

/// The number of requests that [`check`] refused for any reason since the process started. Health reports carry it.
pub fn refused_requests() -> u64 {
    REFUSED_REQUESTS.load(Ordering::Relaxed)
}

/// The table entry for `opcode`, if the bridge knows it.
pub const fn known_entry(opcode: u8) -> Option<&'static KnownOpcode> {
    let mut rest = KNOWN;
    while let [first, tail @ ..] = rest {
        if first.opcode == opcode {
            return Some(first);
        }
        rest = tail;
    }
    None
}

/// True when the table is consistent: no opcode is listed twice and every entry echoes at least
/// its opcode.
const fn table_is_consistent() -> bool {
    let mut rest = KNOWN;
    while let [first, tail @ ..] = rest {
        if first.header_len == 0 {
            return false;
        }
        let mut others = tail;
        while let [other, more @ ..] = others {
            if other.opcode == first.opcode {
                return false;
            }
            others = more;
        }
        rest = tail;
    }
    true
}

// The build fails here when the table has a duplicate entry or an entry with no header.
const _: () = assert!(
    table_is_consistent(),
    "the DIAG header table has a duplicate entry or an entry with no header"
);

/// The echo length for `opcode`: the table value, or the default of an unknown opcode.
fn header_len_of(opcode: u8) -> usize {
    match known_entry(opcode) {
        Some(entry) => entry.header_len,
        None if opcode == SUBSYS_CMD || opcode == SUBSYS_CMD_V2 => SUBSYS_HEADER_LEN,
        None => UNKNOWN_HEADER_LEN,
    }
}

/// Checks one raw DIAG request (no HDLC framing).
///
/// Returns what the channel needs to send it, or the reason for the refusal. Every refusal is
/// counted in [`refused_requests`].
pub fn check(request: &[u8]) -> Result<Checked, Refusal> {
    let result = check_uncounted(request);
    if result.is_err() {
        REFUSED_REQUESTS.fetch_add(1, Ordering::Relaxed);
    }
    result
}

/// True when [`check`] would pass `request`. It does not count a refusal, because a frame that a
/// mask file holds and the loader skips is not a send attempt.
pub fn allows(request: &[u8]) -> bool {
    check_uncounted(request).is_ok()
}

fn check_uncounted(request: &[u8]) -> Result<Checked, Refusal> {
    let Some(&opcode) = request.first() else {
        return Err(Refusal::Empty);
    };
    let len = request.len();
    if len > MAX_FRAME_LEN {
        return Err(Refusal::TooLong {
            opcode,
            len,
            limit: MAX_FRAME_LEN,
        });
    }
    let header_len = header_len_of(opcode);
    if len < header_len {
        return Err(Refusal::TooShort {
            opcode,
            needed: header_len,
            len,
        });
    }
    match write_check(request) {
        WriteCheck::Pass => {}
        WriteCheck::Imei => {
            log::error!("refused DIAG opcode 0x{opcode:02X}: it writes the IMEI");
            return Err(Refusal::ImeiWrite { opcode });
        }
        WriteCheck::Uncheckable { subsystem, command } => {
            log::error!(
                "refused DIAG opcode 0x{opcode:02X} subsystem 0x{subsystem:02X} command \
                 0x{command:04X}: unknown command code or bad path field, so it cannot be \
                 proven not to write the IMEI"
            );
            return Err(Refusal::UncheckableWrite {
                opcode,
                subsystem,
                command,
            });
        }
    }
    Ok(Checked {
        opcode,
        name: known_entry(opcode).map_or("other", |entry| entry.name),
        header_len,
    })
}

/// What the IMEI check found for one request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum WriteCheck {
    /// The request does not write the IMEI.
    Pass,
    /// The request writes the IMEI.
    Imei,
    /// The request is a write-side subsystem command that the check cannot read.
    Uncheckable {
        /// The subsystem id.
        subsystem: u8,
        /// The subsystem command code.
        command: u16,
    },
}

/// How the IMEI check reads one EFS2 command.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FsLayout {
    /// The command writes nothing by path.
    NoPathWrite,
    /// OPEN: the flag, the mode and one path. A read-only OPEN is a read.
    Open,
    /// One NUL-terminated path at this offset into the payload, checked by this rule.
    OnePath(usize, Reach),
    /// RENAME: old path, then new path, back to back. Both are checked as a folder operation.
    Rename,
    /// SYMLINK: the link text (old path), then the link to make (new path), back to back.
    Symlink,
    /// PUT: the fixed fields, `data_length` bytes of data, then the NUL-terminated path.
    Put,
}

/// What part of the file system a one-path command can change.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Reach {
    /// The one file or folder that the path names ([`target_names_imei`]).
    Item,
    /// The path and everything below it ([`target_touches_nv_tree`]).
    Tree,
}

/// The layout of an EFS2 command code, or `None` when the bridge does not know it.
fn fs_layout(command: u16) -> Option<FsLayout> {
    if FS_NO_PATH_WRITE.iter().any(|&(code, _)| code == command) {
        return Some(FsLayout::NoPathWrite);
    }
    match command {
        FS_OPEN => Some(FsLayout::Open),
        FS_UNLINK => Some(FsLayout::OnePath(0, Reach::Item)),
        FS_RMDIR => Some(FsLayout::OnePath(0, Reach::Tree)),
        FS_MKDIR | FS_CHMOD => Some(FsLayout::OnePath(2, Reach::Item)),
        FS_DELTREE => Some(FsLayout::OnePath(2, Reach::Tree)),
        FS_TRUNCATE => Some(FsLayout::OnePath(6, Reach::Item)),
        FS_CHOWN => Some(FsLayout::OnePath(8, Reach::Item)),
        FS_RENAME => Some(FsLayout::Rename),
        FS_SYMLINK => Some(FsLayout::Symlink),
        FS_PUT => Some(FsLayout::Put),
        _ => None,
    }
}

/// The IMEI check of one request: an NV item write of item 550, or a subsystem request that
/// writes it.
fn write_check(request: &[u8]) -> WriteCheck {
    if let Some((&NV_WRITE, rest)) = request.split_first() {
        return match rest.first_chunk::<2>() {
            Some(item) if u16::from_le_bytes(*item) == IMEI_NV_ITEM => WriteCheck::Imei,
            _ => WriteCheck::Pass,
        };
    }
    let Some((&[opcode, subsystem, lo, hi], rest)) = request.split_first_chunk::<4>() else {
        return WriteCheck::Pass;
    };
    // The command payload follows the 4-byte header, or the 12-byte header of the version 2
    // dispatch. A version 2 request shorter than its header has an empty payload, which a
    // write-side command cannot be checked with.
    let payload = match opcode {
        SUBSYS_CMD => rest,
        SUBSYS_CMD_V2 => request.get(SUBSYS_V2_HEADER_LEN..).unwrap_or_default(),
        _ => return WriteCheck::Pass,
    };
    let command = u16::from_le_bytes([lo, hi]);
    match subsystem {
        SUBSYS_FS | SUBSYS_FS_ALT => fs_check(subsystem, command, payload),
        SUBSYS_NV => nv_check(command, payload),
        _ => WriteCheck::Pass,
    }
}

/// The IMEI check of one NV subsystem command: `item u16 | context u16 | data` after the
/// header. An extended write of the IMEI item is refused in any context. A write too short to
/// carry an item number, and any command other than the extended read and write, cannot be
/// checked.
fn nv_check(command: u16, payload: &[u8]) -> WriteCheck {
    match command {
        NV_READ_EXT => WriteCheck::Pass,
        NV_WRITE_EXT => match payload.first_chunk::<2>() {
            Some(item) if u16::from_le_bytes(*item) == IMEI_NV_ITEM => WriteCheck::Imei,
            Some(_) => WriteCheck::Pass,
            None => WriteCheck::Uncheckable {
                subsystem: SUBSYS_NV,
                command,
            },
        },
        _ => WriteCheck::Uncheckable {
            subsystem: SUBSYS_NV,
            command,
        },
    }
}

/// The IMEI check of one EFS2 command, read by its layout.
///
/// Only the target paths of a command that writes by path are checked, each resolved by text
/// ([`resolve`]). File data (PUT data, WRITE data) is never read as a path.
///
/// * A command that changes one file (OPEN for write, PUT, UNLINK, MKDIR, CHMOD, CHOWN,
///   TRUNCATE) is refused when its path names the IMEI item ([`target_names_imei`]).
/// * A command that changes a folder and what is below it (RMDIR, DELTREE, both paths of
///   RENAME) is refused when its path is the root, an ancestor of a numbered NV folder, the
///   folder itself or anything inside it ([`target_touches_nv_tree`]). Otherwise a delete,
///   or a move out, a change and a move back, of a whole folder would reach the item.
/// * SYMLINK is refused when the link or the folder it points at touches the numbered NV tree
///   in the same way ([`link_touches_nv_tree`]). Otherwise a later write through the link
///   would reach the item. A relative link text is read from the link's own folder.
///
/// A path field that cannot be found (no NUL, fields that do not agree, payload too short)
/// makes the command uncheckable.
fn fs_check(subsystem: u8, command: u16, payload: &[u8]) -> WriteCheck {
    let uncheckable = WriteCheck::Uncheckable { subsystem, command };
    let Some(layout) = fs_layout(command) else {
        return uncheckable;
    };
    let refused = match layout {
        FsLayout::NoPathWrite => return WriteCheck::Pass,
        FsLayout::Open => match payload.first_chunk::<4>() {
            None => return uncheckable,
            Some(flag) if i32::from_le_bytes(*flag) == O_RDONLY => return WriteCheck::Pass,
            Some(_) => match payload.get(FS_OPEN_PATH_OFFSET..).and_then(nul_terminated) {
                Some(path) => target_names_imei(path),
                None => return uncheckable,
            },
        },
        FsLayout::OnePath(offset, reach) => {
            match (payload.get(offset..).and_then(nul_terminated), reach) {
                (Some(path), Reach::Item) => target_names_imei(path),
                (Some(path), Reach::Tree) => target_touches_nv_tree(path),
                (None, _) => return uncheckable,
            }
        }
        FsLayout::Rename => match two_paths(payload) {
            Some((old, new)) => target_touches_nv_tree(old) || target_touches_nv_tree(new),
            None => return uncheckable,
        },
        FsLayout::Symlink => match two_paths(payload) {
            Some((text, link)) => link_touches_nv_tree(text, link),
            None => return uncheckable,
        },
        FsLayout::Put => match put_path(payload) {
            Some(path) => target_names_imei(path),
            None => return uncheckable,
        },
    };
    if refused {
        WriteCheck::Imei
    } else {
        WriteCheck::Pass
    }
}

/// The bytes before the first NUL, or `None` when there is no NUL.
fn nul_terminated(bytes: &[u8]) -> Option<&[u8]> {
    let end = bytes.iter().position(|&b| b == 0)?;
    bytes.get(..end)
}

/// The two NUL-terminated paths at the start of a RENAME or SYMLINK payload.
fn two_paths(payload: &[u8]) -> Option<(&[u8], &[u8])> {
    let first = nul_terminated(payload)?;
    let rest = payload.get(first.len().checked_add(1)?..)?;
    Some((first, nul_terminated(rest)?))
}

/// The path of a PUT payload: after the fixed fields and `data_length` bytes of data. The
/// `path_length` field must agree with the NUL-terminated path (with or without its NUL);
/// otherwise the modem could read a different path, and `None` makes the command uncheckable.
fn put_path(payload: &[u8]) -> Option<&[u8]> {
    let (fixed, rest) = payload.split_first_chunk::<FS_PUT_FIXED_LEN>()?;
    let (data_len, tail) = fixed.split_first_chunk::<4>()?;
    let (path_len, _) = tail.split_first_chunk::<4>()?;
    let data_len = usize::try_from(u32::from_le_bytes(*data_len)).ok()?;
    let path_len = usize::try_from(u32::from_le_bytes(*path_len)).ok()?;
    let path = nul_terminated(rest.get(data_len..)?)?;
    (path_len == path.len() || Some(path_len) == path.len().checked_add(1)).then_some(path)
}

/// The parts of `path` resolved by text from the folder `base`. A path that starts with `/`
/// starts from the root instead. Empty and `.` parts are dropped, and `..` drops the part
/// before it (`..` at the root stays at the root).
fn resolve<'a>(mut base: Vec<&'a [u8]>, path: &'a [u8]) -> Vec<&'a [u8]> {
    if path.starts_with(b"/") {
        base.clear();
    }
    for part in path.split(|&b| b == b'/') {
        match part {
            b"" | b"." => {}
            b".." => {
                base.pop();
            }
            _ => base.push(part),
        }
    }
    base
}

/// True when a write target `path`, read from the file system root, names the IMEI item below a
/// numbered NV folder. A leading `/` is optional (a relative path is read from the root, as the
/// EFS2 server does). So `/nv/num/550`, `nv/num/550`, `/nv//num/./550` and `/x/../nvm/num/550`
/// all name the item. This is the same item rule as the writer ban, on raw bytes.
fn target_names_imei(path: &[u8]) -> bool {
    under_nv_root_names_imei(&resolve(Vec::new(), path))
}

/// True when a folder operation on `path`, read from the file system root, can change the IMEI
/// item ([`touches_nv_tree`]).
fn target_touches_nv_tree(path: &[u8]) -> bool {
    touches_nv_tree(&resolve(Vec::new(), path))
}

/// True when a SYMLINK can lead a later write to the IMEI item: the link (`link`, read from the
/// root) touches the numbered NV tree, or the link text (`text`) can point into it.
///
/// An absolute link text is resolved from the root and checked with [`touches_nv_tree`]. A
/// relative link text is resolved by the modem from wherever the link is at the time of use,
/// and the link can be moved after this check (RENAME of the link or of its folder). So a
/// relative text is refused, wherever the link is, when it has a `..` part or a part that
/// names a numbered NV folder part or the IMEI item ([`names_protected_part`]). This is
/// fail-closed and does not depend on the link's folder. It is also checked from the link's
/// folder now, which the rule above already covers for every refused case.
fn link_touches_nv_tree(text: &[u8], link: &[u8]) -> bool {
    let link_parts = resolve(Vec::new(), link);
    if touches_nv_tree(&link_parts) {
        return true;
    }
    if text.starts_with(b"/") {
        return touches_nv_tree(&resolve(Vec::new(), text));
    }
    let leaves_or_names_tree = text
        .split(|&b| b == b'/')
        .any(|part| part == b".." || names_protected_part(part));
    if leaves_or_names_tree {
        return true;
    }
    let folder = link_parts
        .split_last()
        .map(|(_, folder)| folder.to_vec())
        .unwrap_or_default();
    touches_nv_tree(&resolve(folder, text))
}

/// True when a path part is a part of a numbered NV folder (`nv`, `num`, `nvm`) or the IMEI
/// item number in any spelling that the item ban reads ([`item_number`]).
fn names_protected_part(part: &[u8]) -> bool {
    NUMBERED_NV_ROOTS.iter().any(|root| root.contains(&part))
        || item_number(part) == Some(u32::from(IMEI_NV_ITEM))
}

/// True when `parts` is the root, an ancestor of a numbered NV folder (`/nv`), a numbered NV
/// folder itself, or anything inside one. A change to any of these can reach the IMEI item.
fn touches_nv_tree(parts: &[&[u8]]) -> bool {
    NUMBERED_NV_ROOTS
        .iter()
        .any(|&root| root.starts_with(parts) || parts.starts_with(root))
}

/// True when `parts` start with a numbered NV folder and a later part is the IMEI item number.
fn under_nv_root_names_imei(parts: &[&[u8]]) -> bool {
    NUMBERED_NV_ROOTS.iter().any(|root| {
        parts.get(..root.len()) == Some(*root)
            && parts
                .get(root.len()..)
                .unwrap_or_default()
                .iter()
                .any(|part| item_number(part) == Some(u32::from(IMEI_NV_ITEM)))
    })
}

/// The item number of an NV path part: the decimal digits before an optional `_` suffix.
fn item_number(part: &[u8]) -> Option<u32> {
    let stem = part.split(|&b| b == b'_').next().unwrap_or_default();
    if stem.is_empty() || !stem.iter().all(u8::is_ascii_digit) {
        return None;
    }
    let digits: &[u8] = match stem.iter().position(|&b| b != b'0') {
        Some(first) => stem.get(first..).unwrap_or_default(),
        None => return Some(0),
    };
    if digits.len() > MAX_ITEM_DIGITS {
        return None;
    }
    digits.iter().try_fold(0_u32, |value, &digit| {
        value
            .checked_mul(10)
            .and_then(|v| v.checked_add(u32::from(digit.saturating_sub(b'0'))))
    })
}
