//! Wiring of the QMI NAS network-reject and system-information indications.
//!
//! [`register`] adds three things on the normal pipeline path:
//!
//! * Two transports, `qmi-nas-sub0` and `qmi-nas-sub1`. Each opens its own NAS client on the
//!   modem node, binds it to one subscription (0 primary, 1 secondary), turns the network-reject
//!   and system-information indications on for that client only, and gives each of those
//!   indications as one frame. Right after the set-up it reads the system information once
//!   (`GetSystemInfo`) and gives the answer as the first frame (with the message ID of the read,
//!   so a fresh start is told apart from a change), so the ciphering state is known before the
//!   first change. The NAS server comes from QRTR discovery
//!   at every open, so no port or version is fixed and a modem restart gets a fresh lookup.
//!   Nothing here changes modem state: the binding and the indication selection belong to the
//!   client socket and end with it.
//! * The `qmi-nas` decoder. It turns those frames into [`Record::Qmi`] records with the
//!   subscription of the client.
//! * The `qmi-nas-reject` normalizer. It decodes the reject indication and gives a
//!   `RejectReceived` event with source QMI. The system-information records go to the
//!   `qmi-nas-cipher` normalizer ([`super::wiring_qmi_cipher`]).
//!
//! A firmware that refuses both indications or the subscription binding is not retried in a
//! loop: the transport logs the error code one time and then stays idle until the next modem
//! restart. A firmware that refuses only one of the two indications keeps the other one.
//! When the primary binding fails, the client stays unbound: QMI then gives the primary
//! subscription, which is the same subscription.
//!
//! Only the QMI errors `INVALID_QMI_CMD` and `NOT_SUPPORTED` mean that the firmware refuses a
//! request. `MALFORMED_MSG` means that the bridge built the request wrong: it is logged as an
//! error and never reported as a refusal. The device profile list of refused requests is advice:
//! the bridge sends the binding one time anyway, and a real refusal in this session stops it.
//!
//! Frame layout between the transport and the decoder (inside this file only):
//! `u8 subscription | u16 message id (LE) | TLV area`.

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use log::{error, info, warn};
use nj_core::{
    BridgeError, ChangeHub, Decoder, Frame, Normalize, NormalizeContext, QmiIndication, Record,
    RecordTime, Transport, Wait,
};
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::reject_received::{Procedure, Protection};
use nj_proto::v1::{Confidence, NetType, NormalizedEvent, RejectReceived, Source};
use nj_qmi::nas::{self, NetworkReject, RadioInterface};
use nj_qmi::{
    FailureKind, PumpEvent, QmiClient, QmiError, QmiService, classify_failure, resolve_on_modem,
};
use nj_qrtr::{DEFAULT_LOOKUP_TIMEOUT, QrtrSocket, QrtrTransport, lookup_service};
use nj_remoteproc::ModemWatch;

use super::wiring_profile::PROFILE;
use super::wiring_qrtr::{ServiceLookup, resolve_service};
use super::{DecoderEntry, Registry, TransportEntry};

/// The transport of the primary subscription.
const TRANSPORT_SUB0: &str = "qmi-nas-sub0";
/// The transport of the secondary subscription.
const TRANSPORT_SUB1: &str = "qmi-nas-sub1";
/// The decoder name.
const DECODER_NAME: &str = "qmi-nas";
/// The normalizer name.
const NORMALIZER_NAME: &str = "qmi-nas-reject";

/// The backend name of the events: QMI is the Qualcomm modem interface.
const BACKEND: &str = "qualcomm";

/// The length of the frame header: subscription and message ID.
const FRAME_HEADER_LEN: usize = 3;

/// The sequence number of the next event, for the whole process.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

/// The one place that reports a request kind that this phone's firmware refuses (a token from
/// the profile's `unsupported_requests`). The caller makes sure it is called one time for each
/// kind. It writes the bridge log line that Health reads. The Health board setter for unsupported
/// requests is called from here.
fn report_unsupported_request(request: &str, why: &str) {
    // Health lists each refused request once; the log line comes only with a new entry.
    if nj_health::global_board().add_unsupported_request(request) {
        warn!("health: the firmware refuses the request {request} ({why}); it is not sent again");
    }
}

/// Takes a request kind back from the Health list: the request worked later, or the failure was a
/// bridge fault and not a firmware refusal. It writes the bridge log line only when an entry was
/// there. The "noted" flag is reset, so a later real refusal is listed again.
fn clear_unsupported_request(request: &str, why: &str) {
    if forget_listed_request(&nj_health::global_board(), request) {
        info!("health: the request {request} is no longer listed as refused ({why})");
    }
    UNSUPPORTED_NOTED.store(false, Ordering::SeqCst);
}

/// Takes the request off the board. True when it was listed.
fn forget_listed_request(board: &nj_health::HealthBoard, request: &str) -> bool {
    board.remove_unsupported_request(request)
}

/// Why a secondary subscription has no reject events when the binding is refused.
const NO_BINDING: &str = "subscription binding is not supported on this phone";

/// The subscriptions whose refusal was already logged, so each refusal is logged one time.
static LOGGED_REFUSALS: Mutex<[bool; 2]> = Mutex::new([false; 2]);

/// True after the "binding unsupported" note was logged, so the note comes one time.
static UNSUPPORTED_NOTED: AtomicBool = AtomicBool::new(false);

/// Tells whether the device profile lists the subscription binding as refused by the firmware.
/// The answer is advice only: it never stops the request.
type BindUnsupported = Box<dyn Fn() -> bool + Send>;

/// True after the firmware answered a binding request with a real refusal in this bridge
/// session. Both subscription transports share it.
type RealRefusal = Arc<AtomicBool>;

/// The process-wide flag of a real binding refusal.
fn global_real_refusal() -> RealRefusal {
    static FLAG: OnceLock<RealRefusal> = OnceLock::new();
    Arc::clone(FLAG.get_or_init(|| Arc::new(AtomicBool::new(false))))
}

/// True when the active device profile says that this firmware refuses the subscription binding.
fn bind_unsupported_by_profile() -> bool {
    PROFILE
        .active()
        .profile
        .is_request_unsupported(nj_profile::REQUEST_NAS_SUBSCRIPTION_BIND)
}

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
/// restart and closed at the shutdown. A restart can change what the firmware accepts, so the
/// transport tries once more then. One hub for each subscription, made on first use, so a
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
static NAS_WAKE: [crate::uevents::WakeSlot; 2] = [
    crate::uevents::WakeSlot::new(),
    crate::uevents::WakeSlot::new(),
];

fn nas_wake(subscription: u8) -> Option<&'static crate::uevents::WakeSlot> {
    NAS_WAKE.get(usize::from(subscription))
}

fn open_sub0() -> Result<Box<dyn Transport>, BridgeError> {
    crate::backend::set_active(BACKEND);
    Ok(Box::new(NasRejectTransport::new(
        TRANSPORT_SUB0,
        0,
        Box::new(connect_nas),
        refusal_hub(0),
        Box::new(bind_unsupported_by_profile),
        global_real_refusal(),
    )))
}

fn open_sub1() -> Result<Box<dyn Transport>, BridgeError> {
    crate::backend::set_active(BACKEND);
    Ok(Box::new(NasRejectTransport::new(
        TRANSPORT_SUB1,
        1,
        Box::new(connect_nas),
        refusal_hub(1),
        Box::new(bind_unsupported_by_profile),
        global_real_refusal(),
    )))
}

/// Finds the NAS server on the modem node and opens a client to it.
///
/// The server comes from the map of the QRTR watcher, which tracks every service change, so a
/// failed attempt costs no socket and no lookup. A NAS service that is not there yet gives
/// [`BridgeError::Waiting`]: the reader then blocks until NAS is added on the modem node. Only
/// when no watcher runs does this ask the name service itself.
fn connect_nas() -> Result<QmiClient<QrtrTransport>, BridgeError> {
    let service = QmiService::Nas;
    let waiting = BridgeError::Waiting {
        service: service.id(),
    };
    let server = match resolve_service(service) {
        ServiceLookup::Found(server) => server,
        ServiceLookup::Absent => return Err(waiting),
        ServiceLookup::NoWatcher => {
            let result = lookup_service(service.id(), DEFAULT_LOOKUP_TIMEOUT)?;
            server_without_watcher(resolve_on_modem(&result.map, service))?
        }
    };
    QmiClient::connect_to(service, &server, QrtrSocket::factory()).map_err(into_bridge)
}

/// The answer of the own name-service lookup, when no watcher runs. A missing server is an error
/// that waits for the next device event, not [`BridgeError::Waiting`]: with no watcher nobody
/// notifies the service hub, so a reader that waits on it would never wake.
fn server_without_watcher<S>(found: Option<S>) -> Result<S, BridgeError> {
    found.ok_or(BridgeError::Unsupported {
        what: "qmi nas service is not on the modem node",
    })
}

/// Turns a client error into a transport error for the reader loop.
fn into_bridge(err: QmiError) -> BridgeError {
    match err {
        QmiError::Transport(inner) => inner,
        QmiError::Timeout { limit_ms, .. } => BridgeError::Timeout {
            op: "qmi nas request",
            limit_ms,
        },
        QmiError::Closed { .. } => BridgeError::Closed { name: "qmi nas" },
        _ => BridgeError::Unsupported {
            what: "qmi nas client error",
        },
    }
}

/// Opens a NAS client. Tests give a fake.
type Connect<T> = Box<dyn Fn() -> Result<QmiClient<T>, BridgeError> + Send>;

/// The state of one subscription transport.
enum State<T: Transport> {
    /// Not open.
    Closed,
    /// The client gets reject indications.
    Listening(QmiClient<T>),
    /// The firmware refused the binding or the indication. The transport stays idle until the
    /// next modem restart (the wake hub is notified), then it tries once more. The value is the
    /// epoch of the wake hub at the refusal, so a restart that came since is not lost.
    Refused(u64),
}

/// The `GetSystemInfo` answer of the set-up: its TLV area and its receive time.
struct SystemInfoAnswer {
    tlvs: Vec<u8>,
    received_ns: i64,
}

/// One NAS client bound to one subscription, with the network-reject and system-information
/// indications on.
struct NasRejectTransport<T: Transport> {
    name: &'static str,
    subscription: u8,
    connect: Connect<T>,
    state: State<T>,
    /// The `GetSystemInfo` answer read at the set-up, given by the next read as a
    /// system-information frame. `None` when nothing waits.
    pending_system_info: Option<SystemInfoAnswer>,
    /// Wakes a refused transport: notified at a modem restart, closed at the shutdown.
    wake: Arc<ChangeHub>,
    /// True when the device profile says the firmware refuses the subscription binding.
    bind_unsupported_by_profile: BindUnsupported,
    /// True after a binding request of this transport failed. The request is then not sent
    /// again in this bridge session, also after a modem restart.
    bind_failed: bool,
    /// True after the firmware refused the binding for real (see [`RealRefusal`]).
    real_refusal: RealRefusal,
}

impl<T: Transport> NasRejectTransport<T> {
    fn new(
        name: &'static str,
        subscription: u8,
        connect: Connect<T>,
        wake: Arc<ChangeHub>,
        bind_unsupported_by_profile: BindUnsupported,
        real_refusal: RealRefusal,
    ) -> Self {
        Self {
            name,
            subscription,
            connect,
            state: State::Closed,
            pending_system_info: None,
            wake,
            bind_unsupported_by_profile,
            bind_failed: false,
            real_refusal,
        }
    }

    /// True when the binding request must not be sent: it failed before on this transport, or
    /// the firmware refused it for real in this session. The profile list never blocks it.
    fn bind_blocked(&self) -> bool {
        self.bind_failed || self.real_refusal.load(Ordering::SeqCst)
    }

    /// Reports one time for the whole process that this firmware refuses the subscription
    /// binding. Only a real refusal (see [`FailureKind::FirmwareRefuses`]) comes here.
    fn note_bind_unsupported(&self, why: &str) {
        self.real_refusal.store(true, Ordering::SeqCst);
        if !UNSUPPORTED_NOTED.swap(true, Ordering::SeqCst) {
            report_unsupported_request(nj_profile::REQUEST_NAS_SUBSCRIPTION_BIND, why);
        }
    }

    /// Handles the failed answer to the binding request. Returns the text for a secondary
    /// subscription, which cannot listen without the binding.
    fn on_bind_failure(&mut self, err: &QmiError) -> String {
        self.bind_failed = true;
        let code = match err {
            QmiError::Failed { error, .. } => Some(*error),
            _ => None,
        };
        match code.map(classify_failure) {
            Some(FailureKind::FirmwareRefuses) => {
                self.note_bind_unsupported(&err.to_string());
                warn!(
                    "{}: the firmware refuses the subscription binding: {err}",
                    self.name
                );
            }
            Some(FailureKind::BridgeBug) => {
                // The service could not parse the request. That is a bridge bug, not a refusal,
                // so it is not stored and Health does not list it.
                error!(
                    "{}: bridge bug: the modem could not parse the subscription binding request: {err}",
                    self.name
                );
                // An entry from an older bridge version or an earlier session is not a refusal.
                clear_unsupported_request(
                    nj_profile::REQUEST_NAS_SUBSCRIPTION_BIND,
                    "the failure was a bridge fault",
                );
            }
            _ => warn!("{}: the subscription binding failed: {err}", self.name),
        }
        format!("subscription binding failed: {err}")
    }

    /// Binds the client and turns the indication on. Returns the client, or the refusal text.
    fn set_up(
        &mut self,
        mut client: QmiClient<T>,
    ) -> Result<Result<QmiClient<T>, String>, BridgeError> {
        client
            .register_indication(nas::IND_NETWORK_REJECT, Box::new(|_: &QmiIndication| {}))
            .map_err(into_bridge)?;
        client
            .register_indication(nas::IND_SYSTEM_INFO, Box::new(|_: &QmiIndication| {}))
            .map_err(into_bridge)?;
        let listed = (self.bind_unsupported_by_profile)();
        if self.bind_blocked() {
            // No binding request: it failed before or the firmware refuses it. The primary
            // subscription needs none.
            if self.subscription != 0 {
                return Ok(Err(NO_BINDING.to_owned()));
            }
        } else {
            if listed {
                info!(
                    "{}: the profile lists the binding as refused; the request is sent one time to check",
                    self.name
                );
            }
            let bind =
                nas::bind_subscription(&mut client, self.subscription).map_err(into_bridge)?;
            if let Err(err) = bind.ok() {
                let reason = self.on_bind_failure(&err);
                if self.subscription != 0 {
                    return Ok(Err(reason));
                }
                // An unbound client gets the primary subscription, which is subscription 0.
                info!(
                    "{}: the client stays on the primary subscription",
                    self.name
                );
            } else {
                if listed {
                    info!(
                        "{}: the binding worked although the profile lists it as refused; the profile entry is out of date",
                        self.name
                    );
                }
                // The request worked, so an earlier refusal entry is stale.
                clear_unsupported_request(
                    nj_profile::REQUEST_NAS_SUBSCRIPTION_BIND,
                    "the binding worked",
                );
            }
        }
        let reject = nas::register_network_reject(&mut client).map_err(into_bridge)?;
        let reject_refusal = reject
            .ok()
            .err()
            .map(|err| format!("network-reject indication refused: {err}"));
        let system_info = nas::register_system_info(&mut client).map_err(into_bridge)?;
        let system_info_refusal = system_info
            .ok()
            .err()
            .map(|err| format!("system-information indication refused: {err}"));
        match (reject_refusal, system_info_refusal) {
            (Some(first), Some(second)) => return Ok(Err(format!("{first}; {second}"))),
            (Some(reason), None) | (None, Some(reason)) => {
                // One indication still works: the client keeps listening for it.
                warn!("{}: {reason}; the other indication stays on", self.name);
            }
            (None, None) => {}
        }
        if system_info.is_ok() {
            self.pending_system_info = Self::read_system_info(self.name, &mut client)?;
        }
        Ok(Ok(client))
    }

    /// Reads the system information once, right after the indication is on, so the ciphering
    /// state is known before the first change. Returns the answer, or `None` when the modem
    /// answered with a failure (logged). A time-out or a closed link is an error of the set-up.
    fn read_system_info(
        name: &str,
        client: &mut QmiClient<T>,
    ) -> Result<Option<SystemInfoAnswer>, BridgeError> {
        let resp = nas::get_system_info(client).map_err(into_bridge)?;
        if let Err(err) = resp.ok() {
            warn!("{name}: the system information read failed: {err}");
            return Ok(None);
        }
        let mut area = Vec::new();
        for (ty, value) in resp.tlvs.iter() {
            // The parsed value came from a QMI TLV, so its length fits the 16-bit length field.
            let len = u16::try_from(value.len()).map_err(|_| BridgeError::Malformed {
                what: "qmi nas system info",
                detail: "a tlv value is longer than a qmi tlv",
            })?;
            area.push(ty);
            area.extend_from_slice(&len.to_le_bytes());
            area.extend_from_slice(value);
        }
        Ok(Some(SystemInfoAnswer {
            tlvs: area,
            received_ns: resp.received_ns,
        }))
    }

    fn log_refusal(&self, reason: &str) {
        let mut logged = LOGGED_REFUSALS
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let slot = logged.get_mut(usize::from(self.subscription));
        match slot {
            Some(seen) if *seen => {}
            Some(seen) => {
                *seen = true;
                warn!(
                    "{}: {reason}; no reject events from QMI for this subscription",
                    self.name
                );
            }
            None => warn!("{}: {reason}", self.name),
        }
    }
}

impl<T: Transport> Transport for NasRejectTransport<T> {
    fn name(&self) -> &'static str {
        self.name
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        if !matches!(self.state, State::Closed) {
            return Ok(());
        }
        // Read before the request, so that a restart during the request is not lost.
        let epoch = self.wake.epoch();
        if self.subscription != 0 && self.bind_blocked() {
            // The secondary subscription needs the binding and it failed or is refused: no
            // client, no request. The next modem restart gives one more look.
            self.log_refusal(NO_BINDING);
            self.state = State::Refused(epoch);
            return Ok(());
        }
        let client = (self.connect)()?;
        match self.set_up(client)? {
            Ok(client) => {
                info!("{}: NAS indications are on", self.name);
                // The client only listens now: its read has no time limit, and the shutdown
                // ends it with the wake of its socket.
                let mut client = client;
                client.set_block_idle(true);
                if let Some(slot) = nas_wake(self.subscription) {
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
        if let State::Refused(seen) = self.state {
            // Nothing will come until the modem restarts: block until the restart notice or the
            // shutdown. No timer.
            if self.wake.wait_after(seen, None) == Wait::Closed {
                return Err(BridgeError::Closed { name: "qmi nas" });
            }
            // A restart: set the client up once more. A refusal again waits for the next restart.
            self.state = State::Closed;
            self.open()?;
        }
        if matches!(self.state, State::Listening(_))
            && let Some(area) = self.pending_system_info.take()
        {
            // The answer of the set-up read. Its frame carries the message ID of the read, so the
            // normalizer knows that this is a fresh start of the client and not a change.
            frame.extend(&[self.subscription])?;
            frame.extend(&nas::MSG_GET_SYSTEM_INFO.to_le_bytes())?;
            frame.extend(&area.tlvs)?;
            frame.set_received_ns(area.received_ns);
            return Ok(());
        }
        let client = match &mut self.state {
            State::Listening(client) => client,
            State::Refused(_) => {
                return Err(BridgeError::Timeout {
                    op: "qmi nas idle",
                    limit_ms: 0,
                });
            }
            State::Closed => return Err(BridgeError::Closed { name: "qmi nas" }),
        };
        match client.pump().map_err(into_bridge)? {
            PumpEvent::Indication(ind)
                if ind.message_id == nas::IND_NETWORK_REJECT
                    || ind.message_id == nas::IND_SYSTEM_INFO =>
            {
                frame.extend(&[self.subscription])?;
                frame.extend(&ind.message_id.to_le_bytes())?;
                frame.extend(&ind.tlvs)?;
                frame.set_received_ns(ind.time.received_ns);
                Ok(())
            }
            // Idle, a response, another indication or a dropped message: nothing to give.
            _ => Err(BridgeError::Timeout {
                op: "qmi nas read",
                limit_ms: 0,
            }),
        }
    }

    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported {
            what: "the qmi nas reject transport only reads",
        })
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        if let State::Listening(client) = &mut self.state {
            client.close();
        }
        self.state = State::Closed;
        self.pending_system_info = None;
        Ok(())
    }
}

fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    Ok(Box::new(NasFrameDecoder))
}

/// Turns the frames of the subscription transports into QMI indication records.
struct NasFrameDecoder;

impl Decoder for NasFrameDecoder {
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
                what: "qmi nas frame",
                needed: FRAME_HEADER_LEN,
                available: bytes.len(),
            });
        };
        let mut record = QmiIndication::new(RecordTime::received(frame.received_ns()));
        record.service = QmiService::Nas.id_u8();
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
    Ok(Box::new(NasRejectNormalizer))
}

/// Turns NAS network-reject indications into `RejectReceived` events.
struct NasRejectNormalizer;

impl Normalize<NormalizedEvent> for NasRejectNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::Qmi(ind) = record else {
            return Ok(0);
        };
        if ind.service != QmiService::Nas.id_u8() || ind.message_id != nas::IND_NETWORK_REJECT {
            return Ok(0);
        }
        // An indication without a subscription cannot be put on a SIM. It is not guessed.
        let Some(sim) = ind.sub_id else {
            return Err(BridgeError::Malformed {
                what: "qmi nas reject",
                detail: "no subscription",
            });
        };
        let reject = NetworkReject::decode(&ind.tlvs).map_err(into_bridge)?;
        out.push(to_event(
            &reject,
            i32::from(sim),
            ctx.elapsed_ns(&ind.time),
            NEXT_SEQ.fetch_add(1, Ordering::Relaxed),
            wall_clock_ms(),
        ));
        Ok(1)
    }
}

/// The contract network type of a reject radio interface. A 5G NR reject is a 5GMM reject,
/// which only a standalone registration gets. TD-SCDMA is a UMTS radio. Any other code is
/// unknown, never a guessed type.
fn net_type(radio: RadioInterface) -> NetType {
    match radio {
        RadioInterface::Gsm => NetType::Gsm,
        RadioInterface::Umts | RadioInterface::TdScdma => NetType::Umts,
        RadioInterface::Lte => NetType::Lte,
        RadioInterface::Nr5g => NetType::NrSa,
        _ => NetType::Unspecified,
    }
}

/// Builds the event for one reject.
///
/// QMI gives no procedure and no integrity protection state, so both stay unknown
/// (`PROCEDURE_UNSPECIFIED`, `PROTECTION_UNSPECIFIED`, `protected` false). The QMI source is a
/// structured modem fact, so the confidence is the QMI default, high.
fn to_event(
    reject: &NetworkReject,
    sim: i32,
    ts_elapsed_ns: i64,
    seq: u64,
    ts_wall_ms: i64,
) -> NormalizedEvent {
    NormalizedEvent {
        seq,
        ts_elapsed_ns,
        sim,
        source: Source::Qmi as i32,
        confidence: Confidence::High as i32,
        backend: BACKEND.to_owned(),
        ts_wall_ms,
        body: Some(Body::RejectReceived(RejectReceived {
            procedure: Procedure::Unspecified as i32,
            cause: u32::from(reject.cause),
            protected: false,
            net_type: net_type(reject.radio_interface) as i32,
            reattach_required: None,
            t3402_s: None,
            protection: Protection::Unspecified as i32,
        })),
        ..Default::default()
    }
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
    use std::sync::{MutexGuard, PoisonError};

    use nj_core::ClockFit;

    /// The synthetic reject indication: 5G NR, PS domain, cause 15, PLMN 001-01.
    const REJECT_IND: &str = "040000680014000101000c020100020301000f1005000100010000";
    /// Its TLV area.
    const REJECT_TLVS: &str = "0101000c020100020301000f1005000100010000";
    /// The bind request for subscription 1, transaction 1.
    const BIND_SUB1: &str = "0001004500040001010001";
    /// The bind request for subscription 0, transaction 1.
    const BIND_SUB0: &str = "0001004500040001010000";
    /// The indication selection request, transaction 2.
    const SELECT_REJECT: &str = "000200030005002102000100";
    /// The system-information selection request, transaction 3.
    const SELECT_SYSINFO: &str = "0003000300040018010001";
    /// The system-information read, transaction 4.
    const GET_SYSINFO: &str = "0004004d000000";
    /// The TLV area of the fake modem's OK answer: the result TLV only.
    const OK_RESULT_TLVS: &str = "02040000000000";
    /// A serving-system indication, which the transport ignores.
    const OTHER_IND: &str = "040700240008000105000200000200";

    #[test]
    fn a_missing_server_without_a_watcher_is_not_a_service_wait() {
        assert!(matches!(
            server_without_watcher::<u32>(None),
            Err(BridgeError::Unsupported { .. })
        ));
        assert!(matches!(server_without_watcher(Some(7_u32)), Ok(7)));
    }

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .filter_map(|i| s.get(i..i.saturating_add(2)))
            .filter_map(|pair| u8::from_str_radix(pair, 16).ok())
            .collect()
    }

    /// What the fake modem answers and what it got.
    #[derive(Default)]
    struct Modem {
        /// Result and error code per request message ID. A missing ID answers OK.
        answers: Vec<(u16, u16, u16)>,
        /// Frames waiting to be read.
        reads: VecDeque<Vec<u8>>,
        /// Every frame the client wrote.
        writes: Vec<Vec<u8>>,
        /// A `RegisterIndications` request whose first TLV has this type is refused (result 1,
        /// error 0x0011), whatever `answers` says.
        refuse_selection: Option<u8>,
    }

    fn lock(modem: &Mutex<Modem>) -> MutexGuard<'_, Modem> {
        modem.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// A transport that answers each request at once from the [`Modem`] script.
    struct FakeLink(Arc<Mutex<Modem>>);

    impl Transport for FakeLink {
        fn name(&self) -> &'static str {
            "fake-nas"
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
            let refused_selection = msg == 0x0003
                && modem.refuse_selection.is_some()
                && request.get(7).copied() == modem.refuse_selection;
            let (result, error) = if refused_selection {
                (1, 0x0011)
            } else {
                modem
                    .answers
                    .iter()
                    .find(|(id, _, _)| *id == msg)
                    .map_or((0, 0), |(_, r, e)| (*r, *e))
            };
            let [r0, r1] = result.to_le_bytes();
            let [e0, e1] = error.to_le_bytes();
            let reply = vec![
                0x02, t0, t1, m0, m1, 0x07, 0x00, 0x02, 0x04, 0x00, r0, r1, e0, e1,
            ];
            modem.reads.push_back(reply);
            modem.writes.push(request);
            Ok(())
        }

        fn close(&mut self) -> Result<(), BridgeError> {
            Ok(())
        }
    }

    fn transport(
        subscription: u8,
        answers: Vec<(u16, u16, u16)>,
    ) -> (NasRejectTransport<FakeLink>, Arc<Mutex<Modem>>) {
        let (transport, modem, _wake) = transport_with_wake(subscription, answers);
        (transport, modem)
    }

    fn transport_with_wake(
        subscription: u8,
        answers: Vec<(u16, u16, u16)>,
    ) -> (
        NasRejectTransport<FakeLink>,
        Arc<Mutex<Modem>>,
        Arc<ChangeHub>,
    ) {
        let modem = Arc::new(Mutex::new(Modem {
            answers,
            ..Modem::default()
        }));
        let link = Arc::clone(&modem);
        let connect: Connect<FakeLink> = Box::new(move || {
            QmiClient::new(QmiService::Nas, FakeLink(Arc::clone(&link))).map_err(into_bridge)
        });
        let wake = Arc::new(ChangeHub::new());
        (
            NasRejectTransport::new(
                TRANSPORT_SUB1,
                subscription,
                connect,
                Arc::clone(&wake),
                Box::new(|| false),
                Arc::new(AtomicBool::new(false)),
            ),
            modem,
            wake,
        )
    }

    /// The requests of a full set-up with the binding request `bind`.
    fn set_up_writes(bind: &str) -> Vec<Vec<u8>> {
        vec![
            hex(bind),
            hex(SELECT_REJECT),
            hex(SELECT_SYSINFO),
            hex(GET_SYSINFO),
        ]
    }

    fn written(modem: &Mutex<Modem>) -> Vec<Vec<u8>> {
        lock(modem).writes.clone()
    }

    fn reject_record(sub_id: Option<u8>, tlvs: Vec<u8>) -> Record {
        let mut ind = QmiIndication::new(RecordTime::received(7));
        ind.service = QmiService::Nas.id_u8();
        ind.message_id = nas::IND_NETWORK_REJECT;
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

    #[test]
    fn the_registry_accepts_both_transports_the_decoder_and_the_normalizer() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        let transports: Vec<&str> = registry.transports().iter().map(|t| t.entry.name).collect();
        assert_eq!(transports, vec![TRANSPORT_SUB0, TRANSPORT_SUB1]);
        let decoders: Vec<&str> = registry.decoders().iter().map(|d| d.name).collect();
        assert_eq!(decoders, vec![DECODER_NAME]);
        let normalizers: Vec<&str> = registry.normalizers().iter().map(|n| n.name).collect();
        assert_eq!(normalizers, vec![NORMALIZER_NAME]);
    }

    #[test]
    fn open_binds_the_subscription_and_turns_the_indication_on() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, Vec::new());
        transport.open()?;
        assert_eq!(written(&modem), set_up_writes(BIND_SUB1));
        assert!(matches!(transport.state, State::Listening(_)));
        // A second open is a no-op, never a second client.
        transport.open()?;
        assert_eq!(written(&modem).len(), 4);
        Ok(())
    }

    #[test]
    fn a_reject_indication_becomes_one_frame_and_other_messages_none() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, Vec::new());
        transport.open()?;
        lock(&modem).reads.push_back(hex(OTHER_IND));
        lock(&modem).reads.push_back(hex(REJECT_IND));
        let mut frame = Frame::new();
        // First the system information read at the set-up, with the message ID of the read.
        transport.read(&mut frame)?;
        let mut first = vec![1, 0x4D, 0x00];
        first.extend(hex(OK_RESULT_TLVS));
        assert_eq!(frame.bytes(), first.as_slice());
        assert!(matches!(
            transport.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        transport.read(&mut frame)?;
        let mut expected = vec![1, 0x68, 0x00];
        expected.extend(hex(REJECT_TLVS));
        assert_eq!(frame.bytes(), expected.as_slice());
        assert_eq!(frame.received_ns(), 42);
        // Nothing more queued: the read times out, so the reader loop asks again.
        assert!(matches!(
            transport.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        Ok(())
    }

    #[test]
    fn a_refused_indication_leaves_the_transport_idle_until_a_modem_restart()
    -> Result<(), BridgeError> {
        // The firmware answers the selection with result 1, error 0x0011 (missing argument).
        let (mut transport, modem, wake) = transport_with_wake(1, vec![(0x0003, 1, 0x0011)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Refused(_)));
        // Open again (as after a reader restart without a close): no new request.
        transport.open()?;
        assert_eq!(written(&modem).len(), 3);

        // A modem restart: the read sets the client up once more. The firmware refuses again, so
        // the transport waits for the next restart.
        wake.notify();
        let mut frame = Frame::new();
        assert!(matches!(
            transport.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        assert_eq!(written(&modem).len(), 6);
        assert!(matches!(transport.state, State::Refused(_)));
        Ok(())
    }

    #[test]
    fn a_restart_that_comes_after_the_refusal_is_not_lost() -> Result<(), BridgeError> {
        let (mut transport, modem, wake) = transport_with_wake(1, vec![(0x0003, 1, 0x0011)]);
        transport.open()?;
        // The restart notice comes before the read: the wait returns at once.
        wake.notify();
        wake.notify();
        let mut frame = Frame::new();
        let _ = transport.read(&mut frame);
        assert_eq!(
            written(&modem).len(),
            6,
            "one new set-up, not one for each notice"
        );
        Ok(())
    }

    #[test]
    fn the_shutdown_ends_a_refused_read_with_closed() -> Result<(), BridgeError> {
        let (mut transport, _modem, wake) = transport_with_wake(1, vec![(0x0003, 1, 0x0011)]);
        transport.open()?;
        wake.close();
        let mut frame = Frame::new();
        assert!(matches!(
            transport.read(&mut frame),
            Err(BridgeError::Closed { .. })
        ));
        Ok(())
    }

    #[test]
    fn a_refusal_that_the_restart_lifts_gives_a_listening_client() -> Result<(), BridgeError> {
        let (mut transport, modem, wake) = transport_with_wake(1, vec![(0x0003, 1, 0x0011)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Refused(_)));
        // After the restart the firmware accepts the selection.
        lock(&modem).answers.clear();
        wake.notify();
        let mut frame = Frame::new();
        let _ = transport.read(&mut frame);
        assert!(matches!(transport.state, State::Listening(_)));
        Ok(())
    }

    #[test]
    fn a_refused_system_info_selection_keeps_the_reject_indication() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, Vec::new());
        lock(&modem).refuse_selection = Some(nas::SYSTEM_INFO_SELECTION_TLV);
        transport.open()?;
        assert!(matches!(transport.state, State::Listening(_)));
        // No system information read after the refused selection.
        assert_eq!(
            written(&modem),
            vec![hex(BIND_SUB1), hex(SELECT_REJECT), hex(SELECT_SYSINFO)]
        );
        assert!(transport.pending_system_info.is_none());
        Ok(())
    }

    #[test]
    fn a_refused_reject_selection_keeps_the_system_info_indication() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, Vec::new());
        lock(&modem).refuse_selection = Some(nas::NETWORK_REJECT_SELECTION_TLV);
        transport.open()?;
        assert!(matches!(transport.state, State::Listening(_)));
        assert_eq!(written(&modem), set_up_writes(BIND_SUB1));
        assert!(transport.pending_system_info.is_some());
        Ok(())
    }

    #[test]
    fn a_failed_system_info_read_still_listens_with_no_first_frame() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, vec![(0x004D, 1, 0x0030)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Listening(_)));
        assert!(transport.pending_system_info.is_none());
        // The next read goes to the modem: nothing queued, so it is idle.
        let mut frame = Frame::new();
        assert!(matches!(
            transport.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        assert_eq!(written(&modem).len(), 4);
        Ok(())
    }

    #[test]
    fn a_system_info_indication_becomes_one_frame() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(0, vec![(0x004D, 1, 0x0030)]);
        transport.open()?;
        // A system-information indication with the GSM cipher domain TLV only.
        lock(&modem)
            .reads
            .push_back(hex("0409004e00040022010003"));
        let mut frame = Frame::new();
        transport.read(&mut frame)?;
        assert_eq!(frame.bytes(), [0, 0x4E, 0x00, 0x22, 0x01, 0x00, 0x03].as_slice());
        Ok(())
    }

    #[test]
    fn close_drops_a_waiting_system_info_frame() -> Result<(), BridgeError> {
        let (mut transport, _modem) = transport(1, Vec::new());
        transport.open()?;
        assert!(transport.pending_system_info.is_some());
        transport.close()?;
        assert!(transport.pending_system_info.is_none());
        Ok(())
    }

    /// QMI error `INVALID_QMI_CMD`: a real refusal of the message.
    const ERR_INVALID_CMD: u16 = 0x0047;
    /// QMI error `MALFORMED_MSG`: the request of the bridge is wrong.
    const ERR_MALFORMED: u16 = 0x0001;

    #[test]
    fn a_refused_secondary_binding_never_listens_on_the_wrong_subscription()
    -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, vec![(0x0045, 1, ERR_INVALID_CMD)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Refused(_)));
        // The selection is never sent: an unbound client would get the primary subscription.
        assert_eq!(written(&modem), vec![hex(BIND_SUB1)]);
        assert!(
            transport.real_refusal.load(Ordering::SeqCst),
            "INVALID_QMI_CMD is a real refusal"
        );
        Ok(())
    }

    #[test]
    fn a_refused_primary_binding_keeps_the_unbound_client() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(0, vec![(0x0045, 1, ERR_INVALID_CMD)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Listening(_)));
        assert_eq!(written(&modem), set_up_writes(BIND_SUB0));
        Ok(())
    }

    #[test]
    fn not_supported_is_a_real_refusal_too() -> Result<(), BridgeError> {
        let (mut transport, _modem) = transport(1, vec![(0x0045, 1, 0x005E)]);
        transport.open()?;
        assert!(transport.real_refusal.load(Ordering::SeqCst));
        Ok(())
    }

    #[test]
    fn a_malformed_answer_is_a_bridge_bug_and_not_a_refusal() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, vec![(0x0045, 1, ERR_MALFORMED)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Refused(_)));
        assert_eq!(written(&modem), vec![hex(BIND_SUB1)]);
        assert!(
            !transport.real_refusal.load(Ordering::SeqCst),
            "MALFORMED_MSG must never be stored as a firmware refusal"
        );
        Ok(())
    }

    #[test]
    fn a_stale_binding_refusal_leaves_the_health_list() {
        // A board of its own: the process-wide board is shared by parallel tests.
        let board = nj_health::HealthBoard::new();
        assert!(board.add_unsupported_request(nj_profile::REQUEST_NAS_SUBSCRIPTION_BIND));
        assert!(forget_listed_request(
            &board,
            nj_profile::REQUEST_NAS_SUBSCRIPTION_BIND
        ));
        assert!(nj_health::HealthSource::sample(&board).unsupported_requests.is_empty());
        assert!(!forget_listed_request(
            &board,
            nj_profile::REQUEST_NAS_SUBSCRIPTION_BIND
        ));
    }

    #[test]
    fn another_error_code_is_not_a_refusal() -> Result<(), BridgeError> {
        let (mut transport, _modem) = transport(1, vec![(0x0045, 1, 0x0030)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Refused(_)));
        assert!(!transport.real_refusal.load(Ordering::SeqCst));
        Ok(())
    }

    /// A transport whose profile lists the binding as refused.
    fn profile_unsupported(
        subscription: u8,
        answers: Vec<(u16, u16, u16)>,
    ) -> (
        NasRejectTransport<FakeLink>,
        Arc<Mutex<Modem>>,
        Arc<ChangeHub>,
    ) {
        let (mut transport, modem, wake) = transport_with_wake(subscription, answers);
        transport.bind_unsupported_by_profile = Box::new(|| true);
        (transport, modem, wake)
    }

    #[test]
    fn a_profile_that_lists_the_binding_as_refused_still_sends_it_one_time()
    -> Result<(), BridgeError> {
        // The profile entry came from a malformed answer of an old bridge: it is advice only.
        let (mut transport, modem, _wake) = profile_unsupported(0, Vec::new());
        transport.open()?;
        assert!(matches!(transport.state, State::Listening(_)));
        assert_eq!(written(&modem), set_up_writes(BIND_SUB0));
        let (mut transport, modem, _wake) = profile_unsupported(1, Vec::new());
        transport.open()?;
        assert!(matches!(transport.state, State::Listening(_)));
        assert_eq!(written(&modem), set_up_writes(BIND_SUB1));
        Ok(())
    }

    #[test]
    fn a_listed_refusal_that_the_firmware_confirms_stops_every_transport() -> Result<(), BridgeError>
    {
        let (mut first, modem, wake) = profile_unsupported(1, vec![(0x0045, 1, ERR_INVALID_CMD)]);
        first.open()?;
        assert!(matches!(first.state, State::Refused(_)));
        assert_eq!(written(&modem), vec![hex(BIND_SUB1)]);
        // A modem restart gives one look and no second request.
        wake.notify();
        let mut frame = Frame::new();
        assert!(matches!(
            first.read(&mut frame),
            Err(BridgeError::Timeout { .. })
        ));
        assert_eq!(written(&modem), vec![hex(BIND_SUB1)]);

        // Another transport that shares the flag sends no binding request at all.
        let (mut second, modem2, _wake2) = profile_unsupported(1, Vec::new());
        second.real_refusal = Arc::clone(&first.real_refusal);
        second.open()?;
        assert!(matches!(second.state, State::Refused(_)));
        assert!(written(&modem2).is_empty());
        Ok(())
    }

    #[test]
    fn a_malformed_binding_is_not_sent_again_after_a_modem_restart() -> Result<(), BridgeError> {
        let (mut transport, modem, wake) = transport_with_wake(1, vec![(0x0045, 1, ERR_MALFORMED)]);
        transport.open()?;
        assert!(matches!(transport.state, State::Refused(_)));
        assert_eq!(written(&modem), vec![hex(BIND_SUB1)]);
        wake.notify();
        let mut frame = Frame::new();
        let _ = transport.read(&mut frame);
        assert_eq!(
            written(&modem),
            vec![hex(BIND_SUB1)],
            "no second bind request"
        );
        assert!(matches!(transport.state, State::Refused(_)));
        Ok(())
    }

    #[test]
    fn a_failed_primary_binding_is_not_sent_again_after_a_reopen() -> Result<(), BridgeError> {
        let (mut transport, modem, _wake) =
            transport_with_wake(0, vec![(0x0045, 1, ERR_MALFORMED)]);
        transport.open()?;
        assert_eq!(written(&modem), set_up_writes(BIND_SUB0));
        // Close the client as a reader restart does, then open it again.
        transport.close()?;
        transport.open()?;
        let binds = written(&modem)
            .iter()
            .filter(|w| **w == hex(BIND_SUB0))
            .count();
        assert_eq!(binds, 1, "the binding request is sent one time");
        assert!(matches!(transport.state, State::Listening(_)));
        Ok(())
    }

    #[test]
    fn close_then_open_makes_a_new_client() -> Result<(), BridgeError> {
        let (mut transport, modem) = transport(1, Vec::new());
        transport.open()?;
        transport.close()?;
        transport.close()?;
        let mut frame = Frame::new();
        assert!(matches!(
            transport.read(&mut frame),
            Err(BridgeError::Closed { .. })
        ));
        transport.open()?;
        assert_eq!(written(&modem).len(), 8);
        assert!(transport.write(&frame).is_err());
        Ok(())
    }

    #[test]
    fn the_decoder_and_normalizer_give_a_reject_event_on_the_subscription_sim()
    -> Result<(), BridgeError> {
        let mut bytes = vec![1, 0x68, 0x00];
        bytes.extend(hex(REJECT_TLVS));
        let frame = Frame::from_bytes(&bytes, 9)?;
        let mut records = Vec::new();
        assert_eq!(make_decoder()?.decode(&frame, &mut records)?, 1);
        let record = records
            .first()
            .ok_or(BridgeError::Unsupported { what: "no record" })?;
        let events = normalize(record)?;
        assert_eq!(events.len(), 1);
        let event = events
            .first()
            .ok_or(BridgeError::Unsupported { what: "no event" })?;
        assert_eq!(event.sim, 1);
        assert_eq!(event.source, Source::Qmi as i32);
        assert_eq!(event.confidence, Confidence::High as i32);
        assert_eq!(event.ts_elapsed_ns, 9);
        let Some(Body::RejectReceived(reject)) = &event.body else {
            return Err(BridgeError::Unsupported {
                what: "not a reject",
            });
        };
        assert_eq!(reject.cause, 15);
        assert_eq!(reject.net_type, NetType::NrSa as i32);
        assert_eq!(reject.procedure, Procedure::Unspecified as i32);
        assert_eq!(reject.protection, Protection::Unspecified as i32);
        assert!(!reject.protected);
        Ok(())
    }

    #[test]
    fn the_normalizer_skips_other_records_and_refuses_bad_ones() -> Result<(), BridgeError> {
        // Another NAS indication and another service give nothing.
        let Record::Qmi(mut other) = reject_record(Some(0), hex(REJECT_TLVS)) else {
            return Err(BridgeError::Unsupported { what: "record" });
        };
        other.message_id = nas::IND_SERVING_SYSTEM;
        assert!(normalize(&Record::Qmi(other.clone()))?.is_empty());
        other.message_id = nas::IND_NETWORK_REJECT;
        other.service = QmiService::Dms.id_u8();
        assert!(normalize(&Record::Qmi(other))?.is_empty());
        // A reject without a subscription is not put on a guessed SIM.
        assert!(normalize(&reject_record(None, hex(REJECT_TLVS))).is_err());
        // A reject without its cause TLV is an input error, with no event.
        let no_cause = reject_record(Some(0), hex("0101000802010002"));
        assert!(matches!(
            normalize(&no_cause),
            Err(BridgeError::Malformed { .. })
        ));
        Ok(())
    }

    #[test]
    fn network_types_map_without_guessing() {
        assert_eq!(net_type(RadioInterface::Gsm), NetType::Gsm);
        assert_eq!(net_type(RadioInterface::Umts), NetType::Umts);
        assert_eq!(net_type(RadioInterface::TdScdma), NetType::Umts);
        assert_eq!(net_type(RadioInterface::Lte), NetType::Lte);
        assert_eq!(net_type(RadioInterface::Nr5g), NetType::NrSa);
        assert_eq!(net_type(RadioInterface::Other(0x0D)), NetType::Unspecified);
    }

    #[test]
    fn a_short_frame_is_a_decode_error() {
        let frame = Frame::from_bytes(&[1, 0x68], 0);
        let mut records = Vec::new();
        let result = frame.and_then(|f| make_decoder()?.decode(&f, &mut records));
        assert!(matches!(result, Err(BridgeError::Truncated { .. })));
        assert!(records.is_empty());
    }

    /// Device test of the QMI client for a lab phone. It runs only with `NJ_LAB_DEVICE=1`, as
    /// root, on a phone that is not anyone's daily phone. It only reads: DMS model and
    /// revision, NAS serving system and system selection preference, and it turns the
    /// network-reject indication on for its own client, which ends with the socket.
    mod lab_device {
        use super::super::*;
        use nj_qmi::{dms, nas};

        fn enabled() -> bool {
            std::env::var("NJ_LAB_DEVICE").is_ok_and(|v| v == "1")
        }

        fn client(service: QmiService) -> QmiClient<QrtrTransport> {
            let result = match lookup_service(service.id(), DEFAULT_LOOKUP_TIMEOUT) {
                Ok(result) => result,
                Err(err) => panic!("lookup of service {} failed: {err}", service.id()),
            };
            let Some(server) = resolve_on_modem(&result.map, service) else {
                panic!("no server of service {} on the modem node", service.id());
            };
            match QmiClient::connect_to(service, &server, QrtrSocket::factory()) {
                Ok(client) => client,
                Err(err) => panic!("connect to service {} failed: {err}", service.id()),
            }
        }

        fn assert_ok_with(resp: Result<nj_qmi::QmiResponse, QmiError>, tlv: u8, what: &str) {
            let resp = match resp {
                Ok(resp) => resp,
                Err(err) => panic!("{what}: {err}"),
            };
            assert!(resp.is_ok(), "{what}: {resp:?}");
            assert!(resp.tlv(tlv).is_some(), "{what}: no TLV {tlv:#04x}");
        }

        #[test]
        fn read_requests_return_ok_with_their_tlvs() {
            if !enabled() {
                return;
            }
            let mut dms_client = client(QmiService::Dms);
            assert_ok_with(dms::get_model(&mut dms_client), 0x01, "DMS GetModel");
            assert_ok_with(dms::get_revision(&mut dms_client), 0x01, "DMS GetRevision");
            let mut nas_client = client(QmiService::Nas);
            assert_ok_with(
                nas::get_serving_system(&mut nas_client),
                0x01,
                "NAS GetServingSystem",
            );
            assert_ok_with(
                nas::get_sys_sel_pref(&mut nas_client),
                0x11,
                "NAS GetSysSelPref",
            );
        }

        #[test]
        fn the_network_reject_indication_is_accepted() {
            if !enabled() {
                return;
            }
            let mut transport = match open_sub0() {
                Ok(transport) => transport,
                Err(err) => panic!("transport: {err}"),
            };
            if let Err(err) = transport.open() {
                panic!("open: {err}");
            }
            // A reject is rare on a home network: an idle read is the normal result.
            let mut frame = Frame::new();
            match transport.read(&mut frame) {
                Ok(()) => assert!(frame.bytes().len() >= FRAME_HEADER_LEN),
                Err(err) => assert!(matches!(err, BridgeError::Timeout { .. }), "{err}"),
            }
            assert!(transport.close().is_ok());
        }
    }
}
