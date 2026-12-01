//! The research QMI executor: the gate and the image check in front of it, the answer mapping,
//! and the keyed port over a fake QMI transport. No test here talks to a real modem.

use std::collections::VecDeque;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use nj_core::{BridgeError, Frame, Transport};
use nj_proto::v1::WriteRequest;
use nj_proto::v1::write_request::{ExpectPrev, QmiMessage, Target};
use nj_proto::v1::write_result::Status;
use nj_qmi::{MessageKind, QmiClient, QmiMessage as WireMessage, QmiService, Tlv, encode_message};
use nj_writer::gate::load_config::LOAD_CONFIG;
use nj_writer::log::RESEARCH_ACTION_ID;
use nj_writer::research_qmi::{
    Answer, ResearchConnect, ResearchFailure, ResearchQmiExecutor, ResearchQmiPort,
};

use crate::mcfg::{self, Item};
use crate::support::{TestResult, ctx, profile, research_ctx};

/// The TLV area of a success result: result 0, error 0.
const OK_AREA: [u8; 7] = [0x02, 4, 0, 0, 0, 0, 0];

/// The area of `SetOperatingMode` to online.
const ONLINE_AREA: [u8; 4] = [0x01, 1, 0, 0x00];

fn research_qmi(service: QmiService, msg_id: u16, area: Vec<u8>) -> WriteRequest {
    WriteRequest {
        txn_id: 7,
        action_id: RESEARCH_ACTION_ID.to_owned(),
        target: Some(Target::QmiMsg(QmiMessage {
            service: Some(service.id()),
            msg_id: Some(u32::from(msg_id)),
        })),
        bytes: area,
        unlink: false,
        expect_prev: Some(ExpectPrev::Any(true)),
        request_id: 42,
    }
}

fn set_operating_mode() -> WriteRequest {
    research_qmi(QmiService::Dms, 0x002E, ONLINE_AREA.to_vec())
}

fn load(area: Vec<u8>) -> WriteRequest {
    research_qmi(QmiService::Pdc, LOAD_CONFIG, area)
}

// ---------------------------------------------------------------------------------------------
// The executor over a fake port.
// ---------------------------------------------------------------------------------------------

type Sent = (QmiService, u16, Vec<u8>);

#[derive(Default)]
struct FakePort {
    replies: VecDeque<Result<Answer, ResearchFailure>>,
    sent: Vec<Sent>,
}

impl ResearchQmiPort for FakePort {
    fn send(
        &mut self,
        service: QmiService,
        msg_id: u16,
        area: &[u8],
    ) -> Result<Answer, ResearchFailure> {
        self.sent.push((service, msg_id, area.to_vec()));
        self.replies.pop_front().unwrap_or(Ok(Answer {
            ok: true,
            tlvs: OK_AREA.to_vec(),
        }))
    }
}

type FakeExecutor = ResearchQmiExecutor<FakePort>;

fn executor() -> FakeExecutor {
    ResearchQmiExecutor::new(FakePort::default())
}

fn executor_with(replies: Vec<Result<Answer, ResearchFailure>>) -> FakeExecutor {
    ResearchQmiExecutor::new(FakePort {
        replies: replies.into(),
        sent: Vec::new(),
    })
}

fn sent(executor: &FakeExecutor) -> usize {
    executor.port().sent.len()
}

#[test]
fn an_answered_success_is_written_with_the_response_tlvs() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::Written);
    assert_eq!(result.readback, OK_AREA.to_vec());
    assert!(!result.readback_absent);
    assert!(result.old_value_not_saved);
    assert_eq!(result.txn_id, 7);
    assert_eq!(result.request_id, 42);
    assert_eq!(
        executor.port().sent,
        vec![(QmiService::Dms, 0x002E, ONLINE_AREA.to_vec())]
    );
    Ok(())
}

#[test]
fn a_qmi_error_answer_is_an_io_error_with_the_response_tlvs() -> TestResult {
    let active = profile()?;
    let failure = vec![0x02, 4, 0, 1, 0, 0x47, 0];
    let mut executor = executor_with(vec![Ok(Answer {
        ok: false,
        tlvs: failure.clone(),
    })]);
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::IoError);
    assert_eq!(result.readback, failure);
    assert!(result.old_value_not_saved);
    Ok(())
}

#[test]
fn no_answer_is_an_io_error_with_no_readback() -> TestResult {
    let active = profile()?;
    for why in [
        "the modem did not answer in time",
        "the modem service is not available",
    ] {
        let mut executor = executor_with(vec![Err(ResearchFailure(why))]);
        let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
        assert_eq!(result.status(), Status::IoError, "{why}");
        assert!(result.readback.is_empty(), "{why}");
        assert!(result.old_value_not_saved, "{why}");
        assert_eq!(sent(&executor), 1, "{why}");
    }
    Ok(())
}

#[test]
fn the_gate_refuses_before_anything_is_sent() -> TestResult {
    let active = profile()?;
    let mut executor = executor();

    // Research mode is off.
    let off = executor.execute(&set_operating_mode(), &ctx(&active));
    assert_eq!(off.status(), Status::RefusedAllowlist);

    // A message that is not on the research table.
    let read = research_qmi(QmiService::Nas, 0x0034, Vec::new());
    assert_eq!(
        executor.execute(&read, &research_ctx(&active)).status(),
        Status::RefusedAllowlist
    );

    // A device management message that the bridge does not know: possible IMEI write.
    let unknown = research_qmi(QmiService::Dms, 0x0001, Vec::new());
    assert_eq!(
        executor.execute(&unknown, &research_ctx(&active)).status(),
        Status::RefusedNeverTouch
    );

    // A TLV area that is not whole TLVs.
    let broken = research_qmi(QmiService::Dms, 0x002E, vec![0x01, 9, 0, 0]);
    assert_eq!(
        executor.execute(&broken, &research_ctx(&active)).status(),
        Status::RefusedAllowlist
    );

    // No transaction.
    let no_txn = WriteRequest {
        txn_id: 0,
        ..set_operating_mode()
    };
    assert_eq!(
        executor.execute(&no_txn, &research_ctx(&active)).status(),
        Status::RefusedNoTxn
    );
    assert_eq!(sent(&executor), 0);
    Ok(())
}

#[test]
fn a_feature_request_never_takes_the_research_way() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    // A valid feature write that the gate approves: NAS SetSysSelPref, LTE and NR, permanent.
    let feature = WriteRequest {
        action_id: String::from("block_2g"),
        ..research_qmi(
            QmiService::Nas,
            0x0033,
            vec![0x11, 2, 0, 0x50, 0x00, 0x17, 1, 0, 0x01],
        )
    };
    let result = executor.execute(&feature, &research_ctx(&active));
    assert_eq!(result.status(), Status::RefusedAllowlist);
    assert_eq!(sent(&executor), 0);
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// PDC LoadConfig: the image check and the chunk buffer.
// ---------------------------------------------------------------------------------------------

/// Cuts `image` into chunks of at most `size` bytes and builds one request for each.
fn chunk_requests(image: &[u8], size: usize) -> Vec<WriteRequest> {
    image
        .chunks(size)
        .map(|chunk| load(mcfg::load_request(1, b"cfg-test", image.len(), chunk)))
        .collect()
}

fn imei_image() -> Vec<u8> {
    mcfg::image(&[
        Item::File("/nv/item_files/modem/test/flag", &[1]),
        Item::Nv(550, &[0; 9]),
    ])
}

#[test]
fn a_clean_image_in_one_chunk_is_sent() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let request = load(mcfg::whole_request(&mcfg::clean_image()));
    let result = executor.execute(&request, &research_ctx(&active));
    assert_eq!(result.status(), Status::Written);
    assert_eq!(sent(&executor), 1);
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn an_imei_image_in_one_chunk_is_never_sent() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let request = load(mcfg::whole_request(&imei_image()));
    let result = executor.execute(&request, &research_ctx(&active));
    assert_eq!(result.status(), Status::RefusedNeverTouch);
    assert_eq!(sent(&executor), 0);
    Ok(())
}

#[test]
fn a_clean_image_in_several_chunks_is_sent_in_full() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let image = mcfg::clean_image();
    let requests = chunk_requests(&image, 64);
    assert!(
        requests.len() >= 3,
        "the test image must need several chunks"
    );
    for (index, request) in requests.iter().enumerate() {
        let result = executor.execute(request, &research_ctx(&active));
        assert_eq!(result.status(), Status::Written, "chunk {index}");
    }
    assert_eq!(sent(&executor), requests.len());
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn the_last_chunk_of_an_imei_image_is_refused_and_the_load_ends() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let requests = chunk_requests(&imei_image(), 64);
    let last = requests.len().saturating_sub(1);
    assert!(last >= 2, "the test image must need several chunks");
    for (index, request) in requests.iter().enumerate() {
        let result = executor.execute(request, &research_ctx(&active));
        if index < last {
            assert_eq!(result.status(), Status::Written, "chunk {index}");
        } else {
            assert_eq!(result.status(), Status::RefusedNeverTouch, "the last chunk");
        }
    }
    assert_eq!(sent(&executor), last);
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn a_chunk_without_the_start_of_its_image_is_refused() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let image = mcfg::clean_image();
    let requests = chunk_requests(&image, 64);
    let second = requests.get(1).ok_or("no second chunk")?;
    let result = executor.execute(second, &research_ctx(&active));
    assert_eq!(result.status(), Status::RefusedAllowlist);
    assert_eq!(sent(&executor), 0);
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn chunks_that_run_past_the_total_size_end_the_load() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let image = mcfg::clean_image();
    let requests = chunk_requests(&image, 64);
    let first = requests.first().ok_or("no first chunk")?;
    assert_eq!(
        executor.execute(first, &research_ctx(&active)).status(),
        Status::Written
    );
    assert_eq!(executor.open_loads(), 1);
    // The same first chunk again and again: the load soon holds more bytes than the total size.
    let mut refused = false;
    for _ in 0..requests.len() {
        let result = executor.execute(first, &research_ctx(&active));
        if result.status() == Status::RefusedAllowlist {
            refused = true;
            break;
        }
    }
    assert!(refused, "an overlong load must be refused");
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn a_changed_total_size_ends_the_load() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let image = mcfg::clean_image();
    let head = image.get(..64).ok_or("short image")?;
    let tail = image.get(64..128).ok_or("short image")?;
    let first = load(mcfg::load_request(1, b"cfg-test", image.len(), head));
    let other = load(mcfg::load_request(
        1,
        b"cfg-test",
        image.len().saturating_add(1),
        tail,
    ));
    assert_eq!(
        executor.execute(&first, &research_ctx(&active)).status(),
        Status::Written
    );
    assert_eq!(
        executor.execute(&other, &research_ctx(&active)).status(),
        Status::RefusedAllowlist
    );
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn a_chunk_the_modem_did_not_accept_ends_the_load() -> TestResult {
    let active = profile()?;
    let image = mcfg::clean_image();
    let mut executor = executor_with(vec![Ok(Answer {
        ok: false,
        tlvs: vec![0x02, 4, 0, 1, 0, 0x01, 0],
    })]);
    let requests = chunk_requests(&image, 64);
    let first = requests.first().ok_or("no first chunk")?;
    let result = executor.execute(first, &research_ctx(&active));
    assert_eq!(result.status(), Status::IoError);
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn leaving_research_mode_ends_a_load_in_part() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let image = mcfg::clean_image();
    let requests = chunk_requests(&image, 64);
    let first = requests.first().ok_or("no first chunk")?;
    assert_eq!(
        executor.execute(first, &research_ctx(&active)).status(),
        Status::Written
    );
    assert_eq!(executor.open_loads(), 1);
    let off = executor.execute(first, &ctx(&active));
    assert_eq!(off.status(), Status::RefusedAllowlist);
    assert_eq!(executor.open_loads(), 0);
    Ok(())
}

#[test]
fn only_a_small_number_of_loads_stay_open() -> TestResult {
    let active = profile()?;
    let mut executor = executor();
    let image = mcfg::clean_image();
    let head = image.get(..64).ok_or("short image")?;
    for index in 0..6_u8 {
        let id = [b'c', index];
        let request = load(mcfg::load_request(1, &id, image.len(), head));
        let result = executor.execute(&request, &research_ctx(&active));
        assert_eq!(result.status(), Status::Written);
    }
    assert!(executor.open_loads() <= 2, "{}", executor.open_loads());
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// The keyed port over a fake QMI transport.
// ---------------------------------------------------------------------------------------------

#[derive(Clone, Copy, Debug)]
enum Modem {
    /// Answers with a success result and one more TLV.
    Success,
    /// Answers with a failure result: this QMI error code.
    Error(u16),
    /// Never answers.
    Silent,
    /// The service leaves at the first read.
    Closed,
}

#[derive(Default)]
struct ModemLog {
    requests: Vec<(u16, Vec<u8>)>,
    opens: usize,
    closes: usize,
}

fn held(log: &Mutex<ModemLog>) -> MutexGuard<'_, ModemLog> {
    log.lock().unwrap_or_else(PoisonError::into_inner)
}

struct FakeModem {
    behaviour: Modem,
    log: Arc<Mutex<ModemLog>>,
    replies: VecDeque<Vec<u8>>,
    open: bool,
}

impl Transport for FakeModem {
    fn name(&self) -> &'static str {
        "fake modem"
    }

    fn open(&mut self) -> Result<(), BridgeError> {
        let mut log = held(&self.log);
        log.opens = log.opens.saturating_add(1);
        self.open = true;
        Ok(())
    }

    fn read(&mut self, frame: &mut Frame) -> Result<(), BridgeError> {
        frame.clear();
        if matches!(self.behaviour, Modem::Closed) {
            return Err(BridgeError::Closed { name: "fake modem" });
        }
        match self.replies.pop_front() {
            Some(bytes) => {
                frame.extend(&bytes)?;
                frame.set_received_ns(1);
                Ok(())
            }
            None => Err(BridgeError::Timeout {
                op: "fake read",
                limit_ms: 0,
            }),
        }
    }

    fn write(&mut self, frame: &Frame) -> Result<(), BridgeError> {
        if !self.open {
            return Err(BridgeError::NotOpen { name: "fake modem" });
        }
        let message = WireMessage::decode(frame.bytes())?;
        held(&self.log)
            .requests
            .push((message.msg_id, message.tlvs.to_vec()));
        let result = match self.behaviour {
            Modem::Success => Some([0_u8, 0, 0, 0]),
            Modem::Error(code) => {
                let [lo, hi] = code.to_le_bytes();
                Some([1, 0, lo, hi])
            }
            Modem::Silent | Modem::Closed => None,
        };
        if let Some(result) = result {
            let more = [Tlv::new(0x02, &result), Tlv::new(0x10, b"ok")];
            let reply = encode_message(MessageKind::Response, message.txn, message.msg_id, &more)?;
            self.replies.push_back(reply.bytes().to_vec());
        }
        Ok(())
    }

    fn close(&mut self) -> Result<(), BridgeError> {
        let mut log = held(&self.log);
        log.closes = log.closes.saturating_add(1);
        self.open = false;
        Ok(())
    }
}

type Keyed = ResearchQmiExecutor<nj_writer::research_qmi::KeyedResearchQmi<FakeModem>>;

/// An executor over the keyed port. Each send makes a client of the service that `serve` names
/// (the service that the message asks for, unless a test says another one) with a short limit.
fn keyed(
    behaviour: Modem,
    serve: Option<QmiService>,
) -> Result<(Keyed, Arc<Mutex<ModemLog>>), String> {
    let log = Arc::new(Mutex::new(ModemLog::default()));
    let shared = Arc::clone(&log);
    let connect: ResearchConnect<FakeModem> = Box::new(move |wanted: QmiService| {
        let transport = FakeModem {
            behaviour,
            log: Arc::clone(&shared),
            replies: VecDeque::new(),
            open: false,
        };
        QmiClient::new(serve.unwrap_or(wanted), transport)
            .map(|client| client.with_timeout(Duration::from_millis(40)))
            .map_err(|_| ResearchFailure("the fake client did not open"))
    });
    let executor = ResearchQmiExecutor::with_connect(connect)
        .ok_or_else(|| String::from("the writer key is not available in this test process"))?;
    Ok((executor, log))
}

#[test]
fn the_keyed_port_sends_one_message_and_returns_the_response_tlvs() -> TestResult {
    let active = profile()?;
    let (mut executor, log) = keyed(Modem::Success, None)?;
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::Written);
    // The result TLV, then the extra TLV, in wire order.
    assert_eq!(
        result.readback,
        vec![0x02, 4, 0, 0, 0, 0, 0, 0x10, 2, 0, b'o', b'k']
    );
    assert!(result.old_value_not_saved);
    let log = held(&log);
    assert_eq!(log.requests, vec![(0x002E, ONLINE_AREA.to_vec())]);
    assert_eq!((log.opens, log.closes), (1, 1));
    Ok(())
}

#[test]
fn the_keyed_port_returns_a_qmi_error_with_its_code() -> TestResult {
    let active = profile()?;
    let (mut executor, _log) = keyed(Modem::Error(0x0047), None)?;
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::IoError);
    assert_eq!(
        result.readback,
        vec![0x02, 4, 0, 1, 0, 0x47, 0, 0x10, 2, 0, b'o', b'k']
    );
    Ok(())
}

#[test]
fn the_keyed_port_gives_up_at_the_time_limit() -> TestResult {
    let active = profile()?;
    let (mut executor, log) = keyed(Modem::Silent, None)?;
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::IoError);
    assert!(result.readback.is_empty());
    assert!(result.old_value_not_saved);
    assert_eq!(
        held(&log).closes,
        1,
        "the client is closed after a time-out"
    );
    Ok(())
}

#[test]
fn the_keyed_port_reports_a_closed_transport() -> TestResult {
    let active = profile()?;
    let (mut executor, log) = keyed(Modem::Closed, None)?;
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::IoError);
    assert!(result.readback.is_empty());
    // The client closed itself when the service left, and the port closes it again.
    assert!(held(&log).closes >= 1);
    Ok(())
}

#[test]
fn the_keyed_port_does_not_send_to_a_client_of_another_service() -> TestResult {
    let active = profile()?;
    // The connect function hands over a NAS client for a DMS message.
    let (mut executor, log) = keyed(Modem::Success, Some(QmiService::Nas))?;
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::IoError);
    assert!(
        held(&log).requests.is_empty(),
        "nothing may reach the modem"
    );
    assert_eq!(held(&log).closes, 1);
    Ok(())
}

#[test]
fn every_send_uses_a_new_client() -> TestResult {
    let active = profile()?;
    let (mut executor, log) = keyed(Modem::Success, None)?;
    for _ in 0..3 {
        let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
        assert_eq!(result.status(), Status::Written);
    }
    let log = held(&log);
    assert_eq!((log.opens, log.closes), (3, 3));
    assert_eq!(log.requests.len(), 3);
    Ok(())
}

#[test]
fn a_failed_connect_is_an_io_error() -> TestResult {
    let active = profile()?;
    let connect: ResearchConnect<FakeModem> =
        Box::new(|_| Err(ResearchFailure("no service on the modem node")));
    let mut executor = ResearchQmiExecutor::with_connect(connect)
        .ok_or("the writer key is not available in this test process")?;
    let result = executor.execute(&set_operating_mode(), &research_ctx(&active));
    assert_eq!(result.status(), Status::IoError);
    assert!(result.readback.is_empty());
    Ok(())
}
