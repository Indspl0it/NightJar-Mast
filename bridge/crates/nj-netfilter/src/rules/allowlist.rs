//! The downloader host allow-list, compiled into the bridge.
//!
//! The app downloader and the bridge read the same file,
//! `net/downloader/src/main/assets/allowlist.json`. The bridge takes it at
//! build time, so a changed app or a changed file on the phone cannot widen
//! the hosts that `njmast_app_allow` opens. Only the `host` names are used here.

use super::json::{self, Value};

/// The allow-list file, as it was at build time.
pub const ALLOWLIST_JSON: &str =
    include_str!("../../../../../net/downloader/src/main/assets/allowlist.json");

/// The allow-list schema version this reader understands.
pub const SUPPORTED_SCHEMA: &str = "1";
/// Most hosts the reader accepts.
pub const MAX_HOSTS: usize = 64;
/// Longest host name, in characters.
pub const MAX_HOST_LEN: usize = 253;
/// Longest label of a host name, in characters.
pub const MAX_LABEL_LEN: usize = 63;

/// The allow-list file is not valid.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum AllowListError {
    /// The file is not JSON the reader accepts.
    #[error("the allow-list is not valid JSON")]
    Json,
    /// The schema version is missing or not supported.
    #[error("the allow-list schema version is not supported")]
    Schema,
    /// The host list is missing, empty, too long or has an entry without a host.
    #[error("the allow-list host list is not valid")]
    Hosts,
    /// A host name is not a valid DNS name.
    #[error("an allow-list host name is not valid")]
    HostName,
}

/// The set of downloader hosts. Names are lower-case DNS names.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct AllowList {
    hosts: Vec<String>,
}

impl AllowList {
    /// The allow-list compiled into the bridge. A file that does not parse
    /// gives an empty list, so every host is refused.
    pub fn compiled() -> Self {
        match Self::parse(ALLOWLIST_JSON) {
            Ok(list) => list,
            Err(error) => {
                log::error!("compiled allow-list is not valid ({error}); all hosts are refused");
                Self::default()
            }
        }
    }

    /// Reads an allow-list file: `{"schema": 1, "hosts": [{"host": "..."}, ...]}`.
    pub fn parse(text: &str) -> Result<Self, AllowListError> {
        let root = json::parse(text).map_err(|_| AllowListError::Json)?;
        match root.get("schema") {
            Some(Value::Number(version)) if version == SUPPORTED_SCHEMA => {}
            _ => return Err(AllowListError::Schema),
        }
        let Some(Value::Array(entries)) = root.get("hosts") else {
            return Err(AllowListError::Hosts);
        };
        if entries.is_empty() || entries.len() > MAX_HOSTS {
            return Err(AllowListError::Hosts);
        }
        let mut hosts: Vec<String> = Vec::with_capacity(entries.len());
        for entry in entries {
            let Some(Value::String(host)) = entry.get("host") else {
                return Err(AllowListError::Hosts);
            };
            let host = host.to_ascii_lowercase();
            if !is_dns_name(&host) {
                return Err(AllowListError::HostName);
            }
            if !hosts.contains(&host) {
                hosts.push(host);
            }
        }
        Ok(Self { hosts })
    }

    /// True when `host` is on the list. The match is exact and ignores ASCII
    /// case and one trailing dot. A subdomain of a listed host is not on the list.
    pub fn contains(&self, host: &str) -> bool {
        let host = host.strip_suffix('.').unwrap_or(host);
        self.hosts
            .iter()
            .any(|listed| listed.eq_ignore_ascii_case(host))
    }

    /// The listed hosts.
    pub fn hosts(&self) -> &[String] {
        &self.hosts
    }
}

/// True for a lower-case DNS name: dot-separated labels of letters, digits
/// and `-`, no label empty, longer than 63 or starting or ending with `-`.
fn is_dns_name(host: &str) -> bool {
    if host.is_empty() || host.len() > MAX_HOST_LEN {
        return false;
    }
    host.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= MAX_LABEL_LEN
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label
                .bytes()
                .all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || byte == b'-')
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_compiled_list_has_the_map_region_host() {
        let list = AllowList::compiled();
        assert_eq!(list.hosts(), ["regions.nightjar-mast.invalid"]);
        assert!(!list.contains("tiles.openfreemap.org"));
        assert!(!list.contains("packs.nightjar-data.invalid"));
    }

    #[test]
    fn dns_names_are_checked() {
        for good in ["a.b", "tiles.nightjar-data.invalid", "x1-y.z0"] {
            assert!(is_dns_name(good), "{good}");
        }
        let long_label = format!("{}.x", "a".repeat(MAX_LABEL_LEN.saturating_add(1)));
        for bad in [
            "",
            ".a",
            "a.",
            "a..b",
            "-a.b",
            "a-.b",
            "A.b",
            "a_b.c",
            "a b",
            long_label.as_str(),
        ] {
            assert!(!is_dns_name(bad), "{bad}");
        }
    }
}
