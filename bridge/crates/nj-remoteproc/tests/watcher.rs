//! The watcher transport on a fake remoteproc tree: transitions, restarts, missed transitions,
//! change notices, link signals, crash dumps, reconnects and failures.

mod common;

use std::sync::Arc;

use common::{FakeClock, FakeTree, MS, NoticeFeed, SEC, TestResult, config, next_event};
use nj_core::{BridgeError, Frame, RemoteprocState, Transport};
use nj_remoteproc::{ModemWatch, RemoteprocTransport, RestartNotice, WatcherConfig};

/// A tree with three processors. The modem (`mss`) is the third entry, not the first.
fn reference_tree(tag: &str) -> std::io::Result<FakeTree> {
    let tree = FakeTree::new(tag)?;
    tree.add("remoteproc0", "adsp", "running")?;
    tree.add("remoteproc1", "cdsp", "running")?;
    tree.add("remoteproc2", "mss", "running")?;
    Ok(tree)
}

struct Rig {
    tree: FakeTree,
    clock: FakeClock,
    feed: NoticeFeed,
    watch: Arc<ModemWatch>,
    transport: RemoteprocTransport,
}

impl Rig {
    /// A state change in the fake tree, with the change notice that the kernel sends for it.
    fn kernel_set_state(&self, entry: &str, state: &str) -> TestResult {
        self.tree.set_state(entry, state)?;
        self.feed.notify();
        Ok(())
    }
}

fn rig(tag: &str) -> Result<Rig, Box<dyn std::error::Error>> {
    let tree = reference_tree(tag)?;
    let clock = FakeClock::at(10 * SEC);
    let feed = NoticeFeed::default();
    let watch = Arc::new(ModemWatch::new());
    let mut transport = RemoteprocTransport::new(Arc::clone(&watch), config(&tree, &clock, &feed));
    transport.open()?;
    Ok(Rig {
        tree,
        clock,
        feed,
        watch,
        transport,
    })
}

#[test]
fn open_selects_the_modem_and_the_first_reading_is_not_an_event() -> TestResult {
    let mut rig = rig("open")?;
    assert_eq!(
        rig.transport.node().map(|n| n.entry.as_str()),
        Some("remoteproc2")
    );
    assert!(rig.transport.has_notice_file());
    assert_eq!(rig.watch.status().state, RemoteprocState::Running);
    assert_eq!(rig.watch.status().state_text(), "running");
    assert_eq!(rig.watch.status().name, "mss");
    assert_eq!(next_event(&mut rig.transport)?, None);
    assert!(rig.feed.saw_file());
    rig.clock.set(11 * SEC);
    assert_eq!(next_event(&mut rig.transport)?, None);
    assert_eq!(rig.watch.generation(), 0);
    Ok(())
}

#[test]
fn quiet_round_makes_one_blocking_wait_and_reads_nothing() -> TestResult {
    let mut rig = rig("one-wait")?;
    let before = rig.feed.waits();
    let readings = rig.watch.status().counters;
    assert_eq!(next_event(&mut rig.transport)?, None);
    // One wait with the read limit. No slices, no timer reading.
    assert_eq!(rig.feed.waits().saturating_sub(before), 1);
    rig.clock.set(60 * SEC);
    assert_eq!(next_event(&mut rig.transport)?, None);
    assert_eq!(rig.watch.status().counters, readings);
    Ok(())
}

#[test]
fn a_closed_watcher_ends_the_read_with_closed() -> TestResult {
    let mut rig = rig("closed")?;
    rig.watch.close();
    assert!(rig.watch.is_closed());
    let mut frame = Frame::new();
    assert!(matches!(
        rig.transport.read(&mut frame),
        Err(BridgeError::Closed { .. })
    ));
    // The read stays closed: a reconnect makes no event either.
    assert!(matches!(
        rig.transport.read(&mut frame),
        Err(BridgeError::Closed { .. })
    ));
    Ok(())
}

#[test]
fn a_close_that_comes_during_the_wait_wakes_the_read() -> TestResult {
    let mut rig = rig("close-during-wait")?;
    let watch = Arc::clone(&rig.watch);
    let closer = std::thread::spawn(move || watch.close());
    let mut frame = Frame::new();
    // The fake waiter returns at once, so this read may end quiet before the close; it must
    // end closed after the close.
    let result = loop {
        match rig.transport.read(&mut frame) {
            Err(BridgeError::Timeout { .. }) => {}
            other => break other,
        }
    };
    closer.join().map_err(|_| "closer thread panicked")?;
    assert!(matches!(result, Err(BridgeError::Closed { .. })));
    Ok(())
}

#[test]
fn crash_cycle_emits_each_transition_within_one_second_and_one_restart() -> TestResult {
    let mut rig = rig("cycle")?;
    let mut subscriber = rig.watch.subscribe();

    // The modem crashes at 10.2 s. The kernel notice makes the watcher read at once.
    rig.clock.set(10 * SEC + 200 * MS);
    rig.kernel_set_state("remoteproc2", "crashed")?;
    let crashed = next_event(&mut rig.transport)?.ok_or("no crash event")?;
    assert_eq!(
        (crashed.from, crashed.to),
        (RemoteprocState::Running, RemoteprocState::Crashed)
    );
    assert_eq!(crashed.name, "mss");
    assert!(crashed.time.received_ns.saturating_sub(10 * SEC + 200 * MS) <= SEC);
    assert!(subscriber.poll().is_none());

    // It goes offline at 11.3 s and the kernel sends a change notice: read at once.
    rig.clock.set(11 * SEC + 300 * MS);
    rig.kernel_set_state("remoteproc2", "offline")?;
    rig.feed.notify();
    let offline = next_event(&mut rig.transport)?.ok_or("no offline event")?;
    assert_eq!(
        (offline.from, offline.to),
        (RemoteprocState::Crashed, RemoteprocState::Offline)
    );
    assert_eq!(offline.time.received_ns, 11 * SEC + 300 * MS);
    assert!(subscriber.poll().is_none());

    // It runs again at 11.9 s. The notice makes the watcher read at once: a restart.
    rig.clock.set(11 * SEC + 900 * MS);
    rig.kernel_set_state("remoteproc2", "running")?;
    let running = next_event(&mut rig.transport)?.ok_or("no running event")?;
    assert_eq!(
        (running.from, running.to),
        (RemoteprocState::Offline, RemoteprocState::Running)
    );
    assert!(running.time.received_ns.saturating_sub(11 * SEC + 900 * MS) <= SEC);

    assert_eq!(subscriber.poll(), Some(RestartNotice { restarts: 1 }));
    assert!(subscriber.poll().is_none());
    assert!(rig.watch.take_restart_flag());
    assert!(!rig.watch.take_restart_flag());
    let status = rig.watch.status();
    assert_eq!(status.counters.restarts, 1);
    assert_eq!(status.counters.missed_transitions, 0);
    assert_eq!(status.last_change_ns, Some(11 * SEC + 900 * MS));
    assert_eq!(next_event(&mut rig.transport)?, None);
    Ok(())
}

#[test]
fn new_coredump_marks_the_next_transition_only() -> TestResult {
    let mut rig = rig("devcd")?;
    rig.clock.set(11 * SEC);
    rig.kernel_set_state("remoteproc2", "crashed")?;
    let crashed = next_event(&mut rig.transport)?.ok_or("no crash event")?;
    assert!(!crashed.devcoredump_seen);

    // The dump appears while the processor is still crashed.
    rig.tree.add_dump("devcd1")?;
    // The new dump sends a device event, which asks the watcher to read.
    rig.watch.request_read();
    rig.clock.set(12 * SEC);
    assert_eq!(next_event(&mut rig.transport)?, None);
    assert_eq!(rig.watch.status().counters.devcoredumps, 1);

    rig.clock.set(13 * SEC);
    rig.kernel_set_state("remoteproc2", "offline")?;
    let offline = next_event(&mut rig.transport)?.ok_or("no offline event")?;
    assert!(offline.devcoredump_seen);

    rig.clock.set(14 * SEC);
    rig.kernel_set_state("remoteproc2", "running")?;
    let running = next_event(&mut rig.transport)?.ok_or("no running event")?;
    assert!(!running.devcoredump_seen);
    // The same dump is never counted twice.
    assert_eq!(rig.watch.status().counters.devcoredumps, 1);
    Ok(())
}

#[test]
fn coredump_with_the_crash_marks_the_crash_event() -> TestResult {
    let mut rig = rig("devcd-same")?;
    rig.tree.add_dump("devcd4")?;
    rig.kernel_set_state("remoteproc2", "crashed")?;
    rig.clock.set(11 * SEC);
    let crashed = next_event(&mut rig.transport)?.ok_or("no crash event")?;
    assert!(crashed.devcoredump_seen);
    Ok(())
}

#[test]
fn dumps_present_at_open_and_old_dumps_mark_nothing() -> TestResult {
    let tree = reference_tree("devcd-old")?;
    tree.add_dump("devcd1")?;
    let clock = FakeClock::at(10 * SEC);
    let feed = NoticeFeed::default();
    let watch = Arc::new(ModemWatch::new());
    let mut transport = RemoteprocTransport::new(Arc::clone(&watch), config(&tree, &clock, &feed));
    transport.open()?;
    assert_eq!(watch.status().counters.devcoredumps, 0);

    tree.add_dump("devcd2")?;
    watch.request_read();
    clock.set(11 * SEC);
    assert_eq!(next_event(&mut transport)?, None);
    assert_eq!(watch.status().counters.devcoredumps, 1);
    // 70 s later the dump is too old to mark a change.
    clock.set(81 * SEC);
    tree.set_state("remoteproc2", "offline")?;
    feed.notify();
    let offline = next_event(&mut transport)?.ok_or("no offline event")?;
    assert!(!offline.devcoredump_seen);
    Ok(())
}

#[test]
fn crashed_to_running_jump_counts_one_missed_transition() -> TestResult {
    let mut rig = rig("jump")?;
    let mut subscriber = rig.watch.subscribe();
    rig.clock.set(11 * SEC);
    rig.kernel_set_state("remoteproc2", "crashed")?;
    assert!(next_event(&mut rig.transport)?.is_some());
    // Offline and running both happen before the next reading.
    rig.kernel_set_state("remoteproc2", "running")?;
    rig.clock.set(12 * SEC);
    let running = next_event(&mut rig.transport)?.ok_or("no running event")?;
    assert_eq!(
        (running.from, running.to),
        (RemoteprocState::Crashed, RemoteprocState::Running)
    );
    let status = rig.watch.status();
    assert_eq!(status.counters.missed_transitions, 1);
    assert_eq!(status.counters.restarts, 1);
    assert_eq!(subscriber.poll(), Some(RestartNotice { restarts: 1 }));
    Ok(())
}

#[test]
fn link_loss_reads_the_state_at_once() -> TestResult {
    let mut rig = rig("link-down")?;
    rig.kernel_set_state("remoteproc2", "crashed")?;
    rig.clock.set(10 * SEC + 50 * MS);
    rig.watch.report_link_down();
    let crashed = next_event(&mut rig.transport)?.ok_or("link signal was ignored")?;
    assert_eq!(crashed.to, RemoteprocState::Crashed);
    assert_eq!(crashed.time.received_ns, 10 * SEC + 50 * MS);
    assert!(!rig.watch.read_requested());
    assert_eq!(rig.watch.status().counters.link_losses, 1);
    Ok(())
}

#[test]
fn restart_seen_only_on_the_link_is_a_restart_from_unknown() -> TestResult {
    let mut rig = rig("hidden")?;
    let mut subscriber = rig.watch.subscribe();

    // Every reading says running, but the QRTR link goes away and comes back.
    rig.clock.set(10 * SEC + 100 * MS);
    rig.watch.report_link_down();
    assert_eq!(next_event(&mut rig.transport)?, None);
    rig.clock.set(10 * SEC + 400 * MS);
    rig.watch.report_link_up();
    let event = next_event(&mut rig.transport)?.ok_or("no inferred restart")?;
    assert_eq!(
        (event.from, event.to),
        (RemoteprocState::Unknown, RemoteprocState::Running)
    );
    let status = rig.watch.status();
    assert_eq!(status.counters.missed_transitions, 2);
    assert_eq!(status.counters.restarts, 1);
    assert_eq!(subscriber.poll(), Some(RestartNotice { restarts: 1 }));

    // The evidence is used up: the next round is quiet.
    rig.clock.set(12 * SEC);
    assert_eq!(next_event(&mut rig.transport)?, None);
    assert_eq!(rig.watch.status().counters.restarts, 1);
    Ok(())
}

#[test]
fn link_return_after_a_seen_crash_is_one_restart_not_two() -> TestResult {
    let mut rig = rig("link-seen")?;
    rig.watch.report_link_down();
    rig.kernel_set_state("remoteproc2", "crashed")?;
    assert!(next_event(&mut rig.transport)?.is_some());
    rig.kernel_set_state("remoteproc2", "running")?;
    rig.watch.report_link_up();
    let running = next_event(&mut rig.transport)?.ok_or("no running event")?;
    assert_eq!(running.from, RemoteprocState::Crashed);
    rig.clock.set(12 * SEC);
    assert_eq!(next_event(&mut rig.transport)?, None);
    assert_eq!(rig.watch.status().counters.restarts, 1);
    Ok(())
}

#[test]
fn normal_stop_after_a_link_loss_is_one_transition() -> TestResult {
    let mut rig = rig("stop")?;
    rig.watch.report_link_down();
    assert_eq!(next_event(&mut rig.transport)?, None);
    rig.kernel_set_state("remoteproc2", "offline")?;
    rig.clock.set(11 * SEC);
    let offline = next_event(&mut rig.transport)?.ok_or("no offline event")?;
    assert_eq!(
        (offline.from, offline.to),
        (RemoteprocState::Running, RemoteprocState::Offline)
    );
    assert_eq!(rig.watch.status().counters.missed_transitions, 0);
    assert_eq!(rig.watch.status().counters.restarts, 0);
    Ok(())
}

#[test]
fn notice_wait_failure_does_not_lose_later_changes() -> TestResult {
    let mut rig = rig("notice-fail")?;
    rig.feed.fail_next_wait();
    assert_eq!(next_event(&mut rig.transport)?, None);
    // The notice file is opened again at the next reading.
    rig.kernel_set_state("remoteproc2", "crashed")?;
    rig.clock.set(11 * SEC);
    let event = next_event(&mut rig.transport)?.ok_or("the crash was missed")?;
    assert_eq!(event.to, RemoteprocState::Crashed);
    assert!(rig.transport.has_notice_file());
    Ok(())
}

#[test]
fn notice_without_a_change_gives_no_event() -> TestResult {
    let mut rig = rig("notice-same")?;
    rig.feed.notify();
    assert_eq!(next_event(&mut rig.transport)?, None);
    assert_eq!(rig.watch.status().counters.restarts, 0);
    Ok(())
}

#[test]
fn unreadable_state_reads_unknown_and_coming_back_is_a_restart() -> TestResult {
    let mut rig = rig("vanish")?;
    let mut subscriber = rig.watch.subscribe();
    rig.tree.remove("remoteproc2")?;
    // The processor leaves: a device event asks the watcher to read.
    rig.watch.request_read();
    rig.clock.set(11 * SEC);
    let lost = next_event(&mut rig.transport)?.ok_or("no unknown event")?;
    assert_eq!(
        (lost.from, lost.to),
        (RemoteprocState::Running, RemoteprocState::Unknown)
    );
    assert_eq!(rig.watch.status().state_text(), "unknown");
    assert!(rig.watch.status().counters.read_errors >= 1);
    assert!(rig.transport.node().is_none());
    assert!(!rig.transport.has_notice_file());

    rig.tree.add("remoteproc2", "mss", "running")?;
    rig.watch.request_read();
    rig.clock.set(12 * SEC);
    let back = next_event(&mut rig.transport)?.ok_or("no running event")?;
    assert_eq!(
        (back.from, back.to),
        (RemoteprocState::Unknown, RemoteprocState::Running)
    );
    assert_eq!(subscriber.poll(), Some(RestartNotice { restarts: 1 }));
    Ok(())
}

#[test]
fn unknown_state_text_is_not_running() -> TestResult {
    let mut rig = rig("unknown-text")?;
    rig.kernel_set_state("remoteproc2", "suspended")?;
    rig.clock.set(11 * SEC);
    let event = next_event(&mut rig.transport)?.ok_or("no event")?;
    assert_eq!(event.to, RemoteprocState::Unknown);
    rig.kernel_set_state("remoteproc2", "running")?;
    rig.clock.set(12 * SEC);
    let event = next_event(&mut rig.transport)?.ok_or("no event")?;
    assert_eq!(event.to, RemoteprocState::Running);
    assert_eq!(rig.watch.status().counters.restarts, 1);
    Ok(())
}

#[test]
fn reconnect_keeps_the_state_and_sees_changes_made_while_closed() -> TestResult {
    let mut rig = rig("reconnect")?;
    rig.transport.close()?;
    rig.transport.close()?;
    assert!(!rig.transport.has_notice_file());
    rig.kernel_set_state("remoteproc2", "crashed")?;

    let mut second = RemoteprocTransport::new(
        Arc::clone(&rig.watch),
        config(&rig.tree, &rig.clock, &rig.feed),
    );
    second.open()?;
    let event = next_event(&mut second)?.ok_or("change while closed was lost")?;
    assert_eq!(
        (event.from, event.to),
        (RemoteprocState::Running, RemoteprocState::Crashed)
    );
    Ok(())
}

#[test]
fn offline_at_start_then_running_is_a_restart() -> TestResult {
    let tree = FakeTree::new("start-offline")?;
    tree.add("remoteproc0", "mss", "offline")?;
    let clock = FakeClock::at(SEC);
    let feed = NoticeFeed::default();
    let watch = Arc::new(ModemWatch::new());
    let mut subscriber = watch.subscribe();
    let mut transport = RemoteprocTransport::new(Arc::clone(&watch), config(&tree, &clock, &feed));
    transport.open()?;
    assert_eq!(next_event(&mut transport)?, None);
    tree.set_state("remoteproc0", "running")?;
    feed.notify();
    clock.set(2 * SEC);
    let event = next_event(&mut transport)?.ok_or("no running event")?;
    assert_eq!(
        (event.from, event.to),
        (RemoteprocState::Offline, RemoteprocState::Running)
    );
    assert_eq!(subscriber.poll(), Some(RestartNotice { restarts: 1 }));
    Ok(())
}

#[test]
fn open_without_a_modem_fails_and_a_later_open_finds_it() -> TestResult {
    let tree = FakeTree::new("no-modem")?;
    tree.add("remoteproc0", "adsp", "running")?;
    let clock = FakeClock::at(SEC);
    let feed = NoticeFeed::default();
    let watch = Arc::new(ModemWatch::new());
    let mut transport = RemoteprocTransport::new(Arc::clone(&watch), config(&tree, &clock, &feed));
    assert!(matches!(transport.open(), Err(BridgeError::Io { .. })));
    assert_eq!(watch.status().state, RemoteprocState::Unknown);

    tree.add("remoteproc3", "mss", "running")?;
    transport.open()?;
    assert_eq!(
        transport.node().map(|n| n.entry.as_str()),
        Some("remoteproc3")
    );
    Ok(())
}

#[test]
fn profile_name_hint_selects_the_processor() -> TestResult {
    let tree = FakeTree::new("hint")?;
    tree.add("remoteproc0", "mss", "running")?;
    tree.add("remoteproc1", "modem", "running")?;
    let clock = FakeClock::at(SEC);
    let feed = NoticeFeed::default();
    let watch = Arc::new(ModemWatch::new());
    watch.set_name_hint(Some("modem"))?;
    let mut transport = RemoteprocTransport::new(Arc::clone(&watch), config(&tree, &clock, &feed));
    transport.open()?;
    assert_eq!(
        transport.node().map(|n| n.entry.as_str()),
        Some("remoteproc1")
    );
    Ok(())
}

#[test]
fn read_before_open_is_refused_and_open_twice_is_a_no_op() -> TestResult {
    let tree = reference_tree("not-open")?;
    let clock = FakeClock::at(SEC);
    let feed = NoticeFeed::default();
    let mut transport =
        RemoteprocTransport::new(Arc::new(ModemWatch::new()), config(&tree, &clock, &feed));
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::NotOpen { .. })
    ));
    transport.open()?;
    transport.open()?;
    assert!(transport.node().is_some());
    Ok(())
}

#[test]
fn device_setup_uses_the_kernel_paths() {
    let cfg = WatcherConfig::device();
    assert_eq!(cfg.root, std::path::Path::new("/sys/class/remoteproc"));
    assert_eq!(
        cfg.devcoredump_root,
        std::path::Path::new("/sys/class/devcoredump")
    );
}
