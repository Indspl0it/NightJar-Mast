//! Wiring of the health aggregator.
//!
//! [`register`] adds the `health` sink. The sink starts one reporter thread. The thread blocks on
//! the change hub of the [`nj_health::global_board`] and makes a report when a board value
//! changed. It has no timer of any kind. The silence of the DIAG
//! stream is judged when a report is made, from the last frame time: a report is made at each
//! change and at each read of the health by the app ([`nj_health::HealthBoard::report`]). Each
//! report goes to the board:
//!
//! * the latest snapshot, which the IPC server can read for its `Health` message.
//!
//! The thread logs each flag change (`diag_silent`) one time, not at every report.
//! It reads no file and opens no socket.

use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread::JoinHandle;

use log::{info, warn};
use nj_core::{BridgeError, Wait};
use nj_health::{FlagChange, HealthBoard, HealthReport, InstallLevel, global_board};
use nj_proto::v1::NormalizedEvent;

use super::{EventSink, Registry, SinkContext};

/// Registers the health sink.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_sink("health", make_sink);
}

fn make_sink(_context: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
    let board = global_board();
    // Facts that hold for the whole run of the daemon.
    board.set_level(if crate::boot::is_boot() {
        InstallLevel::L2
    } else {
        InstallLevel::L1
    });
    board.set_module(super::wiring_module::module_state(Path::new(
        super::wiring_module::MODULE_DIR,
    )));
    HealthSink::start(board).map(|sink| Box::new(sink) as Box<dyn EventSink>)
}

/// Runs the reporter thread and stops it at the close of the sink.
struct HealthSink {
    board: Arc<HealthBoard>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl HealthSink {
    fn start(board: Arc<HealthBoard>) -> Result<Self, BridgeError> {
        let stop = Arc::new(AtomicBool::new(false));
        let thread = {
            let board = Arc::clone(&board);
            let stop = Arc::clone(&stop);
            std::thread::Builder::new()
                .name("nj-health".to_owned())
                .spawn(move || report_loop(&board, &stop, log_report))
                .map_err(|source| BridgeError::Io {
                    op: "health thread start",
                    source,
                })?
        };
        Ok(Self {
            board,
            stop,
            thread: Some(thread),
        })
    }
}

/// The reporter: one report at the start, then one after each change of the board. `on_report`
/// sees each report after it is published. The loop ends when `stop` is set and the hub is
/// notified, or when the hub closes.
fn report_loop(board: &HealthBoard, stop: &AtomicBool, mut on_report: impl FnMut(&HealthReport)) {
    loop {
        // Read the epoch before the values, so that a change during the report is not lost.
        let seen = board.changes().epoch();
        // A stop that came before this read left no change after `seen`, so the wait below would
        // not end. Any stop after this check notifies the hub after `seen`.
        if stop.load(Ordering::Acquire) {
            return;
        }
        let report = board.report();
        on_report(&report);
        match board.changes().wait_after(seen, None) {
            Wait::Changed(_) | Wait::TimedOut => {}
            Wait::Closed => return,
        }
        if stop.load(Ordering::Acquire) {
            return;
        }
    }
}

fn log_report(report: &HealthReport) {
    for change in &report.changes {
        log_change(*change);
    }
}

fn log_change(change: FlagChange) {
    match change {
        FlagChange::DiagSilentSet => {
            warn!("health: no DIAG frame for 60 s while the modem runs");
        }
        FlagChange::DiagSilentCleared => info!("health: DIAG frames come again"),
    }
}

impl EventSink for HealthSink {
    fn name(&self) -> &'static str {
        "health"
    }

    fn send(&mut self, _event: &NormalizedEvent) -> Result<(), BridgeError> {
        Ok(())
    }

    fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
        Ok(())
    }

    fn close(&mut self) {
        self.stop.store(true, Ordering::Release);
        self.board.changes().notify();
        if let Some(thread) = self.thread.take()
            && thread.join().is_err()
        {
            warn!("health: the reporter thread ended with a panic");
        }
    }
}

#[cfg(test)]
mod tests {
    use std::sync::mpsc;
    use std::time::Duration;

    use nj_health::ModemState;

    use super::*;

    const LONG: Duration = Duration::from_secs(10);

    #[test]
    fn register_adds_the_health_sink() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.sinks().iter().any(|named| named.name == "health"));
        assert!(registry.errors().is_empty());
    }

    /// Runs the reporter on a thread over `board`. Reports arrive on the channel.
    fn spawn_reporter(
        board: &Arc<HealthBoard>,
    ) -> (
        Arc<AtomicBool>,
        JoinHandle<()>,
        mpsc::Receiver<HealthReport>,
    ) {
        let (tx, rx) = mpsc::channel();
        let stop = Arc::new(AtomicBool::new(false));
        let thread = {
            let board = Arc::clone(board);
            let stop = Arc::clone(&stop);
            std::thread::spawn(move || {
                report_loop(&board, &stop, |report| {
                    let _ = tx.send(report.clone());
                });
            })
        };
        (stop, thread, rx)
    }

    fn end(board: &HealthBoard, stop: &AtomicBool, thread: JoinHandle<()>) {
        stop.store(true, Ordering::Release);
        board.changes().notify();
        assert!(thread.join().is_ok());
    }

    #[test]
    fn the_reporter_reports_at_start_and_then_only_on_a_change() {
        let board = Arc::new(HealthBoard::new());
        let (stop, thread, rx) = spawn_reporter(&board);

        let first = rx.recv_timeout(LONG);
        assert!(first.is_ok(), "a report at the start");
        // No change, no report: the thread blocks.
        assert!(rx.recv_timeout(Duration::from_millis(300)).is_err());

        board.set_modem(ModemState::Running);
        let second = rx.recv_timeout(LONG);
        assert_eq!(
            second.map(|r| r.snapshot.sample.modem).ok(),
            Some(ModemState::Running)
        );
        assert_eq!(
            board.latest().map(|s| s.sample.modem),
            Some(ModemState::Running)
        );
        end(&board, &stop, thread);
    }

    #[test]
    fn a_frame_does_not_wake_the_reporter() {
        let board = Arc::new(HealthBoard::new());
        board.set_modem(ModemState::Running);
        let (stop, thread, rx) = spawn_reporter(&board);
        assert!(rx.recv_timeout(LONG).is_ok());

        board.record_frame(5);

        assert!(
            rx.recv_timeout(Duration::from_millis(300)).is_err(),
            "a frame only counts"
        );
        end(&board, &stop, thread);
    }

    #[test]
    fn closing_the_sink_stops_the_thread() {
        let board = Arc::new(HealthBoard::new());
        let Ok(mut sink) = HealthSink::start(Arc::clone(&board)) else {
            panic!("the reporter thread did not start");
        };
        assert!(sink.send(&NormalizedEvent::default()).is_ok());
        assert!(sink.dropped(3).is_ok());
        assert_eq!(sink.name(), "health");

        sink.close();

        assert!(sink.thread.is_none());
    }
}
