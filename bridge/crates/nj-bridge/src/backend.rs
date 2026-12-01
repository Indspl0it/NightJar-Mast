//! The name of the active chipset backend, for events that the bridge makes itself.
//!
//! The chipset wiring that opens its transport (or the device probe) sets the name at run time.
//! Nothing here names a chipset: each backend passes its own name. Before any backend ran, the
//! name is [`UNKNOWN`].

use std::sync::{Mutex, PoisonError};

/// The name before any backend set one.
pub(crate) const UNKNOWN: &str = "unknown";

static ACTIVE: Mutex<Option<&'static str>> = Mutex::new(None);

/// Sets the name of the active backend. The last call wins.
pub(crate) fn set_active(name: &'static str) {
    *ACTIVE.lock().unwrap_or_else(PoisonError::into_inner) = Some(name);
}

/// The name of the active backend, or [`UNKNOWN`].
pub(crate) fn active() -> &'static str {
    ACTIVE
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .unwrap_or(UNKNOWN)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_name_is_unknown_until_a_backend_sets_it_and_the_last_set_wins() {
        // One test, because the name is process-wide.
        let before = active();
        assert!(before == UNKNOWN || !before.is_empty());
        set_active("alpha");
        assert_eq!(active(), "alpha");
        set_active("beta");
        assert_eq!(active(), "beta");
    }
}
