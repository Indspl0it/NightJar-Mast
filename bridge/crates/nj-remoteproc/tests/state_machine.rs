//! The state machine, the restart signal and the name hint, without files.

use std::sync::Arc;
use std::thread;

use nj_core::RemoteprocState;
use nj_remoteproc::{
    Core, DEVCOREDUMP_WINDOW_NS, HintError, MAX_HINT_LEN, MAX_PENDING, ModemWatch, RestartNotice,
};

const RUNNING: Option<RemoteprocState> = Some(RemoteprocState::Running);
const CRASHED: Option<RemoteprocState> = Some(RemoteprocState::Crashed);
const OFFLINE: Option<RemoteprocState> = Some(RemoteprocState::Offline);

#[test]
fn first_reading_sets_the_start_state_without_an_event() {
    let mut core = Core::new();
    let result = core.observe(RUNNING, 1);
    assert!(!result.changed && !result.restarted);
    assert_eq!(core.state(), RemoteprocState::Running);
    assert_eq!(core.pending_len(), 0);
    assert!(core.take_event().is_none());
}

#[test]
fn unreadable_start_is_unknown_and_not_running() {
    let mut core = Core::new();
    core.observe(None, 1);
    assert_eq!(core.state(), RemoteprocState::Unknown);
    let result = core.observe(RUNNING, 2);
    assert!(result.changed && result.restarted);
}

#[test]
fn same_state_twice_is_no_event() {
    let mut core = Core::new();
    core.observe(CRASHED, 1);
    let result = core.observe(CRASHED, 2);
    assert!(!result.changed);
    assert_eq!(core.pending_len(), 0);
}

#[test]
fn full_cycle_gives_three_events_and_one_restart() {
    let mut core = Core::new();
    core.select("remoteproc1", "mss");
    core.observe(RUNNING, 1);
    assert!(!core.observe(CRASHED, 2).restarted);
    assert!(!core.observe(OFFLINE, 3).restarted);
    assert!(core.observe(RUNNING, 4).restarted);
    let events: Vec<_> = std::iter::from_fn(|| core.take_event()).collect();
    let pairs: Vec<_> = events.iter().map(|e| (e.from, e.to)).collect();
    assert_eq!(
        pairs,
        vec![
            (RemoteprocState::Running, RemoteprocState::Crashed),
            (RemoteprocState::Crashed, RemoteprocState::Offline),
            (RemoteprocState::Offline, RemoteprocState::Running),
        ]
    );
    assert!(events.iter().all(|e| e.name == "mss"));
    let times: Vec<i64> = events.iter().map(|e| e.time.received_ns).collect();
    assert_eq!(times, vec![2, 3, 4]);
    assert_eq!(core.counters().restarts, 1);
    assert_eq!(core.counters().missed_transitions, 0);
    assert!(core.take_restart_flag());
    assert!(!core.take_restart_flag());
}

#[test]
fn stop_without_restart_is_not_a_restart() {
    let mut core = Core::new();
    core.observe(RUNNING, 1);
    assert!(!core.observe(OFFLINE, 2).restarted);
    assert_eq!(core.counters().restarts, 0);
}

#[test]
fn link_loss_and_return_while_running_is_a_hidden_restart() {
    let mut core = Core::new();
    core.observe(RUNNING, 1);
    core.on_link_down();
    assert!(!core.observe(RUNNING, 2).changed);
    core.on_link_up();
    let result = core.observe(RUNNING, 3);
    assert!(result.changed && result.restarted);
    let event = core.take_event();
    assert_eq!(
        event.map(|e| (e.from, e.to)),
        Some((RemoteprocState::Unknown, RemoteprocState::Running))
    );
    assert_eq!(core.counters().missed_transitions, 2);
    assert_eq!(core.counters().link_losses, 1);
    // Used up.
    assert!(!core.observe(RUNNING, 4).changed);
}

#[test]
fn link_return_without_a_loss_proves_nothing() {
    let mut core = Core::new();
    core.observe(RUNNING, 1);
    core.on_link_up();
    assert!(!core.observe(RUNNING, 2).changed);
    assert_eq!(core.counters().restarts, 0);
}

#[test]
fn link_evidence_is_cleared_by_a_seen_down_state() {
    let mut core = Core::new();
    core.observe(RUNNING, 1);
    core.on_link_down();
    core.observe(CRASHED, 2);
    core.on_link_up();
    assert!(core.observe(RUNNING, 3).restarted);
    assert_eq!(core.counters().restarts, 1);
    assert_eq!(core.counters().missed_transitions, 1);
    assert!(!core.observe(RUNNING, 4).changed);
}

#[test]
fn link_return_after_a_seen_restart_is_not_a_second_restart() {
    let mut core = Core::new();
    core.observe(RUNNING, 1);
    core.observe(CRASHED, 2);
    core.observe(OFFLINE, 3);
    core.on_link_down();
    assert!(core.observe(RUNNING, 4).restarted);
    core.on_link_up();
    let result = core.observe(RUNNING, 5);
    assert!(!result.changed && !result.restarted);
    assert_eq!(core.counters().restarts, 1);
    assert_eq!(core.counters().missed_transitions, 0);
}

#[test]
fn coredump_flag_expires_after_its_window() {
    let mut core = Core::new();
    core.observe(RUNNING, 0);
    core.note_devcoredump(1);
    core.observe(CRASHED, 2);
    assert_eq!(core.take_event().map(|e| e.devcoredump_seen), Some(true));
    core.note_devcoredump(10);
    core.observe(OFFLINE, 10 + DEVCOREDUMP_WINDOW_NS + 1);
    assert_eq!(core.take_event().map(|e| e.devcoredump_seen), Some(false));
    assert_eq!(core.counters().devcoredumps, 2);
}

#[test]
fn full_queue_drops_the_oldest_and_counts() {
    let mut core = Core::new();
    core.observe(RUNNING, 0);
    let mut now = 0i64;
    for _ in 0..(MAX_PENDING + 8) / 2 {
        now = now.saturating_add(1);
        core.observe(CRASHED, now);
        now = now.saturating_add(1);
        core.observe(RUNNING, now);
    }
    assert_eq!(core.pending_len(), MAX_PENDING);
    assert_eq!(core.counters().events_dropped, 8);
    // The oldest left is event number 9 (time 9), so the newest are kept.
    assert_eq!(core.take_event().map(|e| e.time.received_ns), Some(9));
}

#[test]
fn subscriber_sees_each_restart_once_and_counts_late_ones() {
    let watch = Arc::new(ModemWatch::new());
    let mut early = watch.subscribe();
    watch.observe(RUNNING, 1);
    watch.observe(CRASHED, 2);
    watch.observe(RUNNING, 3);
    let mut late = watch.subscribe();
    assert!(early.is_pending());
    assert!(!late.is_pending());
    assert_eq!(early.poll(), Some(RestartNotice { restarts: 1 }));
    assert_eq!(early.poll(), None);
    assert_eq!(late.poll(), None);

    watch.observe(OFFLINE, 4);
    watch.observe(RUNNING, 5);
    watch.observe(CRASHED, 6);
    watch.observe(RUNNING, 7);
    assert_eq!(early.poll(), Some(RestartNotice { restarts: 2 }));
    assert_eq!(late.poll(), Some(RestartNotice { restarts: 2 }));
    assert_eq!(watch.generation(), 3);
}

#[test]
fn subscriber_on_another_thread_sees_the_new_state_with_the_restart() {
    let watch = Arc::new(ModemWatch::new());
    let mut subscriber = watch.subscribe();
    watch.observe(RUNNING, 1);
    watch.observe(CRASHED, 2);
    let writer = {
        let watch = Arc::clone(&watch);
        thread::spawn(move || {
            watch.observe(RUNNING, 3);
        })
    };
    let mut seen = None;
    for _ in 0..1_000_000 {
        if let Some(notice) = subscriber.poll() {
            seen = Some((notice, subscriber.watch().status().state));
            break;
        }
        thread::yield_now();
    }
    assert!(writer.join().is_ok());
    let seen = seen.or_else(|| subscriber.poll().map(|n| (n, watch.status().state)));
    assert_eq!(
        seen,
        Some((RestartNotice { restarts: 1 }, RemoteprocState::Running))
    );
}

#[test]
fn name_hint_is_checked() {
    let watch = ModemWatch::new();
    assert_eq!(watch.name_hint(), None);
    assert_eq!(watch.set_name_hint(Some(" mpss ")), Ok(()));
    assert_eq!(watch.name_hint().as_deref(), Some("mpss"));
    assert_eq!(
        watch.set_name_hint(Some(&"m".repeat(MAX_HINT_LEN + 1))),
        Err(HintError::TooLong)
    );
    assert_eq!(watch.set_name_hint(Some("m ss")), Err(HintError::BadText));
    assert_eq!(
        watch.set_name_hint(Some("m\u{e9}")),
        Err(HintError::BadText)
    );
    // A refused hint keeps the old one.
    assert_eq!(watch.name_hint().as_deref(), Some("mpss"));
    assert_eq!(watch.set_name_hint(Some("")), Ok(()));
    assert_eq!(watch.name_hint(), None);
    assert_eq!(watch.set_name_hint(Some("modem")), Ok(()));
    assert_eq!(watch.set_name_hint(None), Ok(()));
    assert_eq!(watch.name_hint(), None);
}

#[test]
fn global_watch_is_one_instance() {
    assert!(Arc::ptr_eq(ModemWatch::global(), ModemWatch::global()));
}

#[test]
fn status_text_is_unknown_before_any_reading() {
    let watch = ModemWatch::new();
    let status = watch.status();
    assert_eq!(status.state_text(), "unknown");
    assert_eq!(status.last_change_ns, None);
    assert_eq!(status.entry, "");
    assert!(!watch.take_restart_flag());
}
