//! Turns remote processor records into `ModemCrash` events for the app.

use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use nj_core::{BridgeError, Normalize, NormalizeContext, Record, RemoteprocEvent, RemoteprocState};
use nj_proto::v1::modem_crash::ModemState;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, ModemCrash, NormalizedEvent, Source};

/// The backend name of the events.
pub const BACKEND: &str = "qualcomm";

/// The SIM slot value for an event about the whole device.
const WHOLE_DEVICE: i32 = -1;

/// The sequence number of the next event. One counter for the whole process, so the numbers
/// stay monotonic when the bridge makes new normalizers.
///
/// This counter is local to the watcher events and starts again at 1 when the bridge starts.
/// The IPC layer owns the sequence numbers that the app sees across sources and restarts, and
/// may replace this value.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

fn modem_state(state: RemoteprocState) -> ModemState {
    match state {
        RemoteprocState::Running => ModemState::Running,
        RemoteprocState::Crashed => ModemState::Crashed,
        RemoteprocState::Offline => ModemState::Offline,
        _ => ModemState::Unspecified,
    }
}

fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

/// Builds the event for one state change.
///
/// The source is the kernel state file (`SOURCE_SYSFS`), a raw fact, so the confidence is
/// high. The event is about the whole device (`sim = -1`). An unknown state maps to
/// `MODEM_STATE_UNSPECIFIED`. It usually comes from a failed read of the state file, so it is
/// weak evidence: a consumer must not read a change to or from it as a confirmed modem crash.
/// The `devcoredump` flag means a dump of any device appeared near the change.
pub fn to_event(
    record: &RemoteprocEvent,
    ts_elapsed_ns: i64,
    seq: u64,
    ts_wall_ms: i64,
) -> NormalizedEvent {
    NormalizedEvent {
        seq,
        ts_elapsed_ns,
        sim: WHOLE_DEVICE,
        source: Source::Sysfs as i32,
        confidence: Confidence::High as i32,
        backend: BACKEND.to_owned(),
        ts_wall_ms,
        body: Some(Body::ModemCrash(ModemCrash {
            subsystem: record.name.clone(),
            from_state: modem_state(record.from) as i32,
            to_state: modem_state(record.to) as i32,
            devcoredump: record.devcoredump_seen,
            crash_marker_seq: 0,
            last_cell: None,
            // The bridge wiring stamps the restart record number after this step.
            restart_generation: 0,
            restart_count: 0,
            unseen_restarts: 0,
        })),
        ..Default::default()
    }
}

/// The normalizer for [`Record::Remoteproc`]. It ignores every other record kind.
#[derive(Debug, Default, Clone, Copy)]
pub struct RemoteprocNormalizer;

impl RemoteprocNormalizer {
    /// Makes a normalizer.
    pub fn new() -> Self {
        Self
    }
}

impl Normalize<NormalizedEvent> for RemoteprocNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::Remoteproc(event) = record else {
            return Ok(0);
        };
        let seq = NEXT_SEQ.fetch_add(1, Ordering::Relaxed);
        out.push(to_event(
            event,
            ctx.elapsed_ns(&event.time),
            seq,
            wall_clock_ms(),
        ));
        Ok(1)
    }
}
