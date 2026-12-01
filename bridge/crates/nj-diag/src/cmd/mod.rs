//! The DIAG command channel: one request, one response, over the modem DIAG command port.
//!
//! The command port is QRTR service 4097, version 1 (on the reference device: node 0, port
//! 35). Requests go out as raw DIAG bytes, without HDLC framing. Every request:
//!
//! 1. passes the outbound check ([`crate::allow::check`]: the IMEI ban and the length rules) before any byte leaves;
//! 2. is written as one datagram;
//! 3. waits at most the request timeout (3 s by default) for a reply that echoes the request
//!    header ([`reply::locate`]). Replies for other requests and unsolicited frames are
//!    dropped and counted.
//!
//! After a request ends without its response (timeout, frame budget, transport error), its
//! reply can still arrive late. Before the next send the channel drains the frames that are
//! queued, at most [`DRAIN_MAX_FRAMES`] frames, and counts them as unrelated. So a late reply is
//! never taken as the answer to a new request with the same opcode. The drain polls with a read
//! limit of zero: it never waits, and an empty queue ends it at once. It runs only after a
//! request that ended without its response.
//!
//! The channel never retries a request on its own. After [`BridgeError::Closed`] (for example
//! a modem restart) the channel closes its transport. Look up the new server and make a new
//! channel, because a restarted modem uses new ports.

pub mod info;
pub mod reply;

use std::time::{Duration, Instant};

use nj_core::{BridgeError, Frame, Transport};
use nj_qrtr::{QrtrTransport, Server, SocketFactory};
use thiserror::Error;

use crate::allow::{self, Refusal};
use crate::cmd::info::{EXT_BUILD_ID, ExtBuildId, VERNO, Verno};
use crate::cmd::reply::Located;

/// The QRTR service number of DIAG.
pub const DIAG_SERVICE: u32 = 4097;

/// The QRTR version of the modem DIAG command port. The version, not the instance, selects
/// the peripheral port.
pub const DIAG_CMD_VERSION: u32 = 1;

/// The default time limit for one request, from the write to the matching reply.
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(3);

/// The shortest request time limit. A shorter limit is raised to this.
pub const MIN_REQUEST_TIMEOUT: Duration = Duration::from_millis(10);

/// The longest request time limit. A longer limit is cut to this.
pub const MAX_REQUEST_TIMEOUT: Duration = Duration::from_secs(30);

/// The most frames one request reads before it gives up. With the deadline, this bounds the
/// work a flood of unrelated frames can cause. A request that reaches it ends with
/// [`DiagError::FrameBudgetExhausted`].
pub const MAX_FRAMES_PER_REQUEST: u32 = 4096;

/// The most queued frames one drain reads before a send.
pub const DRAIN_MAX_FRAMES: u32 = 64;

/// An error from the command channel.
#[derive(Debug, Error)]
#[non_exhaustive]
pub enum DiagError {
    /// The outbound check refused the request. Nothing was sent.
    #[error("request refused: {0}")]
    Refused(#[from] Refusal),

    /// No matching reply came in the time limit.
    #[error("DIAG request 0x{opcode:02X} got no reply in {limit_ms} ms")]
    Timeout {
        /// The request opcode.
        opcode: u8,
        /// The time limit in milliseconds.
        limit_ms: u64,
    },

    /// The request read [`MAX_FRAMES_PER_REQUEST`] frames and none of them was its response.
    #[error("DIAG request 0x{opcode:02X} read {frames} unrelated frames without its reply")]
    FrameBudgetExhausted {
        /// The request opcode.
        opcode: u8,
        /// The number of frames read.
        frames: u32,
    },

    /// The modem answered with a DIAG error code.
    #[error("modem refused DIAG request 0x{opcode:02X} with error code 0x{code:02X}")]
    Rejected {
        /// The request opcode.
        opcode: u8,
        /// The DIAG error code.
        code: u8,
    },

    /// The reply matched the request, but its content is not valid.
    #[error("bad DIAG reply: {0}")]
    BadReply(#[source] BridgeError),

    /// The transport failed or the peer closed it.
    #[error(transparent)]
    Transport(#[from] BridgeError),
}

/// Counters of one channel. All counters saturate.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ChannelStats {
    /// Requests written to the transport.
    pub sent: u64,
    /// Requests that got their response.
    pub responses: u64,
    /// Requests that the modem refused with a DIAG error code.
    pub rejected: u64,
    /// Requests that the outbound check refused.
    pub refused: u64,
    /// Requests that timed out.
    pub timeouts: u64,
    /// Frames that belonged to no pending request.
    pub unrelated: u64,
    /// Frames with a broken wrapper.
    pub malformed: u64,
    /// Requests that ended because they read [`MAX_FRAMES_PER_REQUEST`] frames.
    pub frame_budget_exhausted: u64,
    /// Frames that a drain before a send removed. They are also counted in `unrelated`.
    pub drained: u64,
}

/// A response to one request.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Response {
    bytes: Vec<u8>,
    offset: usize,
    received_ns: i64,
}

impl Response {
    /// The response, starting at the echoed request header.
    pub fn bytes(&self) -> &[u8] {
        &self.bytes
    }

    /// Where the response starts in the raw reply, after the wrappers.
    pub fn offset(&self) -> usize {
        self.offset
    }

    /// The `CLOCK_BOOTTIME` time in nanoseconds when the reply came in.
    pub fn received_ns(&self) -> i64 {
        self.received_ns
    }
}

/// Request and response over one transport to the DIAG command port.
pub struct DiagChannel<T: Transport> {
    transport: T,
    timeout: Duration,
    open: bool,
    /// True when the last request ended without its response, so its reply may still come.
    stale_possible: bool,
    rx: Frame,
    stats: ChannelStats,
}

impl<T: Transport> std::fmt::Debug for DiagChannel<T> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DiagChannel")
            .field("transport", &self.transport.name())
            .field("timeout", &self.timeout)
            .field("open", &self.open)
            .field("stats", &self.stats)
            .finish_non_exhaustive()
    }
}

fn bump(count: &mut u64) {
    *count = count.saturating_add(1);
}

fn millis(limit: Duration) -> u64 {
    u64::try_from(limit.as_millis()).unwrap_or(u64::MAX)
}

/// True when `server` is the modem DIAG command port (service 4097, version 1).
pub fn is_diag_cmd_server(server: &Server) -> bool {
    server.service == DIAG_SERVICE && server.version == DIAG_CMD_VERSION
}

impl DiagChannel<QrtrTransport> {
    /// Makes a closed channel to the DIAG command port `server`, with the default time limit.
    ///
    /// # Errors
    /// [`BridgeError::Unsupported`] when `server` is not service 4097 version 1, or when the
    /// QRTR transport refuses the address.
    pub fn over_qrtr(server: &Server, factory: SocketFactory) -> Result<Self, BridgeError> {
        if !is_diag_cmd_server(server) {
            return Err(BridgeError::Unsupported {
                what: "diag command channel to a server that is not diag service 4097 version 1",
            });
        }
        let transport = QrtrTransport::new(server, factory, REQUEST_TIMEOUT)?;
        Ok(Self::new(transport))
    }
}

impl<T: Transport> DiagChannel<T> {
    /// Makes a channel over `transport` with the default time limit. The channel opens the
    /// transport on the first request.
    pub fn new(transport: T) -> Self {
        Self {
            transport,
            timeout: REQUEST_TIMEOUT,
            open: false,
            stale_possible: false,
            rx: Frame::new(),
            stats: ChannelStats::default(),
        }
    }

    /// Sets the time limit for each request, kept between [`MIN_REQUEST_TIMEOUT`] and
    /// [`MAX_REQUEST_TIMEOUT`].
    #[must_use]
    pub fn with_timeout(mut self, timeout: Duration) -> Self {
        self.timeout = timeout.clamp(MIN_REQUEST_TIMEOUT, MAX_REQUEST_TIMEOUT);
        self
    }

    /// The time limit for each request.
    pub fn timeout(&self) -> Duration {
        self.timeout
    }

    /// The counters of this channel.
    pub fn stats(&self) -> ChannelStats {
        self.stats
    }

    /// The transport.
    pub fn transport(&self) -> &T {
        &self.transport
    }

    /// The transport, for changes that the channel does not make itself.
    pub fn transport_mut(&mut self) -> &mut T {
        &mut self.transport
    }

    /// Closes the transport. Safe to call more than one time. The next request opens it again.
    pub fn close(&mut self) -> Result<(), BridgeError> {
        self.open = false;
        self.transport.close()
    }

    /// Sends one raw DIAG request and returns its response.
    ///
    /// # Errors
    /// * [`DiagError::Refused`]: the outbound check refused the request. Nothing was sent.
    /// * [`DiagError::Timeout`]: no reply echoed the request in the time limit.
    /// * [`DiagError::FrameBudgetExhausted`]: too many unrelated frames came first.
    /// * [`DiagError::Rejected`]: the modem answered with a DIAG error code.
    /// * [`DiagError::Transport`]: the transport failed. After [`BridgeError::Closed`] the
    ///   channel closes the transport.
    pub fn request(&mut self, request: &[u8]) -> Result<Response, DiagError> {
        let entry = match allow::check(request) {
            Ok(entry) => entry,
            Err(refusal) => {
                bump(&mut self.stats.refused);
                return Err(DiagError::Refused(refusal));
            }
        };
        let opcode = entry.opcode;
        let Some(echo) = request.get(..entry.header_len) else {
            bump(&mut self.stats.refused);
            return Err(DiagError::Refused(Refusal::TooShort {
                opcode,
                needed: entry.header_len,
                len: request.len(),
            }));
        };
        // The outbound check checked the frame limit, so this cannot fail. It stays a check.
        let Ok(frame) = Frame::from_bytes(request, 0) else {
            bump(&mut self.stats.refused);
            return Err(DiagError::Refused(Refusal::TooLong {
                opcode,
                len: request.len(),
                limit: nj_core::MAX_FRAME_LEN,
            }));
        };

        if !self.open {
            self.transport.open()?;
            self.open = true;
            // A new connection has no replies to earlier requests.
            self.stale_possible = false;
        }
        if self.stale_possible {
            self.drain()?;
        }
        // Until the response arrives, a late reply to this request is possible.
        self.stale_possible = true;
        if let Err(e) = self.transport.write(&frame) {
            return Err(self.transport_failed(e));
        }
        bump(&mut self.stats.sent);

        let deadline = Instant::now().checked_add(self.timeout);
        let mut frames_left = MAX_FRAMES_PER_REQUEST;
        loop {
            let remaining = match deadline {
                Some(d) => d.saturating_duration_since(Instant::now()),
                None => Duration::ZERO,
            };
            if remaining.is_zero() {
                bump(&mut self.stats.timeouts);
                return Err(DiagError::Timeout {
                    opcode,
                    limit_ms: millis(self.timeout),
                });
            }
            let Some(left) = frames_left.checked_sub(1) else {
                bump(&mut self.stats.frame_budget_exhausted);
                return Err(DiagError::FrameBudgetExhausted {
                    opcode,
                    frames: MAX_FRAMES_PER_REQUEST,
                });
            };
            // The read ends at the request deadline: no shorter slice checks it.
            self.transport.set_read_limit(Some(remaining));
            match self.transport.read(&mut self.rx) {
                Ok(()) => frames_left = left,
                // A transport that cannot take a limit can return earlier. The loop checks the
                // request deadline again.
                Err(BridgeError::Timeout { .. }) => continue,
                Err(e) => return Err(self.transport_failed(e)),
            }
            match reply::locate(self.rx.bytes(), echo) {
                Ok(Located::Response { bytes, offset }) => {
                    bump(&mut self.stats.responses);
                    self.stale_possible = false;
                    return Ok(Response {
                        bytes: bytes.to_vec(),
                        offset,
                        received_ns: self.rx.received_ns(),
                    });
                }
                Ok(Located::Rejected { code }) => {
                    bump(&mut self.stats.rejected);
                    self.stale_possible = false;
                    log::warn!("modem refused DIAG request 0x{opcode:02X}: code 0x{code:02X}");
                    return Err(DiagError::Rejected { opcode, code });
                }
                Ok(Located::Unrelated) => bump(&mut self.stats.unrelated),
                Err(_) => bump(&mut self.stats.malformed),
            }
        }
    }

    /// Sends VERNO (`0x00`) and parses the build dates and baseline.
    ///
    /// # Errors
    /// The errors of [`Self::request`], and [`DiagError::BadReply`] for a response that does
    /// not parse.
    pub fn verno(&mut self) -> Result<Verno, DiagError> {
        let response = self.request(&[VERNO])?;
        info::parse_verno(response.bytes()).map_err(DiagError::BadReply)
    }

    /// Sends EXT_BUILD_ID (`0x7C`) and parses the modem build string.
    ///
    /// # Errors
    /// The errors of [`Self::request`], and [`DiagError::BadReply`] for a response that does
    /// not parse.
    pub fn ext_build_id(&mut self) -> Result<ExtBuildId, DiagError> {
        let response = self.request(&[EXT_BUILD_ID])?;
        info::parse_ext_build_id(response.bytes()).map_err(DiagError::BadReply)
    }

    /// Reads and drops the queued frames: at most [`DRAIN_MAX_FRAMES`], with a read limit of
    /// zero, so it never waits. It stops at the first transport read timeout, which an empty
    /// queue gives at once. Each dropped frame is counted as unrelated and as drained.
    fn drain(&mut self) -> Result<(), DiagError> {
        for _ in 0..DRAIN_MAX_FRAMES {
            self.transport.set_read_limit(Some(Duration::ZERO));
            match self.transport.read(&mut self.rx) {
                Ok(()) => {
                    bump(&mut self.stats.drained);
                    bump(&mut self.stats.unrelated);
                }
                Err(BridgeError::Timeout { .. }) => break,
                Err(e) => return Err(self.transport_failed(e)),
            }
        }
        self.stale_possible = false;
        Ok(())
    }

    /// Closes the transport after a fatal transport error, so the next request opens a new
    /// connection, and returns the error.
    fn transport_failed(&mut self, error: BridgeError) -> DiagError {
        if matches!(
            error,
            BridgeError::Closed { .. } | BridgeError::NotOpen { .. }
        ) {
            self.open = false;
            if let Err(close_err) = self.transport.close() {
                log::warn!("closing the DIAG transport failed: {close_err}");
            }
        }
        DiagError::Transport(error)
    }
}

impl<T: Transport> Drop for DiagChannel<T> {
    fn drop(&mut self) {
        if self.open
            && let Err(e) = self.transport.close()
        {
            log::warn!("closing the DIAG transport failed: {e}");
        }
    }
}
