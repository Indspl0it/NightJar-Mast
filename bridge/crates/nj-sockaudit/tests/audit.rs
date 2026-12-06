//! The socket audit finds modem channels in a fake `/proc` tree, skips known clients and the
//! bridge, picks the first QRTR method that works, and reports each channel once.

use std::fs;
use std::os::unix::fs::symlink;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};

use nj_core::{
    BridgeError, ChangeHub, ClockFit, Decoder, Frame, ModemClientKind, Normalize, NormalizeContext,
    Record, Transport,
};
use nj_proto::v1::modem_client_seen::Channel;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, Source};
use nj_sockaudit::scan::MAX_FINDINGS;
use nj_sockaudit::wire;
use nj_sockaudit::{
    AuditStatus, Finding, KnownClients, KnownSource, ProtoNamer, ScanConfig, ScanMethod,
    SockAuditConfig, SockAuditDecoder, SockAuditNormalizer, SockAuditTransport, scan,
};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const QRTR_INODES: [u64; 2] = [5001, 5002];
/// The known native client: matched by its full executable path only.
const QRTR_NS: &str = "/vendor/bin/qrtr-ns";
const UNIX_TABLE: &str = "Num       RefCount Protocol Flags    Type St Inode Path\n\
                          0000: 00000002 00000000 00010000 0001 01 6001 @diag_router\n\
                          0000: 00000002 00000000 00000000 0001 03 6002 /dev/socket/rild\n";

/// A fake `/proc` tree in its own directory.
struct FakeProc {
    root: PathBuf,
}

impl FakeProc {
    fn new(name: &str) -> Result<Self, std::io::Error> {
        let root = PathBuf::from(env!("CARGO_TARGET_TMPDIR"))
            .join("nj-sockaudit")
            .join(name);
        // Start from an empty tree. The directory belongs to this test only.
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("net"))?;
        fs::write(root.join("net").join("unix"), UNIX_TABLE)?;
        // A non-process entry that the scan must skip.
        fs::create_dir_all(root.join("sys"))?;
        Ok(Self { root })
    }

    /// A process with an executable link, a `comm` name and descriptor links.
    fn process(&self, pid: u32, exe: &str, fds: &[&str]) -> Result<(), std::io::Error> {
        let comm = exe.rsplit('/').next().unwrap_or(exe);
        self.named_process(pid, exe, exe, comm, fds)
    }

    /// A process whose first `cmdline` word and `comm` name are free text, as any process
    /// can set them.
    fn named_process(
        &self,
        pid: u32,
        exe: &str,
        argv0: &str,
        comm: &str,
        fds: &[&str],
    ) -> Result<(), std::io::Error> {
        let dir = self.root.join(pid.to_string());
        fs::create_dir_all(dir.join("fd"))?;
        symlink(exe, dir.join("exe"))?;
        fs::write(dir.join("comm"), format!("{comm}\n"))?;
        fs::write(dir.join("cmdline"), format!("{argv0}\0--flag\0"))?;
        for (fd, target) in (3u32..).zip(fds) {
            symlink(target, dir.join("fd").join(fd.to_string()))?;
        }
        Ok(())
    }

    fn standard(&self) -> Result<(), std::io::Error> {
        // A known vendor client with a QRTR socket.
        self.process(100, "/vendor/bin/qrtr-ns", &["socket:[5001]", "/dev/null"])?;
        // An unknown process with a QRTR socket and the DIAG node.
        self.process(
            200,
            "/data/local/tmp/probe",
            &["socket:[5002]", "/dev/diag"],
        )?;
        // An unknown process connected to the DIAG router socket.
        self.process(300, "/system/bin/logger", &["socket:[6001]", "pipe:[1]"])?;
        // A process with only an ordinary UNIX socket.
        self.process(400, "/system/bin/app", &["socket:[6002]"])?;
        Ok(())
    }

    fn config(&self, namer: ProtoNamer, self_pid: u32) -> ScanConfig {
        ScanConfig {
            proc_root: self.root.clone(),
            namer,
            self_pid,
        }
    }

    fn path(&self) -> &Path {
        &self.root
    }
}

/// A namer that reads the inode from the fake link and names the QRTR inodes `QIPCRTR`.
fn fake_namer(calls: Arc<AtomicU64>, qrtr_on: Arc<AtomicBool>) -> ProtoNamer {
    Arc::new(move |path: &Path| {
        calls.fetch_add(1, Ordering::SeqCst);
        let link = fs::read_link(path).ok()?;
        let inode = nj_sockaudit::scan::socket_inode(&link.to_string_lossy())?;
        if QRTR_INODES.contains(&inode) && qrtr_on.load(Ordering::SeqCst) {
            Some("QIPCRTR".to_owned())
        } else {
            Some("UNIX".to_owned())
        }
    })
}

fn no_namer() -> ProtoNamer {
    Arc::new(|_: &Path| None)
}

fn pairs(findings: &[Finding]) -> Vec<(u32, ModemClientKind)> {
    findings.iter().map(|f| (f.pid, f.kind)).collect()
}

#[test]
fn protocol_names_find_qrtr_and_known_clients_are_skipped() -> TestResult {
    let proc = FakeProc::new("protoname")?;
    proc.standard()?;
    let calls = Arc::new(AtomicU64::new(0));
    let config = proc.config(fake_namer(calls, Arc::new(AtomicBool::new(true))), 1);
    let report = scan(&config, &KnownClients::new([QRTR_NS]));
    assert_eq!(report.method, ScanMethod::SockProtoName);
    assert_eq!(
        pairs(&report.findings),
        [
            (200, ModemClientKind::Qrtr),
            (200, ModemClientKind::DiagRouter),
            (300, ModemClientKind::DiagRouter),
        ]
    );
    assert_eq!(report.known_skipped, 1);
    let probe = report.findings.first().map(|f| f.exe.as_str());
    assert_eq!(probe, Some("/data/local/tmp/probe"));
    Ok(())
}

#[test]
fn proc_net_qrtr_wins_when_present() -> TestResult {
    let proc = FakeProc::new("procnetqrtr")?;
    proc.standard()?;
    fs::write(
        proc.path().join("net").join("qrtr"),
        "Node Port Inode\n1 16384 5002\n",
    )?;
    let calls = Arc::new(AtomicU64::new(0));
    let namer = fake_namer(Arc::clone(&calls), Arc::new(AtomicBool::new(true)));
    let report = scan(&proc.config(namer, 1), &KnownClients::default());
    assert_eq!(report.method, ScanMethod::ProcNetQrtr);
    assert_eq!(calls.load(Ordering::SeqCst), 0, "the namer must not run");
    // Inode 5001 is not in the file, so process 100 has no QRTR finding.
    assert_eq!(
        pairs(&report.findings),
        [
            (200, ModemClientKind::Qrtr),
            (200, ModemClientKind::DiagRouter),
            (300, ModemClientKind::DiagRouter),
        ]
    );
    Ok(())
}

#[test]
fn without_qrtr_file_or_names_unlisted_inodes_are_unknown() -> TestResult {
    let proc = FakeProc::new("unlisted")?;
    proc.standard()?;
    let report = scan(&proc.config(no_namer(), 1), &KnownClients::new([QRTR_NS]));
    assert_eq!(report.method, ScanMethod::UnlistedInode);
    // 5002 is in no table: a guess with the unknown kind. 6001 and 6002 are UNIX sockets.
    assert_eq!(
        pairs(&report.findings),
        [
            (200, ModemClientKind::Unknown),
            (200, ModemClientKind::DiagRouter),
            (300, ModemClientKind::DiagRouter),
        ]
    );
    Ok(())
}

#[test]
fn the_bridge_itself_is_always_allowed() -> TestResult {
    let proc = FakeProc::new("selfpid")?;
    proc.standard()?;
    let calls = Arc::new(AtomicU64::new(0));
    let config = proc.config(fake_namer(calls, Arc::new(AtomicBool::new(true))), 200);
    let report = scan(&config, &KnownClients::new([QRTR_NS]));
    assert_eq!(
        pairs(&report.findings),
        [(300, ModemClientKind::DiagRouter)]
    );
    Ok(())
}

#[test]
fn qmi_nodes_and_an_empty_tree() -> TestResult {
    let proc = FakeProc::new("qmi")?;
    proc.process(500, "/vendor/bin/tool", &["/dev/qcqmi0", "/dev/smdcntl0"])?;
    let report = scan(&proc.config(no_namer(), 1), &KnownClients::default());
    assert_eq!(pairs(&report.findings), [(500, ModemClientKind::QmiNode)]);
    // No sockets at all: no QRTR method ran.
    assert_eq!(report.method, ScanMethod::None);

    let missing = ScanConfig {
        proc_root: proc.path().join("absent"),
        namer: no_namer(),
        self_pid: 1,
    };
    let empty = scan(&missing, &KnownClients::default());
    assert!(empty.findings.is_empty());
    assert_eq!(empty.processes, 0);
    Ok(())
}

#[test]
fn names_that_a_process_can_set_do_not_make_it_known() -> TestResult {
    let proc = FakeProc::new("spoof")?;
    // A copy of the known binary at another path.
    proc.process(600, "/data/local/tmp/qrtr-ns", &["/dev/diag"])?;
    // A probe that sets its command line and comm name to the known client.
    proc.named_process(
        700,
        "/data/local/tmp/probe",
        QRTR_NS,
        "qrtr-ns",
        &["/dev/diag"],
    )?;
    // The real binary with other display names: known by its executable path.
    proc.named_process(800, QRTR_NS, "renamed", "renamed", &["/dev/diag"])?;
    // A native probe that names itself like a known app process.
    proc.named_process(
        900,
        "/data/local/tmp/probe",
        "com.android.phone",
        "com.android.phone",
        &["/dev/diag"],
    )?;
    let known = KnownClients::new([QRTR_NS, "qrtr-ns", "com.android.phone"]);
    let report = scan(&proc.config(no_namer(), 1), &known);
    assert_eq!(
        pairs(&report.findings),
        [
            (600, ModemClientKind::DiagRouter),
            (700, ModemClientKind::DiagRouter),
            (900, ModemClientKind::DiagRouter),
        ]
    );
    assert_eq!(report.known_skipped, 1);
    // The event shows the real executable path, not the name the process chose.
    let probe = report
        .findings
        .iter()
        .find(|f| f.pid == 700)
        .map(|f| f.exe.as_str());
    assert_eq!(probe, Some("/data/local/tmp/probe"));
    Ok(())
}

#[test]
fn findings_are_capped_and_the_rest_counted() -> TestResult {
    let proc = FakeProc::new("cap")?;
    let extra = 10u32;
    let count = u32::try_from(MAX_FINDINGS)?.saturating_add(extra);
    for pid in 1000..1000u32.saturating_add(count) {
        proc.process(pid, "/data/local/tmp/x", &["/dev/diag"])?;
    }
    let report = scan(&proc.config(no_namer(), 1), &KnownClients::default());
    assert_eq!(report.findings.len(), MAX_FINDINGS);
    assert_eq!(report.dropped, u64::from(extra));
    Ok(())
}

struct Harness {
    transport: SockAuditTransport,
    hub: Arc<ChangeHub>,
    qrtr_on: Arc<AtomicBool>,
    status: &'static AuditStatus,
}

fn harness(proc: &FakeProc) -> Harness {
    harness_with(proc, Arc::new(|| Some(KnownClients::new([QRTR_NS]))))
}

fn harness_with(proc: &FakeProc, known: KnownSource) -> Harness {
    let now = Arc::new(AtomicI64::new(1));
    let clock_now = Arc::clone(&now);
    let qrtr_on = Arc::new(AtomicBool::new(true));
    let hub = Arc::new(ChangeHub::new());
    let status: &'static AuditStatus = Box::leak(Box::new(AuditStatus::new()));
    let namer = fake_namer(Arc::new(AtomicU64::new(0)), Arc::clone(&qrtr_on));
    let config = SockAuditConfig {
        scan: proc.config(namer, 1),
        known,
        clock: Arc::new(move || clock_now.load(Ordering::SeqCst)),
        trigger: Arc::clone(&hub),
        status,
    };
    Harness {
        transport: SockAuditTransport::new(config),
        hub,
        qrtr_on,
        status,
    }
}

fn read_finding(transport: &mut SockAuditTransport) -> Result<Finding, BridgeError> {
    let mut frame = Frame::new();
    transport.read(&mut frame)?;
    wire::decode(frame.bytes())
}

/// Asks for a scan, as a package change or a modem restart does, and reads the result.
fn scan_on_request(h: &mut Harness) -> Option<Finding> {
    h.hub.notify();
    read_finding(&mut h.transport).ok()
}

#[test]
fn the_transport_reports_each_channel_once_and_again_after_a_reopen() -> TestResult {
    let proc = FakeProc::new("transport")?;
    proc.standard()?;
    let mut h = harness(&proc);
    let mut frame = Frame::new();
    assert!(matches!(
        h.transport.read(&mut frame),
        Err(BridgeError::NotOpen { .. })
    ));
    h.transport.open()?;
    let mut first = Vec::new();
    for _ in 0..3 {
        first.push(read_finding(&mut h.transport)?);
    }
    assert_eq!(
        pairs(&first),
        [
            (200, ModemClientKind::Qrtr),
            (200, ModemClientKind::DiagRouter),
            (300, ModemClientKind::DiagRouter),
        ]
    );
    assert_eq!(h.status.method(), ScanMethod::SockProtoName);
    // The first read scanned once. A later scan finds the same channels and reports nothing new.
    assert_eq!(h.status.scans.load(Ordering::SeqCst), 1);
    assert_eq!(scan_on_request(&mut h), None);
    assert_eq!(h.status.scans.load(Ordering::SeqCst), 2);

    // The probe closes its QRTR socket, then opens it again.
    h.qrtr_on.store(false, Ordering::SeqCst);
    assert_eq!(scan_on_request(&mut h), None);
    h.qrtr_on.store(true, Ordering::SeqCst);
    let again = scan_on_request(&mut h).map(|f| (f.pid, f.kind));
    assert_eq!(again, Some((200, ModemClientKind::Qrtr)));
    assert_eq!(h.status.reported.load(Ordering::SeqCst), 4);

    assert!(matches!(
        h.transport.write(&Frame::new()),
        Err(BridgeError::Unsupported { .. })
    ));
    h.transport.close()?;
    h.transport.close()?;
    assert_eq!(h.transport.queued(), 0);
    Ok(())
}

#[test]
fn no_scan_reports_before_the_device_profile_is_there() -> TestResult {
    let proc = FakeProc::new("no-profile")?;
    proc.standard()?;
    let profile = Arc::new(AtomicBool::new(false));
    let source_profile = Arc::clone(&profile);
    let known: KnownSource = Arc::new(move || {
        source_profile
            .load(Ordering::SeqCst)
            .then(|| KnownClients::new([QRTR_NS]))
    });
    let mut h = harness_with(&proc, known);
    h.transport.open()?;
    // Without a profile every scan is skipped: no finding, no scan counted. The first read
    // scans at once, and a notice asks for the second.
    assert!(read_finding(&mut h.transport).is_err());
    assert_eq!(scan_on_request(&mut h), None);
    assert_eq!(h.status.scans.load(Ordering::SeqCst), 0);
    assert_eq!(h.status.waited_for_profile.load(Ordering::SeqCst), 2);
    assert_eq!(h.status.reported.load(Ordering::SeqCst), 0);

    // Once the profile is there, the notice that the app sends with it makes a scan that
    // reports the unknown clients only.
    profile.store(true, Ordering::SeqCst);
    h.hub.notify();
    let mut found = Vec::new();
    for _ in 0..3 {
        found.push(read_finding(&mut h.transport)?);
    }
    assert_eq!(
        pairs(&found),
        [
            (200, ModemClientKind::Qrtr),
            (200, ModemClientKind::DiagRouter),
            (300, ModemClientKind::DiagRouter),
        ]
    );
    Ok(())
}

#[test]
fn a_scan_counts_what_it_could_see() -> TestResult {
    let proc = FakeProc::new("counts")?;
    proc.standard()?;
    // A process whose descriptor directory is not there: it ended, or the reader has no access.
    fs::create_dir_all(proc.path().join("500"))?;
    let calls = Arc::new(AtomicU64::new(0));
    let config = proc.config(fake_namer(calls, Arc::new(AtomicBool::new(true))), 1);
    let report = scan(&config, &KnownClients::new([QRTR_NS]));
    assert_eq!(report.processes, 5);
    assert_eq!(report.unreadable, 1);
    assert_eq!(report.sockets, 4);
    // The known client with a QRTR socket counts as a holder, so a silent audit is not a blind one.
    assert_eq!(report.qrtr_holders, 2);
    assert!(!report.is_blind());
    assert_eq!(
        report.summary(),
        "method=sockprotoname processes=5 unreadable=1 sockets=4 qrtr_holders=2 findings=3 \
         known_skipped=1 dropped=0"
    );
    // The line has counts only: no process name, so it is safe in the log.
    assert!(!report.summary().contains("probe"));
    Ok(())
}

#[test]
fn a_scan_that_reads_no_descriptor_directory_is_blind() -> TestResult {
    let proc = FakeProc::new("blind")?;
    fs::create_dir_all(proc.path().join("10"))?;
    fs::create_dir_all(proc.path().join("11"))?;
    let config = proc.config(no_namer(), 1);
    let report = scan(&config, &KnownClients::new([QRTR_NS]));
    assert_eq!(report.processes, 2);
    assert_eq!(report.unreadable, 2);
    assert!(report.is_blind());
    assert!(report.findings.is_empty());
    assert_eq!(report.method, ScanMethod::None);
    // A tree with no process is not blind: there was nothing to read.
    let empty = FakeProc::new("blind-empty")?;
    let report = scan(&empty.config(no_namer(), 1), &KnownClients::default());
    assert_eq!(report.processes, 0);
    assert!(!report.is_blind());
    Ok(())
}

#[test]
fn sockets_without_a_qrtr_socket_show_zero_holders() -> TestResult {
    let proc = FakeProc::new("no-qrtr-socket")?;
    proc.standard()?;
    let calls = Arc::new(AtomicU64::new(0));
    // The namer knows the sockets but names none of them QRTR.
    let config = proc.config(fake_namer(calls, Arc::new(AtomicBool::new(false))), 1);
    let report = scan(&config, &KnownClients::new([QRTR_NS]));
    assert_eq!(report.method, ScanMethod::SockProtoName);
    assert_eq!(report.sockets, 4);
    assert_eq!(report.qrtr_holders, 0);
    assert!(!report.is_blind());
    Ok(())
}

#[test]
fn the_status_keeps_the_counts_of_the_last_scan() -> TestResult {
    let proc = FakeProc::new("status-counts")?;
    proc.standard()?;
    fs::create_dir_all(proc.path().join("500"))?;
    let mut h = harness(&proc);
    assert_eq!(h.status.qrtr_holders(), 0);
    h.transport.open()?;
    // The first read scans once and queues three findings.
    for _ in 0..3 {
        read_finding(&mut h.transport)?;
    }
    assert_eq!(h.status.scans.load(Ordering::SeqCst), 1);
    assert_eq!(h.status.qrtr_holders(), 2);
    assert_eq!(h.status.processes(), 5);
    assert_eq!(h.status.unreadable(), 1);
    // The process with the unreadable directory gets a readable one. The next scan shows it,
    // and finds nothing new.
    fs::create_dir_all(proc.path().join("500").join("fd"))?;
    assert_eq!(scan_on_request(&mut h), None);
    assert_eq!(h.status.scans.load(Ordering::SeqCst), 2);
    assert_eq!(h.status.unreadable(), 0);
    Ok(())
}

#[test]
fn golden_frame_decodes_to_a_record_and_an_event() -> TestResult {
    let mut bytes = vec![1u8, 1];
    bytes.extend_from_slice(&200u32.to_le_bytes());
    bytes.extend_from_slice(&2000u32.to_le_bytes());
    bytes.push(5);
    bytes.extend_from_slice(b"probe");
    let frame = Frame::from_bytes(&bytes, 77)?;
    let mut records = Vec::new();
    assert_eq!(SockAuditDecoder::new().decode(&frame, &mut records)?, 1);
    let Some(Record::ModemClient(record)) = records.first() else {
        return Err("no modem client record".into());
    };
    assert_eq!((record.pid, record.uid), (200, 2000));
    assert_eq!(record.exe, "probe");
    assert_eq!(record.kind, ModemClientKind::Qrtr);
    assert_eq!(record.time.received_ns, 77);

    let fit = ClockFit::new(1.0)?;
    let mut events = Vec::new();
    SockAuditNormalizer::new().normalize(
        &Record::ModemClient(record.clone()),
        &NormalizeContext::new(&fit),
        &mut events,
    )?;
    let Some(event) = events.first() else {
        return Err("no event".into());
    };
    assert_eq!(event.source, Source::Proc as i32);
    assert_eq!(event.confidence, Confidence::High as i32);
    assert_eq!(event.sim, -1);
    let Some(Body::ModemClientSeen(body)) = &event.body else {
        return Err("wrong body".into());
    };
    assert_eq!((body.pid, body.uid), (200, 2000));
    assert_eq!(body.process_name, "probe");
    assert_eq!(body.channel, Channel::AfQipcrtr as i32);
    assert!(!body.allow_listed);
    Ok(())
}

#[test]
fn the_unknown_kind_is_low_confidence() {
    let mut record = nj_core::ModemClientEvent::new(nj_core::RecordTime::received(1));
    record.pid = u32::MAX;
    let event = nj_sockaudit::to_event(&record, 1, 1, 0);
    assert_eq!(event.confidence, Confidence::Low as i32);
    let Some(Body::ModemClientSeen(body)) = &event.body else {
        panic!("wrong body");
    };
    assert_eq!(body.channel, Channel::Unspecified as i32);
    assert_eq!(body.pid, -1);
}

#[test]
fn encode_cuts_long_names_and_round_trips() -> TestResult {
    let finding = Finding {
        pid: 7,
        uid: 1000,
        exe: format!("/{}\0", "é".repeat(200)),
        kind: ModemClientKind::QmiNode,
    };
    let mut frame = Frame::new();
    wire::encode(&finding, 3, &mut frame)?;
    let back = wire::decode(frame.bytes())?;
    assert!(back.exe.len() <= nj_sockaudit::scan::MAX_EXE_LEN);
    assert!(back.exe.starts_with("/é"));
    assert!(!back.exe.contains('\0'));
    assert_eq!(
        (back.pid, back.uid, back.kind),
        (7, 1000, ModemClientKind::QmiNode)
    );
    Ok(())
}

#[test]
fn malformed_frames_are_input_errors() {
    let good: Vec<u8> = [1u8, 2, 1, 0, 0, 0, 2, 0, 0, 0, 2]
        .into_iter()
        .chain(*b"ab")
        .collect();
    assert!(wire::decode(&good).is_ok());
    for len in 0..good.len() {
        assert!(wire::decode(&good[..len]).is_err(), "prefix {len}");
    }
    let mut cases: Vec<Vec<u8>> = Vec::new();
    for (index, value) in [(0usize, 2u8), (1, 9)] {
        let mut bad = good.clone();
        bad[index] = value;
        cases.push(bad);
    }
    let mut trailing = good.clone();
    trailing.push(b'c');
    cases.push(trailing);
    let mut nul = good.clone();
    nul[11] = 0;
    cases.push(nul);
    let mut not_utf8 = good.clone();
    not_utf8[11] = 0xff;
    cases.push(not_utf8);
    for bytes in cases {
        match wire::decode(&bytes) {
            Err(err) => assert!(err.is_input_error(), "{bytes:?}: {err}"),
            Ok(found) => panic!("{bytes:?} decoded to {found:?}"),
        }
    }
}
