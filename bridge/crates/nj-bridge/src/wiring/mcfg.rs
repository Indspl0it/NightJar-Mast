//! `KIND_MCFG_DEFAULTS`: the carrier default of modem files, read from the carrier configuration
//! image of the active modem configuration.
//!
//! The modem applies a carrier configuration image (`mcfg_sw.mbn`) when a configuration is
//! selected. The image lists the value that the operator sets for each modem file. The bridge
//! reads the image from the modem image folder of the phone and decodes it with `nj-mcfg`. This
//! is not an EFS2 read: the images are not in the modem file system, and the EFS2 allow-list is
//! not changed.
//!
//! Rules:
//!
//! * The command only reads. It changes nothing on the phone.
//! * The bridge reads images only below the folders in `mcfg_image_roots` of the active device
//!   profile. A phone whose profile has none gets `unsupported`: no folder is ever guessed.
//! * The bridge never follows a link: a link in the folder tree is skipped, so no link can lead
//!   the read out of the allowed folder.
//! * Only files whose name ends with `.mbn` are read, each at most [`MAX_IMAGE_BYTES`] bytes. The
//!   walk is bounded in depth, in folders and in files.
//! * The active configuration is found by its identifier: the image whose name or version number
//!   equals the identifier. The identity of every image is kept in memory, so only the first
//!   request reads every file; a change of an image file is seen by its size and time.
//! * When two images match and they set different values, the answer is `image_ambiguous`. The
//!   bridge never picks one at random.

use std::collections::BTreeSet;
use std::fs::{self, File, Metadata};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::SystemTime;

use nj_mcfg::{Image, MAX_IMAGE_BYTES};
use nj_proto::v1::{McfgDefault, McfgDefaultsPayload, McfgDefaultsResult};
use nj_remoteproc::ModemWatch;
use prost::Message;

use super::Registry;

/// Largest request payload: an identifier and 64 paths.
const MAX_PAYLOAD_BYTES: usize = 64 * 1024;

/// Most paths in one request.
const MAX_PATHS: usize = 64;

/// Longest path in a request, in bytes.
const MAX_PATH_BYTES: usize = 512;

/// Longest configuration identifier, in bytes.
const MAX_ID_BYTES: usize = 255;

/// Most other names of the configuration in one request.
const MAX_ALT_IDS: usize = 4;

/// Deepest folder level below an image root.
const MAX_DEPTH: usize = 8;

/// Most folder entries looked at in one walk.
const MAX_ENTRIES: usize = 16_384;

/// Most image files read in one walk.
const MAX_FILES: usize = 2_048;

/// Most matching images that one request compares.
const MAX_MATCHES: usize = 8;

/// Most identifiers that matched nothing that the index remembers.
const MAX_MISSES: usize = 16;

/// The suffix of an image file.
const IMAGE_SUFFIX: &str = ".mbn";

/// This file registers no component: the IPC handler calls [`run`].
pub(crate) fn register(_registry: &mut Registry) {}

/// What went wrong. `code` goes into the `CommandResult`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Failure {
    /// How the command is answered.
    pub(crate) kind: FailureKind,
    /// The short error code.
    pub(crate) code: &'static str,
}

/// The class of a failure.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum FailureKind {
    /// The request is not allowed or not valid.
    Refused,
    /// The phone cannot do it: no image folder in the profile.
    Unsupported,
    /// The read or the decode failed.
    Error,
}

impl std::fmt::Display for Failure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.code)
    }
}

impl std::error::Error for Failure {}

const fn failure(kind: FailureKind, code: &'static str) -> Failure {
    Failure { kind, code }
}

/// What the bridge remembers about one image file.
#[derive(Debug, Clone)]
struct Entry {
    path: PathBuf,
    len: u64,
    modified: Option<SystemTime>,
    name: Option<String>,
    versions: Vec<[u8; 4]>,
}

impl Entry {
    fn matches(&self, ids: &[Vec<u8>]) -> bool {
        ids.iter().any(|id| {
            !id.is_empty()
                && (self
                    .name
                    .as_deref()
                    .is_some_and(|name| name.as_bytes() == id.as_slice())
                    || self
                        .versions
                        .iter()
                        .any(|version| version.as_slice() == id.as_slice()))
        })
    }

    /// True when the file on the phone still has the size and time that were seen.
    fn is_current(&self) -> bool {
        fs::symlink_metadata(&self.path).is_ok_and(|meta| {
            meta.is_file() && meta.len() == self.len && modified(&meta) == self.modified
        })
    }
}

fn modified(meta: &Metadata) -> Option<SystemTime> {
    meta.modified().ok()
}

/// The identities of the image files below the roots that were scanned.
struct Index {
    roots: Vec<String>,
    entries: Vec<Entry>,
    /// The modem restart count when the index was built. A modem restart can come with a new
    /// firmware and new images, so a different count makes the index old.
    generation: u64,
    /// The identifier lists that matched no image in this index. A request for one of them is
    /// answered with no new scan.
    misses: Vec<Vec<Vec<u8>>>,
}

static INDEX: Mutex<Option<Index>> = Mutex::new(None);

/// Runs one command. `roots` are the image folders of the active device profile. Returns the
/// encoded `McfgDefaultsResult`.
pub(crate) fn run(payload: &[u8], roots: &[String]) -> Result<Vec<u8>, Failure> {
    if roots.is_empty() {
        return Err(failure(FailureKind::Unsupported, "no_image_folder"));
    }
    if payload.len() > MAX_PAYLOAD_BYTES {
        return Err(failure(FailureKind::Refused, "payload_invalid"));
    }
    let request = McfgDefaultsPayload::decode(payload)
        .map_err(|_| failure(FailureKind::Refused, "payload_invalid"))?;
    check_request(&request)?;
    let mut ids = vec![request.config_id.clone()];
    ids.extend(request.alt_ids.iter().cloned());
    let image = find_image(roots, &ids)?;
    let defaults = request
        .paths
        .iter()
        .map(|path| match image.file_value(path) {
            Some(value) => McfgDefault {
                path: path.clone(),
                present: true,
                value: value.to_vec(),
            },
            None => McfgDefault {
                path: path.clone(),
                present: false,
                value: Vec::new(),
            },
        })
        .collect();
    let image_name = image.name.clone().unwrap_or_else(|| "unnamed".to_owned());
    Ok(McfgDefaultsResult {
        image_name,
        defaults,
    }
    .encode_to_vec())
}

fn check_request(request: &McfgDefaultsPayload) -> Result<(), Failure> {
    let id_ok = !request.config_id.is_empty()
        && request.config_id.len() <= MAX_ID_BYTES
        && request.alt_ids.len() <= MAX_ALT_IDS
        && request
            .alt_ids
            .iter()
            .all(|id| !id.is_empty() && id.len() <= MAX_ID_BYTES);
    let paths_ok = request.paths.len() <= MAX_PATHS
        && request
            .paths
            .iter()
            .all(|path| path.starts_with('/') && path.len() <= MAX_PATH_BYTES);
    if id_ok && paths_ok {
        Ok(())
    } else {
        Err(failure(FailureKind::Refused, "payload_invalid"))
    }
}

/// The decoded image of the configuration `id`.
///
/// The index is built on the first request and again when the folders change, when the modem
/// restarted (a new firmware can bring new images) or when a matching file changed. The index
/// remembers each identifier list that matched nothing, so a run of requests for an unknown
/// identifier reads the files once. There is no timer: the memory ends with the next modem
/// restart.
fn find_image(roots: &[String], ids: &[Vec<u8>]) -> Result<Image, Failure> {
    let mut guard = INDEX
        .lock()
        .map_err(|_| failure(FailureKind::Error, "index_unavailable"))?;
    let generation = ModemWatch::global().generation();
    if guard
        .as_ref()
        .is_none_or(|index| index.roots != roots || index.generation != generation)
    {
        *guard = Some(build(roots, generation));
    }
    for round in 0..2 {
        let (matches, known_miss) = match guard.as_ref() {
            Some(index) => (
                index
                    .entries
                    .iter()
                    .filter(|entry| entry.matches(ids))
                    .take(MAX_MATCHES)
                    .cloned()
                    .collect::<Vec<Entry>>(),
                index.misses.iter().any(|miss| miss.as_slice() == ids),
            ),
            None => break,
        };
        let current = !matches.is_empty() && matches.iter().all(Entry::is_current);
        if current {
            return unique_image(&matches);
        }
        if matches.is_empty() && (round == 1 || known_miss) {
            if !known_miss && let Some(index) = guard.as_mut() {
                if index.misses.len() >= MAX_MISSES {
                    index.misses.remove(0);
                }
                index.misses.push(ids.to_vec());
            }
            return Err(failure(FailureKind::Error, "image_not_found"));
        }
        if round == 1 {
            return Err(failure(FailureKind::Error, "image_not_found"));
        }
        *guard = Some(build(roots, generation));
    }
    Err(failure(FailureKind::Error, "image_not_found"))
}

fn build(roots: &[String], generation: u64) -> Index {
    Index {
        roots: roots.to_vec(),
        entries: scan(roots),
        generation,
        misses: Vec::new(),
    }
}

/// The image that the matching files hold. Files that decode to the same items are one image.
fn unique_image(matches: &[Entry]) -> Result<Image, Failure> {
    let mut chosen: Option<Image> = None;
    for entry in matches {
        let bytes = read_capped(&entry.path)
            .ok_or_else(|| failure(FailureKind::Error, "image_unreadable"))?;
        let image =
            nj_mcfg::parse(&bytes).map_err(|_| failure(FailureKind::Error, "image_not_valid"))?;
        match &chosen {
            None => chosen = Some(image),
            Some(first) if first.items == image.items => {}
            Some(_) => return Err(failure(FailureKind::Error, "image_ambiguous")),
        }
    }
    chosen.ok_or_else(|| failure(FailureKind::Error, "image_not_found"))
}

/// Reads at most [`MAX_IMAGE_BYTES`] bytes of a file. A longer file gives `None`.
fn read_capped(path: &Path) -> Option<Vec<u8>> {
    let file = File::open(path).ok()?;
    let mut bytes = Vec::new();
    let limit = u64::try_from(MAX_IMAGE_BYTES).ok()?.checked_add(1)?;
    file.take(limit).read_to_end(&mut bytes).ok()?;
    (bytes.len() <= MAX_IMAGE_BYTES).then_some(bytes)
}

/// Finds the image files below `roots` and reads the identity of each one.
fn scan(roots: &[String]) -> Vec<Entry> {
    let mut found = BTreeSet::new();
    let mut seen_entries = 0_usize;
    for root in roots {
        let mut pending = vec![(PathBuf::from(root), 0_usize)];
        while let Some((folder, depth)) = pending.pop() {
            let Ok(listing) = fs::read_dir(&folder) else {
                continue;
            };
            for item in listing.flatten() {
                seen_entries = seen_entries.saturating_add(1);
                if seen_entries > MAX_ENTRIES || found.len() >= MAX_FILES {
                    break;
                }
                let path = item.path();
                // `symlink_metadata` does not follow links, so a link is neither read nor entered.
                let Ok(meta) = fs::symlink_metadata(&path) else {
                    continue;
                };
                if meta.is_dir() && depth < MAX_DEPTH {
                    pending.push((path, depth.saturating_add(1)));
                } else if meta.is_file()
                    && path
                        .file_name()
                        .and_then(|name| name.to_str())
                        .is_some_and(|name| name.ends_with(IMAGE_SUFFIX))
                {
                    found.insert(path);
                }
            }
        }
    }
    found.into_iter().filter_map(entry_of).collect()
}

fn entry_of(path: PathBuf) -> Option<Entry> {
    let meta = fs::symlink_metadata(&path).ok()?;
    let bytes = read_capped(&path)?;
    let image = nj_mcfg::parse(&bytes).ok()?;
    Some(Entry {
        path,
        len: meta.len(),
        modified: modified(&meta),
        name: image.name,
        versions: image.versions,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const GOLDEN: &[u8] = include_bytes!("../../../nj-mcfg/tests/golden/synthetic.mbn");
    const CW_STATUS: &str = "/nv/item_files/modem/mmode/ue_based_cw_status";

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    /// A folder tree with images, below the system temp folder, removed at the end.
    struct Tree(PathBuf);

    impl Tree {
        fn new(tag: &str) -> Result<Self, Box<dyn std::error::Error>> {
            let root = std::env::temp_dir().join(format!("nj-mcfg-{tag}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&root);
            fs::create_dir_all(&root)?;
            Ok(Self(root))
        }

        fn put(&self, relative: &str, bytes: &[u8]) -> Result<(), Box<dyn std::error::Error>> {
            let path = self.0.join(relative);
            if let Some(parent) = path.parent() {
                fs::create_dir_all(parent)?;
            }
            fs::write(path, bytes)?;
            Ok(())
        }

        fn roots(&self) -> Vec<String> {
            vec![self.0.to_string_lossy().into_owned()]
        }
    }

    impl Drop for Tree {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn request(id: &[u8], paths: &[&str]) -> Vec<u8> {
        McfgDefaultsPayload {
            config_id: id.to_vec(),
            paths: paths.iter().map(|p| (*p).to_owned()).collect(),
            alt_ids: Vec::new(),
        }
        .encode_to_vec()
    }

    /// The tests share the index, so they run one at a time, each from an empty index.
    fn reset() -> std::sync::MutexGuard<'static, ()> {
        static SERIAL: Mutex<()> = Mutex::new(());
        let serial = SERIAL
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Ok(mut guard) = INDEX.lock() {
            *guard = None;
        }
        serial
    }

    #[test]
    fn a_phone_without_an_image_folder_is_unsupported() {
        let got = run(&request(b"x", &[CW_STATUS]), &[]);
        assert_eq!(
            got.err(),
            Some(failure(FailureKind::Unsupported, "no_image_folder"))
        );
    }

    #[test]
    fn a_bad_request_is_refused() {
        let roots = vec!["/nonexistent".to_owned()];
        let refused = Some(failure(FailureKind::Refused, "payload_invalid"));
        assert_eq!(run(&[0xFF, 0xFF], &roots).err(), refused);
        assert_eq!(run(&request(b"", &[CW_STATUS]), &roots).err(), refused);
        assert_eq!(run(&request(b"x", &["relative"]), &roots).err(), refused);
        assert_eq!(
            run(&request(&[7; 256], &[CW_STATUS]), &roots).err(),
            refused
        );
        let many: Vec<String> = (0..65).map(|i| format!("/p{i}")).collect();
        let refs: Vec<&str> = many.iter().map(String::as_str).collect();
        assert_eq!(run(&request(b"x", &refs), &roots).err(), refused);
    }

    #[test]
    fn the_image_is_found_by_its_name_and_gives_the_values() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("find")?;
        tree.put("generic/Region/Op/VoLTE/mcfg_sw.mbn", GOLDEN)?;
        tree.put("generic/Region/Op/notes.txt", b"not an image")?;
        tree.put("generic/Region/Op/broken/mcfg_sw.mbn", b"not an elf")?;
        let out = run(
            &request(b"Synthetic_volte", &[CW_STATUS, "/nv/none"]),
            &tree.roots(),
        )?;
        let result = McfgDefaultsResult::decode(out.as_slice())?;
        assert_eq!(result.image_name, "Synthetic_volte");
        assert_eq!(result.defaults.len(), 2);
        let first = result.defaults.first().ok_or("missing first")?;
        assert!(first.present);
        assert_eq!(first.value, vec![0x07, 0x01]);
        let second = result.defaults.get(1).ok_or("missing second")?;
        assert!(!second.present);
        assert!(second.value.is_empty());
        Ok(())
    }

    #[test]
    fn the_image_is_found_by_its_version_number() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("version")?;
        tree.put("a/mcfg_sw.mbn", GOLDEN)?;
        let out = run(
            &request(&[0x32, 0x1A, 0x01, 0x0A], &[CW_STATUS]),
            &tree.roots(),
        )?;
        assert_eq!(
            McfgDefaultsResult::decode(out.as_slice())?.defaults.len(),
            1
        );
        Ok(())
    }

    #[test]
    fn an_other_name_of_the_configuration_finds_the_image() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("alt")?;
        tree.put("a/mcfg_sw.mbn", GOLDEN)?;
        let payload = McfgDefaultsPayload {
            config_id: vec![0xDE, 0xAD, 0xBE, 0xEF, 1, 2, 3, 4],
            paths: vec![CW_STATUS.to_owned()],
            alt_ids: vec![b"Synthetic_volte".to_vec()],
        }
        .encode_to_vec();
        let out = run(&payload, &tree.roots())?;
        assert_eq!(
            McfgDefaultsResult::decode(out.as_slice())?.image_name,
            "Synthetic_volte"
        );
        Ok(())
    }

    #[test]
    fn an_unknown_identifier_is_not_found() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("unknown")?;
        tree.put("a/mcfg_sw.mbn", GOLDEN)?;
        let got = run(&request(b"Other_config", &[CW_STATUS]), &tree.roots());
        assert_eq!(
            got.err(),
            Some(failure(FailureKind::Error, "image_not_found"))
        );
        Ok(())
    }

    #[test]
    fn an_unknown_identifier_is_remembered_until_the_modem_restarts() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("miss")?;
        tree.put("a/mcfg_sw.mbn", GOLDEN)?;
        let missing = Some(failure(FailureKind::Error, "image_not_found"));
        assert_eq!(
            run(&request(b"Later_config", &[CW_STATUS]), &tree.roots()).err(),
            missing
        );
        // The same identifier list asks again with no new scan: an image that appears now is
        // not seen, so the files are not read again and again.
        tree.put("b/mcfg_sw.mbn", GOLDEN)?;
        let known = INDEX
            .lock()
            .map_err(|_| "index lock")?
            .as_ref()
            .map(|index| (index.entries.len(), index.misses.len()));
        assert_eq!(known, Some((1, 1)));
        assert_eq!(
            run(&request(b"Later_config", &[CW_STATUS]), &tree.roots()).err(),
            missing
        );
        let after = INDEX
            .lock()
            .map_err(|_| "index lock")?
            .as_ref()
            .map(|index| (index.entries.len(), index.misses.len()));
        assert_eq!(after, Some((1, 1)));
        // A request for another identifier is not a known miss, so the index answers it.
        let out = run(&request(b"Synthetic_volte", &[CW_STATUS]), &tree.roots())?;
        assert_eq!(
            McfgDefaultsResult::decode(out.as_slice())?.image_name,
            "Synthetic_volte"
        );
        Ok(())
    }

    #[test]
    fn the_same_image_in_two_folders_is_one_image() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("twice")?;
        tree.put("a/mcfg_sw.mbn", GOLDEN)?;
        tree.put("b/mcfg_sw.mbn", GOLDEN)?;
        run(&request(b"Synthetic_volte", &[CW_STATUS]), &tree.roots())?;
        Ok(())
    }

    #[test]
    fn two_images_with_one_name_and_different_values_are_ambiguous() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("ambiguous")?;
        tree.put("a/mcfg_sw.mbn", GOLDEN)?;
        // The value of the `ue_based_cw_status` item is the two bytes after its path.
        let mut other = GOLDEN.to_vec();
        let marker = CW_STATUS.as_bytes();
        let at = other
            .windows(marker.len())
            .position(|window| window == marker)
            .ok_or("path not in the golden image")?;
        let value_at = at.saturating_add(marker.len()).saturating_add(5);
        *other.get_mut(value_at).ok_or("value out of range")? = 0x09;
        tree.put("b/mcfg_sw.mbn", &other)?;
        let got = run(&request(b"Synthetic_volte", &[CW_STATUS]), &tree.roots());
        assert_eq!(
            got.err(),
            Some(failure(FailureKind::Error, "image_ambiguous"))
        );
        Ok(())
    }

    #[cfg(unix)]
    #[test]
    fn a_link_in_the_folder_is_not_followed() -> TestResult {
        let _serial = reset();
        let tree = Tree::new("link")?;
        let outside = Tree::new("outside")?;
        outside.put("mcfg_sw.mbn", GOLDEN)?;
        std::os::unix::fs::symlink(outside.0.join("mcfg_sw.mbn"), tree.0.join("link.mbn"))?;
        std::os::unix::fs::symlink(&outside.0, tree.0.join("dir"))?;
        let got = run(&request(b"Synthetic_volte", &[CW_STATUS]), &tree.roots());
        assert_eq!(
            got.err(),
            Some(failure(FailureKind::Error, "image_not_found"))
        );
        Ok(())
    }
}
