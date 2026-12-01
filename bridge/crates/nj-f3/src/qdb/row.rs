//! Sections and rows of the message database text table.
//!
//! The table is line based. After a comment header and three metadata lines
//! (`<GUID>`, `<Version>`, `<Baseline>`) it holds three sections. Each one
//! starts with a line `<Name>` and ends with a line `<\Name>`:
//!
//! | Section | Row layout | Used by |
//! |---|---|---|
//! | `<Content>` | `hash:ss_mask:ssid:line:file:text` (6 fields) | `0x99` frames |
//! | `<MtraceContent>` | `hash:line:level:client:file:tag:text` (7 fields) | `0x9D` frames |
//! | `<QtraceStrContent>` | `hash:text` (2 fields) | `%s` arguments of `0x9D` frames |
//!
//! A row is split on its first 5, 6 or 1 colons. The text keeps any further
//! colons. The hash is a decimal `u32`. A line inside a section that does not
//! have that shape is malformed: it is counted and skipped.
//!
//! The `line` field of an Mtrace row is `<line>|<file hash>` (for example
//! `1003|54f4091b`). A row with an empty file field is *stripped*: the image
//! ships only the hash, the line field and the file hash, not the text (for
//! example `3701894104:|cb63a4f6:::::`).
//!
//! Carriage returns, compared with the reference decoder: `f3dec.py` reads the
//! table in Python text mode, which ends a line at CRLF and at a lone CR. This
//! parser splits only on LF and removes one CR at the end of each line, so a
//! CRLF table gives the same rows. A lone CR inside a line stays in its field,
//! where Python would start a new line. The device tables and the modem upload
//! use LF only and contain no CR, so both rules give the same table there.

use std::borrow::Cow;

use crate::qdb::container::QdbGuid;
use crate::qdb::error::QdbError;

/// The only table version the loader accepts.
pub const SUPPORTED_QDB_VERSION: &str = "00.10.00";

/// A section of the text table.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Section {
    /// `<Content>`: QShrink messages, looked up by `0x99` frames.
    Content,
    /// `<MtraceContent>`: Mtrace messages, looked up by `0x9D` frames.
    Mtrace,
    /// `<QtraceStrContent>`: the string table for `%s` arguments of `0x9D` frames.
    QtraceStr,
}

impl Section {
    /// All sections, in table order.
    pub const ALL: [Self; 3] = [Self::Content, Self::Mtrace, Self::QtraceStr];

    /// The tag name between `<` and `>`.
    pub fn tag(self) -> &'static str {
        match self {
            Self::Content => "Content",
            Self::Mtrace => "MtraceContent",
            Self::QtraceStr => "QtraceStrContent",
        }
    }

    fn from_tag(name: &[u8]) -> Option<Self> {
        Self::ALL
            .into_iter()
            .find(|section| section.tag().as_bytes() == name)
    }

    /// The number of colon-separated fields of a row, hash included.
    fn field_count(self) -> usize {
        match self {
            Self::Content => 6,
            Self::Mtrace => 7,
            Self::QtraceStr => 2,
        }
    }
}

/// One row of the text table. All fields borrow from the table text. A field
/// that the row's section does not have is empty.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct QdbRow<'a> {
    /// The section the row is in.
    pub section: Section,
    /// The message hash.
    pub hash: u32,
    /// Subsystem mask (`Content` only).
    pub ss_mask: &'a [u8],
    /// SSID (`Content` only).
    pub ssid: &'a [u8],
    /// Source line (`Content`), or `<line>|<file hash>` (`Mtrace`).
    pub line: &'a [u8],
    /// Level (`Mtrace` only).
    pub level: &'a [u8],
    /// Client, for example `CM` (`Mtrace` only).
    pub client: &'a [u8],
    /// Source file name. Empty for a stripped row.
    pub file: &'a [u8],
    /// Tag, for example `=CM=` (`Mtrace` only).
    pub tag: &'a [u8],
    /// The printf-style format text, or the string of a string-table row.
    pub text: &'a [u8],
}

impl QdbRow<'_> {
    /// True when a `Content` or `Mtrace` row has no file name, so the image
    /// did not ship the text. String-table rows are never stripped.
    pub fn stripped(&self) -> bool {
        self.section != Section::QtraceStr && self.file.is_empty()
    }

    /// The source line number: the decimal digits of the line field, before
    /// `|` for an Mtrace row.
    pub fn line_number(&self) -> Option<u32> {
        let digits = self
            .line
            .split(|byte| *byte == b'|')
            .next()
            .unwrap_or_default();
        parse_decimal_u32(digits)
    }

    /// The file hash after `|` in the line field of an Mtrace row.
    pub fn file_hash(&self) -> Option<u32> {
        if self.section != Section::Mtrace {
            return None;
        }
        let position = self.line.iter().position(|byte| *byte == b'|')?;
        let hex = self.line.get(position..)?.get(1..)?;
        parse_hex_u32(hex)
    }

    /// The file name as text. Bytes that are not UTF-8 become U+FFFD.
    pub fn file_lossy(&self) -> Cow<'_, str> {
        String::from_utf8_lossy(self.file)
    }

    /// The text as text. Bytes that are not UTF-8 become U+FFFD.
    pub fn text_lossy(&self) -> Cow<'_, str> {
        String::from_utf8_lossy(self.text)
    }
}

/// Parses one line of a section. Returns `None` if the line is not a row of
/// that section. One trailing carriage return is removed first.
pub fn parse_row(section: Section, line: &[u8]) -> Option<QdbRow<'_>> {
    let line = line.strip_suffix(b"\r").unwrap_or(line);
    let mut fields = line.splitn(section.field_count(), |byte| *byte == b':');
    let hash = parse_decimal_u32(fields.next()?)?;
    let mut row = QdbRow {
        section,
        hash,
        ss_mask: &[],
        ssid: &[],
        line: &[],
        level: &[],
        client: &[],
        file: &[],
        tag: &[],
        text: &[],
    };
    match section {
        Section::Content => {
            row.ss_mask = fields.next()?;
            row.ssid = fields.next()?;
            row.line = fields.next()?;
            row.file = fields.next()?;
            row.text = fields.next()?;
        }
        Section::Mtrace => {
            row.line = fields.next()?;
            row.level = fields.next()?;
            row.client = fields.next()?;
            row.file = fields.next()?;
            row.tag = fields.next()?;
            row.text = fields.next()?;
        }
        Section::QtraceStr => {
            row.text = fields.next()?;
        }
    }
    Some(row)
}

/// Parses a non-empty run of ASCII digits as a `u32`.
pub(crate) fn parse_decimal_u32(digits: &[u8]) -> Option<u32> {
    if digits.is_empty() {
        return None;
    }
    let mut value: u32 = 0;
    for &byte in digits {
        if !byte.is_ascii_digit() {
            return None;
        }
        let digit = u32::from(byte.checked_sub(b'0')?);
        value = value.checked_mul(10)?.checked_add(digit)?;
    }
    Some(value)
}

/// Parses 1 to 8 ASCII hex digits as a `u32`.
fn parse_hex_u32(digits: &[u8]) -> Option<u32> {
    if digits.is_empty() || digits.len() > 8 {
        return None;
    }
    let mut value: u32 = 0;
    for &byte in digits {
        let digit = char::from(byte).to_digit(16)?;
        value = value.checked_mul(16)?.checked_add(digit)?;
    }
    Some(value)
}

/// What the scan of a table found besides its rows.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct TableSummary {
    /// The GUID from the `<GUID>` line.
    pub guid: Option<QdbGuid>,
    /// The value of the `<Version>` line.
    pub version: Option<String>,
    /// Which sections were present (in [`Section::ALL`] order).
    pub sections: [bool; 3],
    /// Rows per section (in [`Section::ALL`] order).
    pub rows: [usize; 3],
    /// Rows with an empty file field.
    pub stripped: usize,
    /// Lines inside a known section that are not rows of it.
    pub malformed: usize,
    /// Lines inside sections the loader does not know, and lines outside
    /// sections that are not comments, tags or metadata.
    pub ignored: usize,
}

impl TableSummary {
    /// True when the section was present.
    pub fn has(&self, section: Section) -> bool {
        match section {
            Section::Content => self.sections[0],
            Section::Mtrace => self.sections[1],
            Section::QtraceStr => self.sections[2],
        }
    }

    /// Rows found in the section.
    pub fn rows_in(&self, section: Section) -> usize {
        match section {
            Section::Content => self.rows[0],
            Section::Mtrace => self.rows[1],
            Section::QtraceStr => self.rows[2],
        }
    }

    fn mark(&mut self, section: Section) -> bool {
        let slot = match section {
            Section::Content => &mut self.sections[0],
            Section::Mtrace => &mut self.sections[1],
            Section::QtraceStr => &mut self.sections[2],
        };
        let first = !*slot;
        *slot = true;
        first
    }

    fn count(&mut self, row: &QdbRow<'_>) {
        let slot = match row.section {
            Section::Content => &mut self.rows[0],
            Section::Mtrace => &mut self.rows[1],
            Section::QtraceStr => &mut self.rows[2],
        };
        *slot = slot.saturating_add(1);
        if row.stripped() {
            self.stripped = self.stripped.saturating_add(1);
        }
    }

    /// Checks that the table is one the loader supports: version
    /// [`SUPPORTED_QDB_VERSION`], a `<GUID>` line equal to the file header
    /// GUID, and both the `<Content>` and `<MtraceContent>` sections. The
    /// string table is optional: the OEM image database has none.
    pub fn validate(&self, header_guid: QdbGuid) -> Result<(), QdbError> {
        match self.version.as_deref() {
            Some(SUPPORTED_QDB_VERSION) => {}
            Some(_) => return Err(QdbError::UnsupportedQdb("table version is not 00.10.00")),
            None => return Err(QdbError::UnsupportedQdb("table has no version line")),
        }
        match self.guid {
            Some(guid) if guid == header_guid => {}
            Some(_) => {
                return Err(QdbError::UnsupportedQdb(
                    "table GUID line does not match the file header",
                ));
            }
            None => return Err(QdbError::UnsupportedQdb("table has no GUID line")),
        }
        if !self.has(Section::Content) || !self.has(Section::Mtrace) {
            return Err(QdbError::UnsupportedQdb(
                "table lacks the Content or MtraceContent section",
            ));
        }
        Ok(())
    }
}

/// One tag line.
enum Tag<'a> {
    Open(&'a [u8]),
    Close(&'a [u8]),
    Meta(&'a [u8], &'a [u8]),
}

/// Parses a trimmed line that starts with `<`.
fn parse_tag(line: &[u8]) -> Option<Tag<'_>> {
    let rest = line.strip_prefix(b"<")?;
    if let Some(after) = rest.strip_prefix(b"\\").or_else(|| rest.strip_prefix(b"/")) {
        let name = after.strip_suffix(b">")?;
        return valid_name(name).then_some(Tag::Close(name));
    }
    let end = rest.iter().position(|byte| *byte == b'>')?;
    let name = rest.get(..end)?;
    if !valid_name(name) {
        return None;
    }
    let after = rest.get(end..)?.get(1..)?.trim_ascii();
    if after.is_empty() {
        return Some(Tag::Open(name));
    }
    let close_at = after.iter().rposition(|byte| *byte == b'<')?;
    let value = after.get(..close_at)?.trim_ascii();
    let close = after.get(close_at..)?;
    match parse_tag(close)? {
        Tag::Close(close_name) if close_name == name => Some(Tag::Meta(name, value)),
        _ => None,
    }
}

fn valid_name(name: &[u8]) -> bool {
    !name.is_empty()
        && name
            .iter()
            .all(|byte| byte.is_ascii_alphanumeric() || *byte == b'_')
}

/// Where the scanner is.
#[derive(Clone, Copy)]
enum Place<'a> {
    Outside,
    Known(Section),
    Unknown(&'a [u8]),
}

/// Scans a whole table in text order. Calls `visit` with the byte offset of
/// the start of each row's line and the row. Returns what else it found.
///
/// Structural errors stop the scan: a section that is opened twice or never
/// closed, a close tag without its open tag, a tag line inside a section, a
/// bad `<GUID>` value, or a second `<GUID>` or `<Version>` line. A line that
/// is not a row is counted, not an error.
pub fn scan_table<'a, F>(text: &'a [u8], mut visit: F) -> Result<TableSummary, QdbError>
where
    F: FnMut(usize, QdbRow<'a>) -> Result<(), QdbError>,
{
    let mut summary = TableSummary::default();
    let mut place = Place::Outside;
    let mut pos = 0usize;
    while let Some(rest) = text.get(pos..) {
        if rest.is_empty() {
            break;
        }
        let start = pos;
        let (raw_line, advance) = match rest.iter().position(|byte| *byte == b'\n') {
            Some(end) => (
                rest.get(..end).unwrap_or_default(),
                end.checked_add(1).unwrap_or(rest.len()),
            ),
            None => (rest, rest.len()),
        };
        pos = start.checked_add(advance).unwrap_or(text.len());
        let line = raw_line.strip_suffix(b"\r").unwrap_or(raw_line);
        let trimmed = line.trim_ascii();

        match place {
            Place::Known(section) => {
                if trimmed.is_empty() {
                    continue;
                }
                if trimmed.first() == Some(&b'<') {
                    match parse_tag(trimmed) {
                        Some(Tag::Close(name)) if name == section.tag().as_bytes() => {
                            place = Place::Outside;
                        }
                        _ => return Err(QdbError::UnsupportedQdb("tag line inside a section")),
                    }
                    continue;
                }
                match parse_row(section, line) {
                    Some(row) => {
                        summary.count(&row);
                        visit(start, row)?;
                    }
                    None => summary.malformed = summary.malformed.saturating_add(1),
                }
            }
            Place::Unknown(open_name) => {
                if trimmed.first() == Some(&b'<') {
                    match parse_tag(trimmed) {
                        Some(Tag::Close(name)) if name == open_name => place = Place::Outside,
                        _ => return Err(QdbError::UnsupportedQdb("tag line inside a section")),
                    }
                } else if !trimmed.is_empty() {
                    summary.ignored = summary.ignored.saturating_add(1);
                }
            }
            Place::Outside => {
                if trimmed.is_empty() || trimmed.first() == Some(&b'#') {
                    continue;
                }
                if trimmed.first() != Some(&b'<') {
                    summary.ignored = summary.ignored.saturating_add(1);
                    continue;
                }
                match parse_tag(trimmed) {
                    Some(Tag::Open(name)) => match Section::from_tag(name) {
                        Some(section) => {
                            if !summary.mark(section) {
                                return Err(QdbError::UnsupportedQdb("section appears twice"));
                            }
                            place = Place::Known(section);
                        }
                        None => place = Place::Unknown(name),
                    },
                    Some(Tag::Close(_)) => {
                        return Err(QdbError::UnsupportedQdb("close tag without an open tag"));
                    }
                    Some(Tag::Meta(name, value)) => match name {
                        b"GUID" => {
                            if summary.guid.is_some() {
                                return Err(QdbError::UnsupportedQdb("GUID line appears twice"));
                            }
                            let value = std::str::from_utf8(value)
                                .map_err(|_| QdbError::BadGuid("not ASCII"))?;
                            summary.guid = Some(QdbGuid::parse(value)?);
                        }
                        b"Version" => {
                            if summary.version.is_some() {
                                return Err(QdbError::UnsupportedQdb("version line appears twice"));
                            }
                            summary.version = Some(String::from_utf8_lossy(value).into_owned());
                        }
                        _ => {}
                    },
                    None => summary.ignored = summary.ignored.saturating_add(1),
                }
            }
        }
    }
    if !matches!(place, Place::Outside) {
        return Err(QdbError::UnsupportedQdb("section is not closed"));
    }
    Ok(summary)
}

/// All rows of a table in text order, with the byte offset of each row's
/// line, and the summary.
pub fn rows(text: &[u8]) -> Result<(Vec<(usize, QdbRow<'_>)>, TableSummary), QdbError> {
    let mut found = Vec::new();
    let summary = scan_table(text, |offset, row| {
        found.push((offset, row));
        Ok(())
    })?;
    Ok((found, summary))
}

/// The line that starts at `offset`, without its line feed.
pub(crate) fn line_at(text: &[u8], offset: usize) -> Option<&[u8]> {
    let rest = text.get(offset..)?;
    match rest.iter().position(|byte| *byte == b'\n') {
        Some(end) => rest.get(..end),
        None => Some(rest),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn content_row_splits_on_first_five_colons() {
        let row = parse_row(
            Section::Content,
            b"100:8:0:235:abt.c:Bus %s hang: slaves %d",
        )
        .unwrap();
        assert_eq!(row.hash, 100);
        assert_eq!(row.ss_mask, b"8");
        assert_eq!(row.ssid, b"0");
        assert_eq!(row.line, b"235");
        assert_eq!(row.line_number(), Some(235));
        assert_eq!(row.file, b"abt.c");
        assert_eq!(row.text, b"Bus %s hang: slaves %d");
        assert_eq!(row.file_hash(), None);
        assert!(!row.stripped());
    }

    #[test]
    fn mtrace_row_has_seven_fields_with_a_tag() {
        let row = parse_row(
            Section::Mtrace,
            b"4185782465:1003|54f4091b:2:CM:I cmsds.c:=CM=:Ignore IMS REG status: sub %d",
        )
        .unwrap();
        assert_eq!(row.hash, 4_185_782_465);
        assert_eq!(row.line, b"1003|54f4091b");
        assert_eq!(row.line_number(), Some(1003));
        assert_eq!(row.file_hash(), Some(0x54f4_091b));
        assert_eq!(row.level, b"2");
        assert_eq!(row.client, b"CM");
        assert_eq!(row.file, b"I cmsds.c");
        assert_eq!(row.tag, b"=CM=");
        assert_eq!(row.text, b"Ignore IMS REG status: sub %d");
        assert!(!row.stripped());
    }

    #[test]
    fn stripped_mtrace_row_keeps_the_file_hash() {
        let row = parse_row(Section::Mtrace, b"3701894104:|cb63a4f6:::::").unwrap();
        assert!(row.stripped());
        assert_eq!(row.text, b"");
        assert_eq!(row.line_number(), None);
        assert_eq!(row.file_hash(), Some(0xcb63_a4f6));
    }

    #[test]
    fn string_row_keeps_every_colon_in_the_text() {
        let row = parse_row(Section::QtraceStr, b"4203451884:LTE Variant: Sub2 | Master").unwrap();
        assert_eq!(row.text, b"LTE Variant: Sub2 | Master");
        assert!(!row.stripped());
        assert_eq!(parse_row(Section::QtraceStr, b"5:").unwrap().text, b"");
        assert!(parse_row(Section::QtraceStr, b"5").is_none());
    }

    #[test]
    fn non_rows_are_rejected() {
        for line in [
            &b""[..],
            b"12:a:b:c:d",
            b"x12:a:b:c:d:e",
            b":a:b:c:d:e",
            b"-1:a:b:c:d:e",
            b"4294967296:a:b:c:d:e",
        ] {
            assert!(parse_row(Section::Content, line).is_none(), "{line:?}");
        }
        assert!(parse_row(Section::Mtrace, b"1:a:b:c:d:e").is_none());
        assert_eq!(
            parse_row(Section::Content, b"4294967295:a:b:c:d:e")
                .unwrap()
                .hash,
            u32::MAX
        );
        assert_eq!(
            parse_row(Section::Content, b"7:1:2:3:f.c:text\r")
                .unwrap()
                .text,
            b"text"
        );
    }

    const TABLE: &[u8] = b"# head\n<GUID> 00000000-0000-4000-8000-000000000001 <\\GUID> \n<Version> 00.10.00 <\\Version> \n<Content> \n1:a:b:2:f.c:x\nbad line\n<\\Content> \n<MtraceContent> \n2:|0a0b0c0d:::::\n<\\MtraceContent> \n<QtraceStrContent> \n3:str: with colon\n<\\QtraceStrContent> \n";

    #[test]
    fn scan_finds_sections_rows_and_metadata() {
        let (found, summary) = rows(TABLE).unwrap();
        let hashes: Vec<(Section, u32)> = found
            .iter()
            .map(|(_, row)| (row.section, row.hash))
            .collect();
        assert_eq!(
            hashes,
            vec![
                (Section::Content, 1),
                (Section::Mtrace, 2),
                (Section::QtraceStr, 3)
            ]
        );
        for (offset, row) in &found {
            assert_eq!(
                parse_row(row.section, line_at(TABLE, *offset).unwrap()),
                Some(*row)
            );
        }
        assert_eq!(summary.version.as_deref(), Some("00.10.00"));
        assert_eq!(
            summary.guid.unwrap().to_string(),
            "00000000-0000-4000-8000-000000000001"
        );
        assert_eq!(summary.sections, [true, true, true]);
        assert_eq!(summary.rows, [1, 1, 1]);
        assert_eq!(summary.stripped, 1);
        assert_eq!(summary.malformed, 1);
        assert!(summary.validate(summary.guid.unwrap()).is_ok());
        assert!(summary.validate(QdbGuid([0; 16])).is_err());
    }

    #[test]
    fn structural_errors_stop_the_scan() {
        let cases: [&[u8]; 7] = [
            b"<Content> \n1:a:b:2:f.c:x\n",
            b"<Content> \n<\\Content> \n<Content> \n<\\Content> \n",
            b"<\\Content> \n",
            b"<Content> \n<MtraceContent> \n<\\MtraceContent> \n<\\Content> \n",
            b"<Content> \n<\\MtraceContent> \n",
            b"<GUID> not-a-guid <\\GUID> \n",
            b"<Version> 1 <\\Version> \n<Version> 2 <\\Version> \n",
        ];
        for case in cases {
            assert!(rows(case).is_err(), "{:?}", String::from_utf8_lossy(case));
        }
    }

    #[test]
    fn unknown_sections_are_skipped_and_counted() {
        let (found, summary) = rows(b"<Future> \n1:a\n2:b\n<\\Future> \nloose line\n").unwrap();
        assert!(found.is_empty());
        assert_eq!(summary.ignored, 3);
    }

    #[test]
    fn validate_checks_version_guid_and_sections() {
        let guid = QdbGuid([1; 16]);
        let good = TableSummary {
            guid: Some(guid),
            version: Some(SUPPORTED_QDB_VERSION.to_owned()),
            sections: [true, true, false],
            ..TableSummary::default()
        };
        assert!(good.validate(guid).is_ok());
        let mut other_version = good.clone();
        other_version.version = Some("00.11.00".to_owned());
        assert!(other_version.validate(guid).is_err());
        let mut no_version = good.clone();
        no_version.version = None;
        assert!(no_version.validate(guid).is_err());
        let mut no_guid = good.clone();
        no_guid.guid = None;
        assert!(no_guid.validate(guid).is_err());
        let mut no_mtrace = good.clone();
        no_mtrace.sections = [true, false, true];
        assert!(no_mtrace.validate(guid).is_err());
        let mut no_content = good;
        no_content.sections = [false, true, true];
        assert!(no_content.validate(guid).is_err());
    }
}
