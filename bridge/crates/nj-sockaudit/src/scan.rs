//! One scan of `/proc` for processes with a channel to the modem.
//!
//! A process has a modem channel when it holds one of these:
//!
//! * an `AF_QIPCRTR` socket ([`ModemClientKind::Qrtr`]);
//! * a connection to the DIAG router: the `/dev/diag` node, or a UNIX socket whose path in
//!   `/proc/net/unix` names `diag` ([`ModemClientKind::DiagRouter`]);
//! * a QMI device node such as `/dev/qcqmi0` or `/dev/smdcntl0` ([`ModemClientKind::QmiNode`]).
//!
//! The scan finds QRTR sockets with the first method that works:
//!
//! 1. [`ScanMethod::ProcNetQrtr`]: the inode column of `/proc/net/qrtr`, on kernels that have
//!    the file.
//! 2. [`ScanMethod::SockProtoName`]: the `system.sockprotoname` attribute of each socket file
//!    descriptor, which sockfs reports as `QIPCRTR` for a QRTR socket.
//! 3. [`ScanMethod::UnlistedInode`]: a socket whose inode is in none of the `/proc/net`
//!    tables. Such a socket may be QRTR, but it may also be of another family, so the finding
//!    has the kind [`ModemClientKind::Unknown`] and the app gets it with low confidence.
//!
//! The bridge process is always allowed. A process on the known-client list is skipped: a native
//! client by its full executable path, an app-hosted client by its process name, the
//! `app_process` executable and a system UID ([`KnownClients`]). Every listing and file read has
//! a hard limit, and what does not fit is counted.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io::{self, Read};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use nj_core::ModemClientKind;

/// The `/proc` root on a phone.
pub const DEFAULT_PROC_ROOT: &str = "/proc";

/// The most processes that one scan reads.
pub const MAX_PROCESSES: usize = 4096;

/// The most file descriptors read from one process.
pub const MAX_FDS_PER_PROCESS: usize = 1024;

/// The most file descriptors that one scan reads over all processes.
pub const MAX_FDS_PER_SCAN: usize = 65_536;

/// The most findings that one scan returns.
pub const MAX_FINDINGS: usize = 64;

/// The most lines read from one `/proc/net` table.
pub const MAX_TABLE_LINES: usize = 16_384;

/// The longest executable path kept, in bytes. It fits the one-byte length of the frame.
pub const MAX_EXE_LEN: usize = 255;

/// The longest text file read from `/proc`, in bytes.
const MAX_TEXT_LEN: usize = 1024 * 1024;

/// The longest `cmdline` or `comm` read, in bytes.
const MAX_NAME_FILE_LEN: usize = 4096;

/// The `/proc/net` tables that list sockets of the families that are not QRTR.
const NET_TABLES: &[&str] = &[
    "unix", "netlink", "packet", "tcp", "tcp6", "udp", "udp6", "udplite", "udplite6", "raw",
    "raw6", "icmp", "icmp6",
];

/// Device node path starts of QMI control channels.
const QMI_NODE_PREFIXES: &[&str] = &["/dev/qcqmi", "/dev/qmi", "/dev/smdcntl", "/dev/rmnet_ctrl"];

/// The DIAG character device.
const DIAG_NODE: &str = "/dev/diag";

/// How QRTR sockets were found in a scan.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[repr(u8)]
pub enum ScanMethod {
    /// No scan ran yet, or no process had a socket to check.
    #[default]
    None = 0,
    /// The inode column of `/proc/net/qrtr`.
    ProcNetQrtr = 1,
    /// The `system.sockprotoname` attribute of the socket descriptors.
    SockProtoName = 2,
    /// Socket inodes that no `/proc/net` table lists. A guess, see the module documentation.
    UnlistedInode = 3,
}

impl ScanMethod {
    /// A short name for logs and the health report.
    pub fn name(self) -> &'static str {
        match self {
            Self::None => "none",
            Self::ProcNetQrtr => "proc_net_qrtr",
            Self::SockProtoName => "sockprotoname",
            Self::UnlistedInode => "unlisted_inode",
        }
    }

    /// The method for a stored code. An unknown code gives [`ScanMethod::None`].
    pub fn from_code(code: u8) -> Self {
        match code {
            1 => Self::ProcNetQrtr,
            2 => Self::SockProtoName,
            3 => Self::UnlistedInode,
            _ => Self::None,
        }
    }
}

/// Reads the socket protocol name of an open descriptor path, for example `QIPCRTR`. `None`
/// when the attribute cannot be read. Tests give a fake.
pub type ProtoNamer = Arc<dyn Fn(&Path) -> Option<String> + Send + Sync>;

/// The device namer: the `system.sockprotoname` attribute.
pub fn sock_proto_name(fd_path: &Path) -> Option<String> {
    let mut buf = [0u8; 32];
    let len = rustix::fs::getxattr(fd_path, "system.sockprotoname", buf.as_mut_slice()).ok()?;
    let bytes = buf.get(..len)?;
    let bytes = bytes.split(|b| *b == 0).next().unwrap_or_default();
    std::str::from_utf8(bytes).ok().map(str::to_owned)
}

/// The executables that host Android app processes. Only a process that runs one of these
/// exact paths can match an app entry of the known-client list.
pub const APP_PROCESS_EXES: &[&str] = &[
    "/system/bin/app_process",
    "/system/bin/app_process32",
    "/system/bin/app_process64",
];

/// The UID range of one Android user profile (`PER_USER_RANGE`).
const PER_USER_RANGE: u32 = 100_000;

/// The first app ID (`FIRST_APPLICATION_UID`). Lower app IDs are system IDs, for example system
/// (1000) and radio (1001).
const FIRST_APPLICATION_UID: u32 = 10_000;

/// The shell app ID. It is below [`FIRST_APPLICATION_UID`], but it is not a system or radio ID,
/// and `adb shell` can start `app_process` with any process name. So it never matches.
const SHELL_APP_ID: u32 = 2000;

/// True when `uid` is a system ID in any user profile: its app ID is below
/// [`FIRST_APPLICATION_UID`] and is not the shell ID. An unknown UID (`u32::MAX`) is never a
/// system ID.
pub fn is_system_uid(uid: u32) -> bool {
    if uid == u32::MAX {
        return false;
    }
    let app_id = uid.checked_rem(PER_USER_RANGE).unwrap_or(uid);
    app_id < FIRST_APPLICATION_UID && app_id != SHELL_APP_ID
}

/// The processes that may hold modem channels. The list has two kinds of entries:
///
/// * A native entry starts with `/`. It matches a process only when it is equal to the full
///   executable path from `/proc/<pid>/exe`. The kernel sets that link, so a process cannot
///   change it. A copy of a known binary at another path does not match.
/// * An app entry is a process name such as `com.android.phone`. It matches a process only
///   when all of these are true: the executable is one of [`APP_PROCESS_EXES`], the first
///   `cmdline` word is equal to the entry, and the UID is a system ID ([`is_system_uid`]).
///
/// * A pinned native entry ([`KnownClients::with_native_uid`]) also needs the process UID to be
///   equal to the pinned UID. The device profile pins the UID of each daemon it knows.
/// * An app UID entry ([`KnownClients::with_app_uid`]) matches any process with one of
///   [`APP_PROCESS_EXES`] and exactly that UID. The bridge adds one for each package of the
///   profile, with the UID that the package manager gave the package.
///
/// The first `cmdline` word and the `comm` name are not enough alone, because every process
/// can set them. They are used for display only, and for the app check above.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct KnownClients {
    native: BTreeSet<String>,
    native_pinned: BTreeSet<(String, u32)>,
    apps: BTreeSet<String>,
    app_uids: BTreeSet<u32>,
}

/// The most entries in a known-client list.
pub const MAX_KNOWN_CLIENTS: usize = 512;

impl KnownClients {
    /// A list from entries. Empty entries, and app entries that contain a space or a `/`, are
    /// skipped. At most [`MAX_KNOWN_CLIENTS`] entries are kept.
    pub fn new<I, S>(entries: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let mut list = Self::default();
        for entry in entries {
            if list.len() >= MAX_KNOWN_CLIENTS {
                break;
            }
            let entry = entry.as_ref().trim();
            if entry.is_empty() || entry.contains('\0') {
                continue;
            }
            if entry.starts_with('/') {
                list.native.insert(entry.to_owned());
            } else if !entry.contains('/') && !entry.contains(char::is_whitespace) {
                list.apps.insert(entry.to_owned());
            }
        }
        list
    }

    /// This list with a native entry that also needs the process UID to be `uid`. A path that
    /// does not start with `/`, and [`u32::MAX`], are skipped.
    #[must_use]
    pub fn with_native_uid(mut self, exe: &str, uid: u32) -> Self {
        let exe = exe.trim();
        if self.len() < MAX_KNOWN_CLIENTS
            && exe.starts_with('/')
            && !exe.contains('\0')
            && uid != u32::MAX
        {
            self.native_pinned.insert((exe.to_owned(), uid));
        }
        self
    }

    /// This list with an app UID entry: any app process with exactly this UID. [`u32::MAX`] and
    /// the shell UID are skipped.
    #[must_use]
    pub fn with_app_uid(mut self, uid: u32) -> Self {
        let shell = uid.checked_rem(PER_USER_RANGE) == Some(SHELL_APP_ID);
        if self.len() < MAX_KNOWN_CLIENTS && uid != u32::MAX && !shell {
            self.app_uids.insert(uid);
        }
        self
    }

    /// True when the process with this identity and UID is on the list. See the type
    /// documentation for the rules.
    pub fn matches(&self, identity: &ProcessIdentity, uid: u32) -> bool {
        if identity.exe.is_empty() {
            return false;
        }
        if self.native.contains(&identity.exe) {
            return true;
        }
        if uid != u32::MAX && self.native_pinned.contains(&(identity.exe.clone(), uid)) {
            return true;
        }
        if !APP_PROCESS_EXES.contains(&identity.exe.as_str()) {
            return false;
        }
        if uid != u32::MAX && self.app_uids.contains(&uid) {
            return true;
        }
        !identity.argv0.is_empty() && self.apps.contains(&identity.argv0) && is_system_uid(uid)
    }

    /// The number of entries.
    pub fn len(&self) -> usize {
        self.native
            .len()
            .saturating_add(self.native_pinned.len())
            .saturating_add(self.apps.len())
            .saturating_add(self.app_uids.len())
    }

    /// True when the list is empty.
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

/// What the scan knows about a process name.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ProcessIdentity {
    /// The full executable path from `/proc/<pid>/exe`, or empty when it cannot be read or is
    /// longer than [`MAX_EXE_PATH_LEN`]. It is never cut, so a match is always exact.
    pub exe: String,
    /// The first `cmdline` word, or empty. Any process can set it.
    pub argv0: String,
    /// The `comm` name, or empty. Any process can set it. For display only.
    pub comm: String,
}

/// The longest executable path read for matching, in bytes (`PATH_MAX`).
pub const MAX_EXE_PATH_LEN: usize = 4096;

impl ProcessIdentity {
    /// The name for the event: the executable path, else the first `cmdline` word, else the
    /// `comm` name. At most [`MAX_EXE_LEN`] bytes.
    pub fn display(&self) -> String {
        let name = [&self.exe, &self.argv0, &self.comm]
            .into_iter()
            .find(|n| !n.is_empty())
            .map_or("", String::as_str);
        truncate(name, MAX_EXE_LEN)
    }
}

/// Cuts `text` to at most `max` bytes at a character boundary.
pub fn truncate(text: &str, max: usize) -> String {
    let mut end = text.len().min(max);
    while !text.is_char_boundary(end) {
        end = end.saturating_sub(1);
    }
    text.get(..end).unwrap_or_default().to_owned()
}

/// One process with one kind of modem channel.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Finding {
    /// The process ID.
    pub pid: u32,
    /// The Linux user ID that owns the process.
    pub uid: u32,
    /// The process name for the event.
    pub exe: String,
    /// The channel kind.
    pub kind: ModemClientKind,
}

/// The result of one scan.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ScanReport {
    /// The findings, at most [`MAX_FINDINGS`], ordered by process ID.
    pub findings: Vec<Finding>,
    /// How QRTR sockets were found.
    pub method: ScanMethod,
    /// Processes read.
    pub processes: usize,
    /// Findings, processes or descriptors left out because a limit was reached.
    pub dropped: u64,
    /// Processes skipped because they are on the known-client list.
    pub known_skipped: u64,
    /// Processes whose descriptor directory could not be read, for example because the process
    /// ended during the scan or the reader has no access. When this equals [`Self::processes`]
    /// the scan is blind and an empty list of findings says nothing.
    pub unreadable: usize,
    /// Socket descriptors read, of all families.
    pub sockets: usize,
    /// Processes with a QRTR socket, known clients included. A phone with a modem always has
    /// some, so a value above zero shows that the audit sees the modem clients. Zero with a
    /// non-zero [`Self::sockets`] means that the QRTR check found no socket.
    pub qrtr_holders: usize,
}

impl ScanReport {
    /// True when every process that the scan tried to read had an unreadable descriptor
    /// directory, so the scan could not see any channel.
    pub fn is_blind(&self) -> bool {
        self.processes > 0 && self.unreadable >= self.processes
    }

    /// One line for the bridge log. It has counts and a method name only, no process name.
    pub fn summary(&self) -> String {
        format!(
            "method={} processes={} unreadable={} sockets={} qrtr_holders={} findings={} \
             known_skipped={} dropped={}",
            self.method.name(),
            self.processes,
            self.unreadable,
            self.sockets,
            self.qrtr_holders,
            self.findings.len(),
            self.known_skipped,
            self.dropped,
        )
    }
}

/// What a scan reads.
#[derive(Clone)]
pub struct ScanConfig {
    /// The `/proc` root.
    pub proc_root: PathBuf,
    /// The socket protocol namer.
    pub namer: ProtoNamer,
    /// The process ID of the bridge, which is always allowed.
    pub self_pid: u32,
}

impl std::fmt::Debug for ScanConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ScanConfig")
            .field("proc_root", &self.proc_root)
            .field("self_pid", &self.self_pid)
            .finish_non_exhaustive()
    }
}

impl ScanConfig {
    /// The setup on a phone.
    pub fn device() -> Self {
        Self {
            proc_root: PathBuf::from(DEFAULT_PROC_ROOT),
            namer: Arc::new(sock_proto_name),
            self_pid: std::process::id(),
        }
    }
}

fn read_capped(path: &Path, cap: usize) -> io::Result<Vec<u8>> {
    let file = fs::File::open(path)?;
    let mut bytes = Vec::new();
    file.take(u64::try_from(cap).unwrap_or(u64::MAX))
        .read_to_end(&mut bytes)?;
    Ok(bytes)
}

/// Parses the socket inode of a descriptor link such as `socket:[12345]`.
pub fn socket_inode(link: &str) -> Option<u64> {
    link.strip_prefix("socket:[")?
        .strip_suffix(']')?
        .parse()
        .ok()
}

/// Reads the inode column of a `/proc/net` table. The column is found by its header name
/// (`Inode` or `inode`), so tables with different layouts work. `None` when the file cannot
/// be read or has no inode column.
pub fn table_inodes(text: &str) -> Option<BTreeSet<u64>> {
    let mut lines = text.lines();
    let header = lines.next()?;
    let column = header
        .split_whitespace()
        .position(|h| h.eq_ignore_ascii_case("inode"))?;
    let inodes = lines
        .take(MAX_TABLE_LINES)
        .filter_map(|line| line.split_whitespace().nth(column)?.parse().ok())
        .collect();
    Some(inodes)
}

/// The inodes of UNIX sockets whose path names the DIAG router, from `/proc/net/unix`.
pub fn diag_unix_inodes(text: &str) -> BTreeSet<u64> {
    let mut lines = text.lines();
    let Some(header) = lines.next() else {
        return BTreeSet::new();
    };
    let Some(column) = header
        .split_whitespace()
        .position(|h| h.eq_ignore_ascii_case("inode"))
    else {
        return BTreeSet::new();
    };
    lines
        .take(MAX_TABLE_LINES)
        .filter_map(|line| {
            let fields: Vec<&str> = line.split_whitespace().collect();
            let inode = fields.get(column)?.parse().ok()?;
            let path = fields.get(column.saturating_add(1))?;
            path.contains("diag").then_some(inode)
        })
        .collect()
}

/// The device node kind of a descriptor link target.
pub fn node_kind(link: &str) -> Option<ModemClientKind> {
    if link == DIAG_NODE {
        return Some(ModemClientKind::DiagRouter);
    }
    QMI_NODE_PREFIXES
        .iter()
        .any(|p| link.starts_with(p))
        .then_some(ModemClientKind::QmiNode)
}

/// A socket descriptor seen in pass one.
struct SocketFd {
    pid: u32,
    fd_path: PathBuf,
    inode: u64,
}

fn kind_order(kind: ModemClientKind) -> u8 {
    match kind {
        ModemClientKind::Qrtr => 1,
        ModemClientKind::DiagRouter => 2,
        ModemClientKind::QmiNode => 3,
        _ => 0,
    }
}

/// Runs one scan.
pub fn scan(config: &ScanConfig, known: &KnownClients) -> ScanReport {
    let mut report = ScanReport::default();
    let root = &config.proc_root;
    let read_text = |name: &str| {
        read_capped(&root.join("net").join(name), MAX_TEXT_LEN)
            .ok()
            .map(|b| String::from_utf8_lossy(&b).into_owned())
    };
    let qrtr_inodes = read_text("qrtr").and_then(|t| table_inodes(&t));
    let unix_text = read_text("unix").unwrap_or_default();
    let diag_inodes = diag_unix_inodes(&unix_text);

    // Pass one: every process and its descriptors.
    let mut kinds: BTreeMap<u32, BTreeSet<u8>> = BTreeMap::new();
    let mut sockets: Vec<SocketFd> = Vec::new();
    let mut fd_budget = MAX_FDS_PER_SCAN;
    let mut pids: Vec<u32> = match fs::read_dir(root) {
        Ok(entries) => entries
            .filter_map(Result::ok)
            .filter_map(|e| e.file_name().to_str()?.parse().ok())
            .collect(),
        Err(_) => Vec::new(),
    };
    pids.sort_unstable();
    if pids.len() > MAX_PROCESSES {
        let extra = pids.len().saturating_sub(MAX_PROCESSES);
        report.dropped = report
            .dropped
            .saturating_add(u64::try_from(extra).unwrap_or(u64::MAX));
        pids.truncate(MAX_PROCESSES);
    }
    for &pid in &pids {
        if pid == config.self_pid {
            continue;
        }
        report.processes = report.processes.saturating_add(1);
        let fd_dir = root.join(pid.to_string()).join("fd");
        let Ok(entries) = fs::read_dir(&fd_dir) else {
            report.unreadable = report.unreadable.saturating_add(1);
            continue;
        };
        for (index, entry) in entries.filter_map(Result::ok).enumerate() {
            if index >= MAX_FDS_PER_PROCESS || fd_budget == 0 {
                report.dropped = report.dropped.saturating_add(1);
                break;
            }
            fd_budget = fd_budget.saturating_sub(1);
            let fd_path = entry.path();
            let Ok(target) = fs::read_link(&fd_path) else {
                continue;
            };
            let target = target.to_string_lossy();
            if let Some(kind) = node_kind(&target) {
                kinds.entry(pid).or_default().insert(kind_order(kind));
            } else if let Some(inode) = socket_inode(&target) {
                if diag_inodes.contains(&inode) {
                    let order = kind_order(ModemClientKind::DiagRouter);
                    kinds.entry(pid).or_default().insert(order);
                }
                sockets.push(SocketFd {
                    pid,
                    fd_path,
                    inode,
                });
            }
        }
    }

    report.sockets = sockets.len();

    // Pass two: which sockets are QRTR sockets.
    let qrtr_order = kind_order(ModemClientKind::Qrtr);
    let unknown_order = kind_order(ModemClientKind::Unknown);
    if let Some(qrtr) = qrtr_inodes {
        report.method = ScanMethod::ProcNetQrtr;
        for socket in sockets.iter().filter(|s| qrtr.contains(&s.inode)) {
            kinds.entry(socket.pid).or_default().insert(qrtr_order);
        }
    } else if !sockets.is_empty() {
        let names: Vec<Option<String>> =
            sockets.iter().map(|s| (config.namer)(&s.fd_path)).collect();
        if names.iter().any(Option::is_some) {
            report.method = ScanMethod::SockProtoName;
            for (socket, name) in sockets.iter().zip(&names) {
                if name.as_deref() == Some("QIPCRTR") {
                    kinds.entry(socket.pid).or_default().insert(qrtr_order);
                }
            }
        } else {
            report.method = ScanMethod::UnlistedInode;
            let mut listed: BTreeSet<u64> = BTreeSet::new();
            for table in NET_TABLES {
                if let Some(inodes) = read_text(table).and_then(|t| table_inodes(&t)) {
                    listed.extend(inodes);
                }
            }
            for socket in sockets.iter().filter(|s| !listed.contains(&s.inode)) {
                kinds.entry(socket.pid).or_default().insert(unknown_order);
            }
        }
    }

    report.qrtr_holders = kinds
        .values()
        .filter(|orders| orders.contains(&qrtr_order))
        .count();

    // Findings for the processes that are not known clients.
    for (pid, orders) in kinds {
        let pid_dir = root.join(pid.to_string());
        let identity = identity(&pid_dir);
        let uid = fs::metadata(&pid_dir).map_or(u32::MAX, |m| m.uid());
        if known.matches(&identity, uid) {
            report.known_skipped = report.known_skipped.saturating_add(1);
            continue;
        }
        let exe = identity.display();
        for order in orders {
            if report.findings.len() >= MAX_FINDINGS {
                report.dropped = report.dropped.saturating_add(1);
                continue;
            }
            report.findings.push(Finding {
                pid,
                uid,
                exe: exe.clone(),
                kind: kind_from_order(order),
            });
        }
    }
    report
}

fn kind_from_order(order: u8) -> ModemClientKind {
    match order {
        1 => ModemClientKind::Qrtr,
        2 => ModemClientKind::DiagRouter,
        3 => ModemClientKind::QmiNode,
        _ => ModemClientKind::Unknown,
    }
}

/// Reads the name forms of a process. Parts that cannot be read stay empty.
pub fn identity(pid_dir: &Path) -> ProcessIdentity {
    // The full path, never cut: a cut path could equal a known entry by chance.
    let exe = fs::read_link(pid_dir.join("exe"))
        .ok()
        .and_then(|p| p.to_str().map(str::to_owned))
        .filter(|p| p.len() <= MAX_EXE_PATH_LEN)
        .unwrap_or_default();
    let argv0 = read_capped(&pid_dir.join("cmdline"), MAX_NAME_FILE_LEN)
        .map(|b| {
            // Not cut to the display length, so the app check compares the whole word.
            let first = b.split(|c| *c == 0).next().unwrap_or_default();
            String::from_utf8_lossy(first).into_owned()
        })
        .unwrap_or_default();
    let comm = read_capped(&pid_dir.join("comm"), MAX_NAME_FILE_LEN)
        .map(|b| truncate(String::from_utf8_lossy(&b).trim(), MAX_EXE_LEN))
        .unwrap_or_default();
    ProcessIdentity { exe, argv0, comm }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn socket_links_parse() {
        assert_eq!(socket_inode("socket:[12345]"), Some(12345));
        assert_eq!(socket_inode("socket:[]"), None);
        assert_eq!(socket_inode("socket:[12a]"), None);
        assert_eq!(socket_inode("pipe:[1]"), None);
        assert_eq!(socket_inode("socket:[99999999999999999999999]"), None);
    }

    #[test]
    fn inode_column_is_found_by_header() {
        let unix = "Num       RefCount Protocol Flags    Type St Inode Path\n\
                    0000: 00000002 00000000 00010000 0001 01 101 @diag\n\
                    0000: 00000002 00000000 00000000 0001 03 102\n\
                    0000: 00000002 00000000 00000000 0001 03 103 /dev/socket/rild\n";
        assert_eq!(table_inodes(unix), Some([101, 102, 103].into()));
        assert_eq!(diag_unix_inodes(unix), [101].into());
        assert_eq!(table_inodes("no header columns\n1 2 3\n"), None);
        assert_eq!(table_inodes(""), None);
        assert!(diag_unix_inodes("").is_empty());
    }

    #[test]
    fn node_kinds() {
        assert_eq!(node_kind("/dev/diag"), Some(ModemClientKind::DiagRouter));
        assert_eq!(node_kind("/dev/qcqmi0"), Some(ModemClientKind::QmiNode));
        assert_eq!(node_kind("/dev/smdcntl8"), Some(ModemClientKind::QmiNode));
        assert_eq!(node_kind("/dev/diagx"), None);
        assert_eq!(node_kind("/dev/null"), None);
    }

    #[test]
    fn native_clients_match_only_the_full_executable_path() {
        let id = ProcessIdentity {
            exe: "/vendor/bin/qrtr-ns".into(),
            argv0: "/vendor/bin/qrtr-ns".into(),
            comm: "qrtr-ns".into(),
        };
        assert!(KnownClients::new(["/vendor/bin/qrtr-ns"]).matches(&id, 0));
        assert!(KnownClients::new(["  /vendor/bin/qrtr-ns  "]).matches(&id, 12_345));
        // A file name, a comm name or a part of the path is not enough.
        assert!(!KnownClients::new(["qrtr-ns"]).matches(&id, 1000));
        assert!(!KnownClients::new(["/vendor/bin/qrtr"]).matches(&id, 1000));
        assert!(!KnownClients::new(["/vendor/bin"]).matches(&id, 1000));
        // The same name at another path does not match.
        let copy = ProcessIdentity {
            exe: "/data/local/tmp/qrtr-ns".into(),
            argv0: "/vendor/bin/qrtr-ns".into(),
            comm: "qrtr-ns".into(),
        };
        assert!(!KnownClients::new(["/vendor/bin/qrtr-ns"]).matches(&copy, 1000));
        // A deleted binary has a changed link and does not match.
        let deleted = ProcessIdentity {
            exe: "/vendor/bin/qrtr-ns (deleted)".into(),
            ..id.clone()
        };
        assert!(!KnownClients::new(["/vendor/bin/qrtr-ns"]).matches(&deleted, 1000));
        // An empty list, empty entries and an unreadable executable never match.
        assert!(!KnownClients::new(["", "  "]).matches(&ProcessIdentity::default(), 1000));
        assert!(KnownClients::new(["", "  ", "a/b c", "x\0y"]).is_empty());
        let no_exe = ProcessIdentity {
            exe: String::new(),
            ..id.clone()
        };
        assert!(!KnownClients::new(["/vendor/bin/qrtr-ns", "qrtr-ns"]).matches(&no_exe, 1000));
        assert_eq!(id.display(), "/vendor/bin/qrtr-ns");
        let comm_only = ProcessIdentity {
            comm: "kworker".into(),
            ..ProcessIdentity::default()
        };
        assert_eq!(comm_only.display(), "kworker");
    }

    #[test]
    fn app_clients_need_app_process_the_process_name_and_a_system_uid() {
        let known = KnownClients::new(["com.android.phone"]);
        let phone = ProcessIdentity {
            exe: "/system/bin/app_process64".into(),
            argv0: "com.android.phone".into(),
            comm: "m.android.phone".into(),
        };
        // System and radio, also in a second user profile.
        assert!(known.matches(&phone, 1000));
        assert!(known.matches(&phone, 1001));
        assert!(known.matches(&phone, 1_001_001));
        // App UIDs, the shell UID and an unknown UID never match.
        assert!(!known.matches(&phone, 10_123));
        assert!(!known.matches(&phone, 1_010_123));
        assert!(!known.matches(&phone, 2000));
        assert!(!known.matches(&phone, u32::MAX));
        // Another executable with the same process name does not match.
        let fake_host = ProcessIdentity {
            exe: "/data/local/tmp/app_process64".into(),
            ..phone.clone()
        };
        assert!(!known.matches(&fake_host, 1001));
        // Another process name, or a sub-process, does not match.
        let other = ProcessIdentity {
            argv0: "com.android.phone:remote".into(),
            ..phone.clone()
        };
        assert!(!known.matches(&other, 1001));
        let no_name = ProcessIdentity {
            argv0: String::new(),
            ..phone.clone()
        };
        assert!(!known.matches(&no_name, 1001));
        // The comm name alone is not enough.
        assert!(!KnownClients::new(["m.android.phone"]).matches(&phone, 1001));
        // A native entry never matches an app by its process name.
        assert!(!KnownClients::new(["/com.android.phone"]).matches(&phone, 1001));
    }

    #[test]
    fn pinned_entries_need_the_uid() {
        let daemon = ProcessIdentity {
            exe: "/vendor/bin/cnd".into(),
            argv0: "cnd".into(),
            comm: "cnd".into(),
        };
        let known = KnownClients::default().with_native_uid("/vendor/bin/cnd", 1000);
        assert!(known.matches(&daemon, 1000));
        assert!(!known.matches(&daemon, 1001));
        assert!(!known.matches(&daemon, u32::MAX));
        // A relative path is not a native entry.
        assert!(
            KnownClients::default()
                .with_native_uid("cnd", 1000)
                .is_empty()
        );

        let app = ProcessIdentity {
            exe: "/system/bin/app_process64".into(),
            argv0: ".cacertservice".into(),
            comm: ".cacertservice".into(),
        };
        let apps = KnownClients::default().with_app_uid(2918);
        assert!(apps.matches(&app, 2918));
        assert!(!apps.matches(&app, 2919));
        // The app UID entry never matches a native binary with that UID.
        assert!(!apps.matches(&daemon, 2918));
        // The shell UID never gets an app UID entry.
        assert!(KnownClients::default().with_app_uid(2000).is_empty());
        assert!(KnownClients::default().with_app_uid(u32::MAX).is_empty());
    }

    #[test]
    fn system_uids() {
        assert!(is_system_uid(0));
        assert!(is_system_uid(1000));
        assert!(is_system_uid(9999));
        assert!(is_system_uid(101_000));
        assert!(!is_system_uid(2000));
        assert!(!is_system_uid(102_000));
        assert!(!is_system_uid(10_000));
        assert!(!is_system_uid(110_000));
        assert!(!is_system_uid(u32::MAX));
    }

    #[test]
    fn the_list_is_bounded() {
        let entries: Vec<String> = (0..MAX_KNOWN_CLIENTS.saturating_add(10))
            .map(|i| format!("/vendor/bin/client{i}"))
            .collect();
        assert_eq!(KnownClients::new(&entries).len(), MAX_KNOWN_CLIENTS);
    }

    #[test]
    fn truncation_keeps_char_boundaries() {
        assert_eq!(truncate("abcdef", 3), "abc");
        assert_eq!(truncate("aé", 2), "a");
        assert_eq!(truncate("", 5), "");
    }

    #[test]
    fn method_codes_round_trip() {
        for method in [
            ScanMethod::None,
            ScanMethod::ProcNetQrtr,
            ScanMethod::SockProtoName,
            ScanMethod::UnlistedInode,
        ] {
            assert_eq!(ScanMethod::from_code(method as u8), method);
        }
        assert_eq!(ScanMethod::from_code(200), ScanMethod::None);
    }
}
