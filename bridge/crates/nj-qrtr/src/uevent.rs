//! The kernel uevent socket (`NETLINK_KOBJECT_UEVENT`) and a readiness wait. Linux and Android
//! only.
//!
//! This module opens one socket kind only: `AF_NETLINK`, `SOCK_DGRAM`, protocol
//! `NETLINK_KOBJECT_UEVENT`, joined to the kernel group (1). It is a local kernel channel, not a
//! network socket. The bridge blocks on it to learn that a device node or a modem subsystem
//! changed, so no thread has to poll for the change.
//!
//! A datagram from any sender other than the kernel (port ID 0) is dropped, so a local process
//! cannot inject a change. [`wait_readable`] is the one blocking wait: `poll(2)` on a list of
//! descriptors, with an optional limit.
//!
//! Each `unsafe` block calls one libc function with pointers to live local values and says why
//! that is sound.

#![allow(unsafe_code)]

use std::io;
use std::mem::size_of;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::time::{Duration, Instant};

use nj_core::BridgeError;

/// The netlink protocol number of kernel object uevents.
pub const NETLINK_KOBJECT_UEVENT: libc::c_int = 15;

/// The multicast group of kernel uevents.
const KERNEL_GROUP: u32 = 1;

/// The longest uevent datagram that the socket reads. The kernel limit is 2 KiB for most events;
/// a longer one is cut, and its first line is enough to name the change.
pub const MAX_UEVENT_LEN: usize = 8192;

/// The longest action, device path or subsystem name that a parsed uevent keeps.
const MAX_FIELD_LEN: usize = 256;

/// One parsed uevent.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Uevent {
    /// The action: `add`, `remove`, `change`, `bind`, `offline` and so on.
    pub action: String,
    /// The device path below `/sys`, for example `/devices/platform/soc/.../remoteproc0`.
    pub devpath: String,
    /// The `SUBSYSTEM=` value, when the message has one.
    pub subsystem: Option<String>,
}

fn clip(text: &str) -> String {
    text.chars().take(MAX_FIELD_LEN).collect()
}

/// Parses one kernel uevent datagram: `action@devpath`, a zero byte, then `KEY=value` entries
/// separated by zero bytes. Returns `None` for a datagram that has no `action@devpath` header,
/// for example a message from udev with its `libudev` header.
pub fn parse_uevent(bytes: &[u8]) -> Option<Uevent> {
    let mut parts = bytes.split(|byte| *byte == 0);
    let header = std::str::from_utf8(parts.next()?).ok()?;
    let (action, devpath) = header.split_once('@')?;
    if action.is_empty() || !devpath.starts_with('/') {
        return None;
    }
    let mut subsystem = None;
    for part in parts {
        if let Some(value) = part.strip_prefix(b"SUBSYSTEM=") {
            subsystem = std::str::from_utf8(value).ok().map(clip);
            break;
        }
    }
    Some(Uevent {
        action: clip(action),
        devpath: clip(devpath),
        subsystem,
    })
}

/// What one non-blocking read of the socket gave.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UeventRead {
    /// No datagram is queued.
    Empty,
    /// One parsed uevent.
    Event(Uevent),
    /// A datagram that is not a kernel uevent, or that did not parse. It is dropped.
    Ignored,
    /// The kernel queue overflowed. Some events are lost, so any state may have changed.
    Lost,
}

fn addr_len() -> Result<libc::socklen_t, BridgeError> {
    libc::socklen_t::try_from(size_of::<libc::sockaddr_nl>()).map_err(|_| {
        BridgeError::io(
            "uevent address size",
            io::Error::from(io::ErrorKind::InvalidInput),
        )
    })
}

fn zero_addr() -> libc::sockaddr_nl {
    // SAFETY: sockaddr_nl is plain data. All-zero bytes are a valid value.
    let mut addr: libc::sockaddr_nl = unsafe { std::mem::zeroed() };
    // AF_NETLINK is 16 and always fits the family type.
    addr.nl_family = libc::sa_family_t::try_from(libc::AF_NETLINK).unwrap_or(16);
    addr
}

/// An open `NETLINK_KOBJECT_UEVENT` socket. Dropping it closes the descriptor, which also leaves
/// the group.
#[derive(Debug)]
pub struct UeventSocket {
    fd: OwnedFd,
}

impl UeventSocket {
    /// Opens a socket and joins the kernel uevent group. Needs no special permission on a rooted
    /// phone; a process without it gets [`BridgeError::Io`].
    ///
    /// # Errors
    /// [`BridgeError::Io`] when the kernel refuses the socket or the bind.
    pub fn open() -> Result<Self, BridgeError> {
        // SAFETY: socket(2) takes only integer arguments. It returns a new descriptor or -1.
        let raw = unsafe {
            libc::socket(
                libc::AF_NETLINK,
                libc::SOCK_DGRAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK,
                NETLINK_KOBJECT_UEVENT,
            )
        };
        if raw < 0 {
            return Err(BridgeError::io("uevent socket", io::Error::last_os_error()));
        }
        // SAFETY: raw is a valid descriptor that socket(2) returned just now. Nothing else owns
        // it, so OwnedFd may close it.
        let fd = unsafe { OwnedFd::from_raw_fd(raw) };
        let mut addr = zero_addr();
        addr.nl_groups = KERNEL_GROUP;
        let len = addr_len()?;
        // SAFETY: addr is a live sockaddr_nl of len bytes that the kernel only reads. Port ID 0
        // lets the kernel pick the port; the group mask joins the kernel uevent group.
        let rc = unsafe {
            libc::bind(
                fd.as_raw_fd(),
                (&raw const addr).cast::<libc::sockaddr>(),
                len,
            )
        };
        if rc < 0 {
            return Err(BridgeError::io("uevent bind", io::Error::last_os_error()));
        }
        Ok(Self { fd })
    }

    /// The descriptor, for [`wait_readable`].
    pub fn raw_fd(&self) -> RawFd {
        self.fd.as_raw_fd()
    }

    /// Reads one queued datagram without blocking. Call it until it gives
    /// [`UeventRead::Empty`].
    ///
    /// # Errors
    /// [`BridgeError::Io`] on a failure other than "nothing queued" and "queue overflow".
    pub fn read(&self, buf: &mut [u8]) -> Result<UeventRead, BridgeError> {
        let mut from = zero_addr();
        let mut from_len = addr_len()?;
        // SAFETY: buf is a live, writable slice of buf.len() bytes. from is a live sockaddr_nl
        // and from_len holds its exact size. recvfrom writes at most those sizes.
        let got = unsafe {
            libc::recvfrom(
                self.fd.as_raw_fd(),
                buf.as_mut_ptr().cast::<libc::c_void>(),
                buf.len(),
                libc::MSG_DONTWAIT,
                (&raw mut from).cast::<libc::sockaddr>(),
                &raw mut from_len,
            )
        };
        if got < 0 {
            let err = io::Error::last_os_error();
            return match err.kind() {
                io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted => Ok(UeventRead::Empty),
                _ if err.raw_os_error() == Some(libc::ENOBUFS) => Ok(UeventRead::Lost),
                _ => Err(BridgeError::io("uevent read", err)),
            };
        }
        if from.nl_pid != 0 {
            return Ok(UeventRead::Ignored);
        }
        let len = usize::try_from(got).unwrap_or(0).min(buf.len());
        Ok(buf
            .get(..len)
            .and_then(parse_uevent)
            .map_or(UeventRead::Ignored, UeventRead::Event))
    }
}

fn millis_ceil(limit: Duration) -> libc::c_int {
    let ms = limit
        .as_millis()
        .saturating_add(u128::from(!limit.subsec_nanos().is_multiple_of(1_000_000)));
    libc::c_int::try_from(ms).unwrap_or(libc::c_int::MAX)
}

/// Blocks in `poll(2)` until one of `fds` is readable (or hung up, or in error), or `limit`
/// passes. `None` waits with no limit. Returns one flag per descriptor, in order; all false
/// means the limit passed. A signal that interrupts the call does not end the wait early.
///
/// # Errors
/// [`io::Error`] when `poll(2)` fails for a reason other than a signal.
pub fn wait_readable(fds: &[RawFd], limit: Option<Duration>) -> io::Result<Vec<bool>> {
    let deadline = limit.and_then(|limit| Instant::now().checked_add(limit));
    let mut set: Vec<libc::pollfd> = fds
        .iter()
        .map(|fd| libc::pollfd {
            fd: *fd,
            events: libc::POLLIN,
            revents: 0,
        })
        .collect();
    let count = libc::nfds_t::try_from(set.len())
        .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
    loop {
        let timeout = match (limit, deadline) {
            (None, _) => -1,
            (Some(_), Some(at)) => millis_ceil(at.saturating_duration_since(Instant::now())),
            (Some(limit), None) => millis_ceil(limit),
        };
        // SAFETY: set is a live, writable array of count pollfd entries. poll(2) reads the
        // descriptors and writes only the revents fields.
        let rc = unsafe { libc::poll(set.as_mut_ptr(), count, timeout) };
        if rc >= 0 {
            break;
        }
        let err = io::Error::last_os_error();
        if err.kind() != io::ErrorKind::Interrupted {
            return Err(err);
        }
    }
    let ready = libc::POLLIN | libc::POLLHUP | libc::POLLERR | libc::POLLNVAL;
    Ok(set.iter().map(|entry| entry.revents & ready != 0).collect())
}

#[cfg(test)]
mod tests {
    use std::io::Write;
    use std::os::unix::net::UnixStream;

    use super::*;

    #[test]
    fn a_kernel_uevent_parses_with_its_subsystem() {
        let raw = b"add@/devices/virtual/block/loop0\0ACTION=add\0SUBSYSTEM=block\0SEQNUM=9\0";
        let event = parse_uevent(raw);
        assert_eq!(
            event,
            Some(Uevent {
                action: "add".to_owned(),
                devpath: "/devices/virtual/block/loop0".to_owned(),
                subsystem: Some("block".to_owned()),
            })
        );
    }

    #[test]
    fn a_message_without_a_subsystem_still_parses() {
        let event = parse_uevent(b"remove@/devices/x\0ACTION=remove\0");
        assert_eq!(event.map(|e| e.subsystem), Some(None));
    }

    #[test]
    fn a_udev_header_or_junk_is_refused() {
        assert_eq!(parse_uevent(b"libudev\0\xfe\xed\xca\xfe"), None);
        assert_eq!(parse_uevent(b""), None);
        assert_eq!(parse_uevent(b"@/devices/x\0"), None);
        assert_eq!(parse_uevent(b"add@devices/x\0"), None);
        assert_eq!(parse_uevent(&[0xff, 0xfe, 0x40, 0x2f]), None);
    }

    #[test]
    fn a_long_field_is_clipped() {
        let mut raw = b"add@/".to_vec();
        raw.extend(std::iter::repeat_n(b'a', 1000));
        let event = parse_uevent(&raw);
        assert_eq!(
            event.map(|e| e.devpath.chars().count()),
            Some(MAX_FIELD_LEN)
        );
    }

    #[test]
    fn the_limit_rounds_up_to_whole_milliseconds() {
        assert_eq!(millis_ceil(Duration::ZERO), 0);
        assert_eq!(millis_ceil(Duration::from_micros(1)), 1);
        assert_eq!(millis_ceil(Duration::from_millis(5)), 5);
        assert_eq!(millis_ceil(Duration::from_secs(u64::MAX)), libc::c_int::MAX);
    }

    #[test]
    fn wait_readable_times_out_and_then_sees_data() -> io::Result<()> {
        let (mut writer, reader) = UnixStream::pair()?;
        let fds = [reader.as_raw_fd()];
        assert_eq!(
            wait_readable(&fds, Some(Duration::from_millis(10)))?,
            vec![false]
        );
        writer.write_all(b"x")?;
        assert_eq!(wait_readable(&fds, None)?, vec![true]);
        Ok(())
    }

    #[test]
    fn wait_readable_reports_which_descriptor_is_ready() -> io::Result<()> {
        let (mut first_tx, first_rx) = UnixStream::pair()?;
        let (_second_tx, second_rx) = UnixStream::pair()?;
        first_tx.write_all(b"x")?;
        let fds = [second_rx.as_raw_fd(), first_rx.as_raw_fd()];
        assert_eq!(
            wait_readable(&fds, Some(Duration::ZERO))?,
            vec![false, true]
        );
        Ok(())
    }

    #[test]
    fn a_hung_up_peer_counts_as_readable() -> io::Result<()> {
        let (tx, rx) = UnixStream::pair()?;
        drop(tx);
        assert_eq!(wait_readable(&[rx.as_raw_fd()], None)?, vec![true]);
        Ok(())
    }
}
