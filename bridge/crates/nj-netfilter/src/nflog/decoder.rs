//! The NFLOG decoder: one netlink datagram in, one `EgressEvent` record per logged packet out.

use nj_core::{BridgeError, Decoder, EgressEvent, EgressVerdict, Frame, Record, RecordTime};

use super::netlink::{
    MSG_TYPE_PACKET, NLMSG_ERROR, NLMSG_OVERRUN, error_code, parse_packet, split_messages,
};
use super::packet::summarize;
use super::{NflogGroups, UNKNOWN_UID};

/// The decoder name in the bridge registry.
pub const DECODER_NAME: &str = "nflog";

/// What the decoder counted since it was made. Every dropped item is counted here.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct NflogStats {
    /// Datagrams read.
    pub datagrams: u64,
    /// Logged packet messages read.
    pub packets: u64,
    /// Egress records made.
    pub records: u64,
    /// Logged packets of a group that NightJar does not use. Dropped.
    pub other_group: u64,
    /// Logged packets without packet bytes or with a cut-off IP header. Dropped.
    pub no_header: u64,
    /// Logged packets of an address family other than IPv4 and IPv6. Dropped.
    pub other_family: u64,
    /// Messages or datagrams that break the format rules. The rest of a bad datagram is dropped.
    pub malformed: u64,
    /// Netlink error messages from the kernel (acknowledgements are not counted).
    pub kernel_errors: u64,
    /// Netlink overrun messages: the kernel lost log messages.
    pub overruns: u64,
    /// Messages of another type: no-op, done, or configuration. Ignored.
    pub ignored: u64,
}

/// Decodes netlink datagrams of the netfilter log subsystem.
///
/// The verdict comes from the log group: the observe group is an observed and allowed packet,
/// the reject group a rejected packet. A packet of any other group is dropped and counted, so a
/// packet never gets a verdict that NightJar did not set. A packet without a user ID gets
/// [`UNKNOWN_UID`], never 0 (root). The packet bytes are read for their headers only and are
/// not kept in the record.
#[derive(Debug, Default)]
pub struct NflogDecoder {
    stats: NflogStats,
    groups: NflogGroups,
}

impl NflogDecoder {
    /// Makes a decoder with zero counts.
    pub fn new() -> Self {
        Self::default()
    }

    /// Makes a decoder that takes the verdict from `groups`.
    pub fn with_groups(groups: NflogGroups) -> Self {
        Self {
            stats: NflogStats::default(),
            groups,
        }
    }

    /// The counts since the decoder was made.
    pub fn stats(&self) -> NflogStats {
        self.stats
    }

    /// The record of one logged packet message, or `None` when it is dropped (and counted).
    fn packet_record(&mut self, payload: &[u8], time: RecordTime) -> Option<EgressEvent> {
        self.stats.packets = self.stats.packets.saturating_add(1);
        let logged = match parse_packet(payload) {
            Ok(logged) => logged,
            Err(_) => {
                self.stats.malformed = self.stats.malformed.saturating_add(1);
                return None;
            }
        };
        let verdict = if logged.group == self.groups.observe {
            EgressVerdict::Observed
        } else if logged.group == self.groups.reject {
            EgressVerdict::Rejected
        } else {
            self.stats.other_group = self.stats.other_group.saturating_add(1);
            return None;
        };
        let Some(packet) = logged.packet else {
            self.stats.no_header = self.stats.no_header.saturating_add(1);
            return None;
        };
        let summary = match summarize(logged.family, packet) {
            Ok(summary) => summary,
            Err(BridgeError::Unsupported { .. }) => {
                self.stats.other_family = self.stats.other_family.saturating_add(1);
                return None;
            }
            Err(BridgeError::Truncated { .. }) => {
                self.stats.no_header = self.stats.no_header.saturating_add(1);
                return None;
            }
            Err(_) => {
                self.stats.malformed = self.stats.malformed.saturating_add(1);
                return None;
            }
        };
        let mut event = EgressEvent::new(time);
        event.uid = logged.uid.unwrap_or(UNKNOWN_UID);
        event.proto = summary.proto;
        event.dst = summary.dst;
        // Port 0 is not a valid destination port, so it stands for "unknown" here.
        event.dport = summary.dport.unwrap_or(0);
        event.bytes = summary.length;
        event.verdict = verdict;
        Some(event)
    }
}

impl Decoder for NflogDecoder {
    fn name(&self) -> &'static str {
        DECODER_NAME
    }

    /// Decodes one datagram. Messages before a framing error are kept; the error is counted and
    /// the rest of the datagram is dropped. Returns the number of records appended.
    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        self.stats.datagrams = self.stats.datagrams.saturating_add(1);
        let time = RecordTime::received(frame.received_ns());
        let mut messages = Vec::new();
        if split_messages(frame.bytes(), &mut messages).is_err() {
            self.stats.malformed = self.stats.malformed.saturating_add(1);
        }
        let mut appended: usize = 0;
        for message in &messages {
            match message.msg_type {
                MSG_TYPE_PACKET => {
                    if let Some(event) = self.packet_record(message.payload, time) {
                        out.push(Record::Egress(event));
                        appended = appended.saturating_add(1);
                        self.stats.records = self.stats.records.saturating_add(1);
                    }
                }
                NLMSG_ERROR => match error_code(message.payload) {
                    Some(0) => self.stats.ignored = self.stats.ignored.saturating_add(1),
                    Some(_) => {
                        self.stats.kernel_errors = self.stats.kernel_errors.saturating_add(1);
                    }
                    None => self.stats.malformed = self.stats.malformed.saturating_add(1),
                },
                NLMSG_OVERRUN => self.stats.overruns = self.stats.overruns.saturating_add(1),
                // No-op, done, configuration answers and any other type.
                _ => self.stats.ignored = self.stats.ignored.saturating_add(1),
            }
        }
        Ok(appended)
    }
}
