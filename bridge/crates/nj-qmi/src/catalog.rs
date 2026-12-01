//! Which QMI messages the client may send.
//!
//! The client sends only [`ReadMsg`] values. A [`ReadMsg`] exists only for the message IDs in
//! [`READ_MESSAGES`]: reads and indication subscriptions that change no modem state. Every
//! other message ID is refused, and a known mutating ID (for example NAS `SetSysSelPref`) is
//! refused with its own reason.
//!
//! A [`MutatingMsg`] needs the [`WriterKey`]. The guarded writer claims the one key at bridge
//! start, so no other component can make a mutating message.

use std::sync::atomic::{AtomicBool, Ordering};

use crate::error::QmiError;
use crate::service::QmiService;

/// A message that reads state or subscribes to indications, and changes no modem state.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct ReadMsg {
    service: QmiService,
    msg_id: u16,
    name: &'static str,
}

impl ReadMsg {
    const fn new(service: QmiService, msg_id: u16, name: &'static str) -> Self {
        Self {
            service,
            msg_id,
            name,
        }
    }

    /// The service of the message.
    pub const fn service(&self) -> QmiService {
        self.service
    }

    /// The message ID.
    pub const fn msg_id(&self) -> u16 {
        self.msg_id
    }

    /// A short, fixed name for logs.
    pub const fn name(&self) -> &'static str {
        self.name
    }

    /// The read message for a service and message ID.
    ///
    /// # Errors
    /// [`QmiError::Refused`] when the ID is a known mutating message or is not on the read
    /// list.
    pub fn from_id(service: QmiService, msg_id: u16) -> Result<Self, QmiError> {
        if let Some(m) = READ_MESSAGES
            .iter()
            .find(|m| m.service == service && m.msg_id == msg_id)
        {
            return Ok(*m);
        }
        let reason = if is_known_mutating(service, msg_id) {
            "mutating message, only the guarded writer can send it"
        } else {
            "message is not on the read list"
        };
        Err(QmiError::Refused {
            service: service.id(),
            msg_id,
            reason,
        })
    }
}

/// DMS `GetMsisdn`. The answer holds the phone number of the SIM. The bridge never logs it.
pub const DMS_GET_MSISDN: ReadMsg = ReadMsg::new(QmiService::Dms, 0x0024, "GetMsisdn");
/// DMS `GetIds`: the device serial numbers (ESN, IMEI, MEID). Reading them is allowed; writing the
/// IMEI never is. The bridge never logs the answer.
pub const DMS_GET_IDS: ReadMsg = ReadMsg::new(QmiService::Dms, 0x0025, "GetIds");
/// DMS `GetCapabilities`.
pub const DMS_GET_CAPABILITIES: ReadMsg = ReadMsg::new(QmiService::Dms, 0x0020, "GetCapabilities");
/// DMS `GetManufacturer`.
pub const DMS_GET_MANUFACTURER: ReadMsg = ReadMsg::new(QmiService::Dms, 0x0021, "GetManufacturer");
/// DMS `GetModel`.
pub const DMS_GET_MODEL: ReadMsg = ReadMsg::new(QmiService::Dms, 0x0022, "GetModel");
/// DMS `GetRevision`.
pub const DMS_GET_REVISION: ReadMsg = ReadMsg::new(QmiService::Dms, 0x0023, "GetRevision");
/// DMS `GetOperatingMode`.
pub const DMS_GET_OPERATING_MODE: ReadMsg =
    ReadMsg::new(QmiService::Dms, 0x002D, "GetOperatingMode");

/// NAS `RegisterIndications`. It selects the indications this client gets and changes no
/// modem state.
pub const NAS_REGISTER_INDICATIONS: ReadMsg =
    ReadMsg::new(QmiService::Nas, 0x0003, "RegisterIndications");
/// NAS `GetSignalStrength`.
pub const NAS_GET_SIGNAL_STRENGTH: ReadMsg =
    ReadMsg::new(QmiService::Nas, 0x0020, "GetSignalStrength");
/// NAS `GetServingSystem`.
pub const NAS_GET_SERVING_SYSTEM: ReadMsg =
    ReadMsg::new(QmiService::Nas, 0x0024, "GetServingSystem");
/// NAS `GetHomeNetwork`.
pub const NAS_GET_HOME_NETWORK: ReadMsg = ReadMsg::new(QmiService::Nas, 0x0025, "GetHomeNetwork");
/// NAS `GetRfBandInfo`.
pub const NAS_GET_RF_BAND_INFO: ReadMsg = ReadMsg::new(QmiService::Nas, 0x0031, "GetRfBandInfo");
/// NAS `GetSystemSelectionPreference`.
pub const NAS_GET_SYS_SEL_PREF: ReadMsg = ReadMsg::new(QmiService::Nas, 0x0034, "GetSysSelPref");
/// NAS `GetCellLocationInfo`.
pub const NAS_GET_CELL_LOCATION_INFO: ReadMsg =
    ReadMsg::new(QmiService::Nas, 0x0043, "GetCellLocationInfo");
/// NAS `GetSystemInfo`.
pub const NAS_GET_SYSTEM_INFO: ReadMsg = ReadMsg::new(QmiService::Nas, 0x004D, "GetSystemInfo");
/// NAS `GetSigInfo`.
pub const NAS_GET_SIG_INFO: ReadMsg = ReadMsg::new(QmiService::Nas, 0x004F, "GetSigInfo");
/// NAS `GetPlmnName`. Message `0x0044`: this is not the subscription binding. An earlier build
/// sent it as a binding with a one-byte TLV and got `MALFORMED_MSG`.
pub const NAS_GET_PLMN_NAME: ReadMsg = ReadMsg::new(QmiService::Nas, 0x0044, "GetPlmnName");
/// NAS `BindSubscription` (message `0x0045` in the libqmi NAS service table). It selects the
/// subscription whose indications this client gets and changes no modem state. Verified on the lab
/// OnePlus 13 on 2026-11-29.
pub const NAS_BIND_SUBSCRIPTION: ReadMsg =
    ReadMsg::new(QmiService::Nas, 0x0045, "BindSubscription");
/// NAS `GetNetworkTime`: the last network time and time zone that the network sent (NITZ).
pub const NAS_GET_NETWORK_TIME: ReadMsg = ReadMsg::new(QmiService::Nas, 0x007D, "GetNetworkTime");

/// UIM `ReadTransparent`.
pub const UIM_READ_TRANSPARENT: ReadMsg = ReadMsg::new(QmiService::Uim, 0x0020, "ReadTransparent");
/// UIM `ReadRecord`.
pub const UIM_READ_RECORD: ReadMsg = ReadMsg::new(QmiService::Uim, 0x0021, "ReadRecord");
/// UIM `GetFileAttributes`.
pub const UIM_GET_FILE_ATTRIBUTES: ReadMsg =
    ReadMsg::new(QmiService::Uim, 0x0024, "GetFileAttributes");
/// UIM `RegisterEvents`. It selects the indications this client gets.
pub const UIM_REGISTER_EVENTS: ReadMsg = ReadMsg::new(QmiService::Uim, 0x002E, "RegisterEvents");
/// UIM `GetCardStatus`.
pub const UIM_GET_CARD_STATUS: ReadMsg = ReadMsg::new(QmiService::Uim, 0x002F, "GetCardStatus");

/// VOICE `IndicationRegister`. It selects the indications this client gets.
pub const VOICE_INDICATION_REGISTER: ReadMsg =
    ReadMsg::new(QmiService::Voice, 0x0003, "IndicationRegister");
/// VOICE `GetCallInfo`. The answer can hold a remote party number. The bridge never logs it.
pub const VOICE_GET_CALL_INFO: ReadMsg = ReadMsg::new(QmiService::Voice, 0x0024, "GetCallInfo");
/// VOICE `GetConfig`.
pub const VOICE_GET_CONFIG: ReadMsg = ReadMsg::new(QmiService::Voice, 0x0041, "GetConfig");
/// VOICE `GetAllCallInfo`.
pub const VOICE_GET_ALL_CALL_INFO: ReadMsg =
    ReadMsg::new(QmiService::Voice, 0x002F, "GetAllCallInfo");

/// PDC `RegisterForIndications`. It selects the indications this client gets.
pub const PDC_REGISTER: ReadMsg = ReadMsg::new(QmiService::Pdc, 0x0020, "Register");
/// PDC `GetSelectedConfig`. The service sends the answer as an indication with the same ID.
pub const PDC_GET_SELECTED_CONFIG: ReadMsg =
    ReadMsg::new(QmiService::Pdc, 0x0022, "GetSelectedConfig");
/// PDC `ListConfigs`. The service sends the answer as an indication with the same ID.
pub const PDC_LIST_CONFIGS: ReadMsg = ReadMsg::new(QmiService::Pdc, 0x0024, "ListConfigs");
/// PDC `GetConfigInfo`. The service sends the answer as an indication with the same ID.
pub const PDC_GET_CONFIG_INFO: ReadMsg = ReadMsg::new(QmiService::Pdc, 0x0028, "GetConfigInfo");
/// PDC `GetConfigLimits`.
pub const PDC_GET_CONFIG_LIMITS: ReadMsg = ReadMsg::new(QmiService::Pdc, 0x0029, "GetConfigLimits");
/// PDC `GetDefaultConfigInfo`. The service sends the answer as an indication with the same ID.
pub const PDC_GET_DEFAULT_CONFIG_INFO: ReadMsg =
    ReadMsg::new(QmiService::Pdc, 0x002A, "GetDefaultConfigInfo");

/// Every message the client may send without the writer key.
pub const READ_MESSAGES: &[ReadMsg] = &[
    DMS_GET_MSISDN,
    DMS_GET_IDS,
    DMS_GET_CAPABILITIES,
    DMS_GET_MANUFACTURER,
    DMS_GET_MODEL,
    DMS_GET_REVISION,
    DMS_GET_OPERATING_MODE,
    NAS_REGISTER_INDICATIONS,
    NAS_GET_SIGNAL_STRENGTH,
    NAS_GET_SERVING_SYSTEM,
    NAS_GET_HOME_NETWORK,
    NAS_GET_RF_BAND_INFO,
    NAS_GET_SYS_SEL_PREF,
    NAS_GET_CELL_LOCATION_INFO,
    NAS_GET_SYSTEM_INFO,
    NAS_GET_SIG_INFO,
    NAS_GET_PLMN_NAME,
    NAS_BIND_SUBSCRIPTION,
    NAS_GET_NETWORK_TIME,
    UIM_READ_TRANSPARENT,
    UIM_READ_RECORD,
    UIM_GET_FILE_ATTRIBUTES,
    UIM_REGISTER_EVENTS,
    UIM_GET_CARD_STATUS,
    VOICE_INDICATION_REGISTER,
    VOICE_GET_ALL_CALL_INFO,
    VOICE_GET_CALL_INFO,
    VOICE_GET_CONFIG,
    PDC_REGISTER,
    PDC_GET_SELECTED_CONFIG,
    PDC_LIST_CONFIGS,
    PDC_GET_CONFIG_INFO,
    PDC_GET_CONFIG_LIMITS,
    PDC_GET_DEFAULT_CONFIG_INFO,
];

/// Message IDs that change modem, SIM or call state. The read path refuses them by name. The
/// read path also refuses every ID that is not in [`READ_MESSAGES`].
pub const KNOWN_MUTATING: &[(QmiService, u16, &str)] = &[
    (QmiService::Dms, 0x002E, "SetOperatingMode"),
    (QmiService::Nas, 0x0021, "NetworkScan"),
    (QmiService::Nas, 0x0022, "InitiateNetworkRegister"),
    (QmiService::Nas, 0x0033, "SetSysSelPref"),
    (QmiService::Uim, 0x0022, "WriteTransparent"),
    (QmiService::Uim, 0x0023, "WriteRecord"),
    (QmiService::Uim, 0x0025, "SetPinProtection"),
    (QmiService::Uim, 0x0026, "VerifyPin"),
    (QmiService::Uim, 0x0027, "UnblockPin"),
    (QmiService::Uim, 0x0028, "ChangePin"),
    (QmiService::Uim, 0x0030, "PowerOffSim"),
    (QmiService::Uim, 0x0031, "PowerOnSim"),
    (QmiService::Voice, 0x0020, "DialCall"),
    (QmiService::Voice, 0x0021, "EndCall"),
    (QmiService::Voice, 0x0022, "AnswerCall"),
    (QmiService::Pdc, 0x0023, "SetSelectedConfig"),
    (QmiService::Pdc, 0x0025, "DeleteConfig"),
    (QmiService::Pdc, 0x0026, "LoadConfig"),
    (QmiService::Pdc, 0x0027, "ActivateConfig"),
    (QmiService::Pdc, 0x002B, "DeactivateConfig"),
];

/// True when the message ID is in [`KNOWN_MUTATING`].
pub fn is_known_mutating(service: QmiService, msg_id: u16) -> bool {
    KNOWN_MUTATING
        .iter()
        .any(|(s, id, _)| *s == service && *id == msg_id)
}

static WRITER_KEY_CLAIMED: AtomicBool = AtomicBool::new(false);

/// The one key that allows mutating messages. It cannot be copied or cloned.
///
/// The guarded writer claims it at bridge start, before any other component starts. Every
/// later claim in the process returns `None`.
#[derive(Debug)]
pub struct WriterKey {
    _private: (),
}

impl WriterKey {
    /// Claims the key. Returns `None` when the key is already claimed in this process.
    ///
    /// Only the guarded writer may call this. A compile-time seal is not possible here: the
    /// guarded writer depends on this crate, so this crate cannot name a type of the writer,
    /// and a sealed trait defined here cannot be implemented by any other crate. Instead, the
    /// bridge clippy configuration (`bridge/clippy.toml`) bans the call in every crate through a
    /// `disallowed-methods` entry, and the guarded writer alone has a scoped allow. The
    /// one-claim rule also stops a second holder at run time.
    pub fn claim() -> Option<Self> {
        WRITER_KEY_CLAIMED
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .ok()
            .map(|_| Self { _private: () })
    }
}

/// A message that changes modem state. It exists only with the [`WriterKey`], and the client
/// sends it only with the same key.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct MutatingMsg {
    service: QmiService,
    msg_id: u16,
}

impl MutatingMsg {
    /// Makes a mutating message. Only the holder of the writer key can call this.
    pub fn new(_key: &WriterKey, service: QmiService, msg_id: u16) -> Self {
        Self { service, msg_id }
    }

    /// The service of the message.
    pub const fn service(&self) -> QmiService {
        self.service
    }

    /// The message ID.
    pub const fn msg_id(&self) -> u16 {
        self.msg_id
    }
}
