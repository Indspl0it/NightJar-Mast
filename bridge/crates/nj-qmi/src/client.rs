//! The QMI client of one service.
//!
//! The client is blocking and owns its transport. One reader at a time calls it. It can still
//! keep up to [`MAX_OUTSTANDING`] transactions in flight: [`QmiClient::send`] starts a
//! transaction and returns at once, and [`QmiClient::wait`] reads frames until that
//! transaction has its response or its deadline passes. Responses for other transactions that
//! come in the meantime are kept for their own `wait`. Indications go to their registered
//! handler as soon as they are read.
//!
//! When the transport reports that the service left (for example a modem restart), every
//! outstanding transaction fails with [`QmiError::Closed`] and the client stays closed.
//! Resolve the service again and make a new client, because a restarted modem uses new ports.

use std::time::{Duration, Instant};

use nj_core::{BridgeError, Frame, QmiIndication, RecordTime, Transport};
use nj_qrtr::{QrtrTransport, Server, SocketFactory, Watcher};

use crate::catalog::{MutatingMsg, ReadMsg, WriterKey};
use crate::error::QmiError;
use crate::frame::{MessageKind, QmiMessage, encode_request};
use crate::response::{QmiResponse, QmiResult};
use crate::service::{MODEM_NODE, QmiService, resolve_with_watcher};
use crate::tlv::{Tlv, TlvList};
use crate::txn::{Completion, MAX_OUTSTANDING, Take, TxnTable};

/// The default time limit for one transaction.
pub const DEFAULT_TXN_TIMEOUT: Duration = Duration::from_secs(3);

/// The shortest time limit for one transaction. A shorter limit is raised to this.
pub const MIN_TXN_TIMEOUT: Duration = Duration::from_millis(1);

/// The longest time limit for one transaction. A longer limit is cut to this.
pub const MAX_TXN_TIMEOUT: Duration = Duration::from_secs(30);

/// The largest number of indication handlers per client.
pub const MAX_INDICATION_HANDLERS: usize = 64;

/// A function that gets every indication with one message ID.
pub type IndicationHandler = Box<dyn FnMut(&QmiIndication) + Send>;

/// Why the client dropped a received message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DropReason {
    /// The header or the TLVs break the format rules.
    Malformed,
    /// A response for a transaction that is not outstanding, for example one that timed out.
    Stale,
    /// A response whose message ID is not the one of its transaction.
    MsgMismatch,
    /// A second response for the same transaction.
    Duplicate,
    /// An indication without a registered handler.
    Unhandled,
    /// A request from the service. A service never sends requests to a client.
    UnexpectedKind,
}

/// The messages that the client dropped, per reason.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct QmiDropCounts {
    /// Messages with a bad header or bad TLVs.
    pub malformed: u64,
    /// Responses for transactions that are not outstanding.
    pub stale: u64,
    /// Responses with the wrong message ID.
    pub mismatched: u64,
    /// Second responses for one transaction.
    pub duplicate: u64,
    /// Indications without a handler.
    pub unhandled: u64,
    /// Requests from the service.
    pub unexpected_kind: u64,
}

impl QmiDropCounts {
    /// The sum of all counts.
    pub fn total(&self) -> u64 {
        self.malformed
            .saturating_add(self.stale)
            .saturating_add(self.mismatched)
            .saturating_add(self.duplicate)
            .saturating_add(self.unhandled)
            .saturating_add(self.unexpected_kind)
    }

    fn bump(&mut self, reason: DropReason) {
        let count = match reason {
            DropReason::Malformed => &mut self.malformed,
            DropReason::Stale => &mut self.stale,
            DropReason::MsgMismatch => &mut self.mismatched,
            DropReason::Duplicate => &mut self.duplicate,
            DropReason::Unhandled => &mut self.unhandled,
            DropReason::UnexpectedKind => &mut self.unexpected_kind,
        };
        *count = count.saturating_add(1);
    }
}

/// What one [`QmiClient::pump`] call did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PumpEvent {
    /// No message came in the transport read time limit.
    Idle,
    /// A response was stored for its transaction.
    Response {
        /// The transaction ID.
        txn: u16,
        /// The message ID.
        msg_id: u16,
    },
    /// An indication went to its handler. This is the same record the handler got.
    Indication(QmiIndication),
    /// A message was dropped.
    Dropped(DropReason),
}

/// The blocking QMI client of one service over one transport.
pub struct QmiClient<T: Transport> {
    service: QmiService,
    transport: T,
    txns: TxnTable,
    handlers: Vec<(u16, IndicationHandler)>,
    timeout: Duration,
    frame: Frame,
    drops: QmiDropCounts,
    closed: bool,
    /// True for a client that only listens: a read with no request waiting has no time limit.
    block_idle: bool,
}

impl<T: Transport> std::fmt::Debug for QmiClient<T> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("QmiClient")
            .field("service", &self.service)
            .field("transport", &self.transport.name())
            .field("outstanding", &self.txns.len())
            .field("handlers", &self.handlers.len())
            .field("timeout", &self.timeout)
            .field("drops", &self.drops)
            .field("closed", &self.closed)
            .finish_non_exhaustive()
    }
}

impl QmiClient<QrtrTransport> {
    /// Connects to `service` on the modem node, with the server that a synced watcher reports.
    ///
    /// # Errors
    /// [`QmiError::NoServer`] while the watcher is not synced or the modem node has no such
    /// server. [`QmiError::Transport`] when the socket cannot open.
    pub fn connect(
        service: QmiService,
        watcher: &Watcher,
        factory: SocketFactory,
    ) -> Result<Self, QmiError> {
        let server = resolve_with_watcher(watcher, service).ok_or_else(|| QmiError::NoServer {
            service: service.id(),
        })?;
        Self::connect_to(service, &server, factory)
    }

    /// Connects to one server of `service`.
    ///
    /// # Errors
    /// [`QmiError::NoServer`] when the server is for another service or is not on the modem
    /// node. [`QmiError::Transport`] when the socket cannot open.
    pub fn connect_to(
        service: QmiService,
        server: &Server,
        factory: SocketFactory,
    ) -> Result<Self, QmiError> {
        if server.service != service.id() || server.node != MODEM_NODE {
            return Err(QmiError::NoServer {
                service: service.id(),
            });
        }
        let transport = QrtrTransport::new(server, factory, DEFAULT_TXN_TIMEOUT)?;
        Self::new(service, transport)
    }
}

impl<T: Transport> QmiClient<T> {
    /// Makes a client for `service` and opens the transport. The transaction time limit is
    /// [`DEFAULT_TXN_TIMEOUT`].
    ///
    /// # Errors
    /// [`QmiError::Transport`] when the transport cannot open.
    pub fn new(service: QmiService, mut transport: T) -> Result<Self, QmiError> {
        transport.open()?;
        Ok(Self {
            service,
            transport,
            txns: TxnTable::new(),
            handlers: Vec::new(),
            timeout: DEFAULT_TXN_TIMEOUT,
            frame: Frame::new(),
            drops: QmiDropCounts::default(),
            closed: false,
            block_idle: false,
        })
    }

    /// Sets the transaction time limit, kept between [`MIN_TXN_TIMEOUT`] and
    /// [`MAX_TXN_TIMEOUT`]. It applies to transactions that start after the call.
    #[must_use]
    pub fn with_timeout(mut self, timeout: Duration) -> Self {
        self.timeout = timeout.clamp(MIN_TXN_TIMEOUT, MAX_TXN_TIMEOUT);
        self
    }

    /// The service of this client.
    pub fn service(&self) -> QmiService {
        self.service
    }

    /// The transaction time limit.
    pub fn timeout(&self) -> Duration {
        self.timeout
    }

    /// The number of outstanding transactions.
    pub fn outstanding(&self) -> usize {
        self.txns.len()
    }

    /// The messages that the client dropped.
    pub fn drops(&self) -> QmiDropCounts {
        self.drops
    }

    /// True after the service closed or [`QmiClient::close`] was called.
    pub fn is_closed(&self) -> bool {
        self.closed
    }

    /// The transport.
    pub fn transport(&self) -> &T {
        &self.transport
    }

    /// Sends a read request and waits for its response.
    ///
    /// The response is returned also when its result is a failure. Use
    /// [`QmiResponse::ok`] to turn a failure into an error.
    ///
    /// # Errors
    /// See [`QmiClient::send`] and [`QmiClient::wait`].
    pub fn request(&mut self, msg: ReadMsg, tlvs: &[Tlv<'_>]) -> Result<QmiResponse, QmiError> {
        let txn = self.send(msg, tlvs)?;
        self.wait(txn)
    }

    /// Sends a read request and returns its transaction ID at once.
    ///
    /// # Errors
    /// - [`QmiError::Refused`] when the message belongs to another service.
    /// - [`QmiError::Busy`] when [`MAX_OUTSTANDING`] transactions are outstanding.
    /// - [`QmiError::Closed`] when the client is closed.
    /// - [`QmiError::Transport`] when the request cannot be encoded or written.
    pub fn send(&mut self, msg: ReadMsg, tlvs: &[Tlv<'_>]) -> Result<u16, QmiError> {
        if msg.service() != self.service {
            return Err(QmiError::Refused {
                service: self.service.id(),
                msg_id: msg.msg_id(),
                reason: "message belongs to another service",
            });
        }
        self.start(msg.msg_id(), tlvs)
    }

    /// Sends a mutating request and returns its transaction ID at once. Only the holder of the
    /// writer key, the guarded writer, can call this.
    ///
    /// # Errors
    /// The same as [`QmiClient::send`].
    pub fn send_mutating(
        &mut self,
        _key: &WriterKey,
        msg: MutatingMsg,
        tlvs: &[Tlv<'_>],
    ) -> Result<u16, QmiError> {
        if msg.service() != self.service {
            return Err(QmiError::Refused {
                service: self.service.id(),
                msg_id: msg.msg_id(),
                reason: "message belongs to another service",
            });
        }
        self.start(msg.msg_id(), tlvs)
    }

    fn start(&mut self, msg_id: u16, tlvs: &[Tlv<'_>]) -> Result<u16, QmiError> {
        self.ensure_open()?;
        let now = Instant::now();
        self.txns.expire(now);
        let txn = self
            .txns
            .begin(msg_id, now, self.timeout)
            .ok_or_else(|| QmiError::Busy {
                service: self.service.id(),
                limit: MAX_OUTSTANDING,
            })?;
        let frame = match encode_request(txn, msg_id, tlvs) {
            Ok(frame) => frame,
            Err(e) => {
                self.txns.cancel(txn);
                return Err(QmiError::Transport(e));
            }
        };
        if let Err(e) = self.transport.write(&frame) {
            self.txns.cancel(txn);
            return Err(self.transport_error(e));
        }
        Ok(txn)
    }

    /// Reads frames until transaction `txn` has its response, its deadline passes, or the
    /// service closes. The slot is free when this returns.
    ///
    /// # Errors
    /// - [`QmiError::Timeout`] when no response came in the time limit.
    /// - [`QmiError::Closed`] when the service closed.
    /// - [`QmiError::UnknownTxn`] when the client has no record of `txn`.
    /// - [`QmiError::Transport`] when the response is malformed or a read fails. The
    ///   transaction stays outstanding after a read failure, until its deadline.
    pub fn wait(&mut self, txn: u16) -> Result<QmiResponse, QmiError> {
        loop {
            match self.txns.take(txn, Instant::now()) {
                Take::Ready(outcome) => return outcome,
                Take::Expired { msg_id } => {
                    return Err(QmiError::Timeout {
                        service: self.service.id(),
                        msg_id,
                        limit_ms: u64::try_from(self.timeout.as_millis()).unwrap_or(u64::MAX),
                    });
                }
                Take::Unknown => {
                    return Err(if self.closed {
                        QmiError::Closed {
                            service: self.service.id(),
                        }
                    } else {
                        QmiError::UnknownTxn { txn }
                    });
                }
                Take::Pending => {}
            }
            self.pump()?;
        }
    }

    /// Frees timed-out slots, then reads one frame and handles it: a response is stored for
    /// its transaction, an indication goes to its handler, anything else is dropped and
    /// counted.
    ///
    /// # Errors
    /// [`QmiError::Closed`] when the service closed or the client is closed.
    /// [`QmiError::Transport`] for any other transport failure.
    pub fn pump(&mut self) -> Result<PumpEvent, QmiError> {
        self.ensure_open()?;
        let now = Instant::now();
        self.txns.expire(now);
        // A read ends at the earliest deadline of a request that waits for its answer. With no
        // request waiting, a listening client (see `set_block_idle`) reads with no limit, and the
        // waker ends the read.
        match self.txns.next_deadline() {
            Some(deadline) => self
                .transport
                .set_read_limit(Some(deadline.saturating_duration_since(now))),
            None if self.block_idle => self.transport.set_read_limit(None),
            None => {}
        }
        let mut frame = std::mem::take(&mut self.frame);
        let result = match self.transport.read(&mut frame) {
            Ok(()) => Ok(self.dispatch(&frame)),
            Err(BridgeError::Timeout { .. }) => Ok(PumpEvent::Idle),
            Err(e) if e.is_input_error() => Ok(self.dropped(DropReason::Malformed)),
            Err(e) => Err(self.transport_error(e)),
        };
        self.frame = frame;
        result
    }

    /// Makes a read with no request waiting block until a message comes or the waker is called,
    /// with no time limit. For a client that only listens for indications. A request and a
    /// blocked read cannot overlap: both need `&mut self`, so a request is always sent before
    /// the next read, and that read takes its limit from the request deadline.
    pub fn set_block_idle(&mut self, block: bool) {
        self.block_idle = block;
    }

    /// A handle that ends a blocked read from another thread (see [`Transport::waker`]).
    pub fn waker(&self) -> Option<nj_core::WakeFn> {
        self.transport.waker()
    }

    /// Registers the handler for indications with `msg_id`. A handler that is already there
    /// for the same ID is replaced.
    ///
    /// # Errors
    /// [`QmiError::TooManyHandlers`] when [`MAX_INDICATION_HANDLERS`] other IDs have handlers.
    pub fn register_indication(
        &mut self,
        msg_id: u16,
        handler: IndicationHandler,
    ) -> Result<(), QmiError> {
        if let Some(entry) = self.handlers.iter_mut().find(|(id, _)| *id == msg_id) {
            entry.1 = handler;
            return Ok(());
        }
        if self.handlers.len() >= MAX_INDICATION_HANDLERS {
            return Err(QmiError::TooManyHandlers {
                limit: MAX_INDICATION_HANDLERS,
            });
        }
        self.handlers.push((msg_id, handler));
        Ok(())
    }

    /// Removes the handler for `msg_id`. Returns false when there was none.
    pub fn unregister_indication(&mut self, msg_id: u16) -> bool {
        let before = self.handlers.len();
        self.handlers.retain(|(id, _)| *id != msg_id);
        self.handlers.len() != before
    }

    /// Closes the client and the transport. Every outstanding transaction is dropped. Safe to
    /// call more than one time.
    pub fn close(&mut self) {
        self.mark_closed();
    }

    fn ensure_open(&self) -> Result<(), QmiError> {
        if self.closed {
            return Err(QmiError::Closed {
                service: self.service.id(),
            });
        }
        Ok(())
    }

    fn mark_closed(&mut self) {
        let dropped = self.txns.clear();
        if !self.closed && dropped > 0 {
            log::warn!(
                "qmi {}: closed with {dropped} outstanding transactions",
                self.service.name()
            );
        }
        self.closed = true;
        if let Err(e) = self.transport.close() {
            log::warn!("qmi {}: transport close failed: {e}", self.service.name());
        }
    }

    fn transport_error(&mut self, e: BridgeError) -> QmiError {
        if matches!(e, BridgeError::Closed { .. }) {
            log::warn!("qmi {}: service closed", self.service.name());
            self.mark_closed();
            return QmiError::Closed {
                service: self.service.id(),
            };
        }
        QmiError::Transport(e)
    }

    fn dropped(&mut self, reason: DropReason) -> PumpEvent {
        self.drops.bump(reason);
        PumpEvent::Dropped(reason)
    }

    fn dispatch(&mut self, frame: &Frame) -> PumpEvent {
        let Ok(msg) = QmiMessage::decode(frame.bytes()) else {
            return self.dropped(DropReason::Malformed);
        };
        match msg.kind {
            MessageKind::Response => self.on_response(&msg, frame.received_ns()),
            MessageKind::Indication => self.on_indication(&msg, frame.received_ns()),
            MessageKind::Request => self.dropped(DropReason::UnexpectedKind),
        }
    }

    fn on_response(&mut self, msg: &QmiMessage<'_>, received_ns: i64) -> PumpEvent {
        let service = self.service;
        let outcome = TlvList::parse(msg.tlvs).and_then(|tlvs| {
            let result = QmiResult::from_tlvs(&tlvs)?;
            Ok(QmiResponse {
                service,
                txn: msg.txn,
                msg_id: msg.msg_id,
                result,
                tlvs,
                received_ns,
            })
        });
        let malformed = outcome.is_err();
        match self
            .txns
            .complete(msg.txn, msg.msg_id, outcome.map_err(QmiError::from))
        {
            Completion::Stored => {
                if malformed {
                    // The waiting caller gets the decode error. Count it as well.
                    self.drops.bump(DropReason::Malformed);
                }
                PumpEvent::Response {
                    txn: msg.txn,
                    msg_id: msg.msg_id,
                }
            }
            Completion::Unknown => self.dropped(DropReason::Stale),
            Completion::MsgMismatch => self.dropped(DropReason::MsgMismatch),
            Completion::Duplicate => self.dropped(DropReason::Duplicate),
        }
    }

    fn on_indication(&mut self, msg: &QmiMessage<'_>, received_ns: i64) -> PumpEvent {
        if TlvList::parse(msg.tlvs).is_err() {
            return self.dropped(DropReason::Malformed);
        }
        let Some((_, handler)) = self.handlers.iter_mut().find(|(id, _)| *id == msg.msg_id) else {
            return self.dropped(DropReason::Unhandled);
        };
        let mut record = QmiIndication::new(RecordTime::received(received_ns));
        record.service = self.service.id_u8();
        record.txn = msg.txn;
        record.message_id = msg.msg_id;
        record.tlvs = msg.tlvs.to_vec();
        handler(&record);
        PumpEvent::Indication(record)
    }
}
