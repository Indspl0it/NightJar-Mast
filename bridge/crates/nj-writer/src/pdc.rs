//! The PDC write executor: selects one modem configuration that the modem already holds.
//!
//! The gate allows one PDC message: `SetSelectedConfig` for a software (carrier) configuration
//! ([`crate::gate::qmi`]). The executor follows it with `ActivateConfig`, because a selection
//! only takes effect when it is activated. The executor has no `LoadConfig` sequence (a new MCFG
//! image), so it only switches between the configurations that the modem holds.
//!
//! [`PdcExecutor::execute`] runs the gate itself, then:
//!
//! 1. Read the active software configuration ID. When the modem does not report one, the
//!    selection still runs and the answer says that the old value is not saved.
//! 2. Compare it with `expect_prev` (the ID bytes). Equal to the new ID: `WRITTEN`, nothing sent.
//! 3. Append a `pending` mutation log line (synced to disk). When the line cannot be written,
//!    the selection still runs and the answer says that the old value is not saved.
//! 4. Select and activate the new ID. Activation can restart the modem; the port waits for it.
//! 5. Read the selected configuration back, once after each modem service event, and once more at
//!    the one deadline. The new ID active: `verified`, `WRITTEN`. The old ID still active, with
//!    the new ID pending, means that the modem has not switched yet: the executor waits for the
//!    next event. At the deadline, or when the daemon stops, with the new ID not active, the
//!    entry stays `pending` and nothing more is sent: a second switch would race the modem
//!    restart and could make two restarts. Restore-all and the revert select the prior ID.
//!
//! The mutation log value of a PDC entry is the configuration ID.
//!
//! The writer key: [`PdcExecutor::with_connect`] takes the one QMI writer key of the process
//! (`crate::system::writer_key`) and keeps it inside a private [`KeyedPdc`]. No other code can
//! build a [`KeyedPdc`], so the only way to select a configuration is through
//! [`PdcExecutor::execute`] (gate first) or [`PdcExecutor::revert`] (the prior ID of an open
//! log entry only).

use std::time::{Duration, Instant};

use nj_core::Transport;
use nj_proto::v1::WriteRequest;
use nj_proto::v1::WriteResult;
use nj_proto::v1::write_request::ExpectPrev;
use nj_proto::v1::write_result::Status;
use nj_qmi::pdc::{self, ConfigType, SelectedConfig};
use nj_qmi::{MutatingMsg, QmiClient, QmiService, Tlv, TlvList, WriterKey};

use crate::efs2::{ExecEnv, RevertOutcome, close_entry, open_entry, result, unsaved_unless};
use crate::gate::{self, GateContext, MutationKind};
use crate::log::MutationLog;
use crate::log::entry::{Entry, EntryState, Value};

/// The one deadline of a settle: how long the port waits after an activation for the modem to
/// show the new configuration. Activation can restart the modem, and the PDC service is away
/// while it starts. The port reads again after each event that says a service changed; it has
/// no timer between reads.
pub const SETTLE_TIME: Duration = Duration::from_secs(30);

/// How a wait for a modem service event ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WaitEnd {
    /// A modem service appeared or left, after the mark.
    Event,
    /// The time limit passed.
    TimedOut,
    /// The daemon is shutting down. This is not a failed switch.
    Closed,
}

/// The wait for modem service events after an activation.
pub trait ServiceWait: Send {
    /// Remembers the present change count. The port calls it before each activation, so that an
    /// event of an earlier switch never ends the wait of this one at once.
    fn mark(&mut self);

    /// Blocks until a service change after the mark, or until `limit` passes, or until the
    /// shutdown. A change moves the mark to that change.
    fn wait(&mut self, limit: Duration) -> WaitEnd;
}

/// The boxed wait that [`PdcExecutor::with_connect`] takes.
pub type PdcWait = Box<dyn ServiceWait>;

/// Why a PDC request failed. A fixed text without modem data.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PdcFailure(pub &'static str);

/// The PDC operations the executor needs.
pub trait PdcPort {
    /// The active and the pending software configuration IDs.
    ///
    /// # Errors
    /// A [`PdcFailure`] when no valid answer came.
    fn selected(&mut self) -> Result<SelectedConfig, PdcFailure>;

    /// The ID of the active software configuration, or `None` when the modem reports none.
    ///
    /// # Errors
    /// A [`PdcFailure`] when no valid answer came.
    fn active(&mut self) -> Result<Option<Vec<u8>>, PdcFailure> {
        Ok(self.selected()?.active)
    }

    /// Selects the software configuration `id` and activates it. Returns when the modem
    /// accepted both requests.
    ///
    /// # Errors
    /// A [`PdcFailure`] when a request was not sent or the modem did not accept it.
    fn select_and_activate(&mut self, id: &[u8]) -> Result<(), PdcFailure>;

    /// The selected configuration after an activation of `want`. The modem can restart, so this
    /// may wait for the PDC service to come back: it reads once after each service event and
    /// once at the one deadline, and ends as soon as `want` is active. The default reads once.
    ///
    /// # Errors
    /// A [`PdcFailure`] when the last read at the end of the wait got no valid answer.
    fn settle(&mut self, want: &[u8]) -> Result<SelectedConfig, PdcFailure> {
        let _ = want;
        self.selected()
    }
}

/// Makes a new PDC client, for the first use and after a modem restart.
pub type PdcConnect<T> = Box<dyn FnMut() -> Result<QmiClient<T>, PdcFailure> + Send>;

/// A PDC client with the QMI writer key. Only [`PdcExecutor::with_connect`] makes one.
pub struct KeyedPdc<T: Transport> {
    client: Option<QmiClient<T>>,
    connect: PdcConnect<T>,
    key: &'static WriterKey,
    wait_event: PdcWait,
}

impl<T: Transport> KeyedPdc<T> {
    fn client(&mut self) -> Result<&mut QmiClient<T>, PdcFailure> {
        if self.client.as_ref().is_none_or(QmiClient::is_closed) {
            self.client = Some((self.connect)()?);
        }
        self.client.as_mut().ok_or(PdcFailure("no PDC client"))
    }

    fn mutate(&mut self, msg_id: u16, tlvs: &[Tlv<'_>]) -> Result<(), PdcFailure> {
        let key = self.key;
        let client = self.client()?;
        let msg = MutatingMsg::new(key, QmiService::Pdc, msg_id);
        pdc::mutate_two_step(client, key, msg, tlvs)
            .map(|_| ())
            .map_err(|_| PdcFailure("a PDC change was not accepted by the modem"))
    }
}

impl<T: Transport> PdcPort for KeyedPdc<T> {
    fn selected(&mut self) -> Result<SelectedConfig, PdcFailure> {
        let client = self.client()?;
        match pdc::selected_config(client, ConfigType::Software) {
            Ok(selected) => Ok(selected),
            Err(_) => {
                // A closed client is made again on the next call.
                Err(PdcFailure("GetSelectedConfig got no valid answer"))
            }
        }
    }

    fn select_and_activate(&mut self, id: &[u8]) -> Result<(), PdcFailure> {
        // The mark comes before the request: an event of this activation must end the wait.
        self.wait_event.mark();
        let value = pdc::type_with_id(ConfigType::Software, id)
            .map_err(|_| PdcFailure("the configuration ID is not valid"))?;
        self.mutate(
            pdc::SET_SELECTED_CONFIG,
            &[Tlv::new(pdc::TYPE_WITH_ID_TLV, &value)],
        )?;
        let kind = ConfigType::Software.to_le_bytes();
        self.mutate(
            pdc::ACTIVATE_CONFIG,
            &[Tlv::new(pdc::CONFIG_TYPE_TLV, &kind)],
        )
    }

    fn settle(&mut self, want: &[u8]) -> Result<SelectedConfig, PdcFailure> {
        let deadline = Instant::now().checked_add(SETTLE_TIME);
        // The loop borrows the client and the wait apart, so it takes them as two closures.
        let wait = &mut *self.wait_event;
        let client = &mut self.client;
        let connect = &mut self.connect;
        settle_loop(want, deadline, wait, || {
            if client.as_ref().is_none_or(QmiClient::is_closed) {
                *client = Some(connect()?);
            }
            let live = client.as_mut().ok_or(PdcFailure("no PDC client"))?;
            pdc::selected_config(live, ConfigType::Software).map_err(|_| {
                // The modem restarts: this client is gone. A new one is made on the next read.
                live.close();
                PdcFailure("GetSelectedConfig got no valid answer")
            })
        })
    }
}

/// Reads the selected configuration until `want` is active, once after each service event and
/// once at `deadline`. A shutdown ends the loop with the last read, and is not an error.
fn settle_loop(
    want: &[u8],
    deadline: Option<Instant>,
    wait: &mut dyn ServiceWait,
    mut read: impl FnMut() -> Result<SelectedConfig, PdcFailure>,
) -> Result<SelectedConfig, PdcFailure> {
    let mut at_deadline = false;
    loop {
        let last = read();
        if last
            .as_ref()
            .is_ok_and(|selected| selected.active.as_deref() == Some(want))
        {
            return last;
        }
        if at_deadline {
            return last;
        }
        let left = deadline.map_or(Duration::ZERO, |at| {
            at.saturating_duration_since(Instant::now())
        });
        if left.is_zero() {
            return last;
        }
        // Blocks until a modem service appears or leaves, until the one deadline, or until the
        // shutdown. The next read happens after that, not after a timer.
        match wait.wait(left) {
            WaitEnd::Event => {}
            WaitEnd::TimedOut => at_deadline = true,
            WaitEnd::Closed => return last,
        }
    }
}

/// Selects a modem configuration through the gate, and reverts it.
pub struct PdcExecutor<P: PdcPort> {
    port: P,
}

impl<T: Transport> PdcExecutor<KeyedPdc<T>> {
    /// An executor that makes its PDC clients with `connect`. After an activation it waits for
    /// modem service events with `wait_event`. It takes the shared writer key of the process;
    /// `None` when the key is not available, which leaves every PDC write refused.
    pub fn with_connect(connect: PdcConnect<T>, wait_event: PdcWait) -> Option<Self> {
        let key = crate::system::writer_key()?;
        Some(Self {
            port: KeyedPdc {
                client: None,
                connect,
                key,
                wait_event,
            },
        })
    }
}

impl<P: PdcPort> PdcExecutor<P> {
    /// An executor over any [`PdcPort`]. Only a [`KeyedPdc`] can change the modem, and only
    /// [`PdcExecutor::with_connect`] makes one, so this is for tests with a fake modem.
    pub fn new(port: P) -> Self {
        Self { port }
    }

    /// The port, read-only. A shared reference cannot send a request.
    pub fn port(&self) -> &P {
        &self.port
    }

    /// Runs one write request: the gate, then the sequence in the module comment.
    pub fn execute(
        &mut self,
        request: &WriteRequest,
        ctx: &GateContext<'_>,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> WriteResult {
        let approved = match gate::check(request, ctx) {
            Ok(approved) => approved,
            Err(refusal) => {
                log::info!("pdc write refused: {}", refusal.reason);
                return result(request, refusal.status, None);
            }
        };
        if approved.kind != MutationKind::Qmi || approved.target != select_target() {
            return result(request, Status::RefusedAllowlist, None);
        }
        let Some(new_id) = parse_request(&request.bytes) else {
            return result(request, Status::RefusedAllowlist, None);
        };
        let prior_id = match self.port.active() {
            Ok(Some(id)) => Some(id),
            Ok(None) | Err(_) => {
                log::warn!(
                    "pdc write: the prior configuration is not known, the write runs anyway"
                );
                None
            }
        };
        let new = Value::Bytes(new_id.clone());
        // A request that names no exact value applies to whatever configuration is active now.
        if let Some(prior_id) = &prior_id {
            let prior = Value::Bytes(prior_id.clone());
            let expected = match &request.expect_prev {
                Some(ExpectPrev::PrevBytes(bytes)) => bytes == prior_id,
                Some(ExpectPrev::Absent(true)) => false,
                None | Some(ExpectPrev::Any(_) | ExpectPrev::Absent(false)) => true,
            };
            if !expected {
                return result(request, Status::RefusedPrevMismatch, Some(&prior));
            }
            if *prior_id == new_id {
                return result(request, Status::Written, Some(&prior));
            }
        }
        let mut open = None;
        if let Some(prior_id) = &prior_id {
            let entry = Entry {
                txn: request.txn_id,
                ts: env.now_ns(),
                kind: MutationKind::Qmi,
                target: approved.target,
                prev: Value::Bytes(prior_id.clone()),
                new: new.clone(),
                state: EntryState::Pending,
            };
            match log.append(&entry) {
                Ok(()) => open = Some(entry),
                Err(err) => log::warn!(
                    "pdc write runs without a saved old value, the mutation log refused the \
                     entry: {err}"
                ),
            }
        }
        let saved = open.is_some();
        let sent = self.port.select_and_activate(&new_id);
        let after = if sent.is_ok() {
            self.port.settle(&new_id)
        } else {
            self.port.selected()
        };
        let now = after
            .as_ref()
            .ok()
            .and_then(|selected| selected.active.clone());
        if sent.is_ok() && now.as_deref() == Some(new_id.as_slice()) {
            if let Some(entry) = open.as_mut() {
                close_entry(log, entry, EntryState::Verified, env);
            }
            return unsaved_unless(result(request, Status::Written, Some(&new)), saved);
        }
        if let Err(PdcFailure(why)) = sent {
            log::warn!("pdc write failed: {why}");
        } else {
            log::warn!(
                "pdc write: the new configuration is not active at the deadline; the entry stays pending"
            );
        }
        // No second switch: it would race the modem restart. When the modem still holds the
        // prior configuration and nothing is pending, nothing changed and the entry is closed.
        // In any other case it stays pending, and restore-all or the revert select the prior ID.
        if let (Some(prior_id), Some(entry)) = (&prior_id, open.as_mut()) {
            let nothing_pending = after
                .as_ref()
                .ok()
                .is_some_and(|selected| selected.pending.as_ref().is_none_or(|id| id == prior_id));
            if sent.is_err() && now.as_deref() == Some(prior_id.as_slice()) && nothing_pending {
                close_entry(log, entry, EntryState::Failed, env);
                return result(
                    request,
                    Status::IoError,
                    Some(&Value::Bytes(prior_id.clone())),
                );
            }
        }
        let answer = match now {
            Some(id) => result(request, Status::IoError, Some(&Value::Bytes(id))),
            None => result(request, Status::IoError, None),
        };
        unsaved_unless(answer, saved)
    }

    /// Selects and activates the prior configuration of the open mutation log entry of `txn`
    /// and `target`.
    pub fn revert(
        &mut self,
        txn: u64,
        target: &str,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> RevertOutcome {
        if target != select_target() {
            return RevertOutcome::Refused("the target is not the modem configuration");
        }
        let mut entry = match open_entry(log, txn, target, MutationKind::Qmi) {
            Ok(entry) => entry,
            Err(outcome) => return outcome,
        };
        let prior_id = match &entry.prev {
            Value::Bytes(id) if is_sendable(id) => id.clone(),
            _ => return RevertOutcome::Refused("the prior value is not a configuration ID"),
        };
        let held = self.port.selected().ok();
        let prior_held = held.is_some_and(|selected| {
            selected.active.as_deref() == Some(prior_id.as_slice())
                && selected.pending.as_ref().is_none_or(|id| *id == prior_id)
        });
        if prior_held {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            return RevertOutcome::AlreadyPrior { recorded };
        }
        if let Err(PdcFailure(why)) = self.port.select_and_activate(&prior_id) {
            log::warn!("pdc revert failed: {why}");
        }
        let active = self
            .port
            .settle(&prior_id)
            .ok()
            .and_then(|selected| selected.active);
        if active == Some(prior_id) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            RevertOutcome::Reverted { recorded }
        } else {
            RevertOutcome::Failed("the prior configuration is not active")
        }
    }
}

/// The mutation log target of `SetSelectedConfig`, in the form the gate makes.
pub fn select_target() -> String {
    format!(
        "qmi:{}:{:#06x}",
        QmiService::Pdc.id(),
        u32::from(pdc::SET_SELECTED_CONFIG)
    )
}

/// True when a write request names the PDC selection message.
pub fn is_select_request(service: Option<u32>, msg_id: Option<u32>) -> bool {
    service == Some(QmiService::Pdc.id()) && msg_id == Some(u32::from(pdc::SET_SELECTED_CONFIG))
}

/// The configuration ID of a request TLV area that the gate approved.
fn parse_request(area: &[u8]) -> Option<Vec<u8>> {
    let list = TlvList::parse(area).ok()?;
    let entry = pdc::parse_type_with_id(list.get(pdc::TYPE_WITH_ID_TLV)?).ok()?;
    (entry.config_type == ConfigType::Software).then_some(entry.id)
}

/// True when the gate rule would allow this ID in a request, so a revert never sends an ID
/// that the gate refuses.
fn is_sendable(id: &[u8]) -> bool {
    let Ok(value) = pdc::type_with_id(ConfigType::Software, id) else {
        return false;
    };
    let mut area = vec![pdc::TYPE_WITH_ID_TLV];
    let Ok(len) = u16::try_from(value.len()) else {
        return false;
    };
    area.extend_from_slice(&len.to_le_bytes());
    area.extend_from_slice(&value);
    crate::gate::qmi::check_tlvs(QmiService::Pdc, "SetSelectedConfig", &area).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn area(config_type: u32, id: &[u8]) -> Vec<u8> {
        let mut value = config_type.to_le_bytes().to_vec();
        value.push(u8::try_from(id.len()).unwrap_or(0));
        value.extend_from_slice(id);
        let mut out = vec![pdc::TYPE_WITH_ID_TLV];
        out.extend_from_slice(&u16::try_from(value.len()).unwrap_or(0).to_le_bytes());
        out.extend_from_slice(&value);
        out
    }

    #[test]
    fn the_target_matches_the_gate_form() {
        assert_eq!(select_target(), "qmi:36:0x0023");
        assert!(is_select_request(Some(36), Some(0x23)));
        assert!(!is_select_request(Some(36), Some(0x27)));
        assert!(!is_select_request(Some(3), Some(0x23)));
    }

    #[test]
    fn only_a_software_id_parses() {
        assert_eq!(parse_request(&area(1, b"cfg")), Some(b"cfg".to_vec()));
        assert_eq!(parse_request(&area(0, b"cfg")), None);
        assert_eq!(parse_request(&[]), None);
    }

    #[test]
    fn a_stored_id_is_sendable_only_when_the_gate_allows_it() {
        assert!(is_sendable(b"cfg"));
        assert!(!is_sendable(&[]));
        assert!(!is_sendable(&[1; 256]));
    }

    use std::collections::VecDeque;

    /// A scripted modem: each read takes the next answer, the last one repeats.
    struct Script {
        reads: VecDeque<Result<SelectedConfig, PdcFailure>>,
        reads_done: usize,
    }

    impl Script {
        fn new(reads: Vec<Result<SelectedConfig, PdcFailure>>) -> Self {
            Self {
                reads: reads.into(),
                reads_done: 0,
            }
        }

        fn read(&mut self) -> Result<SelectedConfig, PdcFailure> {
            self.reads_done = self.reads_done.saturating_add(1);
            if self.reads.len() > 1 {
                self.reads.pop_front().unwrap_or(Err(PdcFailure("empty")))
            } else {
                self.reads
                    .front()
                    .cloned()
                    .unwrap_or(Err(PdcFailure("empty")))
            }
        }
    }

    /// A wait that gives scripted endings, then times out.
    struct Ends(VecDeque<WaitEnd>, usize);

    impl ServiceWait for Ends {
        fn mark(&mut self) {}

        fn wait(&mut self, _limit: Duration) -> WaitEnd {
            self.1 = self.1.saturating_add(1);
            self.0.pop_front().unwrap_or(WaitEnd::TimedOut)
        }
    }

    fn cfg(active: &[u8], pending: Option<&[u8]>) -> Result<SelectedConfig, PdcFailure> {
        Ok(SelectedConfig {
            active: Some(active.to_vec()),
            pending: pending.map(<[u8]>::to_vec),
        })
    }

    fn later() -> Option<Instant> {
        Instant::now().checked_add(Duration::from_secs(30))
    }

    #[test]
    fn the_old_id_with_the_new_one_pending_waits_for_the_next_event() {
        let mut script = Script::new(vec![
            cfg(b"old", Some(b"new")),
            Err(PdcFailure("the modem restarts")),
            cfg(b"new", None),
        ]);
        let mut wait = Ends(VecDeque::from([WaitEnd::Event, WaitEnd::Event]), 0);

        let end = settle_loop(b"new", later(), &mut wait, || script.read());

        assert_eq!(end, cfg(b"new", None));
        assert_eq!(script.reads_done, 3, "one read for each event");
    }

    #[test]
    fn at_the_deadline_there_is_one_more_read_and_no_second_wait() {
        let mut script = Script::new(vec![cfg(b"old", Some(b"new"))]);
        let mut wait = Ends(VecDeque::from([WaitEnd::TimedOut]), 0);

        let end = settle_loop(b"new", later(), &mut wait, || script.read());

        assert_eq!(end, cfg(b"old", Some(b"new")));
        assert_eq!(script.reads_done, 2);
        assert_eq!(wait.1, 1);
    }

    #[test]
    fn a_shutdown_ends_the_wait_and_is_not_read_as_a_failed_switch() {
        let mut script = Script::new(vec![cfg(b"old", Some(b"new"))]);
        let mut wait = Ends(VecDeque::from([WaitEnd::Closed]), 0);

        let end = settle_loop(b"new", later(), &mut wait, || script.read());

        assert_eq!(end, cfg(b"old", Some(b"new")));
        assert_eq!(script.reads_done, 1, "no read after the shutdown");
    }

    #[test]
    fn a_passed_deadline_reads_once_and_does_not_wait() {
        let mut script = Script::new(vec![cfg(b"old", None)]);
        let mut wait = Ends(VecDeque::new(), 0);

        let end = settle_loop(
            b"new",
            Instant::now().checked_sub(Duration::from_secs(1)),
            &mut wait,
            || script.read(),
        );

        assert_eq!(end, cfg(b"old", None));
        assert_eq!(wait.1, 0);
    }
}
