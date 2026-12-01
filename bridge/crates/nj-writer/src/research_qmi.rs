//! The research QMI executor: sends one QMI message that the user chose in the research console.
//!
//! A research QMI write is a `WriteRequest` with the action ID [`crate::log::RESEARCH_ACTION_ID`]
//! and a QMI target. It is not a NightJar feature. It has no prior value, no mutation log entry,
//! no revert, no read-back check and no place in Restore everything. The modem answer is the
//! result. A research write changes the modem, and the user knows it.
//!
//! [`ResearchQmiExecutor::execute`] runs the gate itself ([`crate::gate::check`]): research mode
//! must be on, the message must be on [`crate::gate::qmi::RESEARCH_QMI`], the TLV area must be
//! whole TLVs, and the IMEI ban applies. For the PDC `LoadConfig` message the executor also keeps
//! the chunks of an image that comes in several requests ([`LoadBuffer`]) and sends the last chunk
//! only when the whole image passes the IMEI check. Then it sends the message:
//!
//! - The modem answered with a success result: `WRITTEN`. `readback` holds the response TLVs (the
//!   result TLV included), encoded like the request TLVs.
//! - The modem answered with a failure result: `IO_ERROR`. `readback` holds the response TLVs, so
//!   the console can decode the error code.
//! - No answer (no service on the modem node, a closed transport, a time-out): `IO_ERROR` with an
//!   empty `readback`.
//!
//! `old_value_not_saved` is true in every answer that follows a send: there is no old value.
//!
//! Each send opens a new QMI client of the target service, with the request time limit
//! ([`SEND_TIMEOUT`]), and closes it at the end. A modem restart between two sends therefore
//! leaves no stale client. The one writer key of the process ([`crate::system::writer_key`]) stays
//! inside [`KeyedResearchQmi`]. No other code can build one, so a research send is possible only
//! through [`ResearchQmiExecutor::execute`] with the gate first.

use std::time::Duration;

use nj_core::Transport;
use nj_proto::v1::write_request::Target;
use nj_proto::v1::write_result::Status;
use nj_proto::v1::{WriteRequest, WriteResult};
use nj_qmi::{
    MutatingMsg, QmiClient, QmiError, QmiResponse, QmiService, Tlv, WriterKey, encode_tlvs,
    strict_tlvs,
};

use crate::efs2::result;
use crate::gate::load_config::{self, Chunk, ImageRefusal, LoadBuffer};
use crate::gate::qmi::research_message;
use crate::gate::{self, GateContext, MutationKind};
use crate::log::RESEARCH_ACTION_ID;

/// The time limit of one research QMI request. The research console uses the same limit.
pub const SEND_TIMEOUT: Duration = Duration::from_secs(5);

/// Why a research send got no answer from the modem. A fixed text without modem data.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ResearchFailure(pub &'static str);

/// What the modem answered.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Answer {
    /// True when the result TLV of the response says success.
    pub ok: bool,
    /// The response TLVs, the result TLV included, encoded like the request TLVs.
    pub tlvs: Vec<u8>,
}

/// The modem side of the executor: it sends one message and returns the answer.
pub trait ResearchQmiPort: Send {
    /// Sends the message `msg_id` of `service` with the TLV area `area` and waits for the answer.
    ///
    /// # Errors
    /// A [`ResearchFailure`] when no answer came.
    fn send(
        &mut self,
        service: QmiService,
        msg_id: u16,
        area: &[u8],
    ) -> Result<Answer, ResearchFailure>;
}

/// Makes a new client of one service, for each send.
pub type ResearchConnect<T> =
    Box<dyn FnMut(QmiService) -> Result<QmiClient<T>, ResearchFailure> + Send>;

/// A research QMI port that holds the writer key. Only
/// [`ResearchQmiExecutor::with_connect`] makes one.
pub struct KeyedResearchQmi<T: Transport> {
    connect: ResearchConnect<T>,
    key: &'static WriterKey,
}

impl<T: Transport> ResearchQmiPort for KeyedResearchQmi<T> {
    fn send(
        &mut self,
        service: QmiService,
        msg_id: u16,
        area: &[u8],
    ) -> Result<Answer, ResearchFailure> {
        let owned = strict_tlvs(area).ok_or(ResearchFailure("the TLV area is malformed"))?;
        let tlvs: Vec<Tlv<'_>> = owned
            .iter()
            .map(|(ty, value)| Tlv::new(*ty, value))
            .collect();
        let mut client = (self.connect)(service)?;
        let outcome = exchange(&mut client, self.key, service, msg_id, &tlvs);
        client.close();
        let response = outcome.map_err(|err| ResearchFailure(failure_text(&err)))?;
        let list: Vec<Tlv<'_>> = response
            .tlvs
            .iter()
            .map(|(ty, value)| Tlv::new(ty, value))
            .collect();
        let tlvs = encode_tlvs(&list).map_err(|_| ResearchFailure("the answer is too long"))?;
        Ok(Answer {
            ok: response.is_ok(),
            tlvs,
        })
    }
}

/// Sends one mutating message and waits for its response.
fn exchange<T: Transport>(
    client: &mut QmiClient<T>,
    key: &WriterKey,
    service: QmiService,
    msg_id: u16,
    tlvs: &[Tlv<'_>],
) -> Result<QmiResponse, QmiError> {
    let msg = MutatingMsg::new(key, service, msg_id);
    let txn = client.send_mutating(key, msg, tlvs)?;
    client.wait(txn)
}

/// A fixed text for a QMI client error. It holds no modem data.
fn failure_text(err: &QmiError) -> &'static str {
    match err {
        QmiError::Timeout { .. } => "the modem did not answer in time",
        QmiError::Closed { .. } | QmiError::NoServer { .. } => "the modem service is not available",
        QmiError::Refused { .. } => "the QMI client refused the message",
        QmiError::Busy { .. } => "the QMI service has too many requests open",
        QmiError::Transport(_) => "the QMI transport failed",
        _ => "the QMI request failed",
    }
}

/// Sends the research QMI writes of the user. See the module comment.
pub struct ResearchQmiExecutor<P: ResearchQmiPort> {
    port: P,
    loads: LoadBuffer,
}

impl<T: Transport> ResearchQmiExecutor<KeyedResearchQmi<T>> {
    /// An executor that makes its QMI clients with `connect`. It takes the shared writer key of
    /// the process; `None` when the key is not available, which leaves every research QMI write
    /// refused.
    pub fn with_connect(connect: ResearchConnect<T>) -> Option<Self> {
        let key = crate::system::writer_key()?;
        Some(Self::new(KeyedResearchQmi { connect, key }))
    }
}

impl<P: ResearchQmiPort> ResearchQmiExecutor<P> {
    /// An executor over any [`ResearchQmiPort`]. Only a [`KeyedResearchQmi`] can change the
    /// modem, and only [`ResearchQmiExecutor::with_connect`] makes one, so this is for tests with
    /// a fake modem.
    pub fn new(port: P) -> Self {
        Self {
            port,
            loads: LoadBuffer::new(),
        }
    }

    /// The port, read-only. A shared reference cannot send a request.
    pub fn port(&self) -> &P {
        &self.port
    }

    /// The number of image loads that wait for more chunks.
    pub fn open_loads(&self) -> usize {
        self.loads.open_loads()
    }

    /// Runs one research QMI write: the gate, the image check of a `LoadConfig`, then the send.
    pub fn execute(&mut self, request: &WriteRequest, ctx: &GateContext<'_>) -> WriteResult {
        if !ctx.research_on {
            // Research mode ended: an image that came in part starts again from its first chunk.
            self.loads.clear();
        }
        let approved = match gate::check(request, ctx) {
            Ok(approved) => approved,
            Err(refusal) => {
                log::info!("research qmi write refused: {}", refusal.reason);
                return result(request, refusal.status, None);
            }
        };
        if approved.kind != MutationKind::Qmi || request.action_id != RESEARCH_ACTION_ID {
            return result(request, Status::RefusedAllowlist, None);
        }
        let Some((service, msg_id, name)) = qmi_message(request) else {
            return result(request, Status::RefusedAllowlist, None);
        };
        let chunk = match self.check_load(service, msg_id, &request.bytes) {
            Ok(chunk) => chunk,
            Err(refusal) => return refuse_image(request, refusal),
        };
        log::info!("research qmi write: {} {name}", service.name());
        match self.port.send(service, msg_id, &request.bytes) {
            Ok(answer) => {
                if !answer.ok {
                    self.forget(chunk.as_ref());
                }
                answered(request, answer)
            }
            Err(failure) => {
                log::warn!("research qmi write: no answer: {}", failure.0);
                self.forget(chunk.as_ref());
                unsaved(result(request, Status::IoError, None))
            }
        }
    }

    /// The `LoadConfig` guard: `None` for every other message, the decoded chunk after the buffer
    /// accepted it.
    fn check_load(
        &mut self,
        service: QmiService,
        msg_id: u16,
        area: &[u8],
    ) -> Result<Option<Chunk>, ImageRefusal> {
        if service != QmiService::Pdc || msg_id != load_config::LOAD_CONFIG {
            return Ok(None);
        }
        let chunk = load_config::decode_chunk(area)?;
        self.loads.accept(&chunk)?;
        Ok(Some(chunk))
    }

    fn forget(&mut self, chunk: Option<&Chunk>) {
        if let Some(chunk) = chunk {
            self.loads.forget(chunk);
        }
    }
}

/// The service, message ID and name of the research target of `request`.
fn qmi_message(request: &WriteRequest) -> Option<(QmiService, u16, &'static str)> {
    let Some(Target::QmiMsg(msg)) = &request.target else {
        return None;
    };
    let (service, msg_id) = (msg.service?, msg.msg_id?);
    research_message(service, msg_id)
}

fn refuse_image(request: &WriteRequest, refusal: ImageRefusal) -> WriteResult {
    match refusal {
        ImageRefusal::Banned(ban) => {
            log::info!(
                "research qmi write refused: the image is banned: {}",
                ban.name()
            );
            result(request, Status::RefusedNeverTouch, None)
        }
        ImageRefusal::CannotCheck(why) => {
            log::info!("research qmi write refused: {why}");
            result(request, Status::RefusedAllowlist, None)
        }
    }
}

fn answered(request: &WriteRequest, answer: Answer) -> WriteResult {
    let status = if answer.ok {
        Status::Written
    } else {
        Status::IoError
    };
    let mut out = result(request, status, None);
    out.readback = answer.tlvs;
    unsaved(out)
}

fn unsaved(mut answer: WriteResult) -> WriteResult {
    answer.old_value_not_saved = true;
    answer
}
