//! The TLV rules of the QMI messages that the writer may send.
//!
//! The TLV area of a write request comes from the app over IPC, so it is untrusted. It is parsed
//! with the shared QMI TLV parser, which checks every length and refuses a TLV type that comes
//! two times. Each allowed message then has a fixed rule: the TLVs it must carry, the TLVs it may
//! carry and the values each one may have. A TLV that the rule does not name is refused, and so
//! is a value that the rule does not know. Unknown never reads as allowed.
//!
//! The TLV numbers and values follow the known QMI layout of the messages (the libqmi
//! definitions). They were not checked on a device.

use nj_qmi::{KNOWN_MUTATING, QmiService, TlvList, pdc, strict_tlvs};

use super::load_config::{self, ImageRefusal};
use crate::bans::Ban;

/// The QMI messages that a research write may send: every message of
/// [`nj_qmi::KNOWN_MUTATING`]. The research console sends the message that the user selects, so
/// the table does not narrow it to the messages that a NightJar feature sends. A message ID that
/// is not in the table is refused: the bridge cannot classify it, and a vendor message there could
/// write the IMEI.
pub const RESEARCH_QMI: &[(QmiService, u16, &str)] = KNOWN_MUTATING;

/// The row of a message on [`RESEARCH_QMI`], or `None` when it is not on the table.
pub fn research_message(service: u32, msg_id: u32) -> Option<(QmiService, u16, &'static str)> {
    let msg_id = u16::try_from(msg_id).ok()?;
    RESEARCH_QMI
        .iter()
        .copied()
        .find(|(known, id, _)| known.id() == service && *id == msg_id)
}

/// Why a research write is refused by its TLV area.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ResearchRefusal {
    /// The area is not allowed. A fixed text without request data.
    NotAllowed(&'static str),
    /// The area sets something that the one ban covers.
    Banned(Ban),
}

impl From<ImageRefusal> for ResearchRefusal {
    fn from(refusal: ImageRefusal) -> Self {
        match refusal {
            ImageRefusal::Banned(ban) => Self::Banned(ban),
            ImageRefusal::CannotCheck(why) => Self::NotAllowed(why),
        }
    }
}

/// Checks the TLV area of a research write. The structure only: the area must be whole TLVs, no
/// type twice, at most [`nj_qmi::MAX_TLV_AREA_LEN`] bytes. The bridge does not check the values:
/// the user sends the message to see what the modem does with it. The one exception is the PDC
/// `LoadConfig` image, which [`load_config`] checks against the IMEI ban.
///
/// # Errors
/// A [`ResearchRefusal`].
pub fn check_research_tlvs(
    service: QmiService,
    msg_id: u16,
    area: &[u8],
) -> Result<(), ResearchRefusal> {
    if strict_tlvs(area).is_none() {
        return Err(ResearchRefusal::NotAllowed("the QMI TLV area is malformed"));
    }
    if service == QmiService::Pdc && msg_id == load_config::LOAD_CONFIG {
        load_config::check_request(area)?;
    }
    Ok(())
}

/// NAS `SetSysSelPref`: the mode preference TLV, a `u16` bit mask of network types.
pub const SYS_SEL_PREF_MODE_PREF_TLV: u8 = 0x11;

/// NAS `SetSysSelPref`: the change duration TLV, one byte.
pub const SYS_SEL_PREF_CHANGE_DURATION_TLV: u8 = 0x17;

/// The known bits of the mode preference: CDMA 1x, EV-DO, GSM, UMTS, LTE, TD-SCDMA and 5G NR.
pub const MODE_PREF_KNOWN_BITS: u16 = 0x007F;

/// Change duration: the setting lasts until the next power cycle.
pub const CHANGE_DURATION_POWER_CYCLE: u8 = 0x00;

/// Change duration: the setting is permanent.
pub const CHANGE_DURATION_PERMANENT: u8 = 0x01;

/// Checks the TLV area of an allowed QMI message against its rule. `name` is the catalog name
/// of the message. A message without a rule is refused.
///
/// # Errors
/// A fixed reason, without request data, when the area does not follow the rule.
pub fn check_tlvs(service: QmiService, name: &str, area: &[u8]) -> Result<(), &'static str> {
    match (service, name) {
        (QmiService::Nas, "SetSysSelPref") => check_sys_sel_pref(area),
        (QmiService::Pdc, "SetSelectedConfig") => check_set_selected_config(area),
        _ => Err("the QMI message has no TLV rule"),
    }
}

/// PDC `SetSelectedConfig`: exactly one type-with-ID TLV for a software configuration with a
/// non-empty ID that fills the value. The token TLV and every other TLV are refused.
fn check_set_selected_config(area: &[u8]) -> Result<(), &'static str> {
    let tlvs = TlvList::parse(area).map_err(|_| "the QMI TLV area is malformed")?;
    for (ty, _) in tlvs.iter() {
        if ty != pdc::TYPE_WITH_ID_TLV {
            return Err("the QMI message carries a TLV that is not allowed");
        }
    }
    let value = tlvs
        .get(pdc::TYPE_WITH_ID_TLV)
        .ok_or("the QMI message has no configuration ID")?;
    let entry = pdc::parse_type_with_id(value).map_err(|_| "the configuration ID is not valid")?;
    if entry.config_type != pdc::ConfigType::Software {
        return Err("only a software configuration can be selected");
    }
    Ok(())
}

/// NAS `SetSysSelPref`: exactly a mode preference with known bits only and a known
/// change duration. Every other TLV is refused.
fn check_sys_sel_pref(area: &[u8]) -> Result<(), &'static str> {
    let tlvs = TlvList::parse(area).map_err(|_| "the QMI TLV area is malformed")?;
    for (ty, _) in tlvs.iter() {
        match ty {
            SYS_SEL_PREF_MODE_PREF_TLV | SYS_SEL_PREF_CHANGE_DURATION_TLV => {}
            _ => return Err("the QMI message carries a TLV that is not allowed"),
        }
    }
    let mode = tlvs
        .get(SYS_SEL_PREF_MODE_PREF_TLV)
        .ok_or("the QMI message has no mode preference")?;
    let mode = <[u8; 2]>::try_from(mode).map_err(|_| "the mode preference is not two bytes")?;
    let mode = u16::from_le_bytes(mode);
    if mode == 0 {
        return Err("the mode preference is empty");
    }
    if mode & !MODE_PREF_KNOWN_BITS != 0 {
        return Err("the mode preference has an unknown bit");
    }
    let duration = tlvs
        .get(SYS_SEL_PREF_CHANGE_DURATION_TLV)
        .ok_or("the QMI message has no change duration")?;
    match duration {
        [CHANGE_DURATION_POWER_CYCLE | CHANGE_DURATION_PERMANENT] => Ok(()),
        [_] => Err("the change duration is unknown"),
        _ => Err("the change duration is not one byte"),
    }
}
