//! Headers of over-the-air (OTA) signalling log packets.
//!
//! These layouts come from published open-source DIAG decoders. They are not
//! checked against device data: the reference phone sends its RRC and NAS
//! messages only as encrypted log frames, so no capture holds a plaintext
//! OTA packet. Tests use synthetic frames only.
//!
//! For a known layout the record gets the header fields and the raw PDU
//! bytes. A code or version whose layout is not known gives no fields and no
//! PDU: its header bytes would be read as PDU bytes. The decoder emits no
//! record for it and counts it per code. Every length field is checked
//! against the bytes that remain.
//!
//! Layouts (all little-endian):
//!
//! ```text
//! LTE RRC OTA 0xB0C0
//!   versions 2 3 4 6 7 8 13 22:  ver u8, rel u8, rel u8, rb u8, pci u16,
//!                                earfcn u16, sfn_subframe u16, pdu_type u8,
//!                                len u16, PDU
//!   versions 9 12:               the same with earfcn u32
//!   versions 15 16 19 20 24 25 26 27: earfcn u32 and a u32 SIB mask after
//!                                pdu_type, then len u16, PDU
//!   SFN = sfn_subframe >> 4; channel = pdu_type
//! LTE NAS EMM plain 0xB0EC 0xB0ED: ver u8, release u8 x3, PDU (the rest)
//! GSM RR signalling 0x512F:      channel u8 (bit 7 = direction), message
//!                                type u8, len u8, PDU
//! UMTS NAS OTA 0x713A:           direction u8, len u32, PDU
//! WCDMA RRC signalling 0x412F:   channel u8, rb u8, len u16, PDU
//! NR RRC OTA 0xB821, NR NAS 0xB80A 0xB80B: layout not known; the first
//!                                byte is the version
//! LTE RRC OTA 0xB0C0, versions not listed above: layout not known
//! ```

use nj_core::BridgeError;

use crate::bytes::{slice, u8_at, u16_at, u32_at};

/// LTE RRC OTA message.
pub const LTE_RRC_OTA: u16 = 0xB0C0;
/// LTE NAS EMM plain message, received.
pub const LTE_NAS_EMM_IN: u16 = 0xB0EC;
/// LTE NAS EMM plain message, sent.
pub const LTE_NAS_EMM_OUT: u16 = 0xB0ED;
/// NR RRC OTA message.
pub const NR_RRC_OTA: u16 = 0xB821;
/// NR NAS 5GMM plain message, received.
pub const NR_NAS_MM_IN: u16 = 0xB80A;
/// NR NAS 5GMM plain message, sent.
pub const NR_NAS_MM_OUT: u16 = 0xB80B;
/// GSM RR signalling message.
pub const GSM_RR_SIGNALLING: u16 = 0x512F;
/// UMTS NAS OTA message.
pub const UMTS_NAS_OTA: u16 = 0x713A;
/// WCDMA RRC signalling message.
pub const WCDMA_RRC_SIGNALLING: u16 = 0x412F;

/// Every OTA log code this module reads.
pub const OTA_CODES: [u16; 9] = [
    LTE_RRC_OTA,
    LTE_NAS_EMM_IN,
    LTE_NAS_EMM_OUT,
    NR_RRC_OTA,
    NR_NAS_MM_IN,
    NR_NAS_MM_OUT,
    GSM_RR_SIGNALLING,
    UMTS_NAS_OTA,
    WCDMA_RRC_SIGNALLING,
];

/// The header fields of one OTA packet and its PDU.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct OtaFields<'a> {
    /// The packet version, for formats that have one.
    pub version: Option<u8>,
    /// The logical channel type, or the PDU type for LTE RRC.
    pub channel: Option<u8>,
    /// The radio bearer ID.
    pub radio_bearer: Option<u8>,
    /// The physical cell ID.
    pub pci: Option<u16>,
    /// The channel number.
    pub arfcn: Option<u32>,
    /// The system frame number.
    pub sfn: Option<u16>,
    /// The raw PDU alone, without the header.
    pub pdu: &'a [u8],
}

/// The result of reading the OTA header of one payload.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Ota<'a> {
    /// The code is not an OTA code.
    NotOta,
    /// The layout is known: the header fields and the PDU alone.
    Known(OtaFields<'a>),
    /// The code, or the version of the code, has no known layout. No byte
    /// after the version is read, because header bytes would be read as PDU
    /// bytes.
    UnknownLayout {
        /// The first payload byte, where the format has a version there.
        version: Option<u8>,
    },
}

/// True when `code` is an OTA code this module reads.
pub fn is_ota_code(code: u16) -> bool {
    OTA_CODES.contains(&code)
}

/// Reads the OTA header of `payload`. Returns [`Ota::NotOta`] for a code that
/// is not an OTA code, [`Ota::UnknownLayout`] for a code or version without a
/// known layout, and an input error when a known layout does not fit the
/// payload (a header or length field passes the end, or bytes remain after
/// the PDU).
pub fn parse_ota(code: u16, payload: &[u8]) -> Result<Ota<'_>, BridgeError> {
    let fields = match code {
        LTE_RRC_OTA => return lte_rrc(payload),
        LTE_NAS_EMM_IN | LTE_NAS_EMM_OUT => lte_nas(payload)?,
        GSM_RR_SIGNALLING => gsm_rr(payload)?,
        UMTS_NAS_OTA => umts_nas(payload)?,
        WCDMA_RRC_SIGNALLING => wcdma_rrc(payload)?,
        NR_RRC_OTA | NR_NAS_MM_IN | NR_NAS_MM_OUT => return Ok(unknown_layout(payload)),
        _ => return Ok(Ota::NotOta),
    };
    Ok(Ota::Known(fields))
}

/// Field offsets of one LTE RRC header shape.
struct LteRrcLayout {
    /// True when the EARFCN is a u32, false for a u16.
    wide_arfcn: bool,
    /// Offset of the SFN and subframe u16.
    sfn_at: usize,
    /// Offset of the PDU type byte.
    pdu_type_at: usize,
    /// Offset of the PDU length u16.
    len_at: usize,
    /// Offset of the PDU.
    pdu_at: usize,
}

/// EARFCN u16, no SIB mask.
const LTE_RRC_SHORT: LteRrcLayout = LteRrcLayout {
    wide_arfcn: false,
    sfn_at: 8,
    pdu_type_at: 10,
    len_at: 11,
    pdu_at: 13,
};
/// EARFCN u32, no SIB mask.
const LTE_RRC_WIDE: LteRrcLayout = LteRrcLayout {
    wide_arfcn: true,
    sfn_at: 10,
    pdu_type_at: 12,
    len_at: 13,
    pdu_at: 15,
};
/// EARFCN u32 and a u32 SIB mask after the PDU type.
const LTE_RRC_WIDE_SIB_MASK: LteRrcLayout = LteRrcLayout {
    wide_arfcn: true,
    sfn_at: 10,
    pdu_type_at: 12,
    len_at: 17,
    pdu_at: 19,
};

fn lte_rrc_layout(version: u8) -> Option<&'static LteRrcLayout> {
    match version {
        2 | 3 | 4 | 6 | 7 | 8 | 13 | 22 => Some(&LTE_RRC_SHORT),
        9 | 12 => Some(&LTE_RRC_WIDE),
        15 | 16 | 19 | 20 | 24 | 25 | 26 | 27 => Some(&LTE_RRC_WIDE_SIB_MASK),
        _ => None,
    }
}

fn lte_rrc(payload: &[u8]) -> Result<Ota<'_>, BridgeError> {
    let need = |len: usize| truncated("LTE RRC header", len, payload.len());
    let version = u8_at(payload, 0).ok_or_else(|| need(1))?;
    let Some(layout) = lte_rrc_layout(version) else {
        return Ok(unknown_layout(payload));
    };
    let radio_bearer = u8_at(payload, 3).ok_or_else(|| need(layout.pdu_at))?;
    let pci = u16_at(payload, 4).ok_or_else(|| need(layout.pdu_at))?;
    let arfcn = if layout.wide_arfcn {
        u32_at(payload, 6)
    } else {
        u16_at(payload, 6).map(u32::from)
    }
    .ok_or_else(|| need(layout.pdu_at))?;
    let sfn_subframe = u16_at(payload, layout.sfn_at).ok_or_else(|| need(layout.pdu_at))?;
    let pdu_type = u8_at(payload, layout.pdu_type_at).ok_or_else(|| need(layout.pdu_at))?;
    let pdu_len = u16_at(payload, layout.len_at).ok_or_else(|| need(layout.pdu_at))?;
    let pdu = sized_pdu("LTE RRC PDU", payload, layout.pdu_at, usize::from(pdu_len))?;
    Ok(Ota::Known(OtaFields {
        version: Some(version),
        channel: Some(pdu_type),
        radio_bearer: Some(radio_bearer),
        pci: Some(pci),
        arfcn: Some(arfcn),
        sfn: sfn_subframe.checked_shr(4),
        pdu,
    }))
}

fn lte_nas(payload: &[u8]) -> Result<OtaFields<'_>, BridgeError> {
    const HEADER: usize = 4;
    let version = u8_at(payload, 0).ok_or_else(|| truncated("LTE NAS header", 1, payload.len()))?;
    let pdu = payload
        .get(HEADER..)
        .ok_or_else(|| truncated("LTE NAS header", HEADER, payload.len()))?;
    Ok(OtaFields {
        version: Some(version),
        pdu,
        ..OtaFields::default()
    })
}

fn gsm_rr(payload: &[u8]) -> Result<OtaFields<'_>, BridgeError> {
    const HEADER: usize = 3;
    let channel = u8_at(payload, 0).ok_or_else(|| truncated("GSM RR header", 1, payload.len()))?;
    let pdu_len =
        u8_at(payload, 2).ok_or_else(|| truncated("GSM RR header", HEADER, payload.len()))?;
    let pdu = sized_pdu("GSM RR PDU", payload, HEADER, usize::from(pdu_len))?;
    Ok(OtaFields {
        channel: Some(channel & 0x7F),
        pdu,
        ..OtaFields::default()
    })
}

fn umts_nas(payload: &[u8]) -> Result<OtaFields<'_>, BridgeError> {
    const HEADER: usize = 5;
    let pdu_len =
        u32_at(payload, 1).ok_or_else(|| truncated("UMTS NAS header", HEADER, payload.len()))?;
    let pdu_len = usize::try_from(pdu_len).unwrap_or(usize::MAX);
    let pdu = sized_pdu("UMTS NAS PDU", payload, HEADER, pdu_len)?;
    Ok(OtaFields {
        pdu,
        ..OtaFields::default()
    })
}

fn wcdma_rrc(payload: &[u8]) -> Result<OtaFields<'_>, BridgeError> {
    const HEADER: usize = 4;
    let need = |len: usize| truncated("WCDMA RRC header", len, payload.len());
    let channel = u8_at(payload, 0).ok_or_else(|| need(1))?;
    let radio_bearer = u8_at(payload, 1).ok_or_else(|| need(2))?;
    let pdu_len = u16_at(payload, 2).ok_or_else(|| need(HEADER))?;
    let pdu = sized_pdu("WCDMA RRC PDU", payload, HEADER, usize::from(pdu_len))?;
    Ok(OtaFields {
        channel: Some(channel),
        radio_bearer: Some(radio_bearer),
        pdu,
        ..OtaFields::default()
    })
}

/// A packet whose layout is not known: only the first byte, as the version.
fn unknown_layout(payload: &[u8]) -> Ota<'_> {
    Ota::UnknownLayout {
        version: u8_at(payload, 0),
    }
}

/// The `len` bytes at `offset`. The PDU must end exactly at the end of the
/// payload: a shorter payload is truncated, extra bytes are malformed.
fn sized_pdu<'a>(
    what: &'static str,
    payload: &'a [u8],
    offset: usize,
    len: usize,
) -> Result<&'a [u8], BridgeError> {
    let end = offset.checked_add(len).ok_or(BridgeError::Malformed {
        what,
        detail: "length overflows",
    })?;
    if payload.len() > end {
        return Err(BridgeError::Malformed {
            what,
            detail: "bytes after the end of the PDU",
        });
    }
    slice(payload, offset, len).ok_or_else(|| truncated(what, end, payload.len()))
}

fn truncated(what: &'static str, needed: usize, available: usize) -> BridgeError {
    BridgeError::Truncated {
        what,
        needed,
        available,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    fn fields(code: u16, payload: &[u8]) -> Result<OtaFields<'_>, String> {
        match parse_ota(code, payload) {
            Ok(Ota::Known(fields)) => Ok(fields),
            other => Err(format!("expected OTA fields, got {other:?}")),
        }
    }

    /// Synthetic LTE RRC header, short shape: version, release, release, rb,
    /// pci, earfcn u16, sfn_subframe, pdu type, length, PDU.
    fn lte_rrc_short(version: u8, pdu: &[u8]) -> Vec<u8> {
        let len = u16::try_from(pdu.len()).unwrap_or(u16::MAX);
        let mut payload = vec![version, 15, 0, 3];
        payload.extend_from_slice(&101u16.to_le_bytes());
        payload.extend_from_slice(&1850u16.to_le_bytes());
        payload.extend_from_slice(&0x0123u16.to_le_bytes());
        payload.push(7);
        payload.extend_from_slice(&len.to_le_bytes());
        payload.extend_from_slice(pdu);
        payload
    }

    fn lte_rrc_wide(version: u8, sib_mask: bool, pdu: &[u8]) -> Vec<u8> {
        let len = u16::try_from(pdu.len()).unwrap_or(u16::MAX);
        let mut payload = vec![version, 15, 0, 1];
        payload.extend_from_slice(&202u16.to_le_bytes());
        payload.extend_from_slice(&66_786u32.to_le_bytes());
        payload.extend_from_slice(&0x0FFFu16.to_le_bytes());
        payload.push(2);
        if sib_mask {
            payload.extend_from_slice(&0x0000_0004u32.to_le_bytes());
        }
        payload.extend_from_slice(&len.to_le_bytes());
        payload.extend_from_slice(pdu);
        payload
    }

    #[test]
    fn lte_rrc_short_shape_reads_every_field_and_the_pdu() -> TestResult {
        for version in [2, 3, 4, 6, 7, 8, 13, 22] {
            let payload = lte_rrc_short(version, &[0x40, 0x12, 0x9A]);
            let got = fields(LTE_RRC_OTA, &payload)?;
            assert_eq!(got.version, Some(version));
            assert_eq!(got.radio_bearer, Some(3));
            assert_eq!(got.pci, Some(101));
            assert_eq!(got.arfcn, Some(1850));
            assert_eq!(got.sfn, Some(0x012));
            assert_eq!(got.channel, Some(7));
            assert_eq!(got.pdu, &[0x40, 0x12, 0x9A]);
        }
        Ok(())
    }

    #[test]
    fn lte_rrc_wide_shapes_read_a_u32_earfcn() -> TestResult {
        for version in [9, 12] {
            let payload = lte_rrc_wide(version, false, &[1, 2]);
            let got = fields(LTE_RRC_OTA, &payload)?;
            assert_eq!(got.arfcn, Some(66_786));
            assert_eq!(got.pci, Some(202));
            assert_eq!(got.sfn, Some(0x0FF));
            assert_eq!(got.channel, Some(2));
            assert_eq!(got.pdu, &[1, 2]);
        }
        for version in [15, 16, 19, 20, 24, 25, 26, 27] {
            let payload = lte_rrc_wide(version, true, &[3]);
            let got = fields(LTE_RRC_OTA, &payload)?;
            assert_eq!(got.arfcn, Some(66_786));
            assert_eq!(got.radio_bearer, Some(1));
            assert_eq!(got.pdu, &[3]);
        }
        Ok(())
    }

    #[test]
    fn lte_rrc_unknown_version_gives_no_fields_and_no_pdu() {
        for version in [0, 1, 5, 10, 11, 14, 17, 18, 21, 23, 28, 0x63, 0xFF] {
            let payload = [version, 1, 2, 3, 4];
            assert_eq!(
                parse_ota(LTE_RRC_OTA, &payload).ok(),
                Some(Ota::UnknownLayout {
                    version: Some(version)
                }),
                "version {version}"
            );
            // A full-size header of a known shape is still not read.
            let shaped = lte_rrc_short(version, &[1, 2]);
            assert!(matches!(
                parse_ota(LTE_RRC_OTA, &shaped),
                Ok(Ota::UnknownLayout { .. })
            ));
        }
    }

    #[test]
    fn lte_rrc_empty_payload_is_truncated() {
        assert!(matches!(
            parse_ota(LTE_RRC_OTA, &[]),
            Err(BridgeError::Truncated { .. })
        ));
    }

    #[test]
    fn lte_rrc_length_must_match_the_payload() {
        let mut long = lte_rrc_short(2, &[1, 2, 3]);
        long.push(0);
        assert!(matches!(
            parse_ota(LTE_RRC_OTA, &long),
            Err(BridgeError::Malformed { .. })
        ));
        let mut short = lte_rrc_short(2, &[1, 2, 3]);
        short.pop();
        assert!(matches!(
            parse_ota(LTE_RRC_OTA, &short),
            Err(BridgeError::Truncated { .. })
        ));
        let header_only = lte_rrc_short(2, &[]);
        for cut in 0..header_only.len() {
            let part = header_only.get(..cut).unwrap_or_default();
            assert!(
                matches!(
                    parse_ota(LTE_RRC_OTA, part),
                    Err(BridgeError::Truncated { .. })
                ),
                "cut {cut}"
            );
        }
    }

    #[test]
    fn lte_nas_reads_the_version_and_the_pdu_after_four_bytes() -> TestResult {
        for code in [LTE_NAS_EMM_IN, LTE_NAS_EMM_OUT] {
            let got = fields(code, &[1, 9, 5, 0, 0x07, 0x41])?;
            assert_eq!(got.version, Some(1));
            assert_eq!(got.pdu, &[0x07, 0x41]);
        }
        assert!(matches!(
            parse_ota(LTE_NAS_EMM_IN, &[1, 9, 5]),
            Err(BridgeError::Truncated { .. })
        ));
        Ok(())
    }

    #[test]
    fn gsm_rr_reads_the_channel_without_the_direction_bit() -> TestResult {
        let got = fields(GSM_RR_SIGNALLING, &[0x81, 0x1B, 2, 0x06, 0x1B])?;
        assert_eq!(got.channel, Some(0x01));
        assert_eq!(got.version, None);
        assert_eq!(got.pdu, &[0x06, 0x1B]);
        assert!(matches!(
            parse_ota(GSM_RR_SIGNALLING, &[0x81, 0x1B, 3, 0x06, 0x1B]),
            Err(BridgeError::Truncated { .. })
        ));
        Ok(())
    }

    #[test]
    fn umts_nas_reads_a_u32_length() -> TestResult {
        let got = fields(UMTS_NAS_OTA, &[1, 2, 0, 0, 0, 0x05, 0x08])?;
        assert_eq!(got.pdu, &[0x05, 0x08]);
        assert!(matches!(
            parse_ota(UMTS_NAS_OTA, &[1, 0xFF, 0xFF, 0xFF, 0xFF, 0x05]),
            Err(BridgeError::Truncated { .. })
        ));
        Ok(())
    }

    #[test]
    fn wcdma_rrc_reads_channel_and_radio_bearer() -> TestResult {
        let got = fields(WCDMA_RRC_SIGNALLING, &[4, 2, 1, 0, 0xAB])?;
        assert_eq!(got.channel, Some(4));
        assert_eq!(got.radio_bearer, Some(2));
        assert_eq!(got.pdu, &[0xAB]);
        Ok(())
    }

    #[test]
    fn nr_codes_give_no_fields_and_no_pdu() {
        for code in [NR_RRC_OTA, NR_NAS_MM_IN, NR_NAS_MM_OUT] {
            assert_eq!(
                parse_ota(code, &[0x0E, 0, 1, 0, 0x7E]).ok(),
                Some(Ota::UnknownLayout {
                    version: Some(0x0E)
                })
            );
            assert_eq!(
                parse_ota(code, &[]).ok(),
                Some(Ota::UnknownLayout { version: None })
            );
        }
    }

    #[test]
    fn other_codes_are_not_ota() {
        assert!(matches!(parse_ota(0x1544, &[1, 2, 3]), Ok(Ota::NotOta)));
        assert!(!is_ota_code(0x184E));
        for code in OTA_CODES {
            assert!(is_ota_code(code));
        }
    }
}
