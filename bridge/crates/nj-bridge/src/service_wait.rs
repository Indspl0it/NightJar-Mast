//! One change hub for each QRTR service that a reader waits for.
//!
//! A transport whose open needs a modem service (for example NAS) returns
//! [`nj_core::BridgeError::Waiting`]. The reader then blocks on the hub of that service. The QRTR
//! event sink notifies the hub only when that service is added on the modem node, and when the
//! first list of the name service is complete. A service that nobody awaits wakes nobody, so a
//! burst of unrelated QRTR events costs a waiting reader nothing. No timer is involved.

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, PoisonError};

use nj_core::ChangeHub;

/// Tests that watch the epoch of a hub or send a complete list take this lock, because the hubs
/// are process-wide and a complete list wakes every hub.
#[cfg(test)]
pub(crate) static TEST_SERIAL: Mutex<()> = Mutex::new(());

static HUBS: Mutex<BTreeMap<u32, Arc<ChangeHub>>> = Mutex::new(BTreeMap::new());

/// The hub of one service, made on first use. The same hub is returned at each call.
pub(crate) fn hub(service: u32) -> Arc<ChangeHub> {
    let mut hubs = HUBS.lock().unwrap_or_else(PoisonError::into_inner);
    Arc::clone(hubs.entry(service).or_default())
}

/// Tells the readers that wait for `service` that it is on the modem node now.
pub(crate) fn notify_added(service: u32) {
    let found = HUBS
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .get(&service)
        .cloned();
    if let Some(hub) = found {
        hub.notify();
    }
}

/// Tells the readers of every awaited service to look again. The first complete service list
/// comes after the single `Added` events, which a reader could not use while the list was
/// incomplete.
pub(crate) fn notify_all() {
    let all: Vec<Arc<ChangeHub>> = HUBS
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .values()
        .cloned()
        .collect();
    for hub in all {
        hub.notify();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_awaited_service_wakes_its_hub() {
        let _serial = crate::service_wait::TEST_SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let nas = hub(9_001);
        let other = hub(9_002);
        let (nas_seen, other_seen) = (nas.epoch(), other.epoch());
        notify_added(9_001);
        assert_eq!(nas.epoch(), nas_seen.saturating_add(1));
        assert_eq!(other.epoch(), other_seen);
        // A service with no hub wakes nobody and makes no hub.
        notify_added(9_003);
        let hubs = HUBS.lock().unwrap_or_else(PoisonError::into_inner);
        assert!(!hubs.contains_key(&9_003));
    }

    #[test]
    fn the_same_hub_comes_back_for_a_service() {
        assert!(Arc::ptr_eq(&hub(9_010), &hub(9_010)));
    }
}
