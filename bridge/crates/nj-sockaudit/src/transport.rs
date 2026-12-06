//! The socket audit as a bridge transport.
//!
//! The transport scans `/proc` at the first read and then only when something asks for a scan:
//! a notice on the scan hub ([`scan_hub`]). The bridge sends a notice when the app asks (it
//! sends a profile or a subscription), when a package is installed, updated or removed, when the
//! network state changes and when the modem restarts. There is no scan timer. Each finding goes
//! into a queue of at most [`MAX_QUEUE`] entries, and each read gives one queued finding as a
//! frame. A read with an empty queue blocks until the next notice. The close of the hub at the
//! shutdown ends the wait with [`BridgeError::Closed`]. A scan that finds nothing new makes the
//! read report [`BridgeError::Timeout`].
//!
//! The known-client list comes from the device profile. Until the bridge has a device profile,
//! the source gives no list: a scan then reports nothing, because every daemon of the phone
//! would look unknown. The first scan that reports runs once the profile is there.
//!
//! A process is reported once while it keeps the same channel. When it closes the channel and
//! opens it again, it is reported again. The seen set has at most [`MAX_SEEN`] entries.
//!
//! [`AuditStatus::global`] keeps the method that worked in the last scan and the counters,
//! for the health report.

use std::collections::{BTreeSet, VecDeque};
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};

use nj_core::{BridgeError, ChangeHub, Frame, Transport, Wait};

use crate::scan::{Finding, KnownClients, ScanConfig, ScanMethod, ScanReport, scan};
use crate::wire;

/// The transport name.
pub const TRANSPORT_NAME: &str = "sockaudit";

static SCAN_HUB: OnceLock<Arc<ChangeHub>> = OnceLock::new();

/// The process-wide hub that asks for a scan. A notice on it makes the audit transport scan once.
/// The bridge closes it at the shutdown.
pub fn scan_hub() -> Arc<ChangeHub> {
    Arc::clone(SCAN_HUB.get_or_init(|| Arc::new(ChangeHub::new())))
}

/// The most findings that wait for a read.
pub const MAX_QUEUE: usize = 64;

/// The most (process, channel) pairs remembered as reported.
pub const MAX_SEEN: usize = 1024;

/// The current `CLOCK_BOOTTIME` time in nanoseconds.
pub type Clock = Arc<dyn Fn() -> i64 + Send + Sync>;

/// Gives the known-client list at each scan, so that a new device profile takes effect at the
/// next scan. `None` means that the bridge has no device profile yet, so the scan reports
/// nothing.
pub type KnownSource = Arc<dyn Fn() -> Option<KnownClients> + Send + Sync>;

fn bump(counter: &AtomicU64, by: u64) {
    let mut current = counter.load(Ordering::Relaxed);
    loop {
        let next = current.saturating_add(by);
        match counter.compare_exchange_weak(current, next, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => return,
            Err(actual) => current = actual,
        }
    }
}

/// The audit state for the health report. It survives transport reconnects.
#[derive(Debug, Default)]
pub struct AuditStatus {
    method: AtomicU8,
    /// Scans that ran.
    pub scans: AtomicU64,
    /// Findings queued for the app.
    pub reported: AtomicU64,
    /// Findings, processes or descriptors left out because a limit was reached, plus findings
    /// that did not fit the queue.
    pub dropped: AtomicU64,
    /// Processes skipped because they are on the known-client list, over all scans.
    pub known_skipped: AtomicU64,
    /// Scans that did not run because the bridge had no device profile yet.
    pub waited_for_profile: AtomicU64,
    /// Processes with a QRTR socket in the last scan, known clients included.
    qrtr_holders: AtomicU64,
    /// Processes whose descriptor directory could not be read in the last scan.
    unreadable: AtomicU64,
    /// Processes read in the last scan.
    processes: AtomicU64,
}

static GLOBAL_STATUS: AuditStatus = AuditStatus::new();

impl AuditStatus {
    /// A status with every counter at zero.
    pub const fn new() -> Self {
        Self {
            method: AtomicU8::new(0),
            scans: AtomicU64::new(0),
            reported: AtomicU64::new(0),
            dropped: AtomicU64::new(0),
            known_skipped: AtomicU64::new(0),
            waited_for_profile: AtomicU64::new(0),
            qrtr_holders: AtomicU64::new(0),
            unreadable: AtomicU64::new(0),
            processes: AtomicU64::new(0),
        }
    }

    /// The status of the bridge process.
    pub fn global() -> &'static Self {
        &GLOBAL_STATUS
    }

    /// The method that the last scan used. [`ScanMethod::None`] before the first scan.
    pub fn method(&self) -> ScanMethod {
        ScanMethod::from_code(self.method.load(Ordering::Relaxed))
    }

    /// The number of processes with a QRTR socket in the last scan, known clients included. A
    /// phone with a modem has some, so zero after a scan means the audit cannot see them.
    pub fn qrtr_holders(&self) -> u64 {
        self.qrtr_holders.load(Ordering::Relaxed)
    }

    /// The number of processes read in the last scan.
    pub fn processes(&self) -> u64 {
        self.processes.load(Ordering::Relaxed)
    }

    /// The number of processes in the last scan whose descriptor directory could not be read.
    /// Equal to [`Self::processes`] when the scan was blind.
    pub fn unreadable(&self) -> u64 {
        self.unreadable.load(Ordering::Relaxed)
    }

    fn record_scan(&self, report: &ScanReport, dropped: u64) {
        self.method.store(report.method as u8, Ordering::Relaxed);
        bump(&self.scans, 1);
        bump(&self.dropped, dropped);
        bump(&self.known_skipped, report.known_skipped);
        self.qrtr_holders.store(
            u64::try_from(report.qrtr_holders).unwrap_or(u64::MAX),
            Ordering::Relaxed,
        );
        self.unreadable.store(
            u64::try_from(report.unreadable).unwrap_or(u64::MAX),
            Ordering::Relaxed,
        );
        self.processes.store(
            u64::try_from(report.processes).unwrap_or(u64::MAX),
            Ordering::Relaxed,
        );
    }
}

/// What the transport uses.
pub struct SockAuditConfig {
    /// What one scan reads.
    pub scan: ScanConfig,
    /// The known-client list source.
    pub known: KnownSource,
    /// The clock.
    pub clock: Clock,
    /// The hub whose notices ask for a scan. The device setup uses [`scan_hub`].
    pub trigger: Arc<ChangeHub>,
    /// Where the status goes. The device setup uses [`AuditStatus::global`].
    pub status: &'static AuditStatus,
}

impl std::fmt::Debug for SockAuditConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SockAuditConfig")
            .field("scan", &self.scan)
            .finish_non_exhaustive()
    }
}

impl SockAuditConfig {
    /// The setup on a phone with the given clock and known-client source.
    pub fn device(clock: Clock, known: KnownSource) -> Self {
        Self {
            scan: ScanConfig::device(),
            known,
            clock,
            trigger: scan_hub(),
            status: AuditStatus::global(),
        }
    }
}

/// The key of a reported (process, channel, name).
type SeenKey = (u32, u8, String);

fn seen_key(finding: &Finding) -> SeenKey {
    let kind = match finding.kind {
        nj_core::ModemClientKind::Qrtr => 1,
        nj_core::ModemClientKind::DiagRouter => 2,
        nj_core::ModemClientKind::QmiNode => 3,
        _ => 0,
    };
    (finding.pid, kind, finding.exe.clone())
}

/// The audit transport. See the module documentation.
pub struct SockAuditTransport {
    config: SockAuditConfig,
    queue: VecDeque<Finding>,
    seen: BTreeSet<SeenKey>,
    /// The hub epoch of the last scan. `None` until the first scan.
    scanned_epoch: Option<u64>,
    open: bool,
    /// The last line written to the log, so that a scan with the same result is not logged
    /// again.
    last_logged: String,
}

/// The log line for a scan that did not run because the bridge has no device profile yet.
const WAITING_LINE: &str = "scan waits for the device profile";

impl std::fmt::Debug for SockAuditTransport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SockAuditTransport")
            .field("config", &self.config)
            .field("queued", &self.queue.len())
            .field("open", &self.open)
            .finish_non_exhaustive()
    }
}

impl SockAuditTransport {
    /// Makes a closed transport.
    pub fn new(config: SockAuditConfig) -> Self {
        Self {
            config,
            queue: VecDeque::new(),
            seen: BTreeSet::new(),
            scanned_epoch: None,
            open: false,
            last_logged: String::new(),
        }
    }

    /// Writes `line` to the log when it differs from the last line written. A scan runs at an
    /// event, so the log stays short, and a scan with the same result adds nothing.
    fn log_once(&mut self, blind: bool, line: String) {
        if self.last_logged == line {
            return;
        }
        if blind {
            log::warn!("sockaudit: {line}");
        } else {
            log::info!("sockaudit: {line}");
        }
        self.last_logged = line;
    }

    /// The number of findings that wait for a read.
    pub fn queued(&self) -> usize {
        self.queue.len()
    }

    fn now(&self) -> i64 {
        (self.config.clock)()
    }

    /// Runs one scan and queues the new findings.
    fn run_scan(&mut self) {
        let Some(known) = (self.config.known)() else {
            // No device profile yet: every daemon would look unknown, so nothing is reported.
            bump(&self.config.status.waited_for_profile, 1);
            self.log_once(false, WAITING_LINE.to_owned());
            return;
        };
        let mut report = scan(&self.config.scan, &known);
        // The line of the scan has counts only. A scan that read no descriptor directory, or that
        // saw sockets but no QRTR socket, is the case that an empty list of findings hides.
        let blind = report.is_blind() || (report.sockets > 0 && report.qrtr_holders == 0);
        let line = format!("scan {}", report.summary());
        self.log_once(blind, line);
        let current: BTreeSet<SeenKey> = report.findings.iter().map(seen_key).collect();
        // Forget what is gone, so that a channel opened again is reported again.
        self.seen.retain(|key| current.contains(key));
        let mut dropped = report.dropped;
        let mut reported = 0u64;
        for finding in std::mem::take(&mut report.findings) {
            let key = seen_key(&finding);
            if self.seen.contains(&key) {
                continue;
            }
            if self.queue.len() >= MAX_QUEUE || self.seen.len() >= MAX_SEEN {
                dropped = dropped.saturating_add(1);
                continue;
            }
            // A process name is a path of a program, not personal data.
            log::info!(
                "sockaudit: unknown modem client pid={} uid={} channel={:?} exe={}",
                finding.pid,
                finding.uid,
                finding.kind,
                finding.exe
            );
            self.seen.insert(key);
            self.queue.push_back(finding);
            reported = reported.saturating_add(1);
        }
        bump(&self.config.status.reported, reported);
        self.config.status.record_scan(&report, dropped);
    }
}

impl Transport for SockAuditTransport {
    fn name(&self) -> &'static str {
        TRANSPORT_NAME
    }

    /// Marks the transport open. The first scan runs at the first read.
    fn open(&mut self) -> Result<(), BridgeError> {
        self.open = true;
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        if !self.open {
            return Err(BridgeError::NotOpen {
                name: TRANSPORT_NAME,
            });
        }
        if self.queue.is_empty() {
            match self.scanned_epoch {
                // The first read scans at once.
                None => {
                    self.scanned_epoch = Some(self.config.trigger.epoch());
                    self.run_scan();
                }
                // Later reads block until a notice asks for a scan.
                Some(seen) => match self.config.trigger.wait_after(seen, None) {
                    Wait::Changed(epoch) => {
                        self.scanned_epoch = Some(epoch);
                        self.run_scan();
                    }
                    Wait::Closed => {
                        return Err(BridgeError::Closed {
                            name: TRANSPORT_NAME,
                        });
                    }
                    Wait::TimedOut => {}
                },
            }
        }
        match self.queue.pop_front() {
            Some(finding) => wire::encode(&finding, self.now(), frame),
            None => Err(BridgeError::Timeout {
                op: "socket audit scan",
                limit_ms: 0,
            }),
        }
    }

    /// Refuses every write. The audit only reads.
    fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported {
            what: "socket audit write",
        })
    }

    /// Closes the transport and drops the queue. Safe to call more than one time.
    fn close(&mut self) -> Result<(), BridgeError> {
        self.open = false;
        self.queue.clear();
        Ok(())
    }
}
