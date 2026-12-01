//! Wiring of the persistent modem restart record and of the wake of the app.
//!
//! [`register`] adds two entries:
//!
//! * a start step that opens the process-wide restart record in the state directory
//!   ([`crate::restart_record`]). The `remoteproc` normalizer stamps each modem state event with
//!   the number of the record, and `HelloAck` carries the record, so the app sees each restart
//!   once, also when it was not running.
//! * the `restarts` sink. When a modem crash or a modem restart comes and no app connection is
//!   up, it wakes the app with one fixed command ([`nj_exec::FixedCommand::WakeMast`]): an
//!   explicit broadcast to the one receiver of NightJar Mast that handles it. The app then
//!   starts, connects, and reads the record.
//!
//! The wake is an event reaction, not a retry: one wake for each crash or restart event. It runs
//! on a short thread of its own, so the writer thread never waits for the command. While one wake
//! runs, a second one is not started (the app that the first one starts handles both events,
//! because it reads the record). Nothing here runs on a timer.

use std::sync::atomic::{AtomicBool, Ordering};

use log::{info, warn};
use nj_core::BridgeError;
use nj_proto::v1::NormalizedEvent;
use nj_proto::v1::normalized_event::Body;

use super::{EventSink, Registry, SinkContext};
use crate::restart_record::{self, ChangeKind};

/// Registers the start step and the wake sink.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_start("restarts", start);
    registry.add_sink("restarts", make_sink);
}

/// Opens the process-wide record before any event can come.
fn start(context: &SinkContext) -> Result<(), BridgeError> {
    restart_record::init_global(&context.state_dir);
    Ok(())
}

fn make_sink(_context: &SinkContext) -> Result<Box<dyn EventSink>, BridgeError> {
    Ok(Box::new(WakeSink {
        app_connected: super::wiring_ipc::app_connected,
        wake: wake_app,
    }))
}

/// True while a wake command runs.
static WAKE_RUNNING: AtomicBool = AtomicBool::new(false);

/// Starts the wake command on its own thread. It does nothing while another wake runs.
fn wake_app() {
    if WAKE_RUNNING.swap(true, Ordering::AcqRel) {
        return;
    }
    let spawned = std::thread::Builder::new()
        .name("nj-wake-app".to_owned())
        .spawn(|| {
            run_wake();
            WAKE_RUNNING.store(false, Ordering::Release);
        });
    if let Err(err) = spawned {
        WAKE_RUNNING.store(false, Ordering::Release);
        warn!("restarts: the wake thread did not start: {err}");
    }
}

/// Runs the fixed wake command and logs the result.
fn run_wake() {
    let runner = nj_exec::Runner::new(nj_exec::SystemBackend);
    match runner.run(&nj_exec::FixedCommand::WakeMast) {
        Ok(output) if output.succeeded() => info!("restarts: the app was woken"),
        Ok(output) => warn!("restarts: the wake command did not succeed: {output:?}"),
        Err(err) => warn!("restarts: the wake command did not run: {err}"),
    }
}

/// Wakes the app for each modem crash and each modem restart that comes while no app connection
/// is up.
struct WakeSink {
    app_connected: fn() -> bool,
    wake: fn(),
}

impl EventSink for WakeSink {
    fn name(&self) -> &'static str {
        "restarts"
    }

    fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError> {
        let Some(Body::ModemCrash(crash)) = &event.body else {
            return Ok(());
        };
        if restart_record::change_kind(crash) == ChangeKind::Other {
            return Ok(());
        }
        if (self.app_connected)() {
            return Ok(());
        }
        (self.wake)();
        Ok(())
    }

    fn dropped(&mut self, _count: u32) -> Result<(), BridgeError> {
        Ok(())
    }

    fn close(&mut self) {}
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::AtomicU32;

    use nj_proto::v1::ModemCrash;
    use nj_proto::v1::modem_crash::ModemState;

    use super::*;

    static WAKES: AtomicU32 = AtomicU32::new(0);
    static CONNECTED: AtomicBool = AtomicBool::new(false);
    /// The tests share the two statics above, so they run one at a time.
    static LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

    fn count_wake() {
        WAKES.fetch_add(1, Ordering::SeqCst);
    }

    fn connected() -> bool {
        CONNECTED.load(Ordering::SeqCst)
    }

    fn sink() -> WakeSink {
        WAKES.store(0, Ordering::SeqCst);
        WakeSink {
            app_connected: connected,
            wake: count_wake,
        }
    }

    fn modem(from: ModemState, to: ModemState) -> NormalizedEvent {
        NormalizedEvent {
            body: Some(Body::ModemCrash(ModemCrash {
                from_state: from as i32,
                to_state: to as i32,
                ..Default::default()
            })),
            ..Default::default()
        }
    }

    #[test]
    fn a_crash_and_a_restart_wake_the_app_once_each_when_no_app_is_connected() {
        let _guard = LOCK.lock().unwrap();
        CONNECTED.store(false, Ordering::SeqCst);
        let mut sink = sink();
        sink.send(&modem(ModemState::Running, ModemState::Crashed))
            .unwrap();
        assert_eq!(WAKES.load(Ordering::SeqCst), 1);
        sink.send(&modem(ModemState::Crashed, ModemState::Running))
            .unwrap();
        assert_eq!(WAKES.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn a_connected_app_is_not_woken() {
        let _guard = LOCK.lock().unwrap();
        CONNECTED.store(true, Ordering::SeqCst);
        let mut sink = sink();
        sink.send(&modem(ModemState::Running, ModemState::Crashed))
            .unwrap();
        sink.send(&modem(ModemState::Crashed, ModemState::Running))
            .unwrap();
        assert_eq!(WAKES.load(Ordering::SeqCst), 0);
        CONNECTED.store(false, Ordering::SeqCst);
    }

    #[test]
    fn other_changes_and_other_events_do_not_wake_the_app() {
        let _guard = LOCK.lock().unwrap();
        CONNECTED.store(false, Ordering::SeqCst);
        let mut sink = sink();
        sink.send(&modem(ModemState::Running, ModemState::Offline))
            .unwrap();
        sink.send(&modem(ModemState::Running, ModemState::Running))
            .unwrap();
        sink.send(&NormalizedEvent::default()).unwrap();
        assert_eq!(WAKES.load(Ordering::SeqCst), 0);
        assert!(sink.dropped(3).is_ok());
        sink.close();
    }

    #[test]
    fn the_sink_has_a_fixed_name() {
        let _guard = LOCK.lock().unwrap();
        assert_eq!(sink().name(), "restarts");
    }
}
