//! Fuzzes the DIAG command channel with untrusted replies from the command port.
//!
//! Input layout: frame records, each one length byte, then that many bytes. The fake
//! transport gives one record per read and reports a reset after the last one. The channel
//! sends VERNO and EXT_BUILD_ID.
//!
//! No input may panic. Every byte that leaves the channel passes the outbound allow-list, and
//! the channel never sends more requests than it was asked for.
#![no_main]

use std::collections::VecDeque;

use libfuzzer_sys::fuzz_target;
use nj_core::{BridgeError, Frame, Transport};
use nj_diag::allow;
use nj_diag::cmd::{DiagChannel, MIN_REQUEST_TIMEOUT};

struct FakePort {
    replies: VecDeque<Vec<u8>>,
    open: bool,
    writes: u32,
}

impl Transport for FakePort {
    fn name(&self) -> &'static str {
        "fuzz-diag"
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        self.open = true;
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        if !self.open {
            return Err(BridgeError::NotOpen { name: "fuzz-diag" });
        }
        let Some(reply) = self.replies.pop_front() else {
            return Err(BridgeError::Closed { name: "fuzz-diag" });
        };
        frame.extend(&reply)
    }

    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        assert!(
            allow::check(frame.bytes()).is_ok(),
            "a refused request left the channel"
        );
        self.writes += 1;
        Ok(())
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        self.open = false;
        Ok(())
    }
}

fn records(mut data: &[u8]) -> VecDeque<Vec<u8>> {
    let mut out = VecDeque::new();
    while let [len, rest @ ..] = data {
        let take = usize::from(*len).min(rest.len());
        let (bytes, tail) = rest.split_at(take);
        out.push_back(bytes.to_vec());
        data = tail;
    }
    out
}

fuzz_target!(|data: &[u8]| {
    let port = FakePort {
        replies: records(data),
        open: false,
        writes: 0,
    };
    // The shortest time limit: the fake port never waits, it answers or reports a reset.
    let mut channel = DiagChannel::new(port).with_timeout(MIN_REQUEST_TIMEOUT);
    let _ = channel.verno();
    let _ = channel.ext_build_id();
    // Two identity requests.
    assert!(channel.transport().writes <= 2);
    let _ = channel.close();
});
