//! Fuzzes the QRTR control packet codec and the service map.
//!
//! The whole input is one control datagram from the name service. Then the input, cut into
//! 20-byte packets, drives a service map with NEW_SERVER and DEL_SERVER. No input may panic,
//! a decoded packet must encode to bytes that decode back to it, and the map stays bounded.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_qrtr::{
    CTRL_PKT_LEN, ControlPacket, MAX_SERVERS, Server, ServiceHint, ServiceMap, map_drift,
};

fuzz_target!(|data: &[u8]| {
    if let Ok(packet) = ControlPacket::decode(data) {
        let again = ControlPacket::decode(&packet.encode());
        assert!(matches!(again, Ok(p) if p == packet));
    }

    let mut map = ServiceMap::new();
    let mut hints = Vec::new();
    for chunk in data.chunks_exact(CTRL_PKT_LEN) {
        match ControlPacket::decode(chunk) {
            Ok(ControlPacket::NewServer(body)) => {
                let server = Server::from_body(&body);
                let _ = map.insert(server);
                if hints.len() < 16 {
                    hints.push(ServiceHint::new(
                        server.service,
                        server.version,
                        server.node,
                        Some(server.port),
                    ));
                }
            }
            Ok(ControlPacket::DelServer(body)) => {
                let _ = map.remove(Server::from_body(&body).addr());
            }
            Ok(ControlPacket::Bye) => {
                let _ = map.clear();
            }
            Ok(ControlPacket::DelClient { node, .. }) => {
                let _ = map.remove_node(node);
            }
            _ => {}
        }
        assert!(map.len() <= MAX_SERVERS);
    }
    for server in map.servers() {
        assert!(map.find(server.service, server.version).is_some());
    }
    let _ = map_drift(&hints, &map);
});
