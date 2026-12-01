//! Fuzzes the offline capture decode with untrusted bytes: the HDLC deframer, the log packet
//! decoder and the event limit.
//!
//! Input layout: byte 0 is the event limit; the rest is the capture file. No input may panic.
//! The event count never passes the limit, and a run that stops at the limit says so.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::{BridgeError, Decoder, Normalize, NormalizeContext, Record};
use nj_hdlc::capture::decode_capture;
use nj_logpkt::LogPacketDecoder;

struct Codes;

impl Normalize<u16> for Codes {
    fn normalize(
        &mut self,
        record: &Record,
        _ctx: &NormalizeContext<'_>,
        out: &mut Vec<u16>,
    ) -> Result<usize, BridgeError> {
        if let Record::LogPacket(packet) = record {
            out.push(packet.log_code);
            return Ok(1);
        }
        Ok(0)
    }
}

fuzz_target!(|data: &[u8]| {
    let Some((limit, capture)) = data.split_first() else {
        return;
    };
    let max_events = u64::from(*limit);
    let mut decoders: Vec<Box<dyn Decoder>> = vec![Box::new(LogPacketDecoder::new())];
    let mut normalizers: Vec<Box<dyn Normalize<u16>>> = vec![Box::new(Codes)];
    let mut seen = 0_u64;
    let result = decode_capture(capture, &mut decoders, &mut normalizers, 52.083, max_events, |_| {
        seen = seen.saturating_add(1);
        true
    });
    if let Ok(stats) = result {
        assert!(stats.events <= max_events);
        assert_eq!(stats.events, seen);
        assert!(stats.records >= stats.events);
    }
});
