//! Wiring of the telemetry firewall.
//!
//! The firewall adds no transport, decoder, normalizer or sink, so [`register`] adds nothing to
//! the registry. The IPC handler ([`super::wiring_ipc`]) gives each `FirewallCommand` to the
//! [`FirewallService`] that [`daemon_service`] makes:
//!
//! * `OP_LIST` reports the telemetry rules in force and whether the NightJar chains are attached.
//! * `OP_REPLACE` makes the rules in `njmast_tel` the reject rules of exactly the uids of the
//!   request. Every rule must be `ACTION_BLOCK` with `NETWORK_ANY`: `njmast_tel` only blocks, and an
//!   owner rule cannot tell mobile data from Wi-Fi.
//! * `OP_CLEAR` removes every rule that NightJar added. A chain that
//!   the bridge made (no boot module) is removed with its jump; a chain of the module stays.
//! * Without the boot module the first `OP_REPLACE` makes `njmast_tel` and its jump from `oem_out`.
//!
//! The executor ([`TelemetryFirewall`]) records the uids before each change and reads every rule
//! back, so a revert can always find the rules. It runs `iptables` and `ip6tables` with fixed
//! argument vectors through the guarded runner and the writer key. It opens no socket.
//!
//! "Restore everything" also clears the telemetry rules ([`FirewallService::clear_all`]).

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

use nj_ipc::session::EXT_RESULT_VERSION;
use nj_proto::v1::{
    ExtStatus, FirewallCommand, FirewallResult, FirewallRule, firewall_command, firewall_rule,
};
use nj_writer::firewall::{FirewallPort, TelError, TelState, TelemetryFirewall};

use super::Registry;

/// The firewall adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

/// The highest `FirewallCommand` message version that this build reads.
pub(crate) const MAX_FIREWALL_VERSION: u32 = 1;

/// Serves the firewall requests of the app.
pub(crate) trait FirewallService: Send {
    /// Answers one `FirewallCommand`.
    fn serve(&mut self, request: &FirewallCommand) -> FirewallResult;

    /// Removes every telemetry rule that NightJar added, for "restore everything". The outcome
    /// goes to the log only.
    fn clear_all(&mut self);

    /// Removes every NightJar chain, also the chains of the boot module, for IPv4 and IPv6, for
    /// the clean-up after the app is uninstalled. True when every chain is gone.
    fn teardown_all(&mut self) -> bool;
}

/// Makes the executor over the bridge state folder, or `None` when it cannot be made.
pub(crate) type OpenFirewall<P> = fn(&Path) -> Option<TelemetryFirewall<P>>;

/// The service over one executor, made at the first request that needs it.
pub(crate) struct TelService<P: FirewallPort> {
    open: OpenFirewall<P>,
    state_dir: PathBuf,
    firewall: Option<TelemetryFirewall<P>>,
}

impl<P: FirewallPort> TelService<P> {
    /// A service that makes its executor with `open` over `state_dir`.
    pub(crate) fn new(state_dir: &Path, open: OpenFirewall<P>) -> Self {
        Self {
            open,
            state_dir: state_dir.to_path_buf(),
            firewall: None,
        }
    }

    fn executor(&mut self) -> Option<&mut TelemetryFirewall<P>> {
        if self.firewall.is_none() {
            self.firewall = (self.open)(&self.state_dir);
            if self.firewall.is_none() {
                log::warn!("firewall: no executor: the writer key is not available");
            }
        }
        self.firewall.as_mut()
    }
}

impl<P: FirewallPort + Send> FirewallService for TelService<P> {
    fn serve(&mut self, request: &FirewallCommand) -> FirewallResult {
        let id = request.request_id;
        if request.version > MAX_FIREWALL_VERSION {
            return failure(id, ExtStatus::Unsupported, "unsupported_version");
        }
        let op = firewall_command::Op::try_from(request.op).unwrap_or_default();
        // Check the rules before the executor is made: a refused request changes nothing.
        let wanted = match op {
            firewall_command::Op::Unspecified => {
                return failure(id, ExtStatus::Unsupported, "unknown_op");
            }
            firewall_command::Op::Replace => match wanted_uids(&request.rules) {
                Ok(wanted) => Some(wanted),
                Err(code) => return failure(id, ExtStatus::Refused, code),
            },
            firewall_command::Op::List | firewall_command::Op::Clear => None,
        };
        let Some(firewall) = self.executor() else {
            return failure(id, ExtStatus::Unsupported, "no_writer_key");
        };
        let outcome = match (op, wanted) {
            (firewall_command::Op::Replace, Some(wanted)) => firewall.replace(&wanted),
            (firewall_command::Op::Clear, _) => firewall.clear(),
            _ => firewall.list(),
        };
        match outcome {
            Ok(state) => success(id, &state),
            Err(err) => {
                log::warn!("firewall: request not completed: {err}");
                let (status, code) = status_of(err);
                let mut result = failure(id, status, code);
                // After a change that did not fully take, report the rules that are in force.
                if matches!(err, TelError::Port(_) | TelError::Readback)
                    && let Ok(state) = firewall.list()
                {
                    result.rules = rules_of(&state);
                    result.attached = state.attached;
                }
                result
            }
        }
    }

    fn clear_all(&mut self) {
        let Some(firewall) = self.executor() else {
            return;
        };
        match firewall.clear() {
            Ok(_) => log::info!("firewall: restore removed every telemetry rule"),
            Err(err) => log::warn!("firewall: restore did not remove every telemetry rule: {err}"),
        }
    }

    fn teardown_all(&mut self) -> bool {
        self.executor()
            .is_some_and(|firewall| firewall.teardown_all().is_ok())
    }
}

/// A service on a host without the process backend: every request is unsupported.
#[cfg(any(not(unix), test))]
pub(crate) struct NoFirewall;

#[cfg(any(not(unix), test))]
impl FirewallService for NoFirewall {
    fn serve(&mut self, request: &FirewallCommand) -> FirewallResult {
        failure(request.request_id, ExtStatus::Unsupported, "no_firewall")
    }

    fn clear_all(&mut self) {}

    fn teardown_all(&mut self) -> bool {
        false
    }
}

/// The firewall service of the daemon, over the real runner and the writer key.
#[cfg(unix)]
pub(crate) fn daemon_service(state_dir: &Path) -> Box<dyn FirewallService> {
    type Port = nj_writer::firewall::KeyedFirewallRunner<nj_exec::SystemBackend, nj_exec::SystemClock>;
    fn open(dir: &Path) -> Option<TelemetryFirewall<Port>> {
        TelemetryFirewall::with_runner(nj_exec::Runner::new(nj_exec::SystemBackend), dir)
    }
    Box::new(TelService::new(state_dir, open))
}

/// No firewall service on a host without the process backend.
#[cfg(not(unix))]
pub(crate) fn daemon_service(_state_dir: &Path) -> Box<dyn FirewallService> {
    Box::new(NoFirewall)
}

/// The uids of a replace. Every rule must block all traffic of one uid.
fn wanted_uids(rules: &[FirewallRule]) -> Result<BTreeSet<u32>, &'static str> {
    let mut uids = BTreeSet::new();
    for rule in rules {
        if rule.action != firewall_rule::Action::Block as i32 {
            return Err("action_not_supported");
        }
        if rule.network != firewall_rule::Network::Any as i32 {
            return Err("network_not_supported");
        }
        uids.insert(rule.uid);
    }
    Ok(uids)
}

fn rules_of(state: &TelState) -> Vec<FirewallRule> {
    state
        .uids
        .iter()
        .map(|uid| FirewallRule {
            uid: *uid,
            network: firewall_rule::Network::Any as i32,
            action: firewall_rule::Action::Block as i32,
        })
        .collect()
}

fn success(request_id: u64, state: &TelState) -> FirewallResult {
    FirewallResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: ExtStatus::Ok as i32,
        error_code: String::new(),
        rules: rules_of(state),
        attached: state.attached,
    }
}

fn failure(request_id: u64, status: ExtStatus, error_code: &str) -> FirewallResult {
    FirewallResult {
        request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: error_code.to_owned(),
        rules: Vec::new(),
        attached: false,
    }
}

/// The answer status and the stable error code of an executor error.
fn status_of(err: TelError) -> (ExtStatus, &'static str) {
    match err {
        TelError::NeedsModule => (ExtStatus::Unsupported, "needs_module"),
        TelError::NotAppUid => (ExtStatus::Refused, "not_app_uid"),
        TelError::TooMany => (ExtStatus::Refused, "too_many_rules"),
        TelError::RecordUnreadable | TelError::RecordUnwritable => {
            (ExtStatus::Error, "record_failed")
        }
        TelError::Port(_) => (ExtStatus::Error, "command_failed"),
        TelError::Readback => (ExtStatus::Error, "readback_mismatch"),
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use nj_exec::command::{FixedCommand, IptablesOp};
    use nj_exec::fields::AppUid;
    use nj_writer::system::PortFailure;

    use super::*;

    const A: u32 = 10_123;
    const B: u32 = 10_456;

    /// A fake `njmast_tel` for IPv4 and IPv6, always attached.
    #[derive(Default)]
    struct FakeTel {
        present: bool,
        rules: BTreeSet<(bool, u32)>,
    }

    impl FirewallPort for FakeTel {
        fn check(&mut self, command: &FixedCommand) -> Result<bool, PortFailure> {
            let FixedCommand::Iptables { family, op, .. } = command else {
                return Err(PortFailure("not a firewall command"));
            };
            let v6 = *family == nj_exec::command::IpFamily::V6;
            match op {
                IptablesOp::List | IptablesOp::CheckAttached => Ok(self.present),
                IptablesOp::CheckRule { rule } => {
                    let uid = rule.uid().map(AppUid::get).ok_or(PortFailure("no uid"))?;
                    Ok(self.rules.contains(&(v6, uid)))
                }
                _ => Err(PortFailure("not a read")),
            }
        }

        fn run_mutating(&mut self, command: &FixedCommand) -> Result<(), PortFailure> {
            let FixedCommand::Iptables { family, op, .. } = command else {
                return Err(PortFailure("not a firewall command"));
            };
            let v6 = *family == nj_exec::command::IpFamily::V6;
            match op {
                IptablesOp::AppendRule { rule } => {
                    let uid = rule.uid().map(AppUid::get).ok_or(PortFailure("no uid"))?;
                    self.rules.insert((v6, uid));
                    Ok(())
                }
                IptablesOp::DeleteRule { rule } => {
                    let uid = rule.uid().map(AppUid::get).ok_or(PortFailure("no uid"))?;
                    self.rules.remove(&(v6, uid));
                    Ok(())
                }
                _ => Err(PortFailure("not a rule change")),
            }
        }
    }

    fn state_dir() -> PathBuf {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "nj-bridge-firewall-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    fn open_module(dir: &Path) -> Option<TelemetryFirewall<FakeTel>> {
        Some(TelemetryFirewall::new(
            FakeTel {
                present: true,
                ..FakeTel::default()
            },
            dir,
        ))
    }

    fn open_no_module(dir: &Path) -> Option<TelemetryFirewall<FakeTel>> {
        Some(TelemetryFirewall::new(FakeTel::default(), dir))
    }

    fn open_no_key(_dir: &Path) -> Option<TelemetryFirewall<FakeTel>> {
        None
    }

    fn block(uid: u32) -> FirewallRule {
        FirewallRule {
            uid,
            network: firewall_rule::Network::Any as i32,
            action: firewall_rule::Action::Block as i32,
        }
    }

    fn command(op: firewall_command::Op, rules: Vec<FirewallRule>) -> FirewallCommand {
        FirewallCommand {
            request_id: 4,
            version: 1,
            txn_id: 9,
            op: op as i32,
            rules,
        }
    }

    fn uids(result: &FirewallResult) -> Vec<u32> {
        result.rules.iter().map(|rule| rule.uid).collect()
    }

    #[test]
    fn replace_list_and_clear_round_trip() {
        let dir = state_dir();
        let mut service = TelService::new(&dir, open_module);

        let replaced = service.serve(
            &command(firewall_command::Op::Replace, vec![block(B), block(A), block(A)]),
        );
        assert_eq!(replaced.status(), ExtStatus::Ok, "{replaced:?}");
        assert_eq!(uids(&replaced), vec![A, B]);
        assert!(replaced.attached);
        assert!(replaced.rules.iter().all(|rule| rule == &block(rule.uid)));

        let listed = service.serve(&command(firewall_command::Op::List, Vec::new()));
        assert_eq!(listed.status(), ExtStatus::Ok);
        assert_eq!(uids(&listed), vec![A, B]);

        let cleared = service.serve(&command(firewall_command::Op::Clear, Vec::new()));
        assert_eq!(cleared.status(), ExtStatus::Ok);
        assert!(cleared.rules.is_empty());
        let listed = service.serve(&command(firewall_command::Op::List, Vec::new()));
        assert!(listed.rules.is_empty());
    }

    #[test]
    fn allow_rules_and_network_rules_are_refused() {
        let dir = state_dir();
        let mut service = TelService::new(&dir, open_module);
        let allow_rule = FirewallRule {
            action: firewall_rule::Action::Allow as i32,
            ..block(A)
        };
        let mobile = FirewallRule {
            network: firewall_rule::Network::Mobile as i32,
            ..block(A)
        };
        let unspecified = FirewallRule {
            network: firewall_rule::Network::Unspecified as i32,
            ..block(A)
        };
        for (rule, code) in [
            (allow_rule, "action_not_supported"),
            (mobile, "network_not_supported"),
            (unspecified, "network_not_supported"),
        ] {
            let result = service.serve(&command(firewall_command::Op::Replace, vec![rule]));
            assert_eq!(result.status(), ExtStatus::Refused);
            assert_eq!(result.error_code, code);
        }
    }

    #[test]
    fn executor_errors_map_to_stable_codes() {
        let dir = state_dir();
        let replace = command(firewall_command::Op::Replace, vec![block(A)]);

        let system = TelService::new(&dir, open_module)
            .serve(&command(firewall_command::Op::Replace, vec![block(1000)]));
        assert_eq!(system.status(), ExtStatus::Refused);
        assert_eq!(system.error_code, "not_app_uid");

        let no_module = TelService::new(&dir, open_no_module).serve(&replace);
        assert_eq!(no_module.status(), ExtStatus::Unsupported);
        assert_eq!(no_module.error_code, "needs_module");

        let no_key = TelService::new(&dir, open_no_key).serve(&replace);
        assert_eq!(no_key.status(), ExtStatus::Unsupported);
        assert_eq!(no_key.error_code, "no_writer_key");
    }

    #[test]
    fn a_newer_message_version_and_an_unknown_op_are_unsupported() {
        let dir = state_dir();
        let mut service = TelService::new(&dir, open_module);
        let newer = FirewallCommand {
            version: 2,
            ..command(firewall_command::Op::List, Vec::new())
        };
        assert_eq!(service.serve(&newer).error_code, "unsupported_version");
        let unknown = FirewallCommand {
            op: 42,
            ..command(firewall_command::Op::List, Vec::new())
        };
        assert_eq!(service.serve(&unknown).error_code, "unknown_op");
    }

    #[test]
    fn clear_all_removes_the_rules() {
        let dir = state_dir();
        let mut service = TelService::new(&dir, open_module);
        service.serve(&command(firewall_command::Op::Replace, vec![block(A)]));

        service.clear_all();

        let listed = service.serve(&command(firewall_command::Op::List, Vec::new()));
        assert!(listed.rules.is_empty());
    }

    #[test]
    fn the_host_service_answers_unsupported() {
        let result = NoFirewall.serve(&command(firewall_command::Op::List, Vec::new()));
        assert_eq!(result.status(), ExtStatus::Unsupported);
        assert_eq!(result.request_id, 4);
    }
}
