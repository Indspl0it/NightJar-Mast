//! The NFLOG reader on hand-built netlink datagrams: framing, attributes, IP headers, verdicts,
//! counts of every dropped item, the normalizer and the configuration requests.
//!
//! Every address is from the documentation ranges (192.0.2.0/24, 2001:db8::/32).

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use nj_core::{
    BridgeError, ClockFit, Decoder, EgressAddr, EgressEvent, EgressVerdict, Frame, Normalize,
    NormalizeContext, Record, RecordTime, Transport,
};
use nj_netfilter::nflog::netlink::{
    self, AF_INET, AF_INET6, MAX_ATTRS, MSG_TYPE_CONFIG, MSG_TYPE_PACKET, NFULA_PAYLOAD,
    NFULA_PREFIX, NFULA_UID, NLMSG_DONE, NLMSG_ERROR, NLMSG_OVERRUN,
};
use nj_netfilter::nflog::normalize::{RULE_OBSERVE, RULE_REJECT, address_text, to_event};
use nj_netfilter::nflog::packet::{proto, summarize};
use nj_netfilter::nflog::source::{NetlinkSource, NflogTransport, Received};
use nj_netfilter::nflog::{
    GROUP_OBSERVE, GROUP_REJECT, HEADER_COPY_RANGE, NflogDecoder, NflogGroups, NflogNormalizer,
    NflogStats, UNKNOWN_UID,
};
use nj_proto::v1::egress_observed::Protocol;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, NormalizedEvent, Source};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const RECEIVED_NS: i64 = 5_000_000_000;
const APP_UID: u32 = 10_123;
const DST_V4: [u8; 4] = [192, 0, 2, 10];
const DST_V6: [u8; 16] = [
    0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x01,
];

// ---- builders ----

fn attr(out: &mut Vec<u8>, attr_type: u16, value: &[u8]) {
    let len = u16::try_from(value.len().saturating_add(4)).unwrap_or(u16::MAX);
    out.extend_from_slice(&len.to_ne_bytes());
    out.extend_from_slice(&attr_type.to_ne_bytes());
    out.extend_from_slice(value);
    while out.len() & 3 != 0 {
        out.push(0);
    }
}

/// A netlink message of `msg_type` with `body` after the header, padded to 4 bytes.
fn message(msg_type: u16, body: &[u8]) -> Vec<u8> {
    let len = u32::try_from(body.len().saturating_add(16)).unwrap_or(u32::MAX);
    let mut out = Vec::new();
    out.extend_from_slice(&len.to_ne_bytes());
    out.extend_from_slice(&msg_type.to_ne_bytes());
    out.extend_from_slice(&0u16.to_ne_bytes());
    out.extend_from_slice(&1u32.to_ne_bytes());
    out.extend_from_slice(&0u32.to_ne_bytes());
    out.extend_from_slice(body);
    while out.len() & 3 != 0 {
        out.push(0);
    }
    out
}

/// A logged packet message: netfilter header, then the user ID (when given) and the packet.
fn logged(family: u8, group: u16, uid: Option<u32>, packet: Option<&[u8]>) -> Vec<u8> {
    let mut body = vec![family, 0];
    body.extend_from_slice(&group.to_be_bytes());
    attr(&mut body, NFULA_PREFIX, b"nj\0");
    if let Some(uid) = uid {
        attr(&mut body, NFULA_UID, &uid.to_be_bytes());
    }
    if let Some(packet) = packet {
        attr(&mut body, NFULA_PAYLOAD, packet);
    }
    message(MSG_TYPE_PACKET, &body)
}

/// An IPv4 packet header with `proto`, total length `total`, a fragment field and, after the
/// header, the source and destination ports.
fn ipv4(proto: u8, total: u16, fragment: u16, dport: Option<u16>) -> Vec<u8> {
    let mut p = vec![0x45, 0];
    p.extend_from_slice(&total.to_be_bytes());
    p.extend_from_slice(&[0, 0]);
    p.extend_from_slice(&fragment.to_be_bytes());
    p.extend_from_slice(&[64, proto, 0, 0]);
    p.extend_from_slice(&[192, 0, 2, 1]);
    p.extend_from_slice(&DST_V4);
    if let Some(port) = dport {
        p.extend_from_slice(&40_000u16.to_be_bytes());
        p.extend_from_slice(&port.to_be_bytes());
    }
    p
}

/// An IPv6 fixed header with `next` and `payload_len`, then `rest`.
fn ipv6(next: u8, payload_len: u16, rest: &[u8]) -> Vec<u8> {
    let mut p = vec![0x60, 0, 0, 0];
    p.extend_from_slice(&payload_len.to_be_bytes());
    p.extend_from_slice(&[next, 64]);
    p.extend_from_slice(&[
        0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02,
    ]);
    p.extend_from_slice(&DST_V6);
    p.extend_from_slice(rest);
    p
}

fn ports(dport: u16) -> Vec<u8> {
    let mut p = 40_000u16.to_be_bytes().to_vec();
    p.extend_from_slice(&dport.to_be_bytes());
    p
}

fn decode(datagram: &[u8]) -> Result<(Vec<Record>, NflogStats), Box<dyn std::error::Error>> {
    let frame = Frame::from_bytes(datagram, RECEIVED_NS)?;
    let mut decoder = NflogDecoder::new();
    let mut out = Vec::new();
    let appended = decoder.decode(&frame, &mut out)?;
    assert_eq!(appended, out.len());
    assert_eq!(decoder.name(), "nflog");
    Ok((out, decoder.stats()))
}

fn egress(records: &[Record]) -> Vec<EgressEvent> {
    records
        .iter()
        .filter_map(|r| match r {
            Record::Egress(e) => Some(e.clone()),
            _ => None,
        })
        .collect()
}

fn expected(
    uid: u32,
    proto: u8,
    dst: EgressAddr,
    dport: u16,
    bytes: u32,
    verdict: EgressVerdict,
) -> EgressEvent {
    let mut event = EgressEvent::new(RecordTime::received(RECEIVED_NS));
    event.uid = uid;
    event.proto = proto;
    event.dst = dst;
    event.dport = dport;
    event.bytes = bytes;
    event.verdict = verdict;
    event
}

// ---- decoder ----

#[test]
fn an_observed_ipv4_tcp_packet_gives_one_record() -> TestResult {
    let packet = ipv4(proto::TCP, 60, 0, Some(443));
    let datagram = logged(AF_INET, GROUP_OBSERVE, Some(APP_UID), Some(&packet));

    let (records, stats) = decode(&datagram)?;

    assert_eq!(
        egress(&records),
        vec![expected(
            APP_UID,
            proto::TCP,
            EgressAddr::V4(DST_V4),
            443,
            60,
            EgressVerdict::Observed
        )]
    );
    assert_eq!(stats.datagrams, 1);
    assert_eq!(stats.packets, 1);
    assert_eq!(stats.records, 1);
    Ok(())
}

#[test]
fn a_rejected_ipv6_udp_packet_gives_one_record() -> TestResult {
    let packet = ipv6(proto::UDP, 120, &ports(53));
    let datagram = logged(AF_INET6, GROUP_REJECT, Some(APP_UID), Some(&packet));

    let (records, _) = decode(&datagram)?;

    assert_eq!(
        egress(&records),
        vec![expected(
            APP_UID,
            proto::UDP,
            EgressAddr::V6(DST_V6),
            53,
            160,
            EgressVerdict::Rejected
        )]
    );
    Ok(())
}

#[test]
fn ipv6_extension_headers_are_walked_to_the_ports() -> TestResult {
    // Hop-by-hop options (8 bytes), destination options (16 bytes), then TCP.
    let mut rest = vec![proto::DEST_OPTS, 0, 0, 0, 0, 0, 0, 0];
    rest.extend_from_slice(&[proto::TCP, 1]);
    rest.extend_from_slice(&[0; 14]);
    rest.extend_from_slice(&ports(8080));
    let packet = ipv6(proto::HOP_BY_HOP, 60, &rest);

    let summary = summarize(AF_INET6, &packet)?;

    assert_eq!(summary.proto, proto::TCP);
    assert_eq!(summary.dport, Some(8080));
    assert_eq!(summary.length, 100);
    Ok(())
}

#[test]
fn a_later_ipv6_fragment_has_no_port() -> TestResult {
    // Fragment header with offset 1 (in 8-byte units).
    let rest = [proto::UDP, 0, 0x00, 0x08, 0, 0, 0, 1];
    let packet = ipv6(proto::FRAGMENT, 100, &rest);

    let summary = summarize(AF_INET6, &packet)?;

    assert_eq!(summary.proto, proto::UDP);
    assert_eq!(summary.dport, None);
    Ok(())
}

#[test]
fn the_first_ipv6_fragment_has_its_port() -> TestResult {
    let mut rest = vec![proto::UDP, 0, 0x00, 0x01, 0, 0, 0, 1];
    rest.extend_from_slice(&ports(123));
    let packet = ipv6(proto::FRAGMENT, 100, &rest);

    assert_eq!(summarize(AF_INET6, &packet)?.dport, Some(123));
    Ok(())
}

#[test]
fn an_esp_packet_has_no_port() -> TestResult {
    let packet = ipv6(proto::ESP, 100, &[0; 8]);
    let summary = summarize(AF_INET6, &packet)?;
    assert_eq!(summary.proto, proto::ESP);
    assert_eq!(summary.dport, None);
    Ok(())
}

#[test]
fn too_many_ipv6_extension_headers_leave_the_port_unknown() -> TestResult {
    let mut rest = Vec::new();
    for _ in 0..12 {
        rest.extend_from_slice(&[proto::DEST_OPTS, 0, 0, 0, 0, 0, 0, 0]);
    }
    let packet = ipv6(proto::DEST_OPTS, 96, &rest);

    let summary = summarize(AF_INET6, &packet)?;

    assert_eq!(summary.proto, proto::DEST_OPTS);
    assert_eq!(summary.dport, None);
    Ok(())
}

#[test]
fn a_later_ipv4_fragment_has_no_port() -> TestResult {
    let packet = ipv4(proto::UDP, 60, 0x0010, Some(53));
    let summary = summarize(AF_INET, &packet)?;
    assert_eq!(summary.proto, proto::UDP);
    assert_eq!(summary.dport, None);
    Ok(())
}

#[test]
fn icmp_has_no_port() -> TestResult {
    let packet = ipv4(1, 84, 0, Some(9));
    assert_eq!(summarize(AF_INET, &packet)?.dport, None);
    Ok(())
}

#[test]
fn a_copy_that_cuts_off_the_ports_keeps_the_record_without_a_port() -> TestResult {
    let packet = ipv4(proto::TCP, 1500, 0, None);
    let datagram = logged(AF_INET, GROUP_OBSERVE, Some(APP_UID), Some(&packet));

    let (records, _) = decode(&datagram)?;

    let events = egress(&records);
    let event = events.first().ok_or("no record")?;
    assert_eq!(event.dport, 0);
    assert_eq!(event.bytes, 1500);
    Ok(())
}

#[test]
fn ipv4_options_move_the_ports() -> TestResult {
    // Header length 6 words: 4 option bytes before the ports.
    let mut packet = ipv4(proto::TCP, 64, 0, None);
    if let Some(first) = packet.first_mut() {
        *first = 0x46;
    }
    packet.extend_from_slice(&[1, 1, 1, 0]);
    packet.extend_from_slice(&ports(993));

    assert_eq!(summarize(AF_INET, &packet)?.dport, Some(993));
    Ok(())
}

#[test]
fn bad_ip_headers_are_refused() {
    // Too short, wrong version, header length below 20, total length below the header.
    assert!(summarize(AF_INET, &[0x45; 10]).is_err());
    let mut wrong_version = ipv4(proto::TCP, 60, 0, None);
    if let Some(first) = wrong_version.first_mut() {
        *first = 0x65;
    }
    assert!(summarize(AF_INET, &wrong_version).is_err());
    let mut short_ihl = ipv4(proto::TCP, 60, 0, None);
    if let Some(first) = short_ihl.first_mut() {
        *first = 0x44;
    }
    assert!(summarize(AF_INET, &short_ihl).is_err());
    assert!(summarize(AF_INET, &ipv4(proto::TCP, 10, 0, None)).is_err());
    assert!(summarize(AF_INET6, &[0x60; 39]).is_err());
    assert!(summarize(AF_INET6, &ipv4(proto::TCP, 60, 0, None)).is_err());
    assert!(summarize(7, &ipv4(proto::TCP, 60, 0, None)).is_err());
}

#[test]
fn several_messages_in_one_datagram_give_one_record_each() -> TestResult {
    let mut datagram = logged(
        AF_INET,
        GROUP_OBSERVE,
        Some(APP_UID),
        Some(&ipv4(proto::TCP, 60, 0, Some(443))),
    );
    datagram.extend(logged(
        AF_INET6,
        GROUP_REJECT,
        Some(APP_UID),
        Some(&ipv6(proto::UDP, 20, &ports(53))),
    ));
    datagram.extend(message(NLMSG_DONE, &[]));

    let (records, stats) = decode(&datagram)?;

    let verdicts: Vec<EgressVerdict> = egress(&records).iter().map(|e| e.verdict).collect();
    assert_eq!(
        verdicts,
        vec![EgressVerdict::Observed, EgressVerdict::Rejected]
    );
    assert_eq!(stats.packets, 2);
    assert_eq!(stats.ignored, 1);
    Ok(())
}

#[test]
fn a_packet_of_another_group_is_dropped_and_counted() -> TestResult {
    let packet = ipv4(proto::TCP, 60, 0, Some(443));
    let (records, stats) = decode(&logged(AF_INET, 7, Some(APP_UID), Some(&packet)))?;
    assert!(records.is_empty());
    assert_eq!(stats.other_group, 1);
    assert_eq!(stats.records, 0);
    Ok(())
}

#[test]
fn a_packet_without_a_user_id_gets_the_unknown_user_id() -> TestResult {
    let packet = ipv4(proto::UDP, 60, 0, Some(123));
    let (records, _) = decode(&logged(AF_INET, GROUP_OBSERVE, None, Some(&packet)))?;
    let events = egress(&records);
    let event = events.first().ok_or("no record")?;
    assert_eq!(event.uid, UNKNOWN_UID);
    assert_ne!(event.uid, 0);
    Ok(())
}

#[test]
fn a_packet_without_bytes_or_with_a_cut_header_is_dropped_and_counted() -> TestResult {
    let mut datagram = logged(AF_INET, GROUP_OBSERVE, Some(APP_UID), None);
    datagram.extend(logged(
        AF_INET,
        GROUP_OBSERVE,
        Some(APP_UID),
        Some(&[0x45, 0, 0, 60]),
    ));
    let (records, stats) = decode(&datagram)?;
    assert!(records.is_empty());
    assert_eq!(stats.no_header, 2);
    Ok(())
}

#[test]
fn a_packet_of_another_family_is_dropped_and_counted() -> TestResult {
    let packet = ipv4(proto::TCP, 60, 0, Some(443));
    let (records, stats) = decode(&logged(7, GROUP_OBSERVE, Some(APP_UID), Some(&packet)))?;
    assert!(records.is_empty());
    assert_eq!(stats.other_family, 1);
    Ok(())
}

#[test]
fn a_framing_error_keeps_the_messages_before_it() -> TestResult {
    let mut datagram = logged(
        AF_INET,
        GROUP_OBSERVE,
        Some(APP_UID),
        Some(&ipv4(proto::TCP, 60, 0, Some(443))),
    );
    // A header whose length is larger than the bytes that remain.
    datagram.extend_from_slice(&200u32.to_ne_bytes());
    datagram.extend_from_slice(&MSG_TYPE_PACKET.to_ne_bytes());
    datagram.extend_from_slice(&[0; 10]);

    let (records, stats) = decode(&datagram)?;

    assert_eq!(egress(&records).len(), 1);
    assert_eq!(stats.malformed, 1);
    Ok(())
}

#[test]
fn a_message_length_below_the_header_is_malformed() -> TestResult {
    let mut datagram = 8u32.to_ne_bytes().to_vec();
    datagram.extend_from_slice(&[0; 12]);
    let (records, stats) = decode(&datagram)?;
    assert!(records.is_empty());
    assert_eq!(stats.malformed, 1);
    Ok(())
}

#[test]
fn a_cut_header_at_the_end_is_malformed() -> TestResult {
    let (records, stats) = decode(&[0x10, 0, 0, 0, 0, 4])?;
    assert!(records.is_empty());
    assert_eq!(stats.malformed, 1);
    Ok(())
}

#[test]
fn a_bad_attribute_drops_only_its_message() -> TestResult {
    // Attribute length 2: shorter than the attribute header.
    let mut body = vec![AF_INET, 0];
    body.extend_from_slice(&GROUP_OBSERVE.to_be_bytes());
    body.extend_from_slice(&2u16.to_ne_bytes());
    body.extend_from_slice(&NFULA_UID.to_ne_bytes());
    let mut datagram = message(MSG_TYPE_PACKET, &body);
    datagram.extend(logged(
        AF_INET,
        GROUP_OBSERVE,
        Some(APP_UID),
        Some(&ipv4(proto::TCP, 60, 0, Some(443))),
    ));

    let (records, stats) = decode(&datagram)?;

    assert_eq!(egress(&records).len(), 1);
    assert_eq!(stats.malformed, 1);
    assert_eq!(stats.packets, 2);
    Ok(())
}

#[test]
fn a_twice_given_user_id_or_a_wrong_size_is_malformed() -> TestResult {
    let packet = ipv4(proto::TCP, 60, 0, Some(443));
    let mut body = vec![AF_INET, 0];
    body.extend_from_slice(&GROUP_OBSERVE.to_be_bytes());
    attr(&mut body, NFULA_UID, &1u32.to_be_bytes());
    attr(&mut body, NFULA_UID, &2u32.to_be_bytes());
    attr(&mut body, NFULA_PAYLOAD, &packet);
    let mut datagram = message(MSG_TYPE_PACKET, &body);

    let mut short = vec![AF_INET, 0];
    short.extend_from_slice(&GROUP_OBSERVE.to_be_bytes());
    attr(&mut short, NFULA_UID, &[1, 2]);
    attr(&mut short, NFULA_PAYLOAD, &packet);
    datagram.extend(message(MSG_TYPE_PACKET, &short));

    let (records, stats) = decode(&datagram)?;

    assert!(records.is_empty());
    assert_eq!(stats.malformed, 2);
    Ok(())
}

#[test]
fn more_than_the_attribute_limit_is_malformed() -> TestResult {
    let mut body = vec![AF_INET, 0];
    body.extend_from_slice(&GROUP_OBSERVE.to_be_bytes());
    for _ in 0..=MAX_ATTRS {
        attr(&mut body, NFULA_PREFIX, b"x\0");
    }
    let (records, stats) = decode(&message(MSG_TYPE_PACKET, &body))?;
    assert!(records.is_empty());
    assert_eq!(stats.malformed, 1);
    Ok(())
}

#[test]
fn kernel_errors_and_overruns_are_counted_and_acks_ignored() -> TestResult {
    let mut datagram = message(NLMSG_ERROR, &(-105i32).to_ne_bytes());
    datagram.extend(message(NLMSG_ERROR, &0i32.to_ne_bytes()));
    datagram.extend(message(NLMSG_OVERRUN, &[]));
    datagram.extend(message(NLMSG_ERROR, &[]));
    datagram.extend(message(MSG_TYPE_CONFIG, &[0, 0, 0, 41]));

    let (records, stats) = decode(&datagram)?;

    assert!(records.is_empty());
    assert_eq!(stats.kernel_errors, 1);
    assert_eq!(stats.overruns, 1);
    assert_eq!(stats.malformed, 1);
    assert_eq!(stats.ignored, 2);
    Ok(())
}

#[test]
fn an_empty_datagram_gives_nothing() -> TestResult {
    let (records, stats) = decode(&[])?;
    assert!(records.is_empty());
    assert_eq!(stats.malformed, 0);
    assert_eq!(stats.datagrams, 1);
    Ok(())
}

#[test]
fn a_last_message_without_padding_is_read() -> TestResult {
    // A 25-byte packet: the payload attribute is 29 bytes and the message ends 3 bytes before
    // the next multiple of 4, with no padding after it.
    let mut packet = ipv4(proto::TCP, 61, 0, Some(443));
    packet.push(0xAA);
    let mut body = vec![AF_INET, 0];
    body.extend_from_slice(&GROUP_OBSERVE.to_be_bytes());
    attr(&mut body, NFULA_UID, &APP_UID.to_be_bytes());
    attr(&mut body, NFULA_PAYLOAD, &packet);
    body.truncate(body.len().saturating_sub(3));
    let mut datagram = message(MSG_TYPE_PACKET, &body);
    datagram.truncate(body.len().saturating_add(16));
    assert_ne!(datagram.len() & 3, 0);

    let (records, stats) = decode(&datagram)?;

    assert_eq!(egress(&records).len(), 1);
    assert_eq!(stats.malformed, 0);
    Ok(())
}

// ---- normalizer ----

#[test]
fn the_normalizer_makes_an_egress_observed_event() -> TestResult {
    let record = expected(
        APP_UID,
        proto::TCP,
        EgressAddr::V4(DST_V4),
        80,
        60,
        EgressVerdict::Observed,
    );
    let fit = ClockFit::new(1.0)?;
    let ctx = NormalizeContext::new(&fit);
    let mut normalizer = NflogNormalizer::new();
    let mut out: Vec<NormalizedEvent> = Vec::new();

    let added = normalizer.normalize(&Record::Egress(record), &ctx, &mut out)?;

    assert_eq!(added, 1);
    let event = out.first().ok_or("no event")?;
    assert_eq!(event.source, Source::Nflog as i32);
    assert_eq!(event.confidence, Confidence::High as i32);
    assert_eq!(event.sim, -1);
    let Some(Body::EgressObserved(body)) = &event.body else {
        return Err("not an egress event".into());
    };
    assert_eq!(body.uid, 10_123);
    assert_eq!(body.host, "192.0.2.10");
    assert_eq!(body.port, 80);
    assert_eq!(body.protocol, Protocol::Tcp as i32);
    assert_eq!(body.bytes, 60);
    assert!(body.cleartext_http);
    assert_eq!(body.rule, RULE_OBSERVE);
    assert!(body.package.is_empty());
    Ok(())
}

#[test]
fn the_event_marks_unknowns_and_rejects() -> TestResult {
    let record = expected(
        UNKNOWN_UID,
        proto::SCTP,
        EgressAddr::V6(DST_V6),
        0,
        200,
        EgressVerdict::Rejected,
    );
    let event = to_event(&record, 1, 1, 0);
    let Some(Body::EgressObserved(body)) = &event.body else {
        return Err("not an egress event".into());
    };
    assert_eq!(body.uid, -1);
    assert_eq!(body.protocol, Protocol::Unspecified as i32);
    assert!(!body.cleartext_http);
    assert_eq!(body.rule, RULE_REJECT);
    assert_eq!(body.host, "2001:db8:0:0:0:0:0:1");
    Ok(())
}

#[test]
fn a_user_id_that_does_not_fit_is_sent_as_unknown() -> TestResult {
    let record = expected(
        u32::MAX.saturating_sub(1),
        proto::UDP,
        EgressAddr::Unknown,
        53,
        1,
        EgressVerdict::Observed,
    );
    let event = to_event(&record, 1, 1, 0);
    let Some(Body::EgressObserved(body)) = &event.body else {
        return Err("not an egress event".into());
    };
    assert_eq!(body.uid, -1);
    assert!(body.host.is_empty());
    Ok(())
}

#[test]
fn the_normalizer_ignores_other_records() -> TestResult {
    let fit = ClockFit::new(1.0)?;
    let ctx = NormalizeContext::new(&fit);
    let mut out = Vec::new();
    let other = Record::ModemClient(nj_core::ModemClientEvent::new(RecordTime::received(1)));
    assert_eq!(NflogNormalizer::new().normalize(&other, &ctx, &mut out)?, 0);
    assert!(out.is_empty());
    Ok(())
}

#[test]
fn addresses_are_written_as_text() {
    assert_eq!(address_text(&EgressAddr::V4([0, 0, 0, 0])), "0.0.0.0");
    assert_eq!(
        address_text(&EgressAddr::V6([0xff; 16])),
        "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"
    );
    assert_eq!(address_text(&EgressAddr::Unknown), "");
}

// ---- configuration requests ----

#[test]
fn the_bind_request_has_the_kernel_layout() {
    let request = netlink::bind_request(GROUP_OBSERVE, 9);
    let mut want = Vec::new();
    want.extend_from_slice(&28u32.to_ne_bytes());
    want.extend_from_slice(&0x0401u16.to_ne_bytes());
    want.extend_from_slice(&0x0005u16.to_ne_bytes());
    want.extend_from_slice(&9u32.to_ne_bytes());
    want.extend_from_slice(&0u32.to_ne_bytes());
    want.extend_from_slice(&[0, 0, 0, 41]);
    want.extend_from_slice(&5u16.to_ne_bytes());
    want.extend_from_slice(&1u16.to_ne_bytes());
    want.extend_from_slice(&[1, 0, 0, 0]);
    assert_eq!(request, want);
    assert_eq!(MSG_TYPE_CONFIG, 0x0401);
    assert_eq!(MSG_TYPE_PACKET, 0x0400);
}

#[test]
fn the_copy_mode_request_asks_for_the_headers_only() {
    let request = netlink::copy_mode_request(GROUP_REJECT, HEADER_COPY_RANGE, 3);
    let mut want = Vec::new();
    want.extend_from_slice(&32u32.to_ne_bytes());
    want.extend_from_slice(&0x0401u16.to_ne_bytes());
    want.extend_from_slice(&0x0005u16.to_ne_bytes());
    want.extend_from_slice(&3u32.to_ne_bytes());
    want.extend_from_slice(&0u32.to_ne_bytes());
    want.extend_from_slice(&[0, 0, 0, 42]);
    want.extend_from_slice(&10u16.to_ne_bytes());
    want.extend_from_slice(&2u16.to_ne_bytes());
    want.extend_from_slice(&128u32.to_be_bytes());
    want.extend_from_slice(&[2, 0, 0, 0]);
    assert_eq!(request, want);
}

// ---- transport ----

/// One scripted receive.
enum Script {
    Datagram(Vec<u8>),
    Truncated,
    Overrun,
}

/// An in-memory netlink source. It answers each configuration request with an
/// acknowledgement (or a refusal), and then gives the scripted datagrams.
type Sent = Arc<Mutex<Vec<Vec<u8>>>>;

struct FakeSource {
    sent: Sent,
    queue: VecDeque<Script>,
    refuse: bool,
    /// Logged packets the kernel sends before each acknowledgement.
    noise_before_ack: usize,
    /// The limits of the reads that went through `recv_until`.
    until_limits: Arc<Mutex<Vec<Option<Duration>>>>,
}

impl NetlinkSource for FakeSource {
    fn recv_until(
        &mut self,
        buf: &mut [u8],
        timeout: Option<Duration>,
    ) -> Result<Received, BridgeError> {
        if let Ok(mut limits) = self.until_limits.lock() {
            limits.push(timeout);
        }
        self.recv(buf, timeout.unwrap_or_default())
    }

    fn waker(&self) -> Option<nj_core::WakeFn> {
        Some(Arc::new(|| {}))
    }

    fn send(&mut self, bytes: &[u8]) -> Result<(), BridgeError> {
        if let Ok(mut sent) = self.sent.lock() {
            sent.push(bytes.to_vec());
        }
        let seq = bytes
            .get(8..12)
            .and_then(|b| <[u8; 4]>::try_from(b).ok())
            .map_or(0, u32::from_ne_bytes);
        let code: i32 = if self.refuse { -1 } else { 0 };
        let mut body = code.to_ne_bytes().to_vec();
        body.extend_from_slice(bytes.get(..16).unwrap_or_default());
        let mut ack = message(NLMSG_ERROR, &body);
        if let Some(seq_field) = ack.get_mut(8..12) {
            seq_field.copy_from_slice(&seq.to_ne_bytes());
        }
        let mut front = Vec::new();
        for _ in 0..self.noise_before_ack {
            front.push(Script::Datagram(logged(AF_INET, GROUP_OBSERVE, None, None)));
        }
        front.push(Script::Datagram(ack));
        for item in front.into_iter().rev() {
            self.queue.push_front(item);
        }
        Ok(())
    }

    fn recv(&mut self, buf: &mut [u8], timeout: Duration) -> Result<Received, BridgeError> {
        let timed_out = BridgeError::Timeout {
            op: "fake recv",
            limit_ms: u64::try_from(timeout.as_millis()).unwrap_or(u64::MAX),
        };
        let received = |len, truncated, overrun| Received {
            len,
            truncated,
            overrun,
            received_ns: RECEIVED_NS,
        };
        match self.queue.pop_front() {
            None => Err(timed_out),
            Some(Script::Truncated) => Ok(received(buf.len(), true, false)),
            Some(Script::Overrun) => Ok(received(0, false, true)),
            Some(Script::Datagram(bytes)) => {
                let len = bytes.len().min(buf.len());
                let (dst, src) = (buf.get_mut(..len), bytes.get(..len));
                if let (Some(dst), Some(src)) = (dst, src) {
                    dst.copy_from_slice(src);
                }
                Ok(received(len, false, false))
            }
        }
    }
}

/// A transport over a fake source that the factory hands over once.
fn transport(
    queue: Vec<Script>,
    refuse: bool,
    noise_before_ack: usize,
) -> (NflogTransport<FakeSource>, Sent) {
    transport_with(queue, refuse, noise_before_ack, NflogGroups::GENERIC)
}

fn transport_with(
    queue: Vec<Script>,
    refuse: bool,
    noise_before_ack: usize,
    groups: NflogGroups,
) -> (NflogTransport<FakeSource>, Sent) {
    let sent: Sent = Arc::new(Mutex::new(Vec::new()));
    let source = FakeSource {
        sent: Arc::clone(&sent),
        queue: queue.into(),
        refuse,
        noise_before_ack,
        until_limits: Arc::new(Mutex::new(Vec::new())),
    };
    let mut slot = Some(source);
    let factory = Box::new(move || {
        slot.take().ok_or(BridgeError::Unsupported {
            what: "the fake source opens once",
        })
    });
    (NflogTransport::with_groups(factory, groups), sent)
}

fn sent_requests(sent: &Sent) -> Vec<Vec<u8>> {
    sent.lock().map(|s| s.clone()).unwrap_or_default()
}

#[test]
fn open_binds_both_groups_and_asks_for_the_headers_only() -> TestResult {
    let (mut nflog, sent) = transport(Vec::new(), false, 1);

    nflog.open()?;

    let requests = sent_requests(&sent);
    assert_eq!(requests.len(), 4);
    let groups: Vec<Option<&[u8]>> = requests.iter().map(|r| r.get(18..20)).collect();
    let observe = GROUP_OBSERVE.to_be_bytes();
    let reject = GROUP_REJECT.to_be_bytes();
    assert_eq!(
        groups,
        vec![
            Some(observe.as_slice()),
            Some(observe.as_slice()),
            Some(reject.as_slice()),
            Some(reject.as_slice())
        ]
    );
    // The second request of each group is the copy mode with the header range.
    let range = HEADER_COPY_RANGE.to_be_bytes();
    assert_eq!(
        requests.get(1).and_then(|r| r.get(24..28)),
        Some(range.as_slice())
    );
    // A logged packet before each acknowledgement was skipped and counted.
    assert_eq!(nflog.stats().skipped_during_setup, 4);
    // A second open does nothing.
    nflog.open()?;
    assert_eq!(sent_requests(&sent).len(), 4);
    Ok(())
}

#[test]
fn a_refused_bind_fails_the_open_and_closes_the_source() -> TestResult {
    let (mut nflog, sent) = transport(Vec::new(), true, 0);

    assert!(nflog.open().is_err());
    assert_eq!(sent_requests(&sent).len(), 1);
    let mut frame = Frame::new();
    assert!(matches!(
        nflog.read(&mut frame),
        Err(BridgeError::NotOpen { .. })
    ));
    Ok(())
}

#[test]
fn read_gives_one_datagram_and_skips_cut_and_overrun_ones() -> TestResult {
    let packet = logged(
        AF_INET,
        GROUP_OBSERVE,
        Some(APP_UID),
        Some(&ipv4(proto::TCP, 60, 0, Some(443))),
    );
    let queue = vec![
        Script::Truncated,
        Script::Overrun,
        Script::Datagram(packet.clone()),
    ];
    let (mut nflog, _) = transport(queue, false, 0);
    nflog.open()?;
    let mut frame = Frame::new();

    nflog.read(&mut frame)?;

    assert_eq!(frame.bytes(), packet.as_slice());
    assert_eq!(frame.received_ns(), RECEIVED_NS);
    assert_eq!(nflog.stats().truncated, 1);
    assert_eq!(nflog.stats().overruns, 1);
    // Nothing more: the read times out.
    assert!(matches!(
        nflog.read(&mut frame),
        Err(BridgeError::Timeout { .. })
    ));
    Ok(())
}

#[test]
fn the_source_waker_is_offered_only_while_the_transport_is_open() -> TestResult {
    let (mut nflog, _) = transport(vec![Script::Datagram(vec![0; 16])], false, 0);
    assert!(
        nflog.waker().is_none(),
        "no waker before the transport opens"
    );
    nflog.open()?;
    assert!(nflog.waker().is_some());
    let mut frame = Frame::new();
    nflog.read(&mut frame)?;
    Ok(())
}

#[test]
fn too_many_drops_end_the_read_with_a_timeout() -> TestResult {
    let queue = (0..20).map(|_| Script::Overrun).collect();
    let (mut nflog, _) = transport(queue, false, 0);
    nflog.open()?;
    let mut frame = Frame::new();
    assert!(matches!(
        nflog.read(&mut frame),
        Err(BridgeError::Timeout { .. })
    ));
    assert_eq!(nflog.stats().overruns, 8);
    Ok(())
}

#[test]
fn close_unbinds_and_can_run_twice_and_writes_are_refused() -> TestResult {
    let (mut nflog, sent) = transport(Vec::new(), false, 0);
    assert_eq!(nflog.name(), "nflog");
    nflog.close()?;
    assert!(sent_requests(&sent).is_empty());
    nflog.open()?;
    assert!(nflog.write(&Frame::new()).is_err());

    nflog.close()?;
    nflog.close()?;

    let requests = sent_requests(&sent);
    assert_eq!(requests.len(), 6);
    // The last two are the unbind commands.
    assert_eq!(requests.get(4).and_then(|r| r.get(24)), Some(&2u8));
    assert_eq!(requests.get(5).and_then(|r| r.get(24)), Some(&2u8));
    Ok(())
}

#[test]
fn the_unbind_request_names_the_group() {
    let request = netlink::unbind_request(GROUP_REJECT, 4);
    assert_eq!(request.get(16..20), Some([0u8, 0, 0, 42].as_slice()));
    assert_eq!(request.get(24), Some(&2u8));
}

#[test]
fn open_binds_the_groups_of_the_profile() -> TestResult {
    let groups = NflogGroups {
        observe: 51,
        reject: 52,
    };
    let (mut nflog, sent) = transport_with(Vec::new(), false, 0, groups);

    nflog.open()?;

    let requests = sent_requests(&sent);
    let bound: Vec<Option<&[u8]>> = requests.iter().map(|r| r.get(18..20)).collect();
    let (observe, reject) = (51u16.to_be_bytes(), 52u16.to_be_bytes());
    assert_eq!(
        bound,
        vec![
            Some(observe.as_slice()),
            Some(observe.as_slice()),
            Some(reject.as_slice()),
            Some(reject.as_slice())
        ]
    );
    Ok(())
}

#[test]
fn the_decoder_takes_the_verdict_from_the_groups_of_the_profile() -> TestResult {
    let groups = NflogGroups {
        observe: 51,
        reject: 52,
    };
    let packet = ipv4(proto::TCP, 60, 0, Some(443));
    let mut decoder = NflogDecoder::with_groups(groups);
    let mut out = Vec::new();
    for (group, expected) in [(51, 1), (52, 1), (GROUP_OBSERVE, 0), (GROUP_REJECT, 0)] {
        let frame = Frame::from_bytes(
            &logged(AF_INET, group, Some(APP_UID), Some(&packet)),
            RECEIVED_NS,
        )?;
        let before = out.len();
        decoder.decode(&frame, &mut out)?;
        assert_eq!(out.len() - before, expected, "group {group}");
    }
    assert_eq!(decoder.stats().other_group, 2);
    assert_eq!(decoder.stats().records, 2);
    Ok(())
}
