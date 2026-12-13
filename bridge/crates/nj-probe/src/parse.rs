//! Pure parsers: build properties, VINTF manifests and the OTA sample classification.
//!
//! Every parser takes bytes that the probe read from the phone and never panics on them.

use std::collections::BTreeSet;

/// Most bytes of one text file that the probe reads.
pub const MAX_TEXT_FILE: usize = 1_048_576;

/// Most HAL names kept from all manifests.
pub const MAX_HALS: usize = 256;

/// Longest kept value (property value, HAL name).
pub const MAX_VALUE_LEN: usize = 256;

/// The value of property `key` in a `build.prop` text. The last line with the key wins, as in
/// the property service. `None` when the key is missing or its value is empty.
pub fn prop_value(text: &str, key: &str) -> Option<String> {
    let mut found = None;
    for line in text.lines() {
        let line = line.trim();
        if line.starts_with('#') {
            continue;
        }
        let Some((k, v)) = line.split_once('=') else {
            continue;
        };
        if k.trim() == key {
            let v = v.trim();
            found = (!v.is_empty()).then(|| bounded(v));
        }
    }
    found
}

/// `text` cut to [`MAX_VALUE_LEN`] bytes at a character boundary, control characters removed.
pub fn bounded(text: &str) -> String {
    let mut out = String::new();
    for c in text.chars().filter(|c| !c.is_control()) {
        if out.len().saturating_add(c.len_utf8()) > MAX_VALUE_LEN {
            break;
        }
        out.push(c);
    }
    out
}

/// One HAL entry of a VINTF manifest.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub struct HalEntry {
    /// The package name, for example `android.hardware.radio.network`.
    pub name: String,
    /// The versions: `1.6` for HIDL, `2` for AIDL.
    pub versions: Vec<String>,
}

/// The text between `open` and `close` after `from`, and the position after `close`.
fn between<'a>(text: &'a str, from: usize, open: &str, close: &str) -> Option<(&'a str, usize)> {
    let rest = text.get(from..)?;
    let start = rest.find(open)?.checked_add(open.len())?;
    let after_open = rest.get(start..)?;
    let len = after_open.find(close)?;
    let inner = after_open.get(..len)?;
    let end = from
        .checked_add(start)?
        .checked_add(len)?
        .checked_add(close.len())?;
    Some((inner, end))
}

/// The HAL entries of one manifest XML text. The parser is a bounded tag scanner, not a full
/// XML parser: it reads each `<hal ...>...</hal>` block, its `<name>`, its `<version>` values
/// and the `@x.y` part of its `<fqname>` values. Broken blocks are skipped.
pub fn manifest_hals(xml: &str) -> Vec<HalEntry> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    while out.len() < MAX_HALS {
        let Some(rest) = xml.get(pos..) else { break };
        let Some(open) = rest.find("<hal") else { break };
        let Some(block_start) = pos.checked_add(open) else {
            break;
        };
        let Some((block, end)) = between(xml, block_start, ">", "</hal>") else {
            break;
        };
        pos = end;
        let Some((name, _)) = between(block, 0, "<name>", "</name>") else {
            continue;
        };
        let mut versions = BTreeSet::new();
        let mut at = 0usize;
        while let Some((v, next)) = between(block, at, "<version>", "</version>") {
            versions.insert(bounded(v.trim()));
            at = next;
        }
        let mut at = 0usize;
        while let Some((fq, next)) = between(block, at, "<fqname>", "</fqname>") {
            if let Some(v) = fq
                .trim()
                .strip_prefix('@')
                .and_then(|r| r.split("::").next())
            {
                versions.insert(bounded(v));
            }
            at = next;
        }
        out.push(HalEntry {
            name: bounded(name.trim()),
            versions: versions.into_iter().filter(|v| !v.is_empty()).collect(),
        });
    }
    out
}

/// The radio HAL version from all HAL entries: the highest version of
/// `android.hardware.radio` (HIDL, for example `1.6`) or of the AIDL radio packages
/// (`android.hardware.radio.*`, for example `aidl:2`). `None` when no radio HAL is listed.
pub fn iradio_version(hals: &[HalEntry]) -> Option<String> {
    let hidl = hals
        .iter()
        .filter(|h| h.name == "android.hardware.radio")
        .flat_map(|h| h.versions.iter())
        .max_by(|a, b| version_key(a).cmp(&version_key(b)));
    if let Some(v) = hidl {
        return Some(v.clone());
    }
    hals.iter()
        .filter(|h| h.name.starts_with("android.hardware.radio."))
        .flat_map(|h| h.versions.iter())
        .max_by(|a, b| version_key(a).cmp(&version_key(b)))
        .map(|v| format!("aidl:{v}"))
}

/// A sortable key for `1.6`, `2` or `1.10`.
fn version_key(v: &str) -> Vec<u32> {
    v.split('.').map(|p| p.parse().unwrap_or(0)).collect()
}

/// OEM radio HAL names: HALs whose name holds `radio` and does not start with
/// `android.hardware.`, sorted, without duplicates.
pub fn oem_radio_hals(hals: &[HalEntry]) -> Vec<String> {
    let set: BTreeSet<String> = hals
        .iter()
        .filter(|h| h.name.to_ascii_lowercase().contains("radio"))
        .filter(|h| !h.name.starts_with("android.hardware."))
        .map(|h| h.name.clone())
        .collect();
    set.into_iter().collect()
}

/// Plaintext OTA log codes: LTE RRC, LTE NAS EMM in and out, NR RRC, NR NAS in and out, GSM RR
/// (both layouts), UMTS NAS, WCDMA RRC.
pub const OTA_CODES: [u16; 10] = [
    0xB0C0, 0xB0EC, 0xB0ED, 0xB821, 0xB80A, 0xB80B, 0x512F, 0x5B2F, 0x713A, 0x412F,
];

/// What one DIAG frame says about OTA logging.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OtaFrame {
    /// An encrypted log frame (`0x9E`).
    Encrypted,
    /// A plaintext log packet with an OTA code.
    Plaintext,
    /// Any other frame.
    Other,
}

fn log_code_at(frame: &[u8], start: usize) -> Option<u16> {
    let at = start.checked_add(6)?;
    let bytes = frame.get(at..at.checked_add(2)?)?;
    let pair: [u8; 2] = bytes.try_into().ok()?;
    Some(u16::from_le_bytes(pair))
}

/// Classifies one unwrapped DIAG frame: `0x9E` is encrypted; a `0x10` log packet, plain or
/// inside the multi-SIM wrapper (`0x98`, inner packet at offset 8), with an OTA code is
/// plaintext.
pub fn classify_frame(frame: &[u8]) -> OtaFrame {
    let code = match frame.first() {
        Some(0x9E) => return OtaFrame::Encrypted,
        Some(0x10) => log_code_at(frame, 0),
        Some(0x98) if frame.get(8) == Some(&0x10) => log_code_at(frame, 8),
        _ => None,
    };
    match code {
        Some(code) if OTA_CODES.contains(&code) => OtaFrame::Plaintext,
        _ => OtaFrame::Other,
    }
}

/// Frame counts of the OTA sample.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct OtaCounts {
    /// Encrypted log frames.
    pub encrypted: u64,
    /// Plaintext OTA log packets.
    pub plaintext: u64,
    /// Other frames.
    pub other: u64,
}

impl OtaCounts {
    /// Counts one frame.
    pub fn add(&mut self, frame: &[u8]) {
        let slot = match classify_frame(frame) {
            OtaFrame::Encrypted => &mut self.encrypted,
            OtaFrame::Plaintext => &mut self.plaintext,
            OtaFrame::Other => &mut self.other,
        };
        *slot = slot.saturating_add(1);
    }

    /// The share of encrypted frames among encrypted and plaintext OTA frames. `None` when the
    /// sample saw neither.
    pub fn encrypted_ratio(&self) -> Option<f64> {
        let total = self.encrypted.saturating_add(self.plaintext);
        if total == 0 {
            return None;
        }
        #[allow(clippy::cast_precision_loss, reason = "a ratio for a report")]
        let ratio = self.encrypted as f64 / total as f64;
        Some(ratio)
    }

    /// The profile value: `encrypted` when at least 90 % of the OTA frames are encrypted,
    /// `plaintext` when at most 10 % are, `unknown` when the sample saw none or a mix.
    pub fn status(&self) -> &'static str {
        match self.encrypted_ratio() {
            Some(r) if r >= 0.9 => "encrypted",
            Some(r) if r <= 0.1 => "plaintext",
            _ => "unknown",
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn props_take_the_last_non_empty_value() {
        let text = "# c\nro.product.model=A\nro.product.model = CPH2649 \nro.x=\nbad line\n";
        assert_eq!(
            prop_value(text, "ro.product.model").as_deref(),
            Some("CPH2649")
        );
        assert_eq!(prop_value(text, "ro.x"), None);
        assert_eq!(prop_value(text, "ro.missing"), None);
        assert_eq!(prop_value("", "a"), None);
    }

    #[test]
    fn manifest_hals_reads_hidl_and_aidl_entries() {
        let xml = r#"<manifest>
          <hal format="hidl"><name>android.hardware.radio</name><transport>hwbinder</transport>
            <fqname>@1.6::IRadio/slot1</fqname><fqname>@1.5::IRadio/slot2</fqname></hal>
          <hal format="aidl"><name>android.hardware.radio.network</name><version>2</version>
            <fqname>IRadioNetwork/slot1</fqname></hal>
          <hal format="hidl"><name>vendor.oplus.hardware.radio</name><version>1.0</version></hal>
          <hal format="aidl"><name>android.hardware.gnss</name></hal>
          <hal><broken>
        </manifest>"#;
        let hals = manifest_hals(xml);
        assert_eq!(hals.len(), 4);
        assert_eq!(hals[0].versions, vec!["1.5", "1.6"]);
        assert_eq!(iradio_version(&hals).as_deref(), Some("1.6"));
        assert_eq!(oem_radio_hals(&hals), vec!["vendor.oplus.hardware.radio"]);
    }

    #[test]
    fn aidl_only_radio_gives_an_aidl_version() {
        let xml = "<hal format=\"aidl\"><name>android.hardware.radio.data</name>\
                   <version>3</version></hal>";
        assert_eq!(
            iradio_version(&manifest_hals(xml)).as_deref(),
            Some("aidl:3")
        );
        assert_eq!(iradio_version(&[]), None);
    }

    #[test]
    fn garbage_manifests_never_panic() {
        let inputs = ["", "<hal", "<hal>", "<hal><name>x", "</hal><hal>>>"];
        for xml in inputs.into_iter().chain(["<hal><name></name></hal>"]) {
            let _ = manifest_hals(xml);
        }
    }

    #[test]
    fn frames_are_classified() {
        let mut plain = vec![0x10, 0, 0x14, 0, 0x14, 0];
        plain.extend_from_slice(&0xB0C0u16.to_le_bytes());
        assert_eq!(classify_frame(&plain), OtaFrame::Plaintext);
        let mut other = vec![0x10, 0, 0x14, 0, 0x14, 0];
        other.extend_from_slice(&0x1544u16.to_le_bytes());
        assert_eq!(classify_frame(&other), OtaFrame::Other);
        let mut wrapped = vec![0x98, 1, 0, 0, 1, 0, 0, 0];
        wrapped.extend_from_slice(&plain);
        assert_eq!(classify_frame(&wrapped), OtaFrame::Plaintext);
        assert_eq!(classify_frame(&[0x9E, 1]), OtaFrame::Encrypted);
        assert_eq!(classify_frame(&[]), OtaFrame::Other);
        assert_eq!(classify_frame(&[0x10, 0]), OtaFrame::Other);
    }

    #[test]
    fn ota_status_follows_the_ratio() {
        let mut counts = OtaCounts::default();
        assert_eq!(counts.status(), "unknown");
        counts.encrypted = 95;
        counts.plaintext = 5;
        assert_eq!(counts.status(), "encrypted");
        counts.encrypted = 5;
        counts.plaintext = 95;
        assert_eq!(counts.status(), "plaintext");
        counts.encrypted = 50;
        counts.plaintext = 50;
        assert_eq!(counts.status(), "unknown");
    }
}
