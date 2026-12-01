//! The stop request from SIGINT, SIGTERM and SIGHUP.
//!
//! The signal handler only sets a flag. The OTA sample loop and the probe steps check the flag,
//! so a stopped probe still writes the report of the steps that ran.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};

static STOP: OnceLock<Arc<AtomicBool>> = OnceLock::new();

/// The process-wide stop flag. The signal handlers set it.
pub fn stop_flag() -> Arc<AtomicBool> {
    Arc::clone(STOP.get_or_init(|| Arc::new(AtomicBool::new(false))))
}

/// True after SIGINT, SIGTERM or SIGHUP.
pub fn stop_requested() -> bool {
    STOP.get().is_some_and(|flag| flag.load(Ordering::SeqCst))
}

/// Installs the handlers: SIGINT, SIGTERM and SIGHUP set the stop flag and do not end the
/// process. Call this before the first modem request.
///
/// # Errors
///
/// The system error when a handler cannot be installed.
#[cfg(unix)]
pub fn install_signal_handlers() -> std::io::Result<()> {
    use signal_hook::consts::{SIGHUP, SIGINT, SIGTERM};

    let flag = stop_flag();
    for signal in [SIGINT, SIGTERM, SIGHUP] {
        signal_hook::flag::register(signal, Arc::clone(&flag))?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_flag_is_shared() {
        let a = stop_flag();
        let b = stop_flag();
        assert!(Arc::ptr_eq(&a, &b));
    }
}
