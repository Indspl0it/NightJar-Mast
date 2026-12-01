//! Device management service (DMS, service 2): read requests and decoders.

use nj_core::{BridgeError, Transport};

use crate::catalog::{
    DMS_GET_MANUFACTURER, DMS_GET_MODEL, DMS_GET_OPERATING_MODE, DMS_GET_REVISION,
};
use crate::client::QmiClient;
use crate::error::QmiError;
use crate::response::QmiResponse;

/// The TLV that carries the answer of `GetModel`, `GetRevision`, `GetManufacturer` and
/// `GetOperatingMode`.
pub const VALUE_TLV: u8 = 0x01;

/// Sends `GetModel` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_model<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(DMS_GET_MODEL, &[])
}

/// Sends `GetRevision` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_revision<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(DMS_GET_REVISION, &[])
}

/// Sends `GetManufacturer` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_manufacturer<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(DMS_GET_MANUFACTURER, &[])
}

/// Sends `GetOperatingMode` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_operating_mode<T: Transport>(
    client: &mut QmiClient<T>,
) -> Result<QmiResponse, QmiError> {
    client.request(DMS_GET_OPERATING_MODE, &[])
}

/// The text in TLV `0x01` of an OK response (model, revision or manufacturer).
///
/// Trailing NUL bytes are removed. The text must be printable ASCII.
///
/// # Errors
/// [`QmiError::Failed`] when the result is not OK. [`BridgeError::Malformed`] when the TLV is
/// missing or is not printable ASCII.
pub fn text_value(resp: &QmiResponse) -> Result<String, QmiError> {
    let value = resp.required_tlv(VALUE_TLV)?;
    printable_ascii(value).ok_or(QmiError::Transport(BridgeError::Malformed {
        what: "dms text tlv",
        detail: "not printable ascii",
    }))
}

/// The operating mode byte in TLV `0x01` of an OK `GetOperatingMode` response, for example 0
/// for online and 1 for low power.
///
/// # Errors
/// [`QmiError::Failed`] when the result is not OK. [`BridgeError::Malformed`] when the TLV is
/// missing or empty.
pub fn operating_mode(resp: &QmiResponse) -> Result<u8, QmiError> {
    let value = resp.required_tlv(VALUE_TLV)?;
    value
        .first()
        .copied()
        .ok_or(QmiError::Transport(BridgeError::Malformed {
            what: "dms operating mode tlv",
            detail: "empty",
        }))
}

/// The bytes as text when they are printable ASCII after trailing NULs are removed.
pub(crate) fn printable_ascii(bytes: &[u8]) -> Option<String> {
    let end = bytes
        .iter()
        .rposition(|b| *b != 0)
        .map_or(0, |p| p.saturating_add(1));
    let trimmed = bytes.get(..end)?;
    if trimmed.iter().all(|b| (0x20..0x7F).contains(b)) {
        Some(trimmed.iter().map(|b| char::from(*b)).collect())
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn printable_ascii_trims_trailing_nuls() {
        assert_eq!(printable_ascii(b"CPH2649\0\0").as_deref(), Some("CPH2649"));
        assert_eq!(printable_ascii(b"").as_deref(), Some(""));
        assert_eq!(printable_ascii(b"\0\0").as_deref(), Some(""));
        assert_eq!(printable_ascii(b"a\0b"), None);
        assert_eq!(printable_ascii(&[0x41, 0x80]), None);
    }
}
