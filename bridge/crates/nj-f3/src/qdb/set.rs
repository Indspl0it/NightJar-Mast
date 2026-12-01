//! All message databases of the modem, keyed by image GUID.
//!
//! The modem lists one database per image in its QSR4 GUID list (on the
//! reference device: the main image and the OEM protection domain). The same
//! hash can exist in two databases with different text, so the decoder must
//! pick the database per frame:
//!
//! * a `0x99` frame names it with the two bytes at offset 16 (see
//!   [`QdbGuid::selector`]);
//! * a caller that knows the GUID uses [`QdbSet::get`].
//!
//! An unknown or ambiguous selector gives no database. The set never falls
//! back to another database, because that would give the text of another
//! message.

use crate::qdb::container::QdbGuid;
use crate::qdb::error::QdbError;
use crate::qdb::index::QdbIndex;
use crate::qdb::row::{QdbRow, Section};

/// The largest number of databases in one set.
pub const MAX_QDB_SET_MEMBERS: usize = 16;

/// The message databases of one modem, at most one per GUID.
#[derive(Debug, Default)]
pub struct QdbSet {
    members: Vec<QdbIndex>,
}

impl QdbSet {
    /// Builds a set. Two indexes with the same GUID are an error.
    pub fn new(members: Vec<QdbIndex>) -> Result<Self, QdbError> {
        if members.len() > MAX_QDB_SET_MEMBERS {
            return Err(QdbError::TooLarge {
                what: "message database count",
                limit: MAX_QDB_SET_MEMBERS,
            });
        }
        for (position, member) in members.iter().enumerate() {
            let guid = member.guid();
            if members
                .iter()
                .skip(position.saturating_add(1))
                .any(|other| other.guid() == guid)
            {
                return Err(QdbError::DuplicateGuid(guid.to_string()));
            }
        }
        Ok(Self { members })
    }

    /// The database of an image GUID.
    pub fn get(&self, guid: &QdbGuid) -> Option<&QdbIndex> {
        self.members.iter().find(|member| member.guid() == *guid)
    }

    /// The database that a `0x99` frame selector names, or `None` when no
    /// database or more than one database has that selector.
    pub fn by_selector(&self, selector: [u8; 2]) -> Option<&QdbIndex> {
        let mut matching = self
            .members
            .iter()
            .filter(|member| member.guid().selector() == selector);
        let first = matching.next()?;
        if matching.next().is_some() {
            return None;
        }
        Some(first)
    }

    /// Looks up a hash in one section of the database a selector names.
    pub fn lookup_by_selector(
        &self,
        selector: [u8; 2],
        section: Section,
        hash: u32,
    ) -> Option<QdbRow<'_>> {
        self.by_selector(selector)?.lookup(section, hash)
    }

    /// Looks up a hash in one section of the database of a GUID.
    pub fn lookup(&self, guid: &QdbGuid, section: Section, hash: u32) -> Option<QdbRow<'_>> {
        self.get(guid)?.lookup(section, hash)
    }

    /// The SSID of the `<Content>` message that a `0x99` frame names, or `None` when the
    /// selector names no database, the hash is not in it, or the SSID field is not a number
    /// that fits 16 bits.
    pub fn compact_ssid(&self, selector: [u8; 2], hash: u32) -> Option<u16> {
        let row = self.lookup_by_selector(selector, Section::Content, hash)?;
        if row.ssid.is_empty() || !row.ssid.iter().all(u8::is_ascii_digit) {
            return None;
        }
        std::str::from_utf8(row.ssid).ok()?.parse::<u16>().ok()
    }

    /// True when two databases in the set share a selector, so `0x99` frames
    /// with that selector cannot be decoded.
    pub fn has_ambiguous_selector(&self) -> bool {
        !self.ambiguous_selectors().is_empty()
    }

    /// Every selector that two or more databases share, once each, in the
    /// order of the first database that has it. `0x99` frames with these
    /// selectors cannot be decoded, which health reports.
    pub fn ambiguous_selectors(&self) -> Vec<[u8; 2]> {
        let mut shared: Vec<[u8; 2]> = Vec::new();
        for (position, member) in self.members.iter().enumerate() {
            let selector = member.guid().selector();
            let again = self
                .members
                .iter()
                .skip(position.saturating_add(1))
                .any(|other| other.guid().selector() == selector);
            if again && !shared.contains(&selector) {
                shared.push(selector);
            }
        }
        shared
    }

    /// The databases, in the order they were added.
    pub fn iter(&self) -> impl Iterator<Item = &QdbIndex> {
        self.members.iter()
    }

    /// The number of databases.
    pub fn len(&self) -> usize {
        self.members.len()
    }

    /// True when the set has no database.
    pub fn is_empty(&self) -> bool {
        self.members.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn index(guid: QdbGuid, content: &str) -> QdbIndex {
        let text = format!(
            "<GUID> {guid} <\\GUID>\n<Version> 00.10.00 <\\Version>\n<Content>\n{content}<\\Content>\n<MtraceContent>\n<\\MtraceContent>\n"
        );
        QdbIndex::from_text(guid, [guid.0[0]; 32], text.into_bytes()).unwrap()
    }

    fn main_guid() -> QdbGuid {
        QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d6172").unwrap()
    }

    fn oem_guid() -> QdbGuid {
        QdbGuid::parse("45a17203-b31e-55e2-bd71-c37dfaea651f").unwrap()
    }

    #[test]
    fn same_hash_gives_the_text_of_the_selected_database() {
        let set = QdbSet::new(vec![
            index(main_guid(), "14336:1:0:1:smem.c:main text\n"),
            index(oem_guid(), "14336:1:0:2:oem.c:oem text %d\n"),
        ])
        .unwrap();
        assert_eq!(
            set.lookup_by_selector([0x72, 0x61], Section::Content, 14336)
                .unwrap()
                .text,
            b"main text"
        );
        assert_eq!(
            set.lookup_by_selector([0x1f, 0x65], Section::Content, 14336)
                .unwrap()
                .text,
            b"oem text %d"
        );
        assert_eq!(
            set.lookup(&oem_guid(), Section::Content, 14336)
                .unwrap()
                .file,
            b"oem.c"
        );
        assert!(!set.has_ambiguous_selector());
        assert_eq!(set.len(), 2);
    }

    #[test]
    fn the_ssid_of_a_compact_message_comes_from_the_selected_database() {
        let set = QdbSet::new(vec![
            index(
                main_guid(),
                "100:1:4001:1:gl1.c:main\n101:1:70000:1:x.c:too big\n102:1:abc:1:x.c:bad\n",
            ),
            index(oem_guid(), "100:1:21:1:uim.c:oem\n"),
        ])
        .unwrap();
        assert_eq!(set.compact_ssid([0x72, 0x61], 100), Some(4001));
        // The same hash in the other database has another SSID.
        assert_eq!(set.compact_ssid([0x1f, 0x65], 100), Some(21));
        // A value above 16 bits, a field that is not a number, a missing hash, an unknown
        // selector: no SSID.
        assert_eq!(set.compact_ssid([0x72, 0x61], 101), None);
        assert_eq!(set.compact_ssid([0x72, 0x61], 102), None);
        assert_eq!(set.compact_ssid([0x72, 0x61], 999), None);
        assert_eq!(set.compact_ssid([0x00, 0x00], 100), None);
    }

    #[test]
    fn unknown_selector_never_falls_back() {
        let set = QdbSet::new(vec![index(main_guid(), "1:1:0:1:a.c:x\n")]).unwrap();
        assert!(set.by_selector([0x1f, 0x65]).is_none());
        assert!(
            set.lookup_by_selector([0x00, 0x00], Section::Content, 1)
                .is_none()
        );
        assert!(set.get(&oem_guid()).is_none());
        assert!(QdbSet::default().by_selector([0x72, 0x61]).is_none());
        assert!(QdbSet::default().is_empty());
    }

    #[test]
    fn ambiguous_selector_gives_no_database() {
        let mut other = main_guid();
        other.0[0] = 0x99;
        let set = QdbSet::new(vec![index(main_guid(), ""), index(other, "")]).unwrap();
        assert!(set.has_ambiguous_selector());
        assert_eq!(set.ambiguous_selectors(), vec![[0x72, 0x61]]);
        assert!(set.by_selector([0x72, 0x61]).is_none());
        assert!(set.get(&other).is_some());
    }

    #[test]
    fn duplicate_guid_is_an_error() {
        let result = QdbSet::new(vec![index(main_guid(), ""), index(main_guid(), "")]);
        assert!(matches!(result, Err(QdbError::DuplicateGuid(_))));
    }
}
