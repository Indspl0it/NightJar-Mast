//! Persistent device configuration service (PDC, service 36).
//!
//! The service answers most PDC requests in two steps: a response that only carries the result,
//! then an indication with the same message ID that carries the data and the indication result.
//! [`read_two_step`] and [`mutate_two_step`] send a request and wait for both.
//!
//! The read requests here are on the QMI read list. The two mutating requests,
//! `SetSelectedConfig` and `ActivateConfig`, need the writer key ([`mutate_two_step`]), so only
//! the guarded writer can send them. `LoadConfig` (an unsigned MCFG image) is never sent.
//!
//! The TLV layout follows the libqmi definitions of the service. It was not checked on a device.

use std::sync::{Arc, Mutex, PoisonError};
use std::time::Instant;

use nj_core::{BridgeError, QmiIndication, Transport};

use crate::catalog::{MutatingMsg, ReadMsg, WriterKey};
use crate::catalog::{
    PDC_GET_CONFIG_INFO, PDC_GET_CONFIG_LIMITS, PDC_GET_DEFAULT_CONFIG_INFO,
    PDC_GET_SELECTED_CONFIG, PDC_LIST_CONFIGS, PDC_REGISTER,
};
use crate::client::QmiClient;
use crate::error::QmiError;
use crate::response::QmiResponse;
use crate::tlv::{Tlv, TlvList};

/// Request TLV of `GetSelectedConfig`, `ActivateConfig` and the limits requests: the
/// configuration type, `u32` little-endian.
pub const CONFIG_TYPE_TLV: u8 = 0x01;

/// Request TLV of `SetSelectedConfig` and `GetConfigInfo`: the configuration type (`u32`) and
/// the configuration ID (`u8` length, then the ID bytes).
pub const TYPE_WITH_ID_TLV: u8 = 0x01;

/// Request TLV of `ListConfigs`: the configuration type, `u32` little-endian.
pub const LIST_CONFIG_TYPE_TLV: u8 = 0x11;

/// Indication TLV: the indication result, a `u16` QMI error code (0 is success).
pub const IND_RESULT_TLV: u8 = 0x01;

/// `GetSelectedConfig` indication TLV: the active configuration ID (`u8` length, ID bytes).
pub const ACTIVE_ID_TLV: u8 = 0x11;

/// `GetSelectedConfig` indication TLV: the pending configuration ID (`u8` length, ID bytes).
pub const PENDING_ID_TLV: u8 = 0x12;

/// `ListConfigs` indication TLV: the configurations (`u8` count, then for each a `u32` type,
/// a `u8` ID length and the ID bytes).
pub const CONFIGS_TLV: u8 = 0x11;

/// `GetConfigInfo` indication TLV: the description (`u8` length, UTF-8 text).
pub const DESCRIPTION_TLV: u8 = 0x12;

/// `GetConfigInfo` indication TLV: the version, `u32` little-endian.
pub const VERSION_TLV: u8 = 0x13;

/// The `SetSelectedConfig` message ID.
pub const SET_SELECTED_CONFIG: u16 = 0x0023;

/// The `ActivateConfig` message ID.
pub const ACTIVATE_CONFIG: u16 = 0x0027;

/// The longest configuration ID: the length prefix is one byte.
pub const MAX_CONFIG_ID_LEN: usize = 255;

/// The PDC configuration type.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ConfigType {
    /// The platform (hardware) configuration, type 0.
    Platform,
    /// The software (carrier) configuration, type 1.
    Software,
}

impl ConfigType {
    /// The type number.
    pub const fn to_u32(self) -> u32 {
        match self {
            Self::Platform => 0,
            Self::Software => 1,
        }
    }

    /// The type of a type number, or `None` when the number is unknown.
    pub const fn from_u32(value: u32) -> Option<Self> {
        match value {
            0 => Some(Self::Platform),
            1 => Some(Self::Software),
            _ => None,
        }
    }

    /// The type number, four bytes little-endian, as the requests carry it.
    pub const fn to_le_bytes(self) -> [u8; 4] {
        self.to_u32().to_le_bytes()
    }
}

/// One configuration that the modem holds.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConfigEntry {
    /// The configuration type.
    pub config_type: ConfigType,
    /// The configuration ID, opaque bytes.
    pub id: Vec<u8>,
}

/// The selected configuration of one type.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SelectedConfig {
    /// The ID of the active configuration, or `None` when the modem reports none.
    pub active: Option<Vec<u8>>,
    /// The ID of a selected configuration that is not active yet, or `None`.
    pub pending: Option<Vec<u8>>,
}

/// The description and version of one configuration.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ConfigInfo {
    /// The description, or empty when the modem gives none.
    pub description: String,
    /// The version, or `None` when the modem gives none.
    pub version: Option<u32>,
}

/// Sends `Register` with the caller's selection TLVs and waits for the response. It selects
/// the indications this client gets.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn register<T: Transport>(
    client: &mut QmiClient<T>,
    selection: &[Tlv<'_>],
) -> Result<QmiResponse, QmiError> {
    client.request(PDC_REGISTER, selection)
}

/// Sends `GetSelectedConfig` for a configuration type and returns the response only.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_selected_config<T: Transport>(
    client: &mut QmiClient<T>,
    config_type: ConfigType,
) -> Result<QmiResponse, QmiError> {
    let value = config_type.to_le_bytes();
    client.request(
        PDC_GET_SELECTED_CONFIG,
        &[Tlv::new(CONFIG_TYPE_TLV, &value)],
    )
}

/// Sends `ListConfigs` for a configuration type and returns the response only.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn list_configs<T: Transport>(
    client: &mut QmiClient<T>,
    config_type: ConfigType,
) -> Result<QmiResponse, QmiError> {
    let value = config_type.to_le_bytes();
    client.request(PDC_LIST_CONFIGS, &[Tlv::new(LIST_CONFIG_TYPE_TLV, &value)])
}

/// Sends `GetConfigInfo` with the caller's TLVs (configuration type and ID).
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_config_info<T: Transport>(
    client: &mut QmiClient<T>,
    tlvs: &[Tlv<'_>],
) -> Result<QmiResponse, QmiError> {
    client.request(PDC_GET_CONFIG_INFO, tlvs)
}

/// Sends `GetConfigLimits` for a configuration type.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_config_limits<T: Transport>(
    client: &mut QmiClient<T>,
    config_type: ConfigType,
) -> Result<QmiResponse, QmiError> {
    let value = config_type.to_le_bytes();
    client.request(PDC_GET_CONFIG_LIMITS, &[Tlv::new(CONFIG_TYPE_TLV, &value)])
}

/// Sends `GetDefaultConfigInfo` for a configuration type.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_default_config_info<T: Transport>(
    client: &mut QmiClient<T>,
    config_type: ConfigType,
) -> Result<QmiResponse, QmiError> {
    let value = config_type.to_le_bytes();
    client.request(
        PDC_GET_DEFAULT_CONFIG_INFO,
        &[Tlv::new(CONFIG_TYPE_TLV, &value)],
    )
}

/// True when the PDC read message answers in two steps (response, then an indication with the
/// data).
pub fn has_indication(msg: ReadMsg) -> bool {
    msg == PDC_GET_SELECTED_CONFIG || msg == PDC_LIST_CONFIGS || msg == PDC_GET_CONFIG_INFO
}

/// The value of a type-with-ID TLV: the type (`u32` little-endian), the ID length and the ID.
///
/// # Errors
/// [`BridgeError::Malformed`] when the ID is empty or longer than [`MAX_CONFIG_ID_LEN`].
pub fn type_with_id(config_type: ConfigType, id: &[u8]) -> Result<Vec<u8>, QmiError> {
    let len = u8::try_from(id.len()).map_err(|_| malformed("config id is too long"))?;
    if len == 0 {
        return Err(malformed("config id is empty"));
    }
    let mut value = Vec::with_capacity(id.len().saturating_add(5));
    value.extend_from_slice(&config_type.to_le_bytes());
    value.push(len);
    value.extend_from_slice(id);
    Ok(value)
}

/// The type and ID of a type-with-ID TLV value. The ID must fill the rest of the value.
///
/// # Errors
/// [`BridgeError::Malformed`] when the value is short, the type is unknown, the ID is empty or
/// bytes are left over.
pub fn parse_type_with_id(value: &[u8]) -> Result<ConfigEntry, QmiError> {
    let (entry, rest) = take_entry(value)?;
    if !rest.is_empty() {
        return Err(malformed("bytes after the config id"));
    }
    Ok(entry)
}

/// The selected configuration from the TLVs of a `GetSelectedConfig` indication.
///
/// # Errors
/// [`BridgeError::Malformed`] when an ID TLV is not a whole length-prefixed ID.
pub fn decode_selected(tlvs: &TlvList) -> Result<SelectedConfig, QmiError> {
    Ok(SelectedConfig {
        active: tlvs.get(ACTIVE_ID_TLV).map(prefixed_id).transpose()?,
        pending: tlvs.get(PENDING_ID_TLV).map(prefixed_id).transpose()?,
    })
}

/// The configurations from the TLVs of a `ListConfigs` indication. A missing list is empty.
///
/// # Errors
/// [`BridgeError::Malformed`] when the list does not hold exactly the counted entries.
pub fn decode_configs(tlvs: &TlvList) -> Result<Vec<ConfigEntry>, QmiError> {
    let Some(value) = tlvs.get(CONFIGS_TLV) else {
        return Ok(Vec::new());
    };
    let (&count, mut rest) = value
        .split_first()
        .ok_or_else(|| malformed("config list has no count"))?;
    let mut entries = Vec::with_capacity(usize::from(count));
    for _ in 0..count {
        let (entry, next) = take_entry(rest)?;
        entries.push(entry);
        rest = next;
    }
    if !rest.is_empty() {
        return Err(malformed("bytes after the config list"));
    }
    Ok(entries)
}

/// The description and version from the TLVs of a `GetConfigInfo` indication. A description
/// that is not UTF-8 is replaced with the lossy form.
///
/// # Errors
/// [`BridgeError::Malformed`] when the description is not length-prefixed or the version is not
/// four bytes.
pub fn decode_config_info(tlvs: &TlvList) -> Result<ConfigInfo, QmiError> {
    let description = match tlvs.get(DESCRIPTION_TLV) {
        Some(value) => String::from_utf8_lossy(&prefixed_id_or_empty(value)?).into_owned(),
        None => String::new(),
    };
    let version = match tlvs.get(VERSION_TLV) {
        Some(value) => {
            let bytes: [u8; 4] = value
                .try_into()
                .map_err(|_| malformed("config version is not four bytes"))?;
            Some(u32::from_le_bytes(bytes))
        }
        None => None,
    };
    Ok(ConfigInfo {
        description,
        version,
    })
}

/// Reads the selected configuration of a type (`GetSelectedConfig`, two steps).
///
/// # Errors
/// See [`read_two_step`] and [`decode_selected`].
pub fn selected_config<T: Transport>(
    client: &mut QmiClient<T>,
    config_type: ConfigType,
) -> Result<SelectedConfig, QmiError> {
    let value = config_type.to_le_bytes();
    let tlvs = read_two_step(
        client,
        PDC_GET_SELECTED_CONFIG,
        &[Tlv::new(CONFIG_TYPE_TLV, &value)],
    )?;
    decode_selected(&tlvs)
}

/// Lists the configurations of a type (`ListConfigs`, two steps).
///
/// # Errors
/// See [`read_two_step`] and [`decode_configs`].
pub fn configs<T: Transport>(
    client: &mut QmiClient<T>,
    config_type: ConfigType,
) -> Result<Vec<ConfigEntry>, QmiError> {
    let value = config_type.to_le_bytes();
    let tlvs = read_two_step(
        client,
        PDC_LIST_CONFIGS,
        &[Tlv::new(LIST_CONFIG_TYPE_TLV, &value)],
    )?;
    decode_configs(&tlvs)
}

/// Reads the description and version of one configuration (`GetConfigInfo`, two steps).
///
/// # Errors
/// See [`read_two_step`], [`type_with_id`] and [`decode_config_info`].
pub fn config_info<T: Transport>(
    client: &mut QmiClient<T>,
    config_type: ConfigType,
    id: &[u8],
) -> Result<ConfigInfo, QmiError> {
    let value = type_with_id(config_type, id)?;
    let tlvs = read_two_step(
        client,
        PDC_GET_CONFIG_INFO,
        &[Tlv::new(TYPE_WITH_ID_TLV, &value)],
    )?;
    decode_config_info(&tlvs)
}

/// Sends a read request and waits for its response and then for the indication with the same
/// message ID. Returns the indication TLVs when both results are success.
///
/// # Errors
/// - The errors of [`QmiClient::request`] and [`QmiClient::pump`].
/// - [`QmiError::Failed`] when the response or the indication result is a failure.
/// - [`QmiError::Timeout`] when the indication does not come in the client time limit.
pub fn read_two_step<T: Transport>(
    client: &mut QmiClient<T>,
    msg: ReadMsg,
    tlvs: &[Tlv<'_>],
) -> Result<TlvList, QmiError> {
    two_step(client, msg.msg_id(), |client| client.send(msg, tlvs))
}

/// Sends a mutating request with the writer key and waits for its response and then for the
/// indication with the same message ID. Returns the indication TLVs when both results are
/// success.
///
/// # Errors
/// The same as [`read_two_step`].
pub fn mutate_two_step<T: Transport>(
    client: &mut QmiClient<T>,
    key: &WriterKey,
    msg: MutatingMsg,
    tlvs: &[Tlv<'_>],
) -> Result<TlvList, QmiError> {
    two_step(client, msg.msg_id(), |client| {
        client.send_mutating(key, msg, tlvs)
    })
}

fn two_step<T: Transport>(
    client: &mut QmiClient<T>,
    msg_id: u16,
    start: impl FnOnce(&mut QmiClient<T>) -> Result<u16, QmiError>,
) -> Result<TlvList, QmiError> {
    let slot: Arc<Mutex<Option<Vec<u8>>>> = Arc::new(Mutex::new(None));
    let sink = Arc::clone(&slot);
    client.register_indication(
        msg_id,
        Box::new(move |ind: &QmiIndication| {
            let mut held = sink.lock().unwrap_or_else(PoisonError::into_inner);
            if held.is_none() {
                *held = Some(ind.tlvs.clone());
            }
        }),
    )?;
    let outcome = wait_both(client, msg_id, start, &slot);
    client.unregister_indication(msg_id);
    outcome
}

fn wait_both<T: Transport>(
    client: &mut QmiClient<T>,
    msg_id: u16,
    start: impl FnOnce(&mut QmiClient<T>) -> Result<u16, QmiError>,
    slot: &Mutex<Option<Vec<u8>>>,
) -> Result<TlvList, QmiError> {
    let txn = start(client)?;
    client.wait(txn)?.ok()?;
    let deadline = Instant::now().checked_add(client.timeout());
    loop {
        let held = slot.lock().unwrap_or_else(PoisonError::into_inner).take();
        if let Some(area) = held {
            let tlvs = TlvList::parse(&area).map_err(QmiError::Transport)?;
            return indication_ok(client, msg_id, tlvs);
        }
        if deadline.is_some_and(|deadline| Instant::now() >= deadline) {
            return Err(QmiError::Timeout {
                service: client.service().id(),
                msg_id,
                limit_ms: u64::try_from(client.timeout().as_millis()).unwrap_or(u64::MAX),
            });
        }
        client.pump()?;
    }
}

/// The TLVs when the indication result is success, else [`QmiError::Failed`] with its code. An
/// indication without a result TLV is malformed.
fn indication_ok<T: Transport>(
    client: &QmiClient<T>,
    msg_id: u16,
    tlvs: TlvList,
) -> Result<TlvList, QmiError> {
    let value = tlvs
        .get(IND_RESULT_TLV)
        .ok_or_else(|| malformed("indication has no result"))?;
    let bytes: [u8; 2] = value
        .try_into()
        .map_err(|_| malformed("indication result is not two bytes"))?;
    match u16::from_le_bytes(bytes) {
        0 => Ok(tlvs),
        error => Err(QmiError::Failed {
            service: client.service().id(),
            msg_id,
            error,
        }),
    }
}

/// One entry (`u32` type, `u8` ID length, ID) at the start of `bytes`, and the rest.
fn take_entry(bytes: &[u8]) -> Result<(ConfigEntry, &[u8]), QmiError> {
    let (type_bytes, rest) = bytes
        .split_first_chunk::<4>()
        .ok_or_else(|| malformed("config entry is short"))?;
    let config_type = ConfigType::from_u32(u32::from_le_bytes(*type_bytes))
        .ok_or_else(|| malformed("config type is unknown"))?;
    let (&len, rest) = rest
        .split_first()
        .ok_or_else(|| malformed("config entry has no id length"))?;
    if len == 0 {
        return Err(malformed("config id is empty"));
    }
    let (id, rest) = rest
        .split_at_checked(usize::from(len))
        .ok_or_else(|| malformed("config id is short"))?;
    Ok((
        ConfigEntry {
            config_type,
            id: id.to_vec(),
        },
        rest,
    ))
}

/// A length-prefixed ID that fills the whole value. An empty ID reads as `None`-worthy input
/// and is refused.
fn prefixed_id(value: &[u8]) -> Result<Vec<u8>, QmiError> {
    let id = prefixed_id_or_empty(value)?;
    if id.is_empty() {
        return Err(malformed("config id is empty"));
    }
    Ok(id)
}

/// A length-prefixed byte string that fills the whole value, possibly empty.
fn prefixed_id_or_empty(value: &[u8]) -> Result<Vec<u8>, QmiError> {
    let (&len, rest) = value
        .split_first()
        .ok_or_else(|| malformed("length-prefixed value is empty"))?;
    if rest.len() != usize::from(len) {
        return Err(malformed("length prefix does not match the value"));
    }
    Ok(rest.to_vec())
}

const fn malformed(detail: &'static str) -> QmiError {
    QmiError::Transport(BridgeError::Malformed {
        what: "qmi pdc",
        detail,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn list(area: &[u8]) -> Result<TlvList, QmiError> {
        TlvList::parse(area).map_err(QmiError::Transport)
    }

    #[test]
    fn type_with_id_round_trips() -> Result<(), QmiError> {
        let value = type_with_id(ConfigType::Software, b"cfg-001")?;
        assert_eq!(value.get(..5), Some(&[1, 0, 0, 0, 7][..]));
        let entry = parse_type_with_id(&value)?;
        assert_eq!(entry.config_type, ConfigType::Software);
        assert_eq!(entry.id, b"cfg-001".to_vec());
        assert!(type_with_id(ConfigType::Software, &[]).is_err());
        assert!(type_with_id(ConfigType::Software, &[7; 256]).is_err());
        assert!(type_with_id(ConfigType::Software, &[7; 255]).is_ok());
        Ok(())
    }

    #[test]
    fn a_type_with_id_value_with_spare_or_missing_bytes_is_refused() {
        assert!(parse_type_with_id(&[1, 0, 0, 0, 2, b'a']).is_err());
        assert!(parse_type_with_id(&[1, 0, 0, 0, 1, b'a', b'b']).is_err());
        assert!(parse_type_with_id(&[9, 0, 0, 0, 1, b'a']).is_err());
        assert!(parse_type_with_id(&[1, 0, 0, 0, 0]).is_err());
    }

    #[test]
    fn selected_ids_decode() -> Result<(), QmiError> {
        // Result 0, active "ab", pending "c".
        let tlvs = list(&[
            0x01, 2, 0, 0, 0, 0x11, 3, 0, 2, b'a', b'b', 0x12, 2, 0, 1, b'c',
        ])?;
        let selected = decode_selected(&tlvs)?;
        assert_eq!(selected.active, Some(b"ab".to_vec()));
        assert_eq!(selected.pending, Some(b"c".to_vec()));
        assert_eq!(
            decode_selected(&list(&[0x01, 2, 0, 0, 0])?)?,
            SelectedConfig::default()
        );
        assert!(decode_selected(&list(&[0x11, 2, 0, 5, b'a'])?).is_err());
        Ok(())
    }

    #[test]
    fn config_list_decodes_exactly_its_count() -> Result<(), QmiError> {
        let tlvs = list(&[
            0x11, 14, 0, 2, 1, 0, 0, 0, 2, b'x', b'y', 1, 0, 0, 0, 1, b'z',
        ])?;
        let configs = decode_configs(&tlvs)?;
        assert_eq!(configs.len(), 2);
        assert_eq!(configs.first().map(|c| c.id.clone()), Some(b"xy".to_vec()));
        assert_eq!(configs.get(1).map(|c| c.id.clone()), Some(b"z".to_vec()));
        // Count 2, one entry.
        assert!(decode_configs(&list(&[0x11, 7, 0, 2, 1, 0, 0, 0, 1, b'z'])?).is_err());
        // Spare byte.
        assert!(decode_configs(&list(&[0x11, 8, 0, 1, 1, 0, 0, 0, 1, b'z', 0])?).is_err());
        assert!(decode_configs(&list(&[])?)?.is_empty());
        Ok(())
    }

    #[test]
    fn config_info_decodes() -> Result<(), QmiError> {
        let tlvs = list(&[0x12, 4, 0, 3, b'a', b'b', b'c', 0x13, 4, 0, 5, 0, 0, 0])?;
        let info = decode_config_info(&tlvs)?;
        assert_eq!(info.description, "abc");
        assert_eq!(info.version, Some(5));
        assert!(decode_config_info(&list(&[0x13, 2, 0, 5, 0])?).is_err());
        Ok(())
    }
}
