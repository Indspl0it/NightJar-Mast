//! Bounded, read-only file access below a root folder.
//!
//! The probe reads phone files through [`Fs`], so tests can give it a fake tree. [`RootFs`]
//! maps an absolute phone path below its root (`/` on the phone).

use std::fs::File;
use std::io::Read;
use std::path::{Path, PathBuf};

/// Most names returned by one folder listing.
pub const MAX_LIST: usize = 512;

/// Read-only file access.
pub trait Fs {
    /// At most `limit` bytes of the file at the absolute `path`. `None` when it cannot be
    /// read.
    fn read(&self, path: &str, limit: usize) -> Option<Vec<u8>>;

    /// The names in the folder at `path`, sorted, at most `limit` (and [`MAX_LIST`]). Empty
    /// when the folder cannot be read.
    fn list(&self, path: &str, limit: usize) -> Vec<String>;

    /// True when something is at `path`. A link counts, also when its target is missing.
    fn exists(&self, path: &str) -> bool;

    /// The process ids in `/proc`. `None` when `/proc` cannot be read or the list may be
    /// incomplete. This default reads one bounded listing, so a full listing of
    /// [`MAX_LIST`] names counts as incomplete.
    fn pids(&self) -> Option<Vec<u32>> {
        if !self.exists(PROC) {
            return None;
        }
        let names = self.list(PROC, MAX_LIST);
        if names.len() >= MAX_LIST {
            return None;
        }
        Some(
            names
                .iter()
                .map(String::as_str)
                .filter_map(parse_pid)
                .collect(),
        )
    }
}

/// The process folder.
const PROC: &str = "/proc";

/// Most `/proc` entries that [`RootFs::pids`] looks at. More entries make the list incomplete.
pub const MAX_PROC_ENTRIES: usize = 65_536;

/// The process id that a `/proc` entry name holds: decimal digits only.
fn parse_pid(name: &str) -> Option<u32> {
    if name.is_empty() || !name.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    name.parse().ok()
}

/// The real file system below `root`.
#[derive(Debug, Clone)]
pub struct RootFs {
    root: PathBuf,
}

impl RootFs {
    /// Files below `root`. `RootFs::new("/")` reads the phone itself.
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self { root: root.into() }
    }

    fn map(&self, path: &str) -> Option<PathBuf> {
        let rel = path.trim_start_matches('/');
        // A probe path never goes up. A path with `..` is refused, not resolved.
        if Path::new(rel)
            .components()
            .any(|c| !matches!(c, std::path::Component::Normal(_)))
        {
            return None;
        }
        Some(self.root.join(rel))
    }
}

impl Fs for RootFs {
    fn read(&self, path: &str, limit: usize) -> Option<Vec<u8>> {
        let file = File::open(self.map(path)?).ok()?;
        let mut out = Vec::new();
        file.take(u64::try_from(limit).unwrap_or(u64::MAX))
            .read_to_end(&mut out)
            .ok()?;
        Some(out)
    }

    fn list(&self, path: &str, limit: usize) -> Vec<String> {
        let Some(dir) = self.map(path) else {
            return Vec::new();
        };
        let Ok(entries) = std::fs::read_dir(dir) else {
            return Vec::new();
        };
        let cap = limit.min(MAX_LIST);
        let mut names: Vec<String> = entries
            .filter_map(Result::ok)
            .filter_map(|e| e.file_name().into_string().ok())
            .take(MAX_LIST)
            .collect();
        names.sort();
        names.truncate(cap);
        names
    }

    fn exists(&self, path: &str) -> bool {
        self.map(path)
            .is_some_and(|p| std::fs::symlink_metadata(p).is_ok())
    }

    /// Reads up to [`MAX_PROC_ENTRIES`] entries of `/proc`, not limited by [`MAX_LIST`]. An
    /// entry that cannot be read or more entries than the limit make the list incomplete.
    fn pids(&self) -> Option<Vec<u32>> {
        let entries = std::fs::read_dir(self.map(PROC)?).ok()?;
        let mut pids = Vec::new();
        for (seen, entry) in entries.enumerate() {
            if seen >= MAX_PROC_ENTRIES {
                return None;
            }
            let name = entry.ok()?.file_name();
            if let Some(pid) = name.to_str().and_then(parse_pid) {
                pids.push(pid);
            }
        }
        Some(pids)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parent_parts_are_refused() {
        let fs = RootFs::new("/");
        assert!(fs.map("/a/../b").is_none());
        assert!(fs.map("/vendor/etc").is_some());
        assert!(!fs.exists("/../etc"));
    }

    #[test]
    fn pid_names_are_decimal_digits_only() {
        assert_eq!(parse_pid("1234"), Some(1234));
        assert_eq!(parse_pid("self"), None);
        assert_eq!(parse_pid(""), None);
        assert_eq!(parse_pid("+12"), None);
        assert_eq!(parse_pid("99999999999"), None);
    }
}
