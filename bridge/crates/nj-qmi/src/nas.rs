//! Network access service (NAS, service 3): read requests, indication IDs and decoders.

use nj_core::{BridgeError, Transport};

use crate::catalog;
use crate::client::QmiClient;
use crate::error::QmiError;
use crate::response::QmiResponse;
use crate::tlv::{Tlv, TlvList};
use crate::wire::Reader;

/// Indication: the serving system changed.
pub const IND_SERVING_SYSTEM: u16 = 0x0024;
/// Indication: the network time changed.
pub const IND_NETWORK_TIME: u16 = 0x004C;
/// Indication: the system information changed.
pub const IND_SYSTEM_INFO: u16 = 0x004E;
/// Message: `GetSystemInfo`. Its answer has the same TLV numbers as [`IND_SYSTEM_INFO`] for the
/// fields that [`SystemInfoCipher`] reads.
pub const MSG_GET_SYSTEM_INFO: u16 = 0x004D;
/// Indication: the signal information changed.
pub const IND_SIG_INFO: u16 = 0x0051;
/// Indication: the network rejected a registration procedure (MM, GMM, EMM or 5GMM). A client
/// gets it only after [`register_network_reject`]. Decode it with [`NetworkReject::decode`].
pub const IND_NETWORK_REJECT: u16 = 0x0068;

/// The `RegisterIndications` selection TLV that turns the network-reject indication on or off.
pub const NETWORK_REJECT_SELECTION_TLV: u8 = 0x21;
/// The value of [`NETWORK_REJECT_SELECTION_TLV`]: indication on, system-information
/// indications of this client not suppressed.
pub const NETWORK_REJECT_SELECTION_ON: [u8; 2] = [1, 0];

/// The `RegisterIndications` selection TLV that turns the system-information indication on or
/// off.
pub const SYSTEM_INFO_SELECTION_TLV: u8 = 0x18;
/// The value of [`SYSTEM_INFO_SELECTION_TLV`]: indication on.
pub const SYSTEM_INFO_SELECTION_ON: [u8; 1] = [1];

/// System information: the GSM service status TLV (`GetSystemInfo` response and indication).
pub const SYSINFO_GSM_SERVICE_STATUS_TLV: u8 = 0x12;
/// System information: the WCDMA service status TLV.
pub const SYSINFO_WCDMA_SERVICE_STATUS_TLV: u8 = 0x13;
/// System information: the GSM system information TLV (version 2). Its first two bytes are
/// "domain valid" and the registered service domain.
pub const SYSINFO_GSM_SYSTEM_INFO_TLV: u8 = 0x17;
/// System information: the WCDMA system information TLV (version 2), same first two bytes.
pub const SYSINFO_WCDMA_SYSTEM_INFO_TLV: u8 = 0x18;
/// System information: the GSM cipher domain TLV, one byte: the service domains that are
/// ciphered now.
pub const SYSINFO_GSM_CIPHER_DOMAIN_TLV: u8 = 0x22;
/// System information: the WCDMA cipher domain TLV, one byte.
pub const SYSINFO_WCDMA_CIPHER_DOMAIN_TLV: u8 = 0x23;
/// The result TLV of a response. A `GetSystemInfo` response carries it next to the system
/// information TLVs, so the system information decoder knows it and skips it.
const RESULT_TLV: u8 = 0x02;

/// Service status: full service.
pub const SERVICE_STATUS_AVAILABLE: u8 = 0x02;

/// Service domain: no service.
pub const SERVICE_DOMAIN_NONE: u8 = 0x00;
/// Service domain: circuit-switched only.
pub const SERVICE_DOMAIN_CS: u8 = 0x01;
/// Service domain: packet-switched only.
pub const SERVICE_DOMAIN_PS: u8 = 0x02;
/// Service domain: circuit-switched and packet-switched.
pub const SERVICE_DOMAIN_CS_PS: u8 = 0x03;
/// Service domain: camped only, not registered.
pub const SERVICE_DOMAIN_CAMPED: u8 = 0x04;

/// True when the service domain code covers the circuit-switched domain.
#[must_use]
pub fn domain_has_cs(domain: u8) -> bool {
    domain == SERVICE_DOMAIN_CS || domain == SERVICE_DOMAIN_CS_PS
}

/// True when the service domain code covers the packet-switched domain.
#[must_use]
pub fn domain_has_ps(domain: u8) -> bool {
    domain == SERVICE_DOMAIN_PS || domain == SERVICE_DOMAIN_CS_PS
}

/// `BindSubscription` TLV `0x01`: the subscription of this client (0 primary, 1 secondary,
/// 2 tertiary). The value is one byte. Verified on the lab OnePlus 13 on 2026-11-29: message
/// 0x0045 with a one-byte value answers OK, a four-byte value answers MALFORMED_MSG.
pub const BIND_SUBSCRIPTION_TLV: u8 = 0x01;

/// The network-reject indication: the radio interface TLV.
pub const REJECT_RADIO_INTERFACE_TLV: u8 = 0x01;
/// The network-reject indication: the service domain TLV.
pub const REJECT_SERVICE_DOMAIN_TLV: u8 = 0x02;
/// The network-reject indication: the reject cause TLV.
pub const REJECT_CAUSE_TLV: u8 = 0x03;
/// The network-reject indication: the optional PLMN TLV.
pub const REJECT_PLMN_TLV: u8 = 0x10;
/// The network-reject indication: the optional closed subscriber group TLV.
pub const REJECT_CSG_TLV: u8 = 0x11;

/// The length of the PLMN TLV: MCC (u16), MNC (u16), PCS digit flag (u8).
const REJECT_PLMN_LEN: usize = 5;
/// The length of the closed subscriber group TLV.
const REJECT_CSG_LEN: usize = 4;

/// The serving-system TLV of `GetServingSystem` and of the serving-system indication.
pub const SERVING_SYSTEM_TLV: u8 = 0x01;
/// The current-PLMN TLV of `GetServingSystem` and of the serving-system indication.
pub const CURRENT_PLMN_TLV: u8 = 0x12;

/// Sends `GetServingSystem` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_serving_system<T: Transport>(
    client: &mut QmiClient<T>,
) -> Result<QmiResponse, QmiError> {
    client.request(catalog::NAS_GET_SERVING_SYSTEM, &[])
}

/// Sends `GetSystemSelectionPreference` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_sys_sel_pref<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(catalog::NAS_GET_SYS_SEL_PREF, &[])
}

/// Sends `GetSystemInfo` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_system_info<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(catalog::NAS_GET_SYSTEM_INFO, &[])
}

/// Sends `GetSigInfo` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_sig_info<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(catalog::NAS_GET_SIG_INFO, &[])
}

/// Sends `GetHomeNetwork` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_home_network<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(catalog::NAS_GET_HOME_NETWORK, &[])
}

/// Sends `GetCellLocationInfo` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_cell_location_info<T: Transport>(
    client: &mut QmiClient<T>,
) -> Result<QmiResponse, QmiError> {
    client.request(catalog::NAS_GET_CELL_LOCATION_INFO, &[])
}

/// Sends `RegisterIndications` with the caller's selection TLVs and waits for the response.
/// It selects the indications this client gets and changes no modem state.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn register_indications<T: Transport>(
    client: &mut QmiClient<T>,
    selection: &[Tlv<'_>],
) -> Result<QmiResponse, QmiError> {
    client.request(catalog::NAS_REGISTER_INDICATIONS, selection)
}

/// Turns the network-reject indication on for this client. It changes no modem state: the
/// selection belongs to the client and ends with it.
///
/// The response is returned also when its result is a failure. A firmware without the
/// indication answers with a failure (for example `MissingArgument` or `MalformedMessage`).
///
/// # Errors
/// See [`QmiClient::request`].
pub fn register_network_reject<T: Transport>(
    client: &mut QmiClient<T>,
) -> Result<QmiResponse, QmiError> {
    register_indications(
        client,
        &[Tlv::new(
            NETWORK_REJECT_SELECTION_TLV,
            &NETWORK_REJECT_SELECTION_ON,
        )],
    )
}

/// Turns the system-information indication on for this client. It changes no modem state: the
/// selection belongs to the client and ends with it.
///
/// The response is returned also when its result is a failure.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn register_system_info<T: Transport>(
    client: &mut QmiClient<T>,
) -> Result<QmiResponse, QmiError> {
    register_indications(
        client,
        &[Tlv::new(
            SYSTEM_INFO_SELECTION_TLV,
            &SYSTEM_INFO_SELECTION_ON,
        )],
    )
}

/// Binds this client to one subscription, so its indications are about that subscription
/// only. It changes no modem state: the binding belongs to the client and ends with it.
///
/// The response is returned also when its result is a failure.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn bind_subscription<T: Transport>(
    client: &mut QmiClient<T>,
    subscription: u8,
) -> Result<QmiResponse, QmiError> {
    client.request(
        catalog::NAS_BIND_SUBSCRIPTION,
        &[Tlv::new(BIND_SUBSCRIPTION_TLV, &[subscription])],
    )
}

/// The radio interface of a network reject, from the QMI radio interface code.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum RadioInterface {
    /// GSM (code 0x04).
    Gsm,
    /// UMTS (code 0x05).
    Umts,
    /// LTE (code 0x08).
    Lte,
    /// TD-SCDMA (code 0x09).
    TdScdma,
    /// 5G NR (code 0x0C).
    Nr5g,
    /// Any other code. It is kept, and never read as a known network type.
    Other(u8),
}

impl RadioInterface {
    /// The radio interface for a QMI radio interface code.
    pub fn from_code(code: u8) -> Self {
        match code {
            0x04 => Self::Gsm,
            0x05 => Self::Umts,
            0x08 => Self::Lte,
            0x09 => Self::TdScdma,
            0x0C => Self::Nr5g,
            other => Self::Other(other),
        }
    }
}

/// The PLMN of the network that sent the reject.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RejectPlmn {
    /// The mobile country code.
    pub mcc: u16,
    /// The mobile network code.
    pub mnc: u16,
    /// True when the MNC has three digits.
    pub mnc_three_digits: bool,
}

/// One network-reject indication.
///
/// The radio interface, service domain and cause TLVs are required and must be one byte each.
/// The PLMN and closed subscriber group TLVs are optional: a value shorter than its fields is
/// left out and counted in `malformed_optional`. Every other TLV is skipped and counted in
/// `unknown_tlvs`, so a firmware that adds a TLV never breaks the decoder.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct NetworkReject {
    /// The network type of the rejected procedure.
    pub radio_interface: RadioInterface,
    /// The service domain code: 0 none, 1 circuit-switched, 2 packet-switched, 3 both,
    /// 4 camped only. Other values are kept as they came.
    pub service_domain: u8,
    /// The reject cause value as the network sent it (3GPP MM, GMM, EMM or 5GMM cause).
    pub cause: u8,
    /// The network that sent the reject, when the modem gave it.
    pub plmn: Option<RejectPlmn>,
    /// The closed subscriber group ID, when the modem gave it.
    pub csg_id: Option<u32>,
    /// The number of TLVs that the decoder does not know. They are skipped.
    pub unknown_tlvs: usize,
    /// The number of optional TLVs that were too short to decode. They are left out.
    pub malformed_optional: usize,
}

impl NetworkReject {
    /// Decodes the TLV area of a network-reject indication.
    ///
    /// # Errors
    /// - A TLV area error from [`TlvList::parse`] (too long, truncated, duplicate type).
    /// - [`BridgeError::Malformed`] when a required TLV is missing or is not one byte long.
    pub fn decode(tlv_area: &[u8]) -> Result<Self, QmiError> {
        let tlvs = TlvList::parse(tlv_area)?;
        let radio = required_byte(&tlvs, REJECT_RADIO_INTERFACE_TLV, "radio interface tlv")?;
        let service_domain = required_byte(&tlvs, REJECT_SERVICE_DOMAIN_TLV, "service domain tlv")?;
        let cause = required_byte(&tlvs, REJECT_CAUSE_TLV, "reject cause tlv")?;
        let mut malformed_optional = 0usize;
        let plmn = match tlvs.get(REJECT_PLMN_TLV) {
            None => None,
            Some(value) => {
                let plmn = decode_reject_plmn(value);
                if plmn.is_none() {
                    malformed_optional = malformed_optional.saturating_add(1);
                }
                plmn
            }
        };
        let csg_id = match tlvs.get(REJECT_CSG_TLV) {
            None => None,
            Some(value) => {
                let csg = decode_csg(value);
                if csg.is_none() {
                    malformed_optional = malformed_optional.saturating_add(1);
                }
                csg
            }
        };
        let unknown_tlvs = tlvs
            .iter()
            .filter(|(ty, _)| !KNOWN_REJECT_TLVS.contains(ty))
            .count();
        Ok(Self {
            radio_interface: RadioInterface::from_code(radio),
            service_domain,
            cause,
            plmn,
            csg_id,
            unknown_tlvs,
            malformed_optional,
        })
    }
}

/// The TLV types of the network-reject indication that the decoder reads.
const KNOWN_REJECT_TLVS: [u8; 5] = [
    REJECT_RADIO_INTERFACE_TLV,
    REJECT_SERVICE_DOMAIN_TLV,
    REJECT_CAUSE_TLV,
    REJECT_PLMN_TLV,
    REJECT_CSG_TLV,
];

fn required_byte(tlvs: &TlvList, ty: u8, what: &'static str) -> Result<u8, QmiError> {
    match tlvs.get(ty) {
        Some(&[value]) => Ok(value),
        Some(_) => Err(QmiError::Transport(BridgeError::Malformed {
            what,
            detail: "the value is not one byte",
        })),
        None => Err(QmiError::Transport(BridgeError::Malformed {
            what,
            detail: "required tlv is missing",
        })),
    }
}

/// The PLMN TLV, or `None` when it is too short. Longer values keep their first five bytes, so
/// a firmware that appends a field still decodes.
fn decode_reject_plmn(value: &[u8]) -> Option<RejectPlmn> {
    let fields = value.get(..REJECT_PLMN_LEN)?;
    let mut r = Reader::new(fields, "nas reject plmn tlv");
    let mcc = r.u16_le().ok()?;
    let mnc = r.u16_le().ok()?;
    let pcs = r.u8().ok()?;
    Some(RejectPlmn {
        mcc,
        mnc,
        mnc_three_digits: pcs != 0,
    })
}

/// The closed subscriber group TLV, or `None` when it is too short.
fn decode_csg(value: &[u8]) -> Option<u32> {
    let bytes: [u8; REJECT_CSG_LEN] = value.get(..REJECT_CSG_LEN)?.try_into().ok()?;
    Some(u32::from_le_bytes(bytes))
}

/// TLV `0x01` of the serving system.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct ServingSystem {
    /// The registration state: 0 not registered, 1 registered, 2 searching, 3 denied,
    /// 4 unknown.
    pub registration_state: u8,
    /// The circuit-switched attach state.
    pub cs_attach_state: u8,
    /// The packet-switched attach state.
    pub ps_attach_state: u8,
    /// The selected network type: 0 unknown, 1 3GPP2, 2 3GPP.
    pub selected_network: u8,
    /// The radio interfaces in service, as QMI radio interface codes.
    pub radio_interfaces: Vec<u8>,
}

impl ServingSystem {
    /// Decodes the value of TLV `0x01`.
    ///
    /// # Errors
    /// [`nj_core::BridgeError::Truncated`] when the value is shorter than its fields and its
    /// count promise.
    pub fn decode(value: &[u8]) -> Result<Self, QmiError> {
        let mut r = Reader::new(value, "nas serving system tlv");
        let registration_state = r.u8()?;
        let cs_attach_state = r.u8()?;
        let ps_attach_state = r.u8()?;
        let selected_network = r.u8()?;
        let count = usize::from(r.u8()?);
        let radio_interfaces = r.bytes(count)?.to_vec();
        Ok(Self {
            registration_state,
            cs_attach_state,
            ps_attach_state,
            selected_network,
            radio_interfaces,
        })
    }
}

/// TLV `0x12`: the network the modem is on now.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct CurrentPlmn {
    /// The mobile country code.
    pub mcc: u16,
    /// The mobile network code.
    pub mnc: u16,
    /// The network name bytes as the network sent them. The encoding is not checked.
    pub description: Vec<u8>,
}

impl CurrentPlmn {
    /// Decodes the value of TLV `0x12`.
    ///
    /// # Errors
    /// [`nj_core::BridgeError::Truncated`] when the value is shorter than its fields and its
    /// length promise.
    pub fn decode(value: &[u8]) -> Result<Self, QmiError> {
        let mut r = Reader::new(value, "nas current plmn tlv");
        let mcc = r.u16_le()?;
        let mnc = r.u16_le()?;
        let len = usize::from(r.u8()?);
        let description = r.bytes(len)?.to_vec();
        Ok(Self {
            mcc,
            mnc,
            description,
        })
    }
}

/// The ciphering facts of one radio (GSM or WCDMA) in a system-information message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub struct RadioCipherState {
    /// The service status code: 0 none, 1 limited, 2 available (full service), 3 limited
    /// regional, 4 power save. Other values are kept as they came.
    pub service_status: u8,
    /// The registered service domain (see the `SERVICE_DOMAIN_*` codes), or `None` when the
    /// system information TLV is missing or says that the domain is not valid.
    pub registered_domain: Option<u8>,
    /// The service domains that are ciphered now (see the `SERVICE_DOMAIN_*` codes), or `None`
    /// when the modem sent no cipher domain TLV for this radio.
    pub cipher_domain: Option<u8>,
}

/// The ciphering part of a system-information message: a `GetSystemInfo` response or a
/// system-information indication (message `0x004E`). Both use the same TLV numbers for the
/// fields read here.
///
/// A radio is present only when its service status TLV is present. The system information and
/// cipher domain TLVs of a radio without a service status are not used. A value shorter than
/// its fields is left out and counted in `malformed_optional`. Every other TLV is skipped and
/// counted in `unknown_tlvs` (the result TLV of a response is known and not counted), so a
/// firmware that adds a TLV never breaks the decoder. The decoder reads no cell identity, area
/// code or network code.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
#[non_exhaustive]
pub struct SystemInfoCipher {
    /// The GSM facts, when the message has a GSM service status.
    pub gsm: Option<RadioCipherState>,
    /// The WCDMA facts, when the message has a WCDMA service status.
    pub wcdma: Option<RadioCipherState>,
    /// The number of TLVs that the decoder does not read. They are skipped.
    pub unknown_tlvs: usize,
    /// The number of read TLVs that were too short to decode. They are left out.
    pub malformed_optional: usize,
}

/// The TLV types of the system information that the cipher decoder reads.
const KNOWN_SYSINFO_TLVS: [u8; 7] = [
    RESULT_TLV,
    SYSINFO_GSM_SERVICE_STATUS_TLV,
    SYSINFO_WCDMA_SERVICE_STATUS_TLV,
    SYSINFO_GSM_SYSTEM_INFO_TLV,
    SYSINFO_WCDMA_SYSTEM_INFO_TLV,
    SYSINFO_GSM_CIPHER_DOMAIN_TLV,
    SYSINFO_WCDMA_CIPHER_DOMAIN_TLV,
];

impl SystemInfoCipher {
    /// Decodes the TLV area of a system-information indication or `GetSystemInfo` response.
    ///
    /// # Errors
    /// A TLV area error from [`TlvList::parse`] (too long, truncated, duplicate type). A short
    /// value of a read TLV is not an error: it is left out and counted.
    pub fn decode(tlv_area: &[u8]) -> Result<Self, QmiError> {
        let tlvs = TlvList::parse(tlv_area)?;
        let mut malformed_optional = 0usize;
        let gsm = radio_cipher_state(
            &tlvs,
            [
                SYSINFO_GSM_SERVICE_STATUS_TLV,
                SYSINFO_GSM_SYSTEM_INFO_TLV,
                SYSINFO_GSM_CIPHER_DOMAIN_TLV,
            ],
            &mut malformed_optional,
        );
        let wcdma = radio_cipher_state(
            &tlvs,
            [
                SYSINFO_WCDMA_SERVICE_STATUS_TLV,
                SYSINFO_WCDMA_SYSTEM_INFO_TLV,
                SYSINFO_WCDMA_CIPHER_DOMAIN_TLV,
            ],
            &mut malformed_optional,
        );
        let unknown_tlvs = tlvs
            .iter()
            .filter(|(ty, _)| !KNOWN_SYSINFO_TLVS.contains(ty))
            .count();
        Ok(Self {
            gsm,
            wcdma,
            unknown_tlvs,
            malformed_optional,
        })
    }
}

/// The facts of one radio from its service status, system information and cipher domain TLVs.
/// Each short value adds one to `malformed`.
fn radio_cipher_state(
    tlvs: &TlvList,
    [status_tlv, info_tlv, cipher_tlv]: [u8; 3],
    malformed: &mut usize,
) -> Option<RadioCipherState> {
    let mut short = |present: bool| {
        if present {
            *malformed = malformed.saturating_add(1);
        }
    };
    // The service status sequence starts with the status byte; later fields are not read.
    let status = match tlvs.get(status_tlv) {
        None => None,
        Some(value) => {
            let first = value.first().copied();
            short(first.is_none());
            first
        }
    };
    // System information version 2 starts with "domain valid" (u8 boolean) and the domain.
    let registered_domain = match tlvs.get(info_tlv) {
        None => None,
        Some(value) => match (value.first(), value.get(1)) {
            (Some(&valid), Some(&domain)) => (valid != 0).then_some(domain),
            _ => {
                short(true);
                None
            }
        },
    };
    let cipher_domain = match tlvs.get(cipher_tlv) {
        None => None,
        Some(value) => {
            let first = value.first().copied();
            short(first.is_none());
            first
        }
    };
    Some(RadioCipherState {
        service_status: status?,
        registered_domain,
        cipher_domain,
    })
}

/// The serving system and the current network of an OK `GetServingSystem` response.
///
/// # Errors
/// [`QmiError::Failed`] when the result is not OK. A decode error when TLV `0x01` is missing
/// or a TLV is malformed. A missing TLV `0x12` gives `None`.
pub fn serving_system(
    resp: &QmiResponse,
) -> Result<(ServingSystem, Option<CurrentPlmn>), QmiError> {
    let ss = ServingSystem::decode(resp.required_tlv(SERVING_SYSTEM_TLV)?)?;
    let plmn = resp
        .tlv(CURRENT_PLMN_TLV)
        .map(CurrentPlmn::decode)
        .transpose()?;
    Ok((ss, plmn))
}
