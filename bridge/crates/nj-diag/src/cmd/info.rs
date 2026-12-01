//! Read-only identity commands: VERNO (`0x00`) and EXT_BUILD_ID (`0x7C`).
//!
//! Both are sent as one bare opcode byte, without HDLC framing. The parsers take the response
//! as [`super::DiagChannel::request`] returns it: starting at the echoed opcode.

use nj_core::BridgeError;

/// The VERNO opcode.
pub const VERNO: u8 = 0x00;

/// The EXT_BUILD_ID opcode.
pub const EXT_BUILD_ID: u8 = 0x7C;

/// The longest text field the parsers keep. Longer text is cut.
pub const MAX_TEXT_LEN: usize = 256;

/// The VERNO response: build dates and the version directory (the baseline name).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Verno {
    /// Compile date, for example `Nov 07 2026`.
    pub comp_date: String,
    /// Compile time, for example `10:11:12`.
    pub comp_time: String,
    /// Release date.
    pub rel_date: String,
    /// Release time.
    pub rel_time: String,
    /// Version directory, for example `pakala`.
    pub ver_dir: String,
}

/// The EXT_BUILD_ID response.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExtBuildId {
    /// The response format version.
    pub version: u8,
    /// The MSM hardware version word.
    pub msm_hw_version: u32,
    /// The mobile model word.
    pub mobile_model: u32,
    /// The modem build string, for example `MPSS.DE.7.0-...`.
    pub build_id: String,
    /// The model string that follows the build string, when the modem sends one.
    pub model: Option<String>,
}

const VERNO_DATE_LEN: usize = 11;
const VERNO_TIME_LEN: usize = 8;
const VERNO_DIR_LEN: usize = 8;

/// Parses a VERNO response.
///
/// Layout: opcode, compile date (11), compile time (8), release date (11), release time (8),
/// version directory (8), then numeric fields that the bridge does not need.
///
/// Device check pending: the layout follows the published DIAG layout. No capture from the
/// reference device confirms the field widths yet.
///
/// # Errors
/// [`BridgeError::Malformed`] when the first byte is not `0x00`. [`BridgeError::Truncated`]
/// when a text field is incomplete.
pub fn parse_verno(response: &[u8]) -> Result<Verno, BridgeError> {
    let rest = expect_opcode(response, VERNO, "verno response")?;
    let (comp_date, rest) = take(rest, VERNO_DATE_LEN, response.len())?;
    let (comp_time, rest) = take(rest, VERNO_TIME_LEN, response.len())?;
    let (rel_date, rest) = take(rest, VERNO_DATE_LEN, response.len())?;
    let (rel_time, rest) = take(rest, VERNO_TIME_LEN, response.len())?;
    let (ver_dir, _numeric) = take(rest, VERNO_DIR_LEN, response.len())?;
    Ok(Verno {
        comp_date: text(comp_date),
        comp_time: text(comp_time),
        rel_date: text(rel_date),
        rel_time: text(rel_time),
        ver_dir: text(ver_dir),
    })
}

/// Parses an EXT_BUILD_ID response.
///
/// Layout: opcode, version (u8), two reserved bytes, MSM hardware version (u32 LE), mobile
/// model (u32 LE), then the build string and the model string, each ended by `NUL`.
///
/// Device check pending: the layout follows the published DIAG layout. No capture from the
/// reference device confirms the 12-byte header yet.
///
/// # Errors
/// [`BridgeError::Malformed`] when the first byte is not `0x7C` or the build string is empty.
/// [`BridgeError::Truncated`] when the fixed header is incomplete.
pub fn parse_ext_build_id(response: &[u8]) -> Result<ExtBuildId, BridgeError> {
    let rest = expect_opcode(response, EXT_BUILD_ID, "ext build id response")?;
    let total = response.len();
    let (version, rest) = take(rest, 1, total)?;
    let (_reserved, rest) = take(rest, 2, total)?;
    let (hw, rest) = take(rest, 4, total)?;
    let (model_word, strings) = take(rest, 4, total)?;

    // The build string ends at the first NUL, the model string at the next one. A missing
    // NUL ends the field at the end of the response.
    let mut fields = strings.split(|&b| b == 0);
    let build = fields.next().unwrap_or(&[]);
    let model_bytes = fields.next().unwrap_or(&[]);
    let build_id = text(build);
    if build_id.is_empty() {
        return Err(BridgeError::Malformed {
            what: "ext build id response",
            detail: "empty build string",
        });
    }
    let model = Some(text(model_bytes)).filter(|m| !m.is_empty());

    Ok(ExtBuildId {
        version: version.first().copied().unwrap_or(0),
        msm_hw_version: le_u32(hw),
        mobile_model: le_u32(model_word),
        build_id,
        model,
    })
}

fn expect_opcode<'a>(
    response: &'a [u8],
    opcode: u8,
    what: &'static str,
) -> Result<&'a [u8], BridgeError> {
    match response {
        [first, rest @ ..] if *first == opcode => Ok(rest),
        [] => Err(BridgeError::Truncated {
            what,
            needed: 1,
            available: 0,
        }),
        _ => Err(BridgeError::Malformed {
            what,
            detail: "unexpected opcode",
        }),
    }
}

/// Splits `n` bytes off the front of `bytes`. `total` is the response length, for the error.
fn take(bytes: &[u8], n: usize, total: usize) -> Result<(&[u8], &[u8]), BridgeError> {
    bytes.split_at_checked(n).ok_or(BridgeError::Truncated {
        what: "diag identity response",
        needed: total.saturating_sub(bytes.len()).saturating_add(n),
        available: total,
    })
}

fn le_u32(bytes: &[u8]) -> u32 {
    match bytes {
        [a, b, c, d] => u32::from_le_bytes([*a, *b, *c, *d]),
        _ => 0,
    }
}

/// Text up to the first `NUL`, at most [`MAX_TEXT_LEN`] bytes, with each byte outside
/// printable ASCII shown as `?`, and with spaces trimmed at both ends.
fn text(bytes: &[u8]) -> String {
    let end = bytes.iter().position(|&b| b == 0).unwrap_or(bytes.len());
    let field = bytes.get(..end).unwrap_or(bytes);
    let field = field.get(..MAX_TEXT_LEN).unwrap_or(field);
    let shown: String = field
        .iter()
        .map(|&b| {
            if b.is_ascii_graphic() || b == b' ' {
                char::from(b)
            } else {
                '?'
            }
        })
        .collect();
    shown.trim().to_owned()
}
