//! The client over the real QRTR transport with an in-memory socket: the port of the service on
//! the modem node, and a modem restart that removes the server.

mod common;

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use common::{TestResult, golden, hold, request_txn, with_txn};
use nj_core::BridgeError;
use nj_qmi::catalog::NAS_GET_SERVING_SYSTEM;
use nj_qmi::{MODEM_NODE, QmiClient, QmiError, QmiService, resolve_on_modem};
use nj_qrtr::{
    ControlPacket, DatagramSocket, QRTR_PORT_CTRL, QrtrAddr, Received, Server, ServerBody,
    ServiceMap, SocketFactory,
};

const NAS_PORT: u32 = 41;
const RECEIVED_NS: i64 = 9_000_000_000;

/// One queued datagram and its sender.
type Datagram = (Vec<u8>, Option<QrtrAddr>);

#[derive(Default)]
struct Net {
    inbox: VecDeque<Datagram>,
    sent: Vec<(Vec<u8>, QrtrAddr)>,
    reply: Option<Vec<u8>>,
}

struct FakeSocket {
    net: Arc<Mutex<Net>>,
}

impl DatagramSocket for FakeSocket {
    fn local_addr(&self) -> QrtrAddr {
        QrtrAddr::new(1, 0x4000)
    }

    fn send_to(&mut self, bytes: &[u8], to: QrtrAddr) -> Result<(), BridgeError> {
        let mut net = hold(&self.net);
        net.sent.push((bytes.to_vec(), to));
        if let (Some(reply), Some(txn)) = (net.reply.clone(), request_txn(bytes)) {
            net.inbox.push_back((with_txn(&reply, txn), Some(to)));
        }
        Ok(())
    }

    fn recv_from(&mut self, buf: &mut [u8], _timeout: Duration) -> Result<Received, BridgeError> {
        let Some((bytes, from)) = hold(&self.net).inbox.pop_front() else {
            return Err(BridgeError::Timeout {
                op: "fake recv",
                limit_ms: 0,
            });
        };
        let n = bytes.len().min(buf.len());
        if let (Some(dst), Some(src)) = (buf.get_mut(..n), bytes.get(..n)) {
            dst.copy_from_slice(src);
        }
        Ok(Received::new(n, bytes.len() > buf.len(), from, RECEIVED_NS))
    }
}

fn factory(net: &Arc<Mutex<Net>>) -> SocketFactory {
    let net = Arc::clone(net);
    Arc::new(move || {
        let socket: Box<dyn DatagramSocket> = Box::new(FakeSocket {
            net: Arc::clone(&net),
        });
        Ok::<_, BridgeError>(socket)
    })
}

fn nas_on_modem() -> Server {
    Server::from_raw(QmiService::Nas.id(), 0x0101, MODEM_NODE, NAS_PORT)
}

#[test]
fn service_resolves_to_its_port_on_the_modem_node() -> TestResult {
    let mut map = ServiceMap::new();
    map.insert(Server::from_raw(3, 1, 5, 9));
    map.insert(Server::from_raw(2, 1, MODEM_NODE, 40));
    map.insert(nas_on_modem());
    let nas = resolve_on_modem(&map, QmiService::Nas).ok_or("no nas server")?;
    assert_eq!((nas.node, nas.port), (MODEM_NODE, NAS_PORT));
    let dms = resolve_on_modem(&map, QmiService::Dms).ok_or("no dms server")?;
    assert_eq!(dms.port, 40);
    assert!(resolve_on_modem(&map, QmiService::Uim).is_none());
    assert!(resolve_on_modem(&ServiceMap::new(), QmiService::Nas).is_none());
    Ok(())
}

#[test]
fn request_goes_to_the_resolved_port_and_matches_the_reference() -> TestResult {
    let net = Arc::new(Mutex::new(Net {
        reply: Some(golden("RESP_NAS_GET_SERVING_SYSTEM")?),
        ..Net::default()
    }));
    let mut client = QmiClient::connect_to(QmiService::Nas, &nas_on_modem(), factory(&net))?;
    let resp = client.request(NAS_GET_SERVING_SYSTEM, &[])?;
    assert!(resp.is_ok());
    assert_eq!(resp.received_ns, RECEIVED_NS);
    let sent = hold(&net).sent.clone();
    assert_eq!(sent.len(), 1);
    let (bytes, to) = sent.first().ok_or("nothing sent")?;
    assert_eq!(*to, QrtrAddr::new(MODEM_NODE, NAS_PORT));
    assert_eq!(*bytes, golden("REQ_NAS_GET_SERVING_SYSTEM")?);
    Ok(())
}

#[test]
fn server_off_the_modem_node_or_of_another_service_is_refused() {
    let net = Arc::new(Mutex::new(Net::default()));
    let other_node = Server::from_raw(3, 1, 5, NAS_PORT);
    assert!(matches!(
        QmiClient::connect_to(QmiService::Nas, &other_node, factory(&net)),
        Err(QmiError::NoServer { service: 3 })
    ));
    assert!(matches!(
        QmiClient::connect_to(QmiService::Dms, &nas_on_modem(), factory(&net)),
        Err(QmiError::NoServer { service: 2 })
    ));
}

#[test]
fn modem_restart_closes_the_client() -> TestResult {
    let net = Arc::new(Mutex::new(Net::default()));
    let mut client = QmiClient::connect_to(QmiService::Nas, &nas_on_modem(), factory(&net))?;
    let txn = client.send(NAS_GET_SERVING_SYSTEM, &[])?;
    let body = ServerBody::new(3, 0x0101, MODEM_NODE, NAS_PORT);
    let del = ControlPacket::DelServer(body).encode();
    hold(&net)
        .inbox
        .push_back((del.to_vec(), Some(QrtrAddr::new(1, QRTR_PORT_CTRL))));
    assert!(matches!(
        client.wait(txn),
        Err(QmiError::Closed { service: 3 })
    ));
    assert!(client.is_closed());
    assert_eq!(client.outstanding(), 0);
    Ok(())
}
