//! The NFLOG decoder against the datagrams in `tests/golden/nflog_datagrams.hex`.
//!
//! The datagrams are synthetic. A Python script built them from the netlink and nfnetlink log
//! layout, apart from the Rust code, with a real IPv4 header checksum. Every address is from the
//! documentation ranges (192.0.2.0/24, 2001:db8::/32).
#![cfg(test)]

use nj_core::{Decoder, EgressAddr, EgressEvent, EgressVerdict, Frame, Record, RecordTime};
use nj_netfilter::nflog::packet::proto;
use nj_netfilter::nflog::{NflogDecoder, UNKNOWN_UID};

const GOLDEN: &str = include_str!("golden/nflog_datagrams.hex");
const RECEIVED_NS: i64 = 5_000_000_000;

fn datagram(name: &str) -> Vec<u8> {
    let hex = GOLDEN
        .lines()
        .filter_map(|line| line.split_once(' '))
        .find_map(|(key, value)| (key == name).then_some(value.trim()))
        .unwrap();
    hex.as_bytes()
        .chunks(2)
        .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
        .collect()
}

fn decode(name: &str) -> Vec<Record> {
    let frame = Frame::from_bytes(&datagram(name), RECEIVED_NS).unwrap();
    let mut out = Vec::new();
    NflogDecoder::new().decode(&frame, &mut out).unwrap();
    out
}

fn egress(
    uid: u32,
    proto: u8,
    dst: EgressAddr,
    dport: u16,
    bytes: u32,
    verdict: EgressVerdict,
) -> Record {
    let mut event = EgressEvent::new(RecordTime::received(RECEIVED_NS));
    event.uid = uid;
    event.proto = proto;
    event.dst = dst;
    event.dport = dport;
    event.bytes = bytes;
    event.verdict = verdict;
    Record::Egress(event)
}

#[test]
fn golden_datagrams_decode_to_the_golden_records() {
    let v6 = [
        0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x01,
    ];

    assert_eq!(
        decode("v4_tcp_observed"),
        vec![egress(
            10_123,
            proto::TCP,
            EgressAddr::V4([192, 0, 2, 10]),
            443,
            60,
            EgressVerdict::Observed
        )]
    );
    assert_eq!(
        decode("v6_udp_rejected"),
        // 120 bytes of payload and the 40-byte fixed header.
        vec![egress(
            10_123,
            proto::UDP,
            EgressAddr::V6(v6),
            53,
            160,
            EgressVerdict::Rejected
        )]
    );
    assert_eq!(
        decode("v4_udp_no_uid"),
        vec![egress(
            UNKNOWN_UID,
            proto::UDP,
            EgressAddr::V4([192, 0, 2, 10]),
            123,
            76,
            EgressVerdict::Observed
        )]
    );
}
