//! The read-only status commands of the app: remote processor state, modem socket holders and
//! allowed network types.
//!
//! [`serve`] answers `KIND_REMOTEPROC_STATE`, `KIND_SOCKET_AUDIT` and `KIND_NETWORK_TYPE_GET`. Each answer is the encoded result message of the contract in the
//! `payload` of the `CommandResult`. The commands read only. They take no payload and need no
//! research mode.
//!
//! The data comes from the same readers that the live watchers use (the remote processor sysfs
//! reader, the socket audit scan and the `cmd phone` read of the network types), through the [`ExtSources`] trait, so the tests run with fixed data. The ring
//! statistics command is answered by the IPC server, which owns the ring.
//!
//! Each kind has its own function: [`remoteproc_state`], [`socket_audit`] and
//! [`network_type_get`].

use std::path::Path;

use nj_core::record::ModemClientKind;
use nj_proto::v1::{
    Command, CommandResult, NetworkTypeGetResult, RemoteprocStateResult, SocketAuditResult,
    command, command_result, network_type_get_result, remoteproc_state_result, socket_audit_result,
};
use prost::Message;

use super::Registry;

/// This file registers no component: the IPC handler calls [`serve`].
pub(crate) fn register(_registry: &mut Registry) {}

/// The most socket holders in one answer. The contract allows 256.
pub(crate) const MAX_SOCKET_HOLDERS: usize = 256;

/// The most remote processors in one answer.
pub(crate) const MAX_PROCS: usize = 64;

/// One process that has a modem socket open.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Holder {
    pub(crate) uid: u32,
    pub(crate) pid: u32,
    pub(crate) process: String,
    pub(crate) socket: &'static str,
}

/// The data behind the status commands.
pub(crate) trait ExtSources: Send + Sync {
    /// The name and the state text of every remote processor, ordered by entry name.
    fn remoteproc(&self) -> Vec<(String, String)>;
    /// The processes with a modem socket, and whether the scan cut the list.
    fn sockets(&self) -> (Vec<Holder>, bool);
    /// The allowed network types of the user reason for one SIM slot, or `None` when the slot
    /// cannot be read.
    fn user_network_types(&self, slot: u8) -> Option<u64>;
}

/// The sources of the daemon: the real device.
pub(crate) struct DeviceSources;

impl ExtSources for DeviceSources {
    fn remoteproc(&self) -> Vec<(String, String)> {
        read_remoteproc(Path::new(nj_remoteproc::DEFAULT_ROOT))
    }

    fn sockets(&self) -> (Vec<Holder>, bool) {
        let report = nj_sockaudit::scan(
            &nj_sockaudit::ScanConfig::device(),
            &nj_sockaudit::KnownClients::default(),
        );
        let truncated = report.dropped > 0 || report.findings.len() > MAX_SOCKET_HOLDERS;
        let holders = report
            .findings
            .into_iter()
            .map(|finding| Holder {
                uid: finding.uid,
                pid: finding.pid,
                process: finding.exe,
                socket: socket_name(finding.kind),
            })
            .collect();
        (holders, truncated)
    }

    #[cfg(unix)]
    fn user_network_types(&self, slot: u8) -> Option<u64> {
        let slot = nj_exec::SimSlot::new(u32::from(slot)).ok()?;
        let runner = nj_exec::Runner::new(nj_exec::SystemBackend);
        let output = runner
            .run(&nj_exec::FixedCommand::GetAllowedNetworkTypes { sub: slot })
            .ok()?;
        nj_exec::parse_allowed_network_types(&output).map(|bits| u64::from(bits.bits()))
    }

    #[cfg(not(unix))]
    fn user_network_types(&self, _slot: u8) -> Option<u64> {
        None
    }
}

/// The short name of a modem channel kind.
fn socket_name(kind: ModemClientKind) -> &'static str {
    match kind {
        ModemClientKind::Qrtr => "qrtr",
        ModemClientKind::DiagRouter => "diag_router",
        ModemClientKind::QmiNode => "qmi_node",
        _ => "unknown",
    }
}

/// Reads the processors under `root`. An entry without a readable `name` or `state` is left out.
pub(crate) fn read_remoteproc(root: &Path) -> Vec<(String, String)> {
    let Ok(entries) = nj_remoteproc::sysfs::list_entries(root) else {
        return Vec::new();
    };
    entries
        .into_iter()
        .take(MAX_PROCS)
        .filter_map(|entry| {
            let dir = root.join(entry);
            let name = nj_remoteproc::sysfs::read_attr(&dir.join("name")).ok()?;
            let state = nj_remoteproc::sysfs::read_attr(&dir.join("state")).ok()?;
            Some((name, state))
        })
        .collect()
}

/// Answers one status kind, or returns `None` for any other kind.
pub(crate) fn serve(
    sources: &dyn ExtSources,
    kind: command::Kind,
    request: &Command,
) -> Option<CommandResult> {
    let payload = match kind {
        command::Kind::RemoteprocState => remoteproc_state(sources),
        command::Kind::SocketAudit => socket_audit(sources),
        command::Kind::NetworkTypeGet => network_type_get(sources),
        _ => return None,
    };
    if !request.payload.is_empty() {
        return Some(answer(
            request.id,
            command_result::Status::Refused,
            "payload_not_expected",
            Vec::new(),
        ));
    }
    Some(answer(request.id, command_result::Status::Ok, "", payload))
}

fn answer(
    id: u64,
    status: command_result::Status,
    code: &str,
    payload: Vec<u8>,
) -> CommandResult {
    CommandResult {
        id,
        status: status as i32,
        error_code: code.to_owned(),
        payload,
        ..CommandResult::default()
    }
}

/// The encoded `RemoteprocStateResult`.
pub(crate) fn remoteproc_state(sources: &dyn ExtSources) -> Vec<u8> {
    let procs = sources
        .remoteproc()
        .into_iter()
        .take(MAX_PROCS)
        .map(|(name, state)| remoteproc_state_result::Proc { name, state })
        .collect();
    RemoteprocStateResult { procs }.encode_to_vec()
}

/// The encoded `SocketAuditResult`, cut at [`MAX_SOCKET_HOLDERS`].
pub(crate) fn socket_audit(sources: &dyn ExtSources) -> Vec<u8> {
    let (holders, scan_truncated) = sources.sockets();
    let truncated = scan_truncated || holders.len() > MAX_SOCKET_HOLDERS;
    let holders = holders
        .into_iter()
        .take(MAX_SOCKET_HOLDERS)
        .map(|holder| socket_audit_result::Holder {
            uid: holder.uid,
            pid: holder.pid,
            process: holder.process,
            socket: holder.socket.to_owned(),
        })
        .collect();
    SocketAuditResult { holders, truncated }.encode_to_vec()
}

/// The encoded `NetworkTypeGetResult`: one item for each SIM slot that the bridge could read.
/// The 2G enable reason has no read path, so it is always reported as not known.
pub(crate) fn network_type_get(sources: &dyn ExtSources) -> Vec<u8> {
    let mut sims = Vec::new();
    for slot in 0..=nj_exec::fields::MAX_SIM_SLOT {
        if let Some(bits) = sources.user_network_types(slot) {
            sims.push(network_type_get_result::Sim {
                sim: i32::from(slot),
                user_bitmask: bits,
                user_known: true,
                enable_2g_bitmask: 0,
                enable_2g_known: false,
            });
        }
    }
    NetworkTypeGetResult { sims }.encode_to_vec()
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Fake {
        procs: Vec<(String, String)>,
        holders: Vec<Holder>,
        cut: bool,
        sims: Vec<(u8, u64)>,
    }

    impl Fake {
        fn new() -> Self {
            Self {
                procs: vec![("modem".to_owned(), "running".to_owned())],
                holders: Vec::new(),
                cut: false,
                sims: Vec::new(),
            }
        }
    }

    impl ExtSources for Fake {
        fn remoteproc(&self) -> Vec<(String, String)> {
            self.procs.clone()
        }
        fn sockets(&self) -> (Vec<Holder>, bool) {
            (self.holders.clone(), self.cut)
        }
        fn user_network_types(&self, slot: u8) -> Option<u64> {
            self.sims.iter().find(|(s, _)| *s == slot).map(|(_, b)| *b)
        }
    }

    fn request(kind: command::Kind) -> Command {
        Command {
            id: 5,
            kind: kind as i32,
            read_only: true,
            ..Command::default()
        }
    }

    fn payload_of(fake: &Fake, kind: command::Kind) -> Vec<u8> {
        let result = serve(fake, kind, &request(kind)).expect("a status kind");
        assert_eq!(result.status(), command_result::Status::Ok);
        assert_eq!(result.id, 5);
        result.payload
    }

    #[test]
    fn other_kinds_are_not_served() {
        let fake = Fake::new();
        for kind in [command::Kind::Verno, command::Kind::RingStats, command::Kind::Probe] {
            assert!(serve(&fake, kind, &request(kind)).is_none());
        }
    }

    #[test]
    fn a_payload_is_refused() {
        let fake = Fake::new();
        let mut asked = request(command::Kind::SocketAudit);
        asked.payload = vec![1];
        let result = serve(&fake, command::Kind::SocketAudit, &asked).expect("served");
        assert_eq!(result.status(), command_result::Status::Refused);
        assert_eq!(result.error_code, "payload_not_expected");
        assert!(result.payload.is_empty());
    }

    #[test]
    fn the_remoteproc_state_lists_every_processor() {
        let mut fake = Fake::new();
        fake.procs.push(("adsp".to_owned(), "offline".to_owned()));
        let bytes = payload_of(&fake, command::Kind::RemoteprocState);
        let result = RemoteprocStateResult::decode(bytes.as_slice()).expect("decodes");
        let seen: Vec<(String, String)> = result
            .procs
            .into_iter()
            .map(|p| (p.name, p.state))
            .collect();
        assert_eq!(seen, fake.procs);
    }

    #[test]
    fn the_remoteproc_reader_reads_name_and_state_and_skips_broken_entries() {
        let dir = std::env::temp_dir().join(format!("nj-ext-reads-rp-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        for (entry, name, state) in [("remoteproc0", "modem", "running\n"), ("remoteproc1", "adsp", "")] {
            let node = dir.join(entry);
            std::fs::create_dir_all(&node).expect("dir");
            std::fs::write(node.join("name"), name).expect("name");
            if !state.is_empty() {
                std::fs::write(node.join("state"), state).expect("state");
            }
        }
        let seen = read_remoteproc(&dir);
        let _ = std::fs::remove_dir_all(&dir);
        assert_eq!(seen, vec![("modem".to_owned(), "running".to_owned())]);
        assert!(read_remoteproc(Path::new("/nonexistent/nj")).is_empty());
    }

    #[test]
    fn the_socket_audit_lists_holders_and_cuts_at_the_limit() {
        let mut fake = Fake::new();
        fake.holders = (0..300)
            .map(|n| Holder {
                uid: 1000,
                pid: n,
                process: "/vendor/bin/x".to_owned(),
                socket: "qrtr",
            })
            .collect();
        let bytes = payload_of(&fake, command::Kind::SocketAudit);
        let result = SocketAuditResult::decode(bytes.as_slice()).expect("decodes");
        assert_eq!(result.holders.len(), MAX_SOCKET_HOLDERS);
        assert!(result.truncated);
        assert_eq!(result.holders.first().map(|h| h.socket.as_str()), Some("qrtr"));
        fake.holders.truncate(2);
        fake.cut = true;
        let bytes = payload_of(&fake, command::Kind::SocketAudit);
        let result = SocketAuditResult::decode(bytes.as_slice()).expect("decodes");
        assert_eq!(result.holders.len(), 2);
        assert!(result.truncated, "a cut by the scan is passed on");
    }

    #[test]
    fn the_network_types_list_only_the_slots_that_could_be_read() {
        let mut fake = Fake::new();
        fake.sims = vec![(0, 0x1_0000), (1, 0x20)];
        let bytes = payload_of(&fake, command::Kind::NetworkTypeGet);
        let result = NetworkTypeGetResult::decode(bytes.as_slice()).expect("decodes");
        assert_eq!(result.sims.len(), 2);
        assert_eq!(result.sims.first().map(|s| (s.sim, s.user_bitmask, s.user_known)), Some((0, 0x1_0000, true)));
        assert!(result.sims.iter().all(|s| !s.enable_2g_known && s.enable_2g_bitmask == 0));
        fake.sims.clear();
        let bytes = payload_of(&fake, command::Kind::NetworkTypeGet);
        let result = NetworkTypeGetResult::decode(bytes.as_slice()).expect("decodes");
        assert!(result.sims.is_empty());
    }
}
