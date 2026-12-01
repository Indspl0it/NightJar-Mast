//! The QMI write executor: the only code that sends a mutating QMI message.
//!
//! The gate allows one message: NAS `SetSysSelPref` with a mode preference and a change
//! duration ([`crate::gate::qmi`]). [`QmiExecutor::execute`] runs the gate itself, then follows
//! the same rules as the EFS2 executor:
//!
//! 1. Read the prior mode preference with NAS `GetSysSelPref`. When the modem does not report
//!    it, the message is still sent and the answer says that the old value is not saved.
//! 2. Compare it with `expect_prev` (the two little-endian bytes of the mode preference). Then
//!    check that the revert could send the prior value back (the same rule as the new value).
//!    When it could not, the message is still sent and the answer says that the old value is
//!    not saved.
//! 3. Append a `pending` mutation log line (synced to disk). When the line cannot be written,
//!    the message is still sent and the answer says that the old value is not saved.
//! 4. Send `SetSysSelPref`.
//! 5. Read the mode preference back. Equal: `verified`, `WRITTEN`. Otherwise answer `IO_ERROR`.
//!    A failed change is reported, not repaired: nothing is sent back, and the entry stays
//!    `pending` for restore-all.
//!
//! The mutation log value of a QMI entry is the mode preference, two bytes, little-endian. The
//! `new` value of a change that lasts only until the next power cycle has one more byte, the
//! change duration, so the revert sends the prior value with the same duration. Two bytes mean
//! a permanent change, as in every entry that was written before the duration was stored.
//!
//! The writer key: [`QmiExecutor::with_client`] takes the one QMI writer key of the process,
//! which it shares with the system command executor (`crate::system::writer_key`), and keeps it
//! inside a private [`KeyedNas`]. No other code can build a [`KeyedNas`] or reach the
//! key, so the only way to send `SetSysSelPref` is through [`QmiExecutor::execute`] (gate first)
//! or [`QmiExecutor::revert`] (the prior value of an open log entry only).

use nj_core::Transport;
use nj_proto::v1::WriteRequest;
use nj_proto::v1::WriteResult;
use nj_proto::v1::write_request::ExpectPrev;
use nj_proto::v1::write_result::Status;
use nj_qmi::{MutatingMsg, QmiClient, QmiService, Tlv, TlvList, WriterKey, nas};

use crate::efs2::{ExecEnv, RevertOutcome, close_entry, open_entry, result, unsaved_unless};
use crate::gate::qmi::{
    CHANGE_DURATION_PERMANENT, CHANGE_DURATION_POWER_CYCLE, SYS_SEL_PREF_CHANGE_DURATION_TLV,
    SYS_SEL_PREF_MODE_PREF_TLV,
};
use crate::gate::{self, GateContext, MutationKind};
use crate::log::MutationLog;
use crate::log::entry::{Entry, EntryState, Value};

/// The NAS `SetSysSelPref` message ID.
pub const SET_SYS_SEL_PREF: u16 = 0x0033;

/// The mode preference TLV of the NAS `GetSysSelPref` response.
pub const GET_SYS_SEL_PREF_MODE_PREF_TLV: u8 = 0x11;

/// Why a NAS request failed. A fixed text without modem data.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NasFailure(pub &'static str);

/// The NAS operations the executor needs.
pub trait NasPort {
    /// The current mode preference from `GetSysSelPref`, or `None` when the response has no
    /// mode preference.
    ///
    /// # Errors
    /// A [`NasFailure`] when no valid response came.
    fn read_mode_pref(&mut self) -> Result<Option<u16>, NasFailure>;

    /// Sends `SetSysSelPref` with this TLV area and waits for a success response.
    ///
    /// # Errors
    /// A [`NasFailure`] when the request was not sent or the modem did not accept it.
    fn set_sys_sel_pref(&mut self, area: &[u8]) -> Result<(), NasFailure>;
}

/// A NAS client with the QMI writer key. Only [`QmiExecutor::with_client`] makes one.
pub struct KeyedNas<T: Transport> {
    client: QmiClient<T>,
    key: &'static WriterKey,
}

impl<T: Transport> NasPort for KeyedNas<T> {
    fn read_mode_pref(&mut self) -> Result<Option<u16>, NasFailure> {
        let response = nas::get_sys_sel_pref(&mut self.client)
            .map_err(|_| NasFailure("GetSysSelPref got no valid response"))?;
        let response = response
            .ok()
            .map_err(|_| NasFailure("GetSysSelPref was refused by the modem"))?;
        let Some(value) = response.tlv(GET_SYS_SEL_PREF_MODE_PREF_TLV) else {
            return Ok(None);
        };
        let bytes: [u8; 2] = value
            .try_into()
            .map_err(|_| NasFailure("the mode preference is not two bytes"))?;
        Ok(Some(u16::from_le_bytes(bytes)))
    }

    fn set_sys_sel_pref(&mut self, area: &[u8]) -> Result<(), NasFailure> {
        let list = TlvList::parse(area).map_err(|_| NasFailure("the TLV area is malformed"))?;
        let tlvs: Vec<Tlv<'_>> = list.iter().map(|(ty, value)| Tlv { ty, value }).collect();
        let msg = MutatingMsg::new(self.key, QmiService::Nas, SET_SYS_SEL_PREF);
        let txn = self
            .client
            .send_mutating(self.key, msg, &tlvs)
            .map_err(|_| NasFailure("SetSysSelPref was not sent"))?;
        let response = self
            .client
            .wait(txn)
            .map_err(|_| NasFailure("SetSysSelPref got no valid response"))?;
        response
            .ok()
            .map(|_| ())
            .map_err(|_| NasFailure("SetSysSelPref was refused by the modem"))
    }
}

/// Sends NAS `SetSysSelPref` through the gate, and reverts it.
pub struct QmiExecutor<N: NasPort> {
    nas: N,
}

impl<T: Transport> QmiExecutor<KeyedNas<T>> {
    /// An executor over a NAS client. It takes the shared writer key of the process; `None`
    /// when the key is not available, which leaves every QMI write refused.
    pub fn with_client(client: QmiClient<T>) -> Option<Self> {
        let key = crate::system::writer_key()?;
        Some(Self {
            nas: KeyedNas { client, key },
        })
    }

    /// True when the NAS client is closed, for example after a modem restart.
    pub fn is_closed(&self) -> bool {
        self.nas.client.is_closed()
    }

    /// Puts in a new NAS client, for example after a modem restart. The writer key stays.
    pub fn reconnect(&mut self, client: QmiClient<T>) {
        self.nas.client = client;
    }
}

impl<N: NasPort> QmiExecutor<N> {
    /// An executor over any [`NasPort`]. Only a [`KeyedNas`] can change the modem, and only
    /// [`QmiExecutor::with_client`] makes one, so this is for tests with a fake modem.
    pub fn new(nas: N) -> Self {
        Self { nas }
    }

    /// The NAS port, read-only. A shared reference cannot send a request.
    pub fn nas(&self) -> &N {
        &self.nas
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
                log::info!("qmi write refused: {}", refusal.reason);
                return result(request, refusal.status, None);
            }
        };
        if approved.kind != MutationKind::Qmi || approved.target != sys_sel_pref_target() {
            // The gate allows no other QMI message, and this executor has no other sequence.
            return result(request, Status::RefusedAllowlist, None);
        }
        let Some((new_mode, duration)) = parse_request(&request.bytes) else {
            return result(request, Status::RefusedAllowlist, None);
        };
        let prior_mode = match self.nas.read_mode_pref() {
            Ok(Some(mode)) => Some(mode),
            Ok(None) | Err(_) => {
                log::warn!(
                    "qmi write: the prior mode preference is not known, the write runs anyway"
                );
                None
            }
        };
        let new = Value::Bytes(new_mode.to_le_bytes().to_vec());
        // A request that names no exact value applies to whatever mode preference is set now.
        if let Some(prior_mode) = prior_mode {
            let expected = match &request.expect_prev {
                Some(ExpectPrev::PrevBytes(bytes)) => *bytes == prior_mode.to_le_bytes(),
                Some(ExpectPrev::Absent(true)) => false,
                None | Some(ExpectPrev::Any(_) | ExpectPrev::Absent(false)) => true,
            };
            if !expected {
                return result(request, Status::RefusedPrevMismatch, None);
            }
            if prior_mode == new_mode {
                return result(
                    request,
                    Status::Written,
                    Some(&Value::Bytes(prior_mode.to_le_bytes().to_vec())),
                );
            }
        }
        // The revert sends only an allowed mode preference, so a prior value that it could not
        // send back is not saved either.
        let prior = prior_mode
            .filter(|mode| mode_is_sendable(*mode))
            .map(|mode| Value::Bytes(mode.to_le_bytes().to_vec()));
        let mut open = None;
        if let Some(prior_value) = &prior {
            let entry = Entry {
                txn: request.txn_id,
                ts: env.now_ns(),
                kind: MutationKind::Qmi,
                target: approved.target,
                prev: prior_value.clone(),
                new: Value::Bytes(logged_new(new_mode, duration)),
                state: EntryState::Pending,
            };
            match log.append(&entry) {
                Ok(()) => open = Some(entry),
                Err(err) => log::warn!(
                    "qmi write runs without a saved old value, the mutation log refused the \
                     entry: {err}"
                ),
            }
        } else if prior_mode.is_some() {
            log::info!("qmi write: the prior mode preference cannot be sent back, it is not saved");
        }
        let saved = open.is_some();
        let sent = self.nas.set_sys_sel_pref(&request.bytes);
        let after = self.nas.read_mode_pref();
        if sent.is_ok() && after == Ok(Some(new_mode)) {
            if let Some(entry) = open.as_mut() {
                close_entry(log, entry, EntryState::Verified, env);
            }
            return unsaved_unless(result(request, Status::Written, Some(&new)), saved);
        }
        if let Err(NasFailure(why)) = sent {
            log::warn!("qmi write failed: {why}");
        } else {
            log::warn!("qmi write read back another mode preference");
        }
        // A failed change is reported, not repaired: nothing is sent back. The entry stays open,
        // so Restore everything can still put the prior mode preference back.
        let answer = match after {
            Ok(Some(mode)) => {
                let now = Value::Bytes(mode.to_le_bytes().to_vec());
                result(request, Status::IoError, Some(&now))
            }
            Ok(None) | Err(_) => result(request, Status::IoError, None),
        };
        unsaved_unless(answer, saved)
    }

    /// Puts back the prior mode preference of the open mutation log entry of `txn` and
    /// `target`. It sends the prior value with the change duration that the write used (stored
    /// with the entry): a change that lasted only until the next power cycle is reverted the
    /// same way, and never makes a permanent change.
    pub fn revert(
        &mut self,
        txn: u64,
        target: &str,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> RevertOutcome {
        if target != sys_sel_pref_target() {
            return RevertOutcome::Refused("the target is not the network mode preference");
        }
        let mut entry = match open_entry(log, txn, target, MutationKind::Qmi) {
            Ok(entry) => entry,
            Err(outcome) => return outcome,
        };
        let Some(prior_mode) = mode_of(&entry.prev) else {
            return RevertOutcome::Refused("the prior value is not a mode preference");
        };
        if !mode_is_sendable(prior_mode) {
            return RevertOutcome::Refused("the prior mode preference is not allowed");
        }
        if self.nas.read_mode_pref() == Ok(Some(prior_mode)) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            return RevertOutcome::AlreadyPrior { recorded };
        }
        let area = encode_area(prior_mode, logged_duration(&entry.new));
        if let Err(NasFailure(why)) = self.nas.set_sys_sel_pref(&area) {
            log::warn!("qmi revert failed: {why}");
        }
        if self.nas.read_mode_pref() == Ok(Some(prior_mode)) {
            let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
            RevertOutcome::Reverted { recorded }
        } else {
            RevertOutcome::Failed("the prior mode preference is not in place")
        }
    }
}

/// The mutation log target of `SetSysSelPref`, in the form the gate makes.
pub fn sys_sel_pref_target() -> String {
    format!(
        "qmi:{}:{:#06x}",
        QmiService::Nas.id(),
        u32::from(SET_SYS_SEL_PREF)
    )
}

/// The mode preference and the change duration of a request TLV area that the gate approved.
fn parse_request(area: &[u8]) -> Option<(u16, u8)> {
    let list = TlvList::parse(area).ok()?;
    let mode: [u8; 2] = list.get(SYS_SEL_PREF_MODE_PREF_TLV)?.try_into().ok()?;
    let [duration] = list.get(SYS_SEL_PREF_CHANGE_DURATION_TLV)? else {
        return None;
    };
    Some((u16::from_le_bytes(mode), *duration))
}

/// The TLV area of a `SetSysSelPref` with this mode preference and change duration.
fn encode_area(mode: u16, duration: u8) -> Vec<u8> {
    let [lo, hi] = mode.to_le_bytes();
    vec![
        SYS_SEL_PREF_MODE_PREF_TLV,
        2,
        0,
        lo,
        hi,
        SYS_SEL_PREF_CHANGE_DURATION_TLV,
        1,
        0,
        duration,
    ]
}

/// The `new` value of a log entry: the mode preference, and the duration byte for a change that
/// lasts only until the next power cycle.
fn logged_new(mode: u16, duration: u8) -> Vec<u8> {
    let mut bytes = mode.to_le_bytes().to_vec();
    if duration == CHANGE_DURATION_POWER_CYCLE {
        bytes.push(CHANGE_DURATION_POWER_CYCLE);
    }
    bytes
}

/// The change duration that a revert uses for the entry value `new`: the stored one, or
/// permanent for an entry without one.
fn logged_duration(new: &Value) -> u8 {
    match new {
        Value::Bytes(bytes)
            if bytes.len() == 3 && bytes.get(2) == Some(&CHANGE_DURATION_POWER_CYCLE) =>
        {
            CHANGE_DURATION_POWER_CYCLE
        }
        _ => CHANGE_DURATION_PERMANENT,
    }
}

/// The mode preference of a log value: exactly two bytes (the prior value of an entry).
fn mode_of(value: &Value) -> Option<u16> {
    match value {
        Value::Bytes(bytes) => {
            let bytes: [u8; 2] = bytes.as_slice().try_into().ok()?;
            Some(u16::from_le_bytes(bytes))
        }
        Value::Absent => None,
    }
}

/// True when the gate rule would allow this mode preference in a request, so a revert never
/// sends a value that the gate refuses.
fn mode_is_sendable(mode: u16) -> bool {
    crate::gate::qmi::check_tlvs(QmiService::Nas, "SetSysSelPref", &encode_area(mode, 1)).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_area_round_trips_through_the_gate_rule() {
        let area = encode_area(0x0018, CHANGE_DURATION_PERMANENT);
        assert_eq!(parse_request(&area), Some((0x0018, 1)));
        assert!(mode_is_sendable(0x0018));
        // A known bit alone is a valid mode. An empty mode and an unknown bit are never sent, also
        // by a revert.
        assert!(mode_is_sendable(0x0001));
        assert!(!mode_is_sendable(0));
        assert!(!mode_is_sendable(0x8000));
    }

    #[test]
    fn the_target_matches_the_gate_form() {
        assert_eq!(
            sys_sel_pref_target(),
            format!("qmi:{}:0x0033", QmiService::Nas.id())
        );
    }

    #[test]
    fn a_log_value_is_a_mode_only_with_two_bytes() {
        assert_eq!(mode_of(&Value::Bytes(vec![0x18, 0])), Some(0x0018));
        assert_eq!(mode_of(&Value::Bytes(vec![0x18])), None);
        assert_eq!(mode_of(&Value::Absent), None);
    }

    #[test]
    fn the_stored_duration_decides_how_the_revert_sends_the_prior_value() {
        assert_eq!(
            logged_new(0x0018, CHANGE_DURATION_PERMANENT),
            vec![0x18, 0x00]
        );
        assert_eq!(
            logged_new(0x0018, CHANGE_DURATION_POWER_CYCLE),
            vec![0x18, 0x00, 0x00]
        );
        let permanent = Value::Bytes(logged_new(0x0018, CHANGE_DURATION_PERMANENT));
        let power_cycle = Value::Bytes(logged_new(0x0018, CHANGE_DURATION_POWER_CYCLE));
        assert_eq!(logged_duration(&permanent), CHANGE_DURATION_PERMANENT);
        assert_eq!(logged_duration(&power_cycle), CHANGE_DURATION_POWER_CYCLE);
        // An entry from before the duration was stored, and a damaged value, count as permanent.
        assert_eq!(
            logged_duration(&Value::Bytes(vec![0x18, 0x00, 0x07])),
            CHANGE_DURATION_PERMANENT
        );
        assert_eq!(logged_duration(&Value::Absent), CHANGE_DURATION_PERMANENT);
    }
}
