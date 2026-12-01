//! The GUID list that comes with the modem's message database upload.
//!
//! The list names each uploaded database by image GUID, with the DIAG ID and
//! the process name of the image:
//!
//! ```text
//! <guidlist>
//! <guid>8832e367-ca1d-7400-0bd0-3e2fc76d6172</guid>
//! <diag_id>07</diag_id>
//! <process_name>msm/modem/root_pd</process_name>
//! ...
//! </guidlist>
//! ```
//!
//! Each `<guid>` starts a new entry. The `<diag_id>` and `<process_name>`
//! tags after it belong to that entry. Other tags are ignored. This is a
//! small scanner for this one shape, not a general XML parser.

use crate::qdb::container::QdbGuid;
use crate::qdb::error::QdbError;

/// The largest GUID list the bridge parses.
pub const MAX_GUID_LIST_BYTES: usize = 64 * 1024;

/// The largest number of entries the bridge accepts in one list.
pub const MAX_GUID_LIST_ENTRIES: usize = 64;

/// The largest value of one tag, in bytes.
const MAX_VALUE_BYTES: usize = 256;

/// One image in the GUID list.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GuidListEntry {
    /// The image GUID, which is also the `.qdb` file name.
    pub guid: QdbGuid,
    /// The DIAG ID text, for example `07`.
    pub diag_id: Option<String>,
    /// The process name, for example `msm/modem/root_pd`.
    pub process_name: Option<String>,
}

/// Parses a GUID list.
pub fn parse_guid_list(text: &str) -> Result<Vec<GuidListEntry>, QdbError> {
    if text.len() > MAX_GUID_LIST_BYTES {
        return Err(QdbError::TooLarge {
            what: "GUID list",
            limit: MAX_GUID_LIST_BYTES,
        });
    }
    let mut entries: Vec<GuidListEntry> = Vec::new();
    let mut rest = text;
    while let Some(open) = rest.find('<') {
        let after_open = rest
            .get(open..)
            .and_then(|s| s.get(1..))
            .unwrap_or_default();
        let Some(close) = after_open.find('>') else {
            break;
        };
        let name = after_open.get(..close).unwrap_or_default();
        let body = after_open
            .get(close..)
            .and_then(|s| s.get(1..))
            .unwrap_or_default();
        rest = body;
        if !matches!(name, "guid" | "diag_id" | "process_name") {
            continue;
        }
        let end_tag = format!("</{name}>");
        let end = body
            .find(end_tag.as_str())
            .ok_or(QdbError::BadGuid("tag is not closed"))?;
        let value = body.get(..end).unwrap_or_default().trim();
        if value.len() > MAX_VALUE_BYTES {
            return Err(QdbError::BadGuid("tag value is too long"));
        }
        rest = body
            .get(end..)
            .and_then(|s| s.get(end_tag.len()..))
            .unwrap_or_default();
        match name {
            "guid" => {
                if entries.len() >= MAX_GUID_LIST_ENTRIES {
                    return Err(QdbError::TooLarge {
                        what: "GUID list entry count",
                        limit: MAX_GUID_LIST_ENTRIES,
                    });
                }
                entries.push(GuidListEntry {
                    guid: QdbGuid::parse(value)?,
                    diag_id: None,
                    process_name: None,
                });
            }
            "diag_id" => {
                if let Some(last) = entries.last_mut() {
                    last.diag_id = Some(value.to_owned());
                }
            }
            _ => {
                if let Some(last) = entries.last_mut() {
                    last.process_name = Some(value.to_owned());
                }
            }
        }
    }
    Ok(entries)
}

#[cfg(test)]
mod tests {
    use super::*;

    const DEVICE_LIST: &str = "<guidlist>\n<guid>8832e367-ca1d-7400-0bd0-3e2fc76d6172</guid>\n<diag_id>07</diag_id>\n<process_name>msm/modem/root_pd</process_name>\n<guid>45a17203-b31e-55e2-bd71-c37dfaea651f</guid>\n<diag_id>07</diag_id>\n<process_name>msm/modem/root_pd</process_name>\n</guidlist>\n";

    #[test]
    fn device_list_gives_two_entries_in_order() {
        let entries = parse_guid_list(DEVICE_LIST).unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(
            entries[0].guid.to_string(),
            "8832e367-ca1d-7400-0bd0-3e2fc76d6172"
        );
        assert_eq!(entries[0].diag_id.as_deref(), Some("07"));
        assert_eq!(
            entries[0].process_name.as_deref(),
            Some("msm/modem/root_pd")
        );
        assert_eq!(
            entries[1].guid.to_string(),
            "45a17203-b31e-55e2-bd71-c37dfaea651f"
        );
    }

    #[test]
    fn caps_are_enforced() {
        let entry = "<guid>8832e367-ca1d-7400-0bd0-3e2fc76d6172</guid>";
        let at_cap = entry.repeat(MAX_GUID_LIST_ENTRIES);
        assert_eq!(
            parse_guid_list(&at_cap).unwrap().len(),
            MAX_GUID_LIST_ENTRIES
        );
        let above_cap = entry.repeat(MAX_GUID_LIST_ENTRIES + 1);
        assert!(matches!(
            parse_guid_list(&above_cap),
            Err(QdbError::TooLarge { .. })
        ));
        let oversize = " ".repeat(MAX_GUID_LIST_BYTES + 1);
        assert!(matches!(
            parse_guid_list(&oversize),
            Err(QdbError::TooLarge { .. })
        ));
        let long_value = format!(
            "<process_name>{}</process_name>",
            "p".repeat(MAX_VALUE_BYTES + 1)
        );
        assert!(parse_guid_list(&long_value).is_err());
    }

    #[test]
    fn duplicate_guids_are_kept_in_order() {
        let entry = "<guid>8832e367-ca1d-7400-0bd0-3e2fc76d6172</guid><diag_id>07</diag_id>";
        let entries = parse_guid_list(&entry.repeat(2)).unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0], entries[1]);
    }

    #[test]
    fn bad_lists_are_errors_not_panics() {
        assert!(parse_guid_list("<guid>not-a-guid</guid>").is_err());
        assert!(parse_guid_list("<guid>8832e367-ca1d-7400-0bd0-3e2fc76d6172").is_err());
        assert_eq!(parse_guid_list("").unwrap(), vec![]);
        assert_eq!(parse_guid_list("<<<>>><").unwrap(), vec![]);
        assert_eq!(parse_guid_list("<diag_id>07</diag_id>").unwrap(), vec![]);
    }
}
