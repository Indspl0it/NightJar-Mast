//! One-shot service lookup through the QRTR name service.

use std::time::{Duration, Instant};

use log::debug;
use nj_core::{BridgeError, MAX_FRAME_LEN};

use crate::control::{CTRL_PKT_LEN, ControlPacket, QRTR_PORT_CTRL};
use crate::map::{InsertOutcome, QrtrAddr, Server, ServiceMap};
use crate::socket::{DatagramSocket, Received};

/// The time limit that the reference client uses for a lookup.
pub const DEFAULT_LOOKUP_TIMEOUT: Duration = Duration::from_secs(2);

/// The longest lookup time limit. A longer limit is cut to this.
pub const MAX_LOOKUP_TIMEOUT: Duration = Duration::from_secs(60);

/// Counts of dropped datagrams, servers and subscribers. All counts saturate.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct DropCounts {
    /// Datagrams longer than the 64 KiB frame limit.
    pub oversized: u64,
    /// Datagrams shorter than their header.
    pub short: u64,
    /// Datagrams from a sender that is not the expected one.
    pub foreign: u64,
    /// Control packets with an unknown command.
    pub unknown: u64,
    /// Servers that did not fit in the map.
    pub overflow: u64,
    /// Watcher subscribers that were disconnected because their queue was full. Such a
    /// subscriber sees its receiver disconnect and must subscribe again.
    pub subscribers_dropped: u64,
}

impl DropCounts {
    /// The sum of the dropped datagrams and servers. Dropped subscribers are not included.
    pub fn total(&self) -> u64 {
        self.oversized
            .saturating_add(self.short)
            .saturating_add(self.foreign)
            .saturating_add(self.unknown)
            .saturating_add(self.overflow)
    }
}

pub(crate) fn bump(count: &mut u64) {
    *count = count.saturating_add(1);
}

/// Checks one datagram that should come from the name service and decodes it.
///
/// Returns `None`, and counts the reason, when the datagram is longer than the frame limit,
/// does not come from the control port, is shorter than a control packet, or has an unknown
/// command. It never panics on any input.
pub(crate) fn accept_control(
    buf: &[u8],
    received: &Received,
    drops: &mut DropCounts,
) -> Option<ControlPacket> {
    if received.truncated || received.len > MAX_FRAME_LEN {
        bump(&mut drops.oversized);
        return None;
    }
    if received.from.map(|a| a.port) != Some(QRTR_PORT_CTRL) {
        bump(&mut drops.foreign);
        return None;
    }
    let Some(bytes) = buf.get(..received.len) else {
        bump(&mut drops.short);
        return None;
    };
    if bytes.len() < CTRL_PKT_LEN {
        bump(&mut drops.short);
        return None;
    }
    match ControlPacket::decode(bytes) {
        Ok(packet) => Some(packet),
        Err(BridgeError::Truncated { .. }) => {
            bump(&mut drops.short);
            None
        }
        Err(BridgeError::TooLong { .. }) => {
            bump(&mut drops.oversized);
            None
        }
        Err(_) => {
            bump(&mut drops.unknown);
            None
        }
    }
}

/// Applies one server packet to a map. Returns what changed.
pub(crate) fn apply_server(
    map: &mut ServiceMap,
    packet: &ControlPacket,
    drops: &mut DropCounts,
) -> Applied {
    match packet {
        ControlPacket::NewServer(body) if body.is_terminator() => Applied::End,
        ControlPacket::NewServer(body) => match map.insert(Server::from_body(body)) {
            InsertOutcome::Added => Applied::Added(Server::from_body(body)),
            InsertOutcome::Unchanged => Applied::Nothing,
            InsertOutcome::Replaced(old) => Applied::Replaced {
                old,
                new: Server::from_body(body),
            },
            InsertOutcome::Full => {
                bump(&mut drops.overflow);
                Applied::Nothing
            }
        },
        ControlPacket::DelServer(body) => match map.remove(QrtrAddr::new(body.node, body.port)) {
            Some(old) => Applied::Removed(old),
            None => Applied::Nothing,
        },
        _ => Applied::Nothing,
    }
}

/// The effect of one control packet on a map.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Applied {
    /// The lookup reply list ended.
    End,
    /// A server was added.
    Added(Server),
    /// A server at the same address was replaced.
    Replaced { old: Server, new: Server },
    /// A server was removed.
    Removed(Server),
    /// Nothing changed.
    Nothing,
}

/// The result of a one-shot lookup.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct LookupResult {
    /// The servers that the name service reported, in reply order.
    pub map: ServiceMap,
    /// The datagrams that were dropped while waiting.
    pub drops: DropCounts,
}

/// Sends a lookup for `service` to the name service and collects the replies.
///
/// It sends `NEW_LOOKUP {service, instance 0}` to `(local node, control port)`. Each
/// `NEW_SERVER` reply becomes a [`Server`] with `version = instance & 0xFF` and
/// `instance = instance >> 8`. The lookup ends at the reply whose service, node and port are
/// all zero. Service 0 asks for every service.
///
/// Differences from the reference client, for robustness:
/// - A datagram that is too long, too short, from another sender, or has an unknown command is
///   dropped and counted. The lookup continues.
/// - A `DEL_SERVER` that arrives during the lookup removes that server.
/// - Other control commands are ignored.
/// - After the end reply it sends `DEL_LOOKUP {service, 0}`, so that the name service stops
///   sending changes to this socket. Closing the socket also ends the lookup, so a lookup that
///   fails needs no `DEL_LOOKUP`. Use a new socket for each lookup.
///
/// # Errors
/// - [`BridgeError::Timeout`] when the end reply does not come before `timeout` (at most
///   [`MAX_LOOKUP_TIMEOUT`]). A zero timeout fails at once after the request is sent.
/// - Any send or receive error of the socket.
pub fn lookup(
    sock: &mut dyn DatagramSocket,
    service: u32,
    timeout: Duration,
) -> Result<LookupResult, BridgeError> {
    let timeout = timeout.min(MAX_LOOKUP_TIMEOUT);
    let limit_ms = u64::try_from(timeout.as_millis()).unwrap_or(u64::MAX);
    let timed_out = BridgeError::Timeout {
        op: "qrtr lookup",
        limit_ms,
    };
    let deadline = Instant::now().checked_add(timeout);
    let ns = QrtrAddr::new(sock.local_addr().node, QRTR_PORT_CTRL);
    let request = ControlPacket::NewLookup {
        service,
        instance: 0,
    };
    sock.send_to(&request.encode(), ns)?;

    let mut result = LookupResult::default();
    let mut buf = vec![0_u8; MAX_FRAME_LEN];
    loop {
        let remaining = match deadline {
            Some(d) => d.saturating_duration_since(Instant::now()),
            None => timeout,
        };
        if remaining.is_zero() {
            return Err(timed_out);
        }
        let received = match sock.recv_from(&mut buf, remaining) {
            Ok(r) => r,
            Err(BridgeError::Timeout { .. }) => return Err(timed_out),
            Err(e) => return Err(e),
        };
        let Some(packet) = accept_control(&buf, &received, &mut result.drops) else {
            continue;
        };
        if apply_server(&mut result.map, &packet, &mut result.drops) == Applied::End {
            let stop = ControlPacket::DelLookup {
                service,
                instance: 0,
            };
            if let Err(e) = sock.send_to(&stop.encode(), ns) {
                // The result is complete. Closing the socket ends the lookup too.
                debug!("qrtr lookup: DEL_LOOKUP send failed: {e}");
            }
            return Ok(result);
        }
    }
}

/// Opens a real socket, runs [`lookup`] and closes the socket. Linux and Android only.
///
/// # Errors
/// The errors of [`crate::QrtrSocket::open`] and [`lookup`].
#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn lookup_service(service: u32, timeout: Duration) -> Result<LookupResult, BridgeError> {
    let mut sock = crate::sys::QrtrSocket::open()?;
    lookup(&mut sock, service, timeout)
}
