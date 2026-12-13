//! The log-packet decoder: frames in, [`LogPacketRecord`]s out.
//!
//! The decoder emits a record only for the log codes the bridge uses: the OTA
//! codes and the plaintext codes seen on the reference phone. Every other code
//! is skipped and counted. An OTA packet whose layout is not known gives no
//! record and is counted per code. An OTA packet of a known layout that does
//! not fit its payload is an error and is counted per code. Counts per code
//! are kept for every code, up to a fixed number of distinct codes.

use std::collections::BTreeMap;

use nj_core::{BridgeError, Decoder, Frame, LogPacketRecord, Record, RecordTime};

use crate::ota::{Ota, OtaFields, is_ota_code, parse_ota};
use crate::packet::{LogPacket, Parsed, Wrapper, parse_frame};

/// Plaintext log codes seen on the reference phone that the bridge keeps:
/// two from the multi-SIM wrapper and three from plain frames.
pub const PLAINTEXT_CODES: [u16; 5] = [0x184E, 0xB192, 0x1544, 0x1D15, 0x7001];

/// Most distinct log codes that get their own count. Later new codes are
/// counted together in [`DecodeStats::codes_over_limit`].
pub const MAX_COUNTED_CODES: usize = 1024;

/// True when the decoder emits a record for `code`.
pub fn is_recorded_code(code: u16) -> bool {
    is_ota_code(code) || PLAINTEXT_CODES.contains(&code)
}

/// Packet counts per log code, bounded to [`MAX_COUNTED_CODES`] codes.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct CodeCounts {
    counts: BTreeMap<u16, u64>,
    over_limit: u64,
}

impl CodeCounts {
    /// Counts one packet with `code`.
    pub fn add(&mut self, code: u16) {
        if let Some(count) = self.counts.get_mut(&code) {
            *count = count.saturating_add(1);
        } else if self.counts.len() < MAX_COUNTED_CODES {
            self.counts.insert(code, 1);
        } else {
            self.over_limit = self.over_limit.saturating_add(1);
        }
    }

    /// The count for `code`. Zero for a code never seen.
    pub fn get(&self, code: u16) -> u64 {
        self.counts.get(&code).copied().unwrap_or(0)
    }

    /// Every counted code with its count, in code order.
    pub fn iter(&self) -> impl Iterator<Item = (u16, u64)> + '_ {
        self.counts.iter().map(|(code, count)| (*code, *count))
    }

    /// Packets whose code came after the limit of distinct codes was reached.
    pub fn over_limit(&self) -> u64 {
        self.over_limit
    }
}

/// What the decoder saw since it was made. Every counter saturates.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DecodeStats {
    /// Log packets read, from plain frames and from multi-SIM wrappers.
    pub packets: u64,
    /// Records emitted.
    pub records: u64,
    /// Packets skipped because the decoder does not use their code.
    pub skipped_codes: u64,
    /// Multi-SIM wrappers around another command.
    pub wrapped_other: u64,
    /// Frames of other DIAG commands.
    pub other_frames: u64,
    /// Frames refused as broken.
    pub malformed: u64,
    /// Packet counts from plain frames, per code.
    pub plain_codes: CodeCounts,
    /// Packet counts from multi-SIM wrappers, per code.
    pub wrapped_codes: CodeCounts,
    /// OTA packets without a record because the code, or the version of the
    /// code, has no known layout, per code.
    pub ota_layout_unknown: CodeCounts,
    /// OTA packets of a known layout refused because a header or length field
    /// does not fit the payload, per code. Each is also in `malformed`.
    pub ota_length_failed: CodeCounts,
}

impl DecodeStats {
    /// Packets whose code came after the limit of distinct codes was reached,
    /// in all count tables.
    pub fn codes_over_limit(&self) -> u64 {
        self.plain_codes
            .over_limit()
            .saturating_add(self.wrapped_codes.over_limit())
            .saturating_add(self.ota_layout_unknown.over_limit())
            .saturating_add(self.ota_length_failed.over_limit())
    }
}

/// Decodes plaintext DIAG log packets.
#[derive(Debug, Clone, Default)]
pub struct LogPacketDecoder {
    stats: DecodeStats,
}

impl LogPacketDecoder {
    /// Makes a decoder with zero counts.
    pub fn new() -> Self {
        Self::default()
    }

    /// The counts since the decoder was made.
    pub fn stats(&self) -> &DecodeStats {
        &self.stats
    }

    fn record(
        &self,
        packet: &LogPacket<'_>,
        ota: Option<OtaFields<'_>>,
        received_ns: i64,
    ) -> Result<Record, BridgeError> {
        let mut record = LogPacketRecord::new(RecordTime::modem(packet.timestamp, received_ns));
        record.log_code = packet.log_code;
        record.sub_id = match packet.sub_id {
            None => None,
            Some(sub_id) => Some(u8::try_from(sub_id).map_err(|_| BridgeError::Malformed {
                what: "multi-SIM wrapper",
                detail: "subscription ID is above 255",
            })?),
        };
        match ota {
            Some(fields) => {
                record.version = fields.version;
                record.channel = fields.channel;
                record.radio_bearer = fields.radio_bearer;
                record.pci = fields.pci;
                record.arfcn = fields.arfcn;
                record.sfn = fields.sfn;
                record.payload = fields.pdu.to_vec();
            }
            None => record.payload = packet.payload.to_vec(),
        }
        Ok(Record::LogPacket(record))
    }

    fn decode_frame(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        let packet = match parse_frame(frame.bytes())? {
            Parsed::Packet(packet) => packet,
            Parsed::WrappedOther { .. } => {
                self.stats.wrapped_other = self.stats.wrapped_other.saturating_add(1);
                return Ok(0);
            }
            Parsed::NotLogPacket => {
                self.stats.other_frames = self.stats.other_frames.saturating_add(1);
                return Ok(0);
            }
        };
        self.stats.packets = self.stats.packets.saturating_add(1);
        match packet.wrapper {
            Wrapper::Plain => self.stats.plain_codes.add(packet.log_code),
            Wrapper::MultiSim | Wrapper::ToolForm => self.stats.wrapped_codes.add(packet.log_code),
        }
        if !is_recorded_code(packet.log_code) {
            self.stats.skipped_codes = self.stats.skipped_codes.saturating_add(1);
            return Ok(0);
        }
        let ota = match parse_ota(packet.log_code, packet.payload) {
            Ok(Ota::NotOta) => None,
            Ok(Ota::Known(fields)) => Some(fields),
            Ok(Ota::UnknownLayout { .. }) => {
                self.stats.ota_layout_unknown.add(packet.log_code);
                return Ok(0);
            }
            Err(error) => {
                self.stats.ota_length_failed.add(packet.log_code);
                return Err(error);
            }
        };
        let record = self.record(&packet, ota, frame.received_ns())?;
        out.push(record);
        self.stats.records = self.stats.records.saturating_add(1);
        Ok(1)
    }
}

impl Decoder for LogPacketDecoder {
    fn name(&self) -> &'static str {
        "logpkt"
    }

    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        let result = self.decode_frame(frame, out);
        if result.is_err() {
            self.stats.malformed = self.stats.malformed.saturating_add(1);
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    fn plain(code: u16, timestamp: u64, payload: &[u8]) -> Vec<u8> {
        let item = u16::try_from(payload.len().saturating_add(12)).unwrap_or(u16::MAX);
        let mut frame = vec![0x10, 0];
        frame.extend_from_slice(&item.to_le_bytes());
        frame.extend_from_slice(&item.to_le_bytes());
        frame.extend_from_slice(&code.to_le_bytes());
        frame.extend_from_slice(&timestamp.to_le_bytes());
        frame.extend_from_slice(payload);
        frame
    }

    fn wrapped(sub_id: u32, inner: &[u8]) -> Vec<u8> {
        let mut frame = vec![0x98, 1, 0, 0];
        frame.extend_from_slice(&sub_id.to_le_bytes());
        frame.extend_from_slice(inner);
        frame
    }

    fn decode(decoder: &mut LogPacketDecoder, bytes: &[u8]) -> Result<Vec<Record>, BridgeError> {
        let frame = Frame::from_bytes(bytes, 1_000)?;
        let mut out = Vec::new();
        decoder.decode(&frame, &mut out)?;
        Ok(out)
    }

    fn only_record(records: Vec<Record>) -> Result<LogPacketRecord, String> {
        let mut iter = records.into_iter();
        match (iter.next(), iter.next()) {
            (Some(Record::LogPacket(record)), None) => Ok(record),
            other => Err(format!("expected one log packet record, got {other:?}")),
        }
    }

    #[test]
    fn plaintext_code_gives_a_record_with_the_payload() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        let record = only_record(decode(&mut decoder, &plain(0x1544, 42, &[9, 8, 7]))?)?;
        assert_eq!(record.log_code, 0x1544);
        assert_eq!(record.time.modem_ts, Some(42));
        assert_eq!(record.time.received_ns, 1_000);
        assert_eq!(record.sub_id, None);
        assert_eq!(record.version, None);
        assert_eq!(record.payload, vec![9, 8, 7]);
        assert_eq!(decoder.stats().records, 1);
        assert_eq!(decoder.stats().plain_codes.get(0x1544), 1);
        Ok(())
    }

    #[test]
    fn wrapped_packet_keeps_the_sub_id() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        let frame = wrapped(1, &plain(0x184E, 5, &[1]));
        let record = only_record(decode(&mut decoder, &frame)?)?;
        assert_eq!(record.sub_id, Some(1));
        assert_eq!(record.log_code, 0x184E);
        assert_eq!(decoder.stats().wrapped_codes.get(0x184E), 1);
        assert_eq!(decoder.stats().plain_codes.get(0x184E), 0);
        Ok(())
    }

    #[test]
    fn ota_code_gives_header_fields_and_the_raw_pdu() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        // GSM RR, channel 0x81 (direction bit set), message type, length 2, PDU.
        let frame = plain(0x512F, 7, &[0x81, 0x1B, 2, 0x06, 0x1B]);
        let record = only_record(decode(&mut decoder, &frame)?)?;
        assert_eq!(record.log_code, 0x512F);
        assert_eq!(record.channel, Some(1));
        assert_eq!(record.payload, vec![0x06, 0x1B]);
        Ok(())
    }

    #[test]
    fn lte_rrc_version_30_in_a_wrapper_gives_cell_fields_and_the_pdu() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        let pdu = [0x40, 0x40, 0x04, 0x03];
        // Version 30: PCI at 6, EARFCN (u32) at 8, PDU type at 14, SIB mask at 15, length at
        // 19, PDU at 24.
        let mut payload = vec![30u8, 0, 0, 0, 0, 0];
        payload.extend_from_slice(&203u16.to_le_bytes());
        payload.extend_from_slice(&39_294u32.to_le_bytes());
        // Two bytes before the PDU type, then the type, the SIB mask and the length.
        payload.extend_from_slice(&[0, 0, 3]);
        payload.extend_from_slice(&[0, 0, 0, 0]);
        payload.extend_from_slice(&4u16.to_le_bytes());
        // Three bytes between the length and the PDU.
        payload.extend_from_slice(&[0, 0, 0]);
        payload.extend_from_slice(&pdu);
        let frame = wrapped(2, &plain(0xB0C0, 9, &payload));
        let record = only_record(decode(&mut decoder, &frame)?)?;
        assert_eq!(record.sub_id, Some(2));
        assert_eq!(record.version, Some(30));
        assert_eq!(record.channel, Some(3));
        assert_eq!(record.pci, Some(203));
        assert_eq!(record.arfcn, Some(39_294));
        assert_eq!(record.radio_bearer, None);
        assert_eq!(record.payload, pdu.to_vec());
        // A length field that disagrees with the payload is a broken packet.
        let mut short = payload.clone();
        short.pop();
        assert!(decode(&mut decoder, &wrapped(2, &plain(0xB0C0, 9, &short))).is_err());
        assert_eq!(decoder.stats().ota_length_failed.get(0xB0C0), 1);
        Ok(())
    }

    #[test]
    fn versioned_gsm_rr_keeps_the_channel_byte_and_the_direction_bit() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        // Version 1, channel 0x81 (BCCH, downlink), message type, length, L3 PDU.
        let pdu = [0x59, 0x06, 0x1A];
        let frame = wrapped(1, &plain(0x5B2F, 4, &[1, 0x81, 0x1A, 3, 0x59, 0x06, 0x1A]));
        let record = only_record(decode(&mut decoder, &frame)?)?;
        assert_eq!(record.sub_id, Some(1));
        assert_eq!(record.version, Some(1));
        assert_eq!(record.channel, Some(0x81));
        assert_eq!(record.payload, pdu.to_vec());
        // Another version has no known layout: no record, no error.
        let other = plain(0x5B2F, 4, &[2, 0x81, 0x1A, 3, 0x59, 0x06, 0x1A]);
        assert!(decode(&mut decoder, &other)?.is_empty());
        assert_eq!(decoder.stats().ota_layout_unknown.get(0x5B2F), 1);
        // A length that disagrees with the payload is a broken packet.
        let broken = plain(0x5B2F, 4, &[1, 0x81, 0x1A, 9, 0x59, 0x06, 0x1A]);
        assert!(decode(&mut decoder, &broken).is_err());
        assert_eq!(decoder.stats().ota_length_failed.get(0x5B2F), 1);
        Ok(())
    }

    #[test]
    fn unknown_codes_are_skipped_and_counted() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        assert!(decode(&mut decoder, &plain(0x1586, 1, &[0; 8]))?.is_empty());
        assert!(decode(&mut decoder, &wrapped(2, &plain(0x1C8E, 1, &[])))?.is_empty());
        let stats = decoder.stats();
        assert_eq!(stats.packets, 2);
        assert_eq!(stats.skipped_codes, 2);
        assert_eq!(stats.records, 0);
        assert_eq!(stats.plain_codes.get(0x1586), 1);
        assert_eq!(stats.wrapped_codes.get(0x1C8E), 1);
        Ok(())
    }

    #[test]
    fn other_frames_give_no_record_and_no_error() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        assert!(decode(&mut decoder, &[0x9D, 0, 1, 2])?.is_empty());
        assert!(decode(&mut decoder, &wrapped(1, &[0x79, 0, 0]))?.is_empty());
        assert_eq!(decoder.stats().other_frames, 1);
        assert_eq!(decoder.stats().wrapped_other, 1);
        assert_eq!(decoder.stats().packets, 0);
        Ok(())
    }

    #[test]
    fn broken_frames_are_errors_and_counted() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        let mut broken = plain(0x1544, 1, &[1, 2]);
        broken.pop();
        assert!(decode(&mut decoder, &broken).is_err());
        // A broken OTA header is an error too, and gives no record.
        let bad_ota = plain(0x512F, 1, &[0x81, 0x1B, 9, 0x06]);
        assert!(decode(&mut decoder, &bad_ota).is_err());
        // A subscription ID above 255 cannot fit the record.
        let big_sub = wrapped(300, &plain(0x184E, 1, &[]));
        assert!(decode(&mut decoder, &big_sub).is_err());
        assert_eq!(decoder.stats().malformed, 3);
        assert_eq!(decoder.stats().records, 0);
        // Only the OTA header failure counts per code.
        assert_eq!(decoder.stats().ota_length_failed.get(0x512F), 1);
        assert_eq!(decoder.stats().ota_length_failed.get(0x1544), 0);
        assert_eq!(decoder.stats().ota_length_failed.get(0x184E), 0);
        Ok(())
    }

    #[test]
    fn known_layout_length_failure_is_counted_per_code() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        // WCDMA RRC, length 5 but one PDU byte.
        let short = plain(0x412F, 1, &[4, 2, 5, 0, 0xAB]);
        assert!(decode(&mut decoder, &short).is_err());
        // GSM RR, length 1 but two PDU bytes: bytes after the PDU.
        let long = wrapped(0, &plain(0x512F, 1, &[0x01, 0x1B, 1, 0x06, 0x1B]));
        assert!(decode(&mut decoder, &long).is_err());
        assert!(decode(&mut decoder, &long).is_err());
        let stats = decoder.stats();
        assert_eq!(stats.ota_length_failed.get(0x412F), 1);
        assert_eq!(stats.ota_length_failed.get(0x512F), 2);
        assert_eq!(stats.malformed, 3);
        assert_eq!(stats.records, 0);
        assert_eq!(stats.ota_layout_unknown.iter().count(), 0);
        Ok(())
    }

    #[test]
    fn nr_code_gives_no_record_and_is_counted() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        // NR RRC OTA: the layout is not known, so no byte becomes a PDU.
        let frame = plain(0xB821, 3, &[0x0E, 0, 1, 0, 0x7E, 0x40]);
        assert!(decode(&mut decoder, &frame)?.is_empty());
        assert!(decode(&mut decoder, &wrapped(1, &frame))?.is_empty());
        let stats = decoder.stats();
        assert_eq!(stats.packets, 2);
        assert_eq!(stats.records, 0);
        assert_eq!(stats.malformed, 0);
        assert_eq!(stats.skipped_codes, 0);
        assert_eq!(stats.ota_layout_unknown.get(0xB821), 2);
        assert_eq!(stats.ota_length_failed.get(0xB821), 0);
        Ok(())
    }

    #[test]
    fn unknown_lte_rrc_version_gives_no_record_and_is_counted() -> TestResult {
        let mut decoder = LogPacketDecoder::new();
        // LTE RRC OTA version 0x63 is not in the layout table.
        let frame = plain(
            0xB0C0,
            3,
            &[0x63, 15, 0, 3, 0x65, 0, 0x3A, 7, 0x23, 1, 7, 1, 0, 0x40],
        );
        assert!(decode(&mut decoder, &frame)?.is_empty());
        let stats = decoder.stats();
        assert_eq!(stats.records, 0);
        assert_eq!(stats.malformed, 0);
        assert_eq!(stats.ota_layout_unknown.get(0xB0C0), 1);
        assert_eq!(stats.plain_codes.get(0xB0C0), 1);
        Ok(())
    }

    #[test]
    fn codes_over_limit_sums_every_table() {
        let mut stats = DecodeStats::default();
        for code in 0..=u16::MAX {
            stats.ota_layout_unknown.add(code);
            stats.ota_length_failed.add(code);
        }
        let per_table = 65_536u64.saturating_sub(1024);
        assert_eq!(stats.codes_over_limit(), per_table.saturating_mul(2));
    }

    #[test]
    fn code_counts_stop_growing_at_the_limit() {
        let mut counts = CodeCounts::default();
        for code in 0..=u16::MAX {
            counts.add(code);
        }
        counts.add(0);
        assert_eq!(counts.iter().count(), MAX_COUNTED_CODES);
        assert_eq!(counts.get(0), 2);
        let expected_over = 65_536u64.saturating_sub(1024);
        assert_eq!(counts.over_limit(), expected_over);
    }

    #[test]
    fn recorded_codes_are_the_ota_and_plaintext_codes() {
        for code in PLAINTEXT_CODES {
            assert!(is_recorded_code(code));
        }
        for code in crate::ota::OTA_CODES {
            assert!(is_recorded_code(code));
        }
        assert!(!is_recorded_code(0x1586));
        assert_eq!(LogPacketDecoder::new().name(), "logpkt");
    }
}
