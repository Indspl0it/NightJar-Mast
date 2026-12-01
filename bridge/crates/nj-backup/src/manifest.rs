//! The backup manifest: what was copied, its sizes and SHA-256 hashes, and the modem build.
//!
//! The manifest is `manifest.json` in the backup folder. It is written to a temporary file,
//! synced, and renamed, so a crash leaves either the complete manifest or none. A backup
//! folder without a manifest is not a backup.

use std::fmt::Write as _;

use crate::json::{self, Value};
use crate::{BackupError, MAX_PARTITIONS, is_partition_name};

/// The manifest file name.
pub const MANIFEST_FILE: &str = "manifest.json";

/// The manifest format version.
pub const MANIFEST_VERSION: u64 = 1;

/// The longest modem build text kept, in bytes.
pub const MAX_BUILD_LEN: usize = 128;

/// One copied partition.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PartitionEntry {
    /// The partition name, for example `modemst1`.
    pub partition: String,
    /// The size in bytes.
    pub size: u64,
    /// The SHA-256 of the partition bytes.
    pub sha256: [u8; 32],
    /// True when a read of the copied file gave the same hash as the read of the partition at
    /// creation.
    pub verified: bool,
}

/// The manifest of one backup.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Manifest {
    /// The format version.
    pub version: u64,
    /// The wall-clock time of the backup, in milliseconds since 1970. Also the folder name.
    pub ts_unix_ms: u64,
    /// The firmware build ID that the modem reported (`EXT_BUILD_ID`). Empty when unknown.
    pub modem_build: String,
    /// The copied partitions, in copy order.
    pub partitions: Vec<PartitionEntry>,
}

/// Lower-case hex text of a hash.
pub fn hex(bytes: &[u8; 32]) -> String {
    let mut out = String::with_capacity(64);
    for byte in bytes {
        let _ = write!(out, "{byte:02x}");
    }
    out
}

/// Reads 64 lower-case hex characters.
pub fn parse_hex(text: &str) -> Option<[u8; 32]> {
    let (pairs, rest) = text.as_bytes().as_chunks::<2>();
    if pairs.len() != 32 || !rest.is_empty() {
        return None;
    }
    let mut out = [0u8; 32];
    for (slot, pair) in out.iter_mut().zip(pairs) {
        let [high, low] = *pair;
        let digit = |b: u8| match b {
            b'0'..=b'9' => Some(b.wrapping_sub(b'0')),
            b'a'..=b'f' => Some(b.wrapping_sub(b'a').wrapping_add(10)),
            _ => None,
        };
        *slot = digit(high)?.wrapping_shl(4) | digit(low)?;
    }
    Some(out)
}

/// The build ID without padding: white space and NUL bytes at both ends are removed.
pub fn normalize_build(id: &str) -> &str {
    id.trim_matches(|c: char| c.is_whitespace() || c == '\0')
}

impl Manifest {
    /// The entry of `partition`, if it was copied.
    pub fn entry(&self, partition: &str) -> Option<&PartitionEntry> {
        self.partitions.iter().find(|e| e.partition == partition)
    }

    /// The manifest as JSON text.
    pub fn to_json(&self) -> String {
        let mut out = String::new();
        out.push_str("{\n  \"version\": ");
        out.push_str(&self.version.to_string());
        out.push_str(",\n  \"ts_unix_ms\": ");
        out.push_str(&self.ts_unix_ms.to_string());
        out.push_str(",\n  \"modem_build\": ");
        json::write_str(&mut out, &self.modem_build);
        out.push_str(",\n  \"partitions\": [");
        for (index, entry) in self.partitions.iter().enumerate() {
            if index > 0 {
                out.push(',');
            }
            out.push_str("\n    {\"partition\": ");
            json::write_str(&mut out, &entry.partition);
            out.push_str(", \"size\": ");
            out.push_str(&entry.size.to_string());
            out.push_str(", \"sha256\": \"");
            out.push_str(&hex(&entry.sha256));
            out.push_str("\", \"verified\": ");
            out.push_str(if entry.verified { "true" } else { "false" });
            out.push('}');
        }
        out.push_str("\n  ]\n}\n");
        out
    }

    /// Reads a manifest and checks every field. An unknown version, a bad partition name, a
    /// duplicate partition, a bad hash or too many partitions refuses the whole manifest.
    pub fn from_json(text: &[u8]) -> Result<Self, BackupError> {
        let bad = |detail: &'static str| BackupError::BadManifest(detail);
        let doc = json::parse(text).map_err(|e| BackupError::BadManifest(e.0))?;
        let version = doc
            .get("version")
            .and_then(Value::as_u64)
            .ok_or(bad("version"))?;
        if version != MANIFEST_VERSION {
            return Err(bad("unknown version"));
        }
        let ts_unix_ms = doc
            .get("ts_unix_ms")
            .and_then(Value::as_u64)
            .ok_or(bad("ts_unix_ms"))?;
        let modem_build = doc
            .get("modem_build")
            .and_then(Value::as_str)
            .ok_or(bad("modem_build"))?;
        if modem_build.len() > MAX_BUILD_LEN {
            return Err(bad("modem_build too long"));
        }
        let items = doc
            .get("partitions")
            .and_then(Value::as_array)
            .ok_or(bad("partitions"))?;
        if items.len() > MAX_PARTITIONS {
            return Err(bad("too many partitions"));
        }
        let mut partitions: Vec<PartitionEntry> = Vec::with_capacity(items.len());
        for item in items {
            let partition = item
                .get("partition")
                .and_then(Value::as_str)
                .filter(|p| is_partition_name(p))
                .ok_or(bad("partition name"))?;
            if partitions.iter().any(|e| e.partition == partition) {
                return Err(bad("duplicate partition"));
            }
            partitions.push(PartitionEntry {
                partition: partition.to_owned(),
                size: item
                    .get("size")
                    .and_then(Value::as_u64)
                    .ok_or(bad("size"))?,
                sha256: item
                    .get("sha256")
                    .and_then(Value::as_str)
                    .and_then(parse_hex)
                    .ok_or(bad("sha256"))?,
                verified: item
                    .get("verified")
                    .and_then(Value::as_bool)
                    .ok_or(bad("verified"))?,
            });
        }
        Ok(Self {
            version,
            ts_unix_ms,
            modem_build: modem_build.to_owned(),
            partitions,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> Manifest {
        Manifest {
            version: MANIFEST_VERSION,
            ts_unix_ms: 1_763_600_000_000,
            modem_build: "MPSS.DE.7.0-02698".into(),
            partitions: vec![
                PartitionEntry {
                    partition: "modemst1".into(),
                    size: 4_194_304,
                    sha256: [0xab; 32],
                    verified: true,
                },
                PartitionEntry {
                    partition: "modem_a".into(),
                    size: 0,
                    sha256: [0x01; 32],
                    verified: false,
                },
            ],
        }
    }

    #[test]
    fn json_round_trips() -> Result<(), BackupError> {
        let manifest = sample();
        assert_eq!(
            Manifest::from_json(manifest.to_json().as_bytes())?,
            manifest
        );
        Ok(())
    }

    #[test]
    fn hex_round_trips_and_refuses_bad_text() {
        let bytes = [0x0f; 32];
        assert_eq!(parse_hex(&hex(&bytes)), Some(bytes));
        assert_eq!(parse_hex(&"A".repeat(64)), None);
        assert_eq!(parse_hex(&"0".repeat(63)), None);
        assert_eq!(parse_hex(&"0".repeat(66)), None);
        assert_eq!(parse_hex("zz"), None);
    }

    #[test]
    fn bad_manifests_are_refused() {
        let good = sample().to_json();
        let cases = [
            good.replace("\"version\": 1", "\"version\": 2"),
            good.replace("modemst1", "../x"),
            good.replace("modem_a", "modemst1"),
            good.replace(&"ab".repeat(32), "ab"),
            good.replace("\"verified\": true", "\"verified\": 1"),
            good.replace("\"size\": 0", "\"size\": -1"),
            good.replace(
                "MPSS.DE.7.0-02698",
                &"x".repeat(MAX_BUILD_LEN.saturating_add(1)),
            ),
            "{}".to_owned(),
        ];
        for text in cases {
            assert!(Manifest::from_json(text.as_bytes()).is_err(), "{text}");
        }
    }

    #[test]
    fn build_ids_lose_padding() {
        assert_eq!(normalize_build(" MPSS.DE.7.0\0\0"), "MPSS.DE.7.0");
        assert_eq!(normalize_build("\0 \n"), "");
    }
}
