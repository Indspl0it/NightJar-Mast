//! The modem side of the probe and the bounded EFS tree walk.

use std::collections::VecDeque;
use std::time::Duration;

use nj_diag::cmd::info::{ExtBuildId, Verno};
use nj_efs2::path::ITEM_FILES_ROOT;
use nj_efs2::{DirListing, Efs2Path, EntryType};
use nj_qrtr::Server;

use crate::parse::{OtaCounts, bounded};

/// Deepest folder level below `/nv/item_files` that the walk lists.
pub const MAX_EFS_DEPTH: u32 = 8;

/// Most EFS entries that the walk keeps.
pub const MAX_EFS_ENTRIES: usize = 8192;

/// Most folder listings of one walk.
pub const MAX_EFS_LISTINGS: usize = 2048;

/// Most error texts that one walk keeps. Later errors are only counted.
pub const MAX_EFS_ERRORS: usize = 16;

/// Read-only modem access. Every method only reads. The OTA sample needs a log session that the
/// modem implementation starts, and the real modem of the probe cannot start one.
pub trait Modem {
    /// Every QRTR server on every node.
    ///
    /// # Errors
    /// A short text when the name service lookup fails.
    fn servers(&mut self) -> Result<Vec<Server>, String>;

    /// The DIAG VERNO response.
    ///
    /// # Errors
    /// A short text when the request fails.
    fn verno(&mut self) -> Result<Verno, String>;

    /// The DIAG EXT_BUILD_ID response.
    ///
    /// # Errors
    /// A short text when the request fails.
    fn ext_build_id(&mut self) -> Result<ExtBuildId, String>;

    /// Lists one EFS folder, read-only.
    ///
    /// # Errors
    /// A short text when the listing fails.
    fn list_efs(&mut self, path: &Efs2Path) -> Result<DirListing, String>;

    /// Samples the DIAG log stream for `window` and counts the OTA frames.
    ///
    /// # Errors
    /// A short text when the sample cannot run.
    fn ota_sample(&mut self, window: Duration) -> Result<OtaCounts, String>;
}

/// A modem that answers nothing: for hosts without QRTR and for `--no-modem`.
#[derive(Debug, Clone, Copy, Default)]
pub struct NoModem;

const NO_MODEM: &str = "no modem access on this host";

impl Modem for NoModem {
    fn servers(&mut self) -> Result<Vec<Server>, String> {
        Err(NO_MODEM.to_owned())
    }

    fn verno(&mut self) -> Result<Verno, String> {
        Err(NO_MODEM.to_owned())
    }

    fn ext_build_id(&mut self) -> Result<ExtBuildId, String> {
        Err(NO_MODEM.to_owned())
    }

    fn list_efs(&mut self, _path: &Efs2Path) -> Result<DirListing, String> {
        Err(NO_MODEM.to_owned())
    }

    fn ota_sample(&mut self, _window: Duration) -> Result<OtaCounts, String> {
        Err(NO_MODEM.to_owned())
    }
}

/// One entry of the EFS walk.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EfsNode {
    /// The full path.
    pub path: String,
    /// `file`, `dir`, `link`, `item` or `unknown`.
    pub kind: &'static str,
    /// The size in bytes.
    pub size: u32,
}

/// The result of the EFS walk.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct EfsWalk {
    /// The entries, in walk order (breadth first).
    pub nodes: Vec<EfsNode>,
    /// Folder listings sent.
    pub listings: u32,
    /// Folder listings that failed.
    pub failed: u32,
    /// The first [`MAX_EFS_ERRORS`] error texts.
    pub errors: Vec<String>,
    /// True when a bound stopped the walk early: entries, listings, depth or a modem listing
    /// that was itself cut.
    pub truncated: bool,
}

fn kind_name(kind: EntryType) -> &'static str {
    match kind {
        EntryType::File => "file",
        EntryType::Directory => "dir",
        EntryType::Link => "link",
        EntryType::ImmovableFile | EntryType::ItemFile => "item",
        EntryType::Unknown(_) => "unknown",
    }
}

impl EfsWalk {
    fn note_error(&mut self, path: &Efs2Path, text: &str) {
        self.failed = self.failed.saturating_add(1);
        if self.errors.len() < MAX_EFS_ERRORS {
            self.errors
                .push(bounded(&format!("{}: {text}", path.as_str())));
        }
    }
}

/// Walks the EFS tree below `/nv/item_files`, breadth first, read-only.
///
/// Folders at depth [`MAX_EFS_DEPTH`] are listed as entries but not opened. Links are never
/// followed. The walk stops at [`MAX_EFS_ENTRIES`] entries or [`MAX_EFS_LISTINGS`] listings
/// and sets `truncated`. A failed listing is counted and the walk goes on.
pub fn walk_efs(modem: &mut dyn Modem) -> EfsWalk {
    let mut walk = EfsWalk::default();
    let Ok(root) = Efs2Path::parse(ITEM_FILES_ROOT) else {
        walk.errors.push("bad EFS root".to_owned());
        return walk;
    };
    let mut queue = VecDeque::from([(root, 0u32)]);
    while let Some((dir, depth)) = queue.pop_front() {
        if usize::try_from(walk.listings).unwrap_or(usize::MAX) >= MAX_EFS_LISTINGS {
            walk.truncated = true;
            break;
        }
        walk.listings = walk.listings.saturating_add(1);
        let listing = match modem.list_efs(&dir) {
            Ok(listing) => listing,
            Err(text) => {
                walk.note_error(&dir, &text);
                continue;
            }
        };
        walk.truncated |= listing.truncated;
        for entry in listing.entries {
            if walk.nodes.len() >= MAX_EFS_ENTRIES {
                walk.truncated = true;
                return walk;
            }
            let Ok(path) = dir.join(&entry.name) else {
                walk.note_error(&dir, "entry name is not a valid path part");
                continue;
            };
            if entry.entry_type == EntryType::Directory {
                let child_depth = depth.saturating_add(1);
                if child_depth < MAX_EFS_DEPTH {
                    queue.push_back((path.clone(), child_depth));
                } else {
                    walk.truncated = true;
                }
            }
            walk.nodes.push(EfsNode {
                path: path.as_str().to_owned(),
                kind: kind_name(entry.entry_type),
                size: entry.size,
            });
        }
    }
    walk
}
