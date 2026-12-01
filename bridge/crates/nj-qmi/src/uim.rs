//! User identity module service (UIM, service 11): file reads, card status and the decoders
//! for the SIM files that the detectors use.
//!
//! Every SIM file and every card status comes from the modem and is untrusted. Each decoder
//! checks every count and length against the remaining bytes.

use nj_core::{BridgeError, Transport};

use crate::catalog::{UIM_GET_CARD_STATUS, UIM_READ_RECORD, UIM_READ_TRANSPARENT};
use crate::client::QmiClient;
use crate::error::QmiError;
use crate::response::QmiResponse;
use crate::tlv::Tlv;
use crate::wire::Reader;

/// Indication: the card status changed.
pub const IND_STATUS_CHANGE: u16 = 0x0032;

/// Request TLV: the session.
pub const SESSION_TLV: u8 = 0x01;
/// Request TLV: the file.
pub const FILE_TLV: u8 = 0x02;
/// Request TLV: the read range (transparent) or the record (record read).
pub const READ_INFO_TLV: u8 = 0x03;
/// Response TLV: the status words from the card.
pub const CARD_RESULT_TLV: u8 = 0x10;
/// Response TLV: the bytes that were read.
pub const READ_RESULT_TLV: u8 = 0x11;
/// Response TLV of `GetCardStatus`: the card status.
pub const CARD_STATUS_TLV: u8 = 0x10;

/// The most path elements a file path can have. A SIM path is never deeper than this.
pub const MAX_PATH_DEPTH: usize = 8;

/// The longest application ID in bytes (ISO/IEC 7816-4).
pub const MAX_AID_LEN: usize = 16;

/// The session a UIM request uses.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum UimSession {
    /// The provisioning session of the first SIM (session type 0).
    PrimaryGw,
    /// The provisioning session of the second SIM (session type 2).
    SecondaryGw,
    /// The provisioning session of the third SIM (session type 10).
    TertiaryGw,
    /// The card session of slot 1 (session type 6).
    CardSlot1,
    /// The card session of slot 2 (session type 7).
    CardSlot2,
}

impl UimSession {
    /// The session type byte.
    pub const fn session_type(self) -> u8 {
        match self {
            Self::PrimaryGw => 0,
            Self::SecondaryGw => 2,
            Self::TertiaryGw => 10,
            Self::CardSlot1 => 6,
            Self::CardSlot2 => 7,
        }
    }
}

/// A SIM elementary file: its file ID and the path of dedicated files above it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct UimFile {
    /// The file ID, for example `0x6F62`.
    pub file_id: u16,
    path: [u16; MAX_PATH_DEPTH],
    depth: usize,
}

impl UimFile {
    /// Makes a file. The path lists the dedicated files from the master file down, for
    /// example `[0x3F00, 0x7FFF]` for a file in the USIM application.
    ///
    /// # Errors
    /// [`BridgeError::TooLong`] when the path has more than [`MAX_PATH_DEPTH`] elements.
    pub fn new(file_id: u16, path: &[u16]) -> Result<Self, BridgeError> {
        if path.len() > MAX_PATH_DEPTH {
            return Err(BridgeError::TooLong {
                what: "uim file path",
                len: path.len(),
                limit: MAX_PATH_DEPTH,
            });
        }
        let mut out = [0_u16; MAX_PATH_DEPTH];
        for (slot, id) in out.iter_mut().zip(path) {
            *slot = *id;
        }
        Ok(Self {
            file_id,
            path: out,
            depth: path.len(),
        })
    }

    /// The path elements.
    pub fn path(&self) -> &[u16] {
        self.path.get(..self.depth).unwrap_or(&[])
    }

    /// The value of the file TLV: `u16 file_id | u8 path_len | path`, with each path element
    /// as a little-endian u16.
    pub fn tlv_value(&self) -> Vec<u8> {
        let path = self.path();
        let mut out = Vec::with_capacity(path.len().saturating_mul(2).saturating_add(3));
        out.extend_from_slice(&self.file_id.to_le_bytes());
        // At most 8 elements, so at most 16 bytes.
        out.push(u8::try_from(path.len().saturating_mul(2)).unwrap_or(u8::MAX));
        for id in path {
            out.extend_from_slice(&id.to_le_bytes());
        }
        out
    }
}

/// `EF_HPLMNwAcT` (`6F62`) in the USIM application: the home networks with their access
/// technologies.
pub fn ef_hplmn_wact() -> UimFile {
    UimFile {
        file_id: 0x6F62,
        path: [0x3F00, 0x7FFF, 0, 0, 0, 0, 0, 0],
        depth: 2,
    }
}

/// `EF_SUCI_Calc_Info` (`4F07`) in the 5GS folder of the USIM application: the SUCI
/// protection schemes and home network public keys.
pub fn ef_suci_calc_info() -> UimFile {
    UimFile {
        file_id: 0x4F07,
        path: [0x3F00, 0x7FFF, 0x5FC0, 0, 0, 0, 0, 0],
        depth: 3,
    }
}

/// The value of the session TLV: `u8 session_type | u8 aid_len | aid`.
///
/// # Errors
/// [`BridgeError::TooLong`] when the application ID is longer than [`MAX_AID_LEN`].
pub fn session_tlv_value(session: UimSession, aid: &[u8]) -> Result<Vec<u8>, BridgeError> {
    if aid.len() > MAX_AID_LEN {
        return Err(BridgeError::TooLong {
            what: "uim application id",
            len: aid.len(),
            limit: MAX_AID_LEN,
        });
    }
    let mut out = Vec::with_capacity(aid.len().saturating_add(2));
    out.push(session.session_type());
    out.push(u8::try_from(aid.len()).unwrap_or(u8::MAX));
    out.extend_from_slice(aid);
    Ok(out)
}

/// Reads `length` bytes from `offset` of a transparent file. Length 0 reads the whole file.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn read_transparent<T: Transport>(
    client: &mut QmiClient<T>,
    session: UimSession,
    file: &UimFile,
    offset: u16,
    length: u16,
) -> Result<QmiResponse, QmiError> {
    let session_value = session_tlv_value(session, &[])?;
    let file_value = file.tlv_value();
    let read_info = range_value(offset, length);
    client.request(
        UIM_READ_TRANSPARENT,
        &[
            Tlv::new(SESSION_TLV, &session_value),
            Tlv::new(FILE_TLV, &file_value),
            Tlv::new(READ_INFO_TLV, &read_info),
        ],
    )
}

/// Reads one record of a linear-fixed file. `length` 0 reads the whole record.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn read_record<T: Transport>(
    client: &mut QmiClient<T>,
    session: UimSession,
    file: &UimFile,
    record: u16,
    length: u16,
) -> Result<QmiResponse, QmiError> {
    let session_value = session_tlv_value(session, &[])?;
    let file_value = file.tlv_value();
    let record_info = range_value(record, length);
    client.request(
        UIM_READ_RECORD,
        &[
            Tlv::new(SESSION_TLV, &session_value),
            Tlv::new(FILE_TLV, &file_value),
            Tlv::new(READ_INFO_TLV, &record_info),
        ],
    )
}

/// `u16 first | u16 length`, both little-endian.
fn range_value(first: u16, length: u16) -> [u8; 4] {
    let [a, b] = first.to_le_bytes();
    let [c, d] = length.to_le_bytes();
    [a, b, c, d]
}

/// Sends `GetCardStatus` and waits for the response.
///
/// # Errors
/// See [`QmiClient::request`].
pub fn get_card_status<T: Transport>(client: &mut QmiClient<T>) -> Result<QmiResponse, QmiError> {
    client.request(UIM_GET_CARD_STATUS, &[])
}

/// The result of a file read.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct ReadResult {
    /// The status words from the card, when the response has them.
    pub status_words: Option<(u8, u8)>,
    /// The bytes that were read.
    pub data: Vec<u8>,
}

impl ReadResult {
    /// Decodes the read result of an OK `ReadTransparent` or `ReadRecord` response.
    ///
    /// # Errors
    /// - [`QmiError::Failed`] when the result is not OK.
    /// - [`BridgeError::Malformed`] when the read-result TLV is missing, its length field
    ///   does not match its bytes, or the card-result TLV is not 2 bytes.
    pub fn from_response(resp: &QmiResponse) -> Result<Self, QmiError> {
        let value = resp.required_tlv(READ_RESULT_TLV)?;
        let mut r = Reader::new(value, "uim read result tlv");
        let len = usize::from(r.u16_le()?);
        let data = r.bytes(len)?.to_vec();
        if !r.is_empty() {
            return Err(malformed("uim read result tlv", "bytes after the data"));
        }
        let status_words = match resp.tlv(CARD_RESULT_TLV) {
            None => None,
            Some([sw1, sw2]) => Some((*sw1, *sw2)),
            Some(_) => return Err(malformed("uim card result tlv", "length is not 2")),
        };
        Ok(Self { status_words, data })
    }
}

/// One network from `EF_HPLMNwAcT`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct PlmnWithAct {
    /// The mobile country code, three digits.
    pub mcc: u16,
    /// The mobile network code.
    pub mnc: u16,
    /// The number of MNC digits, 2 or 3.
    pub mnc_digits: u8,
    /// The access technology bits, first byte high (TS 31.102).
    pub act: u16,
}

impl PlmnWithAct {
    /// UTRAN is selected.
    pub fn has_utran(&self) -> bool {
        self.act & 0x8000 != 0
    }

    /// E-UTRAN is selected.
    pub fn has_eutran(&self) -> bool {
        self.act & 0x4000 != 0
    }

    /// NG-RAN is selected.
    pub fn has_ngran(&self) -> bool {
        self.act & 0x0800 != 0
    }

    /// GSM is selected.
    pub fn has_gsm(&self) -> bool {
        self.act & 0x0080 != 0
    }
}

/// The networks of `EF_HPLMNwAcT`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct HplmnList {
    /// The networks in file order. Unused entries are left out.
    pub entries: Vec<PlmnWithAct>,
    /// The number of entries with digits that are not valid BCD. They are left out.
    pub invalid: usize,
}

/// Decodes `EF_HPLMNwAcT`: 5-byte entries of a 3-byte PLMN and 2 bytes of access technology.
///
/// Entries that start with `FF FF FF` are unused and skipped.
///
/// # Errors
/// [`BridgeError::Malformed`] when the length is not a multiple of 5.
pub fn decode_hplmn_wact(data: &[u8]) -> Result<HplmnList, BridgeError> {
    let (entries, rest) = data.as_chunks::<5>();
    if !rest.is_empty() {
        return Err(BridgeError::Malformed {
            what: "ef hplmnwact",
            detail: "length is not a multiple of 5",
        });
    }
    let mut out = HplmnList::default();
    for &[b0, b1, b2, a0, a1] in entries {
        if b0 == 0xFF && b1 == 0xFF && b2 == 0xFF {
            continue;
        }
        match decode_plmn([b0, b1, b2]) {
            Some((mcc, mnc, mnc_digits)) => out.entries.push(PlmnWithAct {
                mcc,
                mnc,
                mnc_digits,
                act: u16::from_be_bytes([a0, a1]),
            }),
            None => out.invalid = out.invalid.saturating_add(1),
        }
    }
    Ok(out)
}

/// Decodes a 3-byte BCD PLMN (TS 24.008): returns MCC, MNC and the number of MNC digits.
pub fn decode_plmn(b: [u8; 3]) -> Option<(u16, u16, u8)> {
    let [b0, b1, b2] = b;
    let mcc1 = b0 & 0x0F;
    let mcc2 = b0.wrapping_shr(4);
    let mcc3 = b1 & 0x0F;
    let mnc3 = b1.wrapping_shr(4);
    let mnc1 = b2 & 0x0F;
    let mnc2 = b2.wrapping_shr(4);
    if [mcc1, mcc2, mcc3, mnc1, mnc2].iter().any(|d| *d > 9) {
        return None;
    }
    let mcc = digits(&[mcc1, mcc2, mcc3]);
    if mnc3 == 0x0F {
        return Some((mcc, digits(&[mnc1, mnc2]), 2));
    }
    if mnc3 > 9 {
        return None;
    }
    Some((mcc, digits(&[mnc1, mnc2, mnc3]), 3))
}

/// Joins at most three decimal digits into a number. Three digits are at most 999, so no step
/// can overflow a u16.
fn digits(ds: &[u8]) -> u16 {
    ds.iter().fold(0_u16, |acc, d| {
        acc.saturating_mul(10).saturating_add(u16::from(*d))
    })
}

/// The SUCI protection scheme of the null scheme (no protection, the identity is sent in
/// clear).
pub const SUCI_NULL_SCHEME: u8 = 0;

/// The content of `EF_SUCI_Calc_Info` (TS 31.102).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct SuciCalcInfo {
    /// `(protection scheme, key index)` pairs in priority order.
    pub schemes: Vec<(u8, u8)>,
    /// `(key identifier, public key)` pairs in file order.
    pub keys: Vec<(u8, Vec<u8>)>,
}

impl SuciCalcInfo {
    /// True when the SIM allows only the null scheme: the list is empty or every scheme is the
    /// null scheme. The identity is then sent without protection.
    pub fn null_scheme_only(&self) -> bool {
        self.schemes.iter().all(|(s, _)| *s == SUCI_NULL_SCHEME)
    }
}

/// The tag of the protection scheme list.
const SUCI_SCHEME_LIST_TAG: u8 = 0xA0;
/// The tag of the home network public key list.
const SUCI_KEY_LIST_TAG: u8 = 0xA1;
/// The tag of a home network public key identifier.
const SUCI_KEY_ID_TAG: u8 = 0x80;
/// The tag of a home network public key.
const SUCI_KEY_TAG: u8 = 0x81;

/// Decodes `EF_SUCI_Calc_Info`.
///
/// The file is a list of BER-TLV objects. Unknown tags are skipped. A `FF` tag starts the
/// unused padding at the end of the file.
///
/// # Errors
/// [`BridgeError::Truncated`] or [`BridgeError::Malformed`] when a length goes past its
/// object, the scheme list has an odd length, or a key comes without its identifier.
pub fn decode_suci_calc_info(data: &[u8]) -> Result<SuciCalcInfo, BridgeError> {
    let mut out = SuciCalcInfo::default();
    let mut r = Reader::new(data, "ef suci calc info");
    while !r.is_empty() {
        let tag = r.u8()?;
        if tag == 0xFF {
            break;
        }
        let len = ber_len(&mut r)?;
        let value = r.bytes(len)?;
        match tag {
            SUCI_SCHEME_LIST_TAG => {
                let (pairs, rest) = value.as_chunks::<2>();
                if !rest.is_empty() {
                    return Err(BridgeError::Malformed {
                        what: "suci scheme list",
                        detail: "odd length",
                    });
                }
                for &[scheme, key_index] in pairs {
                    out.schemes.push((scheme, key_index));
                }
            }
            SUCI_KEY_LIST_TAG => decode_key_list(value, &mut out.keys)?,
            _ => {}
        }
    }
    Ok(out)
}

fn decode_key_list(value: &[u8], keys: &mut Vec<(u8, Vec<u8>)>) -> Result<(), BridgeError> {
    let mut r = Reader::new(value, "suci key list");
    let mut pending_id: Option<u8> = None;
    while !r.is_empty() {
        let tag = r.u8()?;
        let len = ber_len(&mut r)?;
        let v = r.bytes(len)?;
        match tag {
            SUCI_KEY_ID_TAG => {
                let &[id] = v else {
                    return Err(BridgeError::Malformed {
                        what: "suci key identifier",
                        detail: "length is not 1",
                    });
                };
                pending_id = Some(id);
            }
            SUCI_KEY_TAG => {
                let id = pending_id.take().ok_or(BridgeError::Malformed {
                    what: "suci key list",
                    detail: "key without identifier",
                })?;
                keys.push((id, v.to_vec()));
            }
            _ => {}
        }
    }
    Ok(())
}

/// Reads a BER length: one byte below `0x80`, or `0x81 xx`, or `0x82 xx xx`.
fn ber_len(r: &mut Reader<'_>) -> Result<usize, BridgeError> {
    match r.u8()? {
        n @ 0..=0x7F => Ok(usize::from(n)),
        0x81 => Ok(usize::from(r.u8()?)),
        0x82 => Ok(usize::from(r.u16_be()?)),
        _ => Err(BridgeError::Malformed {
            what: "ber length",
            detail: "unsupported length form",
        }),
    }
}

/// The largest number of cards or applications a card status may list.
pub const MAX_CARD_STATUS_ENTRIES: usize = 16;

/// One application on a card.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct CardApp {
    /// The application type: 1 SIM, 2 USIM, 3 RUIM, 4 CSIM, 5 ISIM.
    pub app_type: u8,
    /// The application state: 7 is ready.
    pub app_state: u8,
    /// The personalization state.
    pub perso_state: u8,
    /// The application ID.
    pub aid: Vec<u8>,
    /// The PIN1 state.
    pub pin1_state: u8,
}

/// One card.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct Card {
    /// The card state: 0 absent, 1 present, 2 error.
    pub card_state: u8,
    /// The error code when the card state is error.
    pub error_code: u8,
    /// The applications on the card.
    pub apps: Vec<CardApp>,
}

/// The card status of `GetCardStatus` (TLV `0x10`).
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct CardStatus {
    /// The card and application index of the first SIM's provisioning session.
    pub index_gw_primary: u16,
    /// The card and application index of the second SIM's provisioning session.
    pub index_gw_secondary: u16,
    /// The cards.
    pub cards: Vec<Card>,
}

impl CardStatus {
    /// Decodes the value of the card status TLV.
    ///
    /// # Errors
    /// [`BridgeError::Truncated`] when a count or length goes past the value, and
    /// [`BridgeError::TooLong`] when a count is over [`MAX_CARD_STATUS_ENTRIES`] or an
    /// application ID is over [`MAX_AID_LEN`].
    pub fn decode(value: &[u8]) -> Result<Self, BridgeError> {
        let mut r = Reader::new(value, "uim card status tlv");
        let index_gw_primary = r.u16_le()?;
        let _index_1x_primary = r.u16_le()?;
        let index_gw_secondary = r.u16_le()?;
        let _index_1x_secondary = r.u16_le()?;
        let card_count = bounded_count(&mut r, "uim card count", MAX_CARD_STATUS_ENTRIES)?;
        let mut cards = Vec::with_capacity(card_count);
        for _ in 0..card_count {
            let card_state = r.u8()?;
            let _upin_state = r.u8()?;
            let _upin_retries = r.u8()?;
            let _upuk_retries = r.u8()?;
            let error_code = r.u8()?;
            let app_count = bounded_count(&mut r, "uim app count", MAX_CARD_STATUS_ENTRIES)?;
            let mut apps = Vec::with_capacity(app_count);
            for _ in 0..app_count {
                let app_type = r.u8()?;
                let app_state = r.u8()?;
                let perso_state = r.u8()?;
                let _perso_feature = r.u8()?;
                let _perso_retries = r.u8()?;
                let _perso_unblock_retries = r.u8()?;
                let aid_len = bounded_count(&mut r, "uim application id", MAX_AID_LEN)?;
                let aid = r.bytes(aid_len)?.to_vec();
                let _upin_replaces_pin1 = r.u8()?;
                let pin1_state = r.u8()?;
                // PIN1 retries, PUK1 retries, PIN2 state, PIN2 retries, PUK2 retries.
                r.bytes(5)?;
                apps.push(CardApp {
                    app_type,
                    app_state,
                    perso_state,
                    aid,
                    pin1_state,
                });
            }
            cards.push(Card {
                card_state,
                error_code,
                apps,
            });
        }
        Ok(Self {
            index_gw_primary,
            index_gw_secondary,
            cards,
        })
    }

    /// Decodes the card status of an OK `GetCardStatus` response.
    ///
    /// # Errors
    /// [`QmiError::Failed`] when the result is not OK, and a decode error when the TLV is
    /// missing or malformed.
    pub fn from_response(resp: &QmiResponse) -> Result<Self, QmiError> {
        Ok(Self::decode(resp.required_tlv(CARD_STATUS_TLV)?)?)
    }
}

fn bounded_count(
    r: &mut Reader<'_>,
    what: &'static str,
    limit: usize,
) -> Result<usize, BridgeError> {
    let n = usize::from(r.u8()?);
    if n > limit {
        return Err(BridgeError::TooLong {
            what,
            len: n,
            limit,
        });
    }
    Ok(n)
}

fn malformed(what: &'static str, detail: &'static str) -> QmiError {
    QmiError::Transport(BridgeError::Malformed { what, detail })
}
