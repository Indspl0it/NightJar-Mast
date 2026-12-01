//! Tests that a transport, codec, decoder and normalizer fit together through the core traits
//! only, and that frames and errors keep their limits.

use std::collections::VecDeque;

use nj_core::{
    BridgeError, ClockFit, Decoder, EgressAddr, EgressEvent, EgressVerdict, F3Record, Frame,
    LogPacketRecord, MAX_FRAME_LEN, MetaGapRecord, MetaRecord, ModemClientEvent, ModemClientKind,
    Normalize, NormalizeContext, OtaMessage, OtaNetType, OtaProtocol, OtaRecord, ProtocolCodec,
    QmiIndication, Record, RecordTime, RejectProcedure, RemoteprocEvent, RemoteprocState,
    Transport, TransportFactory,
};

const DELIMITER: u8 = 0x7E;
const RECEIVED_NS: i64 = 1_000_000_000;
const MODEM_TICKS: u64 = 2_000;

/// A transport that returns queued chunks and keeps written frames. It implements only the
/// four transport methods and the name.
struct LoopbackTransport {
    open: bool,
    inbox: VecDeque<Vec<u8>>,
    outbox: Vec<Vec<u8>>,
}

impl LoopbackTransport {
    fn with_chunks(chunks: &[&[u8]]) -> Self {
        Self {
            open: false,
            inbox: chunks.iter().map(|c| c.to_vec()).collect(),
            outbox: Vec::new(),
        }
    }
}

impl Transport for LoopbackTransport {
    fn name(&self) -> &'static str {
        "loopback"
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        self.open = true;
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        if !self.open {
            return Err(BridgeError::NotOpen { name: self.name() });
        }
        let chunk = self
            .inbox
            .pop_front()
            .ok_or(BridgeError::Closed { name: self.name() })?;
        frame.clear();
        frame.extend(&chunk)?;
        frame.set_received_ns(RECEIVED_NS);
        Ok(())
    }

    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        if !self.open {
            return Err(BridgeError::NotOpen { name: self.name() });
        }
        self.outbox.push(frame.bytes().to_vec());
        Ok(())
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        self.open = false;
        Ok(())
    }
}

fn make_loopback() -> Result<Box<dyn Transport>, BridgeError> {
    Ok(Box::new(LoopbackTransport::with_chunks(&[])))
}

/// A codec that ends each frame with one delimiter byte. It drops a frame that is too long and
/// continues after the next delimiter.
#[derive(Default)]
struct DelimiterCodec {
    pending: Frame,
    discarding: bool,
    dropped: u64,
}

impl ProtocolCodec for DelimiterCodec {
    fn decode(
        &mut self,
        input: &[u8],
        received_ns: i64,
        frames: &mut Vec<Frame>,
    ) -> Result<usize, BridgeError> {
        let mut count = 0_usize;
        for &byte in input {
            if byte == DELIMITER {
                if self.discarding {
                    self.discarding = false;
                } else if !self.pending.is_empty() {
                    let mut frame = std::mem::take(&mut self.pending);
                    frame.set_received_ns(received_ns);
                    frames.push(frame);
                    count = count.saturating_add(1);
                }
            } else if !self.discarding && self.pending.extend(&[byte]).is_err() {
                self.pending.clear();
                self.discarding = true;
                self.dropped = self.dropped.saturating_add(1);
            }
        }
        Ok(count)
    }

    fn encode(&self, payload: &[u8], out: &mut Frame) -> Result<(), BridgeError> {
        out.extend(payload)?;
        out.extend(&[DELIMITER])
    }

    fn dropped_frames(&self) -> u64 {
        self.dropped
    }

    fn reset(&mut self) {
        self.pending.clear();
        self.discarding = false;
    }
}

/// A decoder that reads a 2-byte big-endian log code and keeps the rest as the payload.
struct LogCodeDecoder;

impl Decoder for LogCodeDecoder {
    fn name(&self) -> &'static str {
        "log_code"
    }

    fn decode(&mut self, frame: &Frame, out: &mut Vec<Record>) -> Result<usize, BridgeError> {
        let Some((code, rest)) = frame.bytes().split_first_chunk::<2>() else {
            return Err(BridgeError::Truncated {
                what: "log code",
                needed: 2,
                available: frame.len(),
            });
        };
        // Record structs are non-exhaustive: make one with new() and set the fields.
        let mut packet = LogPacketRecord::new(RecordTime::modem(MODEM_TICKS, frame.received_ns()));
        packet.log_code = u16::from_be_bytes(*code);
        packet.payload = rest.to_vec();
        out.push(Record::LogPacket(packet));
        Ok(1)
    }
}

#[derive(Debug, PartialEq, Eq)]
struct TestEvent {
    ts_elapsed_ns: i64,
    log_code: u16,
}

/// A normalizer that handles only log packets.
struct LogPacketNormalizer;

impl Normalize<TestEvent> for LogPacketNormalizer {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<TestEvent>,
    ) -> Result<usize, BridgeError> {
        match record {
            Record::LogPacket(packet) => {
                out.push(TestEvent {
                    ts_elapsed_ns: ctx.elapsed_ns(&packet.time),
                    log_code: packet.log_code,
                });
                Ok(1)
            }
            _ => Ok(0),
        }
    }
}

#[test]
fn transport_codec_decoder_and_normalizer_work_through_trait_objects() {
    let mut transport: Box<dyn Transport> = Box::new(LoopbackTransport::with_chunks(&[
        &[DELIMITER, 0xB0, 0xC0, 0x01],
        &[0x02, DELIMITER, 0xB1, 0x93, DELIMITER],
    ]));
    let mut codec: Box<dyn ProtocolCodec> = Box::new(DelimiterCodec::default());
    let mut decoder: Box<dyn Decoder> = Box::new(LogCodeDecoder);
    let mut normalizer: Box<dyn Normalize<TestEvent>> = Box::new(LogPacketNormalizer);

    let mut clock = ClockFit::new(1_000.0).unwrap();
    clock.add_pair(1_000, 7_000_000);
    let ctx = NormalizeContext::new(&clock);

    transport.open().unwrap();
    let mut raw = Frame::new();
    let mut frames = Vec::new();
    while transport.read(&mut raw).is_ok() {
        codec
            .decode(raw.bytes(), raw.received_ns(), &mut frames)
            .unwrap();
    }
    assert_eq!(frames.len(), 2);
    assert_eq!(frames[0].bytes(), &[0xB0, 0xC0, 0x01, 0x02]);
    assert_eq!(frames[1].bytes(), &[0xB1, 0x93]);

    let mut records = Vec::new();
    for frame in &frames {
        decoder.decode(frame, &mut records).unwrap();
    }
    assert_eq!(records.len(), 2);

    let mut events = Vec::new();
    for record in &records {
        normalizer.normalize(record, &ctx, &mut events).unwrap();
    }
    // Modem tick 2000 is 1000 ticks after the fit pair: 7 ms + 1 ms.
    assert_eq!(
        events,
        vec![
            TestEvent {
                ts_elapsed_ns: 8_000_000,
                log_code: 0xB0C0
            },
            TestEvent {
                ts_elapsed_ns: 8_000_000,
                log_code: 0xB193
            },
        ]
    );

    let mut out = Frame::new();
    codec.encode(&[0x4B, 0x12], &mut out).unwrap();
    transport.write(&out).unwrap();
    transport.close().unwrap();
    let err = transport.write(&out).unwrap_err();
    assert_eq!(err.to_string(), "transport loopback is not open");
}

#[test]
fn transport_registers_through_a_factory() {
    let factory: TransportFactory = make_loopback;
    let mut transport = factory().unwrap();
    assert_eq!(transport.name(), "loopback");
    assert!(matches!(
        transport.read(&mut Frame::new()),
        Err(BridgeError::NotOpen { name: "loopback" })
    ));
    transport.open().unwrap();
    assert!(matches!(
        transport.read(&mut Frame::new()),
        Err(BridgeError::Closed { name: "loopback" })
    ));
    // Close is safe to call more than one time.
    transport.close().unwrap();
    transport.close().unwrap();
}

#[test]
fn decoder_refuses_a_short_frame_without_panic() {
    let mut decoder = LogCodeDecoder;
    let mut records = Vec::new();
    for bytes in [&[][..], &[0xB0][..]] {
        let frame = Frame::from_bytes(bytes, 0).unwrap();
        let err = decoder.decode(&frame, &mut records).unwrap_err();
        assert!(err.is_input_error());
    }
    assert!(records.is_empty());
}

#[test]
fn codec_drops_an_oversized_frame_counts_it_and_keeps_later_frames() {
    let mut codec = DelimiterCodec::default();
    let mut frames = Vec::new();
    let mut input = vec![0x07_u8, DELIMITER];
    input.extend(vec![0x01_u8; MAX_FRAME_LEN.saturating_add(1)]);
    input.extend([DELIMITER, 0x05, DELIMITER]);

    // The bad frame does not make the call fail. The frames before and after it are returned.
    assert_eq!(codec.decode(&input, 0, &mut frames).unwrap(), 2);
    assert_eq!(frames[0].bytes(), &[0x07]);
    assert_eq!(frames[1].bytes(), &[0x05]);
    assert_eq!(codec.dropped_frames(), 1);

    // Reset keeps the count.
    codec.reset();
    assert_eq!(codec.dropped_frames(), 1);
}

#[test]
fn normalizer_ignores_records_it_does_not_handle() {
    let clock = ClockFit::new(1_000.0).unwrap();
    let ctx = NormalizeContext::new(&clock);
    let mut events = Vec::new();
    let record = Record::Meta(MetaRecord::default());
    let added = LogPacketNormalizer.normalize(&record, &ctx, &mut events);
    assert_eq!(added.unwrap(), 0);
    assert!(events.is_empty());
}

#[test]
fn context_uses_receive_time_when_the_fit_cannot_map() {
    let empty = ClockFit::new(1_000.0).unwrap();
    let ctx = NormalizeContext::new(&empty);
    let with_modem_ts = RecordTime {
        modem_ts: Some(MODEM_TICKS),
        received_ns: RECEIVED_NS,
    };
    assert_eq!(ctx.elapsed_ns(&with_modem_ts), RECEIVED_NS);

    let mut fitted = ClockFit::new(1_000.0).unwrap();
    fitted.add_pair(MODEM_TICKS, 5_000);
    let ctx = NormalizeContext::new(&fitted);
    let without_modem_ts = RecordTime {
        modem_ts: None,
        received_ns: RECEIVED_NS,
    };
    assert_eq!(ctx.elapsed_ns(&without_modem_ts), RECEIVED_NS);
    assert_eq!(ctx.elapsed_ns(&with_modem_ts), 5_000);
}

#[test]
fn frame_keeps_its_hard_limit() {
    let mut frame = Frame::from_bytes(&vec![0_u8; MAX_FRAME_LEN], 42).unwrap();
    assert_eq!(frame.len(), MAX_FRAME_LEN);
    assert_eq!(frame.received_ns(), 42);

    let err = frame.extend(&[0]).unwrap_err();
    assert!(matches!(
        err,
        BridgeError::TooLong {
            what: "frame",
            limit: MAX_FRAME_LEN,
            ..
        }
    ));
    // A refused extend keeps the frame unchanged.
    assert_eq!(frame.len(), MAX_FRAME_LEN);

    assert!(Frame::from_bytes(&vec![0_u8; MAX_FRAME_LEN.saturating_add(1)], 0).is_err());

    frame.clear();
    assert!(frame.is_empty());
    assert_eq!(frame.received_ns(), 0);
}

#[test]
fn input_errors_are_told_apart_from_system_errors() {
    let input = [
        BridgeError::TooLong {
            what: "frame",
            len: 2,
            limit: 1,
        },
        BridgeError::Truncated {
            what: "header",
            needed: 4,
            available: 1,
        },
        BridgeError::Malformed {
            what: "tlv",
            detail: "length past end",
        },
        BridgeError::Unsupported { what: "service" },
    ];
    for err in &input {
        assert!(err.is_input_error(), "{err}");
    }

    let system = [
        BridgeError::io("qrtr open", std::io::Error::other("denied")),
        BridgeError::Timeout {
            op: "qmi request",
            limit_ms: 2_000,
        },
        BridgeError::NotOpen { name: "diag" },
        BridgeError::Closed { name: "diag" },
    ];
    for err in &system {
        assert!(!err.is_input_error(), "{err}");
    }
    assert_eq!(system[1].to_string(), "qmi request timed out after 2000 ms");
}

#[test]
fn every_record_kind_reports_its_time_and_name() {
    let time = RecordTime::modem(9, 10);
    let records = [
        (Record::F3(F3Record::new(time)), "f3"),
        (Record::Meta(MetaRecord::new(time)), "meta"),
        (Record::MetaGap(MetaGapRecord::new(time)), "meta_gap"),
        (Record::LogPacket(LogPacketRecord::new(time)), "log_packet"),
        (Record::Ota(OtaRecord::new(time)), "ota"),
        (Record::Qmi(QmiIndication::new(time)), "qmi"),
        (Record::Remoteproc(RemoteprocEvent::new(time)), "remoteproc"),
        (
            Record::ModemClient(ModemClientEvent::new(time)),
            "modem_client",
        ),
        (Record::Egress(EgressEvent::new(time)), "egress"),
    ];
    for (record, kind) in &records {
        assert_eq!(record.time(), time);
        assert_eq!(record.kind(), *kind);
    }
}

#[test]
fn decoder_crates_can_fill_every_record_field() {
    let time = RecordTime::modem(1, 2);

    let mut f3 = F3Record::new(time);
    f3.sub_id = Some(1);
    f3.frame_type = 0x99;
    f3.hash = 0x1234_5678;
    f3.file = Some("nas_emm.c".to_owned());
    f3.line = Some(120);
    f3.format_id = Some(7);
    f3.arg_width = 4;
    f3.args = vec![1, 2];
    f3.stripped = false;
    f3.qdb_sha256 = Some([0xAB; 32]);
    assert_eq!(f3.qdb_sha256, Some([0xAB; 32]));

    let mut meta = MetaRecord::new(time);
    meta.sub_id = 1;
    meta.seq = 42;
    meta.len = 64;
    meta.log_code = 0xB821;
    meta.header = [0x9E; 32];
    // By default the ciphertext is not kept.
    assert_eq!(meta.ciphertext, None);

    let mut gap = MetaGapRecord::new(time);
    gap.sub_id = 1;
    gap.from = 43;
    gap.to = 45;

    let mut ota = OtaRecord::new(time);
    ota.log_code = 0xB0EC;
    ota.net_type = OtaNetType::Lte;
    ota.protocol = OtaProtocol::Nas;
    ota.message = OtaMessage::Reject {
        procedure: RejectProcedure::AreaUpdate,
        cause: 15,
    };
    assert_eq!(ota.time, time);

    let mut proc_event = RemoteprocEvent::new(time);
    proc_event.name = "mss".to_owned();
    proc_event.from = RemoteprocState::Running;
    proc_event.to = RemoteprocState::Crashed;
    proc_event.devcoredump_seen = true;

    let mut client = ModemClientEvent::new(time);
    client.exe = "/vendor/bin/example".to_owned();
    client.kind = ModemClientKind::Qrtr;

    let mut egress = EgressEvent::new(time);
    egress.proto = 6;
    egress.dst = EgressAddr::V4([192, 0, 2, 1]);
    egress.dport = 443;
    egress.verdict = EgressVerdict::Rejected;

    let mut qmi = QmiIndication::new(time);
    qmi.service = 3;
    qmi.txn = 9;
    qmi.message_id = 0x0024;

    let records = [
        Record::F3(f3),
        Record::Meta(meta),
        Record::MetaGap(gap),
        Record::Ota(ota),
        Record::Remoteproc(proc_event),
        Record::ModemClient(client),
        Record::Egress(egress),
        Record::Qmi(qmi),
    ];
    assert!(records.iter().all(|r| r.time() == time));
}

#[test]
fn context_uses_receive_time_when_the_fit_result_is_negative() {
    let mut fit = ClockFit::new(1_000.0).unwrap();
    fit.add_pair(1_000_000, 0);
    let ctx = NormalizeContext::new(&fit);
    // Tick 0 maps to -1 s, which is not a boot time.
    assert_eq!(
        ctx.elapsed_ns(&RecordTime::modem(0, RECEIVED_NS)),
        RECEIVED_NS
    );
}

#[test]
fn record_time_constructors_set_the_right_fields() {
    assert_eq!(
        RecordTime::received(5),
        RecordTime {
            modem_ts: None,
            received_ns: 5,
        }
    );
    assert_eq!(
        RecordTime::modem(3, 5),
        RecordTime {
            modem_ts: Some(3),
            received_ns: 5,
        }
    );
}

#[test]
fn frame_extend_with_no_bytes_changes_nothing() {
    let mut frame = Frame::from_bytes(&[1, 2], 7).unwrap();
    frame.extend(&[]).unwrap();
    assert_eq!(frame.bytes(), &[1, 2]);
    assert_eq!(frame.received_ns(), 7);
    assert!(Frame::from_bytes(&[], 0).unwrap().is_empty());
}
