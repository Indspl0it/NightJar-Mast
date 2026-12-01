//! A session with a research stream: data arrives promptly, the session thread sleeps while
//! nothing happens, and the stream stops when research mode ends.
//!
//! This is its own test binary because the raw research ring is one ring for the whole process.

#![cfg(any(target_os = "linux", target_os = "android"))]
#![allow(dead_code)]

#[path = "server/support.rs"]
mod support;

use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use nj_ipc::raw;
use nj_proto::v1::{Frame, StreamKind, frame};

use support::{Harness, TestResult, WAIT, subscribe};

static RESEARCH_ON: AtomicBool = AtomicBool::new(false);

fn research_on() -> bool {
    RESEARCH_ON.load(Ordering::SeqCst)
}

fn wait_for(mut check: impl FnMut() -> bool) -> TestResult {
    let deadline = Instant::now().checked_add(WAIT).ok_or("time overflow")?;
    while !check() {
        if Instant::now() >= deadline {
            return Err("condition not met before the time limit".into());
        }
        thread::sleep(Duration::from_millis(10));
    }
    Ok(())
}

/// How many loop turns the session thread makes in `window`.
fn turns_in(harness: &Harness, window: Duration) -> Result<u64, Box<dyn std::error::Error>> {
    let before = harness.server()?.session_turns();
    thread::sleep(window);
    Ok(harness.server()?.session_turns().saturating_sub(before))
}

/// The most turns that a quiet session may make in 2 s. It has no timer, so it makes none; the
/// limit leaves room for a late wake from the set-up. A 10 ms poll would make 200.
const QUIET_TURNS_MAX: u64 = 3;

#[test]
fn research_streams_wake_the_session_only_when_there_is_data() -> TestResult {
    let harness = Harness::start_configured("research", support::RING_BYTES, |config| {
        config.raw_streaming = research_on;
    })?;
    let mut client = harness.connect()?;
    let _ = client.setup(harness.uid, None)?;
    client.send(&subscribe(&[StreamKind::RawFrames], None))?;
    // Both subscriptions (events, then the research stream) reach the handler.
    wait_for(|| {
        harness
            .recorder
            .calls()
            .iter()
            .filter(|c| c.starts_with("subscribed"))
            .count()
            >= 2
    })?;

    // Research mode off: the session waits and makes no turn.
    let off = turns_in(&harness, Duration::from_secs(2))?;
    assert!(
        off <= QUIET_TURNS_MAX,
        "{off} turns in 2 s with research off"
    );

    // Research mode on: the push of the app wakes the session, which reads the mode again.
    RESEARCH_ON.store(true, Ordering::SeqCst);
    raw::global().notify_research_change();
    wait_for(|| raw::global().streaming())?;
    // Let the first turns settle, then count a quiet window with the streams running.
    thread::sleep(Duration::from_millis(200));
    let idle = turns_in(&harness, Duration::from_secs(2))?;
    assert!(
        idle <= QUIET_TURNS_MAX,
        "{idle} turns in 2 s with a quiet stream"
    );

    // A pushed frame arrives promptly.
    let start = Instant::now();
    raw::global()
        .push_frame(1_000, &[0x10, 0x00, 0x01])
        .ok_or("the ring refused the frame")?;
    let first = loop {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::RawBatch(batch)),
            }) => break batch,
            Some(_) => {}
            None => return Err("the server closed the connection".into()),
        }
    };
    assert!(
        start.elapsed() < Duration::from_millis(500),
        "{:?}",
        start.elapsed()
    );
    assert_eq!(first.records.len(), 1);

    // A burst arrives whole. How many batches it takes depends on timing, so this
    // test does not count them; the grouping itself is tested in raw.rs without a session.
    for n in 0..200_i64 {
        raw::global()
            .push_frame(2_000 + n, &[0x10, 0x00, 0x02])
            .ok_or("the ring refused a frame")?;
    }
    let mut records = 0_usize;
    let mut batches = 0_usize;
    while records < 200 {
        match client.recv_message(WAIT)? {
            Some(Frame {
                body: Some(frame::Body::RawBatch(batch)),
            }) => {
                records = records.saturating_add(batch.records.len());
                batches = batches.saturating_add(1);
            }
            Some(_) => {}
            None => return Err("the server closed the connection".into()),
        }
    }
    assert_eq!(records, 200);
    assert!(batches >= 1);

    // Research mode off again: the stream stops and the session goes back to sleep.
    RESEARCH_ON.store(false, Ordering::SeqCst);
    raw::global().notify_research_change();
    wait_for(|| !raw::global().streaming())?;
    thread::sleep(Duration::from_millis(200));
    let after = turns_in(&harness, Duration::from_secs(2))?;
    assert!(
        after <= QUIET_TURNS_MAX,
        "{after} turns in 2 s after research ended"
    );
    raw::global()
        .push_frame(9_000, &[0x10, 0x00, 0x03])
        .ok_or("the ring refused the frame")?;
    thread::sleep(Duration::from_millis(300));
    // No RawBatch may arrive now: the cursor follows the ring while research mode is off.
    while let Ok(Some(frame)) = client.recv(Duration::from_millis(200)) {
        assert!(
            !matches!(frame.body, Some(frame::Body::RawBatch(_))),
            "a batch arrived after research mode ended"
        );
    }
    Ok(())
}
