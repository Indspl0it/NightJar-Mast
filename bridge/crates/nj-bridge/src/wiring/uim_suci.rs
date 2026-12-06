//! Wiring of the SIM identity concealment read (SUCI settings of the USIM).
//!
//! On 5G standalone the phone hides the permanent SIM identity inside a concealed identity
//! (SUCI). A SIM that allows only the null scheme gives no protection: the identity goes out in
//! clear. [`register`] adds three things on the normal pipeline path:
//!
//! * Two transports, `qmi-uim-sub0` and `qmi-uim-sub1`. Each opens its own UIM client on the
//!   modem node, turns the card status indication on for that client only, reads the card
//!   status once, and reads the SIM files when a USIM of its subscription is ready: first the
//!   USIM service table (`EF_UST`), then, when the table lists the SUCI services 124 or 125, the
//!   SUCI settings (`EF_SUCI_Calc_Info`). The two reads become one frame. After that the client
//!   only listens. A card status indication that turns a USIM ready (a new SIM, a SIM that came
//!   back, a refresh) gives one more read. An indication that leaves the state as it was gives
//!   nothing. The UIM server comes from QRTR discovery at every open, so a modem restart gets a
//!   fresh lookup.
//! * The `qmi-uim` decoder. It turns those frames into [`Record::Qmi`] records with the
//!   subscription of the client.
//! * The `qmi-uim-suci` normalizer. It turns a record into one `SuciProvisioning` event.
//!
//! Every request is a read. Nothing here changes the SIM, the modem or any setting: the card
//! status selection belongs to the client socket and ends with it. No timer: the reads run at
//! the set-up and at a card status indication. A firmware that refuses the indication still gets
//! the first read, then the transport stays idle until the next modem restart.
//!
//! What counts as unknown. The normalizer makes an event only from a complete answer: a service
//! table that lists a SUCI service, a settings file that decodes, and a scheme that the phone
//! can use. A SIM without SUCI services, a file that cannot be read, a file that is empty and a
//! list with no usable scheme all give no event. The app shows "unknown" then. Default values
//! never read as "off".
//!
//! Frame layout between the transport and the decoder (inside this file only):
//! `u8 subscription | u16 message id (LE) | TLV area`. The message ID is [`MSG_SUCI_READ`], a
//! number of the bridge and not a modem message. The TLV area has the service table (type 1)
//! and the SUCI settings (type 2, only when the table lists a SUCI service).

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use log::{error, info, warn};
use nj_core::{
    BridgeError, ChangeHub, Decoder, Frame, Normalize, NormalizeContext, QmiIndication, Record,
    RecordTime, Transport, Wait,
};
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::suci_provisioning::CalcOn;
use nj_proto::v1::{Confidence, NormalizedEvent, Source, SuciProvisioning};
use nj_qmi::uim::{
    self, CardStatus, ReadResult, UimFile, UimSession, decode_suci_calc_info,
    ust_service_available,
};
use nj_qmi::{
    FailureKind, PumpEvent, QmiClient, QmiError, QmiService, TlvList, classify_failure,
    resolve_on_modem,
};
use nj_qrtr::{DEFAULT_LOOKUP_TIMEOUT, QrtrSocket, QrtrTransport, lookup_service};
use nj_remoteproc::ModemWatch;

use super::wiring_qrtr::{ServiceLookup, resolve_service};
use super::{DecoderEntry, Registry, TransportEntry};

/// The transport of the primary subscription.
const TRANSPORT_SUB0: &str = "qmi-uim-sub0";
/// The transport of the secondary subscription.
const TRANSPORT_SUB1: &str = "qmi-uim-sub1";
/// The decoder name.
const DECODER_NAME: &str = "qmi-uim";
/// The normalizer name.
const NORMALIZER_NAME: &str = "qmi-uim-suci";

/// The backend name of the events: QMI is the Qualcomm modem interface.
const BACKEND: &str = "qualcomm";

/// The message ID of the frames of this file. It is a number of the bridge: no UIM message has
/// it, so a record of this file never looks like a modem indication.
const MSG_SUCI_READ: u16 = 0xF001;

/// The length of the frame header: subscription and message ID.
const FRAME_HEADER_LEN: usize = 3;

/// TLV type of the service table in a frame.
const TLV_UST: u8 = 0x01;
/// TLV type of the SUCI settings in a frame.
const TLV_SUCI_INFO: u8 = 0x02;

/// The sequence number of the next event, for the whole process.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

/// The subscriptions whose refusal was already logged, so each refusal is logged one time.
static LOGGED_REFUSALS: Mutex<[bool; 2]> = Mutex::new([false; 2]);

/// Registers the transports, the decoder and the normalizer.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_transport(TransportEntry {
        name: TRANSPORT_SUB0,
        factory: open_sub0,
        codec: None,
        nominal_ns_per_tick: 1.0,
    });
    registry.add_transport(TransportEntry {
        name: TRANSPORT_SUB1,
        factory: open_sub1,
        codec: None,
        nominal_ns_per_tick: 1.0,
    });
    registry.add_decoder(DecoderEntry {
        name: DECODER_NAME,
        transports: &[TRANSPORT_SUB0, TRANSPORT_SUB1],
        factory: make_decoder,
    });
    registry.add_normalizer(NORMALIZER_NAME, make_normalizer);
}

/// The hub that wakes a refused transport of one subscription: it is notified at each modem
/// restart and closed at the shutdown. One hub for each subscription, made on first use, so a
/// reconnect adds no link.
fn refusal_hub(subscription: u8) -> Arc<ChangeHub> {
    static HUBS: [OnceLock<Arc<ChangeHub>>; 2] = [OnceLock::new(), OnceLock::new()];
    let make = || {
        let hub = Arc::new(ChangeHub::new());
        ModemWatch::global().restart_hub().link(Arc::clone(&hub));
        crate::uevents::close_at_shutdown(Arc::clone(&hub));
        hub
    };
    match HUBS.get(usize::from(subscription)) {
        Some(slot) => Arc::clone(slot.get_or_init(make)),
        None => Arc::new(ChangeHub::new()),
    }
}

/// The wake of the client socket of each subscription. The shutdown calls both, which ends the
/// read of a listening client that has no time limit.
static UIM_WAKE: [crate::uevents::WakeSlot; 2] = [
    crate::uevents::WakeSlot::new(),
    crate::uevents::WakeSlot::new(),
];

fn uim_wake(subscription: u8) -> Option<&'static crate::uevents::WakeSlot> {
    UIM_WAKE.get(usize::from(subscription))
}

fn open_sub0() -> Result<Box<dyn Transport>, BridgeError> {
    crate::backend::set_active(BACKEND);
    Ok(Box::new(UimSuciTransport::new(
        TRANSPORT_SUB0,
        0,
        Box::new(connect_uim),
        refusal_hub(0),
    )))
}

fn open_sub1() -> Result<Box<dyn Transport>, BridgeError> {
    crate::backend::set_active(BACKEND);
    Ok(Box::new(UimSuciTransport::new(
        TRANSPORT_SUB1,
        1,
        Box::new(connect_uim),
        refusal_hub(1),
    )))
}

/// Finds the UIM server on the modem node and opens a client to it.
///
/// The server comes from the map of the QRTR watcher, so a failed attempt costs no socket and
/// no lookup. A UIM service that is not there yet gives [`BridgeError::Waiting`]: the reader
/// then blocks until UIM is added on the modem node. Only when no watcher runs does this ask the
/// name service itself.
fn connect_uim() -> Result<QmiClient<QrtrTransport>, BridgeError> {
    let service = QmiService::Uim;
    let waiting = BridgeError::Waiting {
        service: service.id(),
    };
    let server = match resolve_service(service) {
        ServiceLookup::Found(server) => server,
        ServiceLookup::Absent => return Err(waiting),
        ServiceLookup::NoWatcher => {
            let result = lookup_service(service.id(), DEFAULT_LOOKUP_TIMEOUT)?;
            // A missing server is an error that waits for the next device event, not
            // `Waiting`: with no watcher nobody notifies the service hub.
            resolve_on_modem(&result.map, service).ok_or(BridgeError::Unsupported {
                what: "qmi uim service is not on the modem node",
            })?
        }
    };
    QmiClient::connect_to(service, &server, QrtrSocket::factory()).map_err(into_bridge)
}

/// Turns a client error into a transport error for the reader loop.
fn into_bridge(err: QmiError) -> BridgeError {
    match err {
        QmiError::Transport(inner) => inner,
        QmiError::Timeout { limit_ms, .. } => BridgeError::Timeout {
            op: "qmi uim request",
            limit_ms,
        },
        QmiError::Closed { .. } => BridgeError::Closed { name: "qmi uim" },
        _ => BridgeError::Unsupported {
            what: "qmi uim client error",
        },
    }
}

/// Opens a UIM client. Tests give a fake.
type Connect<T> = Box<dyn Fn() -> Result<QmiClient<T>, BridgeError> + Send>;

/// The state of one subscription transport.
enum State<T: Transport> {
    /// Not open.
    Closed,
    /// The client gets card status indications.
    Listening(QmiClient<T>),
    /// The firmware refused the card status indication. The transport stays idle until the next
    /// modem restart (the wake hub is notified), then it tries once more. The value is the
    /// epoch of the wake hub at the refusal, so a restart that came since is not lost.
    Refused(u64),
}

/// The answer of the SIM reads of one SIM load: the TLV area of the frame and its receive time.
#[derive(Debug, Clone, PartialEq, Eq)]
struct SuciRead {
    area: Vec<u8>,
    received_ns: i64,
}

/// One UIM client for one subscription.
struct UimSuciTransport<T: Transport> {
    name: &'static str,
    subscription: u8,
    connect: Connect<T>,
    state: State<T>,
    /// The answer of a read, given by the next read of the transport. `None` when nothing waits.
    pending: Option<SuciRead>,
    /// The "a USIM is ready" key (see [`CardStatus::usim_ready_key`]) at the last card status.
    /// `None` when no USIM of this subscription was ready.
    last_ready: Option<Vec<u8>>,
    /// Wakes a refused transport: notified at a modem restart, closed at the shutdown.
    wake: Arc<ChangeHub>,
}

impl<T: Transport> UimSuciTransport<T> {
    fn new(
        name: &'static str,
        subscription: u8,
        connect: Connect<T>,
        wake: Arc<ChangeHub>,
    ) -> Self {
        Self {
            name,
            subscription,
            connect,
            state: State::Closed,
            pending: None,
            last_ready: None,
            wake,
        }
    }

    /// Turns the card status indication on, reads the card status and, when a USIM is ready,
    /// the SIM files. Returns the client, or the reason for a refusal of the indication.
    fn set_up(
        &mut self,
        mut client: QmiClient<T>,
    ) -> Result<Result<QmiClient<T>, String>, BridgeError> {
        client
            .register_indication(uim::IND_STATUS_CHANGE, Box::new(|_: &QmiIndication| {}))
            .map_err(into_bridge)?;
        let registration = uim::register_card_status(&mut client).map_err(into_bridge)?;
        let refusal = registration
            .ok()
            .err()
            .map(|err| format!("card status indication refused: {err}"));
        // The first read comes also when the indication is refused: it is the only read then.
        let status = uim::get_card_status(&mut client).map_err(into_bridge)?;
        match status.ok() {
            Err(err) => warn!("{}: the card status read failed: {err}", self.name),
            Ok(_) => match CardStatus::from_response(&status) {
                Ok(card_status) => {
                    self.pending = refresh(
                        self.name,
                        self.subscription,
                        &mut self.last_ready,
                        &mut client,
                        &card_status,
                    )?;
                }
                Err(err) => warn!("{}: the card status did not decode: {err}", self.name),
            },
        }
        match refusal {
            Some(reason) => {
                client.close();
                Ok(Err(reason))
            }
            None => Ok(Ok(client)),
        }
    }

    fn log_refusal(&self, reason: &str) {
        let mut logged = LOGGED_REFUSALS
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        match logged.get_mut(usize::from(self.subscription)) {
            Some(seen) if *seen => {}
            Some(seen) => {
                *seen = true;
                warn!(
                    "{}: {reason}; a SIM change gives no new SUCI read until the modem restarts",
                    self.name
                );
            }
            None => warn!("{}: {reason}", self.name),
        }
    }

    /// Gives the waiting answer as a frame. False when none waits.
    fn fill_pending(&mut self, frame: &mut Frame) -> Result<bool, BridgeError> {
        match self.pending.take() {
            Some(read) => {
                fill_frame(frame, self.subscription, &read)?;
                Ok(true)
            }
            None => Ok(false),
        }
    }
}

/// Puts one answer into a frame.
fn fill_frame(frame: &mut Frame, subscription: u8, read: &SuciRead) -> Result<(), BridgeError> {
    frame.extend(&[subscription])?;
    frame.extend(&MSG_SUCI_READ.to_le_bytes())?;
    frame.extend(&read.area)?;
    frame.set_received_ns(read.received_ns);
    Ok(())
}

/// The "nothing to give" answer of a read: the reader loop goes on without a frame.
fn idle(op: &'static str) -> BridgeError {
    BridgeError::Timeout { op, limit_ms: 0 }
}

/// Decides from a card status whether the SIM files must be read, and reads them.
///
/// A read happens when a USIM of the subscription is ready and the "ready" key differs from the
/// last one. The key is stored first, so a failed read is not repeated until the next change of
/// the card status: no retry. Returns the answer, or `None` when no read was needed or the SIM
/// gave no complete answer.
fn refresh<T: Transport>(
    name: &str,
    subscription: u8,
    last_ready: &mut Option<Vec<u8>>,
    client: &mut QmiClient<T>,
    status: &CardStatus,
) -> Result<Option<SuciRead>, BridgeError> {
    let key = status.usim_ready_key(subscription);
    if key == *last_ready {
        return Ok(None);
    }
    *last_ready = key.clone();
    if key.is_none() {
        info!("{name}: no ready USIM for this subscription");
        return Ok(None);
    }
    read_suci_files(name, subscription, client)
}

/// The provisioning session of a subscription.
fn session_of(subscription: u8) -> Option<UimSession> {
    match subscription {
        0 => Some(UimSession::PrimaryGw),
        1 => Some(UimSession::SecondaryGw),
        _ => None,
    }
}

/// Reads the service table and, when it lists a SUCI service, the SUCI settings.
fn read_suci_files<T: Transport>(
    name: &str,
    subscription: u8,
    client: &mut QmiClient<T>,
) -> Result<Option<SuciRead>, BridgeError> {
    let Some(session) = session_of(subscription) else {
        return Ok(None);
    };
    let Some((ust, mut received_ns)) = read_file(name, client, session, &uim::ef_ust(), "EF_UST")?
    else {
        return Ok(None);
    };
    let privacy = ust_service_available(&ust, uim::UST_SERVICE_SUCI_PRIVACY);
    let on_usim = ust_service_available(&ust, uim::UST_SERVICE_SUCI_ON_USIM);
    if !privacy && !on_usim {
        info!("{name}: the SIM does not list SUCI settings; the identity concealment stays unknown");
        return Ok(None);
    }
    let mut area = Vec::new();
    push_tlv(&mut area, TLV_UST, &ust)?;
    if let Some((info, at)) = read_file(
        name,
        client,
        session,
        &uim::ef_suci_calc_info(),
        "EF_SUCI_Calc_Info",
    )? {
        push_tlv(&mut area, TLV_SUCI_INFO, &info)?;
        received_ns = at;
    }
    Ok(Some(SuciRead { area, received_ns }))
}

/// Reads one transparent file. Returns the bytes and the receive time, or `None` when the card
/// or the modem refused the read (logged) or the answer did not parse. A time-out or a closed
/// link is an error: the transport opens again.
fn read_file<T: Transport>(
    name: &str,
    client: &mut QmiClient<T>,
    session: UimSession,
    file: &UimFile,
    label: &str,
) -> Result<Option<(Vec<u8>, i64)>, BridgeError> {
    let resp = uim::read_transparent(client, session, file, 0, 0).map_err(into_bridge)?;
    if let Err(err) = resp.ok() {
        let kind = match &err {
            QmiError::Failed { error, .. } => Some(classify_failure(*error)),
            _ => None,
        };
        match kind {
            Some(FailureKind::BridgeBug) => error!(
                "{name}: bridge bug: the modem could not parse the {label} read request: {err}"
            ),
            Some(FailureKind::FirmwareRefuses) => {
                warn!("{name}: the firmware refuses the {label} read: {err}");
            }
            _ => warn!("{name}: the {label} read failed: {err}"),
        }
        return Ok(None);
    }
    match ReadResult::from_response(&resp) {
        Ok(read) => Ok(Some((read.data, resp.received_ns))),
        Err(err) => {
            warn!("{name}: the {label} answer did not parse: {err}");
            Ok(None)
        }
    }
}

/// Adds one TLV: type, length (little-endian `u16`), value.
fn push_tlv(area: &mut Vec<u8>, ty: u8, value: &[u8]) -> Result<(), BridgeError> {
    let len = u16::try_from(value.len()).map_err(|_| BridgeError::TooLong {
        what: "uim file in a frame",
        len: value.len(),
        limit: usize::from(u16::MAX),
    })?;
    area.push(ty);
    area.extend_from_slice(&len.to_le_bytes());
    area.extend_from_slice(value);
    Ok(())
}

/// Decodes the card status of a card status indication.
fn decode_status_indication(tlvs: &[u8]) -> Result<CardStatus, BridgeError> {
    let list = TlvList::parse(tlvs)?;
    let value = list.get(uim::CARD_STATUS_TLV).ok_or(BridgeError::Malformed {
        what: "qmi uim card status indication",
        detail: "no card status tlv",
    })?;
    CardStatus::decode(value)
}

impl<T: Transport> Transport for UimSuciTransport<T> {
    fn name(&self) -> &'static str {
        self.name
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        if !matches!(self.state, State::Closed) {
            return Ok(());
        }
        // Read before the request, so that a restart during the request is not lost.
        let epoch = self.wake.epoch();
        let client = (self.connect)()?;
        match self.set_up(client)? {
            Ok(mut client) => {
                info!("{}: card status indication is on", self.name);
                // The client only listens now: its read has no time limit, and the shutdown
                // ends it with the wake of its socket.
                client.set_block_idle(true);
                if let Some(slot) = uim_wake(self.subscription) {
                    slot.arm();
                    slot.set(client.waker());
                }
                self.state = State::Listening(client);
            }
            Err(reason) => {
                self.log_refusal(&reason);
                self.state = State::Refused(epoch);
            }
        }
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        // The answer of the set-up read goes first, also from a refused transport.
        if self.fill_pending(frame)? {
            return Ok(());
        }
        if let State::Refused(seen) = self.state {
            // Nothing will come until the modem restarts: block until the restart notice or the
            // shutdown. No timer.
            if self.wake.wait_after(seen, None) == Wait::Closed {
                return Err(BridgeError::Closed { name: "qmi uim" });
            }
            // A restart: set the client up once more. A refusal again waits for the next restart.
            self.state = State::Closed;
            self.open()?;
            if self.fill_pending(frame)? {
                return Ok(());
            }
            return Err(idle("qmi uim idle"));
        }
        let Self {
            name,
            subscription,
            state,
            last_ready,
            ..
        } = self;
        let client = match state {
            State::Listening(client) => client,
            State::Refused(_) => return Err(idle("qmi uim idle")),
            State::Closed => return Err(BridgeError::Closed { name: "qmi uim" }),
        };
        match client.pump().map_err(into_bridge)? {
            PumpEvent::Indication(ind) if ind.message_id == uim::IND_STATUS_CHANGE => {
                let status = match decode_status_indication(&ind.tlvs) {
                    Ok(status) => status,
                    Err(err) => {
                        // The next change of the card status gives another look.
                        warn!("{name}: a card status indication did not decode: {err}");
                        return Err(idle("qmi uim card status"));
                    }
                };
                match refresh(name, *subscription, last_ready, client, &status)? {
                    Some(read) => fill_frame(frame, *subscription, &read),
                    None => Err(idle("qmi uim card status")),
                }
            }
            // Idle, a response, another indication or a dropped message: nothing to give.
            _ => Err(idle("qmi uim read")),
        }
    }

    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported {
            what: "the qmi uim transport only reads",
        })
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        if let State::Listening(client) = &mut self.state {
            client.close();
        }
        self.state = State::Closed;
        self.pending = None;
        self.last_ready = None;
        Ok(())
    }
}

fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    Ok(Box::new(UimFrameDecoder))
}

/// Turns the frames of the UIM transports into QMI indication records.
struct UimFrameDecoder;

impl Decoder for UimFrameDecoder {
    fn name(&self) -> &'static str {
        DECODER_NAME
    }

    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        let bytes = frame.bytes();
        let (Some(&subscription), Some(id), Some(tlvs)) = (
            bytes.first(),
            bytes.get(1..FRAME_HEADER_LEN),
            bytes.get(FRAME_HEADER_LEN..),
        ) else {
            return Err(BridgeError::Truncated {
                what: "qmi uim frame",
                needed: FRAME_HEADER_LEN,
                available: bytes.len(),
            });
        };
        let mut record = QmiIndication::new(RecordTime::received(frame.received_ns()));
        record.service = QmiService::Uim.id_u8();
        record.message_id = u16::from_le_bytes([
            id.first().copied().unwrap_or(0),
            id.get(1).copied().unwrap_or(0),
        ]);
        record.sub_id = Some(subscription);
        record.tlvs = tlvs.to_vec();
        out.push(Record::Qmi(record));
        Ok(1)
    }
}

fn make_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
    Ok(Box::new(SuciNormalizer))
}

/// Turns SIM read records into `SuciProvisioning` events.
struct SuciNormalizer;

impl Normalize<NormalizedEvent> for SuciNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::Qmi(ind) = record else {
            return Ok(0);
        };
        if ind.service != QmiService::Uim.id_u8() || ind.message_id != MSG_SUCI_READ {
            return Ok(0);
        }
        // A read without a subscription cannot be put on a SIM. It is not guessed.
        let Some(sim) = ind.sub_id else {
            return Err(BridgeError::Malformed {
                what: "qmi uim suci read",
                detail: "no subscription",
            });
        };
        let list = TlvList::parse(&ind.tlvs)?;
        let Some(ust) = list.get(TLV_UST) else {
            return Err(BridgeError::Malformed {
                what: "qmi uim suci read",
                detail: "no service table",
            });
        };
        let Some(body) = suci_body(ust, list.get(TLV_SUCI_INFO))? else {
            return Ok(0);
        };
        out.push(NormalizedEvent {
            seq: NEXT_SEQ.fetch_add(1, Ordering::Relaxed),
            ts_elapsed_ns: ctx.elapsed_ns(&ind.time),
            sim: i32::from(sim),
            source: Source::Qmi as i32,
            confidence: Confidence::High as i32,
            backend: BACKEND.to_owned(),
            ts_wall_ms: wall_clock_ms(),
            body: Some(Body::SuciProvisioning(body)),
            ..Default::default()
        });
        Ok(1)
    }
}

/// The SUCI facts of one SIM, or `None` when the SIM gives no complete answer.
///
/// - No SUCI service in the service table: `None`. The phone may still conceal the identity from
///   its own settings, which this read cannot see.
/// - No settings file bytes: `None`.
/// - A file with no usable scheme (empty list, or only schemes without a key): `None`.
/// - Only service 124: the phone calculates the SUCI from the settings of the SIM, so the file
///   is the one in use and its first usable scheme is the answer.
/// - Service 125 listed: the SIM calculates the SUCI itself. The settings file that the phone can
///   read is then not the one in use, so it is no proof of "clear". The answer is `None`
///   (unknown) unless the file lists a scheme with a usable key: a protected scheme with its key
///   is good evidence, and the null scheme or a file with no usable scheme is not.
///
/// # Errors
/// [`BridgeError::Truncated`] or [`BridgeError::Malformed`] when the settings file does not
/// decode. The event is lost then, never turned into "off".
fn suci_body(ust: &[u8], info: Option<&[u8]>) -> Result<Option<SuciProvisioning>, BridgeError> {
    let privacy = ust_service_available(ust, uim::UST_SERVICE_SUCI_PRIVACY);
    let on_usim = ust_service_available(ust, uim::UST_SERVICE_SUCI_ON_USIM);
    if !privacy && !on_usim {
        return Ok(None);
    }
    let Some(info) = info else {
        return Ok(None);
    };
    let Some(effective) = decode_suci_calc_info(info)?.effective() else {
        return Ok(None);
    };
    // The SIM calculates the SUCI: only a protected scheme with its key is good evidence. The
    // null scheme from a file that is not in use must never read as "identity in clear".
    if on_usim && !effective.key_present {
        return Ok(None);
    }
    Ok(Some(SuciProvisioning {
        scheme_id: u32::from(effective.scheme_id),
        hn_key_present: effective.key_present,
        hn_key_id: if effective.key_present {
            u32::from(effective.key_index)
        } else {
            0
        },
        calc_on: if on_usim {
            CalcOn::Usim as i32
        } else {
            CalcOn::Me as i32
        },
        sa_capable: false,
        pushed_to_nsa: None,
    }))
}

fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;
    use std::sync::MutexGuard;
    use std::sync::PoisonError;

    use nj_core::ClockFit;

    type TestResult = Result<(), BridgeError>;

    /// A service table with services 124 and 125 (byte 16, bits 4 and 5, counted from 1).
    const UST_BOTH: [u8; 16] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x18];
    /// A service table with service 124 only.
    const UST_PRIVACY_ONLY: [u8; 16] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x08];
    /// A service table with service 125 only.
    const UST_USIM_ONLY: [u8; 16] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10];
    /// A service table without the SUCI services (the last byte has service 121 only).
    const UST_NONE: [u8; 16] = [0x01; 16];
    /// Settings with the null scheme only: scheme 0, key index 0.
    const INFO_NULL: [u8; 4] = [0xA0, 0x02, 0x00, 0x00];
    /// Settings with Profile A (scheme 1, key index 1) and key 1 of 4 bytes (synthetic).
    const INFO_PROFILE_A: [u8; 15] = [
        0xA0, 0x02, 0x01, 0x01, 0xA1, 0x09, 0x80, 0x01, 0x01, 0x81, 0x04, 0xAA, 0xBB, 0xCC, 0xDD,
    ];
    /// Settings with Profile A first but no key, then the null scheme.
    const INFO_A_WITHOUT_KEY: [u8; 8] = [0xA0, 0x04, 0x01, 0x01, 0x00, 0x00, 0xFF, 0xFF];

    /// The first record of a decode.
    fn first_record(out: &[Record]) -> Result<&Record, BridgeError> {
        out.first()
            .ok_or(BridgeError::Unsupported { what: "no record" })
    }

    #[test]
    fn the_phone_service_alone_with_the_null_scheme_gives_off() -> TestResult {
        let body = suci_body(&UST_PRIVACY_ONLY, Some(&INFO_NULL))?;
        assert_eq!(
            body,
            Some(SuciProvisioning {
                scheme_id: 0,
                hn_key_present: false,
                hn_key_id: 0,
                calc_on: CalcOn::Me as i32,
                sa_capable: false,
                pushed_to_nsa: None,
            })
        );
        Ok(())
    }

    #[test]
    fn a_sim_that_calculates_the_suci_gives_unknown_for_the_null_scheme() -> TestResult {
        // Service 125 is on: the settings file is not the one in use, so the null scheme in it
        // is no proof that the identity goes out in clear.
        assert_eq!(suci_body(&UST_BOTH, Some(&INFO_NULL))?, None);
        // A file with a scheme that has no key, then the null scheme, is the same.
        assert_eq!(suci_body(&UST_BOTH, Some(&INFO_A_WITHOUT_KEY))?, None);
        // Only service 125, without service 124.
        assert_eq!(suci_body(&UST_USIM_ONLY, Some(&INFO_NULL))?, None);
        Ok(())
    }

    #[test]
    fn a_sim_that_calculates_the_suci_gives_on_for_a_scheme_with_its_key() -> TestResult {
        let body = suci_body(&UST_BOTH, Some(&INFO_PROFILE_A))?;
        assert_eq!(
            body,
            Some(SuciProvisioning {
                scheme_id: 1,
                hn_key_present: true,
                hn_key_id: 1,
                calc_on: CalcOn::Usim as i32,
                sa_capable: false,
                pushed_to_nsa: None,
            })
        );
        Ok(())
    }

    #[test]
    fn profile_a_with_its_key_gives_on_and_the_phone_calculation() -> TestResult {
        let body = suci_body(&UST_PRIVACY_ONLY, Some(&INFO_PROFILE_A))?;
        assert_eq!(
            body,
            Some(SuciProvisioning {
                scheme_id: 1,
                hn_key_present: true,
                hn_key_id: 1,
                calc_on: CalcOn::Me as i32,
                sa_capable: false,
                pushed_to_nsa: None,
            })
        );
        Ok(())
    }

    #[test]
    fn a_scheme_without_its_key_is_skipped_for_the_next_one() -> TestResult {
        let body = suci_body(&UST_PRIVACY_ONLY, Some(&INFO_A_WITHOUT_KEY))?;
        assert_eq!(body.map(|b| (b.scheme_id, b.hn_key_present)), Some((0, false)));
        Ok(())
    }

    #[test]
    fn a_sim_without_suci_services_gives_no_event() -> TestResult {
        assert_eq!(suci_body(&UST_NONE, Some(&INFO_NULL))?, None);
        assert_eq!(suci_body(&[], Some(&INFO_NULL))?, None);
        Ok(())
    }

    #[test]
    fn missing_empty_or_unusable_settings_give_no_event() -> TestResult {
        // The file could not be read.
        assert_eq!(suci_body(&UST_BOTH, None)?, None);
        // An empty file, an all-padding file and an empty list are unknown, never "off".
        assert_eq!(suci_body(&UST_BOTH, Some(&[]))?, None);
        assert_eq!(suci_body(&UST_BOTH, Some(&[0xFF, 0xFF, 0xFF]))?, None);
        assert_eq!(suci_body(&UST_BOTH, Some(&[0xA0, 0x00]))?, None);
        // Profile A with an empty key is not usable.
        let empty_key = [0xA0, 0x02, 0x01, 0x01, 0xA1, 0x05, 0x80, 0x01, 0x01, 0x81, 0x00];
        assert_eq!(suci_body(&UST_BOTH, Some(&empty_key))?, None);
        Ok(())
    }

    #[test]
    fn broken_settings_are_an_error_and_never_off() {
        // A length that goes past the file.
        assert!(suci_body(&UST_BOTH, Some(&[0xA0, 0x09, 0x00])).is_err());
        // An odd scheme list.
        assert!(suci_body(&UST_BOTH, Some(&[0xA0, 0x03, 0x00, 0x00, 0x00])).is_err());
    }

    fn uim_record(sub_id: Option<u8>, message_id: u16, tlvs: Vec<u8>) -> Record {
        let mut ind = QmiIndication::new(RecordTime::received(7));
        ind.service = QmiService::Uim.id_u8();
        ind.message_id = message_id;
        ind.sub_id = sub_id;
        ind.tlvs = tlvs;
        Record::Qmi(ind)
    }

    fn normalize(record: &Record) -> Result<Vec<NormalizedEvent>, BridgeError> {
        let clock = ClockFit::new(1.0)?;
        let ctx = NormalizeContext::new(&clock);
        let mut out = Vec::new();
        make_normalizer()?.normalize(record, &ctx, &mut out)?;
        Ok(out)
    }

    fn read_area(ust: &[u8], info: Option<&[u8]>) -> Result<Vec<u8>, BridgeError> {
        let mut area = Vec::new();
        push_tlv(&mut area, TLV_UST, ust)?;
        if let Some(info) = info {
            push_tlv(&mut area, TLV_SUCI_INFO, info)?;
        }
        Ok(area)
    }

    #[test]
    fn the_normalizer_makes_one_event_for_the_sim_of_the_record() -> TestResult {
        let area = read_area(&UST_PRIVACY_ONLY, Some(&INFO_NULL))?;
        let events = normalize(&uim_record(Some(1), MSG_SUCI_READ, area))?;
        assert_eq!(events.len(), 1);
        let event = events.first().ok_or(BridgeError::Unsupported { what: "event" })?;
        assert_eq!(event.sim, 1);
        assert_eq!(event.source, Source::Qmi as i32);
        assert_eq!(event.confidence, Confidence::High as i32);
        assert_eq!(event.backend, "qualcomm");
        assert!(matches!(
            &event.body,
            Some(Body::SuciProvisioning(b)) if b.scheme_id == 0 && !b.hn_key_present
        ));
        Ok(())
    }

    #[test]
    fn the_normalizer_ignores_other_records() -> TestResult {
        let area = read_area(&UST_BOTH, Some(&INFO_NULL))?;
        // Another message of the UIM service.
        assert!(normalize(&uim_record(Some(0), uim::IND_STATUS_CHANGE, area.clone()))?.is_empty());
        // The same message ID from another service.
        let mut other = QmiIndication::new(RecordTime::received(7));
        other.service = QmiService::Nas.id_u8();
        other.message_id = MSG_SUCI_READ;
        other.sub_id = Some(0);
        other.tlvs = area;
        assert!(normalize(&Record::Qmi(other))?.is_empty());
        Ok(())
    }

    #[test]
    fn the_normalizer_refuses_a_read_without_a_subscription_or_service_table() -> TestResult {
        let area = read_area(&UST_BOTH, Some(&INFO_NULL))?;
        assert!(normalize(&uim_record(None, MSG_SUCI_READ, area)).is_err());
        let mut info_only = Vec::new();
        push_tlv(&mut info_only, TLV_SUCI_INFO, &INFO_NULL)?;
        assert!(normalize(&uim_record(Some(0), MSG_SUCI_READ, info_only)).is_err());
        // A broken TLV area is an error, not an event.
        assert!(normalize(&uim_record(Some(0), MSG_SUCI_READ, vec![TLV_UST, 0xFF, 0x00])).is_err());
        Ok(())
    }

    #[test]
    fn a_sim_without_suci_services_makes_no_event_in_the_normalizer() -> TestResult {
        let area = read_area(&UST_NONE, None)?;
        assert!(normalize(&uim_record(Some(0), MSG_SUCI_READ, area))?.is_empty());
        Ok(())
    }

    #[test]
    fn the_decoder_keeps_the_subscription_and_the_message() -> TestResult {
        let mut frame = Frame::new();
        let area = read_area(&UST_BOTH, Some(&INFO_NULL))?;
        let read = SuciRead {
            area: area.clone(),
            received_ns: 99,
        };
        fill_frame(&mut frame, 1, &read)?;
        let mut out = Vec::new();
        assert_eq!(UimFrameDecoder.decode(&frame, &mut out)?, 1);
        let Some(Record::Qmi(ind)) = out.first() else {
            return Err(BridgeError::Unsupported { what: "no record" });
        };
        assert_eq!(ind.service, QmiService::Uim.id_u8());
        assert_eq!(ind.message_id, MSG_SUCI_READ);
        assert_eq!(ind.sub_id, Some(1));
        assert_eq!(ind.tlvs, area);
        Ok(())
    }

    #[test]
    fn the_decoder_refuses_a_short_frame() -> TestResult {
        let mut frame = Frame::new();
        frame.extend(&[0, 1])?;
        let mut out = Vec::new();
        assert!(matches!(
            UimFrameDecoder.decode(&frame, &mut out),
            Err(BridgeError::Truncated { .. })
        ));
        assert!(out.is_empty());
        Ok(())
    }

    // The transport, against a fake modem.

    /// What the fake modem answers and what it got.
    #[derive(Default)]
    struct Modem {
        /// Answers in order: message ID, result, error, extra TLVs. The first entry with the
        /// message ID of a request answers it and is used up. A request with no entry gets OK
        /// with no extra TLV.
        answers: VecDeque<(u16, u16, u16, Vec<u8>)>,
        /// Frames waiting to be read.
        reads: VecDeque<Vec<u8>>,
        /// The message ID of every request the client wrote.
        writes: Vec<u16>,
    }

    fn lock(modem: &Mutex<Modem>) -> MutexGuard<'_, Modem> {
        modem.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// A transport that answers each request at once from the [`Modem`] script.
    struct FakeLink(Arc<Mutex<Modem>>);

    impl Transport for FakeLink {
        fn name(&self) -> &'static str {
            "fake-uim"
        }

        fn open(&mut self) -> Result<(), BridgeError> {
            Ok(())
        }

        fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
            frame.clear();
            match lock(&self.0).reads.pop_front() {
                Some(bytes) => {
                    frame.extend(&bytes)?;
                    frame.set_received_ns(42);
                    Ok(())
                }
                None => Err(BridgeError::Timeout {
                    op: "fake read",
                    limit_ms: 1,
                }),
            }
        }

        fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
            let request = frame.bytes().to_vec();
            let mut modem = lock(&self.0);
            let (Some(&t0), Some(&t1), Some(&m0), Some(&m1)) = (
                request.get(1),
                request.get(2),
                request.get(3),
                request.get(4),
            ) else {
                return Err(BridgeError::Unsupported {
                    what: "short request",
                });
            };
            let msg = u16::from_le_bytes([m0, m1]);
            let position = modem.answers.iter().position(|(id, ..)| *id == msg);
            let (result, error, extra) = match position.and_then(|p| modem.answers.remove(p)) {
                Some((_, result, error, extra)) => (result, error, extra),
                None => (0, 0, Vec::new()),
            };
            let [r0, r1] = result.to_le_bytes();
            let [e0, e1] = error.to_le_bytes();
            let len = u16::try_from(extra.len().saturating_add(7)).unwrap_or(u16::MAX);
            let [l0, l1] = len.to_le_bytes();
            let mut reply = vec![
                0x02, t0, t1, m0, m1, l0, l1, 0x02, 0x04, 0x00, r0, r1, e0, e1,
            ];
            reply.extend_from_slice(&extra);
            modem.reads.push_back(reply);
            modem.writes.push(msg);
            Ok(())
        }

        fn close(&mut self) -> Result<(), BridgeError> {
            Ok(())
        }
    }

    const MSG_READ: u16 = 0x0020;
    const MSG_REGISTER: u16 = 0x002E;
    const MSG_CARD_STATUS: u16 = 0x002F;

    /// The extra TLVs of a `ReadTransparent` answer: card result 90 00 and the data.
    fn read_answer(data: &[u8]) -> Vec<u8> {
        let mut out = vec![0x10, 0x02, 0x00, 0x90, 0x00, 0x11];
        let len = u16::try_from(data.len().saturating_add(2)).unwrap_or(u16::MAX);
        out.extend_from_slice(&len.to_le_bytes());
        out.extend_from_slice(&u16::try_from(data.len()).unwrap_or(u16::MAX).to_le_bytes());
        out.extend_from_slice(data);
        out
    }

    /// One application of the card status: type, state, perso state, perso feature, two retry
    /// counters, the application ID, then the universal PIN flag, the PIN1 state and five more bytes.
    fn push_app(value: &mut Vec<u8>, app_type: u8, app_state: u8, aid: &[u8]) {
        value.extend_from_slice(&[app_type, app_state, 0, 0, 0, 0]);
        value.push(u8::try_from(aid.len()).unwrap_or(0));
        value.extend_from_slice(aid);
        value.extend_from_slice(&[0, 1, 0, 0, 0, 0, 0]);
    }

    /// The card status TLV (type 0x10) of one card. The first SIM session points at card 0
    /// application 0. With `second_sim` the card holds a second application (same type and state,
    /// the application ID followed by 0x01) and the second SIM session points at it: the session
    /// index 0x0001 has the card number in the high byte and the application number in the low
    /// byte, so it names card 0 application 1. Without `second_sim` the second SIM has no session
    /// and the card holds one application.
    fn status_tlv(app_type: u8, app_state: u8, aid: &[u8], second_sim: bool) -> Vec<u8> {
        let secondary: u16 = if second_sim { 0x0001 } else { 0xFFFF };
        let mut value = Vec::new();
        value.extend_from_slice(&0x0000_u16.to_le_bytes());
        value.extend_from_slice(&0xFFFF_u16.to_le_bytes());
        value.extend_from_slice(&secondary.to_le_bytes());
        value.extend_from_slice(&0xFFFF_u16.to_le_bytes());
        // One card.
        value.push(1);
        // The card: state present, three PIN counters, no error, then the application count.
        value.extend_from_slice(&[1, 0, 0, 0, 0]);
        value.push(if second_sim { 2 } else { 1 });
        push_app(&mut value, app_type, app_state, aid);
        if second_sim {
            let mut second_aid = aid.to_vec();
            second_aid.push(0x01);
            push_app(&mut value, app_type, app_state, &second_aid);
        }
        let mut tlv = vec![0x10];
        tlv.extend_from_slice(&u16::try_from(value.len()).unwrap_or(0).to_le_bytes());
        tlv.extend_from_slice(&value);
        tlv
    }

    /// A card status indication frame (message 0x0032) with the card status of `status_tlv`.
    fn status_indication(tlv: &[u8]) -> Vec<u8> {
        let len = u16::try_from(tlv.len()).unwrap_or(0);
        let mut out = vec![0x04, 0x00, 0x00, 0x32, 0x00];
        out.extend_from_slice(&len.to_le_bytes());
        out.extend_from_slice(tlv);
        out
    }

    fn transport(
        subscription: u8,
        answers: Vec<(u16, u16, u16, Vec<u8>)>,
    ) -> (UimSuciTransport<FakeLink>, Arc<Mutex<Modem>>, Arc<ChangeHub>) {
        let modem = Arc::new(Mutex::new(Modem {
            answers: answers.into(),
            ..Modem::default()
        }));
        let link = Arc::clone(&modem);
        let connect: Connect<FakeLink> = Box::new(move || {
            QmiClient::new(QmiService::Uim, FakeLink(Arc::clone(&link))).map_err(into_bridge)
        });
        let wake = Arc::new(ChangeHub::new());
        (
            UimSuciTransport::new(TRANSPORT_SUB0, subscription, connect, Arc::clone(&wake)),
            modem,
            wake,
        )
    }

    fn ready_answers(second_sim: bool, ust: &[u8], info: &[u8]) -> Vec<(u16, u16, u16, Vec<u8>)> {
        vec![
            (MSG_CARD_STATUS, 0, 0, status_tlv(2, 7, &[0xA0, 0x00], second_sim)),
            (MSG_READ, 0, 0, read_answer(ust)),
            (MSG_READ, 0, 0, read_answer(info)),
        ]
    }

    fn writes(modem: &Mutex<Modem>) -> Vec<u16> {
        lock(modem).writes.clone()
    }

    #[test]
    fn set_up_reads_the_files_once_and_gives_one_frame() -> TestResult {
        let (mut t, modem, _wake) = transport(0, ready_answers(false, &UST_PRIVACY_ONLY, &INFO_NULL));
        t.open()?;
        assert_eq!(
            writes(&modem),
            vec![MSG_REGISTER, MSG_CARD_STATUS, MSG_READ, MSG_READ]
        );
        let mut frame = Frame::new();
        t.read(&mut frame)?;
        let mut out = Vec::new();
        assert_eq!(UimFrameDecoder.decode(&frame, &mut out)?, 1);
        let Some(Record::Qmi(ind)) = out.first() else {
            return Err(BridgeError::Unsupported { what: "no record" });
        };
        assert_eq!(ind.sub_id, Some(0));
        assert_eq!(ind.tlvs, read_area(&UST_PRIVACY_ONLY, Some(&INFO_NULL))?);
        // The frame goes to the normalizer: one event with the null scheme. Service 124 is listed and
        // service 125 is not, so the settings file is the one in use.
        let events = normalize(first_record(&out)?)?;
        assert_eq!(events.len(), 1);
        Ok(())
    }

    #[test]
    fn a_sim_without_suci_services_reads_only_the_service_table() -> TestResult {
        let answers = vec![
            (MSG_CARD_STATUS, 0, 0, status_tlv(2, 7, &[0xA0], false)),
            (MSG_READ, 0, 0, read_answer(&UST_NONE)),
        ];
        let (mut t, modem, _wake) = transport(0, answers);
        t.open()?;
        assert_eq!(
            writes(&modem),
            vec![MSG_REGISTER, MSG_CARD_STATUS, MSG_READ]
        );
        assert!(t.pending.is_none());
        Ok(())
    }

    #[test]
    fn no_ready_usim_means_no_file_read() -> TestResult {
        // The application is not ready (state 3).
        let answers = vec![(MSG_CARD_STATUS, 0, 0, status_tlv(2, 3, &[0xA0], false))];
        let (mut t, modem, _wake) = transport(0, answers);
        t.open()?;
        assert_eq!(writes(&modem), vec![MSG_REGISTER, MSG_CARD_STATUS]);
        assert!(t.pending.is_none());
        Ok(())
    }

    #[test]
    fn a_subscription_without_a_session_reads_nothing() -> TestResult {
        // The second SIM has no session in this card status.
        let (mut t, modem, _wake) = transport(1, ready_answers(false, &UST_BOTH, &INFO_NULL));
        t.open()?;
        assert_eq!(writes(&modem), vec![MSG_REGISTER, MSG_CARD_STATUS]);
        assert!(t.pending.is_none());
        Ok(())
    }

    #[test]
    fn the_second_sim_session_points_at_a_ready_application_of_its_own() -> TestResult {
        // The second SIM session (index 0x0001, card 0 application 1) names a ready USIM, so the
        // second subscription reads its files like the first one.
        let (mut t, modem, _wake) = transport(1, ready_answers(true, &UST_BOTH, &INFO_NULL));
        t.open()?;
        assert_eq!(
            writes(&modem),
            vec![MSG_REGISTER, MSG_CARD_STATUS, MSG_READ, MSG_READ]
        );
        assert!(t.pending.is_some());
        Ok(())
    }

    #[test]
    fn the_second_sim_session_gives_the_first_subscription_its_own_application() -> TestResult {
        // The first subscription still points at application 0 when a second one exists.
        let (mut t, modem, _wake) = transport(0, ready_answers(true, &UST_BOTH, &INFO_NULL));
        t.open()?;
        assert_eq!(
            writes(&modem),
            vec![MSG_REGISTER, MSG_CARD_STATUS, MSG_READ, MSG_READ]
        );
        assert!(t.pending.is_some());
        Ok(())
    }

    #[test]
    fn a_refused_file_read_gives_no_frame_and_no_second_try() -> TestResult {
        // The service table read fails with an error (result 1, error 0x0003).
        let answers = vec![
            (MSG_CARD_STATUS, 0, 0, status_tlv(2, 7, &[0xA0], false)),
            (MSG_READ, 1, 0x0003, Vec::new()),
        ];
        let (mut t, modem, _wake) = transport(0, answers);
        t.open()?;
        assert!(t.pending.is_none());
        assert_eq!(
            writes(&modem),
            vec![MSG_REGISTER, MSG_CARD_STATUS, MSG_READ]
        );
        Ok(())
    }

    #[test]
    fn a_missing_settings_file_still_gives_the_service_table() -> TestResult {
        let answers = vec![
            (MSG_CARD_STATUS, 0, 0, status_tlv(2, 7, &[0xA0], false)),
            (MSG_READ, 0, 0, read_answer(&UST_BOTH)),
            (MSG_READ, 1, 0x0003, Vec::new()),
        ];
        let (mut t, _modem, _wake) = transport(0, answers);
        t.open()?;
        let Some(read) = t.pending.take() else {
            return Err(BridgeError::Unsupported { what: "no frame" });
        };
        // The normalizer sees the table without the file: no event.
        assert_eq!(read.area, read_area(&UST_BOTH, None)?);
        assert!(normalize(&uim_record(Some(0), MSG_SUCI_READ, read.area))?.is_empty());
        Ok(())
    }

    #[test]
    fn a_refused_indication_still_reads_once_then_waits_for_a_restart() -> TestResult {
        let mut answers = ready_answers(false, &UST_BOTH, &INFO_NULL);
        answers.insert(0, (MSG_REGISTER, 1, 0x0011, Vec::new()));
        let (mut t, _modem, _wake) = transport(0, answers);
        t.open()?;
        assert!(matches!(t.state, State::Refused(_)));
        let mut frame = Frame::new();
        // The answer of the first read comes out of the refused transport.
        t.read(&mut frame)?;
        assert!(!frame.bytes().is_empty());
        Ok(())
    }

    #[test]
    fn a_card_status_change_to_the_same_ready_state_gives_nothing() -> TestResult {
        let (mut t, modem, _wake) = transport(0, ready_answers(false, &UST_BOTH, &INFO_NULL));
        t.open()?;
        let mut frame = Frame::new();
        t.read(&mut frame)?;
        let same = status_indication(&status_tlv(2, 7, &[0xA0, 0x00], false));
        lock(&modem).reads.push_back(same);
        assert!(matches!(
            t.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        // No extra file read.
        assert_eq!(writes(&modem).iter().filter(|m| **m == MSG_READ).count(), 2);
        Ok(())
    }

    #[test]
    fn a_sim_that_leaves_and_comes_back_is_read_again() -> TestResult {
        let (mut t, modem, _wake) = transport(0, ready_answers(false, &UST_BOTH, &INFO_NULL));
        t.open()?;
        let mut frame = Frame::new();
        t.read(&mut frame)?;
        // The SIM goes away: the application is not ready.
        lock(&modem)
            .reads
            .push_back(status_indication(&status_tlv(2, 3, &[0xA0, 0x00], false)));
        assert!(t.read(&mut frame).is_err());
        // The SIM comes back, with the same application ID: one more read, with a profile A SIM.
        {
            let mut m = lock(&modem);
            m.answers.push_back((MSG_READ, 0, 0, read_answer(&UST_BOTH)));
            m.answers.push_back((MSG_READ, 0, 0, read_answer(&INFO_PROFILE_A)));
            m.reads
                .push_back(status_indication(&status_tlv(2, 7, &[0xA0, 0x00], false)));
        }
        t.read(&mut frame)?;
        let mut out = Vec::new();
        assert_eq!(UimFrameDecoder.decode(&frame, &mut out)?, 1);
        let events = normalize(first_record(&out)?)?;
        assert!(matches!(
            events.first().and_then(|e| e.body.as_ref()),
            Some(Body::SuciProvisioning(b)) if b.scheme_id == 1 && b.hn_key_present
        ));
        Ok(())
    }

    #[test]
    fn a_broken_card_status_indication_gives_nothing_and_keeps_listening() -> TestResult {
        let (mut t, modem, _wake) = transport(0, ready_answers(false, &UST_BOTH, &INFO_NULL));
        t.open()?;
        let mut frame = Frame::new();
        t.read(&mut frame)?;
        // An indication with a card count past its bytes.
        let broken = status_indication(&[0x10, 0x03, 0x00, 0x00, 0x00, 0x00]);
        lock(&modem).reads.push_back(broken);
        assert!(matches!(
            t.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        assert!(matches!(t.state, State::Listening(_)));
        Ok(())
    }

    #[test]
    fn another_indication_gives_nothing() -> TestResult {
        let (mut t, modem, _wake) = transport(0, ready_answers(false, &UST_BOTH, &INFO_NULL));
        t.open()?;
        let mut frame = Frame::new();
        t.read(&mut frame)?;
        lock(&modem)
            .reads
            .push_back(vec![0x04, 0x00, 0x00, 0x99, 0x00, 0x00, 0x00]);
        assert!(matches!(
            t.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        Ok(())
    }

    #[test]
    fn the_transport_never_writes_a_frame() {
        let (mut t, _modem, _wake) = transport(0, Vec::new());
        assert!(t.write(&Frame::new()).is_err());
    }

    #[test]
    fn every_request_is_a_read_request() -> TestResult {
        let (mut t, modem, _wake) = transport(0, ready_answers(false, &UST_BOTH, &INFO_NULL));
        t.open()?;
        // Register events, card status and file reads: none of these is a write message.
        for msg in writes(&modem) {
            assert!(
                [MSG_REGISTER, MSG_CARD_STATUS, MSG_READ].contains(&msg),
                "unexpected message {msg:#06x}"
            );
        }
        Ok(())
    }

}
