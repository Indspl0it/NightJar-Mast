//! Wiring of the QRTR name service watcher.
//!
//! [`register`] adds the `qrtr` sink. Its factory starts the process-wide [`Watcher`]: a
//! persistent lookup of every service (service 0) on its own thread. The watcher tracks the
//! servers that appear and leave, also across a modem restart, so no port is kept after a
//! restart.
//!
//! A thread of its own blocks on the watcher subscription and wakes only for a service event. It
//! holds no timer and no polling loop. The sink that the registry holds only stops the watcher
//! at the shutdown; the thread then sees the end of the subscription and ends.
//!
//! * Every service event goes to the [`ModemLinkTracker`], the fast path of the modem
//!   watcher: the loss of the last modem server and its return.
//! * When the map is synced, the sink compares it with the hints of the active profile (the
//!   DIAG command endpoint, the DCI endpoint and the named QRTR services). Discovery always
//!   wins: the hints only cause a drift report. The sink logs each change of the drift list
//!   one time.
//!
//! Other components find a server with [`find_server`]. It answers only while the map is
//! synced, so a caller never uses a port from before a reset.
//!
//! The sink opens only `AF_QIPCRTR` sockets, through the watcher.

use std::collections::BTreeSet;
use std::sync::mpsc::{Receiver, TryRecvError};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::thread;

use log::{debug, info, warn};
use nj_core::{BridgeError, ChangeHub};
use nj_diag::cmd::DIAG_SERVICE;
use nj_proto::v1::NormalizedEvent;
use nj_qmi::{MODEM_NODE, QmiService, resolve_with_watcher};
use nj_qrtr::{
    MapDrift, QrtrSocket, SUBSCRIBER_QUEUE_LEN, Server, ServiceEvent, ServiceHint, ServiceMap,
    Watcher, map_drift,
};

use super::wiring_profile::PROFILE;
use super::wiring_remoteproc::ModemLinkTracker;
use super::{EventSink, Registry, SinkContext};
use crate::runtime::ShutdownHandle;

/// Service 0 asks the name service for every service.
const ALL_SERVICES: u32 = 0;

/// The most service events that one drain takes. It matches the subscriber queue, so a sink
/// that drains at every idle wake never falls behind.
const MAX_EVENTS_PER_DRAIN: usize = SUBSCRIBER_QUEUE_LEN;

/// The most drift items kept and logged. Later items are counted in the last line.
const MAX_DRIFT_ITEMS: usize = 32;

/// The process-wide watcher. The sink factory starts it and the sink close stops it.
static WATCHER: Mutex<Option<Watcher>> = Mutex::new(None);

fn watcher_slot() -> MutexGuard<'static, Option<Watcher>> {
    // The slot holds a whole watcher or nothing, so a poisoned lock still holds a valid value.
    WATCHER.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Registers the `qrtr` sink.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_sink("qrtr", make_sink);
}

fn make_sink(context: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
    // After a socket failure the watcher waits for a device event (a change notice of the
    // shutdown handle) and not for a timer. The shutdown closes the hub, which ends the thread.
    let retry = Arc::new(ChangeHub::new());
    context.shutdown.add_change_listener(Arc::clone(&retry));
    let watcher = Watcher::start_with_retry_hub(ALL_SERVICES, QrtrSocket::factory(), retry)?;
    let events = watcher.subscribe();
    // A modem event asks for a re-sync. The first lookup of a new watcher is already a fresh list.
    let handle = watcher.resync_handle();
    crate::uevents::set_resync(Arc::new(move || handle.request()));
    // A second start replaces the first watcher. Stop the old one outside the lock.
    let old = watcher_slot().replace(watcher);
    if let Some(mut old) = old {
        old.stop();
    }
    let sink = QrtrSink::new(
        events,
        Box::new(resubscribe),
        Box::new(active_hints),
        ModemLinkTracker::new(),
        context.shutdown.clone(),
    );
    thread::Builder::new()
        .name("nj-qrtr-events".to_owned())
        .spawn(move || run_events(sink))
        .map_err(|source| BridgeError::Io {
            op: "qrtr event thread start",
            source,
        })?;
    Ok(Box::new(QrtrHandle))
}

/// The body of the event thread. It blocks until a service event comes, applies it, takes the
/// events that queued up, and checks the drift. It ends when the watcher is gone.
fn run_events(mut sink: QrtrSink) {
    while let Some(events) = sink.events.as_ref() {
        match events.recv() {
            Ok(event) => {
                sink.apply(event);
                sink.drain();
            }
            Err(_) => {
                // The subscription ended: the watcher stopped or replaced its channel.
                sink.reconnect();
                sink.check_drift();
            }
        }
    }
}

/// The sink that the registry holds. It takes no event; it stops the watcher at the shutdown.
struct QrtrHandle;

impl EventSink for QrtrHandle {
    fn name(&self) -> &'static str {
        "qrtr"
    }

    fn send(&mut self, _event: &NormalizedEvent) -> Result<(), BridgeError> {
        Ok(())
    }

    fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
        Ok(())
    }

    fn close(&mut self) {
        let watcher = watcher_slot().take();
        if let Some(mut watcher) = watcher {
            watcher.stop();
        }
    }
}

/// A new subscription to the process-wide watcher, or `None` when it is stopped.
fn resubscribe() -> Option<Receiver<ServiceEvent>> {
    watcher_slot().as_ref().map(Watcher::subscribe)
}

/// The first present server with this service and version on the modem node, from the
/// process-wide watcher. `None` while the watcher does not run or its map is not synced.
pub(crate) fn find_server(service: u32, version: u32) -> Option<Server> {
    watcher_slot()
        .as_ref()
        .and_then(|watcher| watcher.find_on_node(service, version, MODEM_NODE))
}

/// What the process-wide watcher knows about one QMI service on the modem node.
#[derive(Debug, Clone, Copy)]
pub(crate) enum ServiceLookup {
    /// No watcher runs, so the caller asks the name service itself.
    NoWatcher,
    /// The watcher runs but has no such server (or its list is not complete yet).
    Absent,
    /// The first server of the service on the modem node.
    Found(Server),
}

/// The first server of `service` on the modem node, from the process-wide watcher. It answers
/// only while the watcher map is synced, so a caller never uses a port from before a reset.
pub(crate) fn resolve_service(service: QmiService) -> ServiceLookup {
    match watcher_slot().as_ref() {
        None => ServiceLookup::NoWatcher,
        Some(watcher) => resolve_with_watcher(watcher, service)
            .map_or(ServiceLookup::Absent, ServiceLookup::Found),
    }
}

/// The service hints of a profile.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
struct ProfileHints {
    /// Endpoints with a service, a version, a node and a port.
    endpoints: Vec<ServiceHint>,
    /// Named services: name and service number, expected on the modem node in any version.
    named: Vec<(String, u32)>,
}

/// The hints of the active profile.
fn active_hints() -> ProfileHints {
    hints_of(&PROFILE.active().profile)
}

fn hints_of(profile: &nj_profile::Profile) -> ProfileHints {
    let mut endpoints = Vec::new();
    if let Some(cmd) = profile.transports.diag_cmd {
        endpoints.push(ServiceHint::new(
            cmd.svc,
            cmd.version,
            cmd.node,
            Some(cmd.port),
        ));
    }
    if let Some(dci) = profile.transports.dci {
        endpoints.push(ServiceHint::new(
            DIAG_SERVICE,
            dci.version,
            MODEM_NODE,
            Some(dci.port),
        ));
    }
    // The expected map is profile data. A service that the profile says this phone does not
    // offer on the modem node (checked on the phone) is not expected, so it is no drift.
    let named = profile
        .qrtr_services
        .iter()
        .filter(|(name, _)| !profile.qrtr_service_not_on_modem(name))
        .map(|(name, service)| (name.clone(), *service))
        .collect();
    ProfileHints { endpoints, named }
}

/// One line per difference between the hints and the synced map, at most
/// [`MAX_DRIFT_ITEMS`] lines. The lines are sorted, so equal drift gives equal lists.
fn drift_items(hints: &ProfileHints, map: &ServiceMap) -> Vec<String> {
    let mut items = BTreeSet::new();
    for drift in map_drift(&hints.endpoints, map) {
        let line = match drift {
            MapDrift::Missing(hint) => {
                let (service, version, node) = (hint.service, hint.version, hint.node);
                format!("service {service} version {version} on node {node} is missing")
            }
            MapDrift::PortMoved { hint, found } => {
                let (service, version, node) = (hint.service, hint.version, hint.node);
                let (old, new) = (hint.port.unwrap_or_default(), found.port);
                format!(
                    "service {service} version {version} on node {node} moved from port {old} to port {new}"
                )
            }
            _ => format!("service drift {drift:?}"),
        };
        items.insert(line);
    }
    for (name, service) in &hints.named {
        let present = map
            .servers()
            .iter()
            .any(|s| s.service == *service && s.node == MODEM_NODE);
        if !present {
            items.insert(format!(
                "named service {name} ({service}) is missing on the modem node"
            ));
        }
    }
    let total = items.len();
    let mut lines: Vec<String> = items.into_iter().take(MAX_DRIFT_ITEMS).collect();
    if total > MAX_DRIFT_ITEMS
        && let Some(last) = lines.last_mut()
    {
        let shown = MAX_DRIFT_ITEMS.saturating_sub(1);
        *last = format!("{} more drift items", total.saturating_sub(shown));
    }
    lines
}

/// Makes a new subscription after the old one disconnected.
type Resubscribe = Box<dyn Fn() -> Option<Receiver<ServiceEvent>> + Send>;

/// Gives the hints of the active profile.
type HintSource = Box<dyn Fn() -> ProfileHints + Send>;

/// Drains the watcher subscription on the writer thread.
struct QrtrSink {
    events: Option<Receiver<ServiceEvent>>,
    resubscribe: Resubscribe,
    hints: HintSource,
    tracker: ModemLinkTracker,
    /// The map as the subscription tells it.
    map: ServiceMap,
    synced: bool,
    /// The last drift list that was logged.
    drift: Vec<String>,
    /// The drift items that were warned about since the modem node was last empty.
    drift_logged: BTreeSet<String>,
    /// True after the note that the modem node has no service yet.
    modem_absent_noted: bool,
    /// Times the subscription disconnected and was made again.
    resubscribes: u64,
    /// The shutdown handle. A change notice on it wakes the readers that wait for a device event,
    /// so a QMI reader opens again when its service comes back after a modem restart.
    shutdown: ShutdownHandle,
}

impl QrtrSink {
    fn new(
        events: Receiver<ServiceEvent>,
        resubscribe: Resubscribe,
        hints: HintSource,
        tracker: ModemLinkTracker,
        shutdown: ShutdownHandle,
    ) -> Self {
        Self {
            events: Some(events),
            resubscribe,
            hints,
            tracker,
            map: ServiceMap::new(),
            synced: false,
            drift: Vec::new(),
            drift_logged: BTreeSet::new(),
            modem_absent_noted: false,
            resubscribes: 0,
            shutdown,
        }
    }

    fn apply(&mut self, event: ServiceEvent) {
        self.tracker.on_event(&event);
        if matches!(event, ServiceEvent::Added(_) | ServiceEvent::Removed(_)) {
            // A modem client that waits for a service tries again now.
            crate::uevents::service_hub().notify();
            // Readers wait on the change hubs of the shutdown handle, not on the service hub.
            self.shutdown.notify_change();
        }
        match event {
            ServiceEvent::Added(server) => {
                // Only a service that appears on the modem node can end a wait for that service.
                if server.node == MODEM_NODE {
                    crate::service_wait::notify_added(server.service);
                }
                let _ = self.map.insert(server);
            }
            ServiceEvent::Removed(server) => {
                let _ = self.map.remove(server.addr());
            }
            ServiceEvent::Synced => {
                self.synced = true;
                // A reader cannot use a server before the list is complete, so the readers that
                // wait look again now.
                crate::service_wait::notify_all();
            }
            _ => {}
        }
    }

    /// Takes at most [`MAX_EVENTS_PER_DRAIN`] events, then checks the drift.
    fn drain(&mut self) {
        let mut disconnected = false;
        if let Some(events) = self.events.as_ref() {
            let mut taken = Vec::new();
            while taken.len() < MAX_EVENTS_PER_DRAIN {
                match events.try_recv() {
                    Ok(event) => taken.push(event),
                    Err(TryRecvError::Empty) => break,
                    Err(TryRecvError::Disconnected) => {
                        disconnected = true;
                        break;
                    }
                }
            }
            for event in taken {
                self.apply(event);
            }
        }
        if disconnected || self.events.is_none() {
            self.reconnect();
        }
        self.check_drift();
    }

    /// Makes a new subscription. Its first events are the whole map again, so the local map
    /// starts empty and unsynced. The link tracker keeps its state.
    fn reconnect(&mut self) {
        let was_connected = self.events.take().is_some();
        self.map = ServiceMap::new();
        self.synced = false;
        self.events = (self.resubscribe)();
        if was_connected {
            self.resubscribes = self.resubscribes.saturating_add(1);
            warn!(
                "qrtr: the service subscription disconnected; subscribed again ({} times)",
                self.resubscribes
            );
        }
    }

    fn check_drift(&mut self) {
        if !self.synced {
            return;
        }
        // Before the modem is up its node has no server at all. Every hint is then missing, which
        // says nothing about the profile. A new modem boot starts a new report.
        if !self.map.servers().iter().any(|s| s.node == MODEM_NODE) {
            if !self.modem_absent_noted {
                self.modem_absent_noted = true;
                debug!("qrtr: no service on the modem node yet; map drift is not checked");
            }
            self.drift.clear();
            self.drift_logged.clear();
            return;
        }
        self.modem_absent_noted = false;
        let items = drift_items(&(self.hints)(), &self.map);
        if items == self.drift {
            return;
        }
        if items.is_empty() {
            info!("qrtr: the service map agrees with the profile hints again");
        } else {
            for item in &items {
                // QRTR ports change at each boot and services arrive one by one, so drift is
                // news only the first time per modem boot: a moved port is an info note, a
                // missing service a debug line. Repeats are debug lines.
                let first = self.drift_logged.insert(item.clone());
                if first && item.contains("moved from port") {
                    info!("qrtr map drift: {item}; the discovered map is used");
                } else {
                    debug!("qrtr map drift: {item}; the discovered map is used");
                }
            }
        }
        self.drift = items;
    }

    /// Takes the watcher notices that wait now. The tests call this where the writer thread would
    /// call [`EventSink::send`] or [`EventSink::dropped`].
    #[cfg(test)]
    fn poll(&mut self) {
        self.drain();
    }
}

impl EventSink for QrtrSink {
    fn name(&self) -> &'static str {
        "qrtr"
    }

    fn send(&mut self, _event: &NormalizedEvent) -> Result<(), BridgeError> {
        self.drain();
        Ok(())
    }

    fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
        self.drain();
        Ok(())
    }

    fn close(&mut self) {
        self.events = None;
        let watcher = watcher_slot().take();
        if let Some(mut watcher) = watcher {
            watcher.stop();
        }
    }
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;
    use std::sync::Arc;
    use std::sync::mpsc::{SyncSender, sync_channel};

    use nj_profile::model::{DciEndpoint, QrtrEndpoint};
    use nj_remoteproc::ModemWatch;

    use super::*;

    fn server(service: u32, version: u32, node: u32, port: u32) -> Server {
        Server::from_raw(service, version, node, port)
    }

    fn reference_hints() -> ProfileHints {
        ProfileHints {
            endpoints: vec![ServiceHint::new(4097, 1, 0, Some(35))],
            named: vec![("nas".to_owned(), 3), ("efs".to_owned(), 21)],
        }
    }

    fn sink(hints: ProfileHints) -> (QrtrSink, SyncSender<ServiceEvent>) {
        let (tx, rx) = sync_channel(64);
        let watch = Arc::new(ModemWatch::new());
        let sink = QrtrSink::new(
            rx,
            Box::new(|| None),
            Box::new(move || hints.clone()),
            ModemLinkTracker::on(&watch),
            ShutdownHandle::default(),
        );
        (sink, tx)
    }

    fn send(tx: &SyncSender<ServiceEvent>, events: &[ServiceEvent]) {
        for event in events {
            assert!(tx.try_send(*event).is_ok());
        }
    }

    #[test]
    fn an_added_or_removed_service_wakes_the_readers_of_the_shutdown_handle() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let (mut sink, _tx) = sink(reference_hints());
        let hub = Arc::new(ChangeHub::new());
        sink.shutdown.add_change_listener(Arc::clone(&hub));
        let seen = hub.epoch();

        sink.apply(ServiceEvent::Added(server(3, 1, 0, 9)));
        assert!(hub.epoch() > seen, "an added service must wake the readers");

        let seen = hub.epoch();
        sink.apply(ServiceEvent::Removed(server(3, 1, 0, 9)));
        assert!(
            hub.epoch() > seen,
            "a removed service must wake the readers"
        );

        let seen = hub.epoch();
        sink.apply(ServiceEvent::Synced);
        assert_eq!(hub.epoch(), seen, "a sync alone changes no service");
    }

    #[test]
    fn a_burst_of_unrelated_adds_wakes_a_service_waiter_zero_times_and_its_service_once() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        const AWAITED: u32 = 9_201;
        let (mut sink, _tx) = sink(reference_hints());
        let waiter = crate::service_wait::hub(AWAITED);
        let seen = waiter.epoch();
        // 60 other services on the modem node, and the awaited service on another node.
        for service in 1..=60u32 {
            sink.apply(ServiceEvent::Added(server(service, 1, 0, 100 + service)));
        }
        sink.apply(ServiceEvent::Added(server(AWAITED, 1, 1, 7)));
        assert_eq!(waiter.epoch(), seen, "no wake for unrelated adds");
        // The awaited service on the modem node wakes the waiter one time.
        sink.apply(ServiceEvent::Added(server(AWAITED, 1, 0, 8)));
        assert_eq!(waiter.epoch(), seen.saturating_add(1));
        // A removal wakes nobody: a waiter needs the service to come, not to leave.
        sink.apply(ServiceEvent::Removed(server(AWAITED, 1, 0, 8)));
        assert_eq!(waiter.epoch(), seen.saturating_add(1));
    }

    #[test]
    fn the_first_complete_list_wakes_the_service_waiters() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        const AWAITED: u32 = 9_202;
        let (mut sink, _tx) = sink(ProfileHints::default());
        let waiter = crate::service_wait::hub(AWAITED);
        let seen = waiter.epoch();
        sink.apply(ServiceEvent::Synced);
        assert!(waiter.epoch() > seen);
    }

    #[test]
    fn no_drift_is_checked_while_the_modem_node_has_no_service() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let (mut sink, tx) = sink(reference_hints());
        send(
            &tx,
            &[
                ServiceEvent::Added(server(3, 1, 1, 9)),
                ServiceEvent::Synced,
            ],
        );
        sink.poll();
        assert!(sink.synced);
        assert!(sink.drift.is_empty());
        assert!(sink.drift_logged.is_empty());
    }

    #[test]
    fn a_drift_item_is_warned_once_for_each_modem_boot() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let (mut sink, tx) = sink(reference_hints());
        send(
            &tx,
            &[
                ServiceEvent::Added(server(4097, 1, 0, 35)),
                ServiceEvent::Synced,
            ],
        );
        sink.poll();
        assert_eq!(sink.drift_logged.len(), 2, "nas and efs are missing");
        // NAS comes, then goes: its item is seen again but not warned again.
        send(&tx, &[ServiceEvent::Added(server(3, 1, 0, 9))]);
        sink.poll();
        send(&tx, &[ServiceEvent::Removed(server(3, 1, 0, 9))]);
        sink.poll();
        assert_eq!(sink.drift_logged.len(), 2);
        // The modem goes away: the next boot starts a new report.
        send(
            &tx,
            &[
                ServiceEvent::Removed(server(4097, 1, 0, 35)),
                ServiceEvent::Added(server(1, 1, 1, 5)),
            ],
        );
        sink.poll();
        assert!(sink.drift_logged.is_empty());
    }

    #[test]
    fn hints_come_from_the_diag_endpoints_and_the_named_services() {
        let mut profile = nj_profile::Profile::generic();
        assert_eq!(hints_of(&profile), ProfileHints::default());
        profile.transports.diag_cmd = Some(QrtrEndpoint {
            svc: 4097,
            version: 1,
            node: 0,
            port: 35,
        });
        profile.transports.dci = Some(DciEndpoint {
            version: 3,
            port: 38,
        });
        profile.qrtr_services = BTreeMap::from([("nas".to_owned(), 3)]);
        let hints = hints_of(&profile);
        assert_eq!(
            hints.endpoints,
            vec![
                ServiceHint::new(4097, 1, 0, Some(35)),
                ServiceHint::new(4097, 3, 0, Some(38)),
            ]
        );
        assert_eq!(hints.named, vec![("nas".to_owned(), 3)]);
    }

    #[test]
    fn a_service_the_profile_says_is_not_on_the_modem_node_is_not_expected() {
        let mut profile = nj_profile::Profile::generic();
        profile.qrtr_services = BTreeMap::from([
            ("nas".to_owned(), 3),
            ("rmtfs".to_owned(), 14),
            ("tftp".to_owned(), 4096),
        ]);
        let mut map = ServiceMap::new();
        let _ = map.insert(server(3, 1, 0, 9));
        // Without the list, the two services are drift.
        let before = drift_items(&hints_of(&profile), &map);
        assert_eq!(before.len(), 2, "{before:?}");
        // With the list, the expected map has only NAS and there is no drift.
        profile.qrtr_not_on_modem = vec!["rmtfs".to_owned(), "tftp".to_owned()];
        let hints = hints_of(&profile);
        assert_eq!(hints.named, vec![("nas".to_owned(), 3)]);
        assert!(drift_items(&hints, &map).is_empty());
        // A listed service that does appear is still not reported: the map is not strict.
        let _ = map.insert(server(14, 1, 0, 4));
        assert!(drift_items(&hints, &map).is_empty());
    }

    #[test]
    fn no_drift_when_the_map_has_every_hint() {
        let mut map = ServiceMap::new();
        for s in [
            server(4097, 1, 0, 35),
            server(3, 1, 0, 9),
            server(21, 1, 0, 12),
        ] {
            let _ = map.insert(s);
        }
        assert!(drift_items(&reference_hints(), &map).is_empty());
    }

    #[test]
    fn missing_moved_and_named_services_are_drift() {
        let mut map = ServiceMap::new();
        let _ = map.insert(server(4097, 1, 0, 36));
        // NAS exists only on another node, so it counts as missing.
        let _ = map.insert(server(3, 1, 1, 9));
        let items = drift_items(&reference_hints(), &map);
        assert_eq!(items.len(), 3, "{items:?}");
        assert!(
            items
                .iter()
                .any(|i| i.contains("moved from port 35 to port 36"))
        );
        assert!(items.iter().any(|i| i.contains("nas (3)")));
        assert!(items.iter().any(|i| i.contains("efs (21)")));
    }

    #[test]
    fn the_drift_list_is_bounded() {
        let named = (0..100u32)
            .map(|i| (format!("s{i:03}"), 1000 + i))
            .collect();
        let hints = ProfileHints {
            endpoints: Vec::new(),
            named,
        };
        let items = drift_items(&hints, &ServiceMap::new());
        assert_eq!(items.len(), MAX_DRIFT_ITEMS);
        assert_eq!(
            items.last().map(String::as_str),
            Some("69 more drift items")
        );
    }

    #[test]
    fn the_sink_follows_the_subscription_and_checks_drift_only_when_synced() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let (mut sink, tx) = sink(reference_hints());
        send(&tx, &[ServiceEvent::Added(server(4097, 1, 0, 35))]);
        sink.poll();
        assert_eq!(sink.map.len(), 1);
        assert!(!sink.synced);
        assert!(sink.drift.is_empty(), "no drift check before the sync");

        send(&tx, &[ServiceEvent::Synced]);
        sink.poll();
        assert!(sink.synced);
        assert_eq!(sink.drift.len(), 2, "nas and efs are missing");

        send(
            &tx,
            &[
                ServiceEvent::Added(server(3, 1, 0, 9)),
                ServiceEvent::Added(server(21, 1, 0, 12)),
            ],
        );
        sink.poll();
        assert!(sink.drift.is_empty());

        // A removed server is gone from the map: its port is never used again.
        send(&tx, &[ServiceEvent::Removed(server(4097, 1, 0, 35))]);
        sink.poll();
        assert!(sink.map.find(4097, 1).is_none());
        assert_eq!(sink.drift.len(), 1);
    }

    #[test]
    fn a_disconnected_subscription_is_made_again_from_an_empty_map() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let (mut sink, tx) = sink(ProfileHints::default());
        send(
            &tx,
            &[
                ServiceEvent::Added(server(2, 1, 0, 7)),
                ServiceEvent::Synced,
            ],
        );
        sink.poll();
        assert!(sink.synced);
        drop(tx);
        sink.poll();
        // The test resubscribe gives no subscription: the map is empty and unsynced.
        assert!(sink.events.is_none());
        assert!(sink.map.is_empty());
        assert!(!sink.synced);
        assert_eq!(sink.resubscribes, 1);
        // Later drains try again but do not count a new disconnect.
        sink.poll();
        assert_eq!(sink.resubscribes, 1);
    }

    #[test]
    fn modem_events_reach_the_link_tracker() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let (mut sink, tx) = sink(ProfileHints::default());
        send(
            &tx,
            &[
                ServiceEvent::Added(server(2, 1, 0, 7)),
                ServiceEvent::Synced,
                ServiceEvent::Removed(server(2, 1, 0, 7)),
            ],
        );
        sink.poll();
        assert!(sink.tracker.is_down());
        send(&tx, &[ServiceEvent::Added(server(2, 1, 0, 8))]);
        sink.poll();
        assert!(!sink.tracker.is_down());
    }

    #[test]
    fn find_server_answers_nothing_without_a_watcher() {
        let _ = watcher_slot().take();
        assert_eq!(find_server(4097, 1), None);
    }
}
