//! Wiring of the crash snapshot writer.
//!
//! [`register`] adds the `crash` sink. The sink sees every normalized event on the writer
//! thread, in order, and keeps the last 60 s of them (at most one snapshot file of bytes) in a
//! [`RecordWindow`]. Each event is stored the way the main ring stores it: one encoded IPC frame
//! with a one-event `EventBatch`, ring kind `EVENT_RECORD_KIND`.
//!
//! When a `ModemCrash` event with `to_state = CRASHED` comes from the remote processor watcher,
//! the sink writes `crash/<ts>.njr` through [`CrashWriter`]: a [`CrashMarker`] (the sink seq of
//! the crash event, its time and the state before the crash) and the window records before
//! it. The crash event itself goes into the main ring through the IPC sink, so the ring holds
//! the marker record. Each record goes into at most one snapshot, also when crashes come less
//! than 60 s apart, and the directory keeps the newest eight snapshots.
//!
//! The main ring belongs to the IPC server, so this sink keeps its own window and its own seq.
//! The seq starts after the last record of the stored snapshots, so it rises over a restart.
//!
//! Writing a snapshot (at most 8 MiB, synced) blocks the writer thread for a short time. It
//! happens only after a modem crash.

use log::{info, warn};
use nj_core::BridgeError;
use nj_ipc::encode_frame;
use nj_ipc::limits::EVENT_RECORD_KIND;
use nj_proto::v1::modem_crash::ModemState;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{EventBatch, Frame, NormalizedEvent, frame};
use nj_ringbuf::crash::{CrashMarker, CrashWriter, FromState, RecordWindow};
use nj_ringbuf::ring::RingRecord;

use super::{EventSink, Registry, SinkContext};

/// Registers the crash snapshot sink.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_sink("crash", make_sink);
}

fn make_sink(context: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
    let writer = CrashWriter::open(&context.state_dir).map_err(|err| BridgeError::Io {
        op: "crash snapshot directory",
        source: std::io::Error::other(err.to_string()),
    })?;
    Ok(Box::new(CrashSink::new(writer)))
}

/// The state before the crash when `event` reports a modem crash. `None` for every other event.
fn crash_from_state(event: &NormalizedEvent) -> Option<FromState> {
    let Some(Body::ModemCrash(crash)) = &event.body else {
        return None;
    };
    if crash.to_state() != ModemState::Crashed {
        return None;
    }
    Some(match crash.from_state() {
        ModemState::Running => FromState::Running,
        ModemState::Offline => FromState::Offline,
        ModemState::Crashed => FromState::Crashed,
        ModemState::Unspecified => FromState::Unknown,
    })
}

/// The ring payload of one event: an IPC frame with a one-event batch.
fn encode_event(event: &NormalizedEvent, seq: u64) -> Option<Vec<u8>> {
    let frame = Frame {
        body: Some(frame::Body::EventBatch(EventBatch {
            first_seq: Some(seq),
            last_seq: Some(seq),
            events: vec![event.clone()],
            dropped: 0,
        })),
    };
    encode_frame(&frame).ok()
}

/// Keeps the window and writes a snapshot at each modem crash.
struct CrashSink {
    writer: CrashWriter,
    window: RecordWindow,
    next_seq: u64,
    encode_failures: u64,
    write_failures: u64,
    /// The seq that [`EventSink::prepare`] took for the crash event that `send` gets next.
    reserved_seq: Option<u64>,
}

impl CrashSink {
    fn new(writer: CrashWriter) -> Self {
        let next_seq = writer
            .last_copied_seq()
            .map_or(1, |last| last.saturating_add(1));
        Self {
            writer,
            window: RecordWindow::new(),
            next_seq,
            encode_failures: 0,
            write_failures: 0,
            reserved_seq: None,
        }
    }

    fn take_seq(&mut self) -> u64 {
        let seq = self.next_seq;
        self.next_seq = seq.saturating_add(1);
        seq
    }

    fn snapshot(&mut self, marker: &CrashMarker) {
        let records = self.window.select(marker, self.writer.last_copied_seq());
        match self.writer.write(marker, records) {
            Ok(outcome) => info!(
                "crash: snapshot {} with {} records, {} left out, {} old snapshots deleted",
                outcome.info.path.display(),
                outcome.records,
                outcome.left_out,
                outcome.pruned
            ),
            Err(err) => {
                self.write_failures = self.write_failures.saturating_add(1);
                warn!("crash: the snapshot could not be written: {err}");
            }
        }
    }
}

impl EventSink for CrashSink {
    fn name(&self) -> &'static str {
        "crash"
    }

    fn prepare(&mut self, event: &mut NormalizedEvent) {
        self.reserved_seq = None;
        if crash_from_state(event).is_none() {
            return;
        }
        // The seq is the one that the marker and the ring record of this crash event get, so the
        // event says which snapshot it belongs to. The restart record keeps it for the restart.
        let seq = self.take_seq();
        self.reserved_seq = Some(seq);
        if let Some(Body::ModemCrash(crash)) = &mut event.body {
            crash.crash_marker_seq = seq;
        }
        if let Some(store) = crate::restart_record::global() {
            store.note_crash_marker(seq, event.ts_elapsed_ns);
        }
    }

    fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
        let seq = match self.reserved_seq.take() {
            Some(seq) => seq,
            None => self.take_seq(),
        };
        // A negative time is not valid boot time. It reads as 0, so the record is old and
        // never widens a window.
        let ts = u64::try_from(event.ts_elapsed_ns).unwrap_or(0);
        if let Some(from_state) = crash_from_state(event) {
            self.snapshot(&CrashMarker {
                seq,
                ts_elapsed_ns: ts,
                from_state,
            });
        }
        match encode_event(event, seq) {
            Some(payload) => self.window.push(RingRecord {
                seq,
                ts_elapsed_ns: ts,
                kind: EVENT_RECORD_KIND,
                payload,
            }),
            None => {
                self.encode_failures = self.encode_failures.saturating_add(1);
            }
        }
        Ok(())
    }

    fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
        // Lost events are not in the window. The snapshot shows the seq hole they leave.
        Ok(())
    }

    fn close(&mut self) {
        if self.encode_failures > 0 || self.write_failures > 0 {
            warn!(
                "crash: {} events could not be encoded, {} snapshots could not be written",
                self.encode_failures, self.write_failures
            );
        }
    }
}

#[cfg(test)]
#[allow(
    clippy::arithmetic_side_effects,
    reason = "test code: an overflow panic fails the test, which is wanted"
)]
mod tests {
    use std::fs;
    use std::path::{Path, PathBuf};

    use nj_core::{RecordTime, RemoteprocEvent, RemoteprocState};
    use nj_proto::v1::CellObserved;
    use nj_remoteproc::to_event;
    use nj_ringbuf::crash::{list_snapshots, read_snapshot};

    use super::*;

    const S: i64 = 1_000_000_000;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(tag: &str) -> Self {
            let path =
                std::env::temp_dir().join(format!("nj-crash-wiring-{tag}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&path);
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn cell_event(ts: i64) -> NormalizedEvent {
        NormalizedEvent {
            ts_elapsed_ns: ts,
            body: Some(Body::CellObserved(CellObserved::default())),
            ..NormalizedEvent::default()
        }
    }

    /// The event that the remote processor watcher makes for a state change.
    fn modem_event(from: RemoteprocState, to: RemoteprocState, ts: i64) -> NormalizedEvent {
        let mut record = RemoteprocEvent::new(RecordTime::received(ts));
        record.name = "mss".to_owned();
        record.from = from;
        record.to = to;
        to_event(&record, ts, 0, 0)
    }

    fn sink(dir: &TempDir) -> CrashSink {
        CrashSink::new(CrashWriter::open(dir.path()).unwrap())
    }

    #[test]
    fn register_adds_the_crash_sink() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.sinks().iter().any(|named| named.name == "crash"));
    }

    #[test]
    fn a_modem_crash_writes_a_snapshot_of_the_last_sixty_seconds() {
        let dir = TempDir::new("crash");
        let mut sink = sink(&dir);
        for s in 0..90 {
            sink.send(&cell_event(s * S)).unwrap();
        }
        let crash = modem_event(RemoteprocState::Running, RemoteprocState::Crashed, 90 * S);
        sink.send(&crash).unwrap();
        let list = list_snapshots(dir.path()).unwrap();
        assert_eq!(list.len(), 1);
        let snap = read_snapshot(&list[0].path).unwrap();
        assert_eq!(snap.marker.from_state, FromState::Running);
        assert_eq!(snap.marker.seq, 91);
        assert_eq!(snap.records.len(), 60);
        assert!(snap.records.iter().all(|r| r.kind == EVENT_RECORD_KIND));
    }

    #[test]
    fn other_modem_changes_write_nothing() {
        let dir = TempDir::new("other");
        let mut sink = sink(&dir);
        sink.send(&modem_event(
            RemoteprocState::Crashed,
            RemoteprocState::Running,
            S,
        ))
        .unwrap();
        sink.send(&modem_event(
            RemoteprocState::Running,
            RemoteprocState::Offline,
            2 * S,
        ))
        .unwrap();
        sink.send(&modem_event(
            RemoteprocState::Unknown,
            RemoteprocState::Unknown,
            3 * S,
        ))
        .unwrap();
        assert!(list_snapshots(dir.path()).unwrap().is_empty());
    }

    #[test]
    fn crashes_twenty_seconds_apart_share_no_record() {
        let dir = TempDir::new("twice");
        let mut sink = sink(&dir);
        for s in 0..50 {
            sink.send(&cell_event(s * S)).unwrap();
        }
        sink.send(&modem_event(
            RemoteprocState::Running,
            RemoteprocState::Crashed,
            50 * S,
        ))
        .unwrap();
        for s in 51..70 {
            sink.send(&cell_event(s * S)).unwrap();
        }
        sink.send(&modem_event(
            RemoteprocState::Crashed,
            RemoteprocState::Crashed,
            70 * S,
        ))
        .unwrap();
        let list = list_snapshots(dir.path()).unwrap();
        assert_eq!(list.len(), 2);
        let a = read_snapshot(&list[0].path).unwrap();
        let b = read_snapshot(&list[1].path).unwrap();
        assert!(b.records.first().unwrap().seq > a.last_seq().unwrap());
        assert_eq!(b.marker.from_state, FromState::Crashed);
    }

    #[test]
    fn seq_continues_after_a_restart() {
        let dir = TempDir::new("restart");
        {
            let mut first = sink(&dir);
            for s in 0..5 {
                first.send(&cell_event(s * S)).unwrap();
            }
            first
                .send(&modem_event(
                    RemoteprocState::Running,
                    RemoteprocState::Crashed,
                    5 * S,
                ))
                .unwrap();
        }
        let second = sink(&dir);
        assert_eq!(second.next_seq, 6);
    }

    fn marker_of(event: &NormalizedEvent) -> u64 {
        match &event.body {
            Some(Body::ModemCrash(crash)) => crash.crash_marker_seq,
            _ => 0,
        }
    }

    #[test]
    fn a_crash_event_carries_the_seq_of_its_marker() {
        let dir = TempDir::new("prepare");
        let mut sink = sink(&dir);
        let mut cell = cell_event(1);
        sink.prepare(&mut cell);
        assert_eq!(cell, cell_event(1));
        sink.send(&cell).unwrap();

        let mut crash = modem_event(RemoteprocState::Running, RemoteprocState::Crashed, 2 * S);
        sink.prepare(&mut crash);
        let seq = marker_of(&crash);
        // The cell event took seq 1, so the crash event takes seq 2, and the next event 3.
        assert_eq!(seq, 2);
        sink.send(&crash).unwrap();
        assert_eq!(sink.next_seq, 3);
        assert_eq!(list_snapshots(dir.path()).unwrap().len(), 1);
    }

    #[test]
    fn a_state_change_that_is_no_crash_gets_no_marker_and_keeps_its_seq_order() {
        let dir = TempDir::new("prepare-other");
        let mut sink = sink(&dir);
        let mut offline = modem_event(RemoteprocState::Running, RemoteprocState::Offline, S);
        sink.prepare(&mut offline);
        assert_eq!(marker_of(&offline), 0);
        sink.send(&offline).unwrap();
        let mut running = modem_event(RemoteprocState::Offline, RemoteprocState::Running, 2 * S);
        sink.prepare(&mut running);
        assert_eq!(marker_of(&running), 0);
        sink.send(&running).unwrap();
        assert_eq!(sink.next_seq, 3);
    }

    #[test]
    fn negative_times_do_not_panic() {
        let dir = TempDir::new("negative");
        let mut sink = sink(&dir);
        sink.send(&cell_event(-5)).unwrap();
        sink.send(&modem_event(
            RemoteprocState::Running,
            RemoteprocState::Crashed,
            -1,
        ))
        .unwrap();
        assert_eq!(list_snapshots(dir.path()).unwrap().len(), 1);
        assert!(sink.dropped(4).is_ok());
        sink.close();
    }
}
