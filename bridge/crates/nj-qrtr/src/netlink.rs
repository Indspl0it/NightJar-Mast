//! The `AF_NETLINK` socket of the netfilter log subsystem (`NETLINK_NETFILTER`). Linux and
//! Android only.
//!
//! This module opens one socket kind only: `AF_NETLINK`, `SOCK_RAW`, protocol
//! `NETLINK_NETFILTER`. It is a local kernel channel, not a network socket. The NFLOG reader
//! sends its bind and copy-mode requests on it and receives the logged packets.
//!
//! Each `unsafe` block calls one libc function with pointers to live local values and says why
//! that is sound. A datagram from any sender other than the kernel (port ID 0) is dropped, so a
//! local process cannot inject log messages.

#![allow(unsafe_code)]

use std::io;
use std::io::{Read, Write};
use std::mem::size_of;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use nj_core::BridgeError;

/// The netlink protocol number of the netfilter subsystem.
pub const NETLINK_NETFILTER: libc::c_int = 12;

/// The largest datagram the reader accepts. Longer datagrams are cut and reported as truncated.
pub const MAX_DATAGRAM: usize = nj_core::MAX_FRAME_LEN;

/// The time limit for one send.
pub const SEND_TIMEOUT: Duration = Duration::from_secs(2);

/// The longest single wait. Longer waits are cut to this.
const MAX_SOCKET_WAIT: Duration = Duration::from_secs(60);

/// The shortest socket timeout. A zero timeout would mean "wait forever" to the kernel.
const MIN_SOCKET_WAIT: Duration = Duration::from_millis(1);

/// What one receive gave.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub struct NetlinkReceived {
    /// The bytes copied into the buffer. Never more than the buffer length.
    pub len: usize,
    /// True when the datagram was longer than the buffer. The extra bytes are lost.
    pub truncated: bool,
    /// True when the kernel dropped messages because the receive queue was full. `len` is 0.
    pub overrun: bool,
    /// The `CLOCK_BOOTTIME` time in nanoseconds when the datagram was received.
    pub received_ns: i64,
}

fn timeout_error(op: &'static str, limit: Duration) -> BridgeError {
    BridgeError::Timeout {
        op,
        limit_ms: u64::try_from(limit.as_millis()).unwrap_or(u64::MAX),
    }
}

fn unsupported(what: &'static str) -> BridgeError {
    BridgeError::Unsupported { what }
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
    #[allow(
        clippy::useless_conversion,
        reason = "the field types are i32 on 32-bit targets, where the conversion is needed"
    )]
    let (secs, nanos) = (i64::from(ts.tv_sec), i64::from(ts.tv_nsec));
    secs.saturating_mul(1_000_000_000).saturating_add(nanos)
}

fn addr_len() -> Result<libc::socklen_t, BridgeError> {
    libc::socklen_t::try_from(size_of::<libc::sockaddr_nl>())
        .map_err(|_| unsupported("netlink address size"))
}

/// A netlink address with every field 0 except the family: the kernel, or "any port" on bind.
fn kernel_addr() -> libc::sockaddr_nl {
    // SAFETY: sockaddr_nl is plain data. All-zero bytes are a valid value.
    let mut addr: libc::sockaddr_nl = unsafe { std::mem::zeroed() };
    // AF_NETLINK is 16 and always fits the family type.
    addr.nl_family = libc::sa_family_t::try_from(libc::AF_NETLINK).unwrap_or(16);
    addr
}

/// An open `NETLINK_NETFILTER` socket. Dropping it closes the descriptor, which also unbinds
/// every log group.
#[derive(Debug)]
pub struct NetfilterSocket {
    fd: OwnedFd,
    /// The pipe that wakes a blocked receive. Made at the first use.
    wake: OnceLock<(UnixStream, Arc<UnixStream>)>,
}

impl NetfilterSocket {
    /// Opens and binds a new `NETLINK_NETFILTER` socket. Needs root (`CAP_NET_ADMIN`).
    ///
    /// # Errors
    /// [`BridgeError::Io`] when the kernel refuses the socket or the bind.
    pub fn open() -> Result<Self, BridgeError> {
        // SAFETY: socket(2) takes only integer arguments. It returns a new descriptor or -1.
        let raw = unsafe {
            libc::socket(
                libc::AF_NETLINK,
                libc::SOCK_RAW | libc::SOCK_CLOEXEC,
                NETLINK_NETFILTER,
            )
        };
        if raw < 0 {
            return Err(BridgeError::io(
                "netlink socket",
                io::Error::last_os_error(),
            ));
        }
        // SAFETY: raw is a valid descriptor that socket(2) returned just now. Nothing else owns
        // it, so OwnedFd may close it.
        let fd = unsafe { OwnedFd::from_raw_fd(raw) };
        let sock = Self {
            fd,
            wake: OnceLock::new(),
        };
        let addr = kernel_addr();
        let len = addr_len()?;
        // SAFETY: addr is a live sockaddr_nl of len bytes that the kernel only reads. Port ID 0
        // lets the kernel pick the port; group mask 0 joins no multicast group.
        let rc = unsafe {
            libc::bind(
                sock.fd.as_raw_fd(),
                (&raw const addr).cast::<libc::sockaddr>(),
                len,
            )
        };
        if rc < 0 {
            return Err(BridgeError::io("netlink bind", io::Error::last_os_error()));
        }
        sock.set_timeout(libc::SO_SNDTIMEO, SEND_TIMEOUT)?;
        Ok(sock)
    }

    /// The wake pipe, made at the first use.
    fn wake_pair(&self) -> Result<&(UnixStream, Arc<UnixStream>), BridgeError> {
        if let Some(pair) = self.wake.get() {
            return Ok(pair);
        }
        let make = || -> io::Result<(UnixStream, Arc<UnixStream>)> {
            let (rx, tx) = UnixStream::pair()?;
            rx.set_nonblocking(true)?;
            tx.set_nonblocking(true)?;
            Ok((rx, Arc::new(tx)))
        };
        let pair = make().map_err(|e| BridgeError::io("netlink wake pipe", e))?;
        Ok(self.wake.get_or_init(|| pair))
    }

    /// A handle that ends a blocked [`NetfilterSocket::recv_until`] with a timeout. It can be
    /// called from any thread, and a wake that comes before the wait is kept.
    pub fn waker(&self) -> Option<Arc<dyn Fn() + Send + Sync>> {
        let tx = Arc::clone(&self.wake_pair().ok()?.1);
        Some(Arc::new(move || {
            // A full pipe already holds a wake, so a failed write changes nothing.
            let _ = (&*tx).write(&[1]);
        }))
    }

    /// Receives one datagram from the kernel. With `timeout` of `None` the wait has no limit: it
    /// ends with a datagram or with the [`waker`](Self::waker), which gives a timeout. With a
    /// limit it is [`NetfilterSocket::recv`].
    ///
    /// # Errors
    /// The errors of [`NetfilterSocket::recv`].
    pub fn recv_until(
        &mut self,
        buf: &mut [u8],
        timeout: Option<Duration>,
    ) -> Result<NetlinkReceived, BridgeError> {
        if let Some(limit) = timeout {
            return self.recv(buf, limit);
        }
        let wake_fd = self.wake_pair()?.0.as_raw_fd();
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
        // SAFETY: fds is a live array of two pollfd values, and the count says 2, so poll reads
        // and writes only inside it. The time limit -1 means no limit.
        let rc = unsafe { libc::poll(fds.as_mut_ptr(), 2, -1) };
        if rc < 0 {
            let err = io::Error::last_os_error();
            return Err(match err.raw_os_error() {
                Some(libc::EINTR) => timeout_error("netlink wait", Duration::ZERO),
                _ => BridgeError::io("netlink poll", err),
            });
        }
        let [sock, wake] = fds;
        if wake.revents != 0 {
            // Empty the pipe, so that one wake ends one wait.
            let mut sink = [0_u8; 16];
            while matches!((&self.wake_pair()?.0).read(&mut sink), Ok(n) if n > 0) {}
            return Err(timeout_error("netlink wake", Duration::ZERO));
        }
        if sock.revents == 0 {
            return Err(timeout_error("netlink wait", Duration::ZERO));
        }
        // A datagram or an overrun is waiting, so this receive does not block.
        self.recv(buf, MIN_SOCKET_WAIT)
    }

    fn set_timeout(&self, option: libc::c_int, wait: Duration) -> Result<(), BridgeError> {
        let wait = wait.clamp(MIN_SOCKET_WAIT, MAX_SOCKET_WAIT);
        // SAFETY: timeval is plain data. All-zero bytes are a valid value.
        let mut tv: libc::timeval = unsafe { std::mem::zeroed() };
        tv.tv_sec = libc::time_t::try_from(wait.as_secs())
            .map_err(|_| unsupported("netlink socket timeout"))?;
        #[allow(
            clippy::unnecessary_fallible_conversions,
            reason = "suseconds_t is i32 on 32-bit targets, where only TryFrom<u32> exists"
        )]
        let usec = libc::suseconds_t::try_from(wait.subsec_micros())
            .map_err(|_| unsupported("netlink socket timeout"))?;
        tv.tv_usec = usec;
        let len = libc::socklen_t::try_from(size_of::<libc::timeval>())
            .map_err(|_| unsupported("netlink socket timeout"))?;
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
                "netlink setsockopt",
                io::Error::last_os_error(),
            ));
        }
        Ok(())
    }

    /// Sends one request to the kernel.
    ///
    /// # Errors
    /// [`BridgeError::Timeout`] after [`SEND_TIMEOUT`], [`BridgeError::Io`] on other failures.
    pub fn send(&mut self, bytes: &[u8]) -> Result<(), BridgeError> {
        let addr = kernel_addr();
        let len = addr_len()?;
        let deadline = Instant::now().checked_add(SEND_TIMEOUT);
        loop {
            // SAFETY: bytes is a live slice of bytes.len() bytes that the kernel only reads.
            // addr is a live sockaddr_nl of len bytes that the kernel only reads.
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
                    "netlink send",
                    io::Error::new(io::ErrorKind::WriteZero, "short datagram send"),
                ));
            }
            let err = io::Error::last_os_error();
            let time_left = deadline.is_some_and(|d| Instant::now() < d);
            match err.raw_os_error() {
                Some(libc::EINTR) if time_left => continue,
                Some(libc::EAGAIN) => return Err(timeout_error("netlink send", SEND_TIMEOUT)),
                _ => return Err(BridgeError::io("netlink send", err)),
            }
        }
    }

    /// Receives one datagram from the kernel into `buf`, and waits at most `timeout`.
    /// Datagrams from any other sender are dropped and the wait goes on.
    ///
    /// # Errors
    /// [`BridgeError::Timeout`] when no kernel datagram comes in time, [`BridgeError::Io`] on
    /// other failures.
    pub fn recv(
        &mut self,
        buf: &mut [u8],
        timeout: Duration,
    ) -> Result<NetlinkReceived, BridgeError> {
        let limit = timeout.min(MAX_SOCKET_WAIT);
        let deadline = Instant::now().checked_add(limit);
        let full = addr_len()?;
        loop {
            let remaining = match deadline {
                Some(d) => d.saturating_duration_since(Instant::now()),
                None => Duration::ZERO,
            };
            if remaining.is_zero() {
                return Err(timeout_error("netlink recv", limit));
            }
            self.set_timeout(libc::SO_RCVTIMEO, remaining)?;

            let mut name = kernel_addr();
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
            let got = unsafe { libc::recvmsg(self.fd.as_raw_fd(), &raw mut msg, 0) };
            let received_ns = boottime_ns();
            if let Ok(got) = usize::try_from(got) {
                if msg.msg_namelen < full || name.nl_pid != 0 {
                    // Not from the kernel: dropped.
                    continue;
                }
                return Ok(NetlinkReceived {
                    len: got.min(buf.len()),
                    truncated: (msg.msg_flags & libc::MSG_TRUNC) != 0,
                    overrun: false,
                    received_ns,
                });
            }
            let err = io::Error::last_os_error();
            match err.raw_os_error() {
                // The loop checks the deadline again.
                Some(libc::EINTR) => continue,
                Some(libc::EAGAIN) => return Err(timeout_error("netlink recv", limit)),
                Some(libc::ENOBUFS) => {
                    return Ok(NetlinkReceived {
                        len: 0,
                        truncated: false,
                        overrun: true,
                        received_ns,
                    });
                }
                _ => return Err(BridgeError::io("netlink recv", err)),
            }
        }
    }
}
