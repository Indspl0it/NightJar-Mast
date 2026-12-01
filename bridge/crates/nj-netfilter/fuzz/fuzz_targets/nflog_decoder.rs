//! Fuzzes the NFLOG decoder, the netlink splitters and the IP header reader.
//!
//! The input is a list of datagrams, each one a little-endian `u16` length and that many bytes.
//! A short last datagram takes what is left. No input may panic, the decoder never fails, and
//! its counters must agree with the records it returns.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_core::{Decoder, Frame};
use nj_netfilter::nflog::NflogDecoder;
use nj_netfilter::nflog::netlink::{self, AF_INET, AF_INET6, MAX_ATTRS, MAX_MESSAGES};
use nj_netfilter::nflog::packet::summarize;

/// The most datagrams one input feeds to the decoder.
const MAX_DATAGRAMS: usize = 256;

fuzz_target!(|data: &[u8]| {
    let mut decoder = NflogDecoder::new();
    let mut rest = data;
    let mut fed = 0u64;
    let mut returned = 0u64;

    for _ in 0..MAX_DATAGRAMS {
        let Some((len, after)) = rest.split_first_chunk::<2>() else {
            break;
        };
        let len = usize::from(u16::from_le_bytes(*len));
        let take = len.min(after.len());
        let (datagram, next) = after.split_at(take);
        rest = next;

        // The splitters on their own: bounded output, no panic.
        let mut messages = Vec::new();
        let _ = netlink::split_messages(datagram, &mut messages);
        assert!(messages.len() <= MAX_MESSAGES);
        for message in &messages {
            let mut attrs = Vec::new();
            let _ = netlink::split_attrs(message.payload, &mut attrs);
            assert!(attrs.len() <= MAX_ATTRS);
            let _ = netlink::parse_packet(message.payload);
            let _ = netlink::error_code(message.payload);
        }

        // The header reader on the raw bytes, for both families.
        let _ = summarize(AF_INET, datagram);
        let _ = summarize(AF_INET6, datagram);

        // The decoder: never an error, and one record per counted record.
        let Ok(frame) = Frame::from_bytes(datagram, 0) else {
            continue;
        };
        let mut out = Vec::new();
        let appended = decoder.decode(&frame, &mut out);
        assert!(matches!(appended, Ok(n) if n == out.len()));
        fed += 1;
        returned += out.len() as u64;
    }

    let stats = decoder.stats();
    assert_eq!(stats.datagrams, fed);
    assert_eq!(stats.records, returned);
    assert!(stats.records <= stats.packets);
});
