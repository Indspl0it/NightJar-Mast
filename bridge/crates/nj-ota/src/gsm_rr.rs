//! GSM RR subset decoder (TS 44.018): the ciphering mode command and the system information
//! messages that list neighbours.
//!
//! An RR message on a common channel may start with an L2 pseudo length octet. The decoder
//! passes it when the first octet is not the RR protocol discriminator but has the pseudo
//! length form (bits 2 and 1 = `01`).
//!
//! System information messages:
//!
//! - Type 2 and type 2bis: the neighbour cell description, a 16 octet frequency list. The
//!   decoder gives the number of ARFCNs in the list and the extension indication. The list is
//!   read in every format of TS 44.018 clause 10.5.2.1b: bit map 0, range 1024, 512, 256 and
//!   128, and variable bit map.
//! - Type 2ter: the neighbour cell description 2, with the same formats.
//! - Type 2quater: its presence only. It lists UTRAN and E-UTRAN neighbours, and the decoder
//!   does not read its rest octets.
//! - Type 3: the cell identity, the location area identification, and from the rest octets the
//!   indicators of type 2ter and type 2quater.
//!
//! The count of a range format is the origin ARFCN (for range 1024 the ARFCN 0 flag) plus every
//! W value before the first one that is zero. The decoder counts the ARFCNs and does not
//! compute their values.

use crate::OtaError;
use crate::bits::BitReader;
use crate::lte_rrc::Plmn;

/// The RR protocol discriminator, with the skip indicator 0.
const PD_RR: u8 = 0x06;

/// The message type of the ciphering mode command.
pub const CIPHERING_MODE_COMMAND: u8 = 0x35;
/// The message type of system information type 2.
pub const SYSTEM_INFORMATION_2: u8 = 0x1A;
/// The message type of system information type 2bis.
pub const SYSTEM_INFORMATION_2BIS: u8 = 0x02;
/// The message type of system information type 2ter.
pub const SYSTEM_INFORMATION_2TER: u8 = 0x03;
/// The message type of system information type 2quater.
pub const SYSTEM_INFORMATION_2QUATER: u8 = 0x07;
/// The message type of system information type 3.
pub const SYSTEM_INFORMATION_3: u8 = 0x1B;

/// The length of a neighbour cell description in octets.
const FREQUENCY_LIST_OCTETS: usize = 16;

/// The widths in bits of the W values of the range formats (TS 44.018 annex J).
const WIDTHS_1024: [u32; 16] = [10, 9, 9, 8, 8, 8, 8, 7, 7, 7, 7, 7, 7, 7, 7, 6];
const WIDTHS_512: [u32; 17] = [9, 8, 8, 7, 7, 7, 7, 6, 6, 6, 6, 6, 6, 6, 6, 5, 5];
const WIDTHS_256: [u32; 21] = [
    8, 7, 7, 6, 6, 6, 6, 5, 5, 5, 5, 5, 5, 5, 5, 4, 4, 4, 4, 4, 4,
];
const WIDTHS_128: [u32; 28] = [
    7, 6, 6, 5, 5, 5, 5, 4, 4, 4, 4, 4, 4, 4, 4, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
];

/// The neighbour frequency list of a system information message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrequencyList {
    /// The number of ARFCNs that the list names.
    pub arfcns: usize,
    /// The extension indication: true when the list is only a part of the BA list, so more
    /// frequencies come in the next message. Always false for type 2ter, which has none.
    pub part_of_ba: bool,
    /// The BA indication.
    pub ba_indication: bool,
}

/// System information type 3.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Si3 {
    /// The cell identity.
    pub cell_id: u16,
    /// The PLMN of the location area identification.
    pub plmn: Plmn,
    /// The location area code.
    pub lac: u16,
    /// True when the rest octets say that system information type 2ter is broadcast.
    pub si2ter_indicator: bool,
    /// True when the rest octets say that system information type 2quater is broadcast.
    pub si2quater_indicator: bool,
}

/// A system information message that the subset reads.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SystemInfo {
    /// Type 2.
    Si2(FrequencyList),
    /// Type 2bis.
    Si2bis(FrequencyList),
    /// Type 2ter.
    Si2ter(FrequencyList),
    /// Type 2quater. Its presence is the only fact.
    Si2quater,
    /// Type 3.
    Si3(Si3),
}

/// The decoded content of an RR message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RrBody {
    /// Ciphering mode command.
    CipheringModeCommand {
        /// True when the network starts ciphering.
        start_ciphering: bool,
        /// The A5 algorithm number when ciphering starts: 1 = A5/1 to 7 = A5/7. `None` when
        /// ciphering does not start.
        algorithm: Option<u8>,
        /// True when the network asks for the IMEISV in the ciphering mode complete.
        imeisv_requested: bool,
    },
    /// A system information message that lists neighbours or names the cell.
    SystemInfo(SystemInfo),
    /// A message that the subset does not extract.
    Other,
}

/// One decoded RR message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RrMessage {
    /// The message type.
    pub message_type: u8,
    /// The message name in the standard, or "other".
    pub name: &'static str,
    /// The content.
    pub body: RrBody,
}

const TRUNCATED: OtaError = OtaError::Malformed("the RR message ends inside a field");

/// Decodes one RR message.
pub fn decode(pdu: &[u8]) -> Result<RrMessage, OtaError> {
    let first = pdu.first().copied().ok_or(TRUNCATED)?;
    let message = if first & 0x0F != PD_RR && first & 0x03 == 0x01 {
        pdu.get(1..).ok_or(TRUNCATED)?
    } else {
        pdu
    };
    let discriminator = message.first().copied().ok_or(TRUNCATED)?;
    if discriminator & 0x0F != PD_RR {
        return Err(OtaError::Malformed("not an RR message"));
    }
    let message_type = message.get(1).copied().ok_or(TRUNCATED)?;
    let body = message.get(2..).ok_or(TRUNCATED)?;
    let info = |name: &'static str, info: SystemInfo| RrMessage {
        message_type,
        name,
        body: RrBody::SystemInfo(info),
    };
    match message_type {
        SYSTEM_INFORMATION_2 => Ok(info(
            "SystemInformationType2",
            SystemInfo::Si2(frequency_list(body, true)?),
        )),
        SYSTEM_INFORMATION_2BIS => Ok(info(
            "SystemInformationType2bis",
            SystemInfo::Si2bis(frequency_list(body, true)?),
        )),
        SYSTEM_INFORMATION_2TER => Ok(info(
            "SystemInformationType2ter",
            SystemInfo::Si2ter(frequency_list(body, false)?),
        )),
        SYSTEM_INFORMATION_2QUATER => {
            Ok(info("SystemInformationType2quater", SystemInfo::Si2quater))
        }
        SYSTEM_INFORMATION_3 => Ok(info("SystemInformationType3", SystemInfo::Si3(si3(body)?))),
        CIPHERING_MODE_COMMAND => ciphering_mode_command(message_type, body),
        _ => Ok(RrMessage {
            message_type,
            name: "other",
            body: RrBody::Other,
        }),
    }
}

fn ciphering_mode_command(message_type: u8, body: &[u8]) -> Result<RrMessage, OtaError> {
    // Ciphering mode setting (bits 4 to 1) and cipher response (bits 8 to 5) share one octet.
    let setting = body.first().copied().ok_or(TRUNCATED)?;
    let start_ciphering = setting & 0x01 == 0x01;
    let algorithm_id = setting.wrapping_shr(1) & 0x07;
    // Algorithm identifier 0 to 6 means A5/1 to A5/7. The value 7 is reserved.
    let algorithm = if !start_ciphering {
        None
    } else if algorithm_id == 7 {
        return Err(OtaError::Malformed("reserved A5 algorithm identifier"));
    } else {
        Some(algorithm_id.saturating_add(1))
    };
    Ok(RrMessage {
        message_type,
        name: "CipheringModeCommand",
        body: RrBody::CipheringModeCommand {
            start_ciphering,
            algorithm,
            imeisv_requested: setting & 0x10 == 0x10,
        },
    })
}

/// Reads the neighbour cell description at the start of `body`. `with_extension` is true for
/// the description of type 2 and 2bis (format bits 8 and 7, then the extension and BA
/// indications) and false for the description 2 of type 2ter (format bit 8, two multiband
/// bits, then the BA indication).
fn frequency_list(body: &[u8], with_extension: bool) -> Result<FrequencyList, OtaError> {
    let octets = body.get(..FREQUENCY_LIST_OCTETS).ok_or(TRUNCATED)?;
    let mut r = BitReader::new(octets);
    let (bitmap0, part_of_ba) = if with_extension {
        let format = r.bits(2)?;
        let part_of_ba = r.bit()?;
        (
            match format {
                0 => true,
                2 => false,
                _ => return Err(OtaError::Unsupported("frequency list format")),
            },
            part_of_ba,
        )
    } else {
        let alternative = r.bit()?;
        r.skip(2)?; // multiband reporting
        (!alternative, false)
    };
    let ba_indication = r.bit()?;
    let arfcns = if bitmap0 {
        count_ones(&mut r, 124)?
    } else {
        range_or_variable(&mut r)?
    };
    Ok(FrequencyList {
        arfcns,
        part_of_ba,
        ba_indication,
    })
}

/// Counts the bits that are set in the next `n` bits.
fn count_ones(r: &mut BitReader<'_>, n: usize) -> Result<usize, OtaError> {
    let mut count = 0usize;
    for _ in 0..n {
        if r.bit()? {
            count = count.saturating_add(1);
        }
    }
    Ok(count)
}

/// The formats that start with the format extension bit: range 1024, and the group of range
/// 512, 256, 128 and variable bit map.
fn range_or_variable(r: &mut BitReader<'_>) -> Result<usize, OtaError> {
    if !r.bit()? {
        // Range 1024: the flag of ARFCN 0, then the W values.
        let arfcn_zero = usize::from(r.bit()?);
        return Ok(arfcn_zero.saturating_add(count_w(r, &WIDTHS_1024)?));
    }
    let kind = r.bits(2)?;
    r.skip(10)?; // the origin ARFCN: one ARFCN of the list
    let rest = match kind {
        0 => count_w(r, &WIDTHS_512)?,
        1 => count_w(r, &WIDTHS_256)?,
        2 => count_w(r, &WIDTHS_128)?,
        _ => {
            let remaining = r.remaining();
            count_ones(r, remaining)?
        }
    };
    Ok(rest.saturating_add(1))
}

/// Counts the W values that come before the first zero. A value that does not fit in the bits
/// that remain ends the list.
fn count_w(r: &mut BitReader<'_>, widths: &[u32]) -> Result<usize, OtaError> {
    let mut count = 0usize;
    for width in widths {
        let wide = usize::try_from(*width).unwrap_or(usize::MAX);
        if r.remaining() < wide {
            break;
        }
        if r.bits(*width)? == 0 {
            break;
        }
        count = count.saturating_add(1);
    }
    Ok(count)
}

/// The octets of system information type 3 before the rest octets: cell identity (2), location
/// area identification (5), control channel description (3), cell options (1), cell selection
/// parameters (2), RACH control parameters (3).
const SI3_FIXED_OCTETS: usize = 16;

fn si3(body: &[u8]) -> Result<Si3, OtaError> {
    let octet = |at: usize| body.get(at).copied().ok_or(TRUNCATED);
    let cell_id = u16::from_be_bytes([octet(0)?, octet(1)?]);
    // The location area identification: MCC digit 2 and 1, MNC digit 3 and MCC digit 3, MNC
    // digit 2 and 1, then the location area code.
    let (d21, d3m3, d21n) = (octet(2)?, octet(3)?, octet(4)?);
    let lac = u16::from_be_bytes([octet(5)?, octet(6)?]);
    let plmn = Plmn {
        mcc: Some([d21 & 0x0F, d21.wrapping_shr(4), d3m3 & 0x0F]),
        mnc: {
            let third = d3m3.wrapping_shr(4);
            let mut mnc = vec![d21n & 0x0F, d21n.wrapping_shr(4)];
            // The third MNC digit 0xF means a two digit MNC.
            if third != 0x0F {
                mnc.push(third);
            }
            mnc
        },
    };
    let digits_ok = plmn.mcc.iter().flatten().all(|d| *d <= 9) && plmn.mnc.iter().all(|d| *d <= 9);
    if !digits_ok {
        return Err(OtaError::Malformed("invalid digit in the location area"));
    }
    let rest = body.get(SI3_FIXED_OCTETS..).ok_or(TRUNCATED)?;
    let (si2ter_indicator, si2quater_indicator) = si3_indicators(rest);
    Ok(Si3 {
        cell_id,
        plmn,
        lac,
        si2ter_indicator,
        si2quater_indicator,
    })
}

/// The padding pattern of rest octets: `0x2B` repeated. An "L" bit equals the padding bit at
/// its place, and an "H" bit is the opposite.
const PADDING: u8 = 0x2B;

/// Reads the L and H bits of the rest octets of system information type 3 (TS 44.018 clause
/// 10.5.2.34) up to the type 2ter and type 2quater indicators. A bit past the end of the rest
/// octets reads as "L", which means that the item is absent.
fn si3_indicators(rest: &[u8]) -> (bool, bool) {
    let high = |at: usize| -> bool {
        let byte = rest.get(at.checked_div(8).unwrap_or(0)).copied();
        let shift = 7u32.saturating_sub(u32::try_from(at.checked_rem(8).unwrap_or(0)).unwrap_or(0));
        match byte {
            Some(byte) => {
                let bit = byte.checked_shr(shift).unwrap_or(0) & 1;
                let pad = PADDING.checked_shr(shift).unwrap_or(0) & 1;
                bit != pad
            }
            None => false,
        }
    };
    let mut at = 0usize;
    // Selection parameters (15 bits) and power offset (2 bits): present when "H".
    for payload in [15usize, 2] {
        if high(at) {
            at = at.saturating_add(payload);
        }
        at = at.saturating_add(1);
    }
    let si2ter = high(at);
    at = at.saturating_add(1);
    // Early classmark sending control: no payload.
    at = at.saturating_add(1);
    // Scheduling if and where (3 bits) and GPRS indicator (4 bits).
    for payload in [3usize, 4] {
        if high(at) {
            at = at.saturating_add(payload);
        }
        at = at.saturating_add(1);
    }
    // 3G early classmark sending restriction: no payload.
    at = at.saturating_add(1);
    let si2quater = high(at);
    (si2ter, si2quater)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A 16 octet frequency list with the given leading bits, all other bits zero.
    fn list(bits: &str) -> Vec<u8> {
        let mut out = vec![0u8; FREQUENCY_LIST_OCTETS];
        for (index, ch) in bits.chars().filter(|c| *c == '0' || *c == '1').enumerate() {
            if ch == '1' {
                let byte = index.checked_div(8).unwrap_or(0);
                let bit = 7usize.saturating_sub(index.checked_rem(8).unwrap_or(0));
                if let Some(slot) = out.get_mut(byte) {
                    *slot |= 1u8.wrapping_shl(u32::try_from(bit).unwrap_or(0));
                }
            }
        }
        out
    }

    /// A type 2 message around `list`.
    fn si2(list: &[u8]) -> Vec<u8> {
        let mut out = vec![0x59, 0x06, SYSTEM_INFORMATION_2];
        out.extend_from_slice(list);
        out.extend_from_slice(&[0xFF, 0x00, 0x00, 0x00]);
        out
    }

    fn count_of(message: &[u8]) -> Result<FrequencyList, OtaError> {
        match decode(message)?.body {
            RrBody::SystemInfo(
                SystemInfo::Si2(l) | SystemInfo::Si2bis(l) | SystemInfo::Si2ter(l),
            ) => Ok(l),
            _ => Err(OtaError::Malformed("not a list")),
        }
    }

    #[test]
    fn ciphering_mode_command() -> Result<(), OtaError> {
        let message = decode(&[0x06, 0x35, 0x13])?;
        assert_eq!(
            message.body,
            RrBody::CipheringModeCommand {
                start_ciphering: true,
                algorithm: Some(2),
                imeisv_requested: true,
            }
        );
        // With an L2 pseudo length octet in front.
        let message = decode(&[0x09, 0x06, 0x35, 0x00])?;
        assert_eq!(
            message.body,
            RrBody::CipheringModeCommand {
                start_ciphering: false,
                algorithm: None,
                imeisv_requested: false,
            }
        );
        Ok(())
    }

    #[test]
    fn bad_input() {
        assert!(decode(&[]).is_err());
        assert!(decode(&[0x06, 0x35]).is_err());
        assert!(decode(&[0x06, 0x35, 0x0F]).is_err());
        assert!(decode(&[0x05, 0x18, 0x01]).is_err());
    }

    #[test]
    fn bit_map_zero_counts_the_set_bits() -> Result<(), OtaError> {
        // Format 00, complete BA, BA(BCCH), then ARFCN 124 to 121 and on.
        let empty = list("0000");
        assert_eq!(count_of(&si2(&empty))?.arfcns, 0);
        let mut three = list("0000 1001");
        // One more bit in the middle of the map and one at the very end.
        if let Some(byte) = three.get_mut(7) {
            *byte |= 0x10;
        }
        if let Some(byte) = three.get_mut(15) {
            *byte |= 0x01;
        }
        let got = count_of(&si2(&three))?;
        assert_eq!(got.arfcns, 4);
        assert!(!got.part_of_ba);
        // EXT-IND and BA-IND are read.
        let flags = count_of(&si2(&list("0011")))?;
        assert!(flags.part_of_ba && flags.ba_indication);
        assert_eq!(flags.arfcns, 0);
        Ok(())
    }

    #[test]
    fn range_1024_counts_the_flag_and_the_w_values() -> Result<(), OtaError> {
        // Format 10, extension 0, BA 0, format extension 0 (range 1024), F0 = 0, W1 = 0.
        assert_eq!(count_of(&si2(&list("10 0 0 0 0 0000000000")))?.arfcns, 0);
        // F0 = 1 and W1 = 0: only ARFCN 0.
        assert_eq!(count_of(&si2(&list("10 0 0 0 1 0000000000")))?.arfcns, 1);
        // F0 = 0, W1 = 5 (10 bits), W2 = 7 (9 bits), W3 = 0: two ARFCNs.
        let two = list("10 0 0 0 0 0000000101 000000111 000000000");
        assert_eq!(count_of(&si2(&two))?.arfcns, 2);
        Ok(())
    }

    #[test]
    fn range_512_256_128_count_the_origin_and_the_w_values() -> Result<(), OtaError> {
        // Format 10, EXT 0, BA 0, format extension 1, kind 00 (range 512), origin 10 bits.
        let r512 = list("10 0 0 1 00 0000001010 000000001 00000011 00000000");
        assert_eq!(count_of(&si2(&r512))?.arfcns, 3);
        let r256 = list("10 0 0 1 01 0000001010 00000001 0000011 0000000");
        assert_eq!(count_of(&si2(&r256))?.arfcns, 3);
        let r128 = list("10 0 0 1 10 0000001010 0000001 000011 000000");
        assert_eq!(count_of(&si2(&r128))?.arfcns, 3);
        // With no W value, the origin is the only ARFCN.
        let alone = list("10 0 0 1 10 0000001010");
        assert_eq!(count_of(&si2(&alone))?.arfcns, 1);
        Ok(())
    }

    #[test]
    fn variable_bit_map_counts_the_origin_and_the_bits() -> Result<(), OtaError> {
        let none = list("10 0 0 1 11 1010100010");
        assert_eq!(count_of(&si2(&none))?.arfcns, 1);
        let mut some = list("10 1 1 1 11 1010100010");
        // Bits near the start and the very end of the 111 bit map.
        if let Some(byte) = some.get_mut(3) {
            *byte |= 0x80;
        }
        if let Some(byte) = some.get_mut(15) {
            *byte |= 0x02;
        }
        let got = count_of(&si2(&some))?;
        assert_eq!(got.arfcns, 3);
        assert!(got.part_of_ba && got.ba_indication);
        Ok(())
    }

    #[test]
    fn undefined_formats_are_unsupported() {
        for bits in ["01", "11"] {
            let message = si2(&list(bits));
            assert!(matches!(decode(&message), Err(OtaError::Unsupported(_))));
        }
    }

    #[test]
    fn type_2ter_reads_its_own_first_octet() -> Result<(), OtaError> {
        let mut message = vec![0x59, 0x06, SYSTEM_INFORMATION_2TER];
        // Bit map 0: format bit 0, multiband 00, BA 0, then the map.
        let mut map = list("0000");
        if let Some(byte) = map.get_mut(1) {
            *byte = 0x80;
        }
        message.extend_from_slice(&map);
        message.extend_from_slice(&[0, 0, 0, 0]);
        assert_eq!(count_of(&message)?.arfcns, 1);
        // The alternative: format bit 1, multiband 01, BA 1, format extension 1, kind 11.
        let mut message = vec![0x59, 0x06, SYSTEM_INFORMATION_2TER];
        message.extend_from_slice(&list("1 01 1 1 11 0000000011"));
        message.extend_from_slice(&[0, 0, 0, 0]);
        let got = count_of(&message)?;
        assert_eq!(got.arfcns, 1);
        assert!(got.ba_indication);
        assert!(!got.part_of_ba);
        Ok(())
    }

    #[test]
    fn type_2bis_and_2quater() -> Result<(), OtaError> {
        let mut bis = vec![0x59, 0x06, SYSTEM_INFORMATION_2BIS];
        bis.extend_from_slice(&list("0000 0001"));
        bis.extend_from_slice(&[0, 0, 0, 0]);
        assert_eq!(count_of(&bis)?.arfcns, 1);
        let quater = decode(&[0x31, 0x06, SYSTEM_INFORMATION_2QUATER, 0x00, 0x00])?;
        assert_eq!(quater.body, RrBody::SystemInfo(SystemInfo::Si2quater));
        assert_eq!(quater.name, "SystemInformationType2quater");
        Ok(())
    }

    #[test]
    fn a_short_list_is_malformed() {
        let mut message = vec![0x59, 0x06, SYSTEM_INFORMATION_2];
        message.extend_from_slice(&[0u8; 15]);
        assert!(matches!(decode(&message), Err(OtaError::Malformed(_))));
        assert!(matches!(
            decode(&[0x59, 0x06, SYSTEM_INFORMATION_2]),
            Err(OtaError::Malformed(_))
        ));
    }

    /// A type 3 message with the test PLMN 001-01, cell 0x0102 and location area 0x0304.
    fn si3_message(rest: [u8; 4]) -> Vec<u8> {
        let mut message = vec![0x49, 0x06, SYSTEM_INFORMATION_3, 0x01, 0x02];
        // MCC 001, MNC 01: digits (mcc2 mcc1) (mnc3 mcc3) (mnc2 mnc1).
        message.extend_from_slice(&[0x00, 0xF1, 0x10, 0x03, 0x04]);
        // Control channel description, cell options, cell selection, RACH control.
        message.extend_from_slice(&[0xD0, 0x02, 0x14, 0x56, 0x40, 0x05, 0x1C, 0x00, 0x00]);
        message.extend_from_slice(&rest);
        message
    }

    #[test]
    fn type_3_gives_the_cell_and_the_indicators() -> Result<(), OtaError> {
        let get = |rest| -> Result<Si3, OtaError> {
            match decode(&si3_message(rest))?.body {
                RrBody::SystemInfo(SystemInfo::Si3(si3)) => Ok(si3),
                _ => Err(OtaError::Malformed("not type 3")),
            }
        };
        // All padding: every item is absent.
        let plain = get([0x2B, 0x2B, 0x2B, 0x2B])?;
        assert_eq!(plain.cell_id, 0x0102);
        assert_eq!(plain.lac, 0x0304);
        assert_eq!(plain.plmn.text().as_deref(), Some("001-01"));
        assert!(!plain.si2ter_indicator);
        assert!(!plain.si2quater_indicator);
        // The type 2ter indicator is the third item: flip padding bit 2.
        let ter = get([0x2B ^ 0x20, 0x2B, 0x2B, 0x2B])?;
        assert!(ter.si2ter_indicator);
        assert!(!ter.si2quater_indicator);
        // With every earlier item absent, the type 2quater indicator is the eighth bit: flip
        // padding bit 7.
        let quater = get([0x2B ^ 0x01, 0x2B, 0x2B, 0x2B])?;
        assert!(quater.si2quater_indicator);
        assert!(!quater.si2ter_indicator);
        // A rest octet sequence of a real cell: early classmark control, a GPRS indicator
        // with four payload bits, then the 3G restriction and the type 2quater indicator. The
        // indicator is at bit 11, after the GPRS payload.
        let gprs = get([0x3C, 0x13, 0x2B, 0x2B])?;
        assert!(!gprs.si2ter_indicator);
        assert!(gprs.si2quater_indicator);
        // A message without rest octets reads every indicator as absent.
        let mut short = si3_message([0x2B; 4]);
        short.truncate(short.len().saturating_sub(4));
        let RrBody::SystemInfo(SystemInfo::Si3(without)) = decode(&short)?.body else {
            return Err(OtaError::Malformed("not type 3"));
        };
        assert!(!without.si2ter_indicator && !without.si2quater_indicator);
        Ok(())
    }

    #[test]
    fn type_3_with_a_bad_digit_or_short_is_malformed() {
        let mut bad = si3_message([0x2B; 4]);
        if let Some(byte) = bad.get_mut(5) {
            *byte = 0xA1;
        }
        assert!(matches!(decode(&bad), Err(OtaError::Malformed(_))));
        let short = si3_message([0x2B; 4]);
        for cut in 3..short.len().saturating_sub(4) {
            let part = short.get(..cut).unwrap_or_default();
            assert!(decode(part).is_err(), "cut {cut}");
        }
    }
}
