//! Voice service (VOICE, service 9): call-state reads and indications.
//!
//! Only call states are decoded. Remote party numbers are never decoded or kept.

use nj_core::{BridgeError, QmiIndication, Transport};

use crate::catalog::{VOICE_GET_ALL_CALL_INFO, VOICE_INDICATION_REGISTER};
use crate::client::QmiClient;
use crate::error::QmiError;
use crate::response::QmiResponse;
use crate::tlv::{Tlv, TlvList};
use crate::wire::Reader;

/// Indication: the state of one or more calls changed.
pub const IND_ALL_CALL_STATUS: u16 = 0x002E;

/// The call information TLV of the all-call-status indication.
pub const IND_CALL_INFO_TLV: u8 = 0x01;
/// The call information TLV of the `GetAllCallInfo` response.
pub const RESP_CALL_INFO_TLV: u8 = 0x10;

/// The length of one call entry in the call information TLV.
const CALL_ENTRY_LEN: usize = 7;

/// Sends `GetAllCallInfo` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_all_call_info<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(VOICE_GET_ALL_CALL_INFO, &[])
}

/// Sends `IndicationRegister` with the caller's selection TLVs and waits for the response.
/// It selects the indications this client gets and changes no call state.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn indication_register<T: Transport>(
    client: &mut QmiClient<T>,
    selection: &[Tlv<'_>],
) -> Result<QmiResponse, QmiError> {
    client.request(VOICE_INDICATION_REGISTER, selection)
}

/// The state of one call.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct CallState {
    /// The call ID.
    pub call_id: u8,
    /// The call state: 1 origination, 2 incoming, 3 conversation, 4 call control in
    /// progress, 5 alerting, 6 hold, 7 waiting, 8 disconnecting, 9 end, 10 setup.
    pub state: u8,
    /// The call type: 0 voice, 2 voice over IP, 3 video, 9 emergency, 11 emergency over IP,
    /// 12 eCall, 13 emergency video.
    pub call_type: u8,
    /// The direction: 1 mobile originated, 2 mobile terminated.
    pub direction: u8,
    /// The radio mode of the call.
    pub mode: u8,
    /// True when the call is part of a conference.
    pub multiparty: bool,
}

impl CallState {
    /// True for every emergency call type.
    pub fn is_emergency(&self) -> bool {
        matches!(self.call_type, 9 | 11 | 12 | 13)
    }
}

/// Decodes a call information TLV: `u8 count`, then 7 bytes per call
/// (`id | state | type | direction | mode | multiparty | als`).
///
/// # Errors
/// [`BridgeError::Truncated`] when the count promises more calls than the value holds, and
/// [`BridgeError::Malformed`] when bytes are left after the last call.
pub fn decode_call_info(value: &[u8]) -> Result<Vec<CallState>, BridgeError> {
    let mut r = Reader::new(value, "voice call info tlv");
    let count = usize::from(r.u8()?);
    let mut calls = Vec::with_capacity(count);
    for _ in 0..count {
        let entry = r.bytes(CALL_ENTRY_LEN)?;
        let &[call_id, state, call_type, direction, mode, multiparty, _als] = entry else {
            return Err(BridgeError::Malformed {
                what: "voice call info tlv",
                detail: "bad entry length",
            });
        };
        calls.push(CallState {
            call_id,
            state,
            call_type,
            direction,
            mode,
            multiparty: multiparty != 0,
        });
    }
    if !r.is_empty() {
        return Err(BridgeError::Malformed {
            what: "voice call info tlv",
            detail: "bytes after the last call",
        });
    }
    Ok(calls)
}

/// The call states of an OK `GetAllCallInfo` response. No call gives an empty list.
///
/// # Errors
/// [`QmiError::Failed`] when the result is not OK, and a decode error when the TLV is
/// malformed.
pub fn call_states(resp: &QmiResponse) -> Result<Vec<CallState>, QmiError> {
    let ok = resp.ok()?;
    match ok.tlv(RESP_CALL_INFO_TLV) {
        Some(value) => Ok(decode_call_info(value)?),
        None => Ok(Vec::new()),
    }
}

/// The call states of an all-call-status indication.
///
/// # Errors
/// A decode error when the indication is not an all-call-status indication, its TLVs are
/// malformed, or the call information TLV is missing or malformed.
pub fn call_states_from_indication(ind: &QmiIndication) -> Result<Vec<CallState>, BridgeError> {
    if ind.message_id != IND_ALL_CALL_STATUS {
        return Err(BridgeError::Unsupported {
            what: "voice indication other than all call status",
        });
    }
    let tlvs = TlvList::parse(&ind.tlvs)?;
    let value = tlvs.get(IND_CALL_INFO_TLV).ok_or(BridgeError::Malformed {
        what: "voice all call status",
        detail: "no call info tlv",
    })?;
    decode_call_info(value)
}
