//! Responses and the result TLV.

use nj_core::BridgeError;

use crate::error::QmiError;
use crate::service::QmiService;
use crate::tlv::{RESULT_TLV, TlvList};
use crate::wire::Reader;

/// QMI error `MALFORMED_MSG`: the service could not parse the request. The request that the
/// bridge built is wrong. The firmware did not refuse anything.
pub const QMI_ERR_MALFORMED_MSG: u16 = 0x0001;
/// QMI error `INVALID_QMI_CMD`: the service has no such message.
pub const QMI_ERR_INVALID_QMI_CMD: u16 = 0x0047;
/// QMI error `NOT_SUPPORTED`: the service knows the message and does not offer it.
pub const QMI_ERR_NOT_SUPPORTED: u16 = 0x005E;

/// What a failed QMI result says about the request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum FailureKind {
    /// The firmware does not offer this message (`INVALID_QMI_CMD` or `NOT_SUPPORTED`). Only this
    /// kind may be stored as "the firmware refuses this request".
    FirmwareRefuses,
    /// The service could not parse the request (`MALFORMED_MSG`). This is a bug in the bridge. It
    /// is logged as an error and never stored as a refusal.
    BridgeBug,
    /// Any other error code. It says nothing about support for the message.
    Other,
}

/// Sorts a QMI error code from a failed result.
pub fn classify_failure(error: u16) -> FailureKind {
    match error {
        QMI_ERR_INVALID_QMI_CMD | QMI_ERR_NOT_SUPPORTED => FailureKind::FirmwareRefuses,
        QMI_ERR_MALFORMED_MSG => FailureKind::BridgeBug,
        _ => FailureKind::Other,
    }
}

/// The result TLV `0x02`: `u16 result | u16 error`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QmiResult {
    /// `result = 0`.
    Ok,
    /// Any other result. `error` is the QMI error code.
    Failed {
        /// The QMI error code.
        error: u16,
    },
}

impl QmiResult {
    /// Parses the result TLV of a response.
    ///
    /// # Errors
    /// [`BridgeError::Malformed`] when the TLV is missing or its value is not exactly 4 bytes.
    pub fn from_tlvs(tlvs: &TlvList) -> Result<Self, BridgeError> {
        let value = tlvs.get(RESULT_TLV).ok_or(BridgeError::Malformed {
            what: "qmi response",
            detail: "no result tlv",
        })?;
        if value.len() != 4 {
            return Err(BridgeError::Malformed {
                what: "qmi result tlv",
                detail: "length is not 4",
            });
        }
        let mut r = Reader::new(value, "qmi result tlv");
        let result = r.u16_le()?;
        let error = r.u16_le()?;
        Ok(if result == 0 {
            Self::Ok
        } else {
            Self::Failed { error }
        })
    }

    /// True for [`QmiResult::Ok`].
    pub fn is_ok(self) -> bool {
        self == Self::Ok
    }
}

/// One response that matched an outstanding request by transaction and message ID.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QmiResponse {
    /// The service that answered.
    pub service: QmiService,
    /// The transaction ID.
    pub txn: u16,
    /// The message ID.
    pub msg_id: u16,
    /// The result TLV.
    pub result: QmiResult,
    /// Every TLV of the response, the result TLV included.
    pub tlvs: TlvList,
    /// The `CLOCK_BOOTTIME` time in nanoseconds when the bridge received the response.
    pub received_ns: i64,
}

impl QmiResponse {
    /// The value of TLV `ty`.
    pub fn tlv(&self, ty: u8) -> Option<&[u8]> {
        self.tlvs.get(ty)
    }

    /// True when the result is OK.
    pub fn is_ok(&self) -> bool {
        self.result.is_ok()
    }

    /// The response itself when the result is OK.
    ///
    /// # Errors
    /// [`QmiError::Failed`] with the QMI error code when the result is not OK.
    pub fn ok(&self) -> Result<&Self, QmiError> {
        match self.result {
            QmiResult::Ok => Ok(self),
            QmiResult::Failed { error } => Err(QmiError::Failed {
                service: self.service.id(),
                msg_id: self.msg_id,
                error,
            }),
        }
    }

    /// The value of a TLV that an OK response must carry.
    ///
    /// # Errors
    /// [`QmiError::Failed`] when the result is not OK, and [`BridgeError::Malformed`] when the
    /// TLV is missing.
    pub fn required_tlv(&self, ty: u8) -> Result<&[u8], QmiError> {
        self.ok()?
            .tlv(ty)
            .ok_or(QmiError::Transport(BridgeError::Malformed {
                what: "qmi response",
                detail: "required tlv is missing",
            }))
    }
}
