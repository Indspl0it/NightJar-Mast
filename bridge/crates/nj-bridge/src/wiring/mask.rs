//! Wiring of the DIAG log mask: the profile mask sets and the choice of the mask set.
//!
//! The mask is the cfg file of the `diag_mdlog` session. The DIAG router owns the masks of that
//! session: it applies the cfg file when the logger starts, and `diag_mdlog -k` removes them when
//! the logger closes. The modem answers a mask command over raw QRTR with status 0x13, so the
//! bridge sends no mask command, keeps no copy of the original masks and checks no mask against
//! the modem. There is nothing to restore, to recover or to apply again.
//!
//! * The mask sets come from the active profile (`minimal`, `standard`, `research`): SSID ranges
//!   with a level mask, single SSIDs and DIAG log code ranges. [`diag_mask_set`] turns a set
//!   into DIAG mask commands, with caps, and checks the result with the DIAG mask loader, which
//!   checks every command against the outbound allow-list again. The mdlog transport writes the
//!   commands to the cfg file. A set with a base mask is refused: the bridge has no source for
//!   base masks. A custom mask of the app is refused.
//! * The app chooses a set with a mask command or with the mask set of `Subscribe`. The choice
//!   ([`Choice`]) is a value, and a changed choice ends the logger session
//!   ([`nj_mdlog::MdlogConfig::restart`]): the reader then opens a new session, which writes the
//!   cfg file of the chosen set. The restore command goes back to the set that the profile
//!   selects. A choice made while no session runs takes effect at the next open.
//! * A modem restart ends the session in the same way: the new modem starts with no mask, and
//!   the new session applies the cfg file again. The watcher thread waits on the modem restart
//!   notice and on nothing else.

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::sync::{Arc, LazyLock};

use log::{info, warn};
use nj_core::{BridgeError, Wait};
use nj_diag::mask::command::{
    LogMask, MaskCommand, MsgRangeMask, MtraceClient, MtraceTable, bytes_for_bits,
};
use nj_diag::mask::{MaskError, MaskSet as DiagMaskSet, MaskSetName};
use nj_mdlog::RestartCause;
use nj_profile::model::{MaskSet as ProfileMaskSet, MaskSets};
use nj_proto::v1::{Command, CommandResult, MaskPayload, MaskSet, command, command_result};
use nj_remoteproc::ModemWatch;
use prost::Message;

use crate::runtime::ShutdownHandle;
use super::wiring_profile::PROFILE;
use super::wiring_remoteproc::RestartGate;
use super::{Registry, SinkContext};

/// Registers the start step: the watcher of modem restarts.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_start("mask", start);
}

/// Largest `MaskPayload`. Custom masks are refused, so the payload holds only small fields.
pub(crate) const MAX_MASK_PAYLOAD_BYTES: usize = 64;

/// Most SSID entries (ranges and single SSIDs) in one profile mask set.
pub(crate) const MAX_SSID_ENTRIES: usize = 512;

/// Most SSIDs in one profile mask set, all entries together.
pub(crate) const MAX_SSIDS: usize = 4096;

/// Most log code ranges in one profile mask set.
pub(crate) const MAX_LOG_RANGES: usize = 1024;

/// Most log codes in one profile mask set, all ranges together.
pub(crate) const MAX_LOG_CODES: usize = 8192;

/// Most SSIDs in one message mask command, so that each command stays small.
pub(crate) const SSIDS_PER_COMMAND: usize = 256;

/// Number of log items of one equipment ID (the low 12 bits of a log code).
const LOG_ITEMS_PER_EQUIP: u16 = 0x1000;

// ---------------------------------------------------------------------------------------------
// Profile mask sets.

/// Why a profile mask set cannot be used.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub(crate) enum MaskSetError {
    /// The active profile has no mask sets.
    #[error("the active profile has no mask sets")]
    NoMaskSets,
    /// The set names a base mask, which the bridge cannot load.
    #[error("the mask set has a base mask, which the bridge cannot load")]
    BaseNotAvailable,
    /// The set is larger than a cap.
    #[error("the mask set is larger than the cap of {limit} {what}")]
    TooLarge {
        /// What is counted.
        what: &'static str,
        /// The cap.
        limit: usize,
    },
    /// The set holds a range whose first value is after its last value.
    #[error("the mask set holds a reversed range")]
    ReversedRange,
    /// The set holds nothing to apply.
    #[error("the mask set is empty")]
    Empty,
    /// The DIAG mask loader refused the commands.
    #[error("the DIAG mask loader refused the set")]
    Refused,
}

impl MaskSetError {
    /// The error code of the answer.
    fn code(self) -> &'static str {
        match self {
            Self::NoMaskSets => "no_mask_sets",
            Self::BaseNotAvailable => "base_mask_not_available",
            Self::TooLarge { .. } => "mask_set_too_large",
            Self::ReversedRange => "mask_set_invalid",
            Self::Empty => "mask_set_empty",
            Self::Refused => "mask_set_refused",
        }
    }
}

/// The number of values in the inclusive range `first..=last`, or `None` when it is reversed.
fn range_len(first: u16, last: u16) -> Option<usize> {
    let span = last.checked_sub(first)?;
    usize::from(span).checked_add(1)
}

/// Turns the profile mask set `set` into the DIAG mask set `name`.
///
/// * Each SSID range and each single SSID becomes message mask commands of at most
///   [`SSIDS_PER_COMMAND`] SSIDs, each SSID with the level mask of its entry.
/// * Log codes are grouped by equipment ID (code >> 12). Each equipment ID becomes one log mask
///   command whose item count reaches its highest item; the listed items are on, the other items
///   up to that count are off.
/// * The commands are framed and checked by the DIAG mask loader, which applies the outbound
///   allow-list. A command that the loader skips makes the whole set refused.
///
/// # Errors
/// See [`MaskSetError`]. Nothing is sent in any case.
pub(crate) fn diag_mask_set(
    name: MaskSetName,
    set: &ProfileMaskSet,
) -> Result<DiagMaskSet, MaskSetError> {
    if set.base.is_some() {
        return Err(MaskSetError::BaseNotAvailable);
    }
    let mut ssid_entries: Vec<(u16, u16, u32)> = set
        .ssid_ranges
        .iter()
        .map(|range| (range.first, range.last, range.level_mask))
        .collect();
    ssid_entries.extend(
        set.ssids
            .iter()
            .map(|one| (one.ssid, one.ssid, one.level_mask)),
    );
    if ssid_entries.len() > MAX_SSID_ENTRIES {
        return Err(MaskSetError::TooLarge {
            what: "SSID entries",
            limit: MAX_SSID_ENTRIES,
        });
    }
    let mut ssids = 0usize;
    for (first, last, _) in &ssid_entries {
        let len = range_len(*first, *last).ok_or(MaskSetError::ReversedRange)?;
        ssids = ssids.saturating_add(len);
    }
    if ssids > MAX_SSIDS {
        return Err(MaskSetError::TooLarge {
            what: "SSIDs",
            limit: MAX_SSIDS,
        });
    }
    if set.log_codes.len() > MAX_LOG_RANGES {
        return Err(MaskSetError::TooLarge {
            what: "log code ranges",
            limit: MAX_LOG_RANGES,
        });
    }
    let mut codes = 0usize;
    for range in &set.log_codes {
        let len = range_len(range.first, range.last).ok_or(MaskSetError::ReversedRange)?;
        codes = codes.saturating_add(len);
    }
    if codes > MAX_LOG_CODES {
        return Err(MaskSetError::TooLarge {
            what: "log codes",
            limit: MAX_LOG_CODES,
        });
    }

    let mut commands = Vec::new();
    for (first, last, level_mask) in ssid_entries {
        message_commands(first, last, level_mask, &mut commands)?;
    }
    log_commands(set, &mut commands)?;
    mtrace_command(set, &mut commands)?;
    if commands.is_empty() {
        return Err(MaskSetError::Empty);
    }
    let mut stream = Vec::new();
    for command in &commands {
        nj_hdlc::encode_into(&command.encode(), &mut stream);
    }
    let loaded = DiagMaskSet::from_mask_file(name, &stream).map_err(|err| match err {
        MaskError::EmptySet { .. } => MaskSetError::Empty,
        MaskError::FileTooLong { .. } | MaskError::TooManyFrames { .. } => MaskSetError::TooLarge {
            what: "mask file bytes or frames",
            limit: nj_diag::mask::file::MAX_MASK_FILE_FRAMES,
        },
        _ => MaskSetError::Refused,
    })?;
    let skipped = loaded.skipped_read_only() > 0 || loaded.skipped_not_allowed() > 0;
    if skipped || loaded.entries().len() != commands.len() {
        return Err(MaskSetError::Refused);
    }
    Ok(loaded)
}

/// Adds the Mtrace client table command when `set` has a table. The entries keep the order of
/// the profile, which is the order of the stock table of the phone: the modem refused a table
/// with fewer entries than its stock table.
fn mtrace_command(set: &ProfileMaskSet, out: &mut Vec<MaskCommand>) -> Result<(), MaskSetError> {
    if set.mtrace_clients.is_empty() {
        return Ok(());
    }
    let entries = set
        .mtrace_clients
        .iter()
        .map(|e| MtraceClient {
            client: e.client,
            level_mask: e.level_mask,
        })
        .collect();
    let table = MtraceTable::new(entries).map_err(|_| MaskSetError::Refused)?;
    out.push(MaskCommand::MtraceClients(table));
    Ok(())
}

/// Adds the message mask commands of the SSID range `first..=last`, in pieces of at most
/// [`SSIDS_PER_COMMAND`] SSIDs.
fn message_commands(
    first: u16,
    last: u16,
    level_mask: u32,
    out: &mut Vec<MaskCommand>,
) -> Result<(), MaskSetError> {
    let mut start = first;
    loop {
        let left = range_len(start, last).ok_or(MaskSetError::ReversedRange)?;
        let take = left.min(SSIDS_PER_COMMAND);
        let step = u16::try_from(take.saturating_sub(1)).map_err(|_| MaskSetError::Refused)?;
        let end = start.checked_add(step).ok_or(MaskSetError::ReversedRange)?;
        let range = MsgRangeMask::new(start, end, vec![level_mask; take])
            .map_err(|_| MaskSetError::Refused)?;
        out.push(MaskCommand::MsgSetRange(range));
        if end >= last {
            return Ok(());
        }
        start = end.checked_add(1).ok_or(MaskSetError::ReversedRange)?;
    }
}

/// Adds one log mask command for each equipment ID that the log code ranges of `set` touch.
fn log_commands(set: &ProfileMaskSet, out: &mut Vec<MaskCommand>) -> Result<(), MaskSetError> {
    let mut by_equip: BTreeMap<u16, Vec<u16>> = BTreeMap::new();
    for range in &set.log_codes {
        let mut code = range.first;
        loop {
            let equip = code.checked_div(LOG_ITEMS_PER_EQUIP).unwrap_or(0);
            let item = code.checked_rem(LOG_ITEMS_PER_EQUIP).unwrap_or(0);
            by_equip.entry(equip).or_default().push(item);
            if code >= range.last {
                break;
            }
            code = code.checked_add(1).ok_or(MaskSetError::ReversedRange)?;
        }
    }
    for (equip, items) in by_equip {
        let Some(highest) = items.iter().copied().max() else {
            continue;
        };
        let num_items = u32::from(highest).saturating_add(1);
        let mut mask = vec![0u8; bytes_for_bits(num_items)];
        for item in items {
            let byte = usize::from(item.checked_div(8).unwrap_or(0));
            let bit = item.checked_rem(8).unwrap_or(0);
            let slot = mask.get_mut(byte).ok_or(MaskSetError::Refused)?;
            *slot |= 1u8.checked_shl(u32::from(bit)).unwrap_or(0);
        }
        let log =
            LogMask::new(u32::from(equip), num_items, mask).map_err(|_| MaskSetError::Refused)?;
        out.push(MaskCommand::LogSet(log));
    }
    Ok(())
}

/// The profile set for an app mask set name. `MASK_SET_CUSTOM` and unknown values are refused.
fn profile_set(
    sets: Option<&MaskSets>,
    wanted: MaskSet,
) -> Result<(MaskSetName, ProfileMaskSet), &'static str> {
    let sets = sets.ok_or(MaskSetError::NoMaskSets.code())?;
    match wanted {
        MaskSet::Minimal => Ok((MaskSetName::Minimal, sets.minimal.clone())),
        MaskSet::Standard => Ok((MaskSetName::Standard, sets.standard.clone())),
        MaskSet::Research => Ok((MaskSetName::Research, sets.research.clone())),
        MaskSet::Custom => Err("custom_mask_not_supported"),
        MaskSet::Unspecified => Err("mask_set_invalid"),
    }
}

// ---------------------------------------------------------------------------------------------
// The choice of the mask set.

/// The mask set that the app chose, and the counter that ends the logger session.
pub(crate) struct Choice {
    /// 0 = the set that the profile selects, 1 = minimal, 2 = standard, 3 = research.
    wanted: AtomicU8,
    /// Shared with the mdlog transport ([`nj_mdlog::MdlogConfig::restart`]).
    restart: Arc<AtomicU64>,
    /// The [`RestartCause`] code of the last request. Shared with the mdlog transport, which
    /// names the cause in its log.
    restart_cause: Arc<AtomicU8>,
}

const CODE_PROFILE: u8 = 0;

fn code_of(set: Option<MaskSetName>) -> u8 {
    match set {
        None => CODE_PROFILE,
        Some(MaskSetName::Minimal) => 1,
        Some(MaskSetName::Standard) => 2,
        Some(MaskSetName::Research) => 3,
    }
}

fn set_of(code: u8) -> Option<MaskSetName> {
    match code {
        1 => Some(MaskSetName::Minimal),
        2 => Some(MaskSetName::Standard),
        3 => Some(MaskSetName::Research),
        _ => None,
    }
}

impl Choice {
    fn new() -> Self {
        Self {
            wanted: AtomicU8::new(CODE_PROFILE),
            restart: Arc::new(AtomicU64::new(0)),
            restart_cause: Arc::new(AtomicU8::new(0)),
        }
    }

    /// The set that the app chose. `None` means the set that the profile selects.
    fn wanted(&self) -> Option<MaskSetName> {
        set_of(self.wanted.load(Ordering::Acquire))
    }

    /// Asks every mdlog session to end and open again. The counter changes first, then the hub
    /// wakes a reader that waits for an event.
    fn restart(&self, cause: RestartCause) {
        // The cause first: a reader that sees the new counter value then reads this cause.
        self.restart_cause.store(cause.code(), Ordering::Release);
        self.restart.fetch_add(1, Ordering::AcqRel);
        crate::uevents::mdlog_hub().notify();
        // A reader whose open or first read ended waits on the daemon change hub.
        crate::uevents::notify_daemon_change();
    }

    /// Stores `set` as the choice. Returns true when the set that the logger uses changes, and
    /// the session was asked to open again. The profile set is `standard`, so choosing
    /// `standard` first changes nothing.
    fn choose(&self, set: Option<MaskSetName>) -> bool {
        let code = code_of(set);
        let before = set_of(self.wanted.swap(code, Ordering::AcqRel));
        let same = before.unwrap_or(MaskSetName::Standard) == set.unwrap_or(MaskSetName::Standard);
        if same {
            return false;
        }
        self.restart(RestartCause::MaskChange);
        true
    }

    /// Chooses the set `wanted` of `sets`. The set is built and checked first, so a refused set
    /// changes nothing. Codes hold no mask content.
    fn apply(&self, sets: Option<&MaskSets>, wanted: MaskSet) -> Result<(), &'static str> {
        let (name, profile) = profile_set(sets, wanted)?;
        diag_mask_set(name, &profile).map_err(|err| {
            warn!("mask: the {} set is refused: {err}", name.as_str());
            err.code()
        })?;
        if self.choose(Some(name)) {
            info!("mask: the {} set is chosen, the logger session opens again", name.as_str());
        }
        Ok(())
    }

    /// Goes back to the set that the profile selects.
    fn restore(&self) {
        if self.choose(None) {
            info!("mask: the profile set is chosen again, the logger session opens again");
        }
    }

    /// Applies the mask set of a subscription. `MASK_SET_UNSPECIFIED` changes nothing. Returns
    /// the error code of a refused set; the caller logs it, because a subscription has no
    /// answer frame.
    fn apply_subscription(&self, sets: Option<&MaskSets>, mask_set: i32) -> Result<(), &'static str> {
        match MaskSet::try_from(mask_set) {
            Ok(MaskSet::Unspecified) => Ok(()),
            Ok(wanted) => self.apply(sets, wanted),
            Err(_) => Err("mask_set_invalid"),
        }
    }

    /// Answers `KIND_MASK_APPLY` and `KIND_MASK_RESTORE`, or returns `None` for every other kind.
    fn serve(
        &self,
        sets: Option<&MaskSets>,
        kind: command::Kind,
        request: &Command,
    ) -> Option<CommandResult> {
        let id = request.id;
        match kind {
            command::Kind::MaskApply => {
                let wanted = match decode_apply(&request.payload) {
                    Ok(wanted) => wanted,
                    Err(code) => {
                        return Some(answer(id, command_result::Status::Refused, code));
                    }
                };
                Some(match self.apply(sets, wanted) {
                    Ok(()) => answer(id, command_result::Status::Ok, ""),
                    Err(code) => answer(id, command_result::Status::Refused, code),
                })
            }
            command::Kind::MaskRestore => {
                if !request.payload.is_empty() {
                    return Some(answer(
                        id,
                        command_result::Status::Refused,
                        "payload_not_expected",
                    ));
                }
                self.restore();
                Some(answer(id, command_result::Status::Ok, ""))
            }
            _ => None,
        }
    }
}

/// The process-wide choice.
static CHOICE: LazyLock<Choice> = LazyLock::new(Choice::new);

/// The counter that ends the logger session: give it to [`nj_mdlog::MdlogConfig::restart`].
pub(crate) fn restart_counter() -> Arc<AtomicU64> {
    Arc::clone(&CHOICE.restart)
}

/// The cause slot of the counter: give it to [`nj_mdlog::MdlogConfig::restart_cause`].
pub(crate) fn restart_cause_slot() -> Arc<AtomicU8> {
    Arc::clone(&CHOICE.restart_cause)
}

/// The set that the app chose, or `None` for the set that the profile selects.
pub(crate) fn wanted_set() -> Option<MaskSetName> {
    CHOICE.wanted()
}

/// Ends the logger session so that a new one opens: the modem restarted.
pub(crate) fn restart_session() {
    CHOICE.restart(RestartCause::ModemRestart);
}

/// Applies the mask set of a subscription. See [`Choice::apply_subscription`].
pub(crate) fn apply_subscription(mask_set: i32) -> Result<(), &'static str> {
    let active = PROFILE.active();
    CHOICE.apply_subscription(active.profile.mask_sets.as_ref(), mask_set)
}

/// Answers a mask command of the app, or returns `None` for every other kind. The logger of this
/// bridge must be the selected log transport: without it a mask choice has no effect, and the
/// answer is `STATUS_UNSUPPORTED`.
pub(crate) fn serve(kind: command::Kind, request: &Command) -> Option<CommandResult> {
    if !matches!(kind, command::Kind::MaskApply | command::Kind::MaskRestore) {
        return None;
    }
    if !nj_mdlog::fallback_selected() {
        return Some(answer(
            request.id,
            command_result::Status::Unsupported,
            "not_available",
        ));
    }
    let active = PROFILE.active();
    CHOICE.serve(active.profile.mask_sets.as_ref(), kind, request)
}

/// Decodes a `MaskPayload` to the wanted set. The budget field is accepted and not used here.
fn decode_apply(payload: &[u8]) -> Result<MaskSet, &'static str> {
    if payload.len() > MAX_MASK_PAYLOAD_BYTES {
        return Err("payload_too_large");
    }
    let payload = MaskPayload::decode(payload).map_err(|_| "payload_invalid")?;
    if !payload.custom_mask.is_empty() {
        return Err("custom_mask_not_supported");
    }
    MaskSet::try_from(payload.mask_set).map_err(|_| "mask_set_invalid")
}

fn answer(id: u64, status: command_result::Status, code: &str) -> CommandResult {
    CommandResult {
        id,
        status: status as i32,
        error_code: code.to_owned(),
        ..CommandResult::default()
    }
}

// ---------------------------------------------------------------------------------------------
// Daemon step.

/// The start step: starts the thread that ends the logger session at a modem restart. The thread
/// blocks on one hub that gets the restart notice of the modem watcher. The shutdown closes the
/// hub, which ends the thread.
fn start(ctx: &SinkContext) -> Result<(), BridgeError> {
    let hub = Arc::new(nj_core::ChangeHub::new());
    ModemWatch::global().restart_hub().link(Arc::clone(&hub));
    close_hub_at_shutdown(&ctx.shutdown, &hub);
    let mut seen = hub.epoch();
    std::thread::Builder::new()
        .name("nj-mask".to_owned())
        .spawn(move || {
            run_restart_watch(RestartGate::new(), restart_session, move || {
                match hub.wait_after(seen, None) {
                    Wait::Changed(epoch) => {
                        seen = epoch;
                        false
                    }
                    Wait::Closed => true,
                    Wait::TimedOut => false,
                }
            });
        })
        .map(|_| ())
        .map_err(|source| BridgeError::Io {
            op: "mask thread start",
            source,
        })
}

/// Closes `hub` at the shutdown and does nothing else. A device event that is not a modem restart
/// must not wake the thread: the restart notice is its only wake source.
fn close_hub_at_shutdown(shutdown: &ShutdownHandle, hub: &Arc<nj_core::ChangeHub>) {
    let closing = Arc::clone(hub);
    shutdown.add_stop_hook(Box::new(move || closing.close()));
}

/// After each `wait` that returns false, asks `on_restart` for a new session when the modem
/// restarted. Ends when `wait` returns true (shutdown). `wait` blocks until a restart notice or
/// the shutdown.
fn run_restart_watch(mut gate: RestartGate, on_restart: impl Fn(), mut wait: impl FnMut() -> bool) {
    while !wait() {
        if gate.check(&mut []).is_some() {
            info!("mask: the modem restarted, the logger session opens again");
            on_restart();
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use std::sync::Arc;

    use nj_core::RemoteprocState;
    use nj_profile::model::{LogCodeRange, Ssid, SsidRange};

    use super::*;

    #[test]
    fn a_device_event_does_not_wake_the_mask_hub_but_the_shutdown_closes_it() {
        let shutdown = ShutdownHandle::new();
        let hub = Arc::new(nj_core::ChangeHub::new());
        close_hub_at_shutdown(&shutdown, &hub);
        let before = hub.epoch();
        shutdown.notify_change();
        shutdown.notify_change();
        assert_eq!(hub.epoch(), before, "a device event must not notify the hub");
        assert!(!hub.is_closed());
        shutdown.trigger("test");
        assert!(hub.is_closed());
        assert!(matches!(hub.wait_after(before, None), Wait::Closed));
    }

    fn small_set() -> ProfileMaskSet {
        ProfileMaskSet {
            base: None,
            ssid_ranges: vec![SsidRange {
                first: 5,
                last: 6,
                level_mask: 31,
            }],
            ssids: vec![Ssid {
                ssid: 3007,
                level_mask: 14,
            }],
            log_codes: vec![LogCodeRange {
                first: 0xB0C0,
                last: 0xB0C1,
            }],
            mtrace_clients: Vec::new(),
        }
    }

    fn sets() -> MaskSets {
        MaskSets {
            minimal: small_set(),
            standard: small_set(),
            research: small_set(),
        }
    }

    fn standard() -> DiagMaskSet {
        diag_mask_set(MaskSetName::Standard, &small_set()).expect("a valid set")
    }

    fn restarts(choice: &Choice) -> u64 {
        choice.restart.load(Ordering::Acquire)
    }

    fn command_of(kind: command::Kind, payload: Vec<u8>) -> Command {
        Command {
            id: 5,
            kind: kind as i32,
            payload,
            ..Command::default()
        }
    }

    fn apply_payload(set: MaskSet) -> Vec<u8> {
        MaskPayload {
            mask_set: set as i32,
            custom_mask: Vec::new(),
            mask_budget_bytes_per_s: None,
        }
        .encode_to_vec()
    }

    #[test]
    fn a_named_profile_set_is_chosen_and_ends_the_session_once() {
        let choice = Choice::new();
        assert_eq!(choice.wanted(), None);
        assert_eq!(choice.apply(Some(&sets()), MaskSet::Research), Ok(()));
        assert_eq!(choice.wanted(), Some(MaskSetName::Research));
        assert_eq!(restarts(&choice), 1);
        // The same choice again changes nothing and does not end the session.
        assert_eq!(choice.apply(Some(&sets()), MaskSet::Research), Ok(()));
        assert_eq!(restarts(&choice), 1);
    }

    #[test]
    fn the_set_that_is_already_active_does_not_restart_the_logger() {
        // A fresh bridge runs the profile set, which is `standard`. The app reconnects with a
        // subscription for `standard` and then applies `standard`: the logger never restarts.
        let choice = Choice::new();
        assert_eq!(
            choice.apply_subscription(Some(&sets()), MaskSet::Standard as i32),
            Ok(())
        );
        assert_eq!(choice.apply(Some(&sets()), MaskSet::Standard), Ok(()));
        assert_eq!(restarts(&choice), 0);
        // After the app moved to research and back, each real change restarts once.
        assert_eq!(choice.apply(Some(&sets()), MaskSet::Research), Ok(()));
        assert_eq!(restarts(&choice), 1);
        assert_eq!(
            choice.apply_subscription(Some(&sets()), MaskSet::Research as i32),
            Ok(())
        );
        assert_eq!(restarts(&choice), 1);
        assert_eq!(choice.apply(Some(&sets()), MaskSet::Standard), Ok(()));
        assert_eq!(restarts(&choice), 2);
    }

    #[test]
    fn a_restart_names_its_cause() {
        let choice = Choice::new();
        assert_eq!(choice.restart_cause.load(Ordering::Acquire), 0);
        assert_eq!(choice.apply(Some(&sets()), MaskSet::Research), Ok(()));
        assert_eq!(
            RestartCause::from_code(choice.restart_cause.load(Ordering::Acquire)),
            Some(RestartCause::MaskChange)
        );
        choice.restart(RestartCause::ModemRestart);
        assert_eq!(
            RestartCause::from_code(choice.restart_cause.load(Ordering::Acquire)),
            Some(RestartCause::ModemRestart)
        );
        assert_eq!(restarts(&choice), 2);
    }

    #[test]
    fn unknown_custom_or_missing_sets_are_refused_and_change_nothing() {
        let choice = Choice::new();
        assert_eq!(
            choice.apply(None, MaskSet::Standard).err(),
            Some("no_mask_sets")
        );
        assert_eq!(
            choice.apply(Some(&sets()), MaskSet::Custom).err(),
            Some("custom_mask_not_supported")
        );
        assert_eq!(
            choice.apply(Some(&sets()), MaskSet::Unspecified).err(),
            Some("mask_set_invalid")
        );
        let mut bad = sets();
        if let Some(range) = bad.research.ssid_ranges.first_mut() {
            range.first = 9;
        }
        assert_eq!(
            choice.apply(Some(&bad), MaskSet::Research).err(),
            Some("mask_set_invalid")
        );
        assert_eq!(choice.wanted(), None);
        assert_eq!(restarts(&choice), 0);
    }

    #[test]
    fn a_subscription_with_no_set_changes_nothing_and_a_set_is_chosen() {
        let choice = Choice::new();
        let unspecified = MaskSet::Unspecified as i32;
        assert_eq!(choice.apply_subscription(Some(&sets()), unspecified), Ok(()));
        assert_eq!(restarts(&choice), 0);
        assert_eq!(
            choice
                .apply_subscription(Some(&sets()), MaskSet::Minimal as i32),
            Ok(())
        );
        assert_eq!(choice.wanted(), Some(MaskSetName::Minimal));
        assert_eq!(
            choice.apply_subscription(Some(&sets()), 99).err(),
            Some("mask_set_invalid")
        );
    }

    #[test]
    fn the_restore_command_goes_back_to_the_profile_set() {
        let choice = Choice::new();
        // The profile set is `standard`: choosing it first does not end the session.
        let same = Choice::new();
        assert_eq!(same.apply(Some(&sets()), MaskSet::Standard), Ok(()));
        assert_eq!(restarts(&same), 0);

        let apply = command_of(command::Kind::MaskApply, apply_payload(MaskSet::Research));
        let done = choice
            .serve(Some(&sets()), command::Kind::MaskApply, &apply)
            .expect("a mask kind");
        assert_eq!(done.status(), command_result::Status::Ok);
        assert_eq!(choice.wanted(), Some(MaskSetName::Research));

        let restore = command_of(command::Kind::MaskRestore, Vec::new());
        let done = choice
            .serve(Some(&sets()), command::Kind::MaskRestore, &restore)
            .expect("a mask kind");
        assert_eq!(done.status(), command_result::Status::Ok);
        assert_eq!(choice.wanted(), None);
        assert_eq!(restarts(&choice), 2);

        // A restore with nothing chosen changes nothing.
        choice.serve(Some(&sets()), command::Kind::MaskRestore, &restore);
        assert_eq!(restarts(&choice), 2);
    }

    #[test]
    fn mask_commands_check_their_payload() {
        let choice = Choice::new();
        let custom = MaskPayload {
            mask_set: MaskSet::Custom as i32,
            custom_mask: vec![1],
            mask_budget_bytes_per_s: None,
        };
        let apply = command_of(command::Kind::MaskApply, custom.encode_to_vec());
        let refused = choice
            .serve(Some(&sets()), command::Kind::MaskApply, &apply)
            .expect("a mask kind");
        assert_eq!(refused.status(), command_result::Status::Refused);
        assert_eq!(refused.error_code, "custom_mask_not_supported");

        let restore = command_of(command::Kind::MaskRestore, vec![1]);
        let refused = choice
            .serve(Some(&sets()), command::Kind::MaskRestore, &restore)
            .expect("a mask kind");
        assert_eq!(refused.error_code, "payload_not_expected");

        let large = command_of(
            command::Kind::MaskApply,
            vec![0; MAX_MASK_PAYLOAD_BYTES.saturating_add(1)],
        );
        let refused = choice
            .serve(Some(&sets()), command::Kind::MaskApply, &large)
            .expect("a mask kind");
        assert_eq!(refused.error_code, "payload_too_large");

        let garbage = command_of(command::Kind::MaskApply, vec![0xFF, 0xFF, 0xFF]);
        let refused = choice
            .serve(Some(&sets()), command::Kind::MaskApply, &garbage)
            .expect("a mask kind");
        assert_eq!(refused.error_code, "payload_invalid");

        assert_eq!(restarts(&choice), 0);
        assert!(
            choice
                .serve(Some(&sets()), command::Kind::EfsRead, &apply)
                .is_none()
        );
    }

    #[test]
    fn a_modem_restart_asks_for_a_new_session_once_per_restart() {
        let watch = Arc::new(ModemWatch::new());
        let gate = RestartGate::on(&watch);
        let asked = std::cell::Cell::new(0_u32);
        let mut round = 0_u32;
        run_restart_watch(
            gate,
            || asked.set(asked.get().saturating_add(1)),
            || {
                round = round.saturating_add(1);
                match round {
                    1 => {
                        // A running modem that was never down is not a restart.
                        watch.observe(Some(RemoteprocState::Running), 1_000);
                        false
                    }
                    2 => {
                        watch.observe(Some(RemoteprocState::Crashed), 2_000);
                        watch.observe(Some(RemoteprocState::Running), 3_000);
                        false
                    }
                    3 => false,
                    _ => true,
                }
            },
        );
        assert_eq!(asked.get(), 1);
    }

    // Profile mask sets.

    #[test]
    fn a_profile_set_becomes_message_and_log_mask_commands() {
        let set = standard();
        assert_eq!(set.name(), MaskSetName::Standard);
        let commands: Vec<&MaskCommand> = set.entries().iter().map(|e| e.command()).collect();
        assert_eq!(commands.len(), 3);
        match commands.first() {
            Some(MaskCommand::MsgSetRange(range)) => {
                assert_eq!((range.first(), range.last()), (5, 6));
                assert_eq!(range.masks(), &[31, 31]);
            }
            other => panic!("unexpected first command {other:?}"),
        }
        match commands.get(1) {
            Some(MaskCommand::MsgSetRange(range)) => {
                assert_eq!((range.first(), range.last()), (3007, 3007));
                assert_eq!(range.masks(), &[14]);
            }
            other => panic!("unexpected second command {other:?}"),
        }
        match commands.get(2) {
            Some(MaskCommand::LogSet(log)) => {
                assert_eq!(log.equip_id(), 0xB);
                assert_eq!(log.num_items(), 0xC2);
                let mask = log.mask();
                assert_eq!(mask.len(), bytes_for_bits(0xC2));
                // Items 0xC0 and 0xC1 are bits 0 and 1 of byte 24.
                assert_eq!(mask.get(24), Some(&0b0000_0011));
                assert_eq!(mask.iter().map(|b| b.count_ones()).sum::<u32>(), 2);
            }
            other => panic!("unexpected third command {other:?}"),
        }
    }

    #[test]
    fn the_mtrace_client_table_is_the_last_command_in_profile_order() {
        use nj_profile::model::MtraceClientLevel;

        let set = ProfileMaskSet {
            mtrace_clients: vec![
                MtraceClientLevel {
                    client: 87,
                    level_mask: 3,
                },
                MtraceClientLevel {
                    client: 13,
                    level_mask: 0,
                },
            ],
            ..small_set()
        };
        let loaded = diag_mask_set(MaskSetName::Standard, &set).expect("a valid set");
        let Some(MaskCommand::MtraceClients(table)) = loaded.entries().last().map(|e| e.command())
        else {
            panic!("the last command is not the Mtrace client table");
        };
        let got: Vec<(u16, u16)> = table
            .entries()
            .iter()
            .map(|e| (e.client, e.level_mask))
            .collect();
        assert_eq!(got, [(87, 3), (13, 0)]);
        // The table is a mask command, so the set holds it and the loader skipped nothing.
        assert_eq!(loaded.skipped_not_allowed(), 0);
        assert_eq!(loaded.entries().len(), 4);
    }

    #[test]
    fn a_set_with_only_a_client_table_is_not_empty() {
        use nj_profile::model::MtraceClientLevel;

        let set = ProfileMaskSet {
            mtrace_clients: vec![MtraceClientLevel {
                client: 13,
                level_mask: 3,
            }],
            ..ProfileMaskSet::default()
        };
        let loaded = diag_mask_set(MaskSetName::Standard, &set).expect("a valid set");
        assert_eq!(loaded.entries().len(), 1);
    }

    #[test]
    fn a_long_ssid_range_is_split_into_small_commands() {
        let set = ProfileMaskSet {
            ssid_ranges: vec![SsidRange {
                first: 0,
                last: 599,
                level_mask: 2,
            }],
            ..ProfileMaskSet::default()
        };
        let loaded = diag_mask_set(MaskSetName::Research, &set).expect("a valid set");
        let ranges: Vec<(u16, u16)> = loaded
            .entries()
            .iter()
            .filter_map(|e| match e.command() {
                MaskCommand::MsgSetRange(range) => Some((range.first(), range.last())),
                _ => None,
            })
            .collect();
        assert_eq!(ranges, vec![(0, 255), (256, 511), (512, 599)]);
    }

    #[test]
    fn a_range_at_the_top_of_the_ssid_space_ends_cleanly() {
        let set = ProfileMaskSet {
            ssids: vec![Ssid {
                ssid: u16::MAX,
                level_mask: 1,
            }],
            ..ProfileMaskSet::default()
        };
        let loaded = diag_mask_set(MaskSetName::Minimal, &set).expect("a valid set");
        assert_eq!(loaded.entries().len(), 1);
    }

    #[test]
    fn an_oversized_mask_set_is_refused() {
        let many_entries = ProfileMaskSet {
            ssids: (0..=u16::try_from(MAX_SSID_ENTRIES).expect("fits"))
                .map(|ssid| Ssid {
                    ssid,
                    level_mask: 1,
                })
                .collect(),
            ..ProfileMaskSet::default()
        };
        assert!(matches!(
            diag_mask_set(MaskSetName::Standard, &many_entries),
            Err(MaskSetError::TooLarge { .. })
        ));
        let many_ssids = ProfileMaskSet {
            ssid_ranges: vec![SsidRange {
                first: 0,
                last: u16::try_from(MAX_SSIDS).expect("fits"),
                level_mask: 1,
            }],
            ..ProfileMaskSet::default()
        };
        assert!(matches!(
            diag_mask_set(MaskSetName::Standard, &many_ssids),
            Err(MaskSetError::TooLarge { what: "SSIDs", .. })
        ));
        let many_codes = ProfileMaskSet {
            log_codes: vec![LogCodeRange {
                first: 0,
                last: u16::try_from(MAX_LOG_CODES).expect("fits"),
            }],
            ..ProfileMaskSet::default()
        };
        assert!(matches!(
            diag_mask_set(MaskSetName::Standard, &many_codes),
            Err(MaskSetError::TooLarge {
                what: "log codes",
                ..
            })
        ));
        let many_ranges = ProfileMaskSet {
            log_codes: (0..=u16::try_from(MAX_LOG_RANGES).expect("fits"))
                .map(|code| LogCodeRange {
                    first: code,
                    last: code,
                })
                .collect(),
            ..ProfileMaskSet::default()
        };
        assert!(matches!(
            diag_mask_set(MaskSetName::Standard, &many_ranges),
            Err(MaskSetError::TooLarge {
                what: "log code ranges",
                ..
            })
        ));
    }

    #[test]
    fn bad_mask_sets_are_refused() {
        let base = ProfileMaskSet {
            base: Some("vendor".to_owned()),
            ..small_set()
        };
        assert_eq!(
            diag_mask_set(MaskSetName::Standard, &base).err(),
            Some(MaskSetError::BaseNotAvailable)
        );
        let reversed = ProfileMaskSet {
            ssid_ranges: vec![SsidRange {
                first: 9,
                last: 8,
                level_mask: 1,
            }],
            ..ProfileMaskSet::default()
        };
        assert_eq!(
            diag_mask_set(MaskSetName::Standard, &reversed).err(),
            Some(MaskSetError::ReversedRange)
        );
        let reversed_codes = ProfileMaskSet {
            log_codes: vec![LogCodeRange { first: 9, last: 8 }],
            ..ProfileMaskSet::default()
        };
        assert_eq!(
            diag_mask_set(MaskSetName::Standard, &reversed_codes).err(),
            Some(MaskSetError::ReversedRange)
        );
        assert_eq!(
            diag_mask_set(MaskSetName::Standard, &ProfileMaskSet::default()).err(),
            Some(MaskSetError::Empty)
        );
    }

}
