//! Wiring of the read-only EFS2 client.
//!
//! The EFS2 component adds no transport, decoder, normalizer or sink, so [`register`] adds
//! nothing to the registry. Other components use it through [`EFS2`]:
//!
//! * [`Efs2Service::read_file`], [`Efs2Service::list_dir`] and [`Efs2Service::stat`] only read.
//!   This file has no write, unlink or write-mode open path. Writes belong to the guarded
//!   writer.
//! * Every path is checked against the EFS2 read allow-list before the service connects or
//!   sends a request: contents only inside `/nv/item_files`, listing also on `/` and `/nv`.
//! * The service connects on first use. It finds the DIAG command server (service 4097,
//!   version 1, modem node) in the QRTR watcher map, or with a one-shot lookup when the
//!   watcher has no synced map. Every request has the DIAG channel time limit.
//! * After a modem restart, or after the DIAG link closed, the service drops its session. The
//!   next call looks up the server again (the port changes after a restart) and runs HELLO
//!   first.

use std::sync::{Mutex, MutexGuard, PoisonError};

use log::{info, warn};
use nj_core::{BridgeError, Transport};
use nj_diag::cmd::{DIAG_CMD_VERSION, DIAG_SERVICE, DiagChannel, DiagError, is_diag_cmd_server};
use nj_efs2::{DirListing, Efs2Client, Efs2Error, Efs2Path, Efs2Port, PathError, PortError, Stat};
use nj_qmi::MODEM_NODE;
use nj_qrtr::{DEFAULT_LOOKUP_TIMEOUT, QrtrSocket, QrtrTransport, lookup_service};

use super::Registry;
use super::wiring_remoteproc::RestartGate;

/// The EFS2 component adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// The EFS2 read service of the daemon.
#[allow(
    dead_code,
    reason = "used by the NV read handler and the backup step, which their own tasks add"
)]
pub(crate) static EFS2: Efs2Service = Efs2Service::new();

/// Why a read through the service failed.
#[derive(Debug, thiserror::Error)]
#[allow(
    dead_code,
    reason = "returned to the NV read handler, which its own task adds"
)]
pub(crate) enum Efs2ReadError {
    /// The path is not valid or not on the read allow-list. Nothing was sent.
    #[error(transparent)]
    Path(#[from] PathError),
    /// No DIAG command channel could be set up.
    #[error("no DIAG command channel: {0}")]
    NoChannel(String),
    /// The EFS2 request failed.
    #[error(transparent)]
    Efs2(#[from] Efs2Error),
}

/// [`Efs2Port`] over a DIAG command channel. It closes the channel when it is dropped.
pub(crate) struct ChannelPort<T: Transport>(DiagChannel<T>);

impl<T: Transport> Efs2Port for ChannelPort<T> {
    fn request(&mut self, request: &[u8]) -> Result<Vec<u8>, PortError> {
        match self.0.request(request) {
            Ok(response) => Ok(response.bytes().to_vec()),
            Err(DiagError::Refused(_)) => Err(PortError::Refused),
            Err(DiagError::Timeout { .. } | DiagError::FrameBudgetExhausted { .. }) => {
                Err(PortError::Timeout)
            }
            Err(DiagError::Rejected { code, .. }) => Err(PortError::Rejected { code }),
            Err(DiagError::Transport(BridgeError::Closed { .. })) => Err(PortError::Closed),
            Err(DiagError::Transport(e) | DiagError::BadReply(e)) => Err(PortError::Transport(e)),
            Err(_) => Err(PortError::Transport(BridgeError::Malformed {
                what: "diag request",
                detail: "unknown channel error",
            })),
        }
    }
}

impl<T: Transport> Drop for ChannelPort<T> {
    fn drop(&mut self) {
        if let Err(err) = self.0.close() {
            warn!("efs2: DIAG channel close failed: {err}");
        }
    }
}

/// Makes a new port: a new server lookup and a new channel.
type Connect<P> = Box<dyn FnMut() -> Result<P, String> + Send>;

/// The session logic, generic over the port so tests can use a fake modem.
pub(crate) struct Efs2Reader<P: Efs2Port> {
    connect: Connect<P>,
    client: Option<Efs2Client<P>>,
    gate: RestartGate,
    /// Sessions dropped because of a modem restart or a lost link.
    resets: u64,
}

/// True when the error means that the DIAG link is gone, so the session must be made again.
fn link_lost(err: &Efs2Error) -> bool {
    matches!(
        err,
        Efs2Error::Port {
            source: PortError::Closed | PortError::Transport(_),
            ..
        }
    )
}

impl<P: Efs2Port> Efs2Reader<P> {
    fn new(connect: Connect<P>, gate: RestartGate) -> Self {
        Self {
            connect,
            client: None,
            gate,
            resets: 0,
        }
    }

    fn drop_session(&mut self, why: &str) {
        if self.client.take().is_some() {
            self.resets = self.resets.saturating_add(1);
            info!("efs2: session dropped ({why}); the next call connects again");
        }
    }

    /// Runs `op` on a connected client. A modem restart since the last call drops the old
    /// session first. A lost link drops the session after the call.
    fn run<R>(
        &mut self,
        op: impl FnOnce(&mut Efs2Client<P>) -> Result<R, Efs2Error>,
    ) -> Result<R, Efs2ReadError> {
        if self.gate.check(&mut []).is_some() {
            self.drop_session("modem restart");
        }
        let client = match self.client.take() {
            Some(client) => client,
            // A new client runs HELLO before its first request.
            None => Efs2Client::new((self.connect)().map_err(Efs2ReadError::NoChannel)?),
        };
        let client = self.client.insert(client);
        let result = op(client);
        if let Err(err) = &result
            && link_lost(err)
        {
            self.drop_session("DIAG link lost");
        }
        result.map_err(Efs2ReadError::from)
    }

    /// Reads the file at `path`, at most `limit` bytes (cut to the client limit).
    pub(crate) fn read_file(&mut self, path: &str, limit: usize) -> Result<Vec<u8>, Efs2ReadError> {
        let path = Efs2Path::parse(path)?;
        self.run(|client| client.read_file(&path, limit))
    }

    /// Lists the directory at `path`.
    pub(crate) fn list_dir(&mut self, path: &str) -> Result<DirListing, Efs2ReadError> {
        let path = Efs2Path::parse(path)?;
        self.run(|client| client.list_dir(&path))
    }

    /// Reads the attributes of the file or directory at `path`.
    pub(crate) fn stat(&mut self, path: &str) -> Result<Stat, Efs2ReadError> {
        let path = Efs2Path::parse(path)?;
        self.run(|client| client.stat(&path))
    }
}

/// Finds the DIAG command server on the modem node and opens a channel to it.
fn connect_diag() -> Result<ChannelPort<QrtrTransport>, String> {
    let server = match super::wiring_qrtr::find_server(DIAG_SERVICE, DIAG_CMD_VERSION) {
        Some(server) => server,
        None => {
            let result = lookup_service(DIAG_SERVICE, DEFAULT_LOOKUP_TIMEOUT)
                .map_err(|e| format!("DIAG service lookup failed: {e}"))?;
            result
                .map
                .servers()
                .iter()
                .find(|s| is_diag_cmd_server(s) && s.node == MODEM_NODE)
                .copied()
                .ok_or_else(|| "no DIAG command service on the modem node".to_owned())?
        }
    };
    let channel = DiagChannel::over_qrtr(&server, QrtrSocket::factory());
    Ok(ChannelPort(channel.map_err(|e| e.to_string())?))
}

/// The process-wide read service behind a lock. The session is made on first use.
pub(crate) struct Efs2Service {
    inner: Mutex<Option<Efs2Reader<ChannelPort<QrtrTransport>>>>,
}

#[allow(
    dead_code,
    reason = "used by the NV read handler and the backup step, which their own tasks add"
)]
impl Efs2Service {
    /// An empty service. Nothing connects until the first call.
    pub(crate) const fn new() -> Self {
        Self {
            inner: Mutex::new(None),
        }
    }

    fn lock(&self) -> MutexGuard<'_, Option<Efs2Reader<ChannelPort<QrtrTransport>>>> {
        // A panic inside a call leaves at worst a session that the next call checks again.
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn with<R>(&self, op: impl FnOnce(&mut Efs2Reader<ChannelPort<QrtrTransport>>) -> R) -> R {
        let mut inner = self.lock();
        let reader =
            inner.get_or_insert_with(|| Efs2Reader::new(Box::new(connect_diag), RestartGate::new()));
        op(reader)
    }

    /// Reads the file at `path`, at most `limit` bytes.
    pub(crate) fn read_file(&self, path: &str, limit: usize) -> Result<Vec<u8>, Efs2ReadError> {
        self.with(|reader| reader.read_file(path, limit))
    }

    /// Lists the directory at `path`.
    pub(crate) fn list_dir(&self, path: &str) -> Result<DirListing, Efs2ReadError> {
        self.with(|reader| reader.list_dir(path))
    }

    /// Reads the attributes of the file or directory at `path`.
    pub(crate) fn stat(&self, path: &str) -> Result<Stat, Efs2ReadError> {
        self.with(|reader| reader.stat(path))
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU32, Ordering};
    use std::sync::{Arc, Mutex as StdMutex};

    use nj_core::RemoteprocState;
    use nj_remoteproc::ModemWatch;

    use super::*;

    /// What the fake port answers to every request.
    #[derive(Clone, Copy)]
    enum Answer {
        Closed,
        Timeout,
    }

    /// A port that answers every request the same way and records the requests.
    struct FakePort {
        answer: Answer,
        sent: Arc<StdMutex<Vec<Vec<u8>>>>,
    }

    impl Efs2Port for FakePort {
        fn request(&mut self, request: &[u8]) -> Result<Vec<u8>, PortError> {
            if let Ok(mut sent) = self.sent.lock() {
                sent.push(request.to_vec());
            }
            match self.answer {
                Answer::Closed => Err(PortError::Closed),
                Answer::Timeout => Err(PortError::Timeout),
            }
        }
    }

    struct Rig {
        reader: Efs2Reader<FakePort>,
        connects: Arc<AtomicU32>,
        sent: Arc<StdMutex<Vec<Vec<u8>>>>,
        watch: Arc<ModemWatch>,
    }

    fn rig(answer: Answer, connect_ok: bool) -> Rig {
        let connects = Arc::new(AtomicU32::new(0));
        let sent = Arc::new(StdMutex::new(Vec::new()));
        let watch = Arc::new(ModemWatch::new());
        let (count, log) = (Arc::clone(&connects), Arc::clone(&sent));
        let connect: Connect<FakePort> = Box::new(move || {
            count.fetch_add(1, Ordering::SeqCst);
            if connect_ok {
                Ok(FakePort {
                    answer,
                    sent: Arc::clone(&log),
                })
            } else {
                Err("no DIAG command service on the modem node".to_owned())
            }
        });
        let reader = Efs2Reader::new(connect, RestartGate::on(&watch));
        Rig {
            reader,
            connects,
            sent,
            watch,
        }
    }

    fn sent_count(rig: &Rig) -> usize {
        rig.sent.lock().map(|s| s.len()).unwrap_or(usize::MAX)
    }

    #[test]
    fn paths_with_a_bad_shape_are_refused_before_any_connect() {
        let mut rig = rig(Answer::Timeout, true);
        for bad in ["", "relative", "/nv/../etc", "/nv/item_files/a b", "/nv//item_files"] {
            assert!(matches!(rig.reader.read_file(bad, 64), Err(Efs2ReadError::Path(_))), "{bad}");
        }
        assert!(matches!(rig.reader.stat("relative"), Err(Efs2ReadError::Path(_))));
        assert!(matches!(rig.reader.list_dir("/data/"), Err(Efs2ReadError::Path(_))));
        assert_eq!(rig.connects.load(Ordering::SeqCst), 0);
        assert_eq!(sent_count(&rig), 0);
    }

    #[test]
    fn a_missing_diag_service_is_reported_and_tried_again() {
        let mut rig = rig(Answer::Timeout, false);
        let path = "/nv/item_files/modem/mmode/ue_usage_setting";
        assert!(matches!(rig.reader.read_file(path, 1), Err(Efs2ReadError::NoChannel(_))));
        assert!(matches!(rig.reader.read_file(path, 1), Err(Efs2ReadError::NoChannel(_))));
        assert_eq!(rig.connects.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn a_lost_link_drops_the_session_and_the_next_call_connects_again() {
        let mut rig = rig(Answer::Closed, true);
        let path = "/nv/item_files/modem/nas";
        assert!(matches!(rig.reader.list_dir(path), Err(Efs2ReadError::Efs2(_))));
        assert!(rig.reader.client.is_none());
        assert_eq!(rig.reader.resets, 1);
        assert!(rig.reader.list_dir(path).is_err());
        assert_eq!(rig.connects.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn a_timeout_keeps_the_session() {
        let mut rig = rig(Answer::Timeout, true);
        let path = "/nv/item_files/modem/nas";
        assert!(rig.reader.list_dir(path).is_err());
        assert!(rig.reader.client.is_some());
        assert!(rig.reader.list_dir(path).is_err());
        assert_eq!(rig.connects.load(Ordering::SeqCst), 1);
        assert_eq!(rig.reader.resets, 0);
    }

    #[test]
    fn a_modem_restart_drops_the_session_and_the_new_one_starts_with_hello() {
        let mut rig = rig(Answer::Timeout, true);
        let path = "/nv/item_files/modem/nas";
        assert!(rig.reader.list_dir(path).is_err());
        assert_eq!(rig.connects.load(Ordering::SeqCst), 1);
        rig.watch.observe(Some(RemoteprocState::Running), 1_000);
        rig.watch.observe(Some(RemoteprocState::Crashed), 2_000);
        rig.watch.observe(Some(RemoteprocState::Running), 3_000);
        let before = sent_count(&rig);
        assert!(rig.reader.list_dir(path).is_err());
        assert_eq!(rig.connects.load(Ordering::SeqCst), 2);
        assert_eq!(rig.reader.resets, 1);
        // The first request of the new session is HELLO: subsystem 0x4B 0x13, opcode 0.
        let first = rig.sent.lock().ok().and_then(|s| s.get(before).cloned());
        assert_eq!(first.as_deref().and_then(|r| r.get(..4)), Some(&[0x4B, 0x13, 0, 0][..]));
    }

    /// Device smoke tests on the reference phone. They run only with `NJ_DEVICE_SMOKE=1`, as
    /// root, with the bridge stopped. They only read EFS2.
    mod device_smoke {
        use super::super::EFS2;

        fn enabled() -> bool {
            std::env::var("NJ_DEVICE_SMOKE").is_ok_and(|v| v == "1")
        }

        #[test]
        fn ue_usage_setting_reads_zero() {
            if !enabled() {
                return;
            }
            let value = EFS2.read_file("/nv/item_files/modem/mmode/ue_usage_setting", 16);
            assert!(matches!(value.as_deref(), Ok([0x00])), "{value:?}");
        }

        #[test]
        fn nas_listing_has_clean_names_and_sizes() {
            if !enabled() {
                return;
            }
            let listing = match EFS2.list_dir("/nv/item_files/modem/nas") {
                Ok(listing) => listing,
                Err(err) => panic!("list failed: {err}"),
            };
            for (name, size) in [("allowed_csg_list", 602), ("cn_oos_low_pwr_ctrl_info", 136)] {
                let entry = listing.entries.iter().find(|e| e.name == name);
                assert_eq!(entry.map(|e| e.size), Some(size), "{name} in {listing:?}");
            }
        }
    }
}
