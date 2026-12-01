//! The service map and the check of profile hints against discovery.

use nj_qrtr::{
    InsertOutcome, MAX_SERVERS, MapDrift, QrtrAddr, Server, ServiceHint, ServiceMap, map_drift,
};

fn dms() -> Server {
    Server::from_raw(2, 1, 0, 12)
}

fn nas() -> Server {
    Server::from_raw(3, 1, 0, 13)
}

#[test]
fn insert_adds_keeps_duplicates_once_and_replaces_by_address() {
    let mut map = ServiceMap::new();
    assert!(map.is_empty());
    assert_eq!(map.insert(dms()), InsertOutcome::Added);
    assert_eq!(map.insert(dms()), InsertOutcome::Unchanged);
    let moved = Server::from_raw(5, 1, 0, 12);
    assert_eq!(map.insert(moved), InsertOutcome::Replaced(dms()));
    assert_eq!(map.servers(), &[moved]);
}

#[test]
fn remove_by_address_and_by_node() {
    let mut map = ServiceMap::new();
    map.insert(dms());
    map.insert(nas());
    let other_node = Server::from_raw(15, 1, 1, 0x4100);
    map.insert(other_node);
    assert_eq!(map.remove(QrtrAddr::new(0, 99)), None);
    assert_eq!(map.remove(QrtrAddr::new(0, 12)), Some(dms()));
    assert_eq!(map.remove_node(0), vec![nas()]);
    assert_eq!(map.servers(), &[other_node]);
    assert_eq!(map.clear(), vec![other_node]);
    assert!(map.is_empty());
}

#[test]
fn map_is_bounded() {
    let mut map = ServiceMap::new();
    for port in 0..u32::try_from(MAX_SERVERS).unwrap() {
        assert_eq!(
            map.insert(Server::from_raw(3, 1, 0, port)),
            InsertOutcome::Added
        );
    }
    let extra = Server::from_raw(3, 1, 0, u32::MAX);
    assert_eq!(map.insert(extra), InsertOutcome::Full);
    assert_eq!(map.len(), MAX_SERVERS);
    // A replacement at a known address still works when the map is full.
    let replaced = Server::from_raw(4, 1, 0, 0);
    assert!(matches!(map.insert(replaced), InsertOutcome::Replaced(_)));
}

#[test]
fn find_matches_service_and_version_and_optionally_node() {
    let mut map = ServiceMap::new();
    let cmd_remote = Server::from_raw(4097, 1, 5, 20);
    let cmd = Server::from_raw(4097, 1, 0, 35);
    let dci = Server::from_raw(4097, 3, 0, 38);
    map.insert(cmd_remote);
    map.insert(cmd);
    map.insert(dci);
    assert_eq!(map.find(4097, 1), Some(cmd_remote));
    assert_eq!(map.find_on_node(4097, 1, 0), Some(cmd));
    assert_eq!(map.find(4097, 3), Some(dci));
    assert_eq!(map.find(4097, 2), None);
    assert_eq!(map.find_on_node(4097, 3, 5), None);
}

#[test]
fn missing_hinted_service_is_reported_and_discovery_wins() {
    let mut map = ServiceMap::new();
    map.insert(dms());
    map.insert(Server::from_raw(3, 1, 0, 50));
    let hints = [
        ServiceHint::new(2, 1, 0, Some(12)),
        ServiceHint::new(3, 1, 0, Some(13)),
        ServiceHint::new(36, 1, 0, None),
        ServiceHint::new(11, 1, 0, Some(14)),
    ];
    let drift = map_drift(&hints, &map);
    assert_eq!(
        drift,
        vec![
            MapDrift::PortMoved {
                hint: hints[1],
                found: Server::from_raw(3, 1, 0, 50),
            },
            MapDrift::Missing(hints[2]),
            MapDrift::Missing(hints[3]),
        ]
    );
    // The map keeps the discovered port. The hint never changes it.
    assert_eq!(map.find(3, 1).unwrap().port, 50);
}

#[test]
fn hint_without_port_and_matching_hint_give_no_drift() {
    let mut map = ServiceMap::new();
    map.insert(dms());
    let hints = [
        ServiceHint::new(2, 1, 0, None),
        ServiceHint::new(2, 1, 0, Some(12)),
    ];
    assert!(map_drift(&hints, &map).is_empty());
    assert!(map_drift(&[], &map).is_empty());
}

#[test]
fn hint_for_another_node_or_version_is_missing() {
    let mut map = ServiceMap::new();
    map.insert(dms());
    let hints = [
        ServiceHint::new(2, 1, 1, None),
        ServiceHint::new(2, 2, 0, None),
    ];
    assert_eq!(
        map_drift(&hints, &map),
        vec![MapDrift::Missing(hints[0]), MapDrift::Missing(hints[1])]
    );
}

#[test]
fn every_hint_is_missing_from_an_empty_map() {
    let map = ServiceMap::new();
    let hints = [ServiceHint::new(4097, 1, 0, Some(35))];
    assert_eq!(map_drift(&hints, &map), vec![MapDrift::Missing(hints[0])]);
}
