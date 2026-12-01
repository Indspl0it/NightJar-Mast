//! Wiring of the stock snapshot frames and of the note that each bridge write leaves.
//!
//! The snapshot record lives in `stock/` in the state folder ([`nj_restore::stock`]). The bridge
//! owns it; the app supplies the values that only the app can read:
//!
//! - `SnapshotBegin` merges the framework items of the app, and the journal priors, into the
//!   global section or into the section of one SIM, and answers with `SnapshotStatus`. The SIM
//!   key comes from the SIM serial number that the app sends. The bridge makes the key at once and
//!   keeps only the key. This build has no UIM read of its own, so a SIM scope without the serial
//!   number saves nothing and the answer lists its items as not saved.
//! - `SnapshotRecord` stores the value of one setting before the app changes it. When the value
//!   cannot be saved, the answer is still OK and carries the code `old_value_not_saved`: the
//!   change goes ahead and the app reports that the old value was not saved.
//! - `SnapshotStatusRequest` reads the state. It never starts a snapshot.
//! - [`note_write`] runs after each guarded write. It stores the SIM key and the modem firmware
//!   build of the change next to the log line, so that the restore never puts the value of one SIM
//!   on another SIM, and never puts an old byte value on a new modem firmware.
//!
//! A failed or partial snapshot never holds or refuses a change that the user asked for: every
//! answer has status OK, the items that were not saved are listed as unknown with the reason
//! `old_value_not_saved`, and the journal prior covers what it can.

use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

use nj_proto::v1::write_request::Target;
use nj_proto::v1::write_result::Status as WriteStatus;
use nj_proto::v1::{
    ExtAck, ExtStatus, SnapshotBegin, SnapshotItem, SnapshotRecord, SnapshotStatus, WriteRequest,
    WriteResult, snapshot_begin, snapshot_item, snapshot_status,
};
use nj_restore::stock::model::{Origin, State};
use nj_restore::stock::service::{self, Begin, Env, Record, Scope, Status, StatusState};

use super::Registry;
use super::wiring_writer::Writer;
use crate::uninstall::MODULE_DIR;

/// The message version of the snapshot answers.
const VERSION: u32 = 1;

/// The most framework items that one `SnapshotBegin` saves. The items after that are listed as
/// not saved, so the snapshot stays bounded.
const MAX_FRAMEWORK_ITEMS: usize = 512;

/// The code and reason of an old value that was not saved.
const NOT_SAVED: &str = "old_value_not_saved";

/// The snapshot adds no registry entry. See the module comment.
pub(crate) fn register(_registry: &mut Registry) {}

fn unix_ms_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
}

/// True when an earlier NightJar uninstall left its module removal marker, so the phone may hold
/// changes of that install although no state folder is left.
fn earlier_install_signs() -> bool {
    Path::new(MODULE_DIR).join("remove").exists()
}

/// The state of one item of the app, or `None` for a state that is not valid.
fn state_of(item: &SnapshotItem) -> Option<State> {
    match snapshot_item::State::try_from(item.state).ok()? {
        snapshot_item::State::Value => Some(State::Value(item.value.clone())),
        snapshot_item::State::Absent => Some(State::Absent),
        snapshot_item::State::Unknown => Some(State::Unknown(item.reason.clone())),
        snapshot_item::State::Unspecified => None,
    }
}

/// The unknown item of a key that was not saved.
fn not_saved_item(key: &str) -> SnapshotItem {
    SnapshotItem {
        key: key.to_owned(),
        state: snapshot_item::State::Unknown as i32,
        reason: NOT_SAVED.to_owned(),
        ..SnapshotItem::default()
    }
}

/// The answer when nothing could be saved: status OK, a partial snapshot, and every key listed as
/// not saved. The change of the app goes ahead.
fn not_saved_status(request_id: u64, keys: &[String]) -> SnapshotStatus {
    SnapshotStatus {
        request_id,
        version: VERSION,
        status: ExtStatus::Ok as i32,
        error_code: NOT_SAVED.to_owned(),
        state: snapshot_status::State::SealedPartial as i32,
        unknown_items: keys.iter().map(|key| not_saved_item(key)).collect(),
        ..SnapshotStatus::default()
    }
}

fn to_message(request_id: u64, status: &Status) -> SnapshotStatus {
    let state = match status.state {
        StatusState::None => snapshot_status::State::None,
        StatusState::Sealed => snapshot_status::State::Sealed,
        StatusState::SealedPartial => snapshot_status::State::SealedPartial,
        StatusState::Damaged => snapshot_status::State::Damaged,
        StatusState::NewerSchema => snapshot_status::State::NewerSchema,
    };
    let origin = match status.origin {
        None => snapshot_status::Origin::Unspecified,
        Some(Origin::Fresh) => snapshot_status::Origin::Fresh,
        Some(Origin::CarriedOver) => snapshot_status::Origin::CarriedOver,
        Some(Origin::AfterEarlierInstall) => snapshot_status::Origin::AfterEarlierInstall,
        Some(Origin::Upgraded) => snapshot_status::Origin::Upgraded,
    };
    SnapshotStatus {
        request_id,
        version: VERSION,
        status: ExtStatus::Ok as i32,
        error_code: String::new(),
        state: state as i32,
        origin: origin as i32,
        generation: status.generation,
        unknown_items: status
            .unknown
            .iter()
            .map(|(_, key, reason)| SnapshotItem {
                key: key.clone(),
                state: snapshot_item::State::Unknown as i32,
                reason: reason.clone(),
                ..SnapshotItem::default()
            })
            .collect(),
        sim_key_prefixes: status.sim_prefixes.clone(),
        open_journal_entries: status.open_journal_entries,
    }
}

/// Serves `SnapshotBegin`. It never refuses: what cannot be saved is listed as not saved.
pub(crate) fn begin(
    state_dir: &Path,
    writer: &dyn Writer,
    request: &SnapshotBegin,
) -> SnapshotStatus {
    let id = request.request_id;
    let all_keys: Vec<String> = request
        .framework_items
        .iter()
        .map(|item| item.key.clone())
        .collect();
    let mut items = Vec::with_capacity(request.framework_items.len().min(MAX_FRAMEWORK_ITEMS));
    let mut dropped: Vec<String> = Vec::new();
    for item in &request.framework_items {
        match state_of(item) {
            Some(state) if !item.key.is_empty() && items.len() < MAX_FRAMEWORK_ITEMS => {
                items.push((item.key.clone(), state));
            }
            _ => dropped.push(item.key.clone()),
        }
    }
    let scope = match snapshot_begin::Scope::try_from(request.scope).unwrap_or_default() {
        snapshot_begin::Scope::Global => Scope::Global,
        snapshot_begin::Scope::Sim => match u32::try_from(request.sim_slot) {
            Ok(slot) => Scope::Sim { slot },
            Err(_) => return not_saved_status(id, &all_keys),
        },
        snapshot_begin::Scope::Unspecified => return not_saved_status(id, &all_keys),
    };
    // Targets that the framework revert store holds count as changed already.
    let extra: Vec<String> = super::wiring_framework::load(state_dir).into_keys().collect();
    let build = writer.modem_build();
    let env = Env {
        now_ms: unix_ms_now(),
        device_model: "",
        earlier_install_signs: earlier_install_signs(),
        modem_build: build.as_deref(),
    };
    let digits = (!request.sim_serial_digits.is_empty())
        .then_some(request.sim_serial_digits.as_slice());
    let input = Begin {
        scope,
        framework_items: &items,
        serial_digits: digits,
        extra_touched: &extra,
    };
    match service::begin(state_dir, &env, &input) {
        Ok(status) => {
            let mut message = to_message(id, &status);
            if !dropped.is_empty() {
                message
                    .unknown_items
                    .extend(dropped.iter().map(|key| not_saved_item(key)));
                message.state = snapshot_status::State::SealedPartial as i32;
                message.error_code = NOT_SAVED.to_owned();
            }
            message
        }
        Err(err) => {
            log::warn!("snapshot: nothing saved: {err}");
            not_saved_status(id, &all_keys)
        }
    }
}

/// Serves `SnapshotRecord`. It never refuses: when the value cannot be saved, the answer is still
/// OK and carries the code `old_value_not_saved`, so the change goes ahead.
pub(crate) fn record(state_dir: &Path, request: &SnapshotRecord) -> ExtAck {
    let ack = |code: &str| ExtAck {
        request_id: request.request_id,
        version: VERSION,
        status: ExtStatus::Ok as i32,
        error_code: code.to_owned(),
    };
    let Some(item) = request.item.as_ref() else {
        return ack(NOT_SAVED);
    };
    let Some(state) = state_of(item) else {
        return ack(NOT_SAVED);
    };
    // A negative slot means a setting that is not tied to a SIM.
    let sim_slot = u32::try_from(request.sim_slot).ok();
    let env = Env {
        now_ms: unix_ms_now(),
        device_model: "",
        earlier_install_signs: earlier_install_signs(),
        modem_build: None,
    };
    let input = Record {
        key: &item.key,
        state: &state,
        sim_slot,
    };
    match service::record(state_dir, &env, &input) {
        Ok(()) => ack(""),
        Err(err) => {
            log::warn!("snapshot: the old value of {} was not saved: {err}", item.key);
            ack(NOT_SAVED)
        }
    }
}

/// Serves `SnapshotStatusRequest`.
pub(crate) fn status(state_dir: &Path, request_id: u64) -> SnapshotStatus {
    to_message(request_id, &service::status(state_dir))
}

/// Stores the note of a guarded write that just ran: the SIM key and the firmware build of the
/// change. It runs for each write that may have left a log line. A failure is logged and never
/// changes the write result.
pub(crate) fn note_write(
    state_dir: &Path,
    writer: &dyn Writer,
    request: &WriteRequest,
    result: &WriteResult,
) {
    let wrote = matches!(
        WriteStatus::try_from(result.status),
        Ok(WriteStatus::Written | WriteStatus::IoError)
    );
    if !wrote || request.txn_id == 0 {
        return;
    }
    // Only a modem file or a modem message is tied to the firmware build.
    let modem = matches!(
        request.target,
        Some(Target::EfsPath(_) | Target::QmiMsg(_))
    );
    let build = if modem { writer.modem_build() } else { None };
    let env = Env {
        now_ms: unix_ms_now(),
        device_model: "",
        earlier_install_signs: false,
        modem_build: build.as_deref(),
    };
    service::note_write(state_dir, &env, request.txn_id);
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "nj-bridge-snapshot-{tag}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::create_dir_all(&dir);
        dir
    }

    struct NoWriter;

    impl Writer for NoWriter {
        fn write(
            &self,
            request: &WriteRequest,
            _call: &super::super::wiring_writer::WriteCall<'_>,
        ) -> WriteResult {
            WriteResult {
                txn_id: request.txn_id,
                ..WriteResult::default()
            }
        }

        fn revert(
            &self,
            _txn: u64,
            _target: &str,
            _call: &super::super::wiring_writer::WriteCall<'_>,
        ) -> nj_writer::efs2::RevertOutcome {
            nj_writer::efs2::RevertOutcome::NotOpen
        }
    }

    fn item(key: &str, state: snapshot_item::State, value: &str) -> SnapshotItem {
        SnapshotItem {
            key: key.to_owned(),
            state: state as i32,
            value: value.to_owned(),
            ..SnapshotItem::default()
        }
    }

    fn begin_request(scope: snapshot_begin::Scope, slot: i32, items: Vec<SnapshotItem>) -> SnapshotBegin {
        SnapshotBegin {
            request_id: 5,
            version: VERSION,
            scope: scope as i32,
            sim_slot: slot,
            framework_items: items,
            sim_serial_digits: Vec::new(),
        }
    }

    #[test]
    fn a_global_begin_is_answered_with_the_sealed_state() {
        let dir = temp_dir("global");
        let request = begin_request(
            snapshot_begin::Scope::Global,
            0,
            vec![item("airplane", snapshot_item::State::Value, "0")],
        );
        let answer = begin(&dir, &NoWriter, &request);
        assert_eq!(answer.request_id, 5);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.state(), snapshot_status::State::Sealed);
        assert_eq!(answer.origin(), snapshot_status::Origin::Fresh);
        assert_eq!(answer.generation, 1);
    }

    #[test]
    fn a_partial_begin_lists_the_unknown_items() {
        let dir = temp_dir("partial");
        let mut unknown = item("oplus_sa_mode", snapshot_item::State::Unknown, "");
        unknown.reason = "timeout".to_owned();
        let request = begin_request(snapshot_begin::Scope::Global, 0, vec![unknown]);
        let answer = begin(&dir, &NoWriter, &request);
        assert_eq!(answer.state(), snapshot_status::State::SealedPartial);
        assert_eq!(answer.unknown_items.len(), 1);
        assert_eq!(answer.unknown_items.first().map(|i| i.reason.as_str()), Some("timeout"));
    }

    #[test]
    fn what_cannot_be_saved_is_listed_as_not_saved_and_never_refused() {
        let dir = temp_dir("bad");
        // A bad item is listed as not saved; the good item is saved.
        let mixed = begin_request(
            snapshot_begin::Scope::Global,
            0,
            vec![
                item("x", snapshot_item::State::Unspecified, ""),
                item("airplane", snapshot_item::State::Value, "0"),
            ],
        );
        let answer = begin(&dir, &NoWriter, &mixed);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.error_code, "old_value_not_saved");
        assert_eq!(answer.state(), snapshot_status::State::SealedPartial);
        assert_eq!(answer.unknown_items.len(), 1);
        assert_eq!(answer.unknown_items.first().map(|i| i.key.as_str()), Some("x"));
        // A bad slot, and a SIM scope without a serial number, save nothing and still answer OK.
        let slot = begin_request(
            snapshot_begin::Scope::Sim,
            -1,
            vec![item("nettype:user", snapshot_item::State::Value, "00ff")],
        );
        let answer = begin(&dir, &NoWriter, &slot);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.error_code, "old_value_not_saved");
        assert_eq!(answer.unknown_items.len(), 1);
        let no_serial = begin_request(
            snapshot_begin::Scope::Sim,
            0,
            vec![item("nettype:user", snapshot_item::State::Value, "00ff")],
        );
        let answer = begin(&dir, &NoWriter, &no_serial);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.error_code, "old_value_not_saved");
        assert_eq!(
            answer.unknown_items.first().map(|i| i.reason.as_str()),
            Some("old_value_not_saved")
        );
    }

    #[test]
    fn items_over_the_bound_are_listed_as_not_saved() {
        let dir = temp_dir("many");
        let items = (0..(MAX_FRAMEWORK_ITEMS + 3))
            .map(|n| item(&format!("setting:global:k{n}"), snapshot_item::State::Value, "1"))
            .collect();
        let answer = begin(&dir, &NoWriter, &begin_request(snapshot_begin::Scope::Global, -1, items));
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.unknown_items.len(), 3);
        assert_eq!(answer.state(), snapshot_status::State::SealedPartial);
    }

    #[test]
    fn a_sim_begin_with_a_serial_answers_one_key_prefix() {
        let dir = temp_dir("sim");
        let mut request = begin_request(
            snapshot_begin::Scope::Sim,
            1,
            vec![item("nettype:user", snapshot_item::State::Value, "00ff")],
        );
        request.sim_serial_digits = b"8900101000000000001".to_vec();
        let answer = begin(&dir, &NoWriter, &request);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.sim_key_prefixes.len(), 1);
        assert_eq!(answer.sim_key_prefixes.first().map(String::len), Some(4));
    }

    #[test]
    fn record_stores_a_value_and_reports_one_that_was_not_saved() {
        let dir = temp_dir("record");
        let good = SnapshotRecord {
            request_id: 6,
            version: VERSION,
            txn_id: 9,
            item: Some(item("airplane", snapshot_item::State::Value, "0")),
            sim_slot: -1,
        };
        assert_eq!(record(&dir, &good).status(), ExtStatus::Ok);
        let unknown = SnapshotRecord {
            item: Some(item("airplane", snapshot_item::State::Unknown, "")),
            ..good.clone()
        };
        // Nothing is refused: the answer is OK and says that the old value was not saved.
        let answer = record(&dir, &unknown);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.error_code, "old_value_not_saved");
        let sim = SnapshotRecord {
            sim_slot: 1,
            ..good
        };
        let answer = record(&dir, &sim);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.error_code, "old_value_not_saved");
    }

    #[test]
    fn package_and_setting_items_are_stored_in_the_global_scope() {
        let dir = temp_dir("profile-items");
        let request = begin_request(
            snapshot_begin::Scope::Global,
            -1,
            vec![
                item("package:com.oplus.athena", snapshot_item::State::Value, "enabled"),
                item("setting:global:airplane_mode_on", snapshot_item::State::Value, "0"),
                item("setting:secure:location_mode", snapshot_item::State::Absent, ""),
            ],
        );
        let answer = begin(&dir, &NoWriter, &request);
        assert_eq!(answer.status(), ExtStatus::Ok);
        assert_eq!(answer.state(), snapshot_status::State::Sealed);
        assert!(answer.unknown_items.is_empty());
        // A later record of the same key never replaces the first value.
        let again = SnapshotRecord {
            request_id: 8,
            version: VERSION,
            txn_id: 3,
            item: Some(item("package:com.oplus.athena", snapshot_item::State::Value, "disabled")),
            sim_slot: -1,
        };
        assert_eq!(record(&dir, &again).status(), ExtStatus::Ok);
        let stored = nj_restore::stock::store::Store::new(&dir).load();
        let nj_restore::stock::store::Loaded::Snapshot(snapshot) = stored else {
            panic!("the snapshot must load");
        };
        let found = snapshot.find("package:com.oplus.athena", None, None);
        assert_eq!(
            found.map(|i| i.state.clone()),
            Some(State::Value("enabled".to_owned()))
        );
    }

    #[test]
    fn status_never_starts_a_snapshot() {
        let dir = temp_dir("status");
        let answer = status(&dir, 7);
        assert_eq!(answer.state(), snapshot_status::State::None);
        assert!(!dir.join("stock").exists());
    }
}
