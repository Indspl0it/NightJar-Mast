//! A scripted in-memory transport and reply builders.

// Each test file uses a different part of this module.
#![allow(dead_code)]

use std::collections::VecDeque;
use std::time::Duration;

use nj_core::{BridgeError, Frame, Transport};

/// The receive time that the fake reports.
pub const RECEIVED_NS: i64 = 5_000_000_000;

/// The reference modem build string (from the reference device, not an identifier).
pub const BUILD: &str = "MPSS.DE.7.0-02698-PAKALA_GEN_PACK-1.105244.225";

/// A short time limit for tests that wait for a timeout.
pub const SHORT: Duration = Duration::from_millis(40);

/// One scripted result of `read`.
#[derive(Debug, Clone)]
pub enum Step {
    /// A frame with these bytes.
    Reply(Vec<u8>),
    /// A transport read timeout.
    Timeout,
    /// The peer closed the transport.
    Closed,
}

/// A transport that returns scripted reads and records every write.
#[derive(Debug, Default)]
pub struct FakeTransport {
    pub steps: VecDeque<Step>,
    pub written: Vec<Vec<u8>>,
    pub opens: u32,
    pub closes: u32,
    pub fail_open: bool,
    pub fail_write: bool,
    /// The read limits that the channel set, in order.
    pub limits: Vec<Option<Duration>>,
}

impl FakeTransport {
    pub fn with(steps: Vec<Step>) -> Self {
        Self {
            steps: steps.into(),
            ..Self::default()
        }
    }
}

impl Transport for FakeTransport {
    fn name(&self) -> &'static str {
        "fake"
    }

    fn set_read_limit(&mut self, limit: Option<Duration>) {
        self.limits.push(limit);
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        if self.fail_open {
            return Err(BridgeError::io(
                "fake open",
                std::io::Error::from(std::io::ErrorKind::PermissionDenied),
            ));
        }
        self.opens = self.opens.saturating_add(1);
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        match self.steps.pop_front() {
            Some(Step::Reply(bytes)) => {
                frame.extend(&bytes)?;
                frame.set_received_ns(RECEIVED_NS);
                Ok(())
            }
            Some(Step::Closed) => Err(BridgeError::Closed { name: "fake" }),
            Some(Step::Timeout) | None => {
                // A real transport waits before it times out. Do not spin.
                std::thread::sleep(Duration::from_millis(1));
                Err(BridgeError::Timeout {
                    op: "fake read",
                    limit_ms: 1,
                })
            }
        }
    }

    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        if self.fail_write {
            return Err(BridgeError::io(
                "fake write",
                std::io::Error::from(std::io::ErrorKind::BrokenPipe),
            ));
        }
        self.written.push(frame.bytes().to_vec());
        Ok(())
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        self.closes = self.closes.saturating_add(1);
        Ok(())
    }
}

/// Wraps `body` as `07 00 <u16 len>` then `7E 01 <u16 len> <body> 7E`, the reply form seen on
/// the reference device.
pub fn wrapped(body: &[u8]) -> Vec<u8> {
    let inner = non_hdlc(body);
    let mut out = vec![0x07, 0x00];
    out.extend_from_slice(&u16::try_from(inner.len()).unwrap().to_le_bytes());
    out.extend_from_slice(&inner);
    out
}

/// `7E 01 <u16 len> <body> 7E`.
pub fn non_hdlc(body: &[u8]) -> Vec<u8> {
    let mut out = vec![0x7E, 0x01];
    out.extend_from_slice(&u16::try_from(body.len()).unwrap().to_le_bytes());
    out.extend_from_slice(body);
    out.push(0x7E);
    out
}

/// An EXT_BUILD_ID response body: opcode, version, reserved, hw version, model, strings.
pub fn ext_build_id_body(build: &str, model: Option<&str>) -> Vec<u8> {
    let mut out = vec![0x7C, 0x02, 0x00, 0x00];
    out.extend_from_slice(&0x0012_00E1_u32.to_le_bytes());
    out.extend_from_slice(&0x0000_1234_u32.to_le_bytes());
    out.extend_from_slice(build.as_bytes());
    out.push(0);
    if let Some(m) = model {
        out.extend_from_slice(m.as_bytes());
        out.push(0);
    }
    out
}

/// A VERNO response body with the given text fields and trailing numeric fields.
pub fn verno_body() -> Vec<u8> {
    let mut out = vec![0x00];
    out.extend_from_slice(b"Nov 07 2026");
    out.extend_from_slice(b"10:11:12");
    out.extend_from_slice(b"Nov 07 2026");
    out.extend_from_slice(b"10:11:12");
    out.extend_from_slice(b"pakala\0\0");
    out.extend_from_slice(&[0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08]);
    out
}
