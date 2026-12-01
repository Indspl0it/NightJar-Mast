//! Wiring of the modem remote processor watcher.
//!
//! [`register`] adds three entries:
//!
//! * the `remoteproc` transport: it reads the modem state from sysfs and gives one frame per
//!   state change;
//! * the `remoteproc` decoder for that transport: frame to `RemoteprocEvent` record;
//! * the `remoteproc` normalizer: record to `ModemCrash` event for the app.
//!
//! The runtime resets the clock fits of every decode thread when a remote processor record
//! comes, because a restarted modem starts its clock again.
//!
//! After a modem restart, every component that talks to the modem sets up its channel again.
//! Such a component holds a [`RestartGate`] and calls [`RestartGate::check`] before it uses
//! its channel. Two components hold a gate:
//!
//! * the EFS2 reader drops its session, so its next client runs HELLO first;
//! * the mask thread ends the `diag_mdlog` session, so that a new session applies the cfg file
//!   again, because a restarted modem starts with no log mask.
//!
//! Both pass no clients to [`RestartGate::check`] and handle the restart themselves. A
//! component can also pass its clients, and each client type then says what "set up again"
//! means through [`RestartAware`]:
//!
//! * an EFS2 client runs HELLO before its next request;
//! * a QMI client closes; its owner connects again, which looks up the service on the QRTR
//!   name service again, because the port changes after a restart;
//! * a DIAG command channel closes; its owner looks up the DIAG service again and opens a new
//!   channel.
//!
//! The restart signal is one counter, so a component that checks late still sees the restart
//! once and never misses it.
//!
//! The watcher reads sysfs only and opens no socket. Its fast path is the QRTR link: the
//! owner of the QRTR service watcher feeds its events to a [`ModemLinkTracker`], which tells
//! the watcher when the modem link goes down and comes back.

use std::sync::Arc;

use log::{info, warn};
use nj_core::{
    BridgeError, Decoder, Normalize, NormalizeContext, Record, RemoteprocState, Transport,
};
use nj_diag::cmd::DiagChannel;
use nj_efs2::{Efs2Client, Efs2Port};
use nj_health::{HealthBoard, ModemState, global_board};
use nj_proto::v1::NormalizedEvent;
use nj_proto::v1::normalized_event::Body;
use nj_qmi::{MODEM_NODE, QmiClient};
use nj_qrtr::ServiceEvent;
use nj_remoteproc::{
    ModemWatch, RemoteprocDecoder, RemoteprocNormalizer, RemoteprocTransport, RestartNotice,
    RestartSubscriber, TRANSPORT_NAME, WatcherConfig,
};

use super::{DecoderEntry, Registry, TransportEntry};
use crate::restart_record;

/// The transports whose frames the `remoteproc` decoder gets.
const REMOTEPROC_TRANSPORTS: &[&str] = &[TRANSPORT_NAME];

/// Registers the watcher transport, its decoder and its normalizer.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_transport(TransportEntry {
        name: TRANSPORT_NAME,
        factory: open_watcher,
        codec: None,
        // The records carry no modem timestamp. The value only has to be valid.
        nominal_ns_per_tick: 1.0,
    });
    registry.add_decoder(DecoderEntry {
        name: "remoteproc",
        transports: REMOTEPROC_TRANSPORTS,
        factory: make_decoder,
    });
    registry.add_normalizer("remoteproc", make_normalizer);
}

/// Makes the watcher transport. All instances share the process-wide watcher state, so a
/// reconnect keeps the last state, the counters and the restart count.
fn open_watcher() -> Result<Box<dyn Transport>, BridgeError> {
    Ok(Box::new(RemoteprocTransport::new(
        Arc::clone(ModemWatch::global()),
        WatcherConfig::device(),
    )))
}

fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    Ok(Box::new(RemoteprocDecoder::new()))
}

fn make_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
    Ok(Box::new(BoardNormalizer {
        inner: RemoteprocNormalizer::new(),
        board: global_board(),
    }))
}

/// The health state of the modem for a remote processor state.
fn modem_state(state: RemoteprocState) -> ModemState {
    match state {
        RemoteprocState::Running => ModemState::Running,
        RemoteprocState::Offline => ModemState::Offline,
        RemoteprocState::Crashed => ModemState::Crashed,
        // The state enum is open for new states: a state this build does not know is unknown.
        _ => ModemState::Unknown,
    }
}

/// The remote processor normalizer, plus the modem state on the health board. The watcher gives
/// one record for each state change, so the board changes only then and the health silence
/// check always knows if the modem runs.
struct BoardNormalizer {
    inner: RemoteprocNormalizer,
    board: Arc<HealthBoard>,
}

impl Normalize<NormalizedEvent> for BoardNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        if let Record::Remoteproc(event) = record {
            self.board.set_modem(modem_state(event.to));
        }
        let first_new = out.len();
        let result = self.inner.normalize(record, ctx, out);
        // The restart record takes the change and its number goes into the event, so that the
        // app sees each restart once, live or from the record in `HelloAck`.
        if let Some(store) = restart_record::global() {
            for event in out.iter_mut().skip(first_new) {
                stamp_restart(store, event);
            }
        }
        result
    }
}

/// Takes a modem state event into the restart record and writes the number of the record into
/// the event. Every other event stays as it is.
fn stamp_restart(store: &restart_record::Store, event: &mut NormalizedEvent) {
    let (ts_elapsed_ns, ts_wall_ms) = (event.ts_elapsed_ns, event.ts_wall_ms);
    if let Some(Body::ModemCrash(crash)) = &mut event.body {
        let stamp = store.observe(crash, ts_elapsed_ns, ts_wall_ms);
        crash.restart_generation = stamp.generation;
        crash.restart_count = stamp.count;
        if stamp.crash_marker_seq != 0 {
            // A restart carries the marker of the crash before it, so a health row for the
            // restart links to the same snapshot.
            crash.crash_marker_seq = stamp.crash_marker_seq;
        }
    }
}

/// The most modem servers that [`ModemLinkTracker`] keeps. It matches the QRTR map limit.
const MAX_LINK_SERVERS: usize = nj_qrtr::MAX_SERVERS;

/// Turns QRTR service events into modem link signals for the watcher: the fast path.
///
/// When the last server on the modem node leaves (a modem stop, or the network reset that
/// the QRTR socket reports at a modem restart), the link is down. When a modem server comes
/// back after that, the link is up. The watcher then reads the state at once, and a modem
/// that restarted faster than one poll still counts as a restart.
///
/// The owner of the QRTR service watcher feeds every event of its subscription to
/// [`ModemLinkTracker::on_event`].
#[derive(Debug)]
pub(crate) struct ModemLinkTracker {
    watch: Arc<ModemWatch>,
    servers: Vec<(u32, u32, u32, u32)>,
    down: bool,
}

impl ModemLinkTracker {
    /// A tracker that reports to the bridge watcher state.
    pub(crate) fn new() -> Self {
        Self::on(ModemWatch::global())
    }

    /// A tracker that reports to the given watcher state.
    pub(crate) fn on(watch: &Arc<ModemWatch>) -> Self {
        Self {
            watch: Arc::clone(watch),
            servers: Vec::new(),
            down: false,
        }
    }

    /// Handles one service event. Servers on other nodes are ignored.
    pub(crate) fn on_event(&mut self, event: &ServiceEvent) {
        match event {
            ServiceEvent::Added(server) if server.node == MODEM_NODE => {
                let key = (server.service, server.instance, server.version, server.port);
                if !self.servers.contains(&key) && self.servers.len() < MAX_LINK_SERVERS {
                    self.servers.push(key);
                }
                if self.down {
                    self.down = false;
                    info!("modem link is back on the QRTR side");
                    self.watch.report_link_up();
                }
            }
            ServiceEvent::Removed(server) if server.node == MODEM_NODE => {
                let key = (server.service, server.instance, server.version, server.port);
                let before = self.servers.len();
                self.servers.retain(|known| *known != key);
                let removed = self.servers.len() < before;
                // Only the removal of the last known modem server is a link loss. A removal of
                // a server this tracker never saw proves nothing.
                if removed && self.servers.is_empty() && !self.down {
                    self.down = true;
                    info!("modem link is lost on the QRTR side");
                    self.watch.report_link_down();
                }
            }
            _ => {}
        }
    }

    /// True while the modem link is down. Only the tests read it.
    #[cfg(test)]
    pub(crate) fn is_down(&self) -> bool {
        self.down
    }
}

/// A modem client that must set up its channel again after a modem restart.
pub(crate) trait RestartAware {
    /// A short, fixed name for logs.
    fn restart_name(&self) -> &'static str;

    /// Prepares the client for the restarted modem. It never blocks and never talks to the
    /// modem; the next request of the client does that.
    fn modem_restarted(&mut self);
}

impl<P: Efs2Port> RestartAware for Efs2Client<P> {
    fn restart_name(&self) -> &'static str {
        "efs2"
    }

    /// The next request runs HELLO first.
    fn modem_restarted(&mut self) {
        self.notify_modem_restart();
    }
}

impl<T: Transport> RestartAware for QmiClient<T> {
    fn restart_name(&self) -> &'static str {
        "qmi"
    }

    /// Closes the client. Every outstanding transaction ends with `Closed`, and the owner
    /// connects again with a new service lookup.
    fn modem_restarted(&mut self) {
        self.close();
    }
}

impl<T: Transport> RestartAware for DiagChannel<T> {
    fn restart_name(&self) -> &'static str {
        "diag"
    }

    /// Closes the channel. The owner looks up the DIAG service again.
    fn modem_restarted(&mut self) {
        if let Err(err) = self.close() {
            warn!("DIAG channel close after a modem restart failed: {err}");
        }
    }
}

/// Tells a component's modem clients about modem restarts.
#[derive(Debug, Clone)]
pub(crate) struct RestartGate {
    subscriber: RestartSubscriber,
}

impl RestartGate {
    /// A gate on the bridge watcher state. It reports restarts from now on.
    pub(crate) fn new() -> Self {
        Self::on(ModemWatch::global())
    }

    /// A gate on the given watcher state.
    pub(crate) fn on(watch: &Arc<ModemWatch>) -> Self {
        Self {
            subscriber: watch.subscribe(),
        }
    }

    /// When the modem restarted since the previous check, tells every client once and returns
    /// the notice. Otherwise does nothing and returns `None`.
    pub(crate) fn check(&mut self, clients: &mut [&mut dyn RestartAware]) -> Option<RestartNotice> {
        let notice = self.subscriber.poll()?;
        for client in clients.iter_mut() {
            client.modem_restarted();
            info!(
                "{} client prepared for the restarted modem ({} restarts)",
                client.restart_name(),
                notice.restarts
            );
        }
        Some(notice)
    }

    /// True when a restart waits. It does not take it. Only the tests read it.
    #[cfg(test)]
    pub(crate) fn is_pending(&self) -> bool {
        self.subscriber.is_pending()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use nj_core::RemoteprocState;

    /// A client that counts restart calls.
    #[derive(Default)]
    struct Counting {
        restarts: u32,
    }

    impl RestartAware for Counting {
        fn restart_name(&self) -> &'static str {
            "counting"
        }
        fn modem_restarted(&mut self) {
            self.restarts = self.restarts.saturating_add(1);
        }
    }

    #[test]
    fn a_restart_event_carries_the_number_of_the_record() {
        use nj_proto::v1::ModemCrash;
        use nj_proto::v1::modem_crash::ModemState;

        let dir = std::env::temp_dir().join(format!(
            "nj-remoteproc-stamp-{}-{}",
            std::process::id(),
            restart_record::fresh_generation()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let (store, _) = restart_record::Store::open(&dir, 31);
        let event = |from: ModemState, to: ModemState| {
            let mut event = NormalizedEvent {
                ts_elapsed_ns: 10,
                ts_wall_ms: 20,
                body: Some(Body::ModemCrash(ModemCrash {
                    from_state: from as i32,
                    to_state: to as i32,
                    ..Default::default()
                })),
                ..Default::default()
            };
            stamp_restart(&store, &mut event);
            match event.body {
                Some(Body::ModemCrash(crash)) => (crash.restart_generation, crash.restart_count),
                other => panic!("not a modem event: {other:?}"),
            }
        };
        assert_eq!(event(ModemState::Running, ModemState::Crashed), (31, 0));
        assert_eq!(event(ModemState::Crashed, ModemState::Running), (31, 1));
        assert_eq!(event(ModemState::Running, ModemState::Offline), (31, 1));
        assert_eq!(event(ModemState::Offline, ModemState::Running), (31, 2));
        // An event of another kind is left alone.
        let mut other = NormalizedEvent::default();
        stamp_restart(&store, &mut other);
        assert_eq!(other, NormalizedEvent::default());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_restart_event_links_to_the_snapshot_of_the_crash_before_it() {
        use nj_proto::v1::ModemCrash;
        use nj_proto::v1::modem_crash::ModemState;

        let dir = std::env::temp_dir().join(format!(
            "nj-remoteproc-marker-{}-{}",
            std::process::id(),
            restart_record::fresh_generation()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let (store, _) = restart_record::Store::open(&dir, 5);
        let make = |from: ModemState, to: ModemState| NormalizedEvent {
            body: Some(Body::ModemCrash(ModemCrash {
                subsystem: "modem".to_owned(),
                from_state: from as i32,
                to_state: to as i32,
                ..Default::default()
            })),
            ..Default::default()
        };
        let marker = |event: &NormalizedEvent| match &event.body {
            Some(Body::ModemCrash(crash)) => crash.crash_marker_seq,
            _ => u64::MAX,
        };
        let mut crashed = make(ModemState::Running, ModemState::Crashed);
        stamp_restart(&store, &mut crashed);
        // The crash event gets its marker from the snapshot sink, not from here.
        assert_eq!(marker(&crashed), 0);
        store.note_crash_marker(33, crashed.ts_elapsed_ns);
        let mut back = make(ModemState::Crashed, ModemState::Running);
        stamp_restart(&store, &mut back);
        assert_eq!(marker(&back), 33);
        let record = store.snapshot();
        let entry = record.recent().last().unwrap();
        assert_eq!(
            (entry.crash_marker_seq, entry.subsystem.as_str()),
            (33, "modem")
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn registers_the_transport_decoder_and_normalizer() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        let transports: Vec<&str> = registry.transports().iter().map(|t| t.entry.name).collect();
        assert_eq!(transports, vec!["remoteproc"]);
        let decoders: Vec<(&str, &[&str])> = registry
            .decoders()
            .iter()
            .map(|d| (d.name, d.transports))
            .collect();
        assert_eq!(decoders, vec![("remoteproc", REMOTEPROC_TRANSPORTS)]);
        let normalizers: Vec<&str> = registry.normalizers().iter().map(|n| n.name).collect();
        assert_eq!(normalizers, vec!["remoteproc"]);
    }

    #[test]
    fn factories_make_their_parts() -> Result<(), BridgeError> {
        assert_eq!(make_decoder()?.name(), "remoteproc");
        make_normalizer()?;
        // The transport factory only builds the object. Nothing opens until `open`.
        let transport = open_watcher()?;
        assert_eq!(transport.name(), "remoteproc");
        Ok(())
    }

    #[test]
    fn gate_without_a_restart_does_nothing() {
        let watch = Arc::new(ModemWatch::new());
        let mut gate = RestartGate::on(&watch);
        let mut client = Counting::default();
        watch.observe(Some(RemoteprocState::Running), 1_000);
        assert!(gate.check(&mut [&mut client]).is_none());
        assert!(!gate.is_pending());
        assert_eq!(client.restarts, 0);
    }

    #[test]
    fn gate_tells_every_client_once_per_restart() {
        let watch = Arc::new(ModemWatch::new());
        let mut gate = RestartGate::on(&watch);
        let mut qmi = Counting::default();
        let mut efs2 = Counting::default();
        let mut mask = Counting::default();

        watch.observe(Some(RemoteprocState::Running), 1_000);
        watch.observe(Some(RemoteprocState::Crashed), 2_000);
        watch.observe(Some(RemoteprocState::Offline), 3_000);
        assert!(gate.check(&mut [&mut qmi, &mut efs2, &mut mask]).is_none());
        watch.observe(Some(RemoteprocState::Running), 4_000);
        assert!(gate.is_pending());

        let notice = gate.check(&mut [&mut qmi, &mut efs2, &mut mask]);
        assert_eq!(notice, Some(RestartNotice { restarts: 1 }));
        assert_eq!((qmi.restarts, efs2.restarts, mask.restarts), (1, 1, 1));

        // The same restart is never reported twice.
        assert!(gate.check(&mut [&mut qmi, &mut efs2, &mut mask]).is_none());
        assert_eq!((qmi.restarts, efs2.restarts, mask.restarts), (1, 1, 1));
    }

    fn server(service: u32, node: u32, port: u32) -> nj_qrtr::Server {
        nj_qrtr::Server::from_raw(service, 0x0101, node, port)
    }

    #[test]
    fn link_tracker_reports_down_when_the_last_modem_server_leaves() {
        let watch = Arc::new(ModemWatch::new());
        let mut tracker = ModemLinkTracker::on(&watch);
        tracker.on_event(&ServiceEvent::Added(server(3, MODEM_NODE, 10)));
        tracker.on_event(&ServiceEvent::Added(server(2, MODEM_NODE, 11)));
        tracker.on_event(&ServiceEvent::Added(server(3, 1, 12)));
        tracker.on_event(&ServiceEvent::Synced);
        assert!(!tracker.is_down());
        assert!(!watch.read_requested());

        tracker.on_event(&ServiceEvent::Removed(server(3, MODEM_NODE, 10)));
        assert!(!tracker.is_down());
        // A server on another node does not keep the modem link up or down.
        tracker.on_event(&ServiceEvent::Removed(server(3, 1, 12)));
        assert!(!tracker.is_down());
        tracker.on_event(&ServiceEvent::Removed(server(2, MODEM_NODE, 11)));
        assert!(tracker.is_down());
        assert!(watch.take_read_request());
        assert_eq!(watch.status().counters.link_losses, 1);

        // A second removal while down is not a second loss.
        tracker.on_event(&ServiceEvent::Removed(server(2, MODEM_NODE, 11)));
        assert_eq!(watch.status().counters.link_losses, 1);

        tracker.on_event(&ServiceEvent::Added(server(3, MODEM_NODE, 20)));
        assert!(!tracker.is_down());
        assert!(watch.take_read_request());
    }

    #[test]
    fn removal_of_an_unknown_server_is_not_a_link_loss() {
        let watch = Arc::new(ModemWatch::new());
        let mut tracker = ModemLinkTracker::on(&watch);
        tracker.on_event(&ServiceEvent::Removed(server(3, MODEM_NODE, 10)));
        assert!(!tracker.is_down());
        assert!(!watch.read_requested());
        tracker.on_event(&ServiceEvent::Added(server(3, MODEM_NODE, 10)));
        tracker.on_event(&ServiceEvent::Removed(server(2, MODEM_NODE, 99)));
        assert!(!tracker.is_down());
        assert_eq!(watch.status().counters.link_losses, 0);
    }

    #[test]
    fn fast_restart_seen_only_on_the_link_is_a_restart() {
        let watch = Arc::new(ModemWatch::new());
        let mut gate = RestartGate::on(&watch);
        let mut tracker = ModemLinkTracker::on(&watch);
        let mut client = Counting::default();
        watch.observe(Some(RemoteprocState::Running), 1_000);
        tracker.on_event(&ServiceEvent::Added(server(3, MODEM_NODE, 10)));
        tracker.on_event(&ServiceEvent::Removed(server(3, MODEM_NODE, 10)));
        tracker.on_event(&ServiceEvent::Added(server(3, MODEM_NODE, 30)));
        // Every reading said running.
        watch.observe(Some(RemoteprocState::Running), 2_000);
        assert_eq!(
            gate.check(&mut [&mut client]),
            Some(RestartNotice { restarts: 1 })
        );
        assert_eq!(watch.status().counters.missed_transitions, 2);
    }

    #[test]
    fn late_check_sees_several_restarts_as_one_notice() {
        let watch = Arc::new(ModemWatch::new());
        let mut gate = RestartGate::on(&watch);
        let mut client = Counting::default();
        watch.observe(Some(RemoteprocState::Running), 1_000);
        for step in 0..3i64 {
            let base = step.saturating_mul(10_000);
            watch.observe(Some(RemoteprocState::Crashed), base.saturating_add(2_000));
            watch.observe(Some(RemoteprocState::Running), base.saturating_add(3_000));
        }
        assert_eq!(
            gate.check(&mut [&mut client]),
            Some(RestartNotice { restarts: 3 })
        );
        assert_eq!(client.restarts, 1);
    }
}
