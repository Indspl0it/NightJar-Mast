//! Bounded, read-only access to `/sys/class/remoteproc` and `/sys/class/devcoredump`.
//!
//! Only two attributes are ever opened, both read-only: `name` and `state`. The device
//! coredump class is only listed, never opened. Each read stops after [`MAX_ATTR_LEN`] bytes,
//! and a directory scan stops after [`MAX_ENTRIES`] entries.

use std::fs::{self, File};
use std::io::{self, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

/// The remoteproc class directory on a device.
pub const DEFAULT_ROOT: &str = "/sys/class/remoteproc";

/// The device coredump class directory on a device. The kernel adds one entry per saved
/// crash dump (`devcd1`, `devcd2`, ...).
pub const DEFAULT_DEVCOREDUMP_ROOT: &str = "/sys/class/devcoredump";

/// The longest attribute text that is accepted, in bytes.
pub const MAX_ATTR_LEN: usize = 64;

/// The number of bytes one attribute read asks for: one more than the limit, so that a longer
/// value is seen and refused.
const ATTR_READ_LIMIT: u64 = 65;

/// The most directory entries that one scan looks at.
pub const MAX_ENTRIES: usize = 64;

/// The longest directory entry name that is accepted, in bytes.
pub const MAX_ENTRY_NAME_LEN: usize = 64;

/// The text that a modem processor name contains when the profile names none.
pub const DEFAULT_NAME_MATCH: &str = "mss";

/// The attribute with the processor name.
const NAME_ATTR: &str = "name";

/// The attribute with the processor state.
const STATE_ATTR: &str = "state";

/// Reads one attribute file, at most [`MAX_ATTR_LEN`] bytes.
///
/// White space and NUL bytes at both ends are removed.
///
/// # Errors
/// The I/O error of the open or the read. `InvalidData` when the value is longer than
/// [`MAX_ATTR_LEN`] or is not ASCII text.
pub fn read_attr(path: &Path) -> io::Result<String> {
    let mut file = File::open(path)?;
    read_open_attr(&mut file)
}

/// Reads an attribute file that is already open, from its start, at most [`MAX_ATTR_LEN`]
/// bytes. A sysfs attribute must be read again from the start after a change notice.
///
/// # Errors
/// See [`read_attr`].
pub fn read_open_attr(file: &mut File) -> io::Result<String> {
    file.seek(SeekFrom::Start(0))?;
    let mut bytes = Vec::with_capacity(MAX_ATTR_LEN);
    file.by_ref()
        .take(ATTR_READ_LIMIT)
        .read_to_end(&mut bytes)?;
    if bytes.len() > MAX_ATTR_LEN {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "attribute value is too long",
        ));
    }
    if !bytes.is_ascii() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "attribute value is not ASCII text",
        ));
    }
    let text = String::from_utf8(bytes)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "attribute is not text"))?;
    Ok(text
        .trim_matches(|c: char| c.is_ascii_whitespace() || c == '\0')
        .to_owned())
}

/// One remote processor directory and its name.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ModemNode {
    /// The directory entry name, for example `remoteproc1`.
    pub entry: String,
    /// The directory, for example `/sys/class/remoteproc/remoteproc1`.
    pub dir: PathBuf,
    /// The processor name from the `name` attribute, for example `mss`.
    pub name: String,
}

impl ModemNode {
    /// Reads the `state` attribute text.
    ///
    /// # Errors
    /// See [`read_attr`].
    pub fn read_state_text(&self) -> io::Result<String> {
        read_attr(&self.dir.join(STATE_ATTR))
    }

    /// Opens the `state` attribute read-only, to wait on it for a kernel change notice.
    ///
    /// # Errors
    /// The I/O error of the open.
    pub fn open_state(&self) -> io::Result<File> {
        File::open(self.dir.join(STATE_ATTR))
    }
}

/// Lists the entry names of a class directory, at most [`MAX_ENTRIES`], sorted. Bad entry
/// names are left out. A directory that does not exist gives an empty list, because the
/// device coredump class appears only with the first dump.
///
/// # Errors
/// The I/O error of the listing, except "not found".
pub fn list_entries(dir: &Path) -> io::Result<Vec<String>> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(err) => return Err(err),
    };
    let mut names = Vec::new();
    for entry in entries.take(MAX_ENTRIES) {
        let Ok(entry) = entry else {
            continue;
        };
        if let Some(name) = entry.file_name().to_str().filter(|n| is_valid_entry(n)) {
            names.push(name.to_owned());
        }
    }
    names.sort();
    Ok(names)
}

/// The result of one scan for the modem processor.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Discovery {
    /// The selected modem processor. `None` when no name matched.
    pub node: Option<ModemNode>,
    /// The entries that the scan looked at.
    pub scanned: usize,
    /// True when the directory had more than [`MAX_ENTRIES`] entries. The rest were not read.
    pub truncated: bool,
    /// Entries with a bad entry name, or a `name` attribute that could not be read.
    pub unreadable: usize,
    /// The number of processors that matched as well as the selected one. More than 1 means
    /// the choice was not unique; the entry with the lowest name was taken.
    pub matches: usize,
}

/// How well a processor name matches. Lower is better.
fn rank(name: &str, hint: Option<&str>) -> Option<u8> {
    let name = name.to_ascii_lowercase();
    if let Some(hint) = hint {
        if name == hint {
            return Some(0);
        }
        if name.contains(hint) {
            return Some(1);
        }
    }
    if name == DEFAULT_NAME_MATCH {
        return Some(2);
    }
    if name.contains(DEFAULT_NAME_MATCH) {
        return Some(3);
    }
    None
}

/// True for a directory entry name that is safe to join to the root and to log.
fn is_valid_entry(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= MAX_ENTRY_NAME_LEN
        && !name.starts_with('.')
        && name.bytes().all(|b| b.is_ascii_graphic() && b != b'/')
}

/// Finds the modem processor under `root` by its `name` attribute, never by the entry index.
///
/// The best match wins, in this order: the name equals `hint`, the name contains `hint`, the
/// name equals `mss`, the name contains `mss`. Letter case is ignored. An empty `hint` counts
/// as no hint. When more processors match equally well, the entry with the lowest name wins,
/// so the choice is stable, and [`Discovery::matches`] reports the count.
///
/// # Errors
/// The I/O error when `root` cannot be listed. A single bad entry is counted in
/// [`Discovery::unreadable`] and skipped.
pub fn find_modem(root: &Path, hint: Option<&str>) -> io::Result<Discovery> {
    let hint = hint
        .map(|h| h.trim().to_ascii_lowercase())
        .filter(|h| !h.is_empty());
    let mut discovery = Discovery::default();
    let mut best: Option<(u8, String, String)> = None;
    let mut entries = fs::read_dir(root)?;

    while discovery.scanned < MAX_ENTRIES {
        let Some(entry) = entries.next() else {
            break;
        };
        discovery.scanned = discovery.scanned.saturating_add(1);
        let Ok(entry) = entry else {
            discovery.unreadable = discovery.unreadable.saturating_add(1);
            continue;
        };
        let file_name = entry.file_name();
        let Some(entry_name) = file_name.to_str().filter(|n| is_valid_entry(n)) else {
            discovery.unreadable = discovery.unreadable.saturating_add(1);
            continue;
        };
        let Ok(name) = read_attr(&root.join(entry_name).join(NAME_ATTR)) else {
            discovery.unreadable = discovery.unreadable.saturating_add(1);
            continue;
        };
        let Some(score) = rank(&name, hint.as_deref()) else {
            continue;
        };
        match &best {
            Some((best_score, best_entry, _))
                if (*best_score, best_entry.as_str()) < (score, entry_name) =>
            {
                if *best_score == score {
                    discovery.matches = discovery.matches.saturating_add(1);
                }
            }
            Some((best_score, _, _)) => {
                discovery.matches = if *best_score == score {
                    discovery.matches.saturating_add(1)
                } else {
                    1
                };
                best = Some((score, entry_name.to_owned(), name));
            }
            None => {
                discovery.matches = 1;
                best = Some((score, entry_name.to_owned(), name));
            }
        }
    }
    if discovery.scanned >= MAX_ENTRIES && entries.next().is_some() {
        discovery.truncated = true;
    }

    discovery.node = best.map(|(_, entry, name)| ModemNode {
        dir: root.join(&entry),
        entry,
        name,
    });
    Ok(discovery)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rank_prefers_the_hint_then_mss() {
        assert_eq!(rank("modem", Some("modem")), Some(0));
        assert_eq!(rank("modem-pas", Some("modem")), Some(1));
        assert_eq!(rank("mss", Some("modem")), Some(2));
        assert_eq!(rank("4080000.mss", None), Some(3));
        assert_eq!(rank("MSS", None), Some(2));
        assert_eq!(rank("adsp", None), None);
        assert_eq!(rank("cdsp", Some("modem")), None);
    }

    #[test]
    fn entry_names_are_checked() {
        assert!(is_valid_entry("remoteproc0"));
        assert!(!is_valid_entry(""));
        assert!(!is_valid_entry(".hidden"));
        assert!(!is_valid_entry("a b"));
        assert!(!is_valid_entry(
            &"r".repeat(MAX_ENTRY_NAME_LEN.saturating_add(1))
        ));
    }
}
