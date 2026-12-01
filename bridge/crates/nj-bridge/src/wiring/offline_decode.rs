//! `OfflineDecodeRequest`: decodes a modem log file that the user imported, without the radio.
//!
//! The app sends the file in chunks that share one request ID, numbered from 0, with `last` set
//! on the final chunk. [`OfflineDecoder`] keeps the bytes of each open request and checks the
//! chunk order. A chunk that is not the last one gets no answer. On the last chunk the bridge
//! decodes the whole file with the same decoders and normalizers as the live log path (the
//! function that `KIND_DECODE_CAPTURE` uses) and answers with the events in several results of
//! bounded size; the final result has `last` set.
//!
//! Limits: at most [`MAX_OPEN_REQUESTS`] files at one time, at most the capture size limit of the
//! decoder for each file, and [`EVENTS_PER_RESULT`] events or [`RESULT_BYTES`] bytes of events in
//! one result. A refused or failed request gets one result with `last` set, and its bytes are
//! dropped. The end of the connection drops the bytes of every file that is not finished
//! ([`OfflineDecoder::clear`]).
//!
//! Formats: `QMDL` and raw `HDLC` frames. `QMDL2` has another container and is answered with
//! `format_not_supported`. A PCAP file is refused too.

use std::collections::HashMap;

use nj_hdlc::capture::{CaptureStats, MAX_CAPTURE_BYTES, looks_like_packet_capture};
use nj_ipc::session::EXT_RESULT_VERSION;
use nj_proto::v1::{
    ExtStatus, NormalizedEvent, OfflineDecodeRequest, OfflineDecodeResult, offline_decode_request,
};
use prost::Message;

use super::Registry;
use super::wiring_capture::Failure;

/// This file registers no component: the IPC handler calls [`OfflineDecoder::handle`].
pub(crate) fn register(_registry: &mut Registry) {}

/// The most files that are open at one time.
pub(crate) const MAX_OPEN_REQUESTS: usize = 4;

/// The most events in one result.
pub(crate) const EVENTS_PER_RESULT: usize = 128;

/// The most bytes of events in one result. A result stays far below the frame limit.
pub(crate) const RESULT_BYTES: usize = 256 * 1024;

/// The event limit of one file.
pub(crate) const MAX_EVENTS: u64 = 2_000_000;

/// What the decode function gives: the length-delimited events and the counters.
pub(crate) type DecodeOutput = Result<(Vec<u8>, CaptureStats), Failure>;

struct Open {
    next_index: u32,
    bytes: Vec<u8>,
}

/// The state of the files that are being received.
#[derive(Default)]
pub(crate) struct OfflineDecoder {
    open: HashMap<u64, Open>,
}

fn one(request: &OfflineDecodeRequest, status: ExtStatus, code: &str) -> Vec<OfflineDecodeResult> {
    vec![OfflineDecodeResult {
        request_id: request.request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: code.to_owned(),
        events: Vec::new(),
        stats: None,
        last: true,
    }]
}

impl OfflineDecoder {
    /// Takes one chunk. `decode` turns the whole file into events; the daemon passes the capture
    /// decoder, a test passes a fake. Returns the results to send: none for a chunk that is not
    /// the last one.
    pub(crate) fn handle(
        &mut self,
        request: &OfflineDecodeRequest,
        decode: &dyn Fn(&[u8], u64) -> DecodeOutput,
    ) -> Vec<OfflineDecodeResult> {
        use offline_decode_request::Format;
        match Format::try_from(request.format) {
            Ok(Format::Qmdl | Format::Hdlc) => {}
            _ => {
                self.open.remove(&request.request_id);
                return one(request, ExtStatus::Unsupported, "format_not_supported");
            }
        }
        if request.index == 0 {
            if !self.open.contains_key(&request.request_id)
                && self.open.len() >= MAX_OPEN_REQUESTS
            {
                return one(request, ExtStatus::Busy, "too_many_files");
            }
            // A new first chunk starts the file again.
            if looks_like_packet_capture(&request.data) {
                self.open.remove(&request.request_id);
                return one(request, ExtStatus::Refused, "format_not_supported");
            }
            self.open.insert(
                request.request_id,
                Open {
                    next_index: 0,
                    bytes: Vec::new(),
                },
            );
        }
        let Some(file) = self.open.get_mut(&request.request_id) else {
            return one(request, ExtStatus::Error, "no_stream");
        };
        if request.index != file.next_index {
            self.open.remove(&request.request_id);
            return one(request, ExtStatus::Error, "chunk_out_of_order");
        }
        if file.bytes.len().saturating_add(request.data.len()) > MAX_CAPTURE_BYTES {
            self.open.remove(&request.request_id);
            return one(request, ExtStatus::TooLarge, "capture_too_large");
        }
        file.bytes.extend_from_slice(&request.data);
        file.next_index = file.next_index.saturating_add(1);
        if !request.last {
            return Vec::new();
        }
        let Some(file) = self.open.remove(&request.request_id) else {
            return one(request, ExtStatus::Error, "no_stream");
        };
        match decode(&file.bytes, MAX_EVENTS) {
            Ok((encoded, stats)) => results_of(request, &encoded, &stats),
            Err(failure) => {
                let status = if failure.refused {
                    ExtStatus::Refused
                } else {
                    ExtStatus::Error
                };
                one(request, status, failure.code)
            }
        }
    }

    /// Drops every open file, at the end of the connection that sent them.
    pub(crate) fn clear(&mut self) {
        self.open.clear();
    }

    /// The number of files that are open.
    #[cfg(test)]
    pub(crate) fn open_files(&self) -> usize {
        self.open.len()
    }
}

/// The results for the length-delimited `encoded` events. A file that was cut at a limit gets
/// the code `truncated` in the final result, with status OK.
fn results_of(
    request: &OfflineDecodeRequest,
    encoded: &[u8],
    stats: &CaptureStats,
) -> Vec<OfflineDecodeResult> {
    let mut events: Vec<NormalizedEvent> = Vec::new();
    let mut cursor = encoded;
    while !cursor.is_empty() {
        match NormalizedEvent::decode_length_delimited(&mut cursor) {
            Ok(event) => events.push(event),
            Err(_) => return one(request, ExtStatus::Error, "decode_failed"),
        }
    }
    let mut results: Vec<OfflineDecodeResult> = Vec::new();
    let mut batch: Vec<NormalizedEvent> = Vec::new();
    let mut batch_bytes = 0usize;
    for event in events {
        let size = event.encoded_len();
        if !batch.is_empty()
            && (batch.len() >= EVENTS_PER_RESULT || batch_bytes.saturating_add(size) > RESULT_BYTES)
        {
            results.push(part(request, std::mem::take(&mut batch)));
            batch_bytes = 0;
        }
        batch_bytes = batch_bytes.saturating_add(size);
        batch.push(event);
    }
    let mut last = part(request, batch);
    last.last = true;
    if stats.truncated {
        last.error_code = "truncated".to_owned();
    }
    results.push(last);
    results
}

fn part(request: &OfflineDecodeRequest, events: Vec<NormalizedEvent>) -> OfflineDecodeResult {
    OfflineDecodeResult {
        request_id: request.request_id,
        version: EXT_RESULT_VERSION,
        status: ExtStatus::Ok as i32,
        error_code: String::new(),
        events,
        stats: None,
        last: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use offline_decode_request::Format;

    fn chunk(id: u64, index: u32, data: &[u8], last: bool) -> OfflineDecodeRequest {
        OfflineDecodeRequest {
            request_id: id,
            version: 1,
            format: Format::Qmdl as i32,
            index,
            data: data.to_vec(),
            last,
        }
    }

    /// A decoder that makes `n` events, where `n` is the number of input bytes.
    fn fake(bytes: &[u8], _max: u64) -> DecodeOutput {
        let mut out = Vec::new();
        for seq in 0..bytes.len() {
            let event = NormalizedEvent {
                seq: u64::try_from(seq).unwrap_or(0),
                ..NormalizedEvent::default()
            };
            event
                .encode_length_delimited(&mut out)
                .map_err(|_| Failure { refused: false, code: "encode" })?;
        }
        Ok((out, CaptureStats::default()))
    }

    fn broken(_bytes: &[u8], _max: u64) -> DecodeOutput {
        Err(Failure { refused: true, code: "decoder_missing" })
    }

    #[test]
    fn chunks_that_are_not_the_last_get_no_answer_and_the_last_gets_the_events() {
        let mut decoder = OfflineDecoder::default();
        assert!(decoder.handle(&chunk(1, 0, &[1, 2], false), &fake).is_empty());
        assert!(decoder.handle(&chunk(1, 1, &[3], false), &fake).is_empty());
        assert_eq!(decoder.open_files(), 1);
        let results = decoder.handle(&chunk(1, 2, &[4], true), &fake);
        assert_eq!(results.len(), 1);
        let result = results.first().expect("one result");
        assert!(result.last);
        assert_eq!(result.status(), ExtStatus::Ok);
        assert_eq!(result.request_id, 1);
        assert_eq!(result.events.len(), 4);
        assert_eq!(decoder.open_files(), 0);
    }

    #[test]
    fn many_events_are_split_and_only_the_final_result_has_last() {
        let mut decoder = OfflineDecoder::default();
        let data = vec![0u8; EVENTS_PER_RESULT * 2 + 5];
        let results = decoder.handle(&chunk(2, 0, &data, true), &fake);
        assert_eq!(results.len(), 3);
        assert_eq!(results.iter().filter(|r| r.last).count(), 1);
        assert!(results.last().is_some_and(|r| r.last));
        let total: usize = results.iter().map(|r| r.events.len()).sum();
        assert_eq!(total, data.len());
        assert!(results.iter().all(|r| r.events.len() <= EVENTS_PER_RESULT));
        // The order of the events is kept.
        let seqs: Vec<u64> = results.iter().flat_map(|r| r.events.iter().map(|e| e.seq)).collect();
        assert!(seqs.windows(2).all(|w| w.first() < w.get(1)));
    }

    #[test]
    fn a_file_without_events_gets_one_empty_final_result() {
        let mut decoder = OfflineDecoder::default();
        let results = decoder.handle(&chunk(3, 0, &[], true), &fake);
        assert_eq!(results.len(), 1);
        assert!(results.first().is_some_and(|r| r.last && r.events.is_empty()));
    }

    #[test]
    fn a_chunk_out_of_order_ends_the_request() {
        let mut decoder = OfflineDecoder::default();
        let _ = decoder.handle(&chunk(4, 0, &[1], false), &fake);
        let results = decoder.handle(&chunk(4, 2, &[1], false), &fake);
        assert_eq!(results.len(), 1);
        let result = results.first().expect("one result");
        assert_eq!(result.error_code, "chunk_out_of_order");
        assert!(result.last);
        assert_eq!(decoder.open_files(), 0);
        // A chunk of a request that never started has no stream.
        let results = decoder.handle(&chunk(9, 1, &[1], false), &fake);
        assert_eq!(results.first().map(|r| r.error_code.as_str()), Some("no_stream"));
    }

    #[test]
    fn a_new_first_chunk_starts_the_file_again() {
        let mut decoder = OfflineDecoder::default();
        let _ = decoder.handle(&chunk(5, 0, &[1, 1, 1], false), &fake);
        let _ = decoder.handle(&chunk(5, 0, &[1], false), &fake);
        let results = decoder.handle(&chunk(5, 1, &[1], true), &fake);
        assert_eq!(results.first().map(|r| r.events.len()), Some(2));
    }

    #[test]
    fn formats_other_than_qmdl_and_hdlc_are_refused() {
        let mut decoder = OfflineDecoder::default();
        for format in [Format::Qmdl2 as i32, Format::Unspecified as i32, 77] {
            let mut asked = chunk(6, 0, &[1], true);
            asked.format = format;
            let results = decoder.handle(&asked, &fake);
            assert_eq!(results.first().map(|r| r.status()), Some(ExtStatus::Unsupported));
            assert_eq!(results.first().map(|r| r.error_code.as_str()), Some("format_not_supported"));
        }
        let mut hdlc = chunk(6, 0, &[1], true);
        hdlc.format = Format::Hdlc as i32;
        assert_eq!(decoder.handle(&hdlc, &fake).first().map(|r| r.status()), Some(ExtStatus::Ok));
    }

    #[test]
    fn a_packet_capture_is_refused() {
        let mut decoder = OfflineDecoder::default();
        // The PCAP magic number, little-endian.
        let pcap = [0xD4, 0xC3, 0xB2, 0xA1, 0, 0, 0, 0];
        let results = decoder.handle(&chunk(7, 0, &pcap, true), &fake);
        assert_eq!(results.first().map(|r| r.status()), Some(ExtStatus::Refused));
        assert_eq!(decoder.open_files(), 0);
    }

    #[test]
    fn too_many_open_files_are_busy_and_a_failed_decode_is_reported() {
        let mut decoder = OfflineDecoder::default();
        for id in 0..u64::try_from(MAX_OPEN_REQUESTS).expect("fits") {
            let _ = decoder.handle(&chunk(100 + id, 0, &[1], false), &fake);
        }
        let results = decoder.handle(&chunk(200, 0, &[1], false), &fake);
        assert_eq!(results.first().map(|r| r.status()), Some(ExtStatus::Busy));
        let results = decoder.handle(&chunk(100, 1, &[1], true), &broken);
        assert_eq!(results.first().map(|r| r.status()), Some(ExtStatus::Refused));
        assert_eq!(results.first().map(|r| r.error_code.as_str()), Some("decoder_missing"));
        decoder.clear();
        assert_eq!(decoder.open_files(), 0);
    }

    #[test]
    fn a_truncated_decode_says_so_in_the_final_result() {
        let mut decoder = OfflineDecoder::default();
        let cut = |bytes: &[u8], max: u64| -> DecodeOutput {
            let (out, mut stats) = fake(bytes, max)?;
            stats.truncated = true;
            Ok((out, stats))
        };
        let results = decoder.handle(&chunk(8, 0, &[1], true), &cut);
        let last = results.last().expect("a result");
        assert_eq!(last.status(), ExtStatus::Ok);
        assert_eq!(last.error_code, "truncated");
    }
}
