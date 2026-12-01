//! The real `AF_QIPCRTR` socket. Linux and Android only.
//!
//! This is the only module of the crate with `unsafe` code. Each block calls one libc function
//! with pointers to live local values and says why that is sound.
//!
//! The socket is always `AF_QIPCRTR` (family 42), `SOCK_DGRAM`. This module opens no other
//! socket family.

#![allow(unsafe_code)]

use std::io::{self, Read, Write};
use std::mem::size_of;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use nj_core::BridgeError;

use crate::map::QrtrAddr;
use crate::socket::{DatagramSocket, Received, SocketFactory, Waker};

/// The Linux address family number of QRTR.
pub const AF_QIPCRTR: libc::c_int = 42;

/// The same family number, in the type of the address field.
const FAMILY: libc::sa_family_t = 42;

/// The node that the reference client uses when the kernel reports node 0 for the local socket.
const DEFAULT_LOCAL_NODE: u32 = 1;

/// The time limit for one send.
pub const SEND_TIMEOUT: Duration = Duration::from_secs(2);

/// The longest single wait. Longer waits are cut to this.
const MAX_SOCKET_WAIT: Duration = Duration::from_secs(60);

/// The shortest socket timeout. A zero timeout would mean "wait forever" to the kernel.
const MIN_SOCKET_WAIT: Duration = Duration::from_millis(1);

/// `struct sockaddr_qrtr` from `linux/qrtr.h`.
#[repr(C)]
#[derive(Debug, Clone, Copy)]
struct SockaddrQrtr {
    sq_family: libc::sa_family_t,
    sq_node: u32,
    sq_port: u32,
}

impl SockaddrQrtr {
    fn new(addr: QrtrAddr) -> Self {
        Self {
            sq_family: FAMILY,
            sq_node: addr.node,
            sq_port: addr.port,
        }
    }

    fn empty() -> Self {
        Self {
            sq_family: 0,
            sq_node: 0,
            sq_port: 0,
        }
    }
}

fn addr_len() -> Result<libc::socklen_t, BridgeError> {
    libc::socklen_t::try_from(size_of::<SockaddrQrtr>()).map_err(|_| BridgeError::Unsupported {
        what: "qrtr address size",
    })
}

/// Maps an errno from a send or receive to a bridge error.
fn map_errno(op: &'static str, err: io::Error, limit: Duration) -> BridgeError {
    match err.raw_os_error() {
        // EWOULDBLOCK has the same value as EAGAIN on Linux and Android.
        Some(libc::EAGAIN) | Some(libc::EINTR) => BridgeError::Timeout {
            op,
            limit_ms: u64::try_from(limit.as_millis()).unwrap_or(u64::MAX),
        },
        Some(libc::ENETRESET) | Some(libc::ECONNRESET) | Some(libc::EPIPE) | Some(libc::ENODEV) => {
            BridgeError::Closed { name: "qrtr" }
        }
        _ => BridgeError::io(op, err),
    }
}

/// The `CLOCK_BOOTTIME` time in nanoseconds, or 0 when the clock cannot be read.
fn boottime_ns() -> i64 {
    // SAFETY: timespec is plain data. All-zero bytes are a valid value.
    let mut ts: libc::timespec = unsafe { std::mem::zeroed() };
    // SAFETY: ts is a live, writable timespec. clock_gettime writes only into it.
    let rc = unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &raw mut ts) };
    if rc != 0 {
        return 0;
    }
    // time_t and c_long are i64 on the 64-bit targets but i32 on 32-bit Linux and Android.
    #[allow(
        clippy::useless_conversion,
        reason = "the field types are i32 on 32-bit targets, where the conversion is needed"
    )]
    let (secs, nanos) = (i64::from(ts.tv_sec), i64::from(ts.tv_nsec));
    secs.saturating_mul(1_000_000_000).saturating_add(nanos)
}

/// The pipe that wakes a blocked receive. Made when the first wake or blocking receive needs it.
#[derive(Debug)]
struct WakePair {
    rx: UnixStream,
    tx: Arc<UnixStream>,
}

/// An open `AF_QIPCRTR` datagram socket. Dropping it closes the descriptor.
#[derive(Debug)]
pub struct QrtrSocket {
    fd: OwnedFd,
    local: QrtrAddr,
    wake: OnceLock<WakePair>,
}

impl QrtrSocket {
    /// Opens a new `AF_QIPCRTR` datagram socket. Needs root (or the QRTR SELinux permission).
    ///
    /// # Errors
    /// [`BridgeError::Io`] when the kernel refuses the socket, for example when QRTR is absent.
    pub fn open() -> Result<Self, BridgeError> {
        // SAFETY: socket(2) takes only integer arguments. It returns a new descriptor or -1.
        let raw = unsafe { libc::socket(AF_QIPCRTR, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) };
        if raw < 0 {
            return Err(BridgeError::io("qrtr socket", io::Error::last_os_error()));
        }
        // SAFETY: raw is a valid descriptor that socket(2) returned just now. Nothing else owns
        // it, so OwnedFd may close it.
        let fd = unsafe { OwnedFd::from_raw_fd(raw) };
        let mut sock = Self {
            fd,
            local: QrtrAddr::new(DEFAULT_LOCAL_NODE, 0),
            wake: OnceLock::new(),
        };
        sock.set_timeout(libc::SO_SNDTIMEO, SEND_TIMEOUT)?;
        sock.local = sock.query_local()?;
        Ok(sock)
    }

    /// A factory that opens a new real socket on each call.
    pub fn factory() -> SocketFactory {
        Arc::new(|| {
            let sock = Self::open()?;
            Ok(Box::new(sock) as Box<dyn DatagramSocket>)
        })
    }

    /// The wake pipe, made at the first use.
    fn wake_pair(&self) -> Result<&WakePair, BridgeError> {
        if let Some(pair) = self.wake.get() {
            return Ok(pair);
        }
        let make = || -> io::Result<WakePair> {
            let (rx, tx) = UnixStream::pair()?;
            rx.set_nonblocking(true)?;
            tx.set_nonblocking(true)?;
            Ok(WakePair {
                rx,
                tx: Arc::new(tx),
            })
        };
        let pair = make().map_err(|e| BridgeError::io("qrtr wake pipe", e))?;
        Ok(self.wake.get_or_init(|| pair))
    }

    fn query_local(&self) -> Result<QrtrAddr, BridgeError> {
        let mut addr = SockaddrQrtr::empty();
        let full = addr_len()?;
        let mut len = full;
        // SAFETY: addr is a live, writable SockaddrQrtr and len holds its exact size, so the
        // kernel writes at most len bytes into it.
        let rc = unsafe {
            libc::getsockname(
                self.fd.as_raw_fd(),
                (&raw mut addr).cast::<libc::sockaddr>(),
                &raw mut len,
            )
        };
        if rc < 0 {
            return Err(BridgeError::io(
                "qrtr getsockname",
                io::Error::last_os_error(),
            ));
        }
        let valid = len >= full && addr.sq_family == FAMILY;
        let node = if valid && addr.sq_node != 0 {
            addr.sq_node
        } else {
            DEFAULT_LOCAL_NODE
        };
        let port = if valid { addr.sq_port } else { 0 };
        Ok(QrtrAddr::new(node, port))
    }

    fn set_timeout(&self, option: libc::c_int, wait: Duration) -> Result<(), BridgeError> {
        let wait = wait.clamp(MIN_SOCKET_WAIT, MAX_SOCKET_WAIT);
        // SAFETY: timeval is plain data. All-zero bytes are a valid value.
        let mut tv: libc::timeval = unsafe { std::mem::zeroed() };
        tv.tv_sec =
            libc::time_t::try_from(wait.as_secs()).map_err(|_| BridgeError::Unsupported {
                what: "qrtr socket timeout",
            })?;
        // suseconds_t is i64 on the 64-bit targets (From<u32> exists) but i32 on 32-bit Linux and
        // Android (only TryFrom<u32> exists).
        #[allow(
            clippy::unnecessary_fallible_conversions,
            reason = "suseconds_t is i32 on 32-bit targets, where only TryFrom<u32> exists"
        )]
        let usec = libc::suseconds_t::try_from(wait.subsec_micros()).map_err(|_| {
            BridgeError::Unsupported {
                what: "qrtr socket timeout",
            }
        })?;
        tv.tv_usec = usec;
        let len = libc::socklen_t::try_from(size_of::<libc::timeval>()).map_err(|_| {
            BridgeError::Unsupported {
                what: "qrtr socket timeout",
            }
        })?;
        // SAFETY: tv is a live timeval and len is its exact size. The kernel only reads it.
        let rc = unsafe {
            libc::setsockopt(
                self.fd.as_raw_fd(),
                libc::SOL_SOCKET,
                option,
                (&raw const tv).cast::<libc::c_void>(),
                len,
            )
        };
        if rc < 0 {
            return Err(BridgeError::io(
                "qrtr setsockopt",
                io::Error::last_os_error(),
            ));
        }
        Ok(())
    }
}

impl DatagramSocket for QrtrSocket {
    fn local_addr(&self) -> QrtrAddr {
        self.local
    }

    fn send_to(&mut self, bytes: &[u8], to: QrtrAddr) -> Result<(), BridgeError> {
        let addr = SockaddrQrtr::new(to);
        let len = addr_len()?;
        let deadline = Instant::now().checked_add(SEND_TIMEOUT);
        loop {
            // SAFETY: bytes is a live slice of bytes.len() bytes that the kernel only reads.
            // addr is a live SockaddrQrtr of len bytes that the kernel only reads.
            let sent = unsafe {
                libc::sendto(
                    self.fd.as_raw_fd(),
                    bytes.as_ptr().cast::<libc::c_void>(),
                    bytes.len(),
                    0,
                    (&raw const addr).cast::<libc::sockaddr>(),
                    len,
                )
            };
            if let Ok(sent) = usize::try_from(sent) {
                if sent == bytes.len() {
                    return Ok(());
                }
                return Err(BridgeError::io(
                    "qrtr send",
                    io::Error::new(io::ErrorKind::WriteZero, "short datagram send"),
                ));
            }
            let err = io::Error::last_os_error();
            let time_left = deadline.is_some_and(|d| Instant::now() < d);
            if err.raw_os_error() == Some(libc::EINTR) && time_left {
                continue;
            }
            return Err(map_errno("qrtr send", err, SEND_TIMEOUT));
        }
    }

    fn waker(&self) -> Option<Waker> {
        let tx = Arc::clone(&self.wake_pair().ok()?.tx);
        Some(Arc::new(move || {
            // A full pipe already holds a wake, so a failed write changes nothing.
            let _ = (&*tx).write(&[1]);
        }))
    }

    fn recv_until(
        &mut self,
        buf: &mut [u8],
        timeout: Option<Duration>,
    ) -> Result<Received, BridgeError> {
        let wake_fd = self.wake_pair()?.rx.as_raw_fd();
        let mut fds = [
            libc::pollfd {
                fd: self.fd.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: wake_fd,
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        // No limit is -1. A limit that does not fit counts as the longest one.
        let wait_ms = timeout.map_or(-1, |t| {
            libc::c_int::try_from(t.as_millis()).unwrap_or(libc::c_int::MAX)
        });
        let limit_ms = u64::try_from(timeout.unwrap_or_default().as_millis()).unwrap_or(u64::MAX);
        // SAFETY: fds is a live array of two pollfd values, and the count says 2, so poll reads
        // and writes only inside it.
        let rc = unsafe { libc::poll(fds.as_mut_ptr(), 2, wait_ms) };
        if rc < 0 {
            let err = io::Error::last_os_error();
            return Err(match err.raw_os_error() {
                Some(libc::EINTR) => BridgeError::Timeout {
                    op: "qrtr wait",
                    limit_ms,
                },
                _ => BridgeError::io("qrtr poll", err),
            });
        }
        let [sock, wake] = fds;
        if wake.revents != 0 {
            // Empty the pipe, so that one wake ends one wait.
            let mut sink = [0_u8; 16];
            while matches!((&self.wake_pair()?.rx).read(&mut sink), Ok(n) if n > 0) {}
            return Err(BridgeError::Timeout {
                op: "qrtr wake",
                limit_ms,
            });
        }
        if sock.revents == 0 {
            return Err(BridgeError::Timeout {
                op: "qrtr wait",
                limit_ms,
            });
        }
        // A datagram or a reset is waiting, so this receive does not block.
        self.recv_from(buf, MIN_SOCKET_WAIT)
    }

    fn recv_from(&mut self, buf: &mut [u8], timeout: Duration) -> Result<Received, BridgeError> {
        let limit = timeout.min(MAX_SOCKET_WAIT);
        let deadline = Instant::now().checked_add(limit);
        let full = addr_len()?;
        loop {
            let remaining = match deadline {
                Some(d) => d.saturating_duration_since(Instant::now()),
                None => Duration::ZERO,
            };
            // A limit of zero is a poll: one receive that does not wait, so a caller can ask
            // "is a datagram queued?" without a wait.
            let poll_only = limit.is_zero();
            if remaining.is_zero() && !poll_only {
                return Err(BridgeError::Timeout {
                    op: "qrtr recv",
                    limit_ms: u64::try_from(limit.as_millis()).unwrap_or(u64::MAX),
                });
            }
            let flags = if poll_only {
                libc::MSG_DONTWAIT
            } else {
                self.set_timeout(libc::SO_RCVTIMEO, remaining)?;
                0
            };

            let mut name = SockaddrQrtr::empty();
            let mut iov = libc::iovec {
                iov_base: buf.as_mut_ptr().cast::<libc::c_void>(),
                iov_len: buf.len(),
            };
            // SAFETY: msghdr is plain data. All-zero bytes are a valid value: null pointers and
            // zero lengths.
            let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
            msg.msg_name = (&raw mut name).cast::<libc::c_void>();
            msg.msg_namelen = full;
            msg.msg_iov = &raw mut iov;
            msg.msg_iovlen = 1;
            // SAFETY: msg points to name (full bytes, writable) and to one iovec over buf
            // (buf.len() writable bytes). All of them live until the call returns. There is no
            // control buffer.
            let got = unsafe { libc::recvmsg(self.fd.as_raw_fd(), &raw mut msg, flags) };
            let received_ns = boottime_ns();
            if let Ok(got) = usize::try_from(got) {
                let copied = got.min(buf.len());
                let truncated = (msg.msg_flags & libc::MSG_TRUNC) != 0;
                let from = if msg.msg_namelen >= full && name.sq_family == FAMILY {
                    Some(QrtrAddr::new(name.sq_node, name.sq_port))
                } else {
                    None
                };
                return Ok(Received::new(copied, truncated, from, received_ns));
            }
            let err = io::Error::last_os_error();
            if err.raw_os_error() == Some(libc::EINTR) {
                // The loop checks the deadline again.
                continue;
            }
            return Err(map_errno("qrtr recv", err, limit));
        }
    }
}

/// Opens a process descriptor for `pid` with `pidfd_open(2)` (Linux 5.3 and later). The
/// descriptor becomes readable when the process ends, so a thread can block on it in `poll`
/// instead of checking on a timer. rustix offers this call only for `target_os = "linux"`, so the
/// one raw call lives here, in the crate that holds the bridge's FFI.
///
/// # Errors
///
/// The `errno` of the call: `ESRCH` when the process is gone, `ENOSYS` on an older kernel.
pub fn pidfd_open(pid: libc::pid_t) -> io::Result<OwnedFd> {
    // SAFETY: pidfd_open takes a pid and a flags word by value and returns a new descriptor or -1.
    // It reads and writes no memory of this process.
    let rc = unsafe { libc::syscall(libc::SYS_pidfd_open, pid, 0 as libc::c_uint) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = libc::c_int::try_from(rc).map_err(|_| io::Error::from_raw_os_error(libc::EBADF))?;
    // SAFETY: the kernel just returned `fd` as a new open descriptor that nothing else owns.
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}
