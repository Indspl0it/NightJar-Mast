//! Fuzzes the one-shot name service lookup with untrusted replies.
//!
//! Input layout: bytes 0..4 are the service to look up (little-endian), then datagram
//! records: one flag byte (bits 0-1 pick the sender: 0 the name service, 1 a server, 2 the
//! control port of another node, 3 no address; bit 2 marks the datagram as truncated), one
//! length byte, then that many bytes. After the last record the socket reports a reset. No
//! input may panic and the result stays bounded.
#![no_main]

use std::collections::VecDeque;
use std::time::Duration;

use libfuzzer_sys::fuzz_target;
use nj_core::BridgeError;
use nj_qrtr::{DatagramSocket, MAX_SERVERS, QRTR_PORT_CTRL, QrtrAddr, Received, lookup};

const LOCAL: QrtrAddr = QrtrAddr {
    node: 1,
    port: 0x4000,
};

struct Datagram {
    from: Option<QrtrAddr>,
    truncated: bool,
    bytes: Vec<u8>,
}

fn records(mut data: &[u8]) -> VecDeque<Datagram> {
    let mut out = VecDeque::new();
    while let [flags, len, rest @ ..] = data {
        let take = usize::from(*len).min(rest.len());
        let (bytes, tail) = rest.split_at(take);
        let from = match flags & 0x03 {
            0 => Some(QrtrAddr::new(LOCAL.node, QRTR_PORT_CTRL)),
            1 => Some(QrtrAddr::new(0, 35)),
            2 => Some(QrtrAddr::new(7, QRTR_PORT_CTRL)),
            _ => None,
        };
        out.push_back(Datagram {
            from,
            truncated: flags & 0x04 != 0,
            bytes: bytes.to_vec(),
        });
        data = tail;
    }
    out
}

struct FakeSocket {
    queue: VecDeque<Datagram>,
    sent: usize,
}

impl DatagramSocket for FakeSocket {
    fn local_addr(&self) -> QrtrAddr {
        LOCAL
    }

    fn send_to(&mut self, bytes: &[u8], _to: QrtrAddr) -> Result<(), BridgeError> {
        assert!(bytes.len() <= 64);
        self.sent += 1;
        Ok(())
    }

    fn recv_from(&mut self, buf: &mut [u8], _timeout: Duration) -> Result<Received, BridgeError> {
        let Some(d) = self.queue.pop_front() else {
            return Err(BridgeError::Closed {
                name: "fuzz socket",
            });
        };
        let len = d.bytes.len().min(buf.len());
        buf[..len].copy_from_slice(&d.bytes[..len]);
        let truncated = d.truncated || d.bytes.len() > buf.len();
        Ok(Received::new(len, truncated, d.from, 0))
    }
}

fuzz_target!(|data: &[u8]| {
    let Some((head, rest)) = data.split_first_chunk::<4>() else {
        return;
    };
    let service = u32::from_le_bytes(*head);
    let mut sock = FakeSocket {
        queue: records(rest),
        sent: 0,
    };
    if let Ok(result) = lookup(&mut sock, service, Duration::from_millis(500)) {
        assert!(result.map.len() <= MAX_SERVERS);
        // The request, then the DEL_LOOKUP after the end reply.
        assert_eq!(sock.sent, 2);
    }
});
