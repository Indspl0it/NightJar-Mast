//! An in-memory modem file system that answers EFS2 requests, and test helpers.

// Each test file uses a different part of this module.
#![allow(dead_code)]

use std::collections::{HashMap, VecDeque};

use nj_efs2::wire::{self, Op};
use nj_efs2::{Efs2Port, PortError};

/// Decodes a hex string. `None` for an odd length or a bad digit.
pub fn hex(text: &str) -> Option<Vec<u8>> {
    let (pairs, rest) = text.as_bytes().as_chunks::<2>();
    if !rest.is_empty() {
        return None;
    }
    pairs
        .iter()
        .map(|pair| {
            let digits = std::str::from_utf8(pair).ok()?;
            u8::from_str_radix(digits, 16).ok()
        })
        .collect()
}

/// A node of the fake file system.
#[derive(Debug, Clone)]
pub enum Node {
    Dir,
    File(Vec<u8>),
    Immovable(Vec<u8>),
    Link,
    /// An entry with a type code the client does not know.
    Odd(u32),
    /// An entry whose name the modem sends as these raw bytes.
    RawName(Vec<u8>),
}

impl Node {
    fn type_code(&self) -> u32 {
        match self {
            Node::Dir => 1,
            Node::File(_) | Node::RawName(_) => 0,
            Node::Immovable(_) => 3,
            Node::Link => 2,
            Node::Odd(code) => *code,
        }
    }

    fn size(&self) -> u32 {
        match self {
            Node::File(data) | Node::Immovable(data) => {
                u32::try_from(data.len()).unwrap_or(u32::MAX)
            }
            _ => 0,
        }
    }
}

/// The node that `.` and `..` report.
static DIR: Node = Node::Dir;

/// What the fake does with one request.
#[derive(Debug)]
pub enum Action {
    /// Answer from the file system.
    Normal,
    /// Return this port error.
    Fail(PortError),
    /// Return these raw reply bytes.
    Raw(Vec<u8>),
}

/// The fake modem.
#[derive(Debug, Default)]
pub struct FakeModem {
    /// Paths in insertion order. A listing returns children in this order.
    pub nodes: Vec<(String, Node)>,
    /// Every request the port got.
    pub requests: Vec<Vec<u8>>,
    /// Actions for the next requests, in order. Empty means `Action::Normal`.
    pub script: VecDeque<Action>,
    /// Wrap every normal reply in the outer header and a non-HDLC packet.
    pub wrap: bool,
    /// List `.` and `..` before the children.
    pub dots: bool,
    /// Requests that came before HELLO in a session.
    pub without_session: u32,
    /// Requests that are not read-only (must stay 0).
    pub not_read_only: u32,
    session: bool,
    next_fd: i32,
    next_dirp: u32,
    fds: HashMap<i32, String>,
    dirs: HashMap<u32, String>,
}

/// The item that the reference device reads as `00`.
pub const UE_USAGE: &str = "/nv/item_files/modem/mmode/ue_usage_setting";
/// The directory that the reference device lists.
pub const NAS: &str = "/nv/item_files/modem/nas";

impl FakeModem {
    /// An empty file system with the fixed parent directories.
    pub fn new() -> Self {
        let mut fake = Self {
            next_fd: 3,
            next_dirp: 7,
            ..Self::default()
        };
        fake.add("/nv", Node::Dir);
        fake.add("/nv/item_files", Node::Dir);
        fake
    }

    /// The reference device layout from the acceptance criteria.
    pub fn reference() -> Self {
        let mut fake = Self::new();
        fake.add("/nv/item_files/modem", Node::Dir);
        fake.add("/nv/item_files/modem/mmode", Node::Dir);
        fake.add(UE_USAGE, Node::Immovable(vec![0x00]));
        fake.add(NAS, Node::Dir);
        fake.add(
            "/nv/item_files/modem/nas/allowed_csg_list",
            Node::File(vec![0; 602]),
        );
        fake.add(
            "/nv/item_files/modem/nas/cn_oos_low_pwr_ctrl_info",
            Node::File(vec![0; 136]),
        );
        fake
    }

    /// Adds or replaces a node.
    pub fn add(&mut self, path: &str, node: Node) {
        if let Some(slot) = self.nodes.iter_mut().find(|(p, _)| p == path) {
            slot.1 = node;
        } else {
            self.nodes.push((path.to_owned(), node));
        }
    }

    /// Simulates a modem restart: the session and every handle are gone.
    pub fn restart(&mut self) {
        self.session = false;
        self.fds.clear();
        self.dirs.clear();
        self.next_fd = self.next_fd.saturating_add(100);
        self.next_dirp = self.next_dirp.saturating_add(100);
    }

    /// Open files and directories that were not closed.
    pub fn open_handles(&self) -> usize {
        self.fds.len().saturating_add(self.dirs.len())
    }

    /// The operations of the recorded requests, in order.
    pub fn ops(&self) -> Vec<Option<Op>> {
        self.requests
            .iter()
            .map(|r| wire::check_read_only(r).ok())
            .collect()
    }

    /// How many recorded requests had this operation.
    pub fn count(&self, op: Op) -> usize {
        self.ops().into_iter().filter(|o| *o == Some(op)).count()
    }

    fn node(&self, path: &str) -> Option<&Node> {
        self.nodes.iter().find(|(p, _)| p == path).map(|(_, n)| n)
    }

    fn children(&self, dir: &str) -> Vec<(Vec<u8>, &Node)> {
        let mut out = Vec::new();
        if self.dots {
            out.push((b".".to_vec(), &DIR));
            out.push((b"..".to_vec(), &DIR));
        }
        for (path, node) in &self.nodes {
            let Some((parent, name)) = path.rsplit_once('/') else {
                continue;
            };
            let parent = if parent.is_empty() { "/" } else { parent };
            if parent == dir {
                let name = match node {
                    Node::RawName(raw) => raw.clone(),
                    _ => name.as_bytes().to_vec(),
                };
                out.push((name, node));
            }
        }
        out
    }

    fn answer(&mut self, request: &[u8]) -> Vec<u8> {
        let Ok(op) = wire::check_read_only(request) else {
            return vec![0x13];
        };
        let Some((_, payload)) = request.split_first_chunk::<4>() else {
            return vec![0x13];
        };
        let mut out = op.header().to_vec();
        match op {
            Op::Hello => {
                self.session = true;
                out.extend_from_slice(payload);
            }
            Op::Open => {
                let path = c_string(payload.get(8..).unwrap_or_default());
                match self.node(&path) {
                    Some(Node::File(_) | Node::Immovable(_)) => {
                        let fd = self.next_fd;
                        self.next_fd = self.next_fd.saturating_add(1);
                        self.fds.insert(fd, path);
                        push_i32(&mut out, fd);
                        push_u32(&mut out, 0);
                    }
                    _ => {
                        push_i32(&mut out, -1);
                        push_u32(&mut out, 2);
                    }
                }
            }
            Op::Read => {
                let fd = i32_at(payload, 0);
                let nbytes = u32_at(payload, 4);
                let offset = u32_at(payload, 8);
                let data = self
                    .fds
                    .get(&fd)
                    .and_then(|p| self.node(p))
                    .and_then(|n| match n {
                        Node::File(d) | Node::Immovable(d) => Some(d.clone()),
                        _ => None,
                    });
                match data {
                    Some(data) => {
                        let start = usize::try_from(offset).unwrap_or(usize::MAX);
                        let rest = data.get(start..).unwrap_or_default();
                        let want = usize::try_from(nbytes).unwrap_or(usize::MAX);
                        let chunk = rest.get(..want).unwrap_or(rest);
                        push_i32(&mut out, fd);
                        push_i32(&mut out, i32::try_from(offset).unwrap_or(-1));
                        push_u32(&mut out, u32::try_from(chunk.len()).unwrap_or(0));
                        push_u32(&mut out, 0);
                        out.extend_from_slice(chunk);
                    }
                    None => {
                        push_i32(&mut out, fd);
                        push_i32(&mut out, 0);
                        push_u32(&mut out, 0);
                        push_u32(&mut out, 9);
                    }
                }
            }
            Op::Close => {
                let fd = i32_at(payload, 0);
                let errno = if self.fds.remove(&fd).is_some() { 0 } else { 9 };
                push_u32(&mut out, errno);
            }
            Op::Opendir => {
                let path = c_string(payload);
                if matches!(self.node(&path), Some(Node::Dir)) || path == "/" {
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
            Op::Readdir => {
                let dirp = u32_at(payload, 0);
                let seq = u32_at(payload, 4);
                let Some(dir) = self.dirs.get(&dirp).cloned() else {
                    push_u32(&mut out, dirp);
                    push_u32(&mut out, seq);
                    push_u32(&mut out, 9);
                    out.extend_from_slice(&[0; 24]);
                    out.push(0);
                    return out;
                };
                let children = self.children(&dir);
                let index = usize::try_from(seq.saturating_sub(1)).unwrap_or(usize::MAX);
                let (name, code, size) = match children.get(index) {
                    Some((name, node)) => (name.clone(), node.type_code(), node.size()),
                    None => (Vec::new(), 0, 0),
                };
                out.extend_from_slice(&readdir_fields(dirp, seq, 0, code, size));
                out.extend_from_slice(&name);
                out.push(0);
            }
            Op::Closedir => {
                let dirp = u32_at(payload, 0);
                let errno = if self.dirs.remove(&dirp).is_some() {
                    0
                } else {
                    9
                };
                push_u32(&mut out, errno);
            }
            Op::Stat => {
                let path = c_string(payload);
                match self.node(&path) {
                    Some(node) => {
                        push_u32(&mut out, 0);
                        push_u32(
                            &mut out,
                            if matches!(node, Node::Dir) {
                                0o40755
                            } else {
                                0o100644
                            },
                        );
                        push_u32(&mut out, node.size());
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
}

impl Efs2Port for FakeModem {
    fn request(&mut self, request: &[u8]) -> Result<Vec<u8>, PortError> {
        self.requests.push(request.to_vec());
        let op = wire::check_read_only(request).ok();
        if op.is_none() {
            self.not_read_only = self.not_read_only.saturating_add(1);
        }
        if op != Some(Op::Hello) && !self.session {
            self.without_session = self.without_session.saturating_add(1);
        }
        match self.script.pop_front().unwrap_or(Action::Normal) {
            Action::Fail(error) => Err(error),
            Action::Raw(bytes) => Ok(bytes),
            Action::Normal => {
                let body = self.answer(request);
                Ok(if self.wrap { wrap(&body) } else { body })
            }
        }
    }
}

/// The READDIR header fields after the echo, with fixed mode and times.
pub fn readdir_fields(dirp: u32, seq: u32, errno: u32, code: u32, size: u32) -> Vec<u8> {
    let mut out = Vec::new();
    for value in [
        dirp,
        seq,
        errno,
        code,
        0o100644,
        size,
        0x1111_1111,
        0x2222_2222,
        0x3333_3333,
    ] {
        push_u32(&mut out, value);
    }
    out
}

/// A full READDIR reply.
pub fn readdir_reply(dirp: u32, seq: u32, errno: u32, code: u32, name: &[u8]) -> Vec<u8> {
    let mut out = Op::Readdir.header().to_vec();
    out.extend_from_slice(&readdir_fields(dirp, seq, errno, code, 0));
    out.extend_from_slice(name);
    out.push(0);
    out
}

/// A reply with `op`'s echo and these u32 or i32 fields.
pub fn reply(op: Op, fields: &[i64]) -> Vec<u8> {
    let mut out = op.header().to_vec();
    for field in fields {
        let value = i32::try_from(*field)
            .map(|v| v.to_le_bytes())
            .unwrap_or_else(|_| u32::try_from(*field).unwrap_or(0).to_le_bytes());
        out.extend_from_slice(&value);
    }
    out
}

/// Wraps a body in the outer header and a non-HDLC packet, as the reference device does.
pub fn wrap(body: &[u8]) -> Vec<u8> {
    let mut inner = vec![0x7E, 0x01];
    inner.extend_from_slice(&u16::try_from(body.len()).unwrap_or(0).to_le_bytes());
    inner.extend_from_slice(body);
    inner.push(0x7E);
    let mut out = vec![0x07, 0x00];
    out.extend_from_slice(&u16::try_from(inner.len()).unwrap_or(0).to_le_bytes());
    out.extend_from_slice(&inner);
    out
}

fn push_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn push_i32(out: &mut Vec<u8>, value: i32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn u32_at(bytes: &[u8], at: usize) -> u32 {
    bytes
        .get(at..)
        .and_then(|b| b.first_chunk::<4>())
        .map_or(0, |b| u32::from_le_bytes(*b))
}

fn i32_at(bytes: &[u8], at: usize) -> i32 {
    i32::from_le_bytes(u32_at(bytes, at).to_le_bytes())
}

fn c_string(bytes: &[u8]) -> String {
    let end = bytes.iter().position(|b| *b == 0).unwrap_or(bytes.len());
    String::from_utf8_lossy(bytes.get(..end).unwrap_or_default()).into_owned()
}
