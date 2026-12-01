//! Fuzzes the QRTR transport read path with untrusted datagrams.
//!
//! Input layout: datagram records, each one flag byte (bits 0-1 pick the sender: 0 the
//! server, 1 the control port of the server node, 2 another address, 3 no address; bit 2
//! marks the datagram as truncated), one length byte, then that many bytes. After the last
//! record the socket reports a reset.
//!
//! No input may panic. Every frame comes from the server, is not empty and fits the frame
//! limit. A frame from any other sender is dropped; only a control packet that removes the
//! server ends the reads early.
#![no_main]

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use libfuzzer_sys::fuzz_target;
use nj_core::{BridgeError, Frame, MAX_FRAME_LEN, Transport};
use nj_qrtr::{
    DatagramSocket, QRTR_PORT_CTRL, QrtrAddr, QrtrTransport, Received, Server, SocketFactory,
};

const PEER: QrtrAddr = QrtrAddr { node: 0, port: 35 };

type Queue = VecDeque<(Option<QrtrAddr>, bool, Vec<u8>)>;

fn records(mut data: &[u8]) -> Queue {
    let mut out = VecDeque::new();
    while let [flags, len, rest @ ..] = data {
        let take = usize::from(*len).min(rest.len());
        let (bytes, tail) = rest.split_at(take);
        let from = match flags & 0x03 {
            0 => Some(PEER),
            1 => Some(QrtrAddr::new(PEER.node, QRTR_PORT_CTRL)),
            2 => Some(QrtrAddr::new(5, 9)),
            _ => None,
        };
        out.push_back((from, flags & 0x04 != 0, bytes.to_vec()));
        data = tail;
    }
    out
}

struct FakeSocket {
    queue: Queue,
}

impl DatagramSocket for FakeSocket {
    fn local_addr(&self) -> QrtrAddr {
        QrtrAddr::new(1, 0x4000)
    }

    fn send_to(&mut self, _bytes: &[u8], _to: QrtrAddr) -> Result<(), BridgeError> {
        Ok(())
    }

    fn recv_from(&mut self, buf: &mut [u8], _timeout: Duration) -> Result<Received, BridgeError> {
        let Some((from, truncated, bytes)) = self.queue.pop_front() else {
            return Err(BridgeError::Closed {
                name: "fuzz socket",
            });
        };
        let len = bytes.len().min(buf.len());
        buf[..len].copy_from_slice(&bytes[..len]);
        Ok(Received::new(
            len,
            truncated || bytes.len() > buf.len(),
            from,
            0,
        ))
    }
}

fuzz_target!(|data: &[u8]| {
    let queue = records(data);
    let count = queue.len();
    let slot = Arc::new(Mutex::new(Some(queue)));
    let factory: SocketFactory = Arc::new(move || {
        let queue = slot
            .lock()
            .map_err(|_| BridgeError::Closed {
                name: "fuzz factory",
            })?
            .take()
            .ok_or(BridgeError::Closed {
                name: "fuzz factory",
            })?;
        Ok(Box::new(FakeSocket { queue }) as Box<dyn DatagramSocket>)
    });
    let server = Server::from_raw(4097, 1, PEER.node, PEER.port);
    let Ok(mut transport) = QrtrTransport::new(&server, factory, Duration::from_millis(50)) else {
        return;
    };
    if transport.open().is_err() {
        return;
    }
    let mut frame = Frame::default();
    // Each read takes at least one record, so this bounds the loop.
    for _ in 0..=count {
        match transport.read(&mut frame) {
            Ok(()) => {
                assert!(!frame.bytes().is_empty());
                assert!(frame.bytes().len() <= MAX_FRAME_LEN);
            }
            Err(_) => break,
        }
    }
    let _ = transport.close();
});
