//! Parser for `/data/system/packages.list`.
//!
//! Each line names one installed package. The fields are separated by spaces:
//!
//! ```text
//! <package> <uid> <debuggable> <data dir> <seinfo> <gids> <profileable> <version code>
//! ```
//!
//! The bridge reads only the first two fields. Lines that do not parse, or that hold a package
//! name with characters outside `[A-Za-z0-9._]`, are skipped. A skipped line can never match.

use std::fs::File;
use std::io::Read;
use std::path::Path;

/// Location of the package list on Android.
pub const PACKAGES_LIST_PATH: &str = "/data/system/packages.list";
/// Largest package list the bridge reads (8 MiB).
pub const MAX_PACKAGES_LIST_LEN: u64 = 0x0080_0000;
/// Longest package name the bridge accepts.
pub const MAX_PACKAGE_NAME_LEN: usize = 255;
/// Number of UIDs per Android user. `uid = user_id * PER_USER_RANGE + app_id`.
pub const PER_USER_RANGE: u32 = 100_000;

/// Why the package of a UID could not be found.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum PackageError {
    /// Reading the package list failed.
    #[error("cannot read the package list: {0:?}")]
    Io(std::io::ErrorKind),
    /// The package list is larger than [`MAX_PACKAGES_LIST_LEN`].
    #[error("the package list is larger than the limit")]
    TooLarge,
    /// The package list is not UTF-8 text.
    #[error("the package list is not text")]
    NotText,
    /// No package has the app ID of the UID.
    #[error("no package has the app ID of the peer")]
    NotFound,
    /// More than one package has the app ID (a shared UID). The bridge does not accept this.
    #[error("{0} packages share the app ID of the peer")]
    SharedUid(usize),
    /// A line whose UID field has the wanted app ID holds a package name that is not valid.
    /// The bridge cannot tell which package owns the UID, so it rejects the peer.
    #[error("a malformed package list line has the app ID of the peer")]
    MalformedMatch,
}

/// One parsed line of the package list.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PackageEntry {
    /// Package name.
    pub name: String,
    /// App UID as written in the list (the UID in user 0).
    pub uid: u32,
}

/// The app ID of a UID: the UID with the Android user part removed.
pub fn app_id(uid: u32) -> u32 {
    uid.checked_rem(PER_USER_RANGE).unwrap_or(uid)
}

/// True when `name` is a package name that is safe to use in a path: 1 to 255 ASCII letters,
/// digits, `.` and `_`, starting with a letter, with no empty segment.
pub fn is_valid_package_name(name: &str) -> bool {
    let bytes = name.as_bytes();
    if bytes.is_empty() || bytes.len() > MAX_PACKAGE_NAME_LEN {
        return false;
    }
    if !bytes.first().is_some_and(u8::is_ascii_alphabetic) {
        return false;
    }
    if bytes.last() == Some(&b'.') || name.contains("..") {
        return false;
    }
    bytes
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || *b == b'.' || *b == b'_')
}

/// Parses one line. Returns `None` for a line that does not hold a valid name and UID.
pub fn parse_line(line: &str) -> Option<PackageEntry> {
    let mut fields = line.split_ascii_whitespace();
    let name = fields.next()?;
    let uid = fields.next()?.parse::<u32>().ok()?;
    if !is_valid_package_name(name) {
        return None;
    }
    Some(PackageEntry {
        name: name.to_owned(),
        uid,
    })
}

/// Parses every valid line of a package list.
pub fn parse_packages_list(text: &str) -> Vec<PackageEntry> {
    text.lines().filter_map(parse_line).collect()
}

/// Returns the one package whose app ID equals the app ID of `uid`.
///
/// Fails when no package matches, when several packages share the app ID, and when a line
/// with a matching UID field holds a name that is not valid (the owner is then ambiguous).
pub fn resolve_single_package(text: &str, uid: u32) -> Result<String, PackageError> {
    let wanted = app_id(uid);
    let mut names: Vec<String> = Vec::new();
    for line in text.lines() {
        let mut fields = line.split_ascii_whitespace();
        let (Some(name), Some(uid_field)) = (fields.next(), fields.next()) else {
            continue;
        };
        let Ok(line_uid) = uid_field.parse::<u32>() else {
            continue;
        };
        if app_id(line_uid) != wanted {
            continue;
        }
        if !is_valid_package_name(name) {
            return Err(PackageError::MalformedMatch);
        }
        names.push(name.to_owned());
    }
    names.sort();
    names.dedup();
    let count = names.len();
    match names.pop() {
        None => Err(PackageError::NotFound),
        Some(name) if count == 1 => Ok(name),
        Some(_) => Err(PackageError::SharedUid(count)),
    }
}

/// Reads a package list file. Refuses files larger than [`MAX_PACKAGES_LIST_LEN`].
pub fn read_packages_list(path: &Path) -> Result<String, PackageError> {
    let file = File::open(path).map_err(|e| PackageError::Io(e.kind()))?;
    let mut buf = Vec::new();
    file.take(MAX_PACKAGES_LIST_LEN.saturating_add(1))
        .read_to_end(&mut buf)
        .map_err(|e| PackageError::Io(e.kind()))?;
    let len = u64::try_from(buf.len()).map_err(|_| PackageError::TooLarge)?;
    if len > MAX_PACKAGES_LIST_LEN {
        return Err(PackageError::TooLarge);
    }
    String::from_utf8(buf).map_err(|_| PackageError::NotText)
}

#[cfg(test)]
mod tests {
    use super::{app_id, is_valid_package_name};

    #[test]
    fn app_id_strips_the_user_part() {
        assert_eq!(app_id(10_234), 10_234);
        assert_eq!(app_id(1_010_234), 10_234);
    }

    #[test]
    fn path_characters_are_not_valid_in_a_package_name() {
        assert!(!is_valid_package_name("../system"));
        assert!(!is_valid_package_name("dev/nightjar"));
        assert!(!is_valid_package_name("dev.nightjar-x"));
        assert!(!is_valid_package_name(""));
        assert!(is_valid_package_name("dev.nightjar.mast"));
    }
}
