//! Servers, the service map and the check of the map against profile hints.

use crate::control::ServerBody;

/// The most servers one map keeps. A node never has this many. More are dropped and counted.
pub const MAX_SERVERS: usize = 1024;

/// A QRTR address: node and port.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct QrtrAddr {
    /// The node number.
    pub node: u32,
    /// The port number.
    pub port: u32,
}

impl QrtrAddr {
    /// Makes an address.
    pub fn new(node: u32, port: u32) -> Self {
        Self { node, port }
    }
}

/// One server that the name service announced.
///
/// Different versions of one service are different servers. For example DIAG service 4097 has
/// a command server with version 1 and a DCI command server with version 3. The version, not
/// the instance, tells them apart.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub struct Server {
    /// The service number.
    pub service: u32,
    /// The version: the low 8 bits of the raw instance word.
    pub version: u32,
    /// The instance: the raw instance word shifted right by 8 bits.
    pub instance: u32,
    /// The node of the server.
    pub node: u32,
    /// The port of the server.
    pub port: u32,
}

impl Server {
    /// Makes a server from the raw words of a server packet.
    pub fn from_raw(service: u32, raw_instance: u32, node: u32, port: u32) -> Self {
        Self {
            service,
            version: raw_instance & 0xFF,
            // The shift is 8, less than 32, so wrapping never happens.
            instance: raw_instance.wrapping_shr(8),
            node,
            port,
        }
    }

    /// Makes a server from a decoded server body.
    pub fn from_body(body: &ServerBody) -> Self {
        Self::from_raw(body.service, body.instance, body.node, body.port)
    }

    /// The address of the server.
    pub fn addr(&self) -> QrtrAddr {
        QrtrAddr::new(self.node, self.port)
    }
}

/// What [`ServiceMap::insert`] did.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InsertOutcome {
    /// The server is new.
    Added,
    /// The same server was already in the map. Nothing changed.
    Unchanged,
    /// Another server had the same address. The new server replaced it.
    Replaced(Server),
    /// The map is full. The server was not added.
    Full,
}

/// The servers that are present now, in the order they arrived.
///
/// The key is the address (node and port), the same as in the name service: one port carries
/// one server. The map holds only what discovery reported. It is never filled from a cache.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ServiceMap {
    servers: Vec<Server>,
}

impl ServiceMap {
    /// Makes an empty map.
    pub fn new() -> Self {
        Self::default()
    }

    /// Adds a server, or replaces the server at the same address.
    pub fn insert(&mut self, server: Server) -> InsertOutcome {
        if let Some(slot) = self.servers.iter_mut().find(|s| s.addr() == server.addr()) {
            if *slot == server {
                return InsertOutcome::Unchanged;
            }
            let old = *slot;
            *slot = server;
            return InsertOutcome::Replaced(old);
        }
        if self.servers.len() >= MAX_SERVERS {
            return InsertOutcome::Full;
        }
        self.servers.push(server);
        InsertOutcome::Added
    }

    /// Removes the server at an address. Returns it, or `None` when no server was there.
    pub fn remove(&mut self, addr: QrtrAddr) -> Option<Server> {
        let pos = self.servers.iter().position(|s| s.addr() == addr)?;
        Some(self.servers.remove(pos))
    }

    /// Removes the servers whose node is `node`. Returns them in map order.
    pub fn remove_node(&mut self, node: u32) -> Vec<Server> {
        let (gone, kept): (Vec<Server>, Vec<Server>) =
            self.servers.drain(..).partition(|s| s.node == node);
        self.servers = kept;
        gone
    }

    /// Removes all servers. Returns them in map order.
    pub fn clear(&mut self) -> Vec<Server> {
        std::mem::take(&mut self.servers)
    }

    /// The first server with this service and version, on any node.
    pub fn find(&self, service: u32, version: u32) -> Option<Server> {
        self.servers
            .iter()
            .find(|s| s.service == service && s.version == version)
            .copied()
    }

    /// The first server with this service and version on one node.
    pub fn find_on_node(&self, service: u32, version: u32, node: u32) -> Option<Server> {
        self.servers
            .iter()
            .find(|s| s.service == service && s.version == version && s.node == node)
            .copied()
    }

    /// All servers, in the order they arrived.
    pub fn servers(&self) -> &[Server] {
        &self.servers
    }

    /// The number of servers.
    pub fn len(&self) -> usize {
        self.servers.len()
    }

    /// True when the map has no servers.
    pub fn is_empty(&self) -> bool {
        self.servers.is_empty()
    }
}

/// A service that the device profile expects.
///
/// Hints only tell the bridge what to expect. Discovery always wins: the bridge uses the port
/// from the service map, never the port in the hint.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub struct ServiceHint {
    /// The service number.
    pub service: u32,
    /// The version.
    pub version: u32,
    /// The node.
    pub node: u32,
    /// The port that the profile recorded, if any.
    pub port: Option<u32>,
}

impl ServiceHint {
    /// Makes a hint.
    pub fn new(service: u32, version: u32, node: u32, port: Option<u32>) -> Self {
        Self {
            service,
            version,
            node,
            port,
        }
    }
}

/// One difference between the profile hints and the discovered map.
///
/// The bridge reports each difference as a QRTR map drift health item.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum MapDrift {
    /// The hinted service is not in the map.
    Missing(ServiceHint),
    /// The hinted service is in the map on another port. The discovered port is used.
    PortMoved {
        /// The hint.
        hint: ServiceHint,
        /// The server that discovery found.
        found: Server,
    },
}

/// Compares profile hints with the discovered map. Returns one item per difference, in hint
/// order. Equal hints give equal items, so duplicate hints give duplicate items.
pub fn map_drift(hints: &[ServiceHint], map: &ServiceMap) -> Vec<MapDrift> {
    hints
        .iter()
        .filter_map(
            |hint| match map.find_on_node(hint.service, hint.version, hint.node) {
                None => Some(MapDrift::Missing(*hint)),
                Some(found) => match hint.port {
                    Some(port) if port != found.port => {
                        Some(MapDrift::PortMoved { hint: *hint, found })
                    }
                    _ => None,
                },
            },
        )
        .collect()
}
