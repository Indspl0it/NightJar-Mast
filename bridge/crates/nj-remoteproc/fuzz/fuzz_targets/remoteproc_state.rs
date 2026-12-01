//! Fuzzes the state text parser and the watcher state machine.
//!
//! The input is used two ways. First, as `state` attribute text: the parser must never
//! panic, and only the text `running` or `attached` may read as running. Second, as a list of
//! steps for the state machine (readings, link signals, crash dumps, event takes): no step may
//! panic, the queue stays bounded, and the counters stay consistent.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::RemoteprocState;
use nj_remoteproc::{Core, MAX_PENDING, parse_state, state_text};

fuzz_target!(|data: &[u8]| {
    let text = String::from_utf8_lossy(data);
    let state = parse_state(&text);
    if state == RemoteprocState::Running {
        let word = text
            .trim_matches(|c: char| c.is_ascii_whitespace() || c == '\0')
            .to_ascii_lowercase();
        assert!(word == "running" || word == "attached");
    }
    assert_eq!(parse_state(state_text(state)), state);

    let mut core = Core::new();
    core.select("remoteproc0", "mss");
    let mut now = 0i64;
    let mut readings = 0u64;
    let mut taken = 0u64;
    for &byte in data {
        now = now.saturating_add(i64::from(byte).saturating_mul(1_000_000_000));
        match byte % 8 {
            0 => {
                core.observe(None, now);
                readings += 1;
            }
            1 => {
                core.observe(Some(RemoteprocState::Running), now);
                readings += 1;
            }
            2 => {
                core.observe(Some(RemoteprocState::Crashed), now);
                readings += 1;
            }
            3 => {
                core.observe(Some(RemoteprocState::Offline), now);
                readings += 1;
            }
            4 => core.on_link_down(),
            5 => core.on_link_up(),
            6 => core.note_devcoredump(now),
            _ => {
                if core.take_event().is_some() {
                    taken += 1;
                }
            }
        }
        assert!(core.pending_len() <= MAX_PENDING);
        let counters = core.counters();
        assert!(counters.restarts <= readings);
        assert!(counters.missed_transitions <= readings.saturating_mul(2));
        let queued = taken + counters.events_dropped + core.pending_len() as u64;
        assert!(queued <= readings);
    }
});
