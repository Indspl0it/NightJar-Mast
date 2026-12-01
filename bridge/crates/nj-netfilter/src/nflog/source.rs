//! The NFLOG transport over a byte source: binds the NightJar log groups and reads one netlink
//! datagram per frame.
//!
//! The real byte source is the `NETLINK_NETFILTER` socket of the bridge socket crate; tests use
//! an in-memory source. The transport sends only the fixed bind, copy-mode and unbind requests
//! of [`super::netlink`]. A wait for a configuration answer has a time limit. The read of logged
//! packets has none: it blocks until the kernel sends one or the shutdown calls the waker. Every
//! datagram is capped at [`nj_core::MAX_FRAME_LEN`].

use std::time::Duration;

use nj_core::{BridgeError, Frame, MAX_FRAME_LEN, Transport, WakeFn};

use super::netlink::{
    NLMSG_ERROR, bind_request, copy_mode_request, error_code, split_messages, unbind_request,
};
use super::{HEADER_COPY_RANGE, NflogGroups, TRANSPORT_NAME};

/// The time limit of the answer to one configuration request.
pub const ACK_TIMEOUT: Duration = Duration::from_secs(2);

/// The most datagrams read while the transport waits for one answer. Logged packets that come
/// in that time are dropped and counted.
pub const MAX_DATAGRAMS_PER_ACK: usize = 16;

/// The most dropped datagrams (cut off or overrun) in one read before the read gives up.
pub const MAX_DROPS_PER_READ: usize = 8;

/// What one receive from the byte source gave.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Received {
    /// The bytes copied into the buffer. Never more than the buffer length.
    pub len: usize,
    /// True when the datagram was longer than the buffer.
    pub truncated: bool,
    /// True when the kernel dropped messages; `len` is then 0.
    pub overrun: bool,
    /// The `CLOCK_BOOTTIME` time in nanoseconds of the receive.
    pub received_ns: i64,
}

/// A netlink byte source of the netfilter subsystem.
pub trait NetlinkSource: Send {
    /// Sends one request to the kernel.
    ///
    /// # Errors
    /// A [`BridgeError`] when the request was not sent.
    fn send(&mut self, bytes: &[u8]) -> Result<(), BridgeError>;

    /// Receives one datagram from the kernel into `buf`, and waits at most `timeout`.
    ///
    /// # Errors
    /// [`BridgeError::Timeout`] when nothing came in time; other errors when the source failed.
    fn recv(&mut self, buf: &mut [u8], timeout: Duration) -> Result<Received, BridgeError>;

    /// Receives one datagram. With `timeout` of `None` the wait has no limit: it ends with a
    /// datagram or with the [`waker`](Self::waker), which gives [`BridgeError::Timeout`]. The
    /// default is for a source with no waker (a test source): it waits [`ACK_TIMEOUT`].
    ///
    /// # Errors
    /// The errors of [`NetlinkSource::recv`].
    fn recv_until(
        &mut self,
        buf: &mut [u8],
        timeout: Option<Duration>,
    ) -> Result<Received, BridgeError> {
        self.recv(buf, timeout.unwrap_or(ACK_TIMEOUT))
    }

    /// A handle that ends a blocked [`recv_until`](Self::recv_until) from another thread.
    fn waker(&self) -> Option<WakeFn> {
        None
    }
}

/// Opens a new byte source.
pub type SourceFactory<S> = Box<dyn FnMut() -> Result<S, BridgeError> + Send>;

/// What the transport dropped since it was made.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct TransportStats {
    /// Datagrams longer than the buffer. Dropped.
    pub truncated: u64,
    /// Kernel overruns: log messages that the kernel dropped.
    pub overruns: u64,
    /// Datagrams read while waiting for a configuration answer. Dropped.
    pub skipped_during_setup: u64,
}

/// The NFLOG transport. See the module comment.
pub struct NflogTransport<S: NetlinkSource> {
    factory: SourceFactory<S>,
    source: Option<S>,
    buf: Vec<u8>,
    seq: u32,
    stats: TransportStats,
    groups: NflogGroups,
}

impl<S: NetlinkSource> NflogTransport<S> {
    /// A closed transport that opens its source with `factory`.
    pub fn new(factory: SourceFactory<S>) -> Self {
        Self {
            factory,
            source: None,
            buf: Vec::new(),
            seq: 0,
            stats: TransportStats::default(),
            groups: NflogGroups::GENERIC,
        }
    }

    /// A closed transport that binds `groups` and not the generic groups.
    pub fn with_groups(factory: SourceFactory<S>, groups: NflogGroups) -> Self {
        let mut transport = Self::new(factory);
        transport.groups = groups;
        transport
    }

    /// What the transport dropped since it was made.
    pub fn stats(&self) -> TransportStats {
        self.stats
    }

    fn next_seq(&mut self) -> u32 {
        self.seq = self.seq.wrapping_add(1);
        self.seq
    }

    /// Sends one configuration request and waits for its acknowledgement.
    fn configure(&mut self, request: &[u8], seq: u32) -> Result<(), BridgeError> {
        let Some(source) = self.source.as_mut() else {
            return Err(BridgeError::NotOpen {
                name: TRANSPORT_NAME,
            });
        };
        source.send(request)?;
        for _ in 0..MAX_DATAGRAMS_PER_ACK {
            let got = source.recv(&mut self.buf, ACK_TIMEOUT)?;
            let bytes = self.buf.get(..got.len).unwrap_or_default();
            let mut messages = Vec::new();
            // A bad datagram here is no answer; the wait goes on.
            let _ = split_messages(bytes, &mut messages);
            let answer = messages
                .iter()
                .find(|m| m.msg_type == NLMSG_ERROR && m.seq == seq)
                .map(|m| error_code(m.payload));
            match answer {
                Some(Some(0)) => return Ok(()),
                Some(_) => {
                    return Err(BridgeError::Malformed {
                        what: "netfilter log configuration",
                        detail: "the kernel refused the request",
                    });
                }
                None => {
                    self.stats.skipped_during_setup =
                        self.stats.skipped_during_setup.saturating_add(1);
                }
            }
        }
        Err(BridgeError::Timeout {
            op: "netfilter log configuration",
            limit_ms: u64::try_from(ACK_TIMEOUT.as_millis()).unwrap_or(u64::MAX),
        })
    }
}

impl<S: NetlinkSource> Transport for NflogTransport<S> {
    fn name(&self) -> &'static str {
        TRANSPORT_NAME
    }

    /// Opens the source, binds each NightJar log group and asks for the headers only. Any
    /// failure closes the source again.
    fn open(&mut self) -> Result<(), BridgeError> {
        if self.source.is_some() {
            return Ok(());
        }
        self.buf = vec![0; MAX_FRAME_LEN];
        self.source = Some((self.factory)()?);
        for group in self.groups.bound() {
            let seq = self.next_seq();
            let bound = self.configure(&bind_request(group, seq), seq);
            let seq = self.next_seq();
            let mode = bound.and_then(|()| {
                self.configure(&copy_mode_request(group, HEADER_COPY_RANGE, seq), seq)
            });
            if let Err(err) = mode {
                self.source = None;
                return Err(err);
            }
        }
        Ok(())
    }

    /// Reads one datagram. Cut-off datagrams and kernel overruns are counted and skipped, at
    /// most [`MAX_DROPS_PER_READ`] times; then the read ends with a timeout.
    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        let Some(source) = self.source.as_mut() else {
            return Err(BridgeError::NotOpen {
                name: TRANSPORT_NAME,
            });
        };
        frame.clear();
        for _ in 0..MAX_DROPS_PER_READ {
            // No time limit: the kernel sends a packet, or the shutdown calls the waker.
            let got = source.recv_until(&mut self.buf, None)?;
            if got.overrun {
                self.stats.overruns = self.stats.overruns.saturating_add(1);
                continue;
            }
            if got.truncated {
                self.stats.truncated = self.stats.truncated.saturating_add(1);
                continue;
            }
            let bytes = self.buf.get(..got.len).unwrap_or_default();
            frame.extend(bytes)?;
            frame.set_received_ns(got.received_ns);
            return Ok(());
        }
        Err(BridgeError::Timeout {
            op: "nflog read",
            limit_ms: 0,
        })
    }

    fn waker(&self) -> Option<WakeFn> {
        self.source.as_ref().and_then(|source| source.waker())
    }

    /// The transport writes nothing: configuration runs in `open` only.
    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported {
            what: "writes on the nflog transport",
        })
    }

    /// Unbinds the groups (best effort) and closes the source. Closing the socket also unbinds.
    fn close(&mut self) -> Result<(), BridgeError> {
        if let Some(mut source) = self.source.take() {
            for group in self.groups.bound() {
                let seq = self.seq.wrapping_add(1);
                self.seq = seq;
                // Best effort: the kernel drops the binding with the socket anyway.
                let _ = source.send(&unbind_request(group, seq));
            }
        }
        Ok(())
    }
}
