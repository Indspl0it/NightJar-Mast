//! The text of the remoteproc `state` attribute.

use nj_core::RemoteprocState;

/// The longest state text that [`parse_state`] looks at, in bytes. The longest kernel state
/// name (`suspended`) has 9 bytes.
const MAX_STATE_TEXT: usize = 16;

/// Maps the text of a `state` attribute to a state.
///
/// Leading and trailing white space and NUL bytes are ignored, and so is letter case. Only a
/// processor that runs counts as running:
///
/// - `running`, and `attached` (it runs and Linux attached to it): [`RemoteprocState::Running`].
/// - `crashed`: [`RemoteprocState::Crashed`].
/// - `offline`, and `deleted` (the processor is being removed): [`RemoteprocState::Offline`].
/// - Everything else, for example `suspended`, `detached`, `invalid`, empty or unknown text:
///   [`RemoteprocState::Unknown`]. An unknown state never reads as running.
pub fn parse_state(text: &str) -> RemoteprocState {
    let trimmed = text.trim_matches(|c: char| c.is_ascii_whitespace() || c == '\0');
    if trimmed.len() > MAX_STATE_TEXT {
        return RemoteprocState::Unknown;
    }
    let lower = trimmed.to_ascii_lowercase();
    match lower.as_str() {
        "running" | "attached" => RemoteprocState::Running,
        "crashed" => RemoteprocState::Crashed,
        "offline" | "deleted" => RemoteprocState::Offline,
        _ => RemoteprocState::Unknown,
    }
}

/// The short text of a state, for logs and the bridge health report.
pub fn state_text(state: RemoteprocState) -> &'static str {
    match state {
        RemoteprocState::Running => "running",
        RemoteprocState::Offline => "offline",
        RemoteprocState::Crashed => "crashed",
        _ => "unknown",
    }
}

/// True when the processor runs. Every other state, also an unknown one, is "not running".
pub(crate) fn is_running(state: RemoteprocState) -> bool {
    state == RemoteprocState::Running
}

/// The number of states that a jump from `from` to `to` must have passed through without the
/// watcher seeing them.
///
/// The kernel recovers a crashed processor through `offline`: `crashed`, then `offline`, then
/// `running`. A jump from `crashed` straight to `running` therefore missed one state. A jump
/// that involves an unknown state proves nothing, so it counts zero.
pub(crate) fn skipped_states(from: RemoteprocState, to: RemoteprocState) -> u64 {
    match (from, to) {
        (RemoteprocState::Crashed, RemoteprocState::Running) => 1,
        _ => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kernel_state_names_map_to_states() {
        assert_eq!(parse_state("running"), RemoteprocState::Running);
        assert_eq!(parse_state("attached"), RemoteprocState::Running);
        assert_eq!(parse_state("crashed"), RemoteprocState::Crashed);
        assert_eq!(parse_state("offline"), RemoteprocState::Offline);
        assert_eq!(parse_state("deleted"), RemoteprocState::Offline);
    }

    #[test]
    fn unknown_text_never_reads_as_running() {
        for text in [
            "",
            "suspended",
            "detached",
            "invalid",
            "run",
            "runningx",
            "\0",
            "   ",
            "running running",
        ] {
            assert_eq!(parse_state(text), RemoteprocState::Unknown, "{text:?}");
        }
    }

    #[test]
    fn white_space_nul_and_case_are_ignored() {
        assert_eq!(parse_state("running\n"), RemoteprocState::Running);
        assert_eq!(parse_state("  Crashed\0\0"), RemoteprocState::Crashed);
        assert_eq!(parse_state("OFFLINE\r\n"), RemoteprocState::Offline);
    }

    #[test]
    fn very_long_text_is_unknown() {
        let long = "running".repeat(10);
        assert_eq!(parse_state(&long), RemoteprocState::Unknown);
    }

    #[test]
    fn state_text_round_trips() {
        for state in [
            RemoteprocState::Running,
            RemoteprocState::Offline,
            RemoteprocState::Crashed,
            RemoteprocState::Unknown,
        ] {
            assert_eq!(parse_state(state_text(state)), state);
        }
    }

    #[test]
    fn only_crashed_to_running_skips_a_state() {
        assert_eq!(
            skipped_states(RemoteprocState::Crashed, RemoteprocState::Running),
            1
        );
        assert_eq!(
            skipped_states(RemoteprocState::Offline, RemoteprocState::Running),
            0
        );
        assert_eq!(
            skipped_states(RemoteprocState::Running, RemoteprocState::Crashed),
            0
        );
        assert_eq!(
            skipped_states(RemoteprocState::Unknown, RemoteprocState::Running),
            0
        );
    }
}
