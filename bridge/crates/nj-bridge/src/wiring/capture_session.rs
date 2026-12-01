//! `KIND_CAPTURE_START` and `KIND_CAPTURE_STOP`: a log capture that the app starts and stops.
//!
//! A start applies the log mask set of the request through the mask service, the same guarded path
//! as the mask apply command, with its backup of the original masks. A stop puts the original
//! masks back. The decoded events go to the event ring like every other event.
//!
//! The mask set is `MINIMAL`, `STANDARD` or `RESEARCH`. A custom mask is refused, as the mask
//! apply command refuses it. The mask service passed in as a function, so the tests run without a
//! modem.
//!
//! The capture has no time limit and no size limit: the bridge runs no timer. A request with a
//! non-zero `max_time_ms` or `max_bytes` is refused with `limit_not_supported`, so that no
//! caller believes in a limit that is not there. The app stops the capture with a stop command.

use nj_proto::v1::{CapturePayload, Command, CommandResult, MaskPayload, MaskSet, command, command_result};
use prost::Message;

use super::Registry;

/// This file registers no component: the IPC handler calls [`CaptureSession`].
pub(crate) fn register(_registry: &mut Registry) {}

/// The longest request payload.
const MAX_PAYLOAD_BYTES: usize = 1024;

/// Calls the mask service for one command kind. `None` means the kind is not a mask kind.
pub(crate) type MaskFn<'a> = &'a dyn Fn(command::Kind, &Command) -> Option<CommandResult>;

/// The capture commands of one bridge handler. It keeps no state: the mask service holds the
/// backup of the original masks.
#[derive(Debug, Default)]
pub(crate) struct CaptureSession;

fn answer(id: u64, status: command_result::Status, code: &str) -> CommandResult {
    CommandResult {
        id,
        status: status as i32,
        error_code: code.to_owned(),
        ..CommandResult::default()
    }
}

impl CaptureSession {
    /// Starts a capture: applies the mask set of the request.
    pub(crate) fn start(&self, request: &Command, masks: MaskFn<'_>) -> CommandResult {
        let id = request.id;
        if request.payload.len() > MAX_PAYLOAD_BYTES {
            return answer(id, command_result::Status::Refused, "payload_too_large");
        }
        let Ok(payload) = CapturePayload::decode(request.payload.as_slice()) else {
            return answer(id, command_result::Status::Refused, "payload_invalid");
        };
        if payload.max_time_ms != 0 || payload.max_bytes != 0 {
            return answer(id, command_result::Status::Refused, "limit_not_supported");
        }
        if !payload.custom_mask.is_empty() || payload.mask_set == MaskSet::Custom as i32 {
            return answer(id, command_result::Status::Refused, "custom_mask_not_supported");
        }
        match MaskSet::try_from(payload.mask_set) {
            Ok(MaskSet::Minimal | MaskSet::Standard | MaskSet::Research) => {}
            _ => return answer(id, command_result::Status::Refused, "mask_set_invalid"),
        }
        let apply = Command {
            id,
            kind: command::Kind::MaskApply as i32,
            payload: MaskPayload {
                mask_set: payload.mask_set,
                custom_mask: Vec::new(),
                mask_budget_bytes_per_s: None,
            }
            .encode_to_vec(),
            timeout_ms: request.timeout_ms,
            ..Command::default()
        };
        match masks(command::Kind::MaskApply, &apply) {
            Some(result) => CommandResult { id, ..result },
            None => answer(id, command_result::Status::Unsupported, "not_available"),
        }
    }

    /// Stops the capture: puts the original masks back.
    pub(crate) fn stop(&self, request: &Command, masks: MaskFn<'_>) -> CommandResult {
        let id = request.id;
        let restore = Command {
            id,
            kind: command::Kind::MaskRestore as i32,
            timeout_ms: request.timeout_ms,
            ..Command::default()
        };
        match masks(command::Kind::MaskRestore, &restore) {
            Some(result) => CommandResult { id, ..result },
            None => answer(id, command_result::Status::Unsupported, "not_available"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;

    fn start_request(id: u64, mask_set: MaskSet) -> Command {
        Command {
            id,
            kind: command::Kind::CaptureStart as i32,
            payload: CapturePayload {
                mask_set: mask_set as i32,
                ..CapturePayload::default()
            }
            .encode_to_vec(),
            ..Command::default()
        }
    }

    #[test]
    fn a_start_applies_the_mask_set_and_a_stop_restores_the_masks() {
        let calls = RefCell::new(Vec::new());
        let masks = |kind: command::Kind, asked: &Command| {
            calls.borrow_mut().push((kind, asked.payload.clone()));
            Some(answer(0, command_result::Status::Ok, ""))
        };
        let session = CaptureSession;

        let started = session.start(&start_request(7, MaskSet::Standard), &masks);
        let stopped = session.stop(
            &Command {
                id: 8,
                kind: command::Kind::CaptureStop as i32,
                ..Command::default()
            },
            &masks,
        );

        assert_eq!((started.id, started.status()), (7, command_result::Status::Ok));
        assert_eq!((stopped.id, stopped.status()), (8, command_result::Status::Ok));
        let calls = calls.borrow();
        assert_eq!(calls.first().map(|c| c.0), Some(command::Kind::MaskApply));
        assert_eq!(calls.get(1).map(|c| c.0), Some(command::Kind::MaskRestore));
        let applied = MaskPayload::decode(calls.first().map(|c| c.1.as_slice()).unwrap_or_default());
        assert_eq!(applied.map(|p| p.mask_set).ok(), Some(MaskSet::Standard as i32));
    }

    #[test]
    fn bad_requests_are_refused_without_a_mask_call() {
        let masks = |_: command::Kind, _: &Command| -> Option<CommandResult> {
            panic!("the mask service must not be called")
        };
        let session = CaptureSession;
        let big = Command {
            payload: vec![0; MAX_PAYLOAD_BYTES + 1],
            ..start_request(1, MaskSet::Minimal)
        };
        assert_eq!(session.start(&big, &masks).error_code, "payload_too_large");
        let broken = Command {
            payload: vec![0xFF, 0xFF],
            ..start_request(1, MaskSet::Minimal)
        };
        assert_eq!(session.start(&broken, &masks).error_code, "payload_invalid");
        let custom = start_request(1, MaskSet::Custom);
        assert_eq!(session.start(&custom, &masks).error_code, "custom_mask_not_supported");
        let unset = start_request(1, MaskSet::Unspecified);
        assert_eq!(session.start(&unset, &masks).error_code, "mask_set_invalid");
    }

    #[test]
    fn a_time_or_size_limit_is_refused_because_the_bridge_has_no_timer() {
        let masks = |_: command::Kind, _: &Command| -> Option<CommandResult> {
            panic!("the mask service must not be called")
        };
        let session = CaptureSession;
        for payload in [
            CapturePayload {
                mask_set: MaskSet::Standard as i32,
                max_time_ms: 30_000,
                ..CapturePayload::default()
            },
            CapturePayload {
                mask_set: MaskSet::Standard as i32,
                max_bytes: 1_000_000,
                ..CapturePayload::default()
            },
        ] {
            let request = Command {
                payload: payload.encode_to_vec(),
                ..start_request(1, MaskSet::Standard)
            };
            let result = session.start(&request, &masks);
            assert_eq!(result.status(), command_result::Status::Refused);
            assert_eq!(result.error_code, "limit_not_supported");
        }
    }

    #[test]
    fn a_missing_mask_service_answers_not_available() {
        let masks = |_: command::Kind, _: &Command| None;
        let session = CaptureSession;
        let started = session.start(&start_request(2, MaskSet::Minimal), &masks);
        assert_eq!(started.status(), command_result::Status::Unsupported);
        assert_eq!(started.error_code, "not_available");
    }
}
