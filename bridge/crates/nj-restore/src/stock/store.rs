//! The snapshot folder `stock/` in the bridge state folder.
//!
//! The folder is owned by root, mode 0700, with files at mode 0600. It holds:
//!
//! - `snapshot.json`: the current generation;
//! - `snapshot.prev.json`: the generation before it;
//! - `salt`: 32 random bytes, made once with the first snapshot. They never leave the bridge.
//!
//! A write builds the whole file in memory, writes `snapshot.json.tmp`, syncs it, renames the
//! current file to `snapshot.prev.json`, renames the temporary file to `snapshot.json` and syncs
//! the folder. A crash at any step leaves at least one complete, valid generation. A load takes
//! the newest generation whose hash is right.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

use super::model::{MAX_FILE_BYTES, ParseError, Snapshot};

/// The name of the snapshot folder inside the bridge state folder.
pub const STOCK_DIR: &str = "stock";
/// The current generation.
pub const CURRENT_FILE: &str = "snapshot.json";
/// The generation before the current one.
pub const PREVIOUS_FILE: &str = "snapshot.prev.json";
/// The file that a write builds before it replaces the current one.
pub const TEMP_FILE: &str = "snapshot.json.tmp";
/// The file with the salt of the SIM keys.
pub const SALT_FILE: &str = "salt";
/// The number of salt bytes.
pub const SALT_BYTES: usize = 32;

/// What a load found.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Loaded {
    /// There is no snapshot file.
    None,
    /// The newest valid generation.
    Snapshot(Box<Snapshot>),
    /// Both generations (or the only one) failed their hash or their format.
    Damaged,
    /// A file has a higher schema than this build knows. This build reads nothing from it and
    /// never writes over it.
    NewerSchema,
}

/// Why the store cannot write.
#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    /// A file operation failed.
    #[error("{op}: {source}")]
    Io {
        /// What the store did.
        op: &'static str,
        /// The cause.
        source: io::Error,
    },
    /// The snapshot is larger than the file limit, or breaks a bound of the model.
    #[error("the snapshot is over a bound")]
    OverBound,
    /// The folder holds a snapshot of a higher schema.
    #[error("the snapshot is from a newer NightJar")]
    NewerSchema,
}

fn io_err(op: &'static str) -> impl FnOnce(io::Error) -> StoreError {
    move |source| StoreError::Io { op, source }
}

/// The snapshot folder.
#[derive(Clone, Debug)]
pub struct Store {
    dir: PathBuf,
}

impl Store {
    /// The store in `state_dir/stock`.
    pub fn new(state_dir: &Path) -> Self {
        Self {
            dir: state_dir.join(STOCK_DIR),
        }
    }

    /// The folder path.
    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// True when the folder exists.
    pub fn exists(&self) -> bool {
        self.dir.is_dir()
    }

    /// Reads both generations and gives the newest valid one.
    pub fn load(&self) -> Loaded {
        let current = self.read_file(CURRENT_FILE);
        let previous = self.read_file(PREVIOUS_FILE);
        let mut best: Option<Snapshot> = None;
        let mut newer = false;
        let mut seen = false;
        for outcome in [current, previous] {
            match outcome {
                FileRead::Missing => {}
                FileRead::Parsed(snapshot) => {
                    seen = true;
                    if best
                        .as_ref()
                        .is_none_or(|best| snapshot.generation > best.generation)
                    {
                        best = Some(snapshot);
                    }
                }
                FileRead::Failed(ParseError::NewerSchema) => {
                    seen = true;
                    newer = true;
                }
                FileRead::Failed(ParseError::Damaged) => seen = true,
            }
        }
        // A newer schema in either file wins over everything: this build must not write over it.
        if newer {
            return Loaded::NewerSchema;
        }
        match best {
            Some(snapshot) => Loaded::Snapshot(Box::new(snapshot)),
            None if seen => Loaded::Damaged,
            None => Loaded::None,
        }
    }

    fn read_file(&self, name: &str) -> FileRead {
        let path = self.dir.join(name);
        let mut file = match File::open(&path) {
            Ok(file) => file,
            Err(err) if err.kind() == io::ErrorKind::NotFound => return FileRead::Missing,
            Err(err) => {
                log::warn!("stock: {name} cannot be opened: {err}");
                return FileRead::Failed(ParseError::Damaged);
            }
        };
        let limit = u64::try_from(MAX_FILE_BYTES.saturating_add(1)).unwrap_or(u64::MAX);
        let mut bytes = Vec::new();
        if let Err(err) = (&mut file).take(limit).read_to_end(&mut bytes) {
            log::warn!("stock: {name} cannot be read: {err}");
            return FileRead::Failed(ParseError::Damaged);
        }
        let Ok(text) = String::from_utf8(bytes) else {
            return FileRead::Failed(ParseError::Damaged);
        };
        match Snapshot::from_file_text(&text) {
            Ok(snapshot) => FileRead::Parsed(snapshot),
            Err(err) => {
                log::warn!("stock: {name} is not usable: {err:?}");
                FileRead::Failed(err)
            }
        }
    }

    /// Writes `snapshot` as the next generation. The generation number becomes one more than the
    /// newest valid generation on disk. The write is refused when the folder holds a snapshot of
    /// a higher schema, or when the snapshot is over a bound.
    pub fn save(&self, snapshot: &mut Snapshot) -> Result<(), StoreError> {
        let next = match self.load() {
            Loaded::NewerSchema => return Err(StoreError::NewerSchema),
            Loaded::Snapshot(current) => current.generation.saturating_add(1),
            // Over a damaged pair a new generation starts above anything that was there.
            Loaded::Damaged | Loaded::None => snapshot.generation.saturating_add(1),
        };
        if !snapshot.within_bounds() {
            return Err(StoreError::OverBound);
        }
        let previous_generation = snapshot.generation;
        snapshot.generation = next.max(previous_generation.saturating_add(1));
        let text = snapshot.to_file_text();
        if text.len() > MAX_FILE_BYTES {
            snapshot.generation = previous_generation;
            return Err(StoreError::OverBound);
        }
        let result = self.write_generation(&text);
        if result.is_err() {
            snapshot.generation = previous_generation;
        }
        result
    }

    fn write_generation(&self, text: &str) -> Result<(), StoreError> {
        ensure_private_dir(&self.dir).map_err(io_err("create the snapshot folder"))?;
        let temp = self.dir.join(TEMP_FILE);
        let current = self.dir.join(CURRENT_FILE);
        let previous = self.dir.join(PREVIOUS_FILE);
        {
            let mut file = open_private(&temp).map_err(io_err("create the snapshot file"))?;
            file.write_all(text.as_bytes())
                .map_err(io_err("write the snapshot file"))?;
            file.sync_all().map_err(io_err("sync the snapshot file"))?;
        }
        if current.exists() {
            fs::rename(&current, &previous).map_err(io_err("keep the previous generation"))?;
        }
        fs::rename(&temp, &current).map_err(io_err("replace the snapshot file"))?;
        sync_dir(&self.dir).map_err(io_err("sync the snapshot folder"))
    }

    /// The salt of the SIM keys. It is made once from `/dev/urandom` and kept. A salt file of the
    /// wrong length is never replaced, because every SIM key depends on it: that gives an error.
    pub fn salt(&self) -> Result<Vec<u8>, StoreError> {
        let path = self.dir.join(SALT_FILE);
        match fs::read(&path) {
            Ok(bytes) if bytes.len() == SALT_BYTES => return Ok(bytes),
            Ok(_) => {
                return Err(StoreError::Io {
                    op: "read the salt",
                    source: io::Error::new(io::ErrorKind::InvalidData, "the salt has a wrong size"),
                });
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => {}
            Err(err) => return Err(io_err("read the salt")(err)),
        }
        ensure_private_dir(&self.dir).map_err(io_err("create the snapshot folder"))?;
        let mut bytes = vec![0u8; SALT_BYTES];
        random_bytes(&mut bytes).map_err(io_err("read random bytes"))?;
        let temp = self.dir.join("salt.tmp");
        {
            let mut file = open_private(&temp).map_err(io_err("create the salt file"))?;
            file.write_all(&bytes).map_err(io_err("write the salt"))?;
            file.sync_all().map_err(io_err("sync the salt"))?;
        }
        // A second bridge cannot run (the instance lock), so no other writer can race this.
        fs::rename(&temp, &path).map_err(io_err("keep the salt"))?;
        sync_dir(&self.dir).map_err(io_err("sync the snapshot folder"))?;
        Ok(bytes)
    }
}

/// Fills `buf` from the kernel random source.
#[cfg(unix)]
fn random_bytes(buf: &mut [u8]) -> io::Result<()> {
    File::open("/dev/urandom")?.read_exact(buf)
}

/// Fills `buf` from the standard library hasher seeds. The bridge runs on Android only; this
/// branch lets the unit tests run on a development machine without `/dev/urandom`.
#[cfg(not(unix))]
fn random_bytes(buf: &mut [u8]) -> io::Result<()> {
    use std::hash::{BuildHasher, Hasher};
    let state = std::collections::hash_map::RandomState::new();
    for chunk in buf.chunks_mut(8) {
        let mut hasher = state.build_hasher();
        hasher.write_usize(chunk.len());
        let word = hasher.finish().to_le_bytes();
        for (slot, byte) in chunk.iter_mut().zip(word.iter()) {
            *slot = *byte;
        }
    }
    Ok(())
}

enum FileRead {
    Missing,
    Parsed(Snapshot),
    Failed(ParseError),
}

#[cfg(unix)]
fn open_private(path: &Path) -> io::Result<File> {
    use std::os::unix::fs::OpenOptionsExt;
    OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(path)
}

#[cfg(not(unix))]
fn open_private(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .open(path)
}

#[cfg(unix)]
pub(crate) fn ensure_private_dir(dir: &Path) -> io::Result<()> {
    use std::os::unix::fs::DirBuilderExt;
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(dir)
}

#[cfg(not(unix))]
pub(crate) fn ensure_private_dir(dir: &Path) -> io::Result<()> {
    fs::create_dir_all(dir)
}

#[cfg(unix)]
pub(crate) fn sync_dir(dir: &Path) -> io::Result<()> {
    File::open(dir)?.sync_all()
}

#[cfg(not(unix))]
pub(crate) fn sync_dir(_dir: &Path) -> io::Result<()> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use super::super::model::{Item, Origin, State, put_item};
    use super::*;

    fn temp_state_dir(tag: &str) -> PathBuf {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("nj-stock-{tag}-{}-{n}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let _ = fs::create_dir_all(&dir);
        dir
    }

    fn snapshot(value: &str) -> Snapshot {
        let mut snapshot = Snapshot::new(Origin::Fresh, 1, "CPH2649");
        put_item(
            &mut snapshot.global,
            "airplane",
            Item::live(State::Value(value.to_owned()), 1),
        );
        snapshot
    }

    fn generation(store: &Store) -> Option<u64> {
        match store.load() {
            Loaded::Snapshot(s) => Some(s.generation),
            _ => None,
        }
    }

    #[test]
    fn a_missing_folder_loads_as_none() {
        let dir = temp_state_dir("none");
        assert_eq!(Store::new(&dir).load(), Loaded::None);
    }

    #[test]
    fn saves_count_generations_and_keep_the_previous_file() {
        let dir = temp_state_dir("gen");
        let store = Store::new(&dir);
        let mut first = snapshot("0");
        assert!(store.save(&mut first).is_ok());
        assert_eq!(generation(&store), Some(1));
        let mut second = snapshot("1");
        assert!(store.save(&mut second).is_ok());
        assert_eq!(generation(&store), Some(2));
        assert!(store.dir().join(PREVIOUS_FILE).is_file());
        assert!(!store.dir().join(TEMP_FILE).exists());
    }

    #[test]
    fn a_damaged_current_file_falls_back_to_the_previous_generation() {
        let dir = temp_state_dir("fallback");
        let store = Store::new(&dir);
        let mut first = snapshot("0");
        let mut second = snapshot("1");
        assert!(store.save(&mut first).is_ok());
        assert!(store.save(&mut second).is_ok());
        assert!(fs::write(store.dir().join(CURRENT_FILE), b"{\"schema\":1,").is_ok());
        assert_eq!(generation(&store), Some(1));
    }

    #[test]
    fn a_torn_temporary_file_is_ignored() {
        let dir = temp_state_dir("torn");
        let store = Store::new(&dir);
        let mut first = snapshot("0");
        assert!(store.save(&mut first).is_ok());
        assert!(fs::write(store.dir().join(TEMP_FILE), b"{\"sch").is_ok());
        assert_eq!(generation(&store), Some(1));
        let mut next = snapshot("1");
        assert!(store.save(&mut next).is_ok());
        assert_eq!(generation(&store), Some(2));
    }

    #[test]
    fn two_damaged_generations_load_as_damaged() {
        let dir = temp_state_dir("both");
        let store = Store::new(&dir);
        assert!(ensure_private_dir(store.dir()).is_ok());
        assert!(fs::write(store.dir().join(CURRENT_FILE), b"x").is_ok());
        assert!(fs::write(store.dir().join(PREVIOUS_FILE), b"y").is_ok());
        assert_eq!(store.load(), Loaded::Damaged);
    }

    #[test]
    fn a_higher_schema_is_never_written_over() {
        let dir = temp_state_dir("newer");
        let store = Store::new(&dir);
        assert!(ensure_private_dir(store.dir()).is_ok());
        let newer = b"{\"schema\":2}";
        assert!(fs::write(store.dir().join(CURRENT_FILE), newer).is_ok());
        assert_eq!(store.load(), Loaded::NewerSchema);
        let mut snap = snapshot("0");
        assert!(matches!(
            store.save(&mut snap),
            Err(StoreError::NewerSchema)
        ));
        assert_eq!(
            fs::read(store.dir().join(CURRENT_FILE)).ok(),
            Some(newer.to_vec())
        );
    }

    #[test]
    fn a_snapshot_over_a_bound_is_refused_and_nothing_is_written() {
        let dir = temp_state_dir("bound");
        let store = Store::new(&dir);
        let mut snap = snapshot("0");
        for n in 0..=super::super::model::MAX_SIM_SECTIONS {
            snap.sims.insert(
                super::super::hmac::to_hex(&[u8::try_from(n).unwrap_or(0); 16]),
                super::super::model::SimSection {
                    first_slot: 0,
                    captured_ms: 0,
                    items: super::super::model::Items::new(),
                },
            );
        }
        assert!(matches!(store.save(&mut snap), Err(StoreError::OverBound)));
        assert_eq!(store.load(), Loaded::None);
    }

    #[test]
    fn the_salt_is_made_once_and_kept() {
        let dir = temp_state_dir("salt");
        let store = Store::new(&dir);
        let first = store.salt().unwrap_or_default();
        assert_eq!(first.len(), SALT_BYTES);
        assert_eq!(store.salt().unwrap_or_default(), first);
    }

    #[test]
    fn a_salt_file_of_the_wrong_size_is_an_error_and_is_kept() {
        let dir = temp_state_dir("badsalt");
        let store = Store::new(&dir);
        assert!(ensure_private_dir(store.dir()).is_ok());
        assert!(fs::write(store.dir().join(SALT_FILE), b"short").is_ok());
        assert!(store.salt().is_err());
        assert_eq!(
            fs::read(store.dir().join(SALT_FILE)).ok(),
            Some(b"short".to_vec())
        );
    }
}
