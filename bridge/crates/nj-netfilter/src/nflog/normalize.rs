//! Turns egress records into `EgressObserved` events for the app.

use std::fmt::Write as _;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use nj_core::{
    BridgeError, EgressAddr, EgressEvent, EgressVerdict, Normalize, NormalizeContext, Record,
};
use nj_proto::v1::egress_observed::Protocol;
use nj_proto::v1::normalized_event::Body;
use nj_proto::v1::{Confidence, EgressObserved, NormalizedEvent, Source};

use super::UNKNOWN_UID;
use super::packet::proto;

/// The backend name of the events.
pub const BACKEND: &str = "netfilter";

/// The rule text of an observed packet.
pub const RULE_OBSERVE: &str = "observe";
/// The rule text of a rejected packet.
pub const RULE_REJECT: &str = "reject";
/// The rule text when the verdict is not known.
pub const RULE_UNKNOWN: &str = "unknown";

/// The SIM slot value for an event about the whole device.
const WHOLE_DEVICE: i32 = -1;

/// The HTTP port. A TCP packet to it is marked as cleartext HTTP.
const HTTP_PORT: u16 = 80;

/// The sequence number of the next event. The IPC layer owns the numbers that the app sees and
/// may replace this value.
static NEXT_SEQ: AtomicU64 = AtomicU64::new(1);

fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

/// The address as text: dotted decimal for IPv4, eight hex groups for IPv6, and an empty text
/// when it is not known.
pub fn address_text(addr: &EgressAddr) -> String {
    match addr {
        EgressAddr::Unknown => String::new(),
        EgressAddr::V4([a, b, c, d]) => format!("{a}.{b}.{c}.{d}"),
        EgressAddr::V6(bytes) => {
            let mut text = String::with_capacity(39);
            for (index, pair) in bytes.as_chunks::<2>().0.iter().enumerate() {
                if index > 0 {
                    text.push(':');
                }
                // Writing to a String does not fail.
                let _ = write!(text, "{:x}", u16::from_be_bytes(*pair));
            }
            text
        }
    }
}

/// Builds the event for one egress record.
///
/// The source is the netfilter log (`SOURCE_NFLOG`), a raw kernel fact, so the confidence is
/// high. A user ID that is not known or does not fit is sent as -1. The package name is left
/// empty: the app maps the user ID to its package. An unknown port is sent as 0.
pub fn to_event(
    record: &EgressEvent,
    ts_elapsed_ns: i64,
    seq: u64,
    ts_wall_ms: i64,
) -> NormalizedEvent {
    let protocol = match record.proto {
        proto::TCP => Protocol::Tcp,
        proto::UDP => Protocol::Udp,
        _ => Protocol::Unspecified,
    };
    let rule = match record.verdict {
        EgressVerdict::Observed => RULE_OBSERVE,
        EgressVerdict::Rejected => RULE_REJECT,
        _ => RULE_UNKNOWN,
    };
    let uid = if record.uid == UNKNOWN_UID {
        -1
    } else {
        i32::try_from(record.uid).unwrap_or(-1)
    };
    NormalizedEvent {
        seq,
        ts_elapsed_ns,
        sim: WHOLE_DEVICE,
        source: Source::Nflog as i32,
        confidence: Confidence::High as i32,
        backend: BACKEND.to_owned(),
        ts_wall_ms,
        body: Some(Body::EgressObserved(EgressObserved {
            uid,
            package: String::new(),
            host: address_text(&record.dst),
            port: u32::from(record.dport),
            protocol: protocol as i32,
            bytes: u64::from(record.bytes),
            cleartext_http: protocol == Protocol::Tcp && record.dport == HTTP_PORT,
            rule: rule.to_owned(),
        })),
        ..Default::default()
    }
}

/// The normalizer for [`Record::Egress`]. It ignores every other record kind.
#[derive(Debug, Default, Clone, Copy)]
pub struct NflogNormalizer;

impl NflogNormalizer {
    /// Makes a normalizer.
    pub fn new() -> Self {
        Self
    }
}

impl Normalize<NormalizedEvent> for NflogNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::Egress(event) = record else {
            return Ok(0);
        };
        let seq = NEXT_SEQ.fetch_add(1, Ordering::Relaxed);
        out.push(to_event(
            event,
            ctx.elapsed_ns(&event.time),
            seq,
            wall_clock_ms(),
        ));
        Ok(1)
    }
}
