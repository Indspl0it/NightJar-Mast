//! Turns modem client records into `ModemClientSeen` events for the app.

use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use nj_core::{
    BridgeError, ModemClientEvent, ModemClientKind, Normalize, NormalizeContext, Record,
};
use nj_proto::v1::modem_client_seen::Channel;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, ModemClientSeen, NormalizedEvent, Source};

/// The backend name of the events.
pub const BACKEND: &str = "qualcomm";

/// The SIM slot value for an event about the whole device.
const WHOLE_DEVICE: i32 = -1;

/// The sequence number of the next event. One counter for the whole process. The IPC layer
/// owns the numbers that the app sees and may replace this value.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

fn channel(kind: ModemClientKind) -> Channel {
    match kind {
        ModemClientKind::Qrtr => Channel::AfQipcrtr,
        ModemClientKind::DiagRouter => Channel::DiagNode,
        ModemClientKind::QmiNode => Channel::QmiNode,
        _ => Channel::Unspecified,
    }
}

fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

/// Builds the event for one modem client record.
///
/// The source is `/proc` (`SOURCE_PROC`). A known channel kind is a raw fact, so the
/// confidence is high. The unknown kind comes from the unlisted-inode guess, so it has low
/// confidence and `CHANNEL_UNSPECIFIED`. Only processes off the known-client list come here,
/// so `allow_listed` is false. A process ID or user ID that does not fit the event field is
/// sent as -1.
pub fn to_event(
    record: &ModemClientEvent,
    ts_elapsed_ns: i64,
    seq: u64,
    ts_wall_ms: i64,
) -> NormalizedEvent {
    let channel = channel(record.kind);
    let confidence = if channel == Channel::Unspecified {
        Confidence::Low
    } else {
        Confidence::High
    };
    NormalizedEvent {
        seq,
        ts_elapsed_ns,
        sim: WHOLE_DEVICE,
        source: Source::Proc as i32,
        confidence: confidence as i32,
        backend: BACKEND.to_owned(),
        ts_wall_ms,
        body: Some(Body::ModemClientSeen(ModemClientSeen {
            pid: i32::try_from(record.pid).unwrap_or(-1),
            uid: i32::try_from(record.uid).unwrap_or(-1),
            process_name: record.exe.clone(),
            channel: channel as i32,
            allow_listed: false,
        })),
        ..Default::default()
    }
}

/// The normalizer for [`Record::ModemClient`]. It ignores every other record kind.
#[derive(Debug, Default, Clone, Copy)]
pub struct SockAuditNormalizer;

impl SockAuditNormalizer {
    /// Makes a normalizer.
    pub fn new() -> Self {
        Self
    }
}

impl Normalize<NormalizedEvent> for SockAuditNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::ModemClient(event) = record else {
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
