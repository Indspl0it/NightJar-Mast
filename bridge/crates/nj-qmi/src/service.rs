//! The QMI services this crate talks to, and their addresses on the modem node.

use nj_qrtr::{Server, ServiceMap, Watcher};

/// The QRTR node of the modem. QMI services are always taken from this node.
pub const MODEM_NODE: u32 = 0;

/// A QMI service that this crate has a client for.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum QmiService {
    /// Device management (service 2).
    Dms,
    /// Network access (service 3).
    Nas,
    /// Voice (service 9).
    Voice,
    /// User identity module (service 11).
    Uim,
    /// Persistent device configuration (service 36).
    Pdc,
}

impl QmiService {
    /// Every service, in service-number order.
    pub const ALL: [Self; 5] = [Self::Dms, Self::Nas, Self::Voice, Self::Uim, Self::Pdc];

    /// The QRTR service number.
    pub const fn id(self) -> u32 {
        match self {
            Self::Dms => 2,
            Self::Nas => 3,
            Self::Voice => 9,
            Self::Uim => 11,
            Self::Pdc => 36,
        }
    }

    /// The service number as one byte, for [`nj_core::QmiIndication::service`]. Every service
    /// number here is below 256.
    pub const fn id_u8(self) -> u8 {
        match self {
            Self::Dms => 2,
            Self::Nas => 3,
            Self::Voice => 9,
            Self::Uim => 11,
            Self::Pdc => 36,
        }
    }

    /// A short, fixed name for logs.
    pub const fn name(self) -> &'static str {
        match self {
            Self::Dms => "dms",
            Self::Nas => "nas",
            Self::Voice => "voice",
            Self::Uim => "uim",
            Self::Pdc => "pdc",
        }
    }

    /// The service for a QRTR service number, or `None` when this crate has no client for it.
    pub fn from_id(id: u32) -> Option<Self> {
        Self::ALL.into_iter().find(|s| s.id() == id)
    }
}

/// The first server of `service` on the modem node, in arrival order, of any version.
///
/// The reference probe takes the first server on node 0 in the same way. Returns `None` when
/// the map has no such server.
pub fn resolve_on_modem(map: &ServiceMap, service: QmiService) -> Option<Server> {
    map.servers()
        .iter()
        .find(|s| s.service == service.id() && s.node == MODEM_NODE)
        .copied()
}

/// The server of `service` on the modem node from a running watcher.
///
/// Returns `None` while the watcher is not synced, for example just after a modem restart, so
/// that a client never connects to a port from before the restart.
pub fn resolve_with_watcher(watcher: &Watcher, service: QmiService) -> Option<Server> {
    if !watcher.is_synced() {
        return None;
    }
    let map = watcher.snapshot();
    // A reset between the two calls can leave old servers in the copy. Check again.
    if !watcher.is_synced() {
        return None;
    }
    resolve_on_modem(&map, service)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_round_trip_and_fit_one_byte() {
        for s in QmiService::ALL {
            assert_eq!(QmiService::from_id(s.id()), Some(s));
            assert_eq!(u32::from(s.id_u8()), s.id());
        }
        assert_eq!(QmiService::from_id(0), None);
        assert_eq!(QmiService::from_id(1), None);
    }
}
