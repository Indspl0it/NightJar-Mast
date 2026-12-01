//! Shared helpers of the executor tests: a signed test profile, a fake modem file system, a
//! fake NAS service and a test environment. Nothing here talks to a real modem.

// Each test file uses a different part of this module.
#![allow(dead_code)]

use std::cell::Cell;
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nj_efs2::{Efs2Port, PortError};
use nj_profile::ActiveProfile;
use nj_profile::parse::parse_verified;
use nj_proto::v1::WriteRequest;
use nj_proto::v1::write_request::{ExpectPrev, QmiMessage, Target};
use nj_qmi::QmiService;
use nj_writer::efs2::ExecEnv;
use nj_writer::gate::GateContext;
use nj_writer::gate::qmi::{SYS_SEL_PREF_CHANGE_DURATION_TLV, SYS_SEL_PREF_MODE_PREF_TLV};
use nj_writer::log::{JOURNAL_DIR, LOG_FILE};
use nj_writer::qmi::{NasFailure, NasPort, SET_SYS_SEL_PREF};
use serde_json::{Value, json};

pub type TestResult = Result<(), Box<dyn std::error::Error>>;

/// The lab test item of the reference tool.
pub const TEST_PATH: &str = "/nv/item_files/nightjar_test";
/// A one-byte flag.
pub const FLAG_PATH: &str = "/nv/item_files/test/feature_flag";
/// A large raw item, for writes in several pieces.
pub const BIG_PATH: &str = "/nv/item_files/test/big";
/// A path that is not on the allow-list.
pub const UNLISTED_PATH: &str = "/nv/item_files/test/unlisted";
/// The IMEI item, which no write may change.
pub const BANNED_PATH: &str = "/nv/num/550";

fn nv(path: &str, encoding: &str, max: u32) -> Value {
    json!({
        "path": path,
        "encoding": encoding,
        "max_bytes": max,
        "writable": true,
        "applies": "live",
        "revert": "restore_prev"
    })
}

/// A synthetic signed profile with writes enabled.
pub fn profile() -> Result<ActiveProfile, serde_json::Error> {
    let json = json!({
        "schemaVersion": 1,
        "profile": "test-phone",
        "version": 1,
        "transports": { "diag": "qrtr" },
        "qrtr_services": {},
        "qdb": {
            "source": "modem_partition",
            "path": "image/test/qdsp6m.qdb",
            "f3_map": "test-modem-1.0",
            "qdbs": [{
                "guid": "01010101010101010101010101010101",
                "sha256": "1111111111111111111111111111111111111111111111111111111111111111"
            }]
        },
        "mask_sets": {
            "minimal": { "ssids": [{ "ssid": 3000 }] },
            "standard": { "ssids": [{ "ssid": 3000 }] },
            "research": { "ssids": [{ "ssid": 3000 }] }
        },
        "nv_allowlist": [
            nv(TEST_PATH, "raw", 8),
            nv(FLAG_PATH, "u8_bool", 1),
            nv(BIG_PATH, "raw", 2048)
        ],
        "backup_partitions": ["modemst1"]
    });
    Ok(parse_verified(&serde_json::to_vec(&json)?))
}

/// A gate context with research mode off.
pub fn ctx(profile: &ActiveProfile) -> GateContext<'_> {
    GateContext {
        profile,
        research_on: false,
    }
}

/// A gate context with research mode on.
pub fn research_ctx(profile: &ActiveProfile) -> GateContext<'_> {
    GateContext {
        profile,
        research_on: true,
    }
}

/// The test environment: a clock.
pub struct Env {
    pub now: Cell<u64>,
}

impl Env {
    pub fn normal() -> Self {
        Self {
            now: Cell::new(1_000),
        }
    }
}

impl ExecEnv for Env {
    fn now_ns(&self) -> u64 {
        let now = self.now.get();
        self.now.set(now.saturating_add(1));
        now
    }
}

/// An EFS2 write request with an exact expected previous value.
pub fn efs_write(path: &str, value: &[u8], prev: Option<&[u8]>) -> WriteRequest {
    WriteRequest {
        txn_id: 7,
        action_id: String::from("test_action"),
        target: Some(Target::EfsPath(path.to_owned())),
        bytes: value.to_vec(),
        unlink: false,
        expect_prev: Some(match prev {
            Some(bytes) => ExpectPrev::PrevBytes(bytes.to_vec()),
            None => ExpectPrev::Absent(true),
        }),
        request_id: 42,
    }
}

/// A NAS `SetSysSelPref` request.
pub fn sys_sel_pref(mode: u16, duration: u8, prev: u16) -> WriteRequest {
    WriteRequest {
        target: Some(Target::QmiMsg(QmiMessage {
            service: Some(QmiService::Nas.id()),
            msg_id: Some(u32::from(SET_SYS_SEL_PREF)),
        })),
        bytes: sys_sel_pref_area(mode, duration),
        expect_prev: Some(ExpectPrev::PrevBytes(prev.to_le_bytes().to_vec())),
        ..efs_write("/unused", &[], None)
    }
}

/// A `SetSysSelPref` TLV area.
pub fn sys_sel_pref_area(mode: u16, duration: u8) -> Vec<u8> {
    let mut area = vec![SYS_SEL_PREF_MODE_PREF_TLV, 2, 0];
    area.extend_from_slice(&mode.to_le_bytes());
    area.extend_from_slice(&[SYS_SEL_PREF_CHANGE_DURATION_TLV, 1, 0, duration]);
    area
}

/// A fresh, empty state directory for one test.
pub fn temp_state_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR"))
        .join(format!("nj-writer-exec-{tag}-{}-{n}", std::process::id()));
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

/// The mutation log file inside a state directory.
pub fn log_file(state_dir: &Path) -> PathBuf {
    state_dir.join(JOURNAL_DIR).join(LOG_FILE)
}

/// One node of the fake modem file system.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Node {
    Dir,
    File(Vec<u8>),
    Link,
}

/// How the fake answers WRITE requests.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WriteFault {
    /// Write the data.
    None,
    /// Store the data with every bit flipped, and report success.
    Corrupt,
    /// Store nothing and answer errno 28 (no space).
    Errno,
}

/// A fake modem file system that answers EFS2 requests, read and write.
#[derive(Debug, Default)]
pub struct FakeModem {
    pub nodes: Vec<(String, Node)>,
    /// Every request, in order.
    pub requests: Vec<Vec<u8>>,
    /// The fault of the next WRITE requests, one per request. Empty means no fault.
    pub write_faults: Vec<WriteFault>,
    /// After this many WRITE requests, every request fails with a timeout.
    pub dead_after_writes: Option<usize>,
    /// The mutation log file. At each write-mode OPEN or UNLINK, the fake records whether the
    /// log holds a `pending` line, to prove the line is on disk before the change.
    pub log_path: Option<PathBuf>,
    /// One entry per write-mode OPEN or UNLINK: true when a pending line was on disk.
    pub pending_before_change: Vec<bool>,
    /// The flags and mode of every write-mode OPEN.
    pub write_opens: Vec<(u32, u32)>,
    writes: usize,
    next_fd: i32,
    next_dirp: u32,
    fds: HashMap<i32, String>,
    dirs: HashMap<u32, String>,
}

impl FakeModem {
    /// An empty file system with `/nv`, `/nv/item_files` and the test directories.
    pub fn new() -> Self {
        let mut fake = Self {
            next_fd: 3,
            next_dirp: 7,
            ..Self::default()
        };
        fake.add("/nv", Node::Dir);
        fake.add("/nv/item_files", Node::Dir);
        fake.add("/nv/item_files/test", Node::Dir);
        fake.add("/nv/item_files/rfnv", Node::Dir);
        fake
    }

    pub fn add(&mut self, path: &str, node: Node) {
        if let Some(slot) = self.nodes.iter_mut().find(|(p, _)| p == path) {
            slot.1 = node;
        } else {
            self.nodes.push((path.to_owned(), node));
        }
    }

    pub fn file(&self, path: &str) -> Option<Vec<u8>> {
        match self.node(path) {
            Some(Node::File(bytes)) => Some(bytes.clone()),
            _ => None,
        }
    }

    pub fn exists(&self, path: &str) -> bool {
        self.node(path).is_some()
    }

    /// The opcodes of the requests, in order.
    pub fn opcodes(&self) -> Vec<u16> {
        self.requests
            .iter()
            .filter_map(|r| r.get(2..4).and_then(|b| <[u8; 2]>::try_from(b).ok()))
            .map(u16::from_le_bytes)
            .collect()
    }

    /// The number of requests that change the file system: write-mode OPEN, WRITE and UNLINK.
    pub fn changes(&self) -> usize {
        let writes_and_unlinks = self
            .opcodes()
            .iter()
            .filter(|op| **op == 0x05 || **op == 0x08)
            .count();
        self.write_opens.len().saturating_add(writes_and_unlinks)
    }

    fn node(&self, path: &str) -> Option<&Node> {
        self.nodes.iter().find(|(p, _)| p == path).map(|(_, n)| n)
    }

    fn remove(&mut self, path: &str) -> bool {
        let before = self.nodes.len();
        self.nodes.retain(|(p, _)| p != path);
        self.nodes.len() != before
    }

    fn parent_is_dir(&self, path: &str) -> bool {
        match path.rsplit_once('/') {
            Some(("", _)) => true,
            Some((parent, _)) => matches!(self.node(parent), Some(Node::Dir)),
            None => false,
        }
    }

    fn children(&self, dir: &str) -> Vec<(String, Node)> {
        self.nodes
            .iter()
            .filter_map(|(path, node)| {
                let (parent, name) = path.rsplit_once('/')?;
                let parent = if parent.is_empty() { "/" } else { parent };
                (parent == dir).then(|| (name.to_owned(), node.clone()))
            })
            .collect()
    }

    fn note_pending(&mut self) {
        let pending = self
            .log_path
            .as_ref()
            .and_then(|p| fs::read_to_string(p).ok())
            .is_some_and(|text| text.contains("\"pending\""));
        self.pending_before_change.push(pending);
    }

    fn answer(&mut self, request: &[u8]) -> Vec<u8> {
        let Some((head, payload)) = request.split_first_chunk::<4>() else {
            return vec![0x13];
        };
        let [subsys_cmd, subsys_fs, lo, hi] = *head;
        if subsys_cmd != 0x4B || subsys_fs != 0x13 {
            return vec![0x13];
        }
        let opcode = u16::from_le_bytes([lo, hi]);
        let mut out = head.to_vec();
        match opcode {
            0x00 => out.extend_from_slice(payload),
            0x02 => {
                let flags = u32_at(payload, 0);
                let mode = u32_at(payload, 4);
                let path = c_string(payload.get(8..).unwrap_or_default());
                if flags == 0 {
                    match self.node(&path) {
                        Some(Node::File(_)) => self.open_fd(&mut out, path),
                        _ => {
                            push_i32(&mut out, -1);
                            push_u32(&mut out, 2);
                        }
                    }
                } else {
                    self.write_opens.push((flags, mode));
                    self.note_pending();
                    if self.parent_is_dir(&path) && !matches!(self.node(&path), Some(Node::Dir)) {
                        // O_TRUNC: the file is empty after the open.
                        self.add(&path, Node::File(Vec::new()));
                        self.open_fd(&mut out, path);
                    } else {
                        push_i32(&mut out, -1);
                        push_u32(&mut out, 2);
                    }
                }
            }
            0x03 => {
                let fd = i32_at(payload, 0);
                push_u32(&mut out, if self.fds.remove(&fd).is_some() { 0 } else { 9 });
            }
            0x04 => self.read(&mut out, payload),
            0x05 => self.write(&mut out, payload),
            0x08 => {
                self.note_pending();
                let path = c_string(payload);
                let errno = if matches!(self.node(&path), Some(Node::File(_))) && self.remove(&path)
                {
                    0
                } else {
                    2
                };
                push_u32(&mut out, errno);
            }
            0x0B => {
                let path = c_string(payload);
                if path == "/" || matches!(self.node(&path), Some(Node::Dir)) {
                    let dirp = self.next_dirp;
                    self.next_dirp = self.next_dirp.saturating_add(1);
                    self.dirs.insert(dirp, path);
                    push_u32(&mut out, dirp);
                    push_u32(&mut out, 0);
                } else {
                    push_u32(&mut out, 0);
                    push_u32(&mut out, 2);
                }
            }
            0x0C => {
                let dirp = u32_at(payload, 0);
                let seq = u32_at(payload, 4);
                let children = self
                    .dirs
                    .get(&dirp)
                    .cloned()
                    .map(|dir| self.children(&dir))
                    .unwrap_or_default();
                let index = usize::try_from(seq.saturating_sub(1)).unwrap_or(usize::MAX);
                let (name, code, size) = match children.get(index) {
                    Some((name, node)) => {
                        let (code, size) = match node {
                            Node::Dir => (1, 0),
                            Node::File(data) => (0, u32::try_from(data.len()).unwrap_or(0)),
                            Node::Link => (2, 0),
                        };
                        (name.as_bytes().to_vec(), code, size)
                    }
                    None => (Vec::new(), 0, 0),
                };
                for value in [dirp, seq, 0, code, 0o100644, size, 0, 0, 0] {
                    push_u32(&mut out, value);
                }
                out.extend_from_slice(&name);
                out.push(0);
            }
            0x0D => {
                let dirp = u32_at(payload, 0);
                push_u32(
                    &mut out,
                    if self.dirs.remove(&dirp).is_some() {
                        0
                    } else {
                        9
                    },
                );
            }
            0x0F => {
                let path = c_string(payload);
                match self.node(&path).cloned() {
                    Some(node) => {
                        let (mode, size) = match node {
                            Node::Dir => (0o40755, 0),
                            Node::File(data) => (0o100644, u32::try_from(data.len()).unwrap_or(0)),
                            Node::Link => (0o120777, 0),
                        };
                        push_u32(&mut out, 0);
                        push_u32(&mut out, mode);
                        push_u32(&mut out, size);
                        push_u32(&mut out, 1);
                        out.extend_from_slice(&[0; 12]);
                    }
                    None => {
                        push_u32(&mut out, 2);
                        out.extend_from_slice(&[0; 24]);
                    }
                }
            }
            _ => return vec![0x13],
        }
        out
    }

    fn open_fd(&mut self, out: &mut Vec<u8>, path: String) {
        let fd = self.next_fd;
        self.next_fd = self.next_fd.saturating_add(1);
        self.fds.insert(fd, path);
        push_i32(out, fd);
        push_u32(out, 0);
    }

    fn read(&mut self, out: &mut Vec<u8>, payload: &[u8]) {
        let fd = i32_at(payload, 0);
        let nbytes = usize::try_from(u32_at(payload, 4)).unwrap_or(usize::MAX);
        let offset = u32_at(payload, 8);
        let data = self.fds.get(&fd).and_then(|p| self.file(p));
        match data {
            Some(data) => {
                let start = usize::try_from(offset).unwrap_or(usize::MAX);
                let rest = data.get(start..).unwrap_or_default();
                let chunk = rest.get(..nbytes).unwrap_or(rest);
                push_i32(out, fd);
                push_u32(out, offset);
                push_u32(out, u32::try_from(chunk.len()).unwrap_or(0));
                push_u32(out, 0);
                out.extend_from_slice(chunk);
            }
            None => {
                push_i32(out, fd);
                push_u32(out, 0);
                push_u32(out, 0);
                push_u32(out, 9);
            }
        }
    }

    fn write(&mut self, out: &mut Vec<u8>, payload: &[u8]) {
        let fd = i32_at(payload, 0);
        let offset = u32_at(payload, 4);
        let data = payload.get(8..).unwrap_or_default();
        let fault = if self.write_faults.is_empty() {
            WriteFault::None
        } else {
            self.write_faults.remove(0)
        };
        self.writes = self.writes.saturating_add(1);
        push_i32(out, fd);
        push_u32(out, offset);
        let Some(path) = self.fds.get(&fd).cloned() else {
            push_u32(out, 0);
            push_u32(out, 9);
            return;
        };
        if fault == WriteFault::Errno {
            push_u32(out, 0);
            push_u32(out, 28);
            return;
        }
        let stored: Vec<u8> = match fault {
            WriteFault::Corrupt => data.iter().map(|b| !b).collect(),
            _ => data.to_vec(),
        };
        let mut file = self.file(&path).unwrap_or_default();
        let start = usize::try_from(offset).unwrap_or(usize::MAX);
        if file.len() < start {
            file.resize(start, 0);
        }
        file.truncate(start);
        file.extend_from_slice(&stored);
        self.add(&path, Node::File(file));
        push_u32(out, u32::try_from(data.len()).unwrap_or(0));
        push_u32(out, 0);
    }
}

impl Efs2Port for FakeModem {
    fn request(&mut self, request: &[u8]) -> Result<Vec<u8>, PortError> {
        if self
            .dead_after_writes
            .is_some_and(|limit| self.writes >= limit)
        {
            self.requests.push(request.to_vec());
            return Err(PortError::Timeout);
        }
        self.requests.push(request.to_vec());
        Ok(self.answer(request))
    }
}

fn push_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn push_i32(out: &mut Vec<u8>, value: i32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn u32_at(payload: &[u8], at: usize) -> u32 {
    payload
        .get(at..at.saturating_add(4))
        .and_then(|b| <[u8; 4]>::try_from(b).ok())
        .map_or(0, u32::from_le_bytes)
}

fn i32_at(payload: &[u8], at: usize) -> i32 {
    payload
        .get(at..at.saturating_add(4))
        .and_then(|b| <[u8; 4]>::try_from(b).ok())
        .map_or(-1, i32::from_le_bytes)
}

fn c_string(bytes: &[u8]) -> String {
    let end = bytes.iter().position(|b| *b == 0).unwrap_or(bytes.len());
    String::from_utf8_lossy(bytes.get(..end).unwrap_or_default()).into_owned()
}

/// How the fake NAS service answers `SetSysSelPref`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SetFault {
    /// Take the new mode preference.
    None,
    /// Answer success but keep the old mode preference.
    Ignore,
    /// Answer success but store this other mode preference.
    StoreOther(u16),
    /// Refuse the request.
    Refuse,
}

/// A fake NAS service with one mode preference.
#[derive(Debug)]
pub struct FakeNas {
    /// The current mode preference. `None` means the response has no mode preference TLV.
    pub mode: Option<u16>,
    /// Every `SetSysSelPref` TLV area, in order.
    pub sets: Vec<Vec<u8>>,
    /// The fault of the next set requests, one per request. Empty means no fault.
    pub set_faults: Vec<SetFault>,
    /// Number of `GetSysSelPref` requests.
    pub reads: usize,
}

impl FakeNas {
    pub fn with_mode(mode: u16) -> Self {
        Self {
            mode: Some(mode),
            sets: Vec::new(),
            set_faults: Vec::new(),
            reads: 0,
        }
    }
}

impl NasPort for FakeNas {
    fn read_mode_pref(&mut self) -> Result<Option<u16>, NasFailure> {
        self.reads = self.reads.saturating_add(1);
        Ok(self.mode)
    }

    fn set_sys_sel_pref(&mut self, area: &[u8]) -> Result<(), NasFailure> {
        self.sets.push(area.to_vec());
        let fault = if self.set_faults.is_empty() {
            SetFault::None
        } else {
            self.set_faults.remove(0)
        };
        match fault {
            SetFault::Refuse => Err(NasFailure("refused by the fake")),
            SetFault::Ignore => Ok(()),
            SetFault::StoreOther(mode) => {
                self.mode = Some(mode);
                Ok(())
            }
            SetFault::None => {
                let mode = area
                    .get(3..5)
                    .and_then(|b| <[u8; 2]>::try_from(b).ok())
                    .map(u16::from_le_bytes);
                self.mode = mode;
                Ok(())
            }
        }
    }
}
