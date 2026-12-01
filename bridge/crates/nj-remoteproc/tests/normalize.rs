//! Remote processor records become `ModemCrash` events.

use nj_core::{
    ClockFit, LogPacketRecord, Normalize, NormalizeContext, Record, RecordTime, RemoteprocEvent,
    RemoteprocState,
};
use nj_proto::v1::modem_crash::ModemState;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, NormalizedEvent, Source};
use nj_remoteproc::{RemoteprocNormalizer, to_event};

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn record(from: RemoteprocState, to: RemoteprocState) -> RemoteprocEvent {
    let mut event = RemoteprocEvent::new(RecordTime::received(42_000));
    event.name = "mss".to_owned();
    event.from = from;
    event.to = to;
    event.devcoredump_seen = true;
    event
}

fn modem_crash(event: &NormalizedEvent) -> Option<&nj_proto::v1::ModemCrash> {
    match event.body.as_ref() {
        Some(Body::ModemCrash(body)) => Some(body),
        _ => None,
    }
}

#[test]
fn event_carries_the_states_and_the_envelope() -> TestResult {
    let event = to_event(
        &record(RemoteprocState::Running, RemoteprocState::Crashed),
        42_000,
        7,
        1_700_000_000_000,
    );
    assert_eq!(event.seq, 7);
    assert_eq!(event.ts_elapsed_ns, 42_000);
    assert_eq!(event.ts_wall_ms, 1_700_000_000_000);
    assert_eq!(event.sim, -1);
    assert_eq!(event.source, Source::Sysfs as i32);
    assert_eq!(event.confidence, Confidence::High as i32);
    assert_eq!(event.backend, "qualcomm");
    let body = modem_crash(&event).ok_or("no modem crash body")?;
    assert_eq!(body.subsystem, "mss");
    assert_eq!(body.from_state, ModemState::Running as i32);
    assert_eq!(body.to_state, ModemState::Crashed as i32);
    assert!(body.devcoredump);
    assert!(body.last_cell.is_none());
    Ok(())
}

#[test]
fn every_state_maps_and_unknown_is_unspecified() -> TestResult {
    for (state, expected) in [
        (RemoteprocState::Running, ModemState::Running),
        (RemoteprocState::Crashed, ModemState::Crashed),
        (RemoteprocState::Offline, ModemState::Offline),
        (RemoteprocState::Unknown, ModemState::Unspecified),
    ] {
        let event = to_event(&record(state, state), 0, 1, 0);
        let body = modem_crash(&event).ok_or("no modem crash body")?;
        assert_eq!(body.to_state, expected as i32);
        assert_eq!(body.from_state, expected as i32);
    }
    Ok(())
}

#[test]
fn normalizer_handles_only_remoteproc_records_with_rising_numbers() -> TestResult {
    let clock = ClockFit::new(1.0)?;
    let ctx = NormalizeContext::new(&clock);
    let mut normalizer = RemoteprocNormalizer::new();
    let mut out = Vec::new();

    let other = Record::LogPacket(LogPacketRecord::new(RecordTime::received(1)));
    assert_eq!(normalizer.normalize(&other, &ctx, &mut out)?, 0);
    assert!(out.is_empty());

    let first = Record::Remoteproc(record(RemoteprocState::Running, RemoteprocState::Crashed));
    let second = Record::Remoteproc(record(RemoteprocState::Crashed, RemoteprocState::Offline));
    assert_eq!(normalizer.normalize(&first, &ctx, &mut out)?, 1);
    assert_eq!(normalizer.normalize(&second, &ctx, &mut out)?, 1);
    let seqs: Vec<u64> = out.iter().map(|e| e.seq).collect();
    assert_eq!(seqs.len(), 2);
    assert!(seqs.windows(2).all(|pair| pair.first() < pair.last()));
    // No modem clock: the event time is the receive time.
    assert!(out.iter().all(|e| e.ts_elapsed_ns == 42_000));
    assert!(out.iter().all(|e| e.ts_wall_ms > 0));
    Ok(())
}
