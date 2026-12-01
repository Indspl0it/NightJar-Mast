//! Reads a backup file in [`CHUNK_LEN`] pieces for the app, with the file SHA-256.
//!
//! The app stores the pieces in app-private storage and checks the whole-file hash at the
//! end. The reader checks the hash too: the last piece comes only when the bytes read match
//! the manifest. A file that changed on storage gives [`BackupError::CopyMismatch`] instead
//! of the last piece, so the app never gets a complete but wrong file without an error.

use std::fs::File;
use std::io::{self, Read};
use std::path::Path;

use sha2::{Digest, Sha256};

use crate::manifest::{MANIFEST_FILE, Manifest, PartitionEntry};
use crate::{BackupError, is_partition_name};

/// The size of one piece: 256 KiB.
pub const CHUNK_LEN: usize = 256 * 1024;

/// One piece of a backup file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Chunk {
    /// The partition name.
    pub partition: String,
    /// The piece number, from 0.
    pub index: u64,
    /// The byte offset of the piece in the file.
    pub offset: u64,
    /// The file size.
    pub total_size: u64,
    /// The SHA-256 of the whole file, from the manifest.
    pub file_sha256: [u8; 32],
    /// True for the last piece. The reader checked the whole-file hash before it.
    pub last: bool,
    /// The bytes, at most [`CHUNK_LEN`].
    pub data: Vec<u8>,
}

/// Reads the manifest of a backup folder.
pub fn read_manifest(dir: &Path) -> Result<Manifest, BackupError> {
    let path = dir.join(MANIFEST_FILE);
    let file = File::open(&path).map_err(|e| BackupError::io("manifest open", e))?;
    let limit = u64::try_from(crate::json::MAX_JSON_LEN)
        .unwrap_or(u64::MAX)
        .saturating_add(1);
    let mut text = Vec::new();
    file.take(limit)
        .read_to_end(&mut text)
        .map_err(|e| BackupError::io("manifest read", e))?;
    Manifest::from_json(&text)
}

/// Gives the pieces of one backup file in order.
pub struct ChunkReader {
    entry: PartitionEntry,
    file: File,
    hasher: Sha256,
    next_index: u64,
    offset: u64,
    done: bool,
}

impl std::fmt::Debug for ChunkReader {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ChunkReader")
            .field("entry", &self.entry)
            .field("next_index", &self.next_index)
            .field("offset", &self.offset)
            .field("done", &self.done)
            .finish_non_exhaustive()
    }
}

impl ChunkReader {
    /// Opens the file of `partition` in the backup folder `dir`. The partition must be in the
    /// manifest, and the file size must match it.
    pub fn open(dir: &Path, partition: &str) -> Result<Self, BackupError> {
        if !is_partition_name(partition) {
            return Err(BackupError::BadPartitionName);
        }
        let manifest = read_manifest(dir)?;
        let entry = manifest
            .entry(partition)
            .cloned()
            .ok_or(BackupError::NotInManifest)?;
        let path = dir.join(format!("{partition}.img"));
        let file = File::open(&path).map_err(|e| BackupError::io("backup open", e))?;
        let size = file
            .metadata()
            .map_err(|e| BackupError::io("backup stat", e))?
            .len();
        if size != entry.size {
            return Err(BackupError::SizeChanged);
        }
        Ok(Self {
            entry,
            file,
            hasher: Sha256::new(),
            next_index: 0,
            offset: 0,
            done: false,
        })
    }

    /// The number of pieces of the file. An empty file has one empty piece.
    pub fn chunk_count(&self) -> u64 {
        let len = u64::try_from(CHUNK_LEN).unwrap_or(u64::MAX);
        self.entry.size.div_ceil(len).max(1)
    }

    /// The next piece, or `None` after the last one.
    pub fn next_chunk(&mut self) -> Result<Option<Chunk>, BackupError> {
        if self.done {
            return Ok(None);
        }
        let left = self.entry.size.saturating_sub(self.offset);
        let want = usize::try_from(left).unwrap_or(CHUNK_LEN).min(CHUNK_LEN);
        let mut data = vec![0u8; want];
        let mut filled = 0usize;
        while filled < want {
            let rest = data
                .get_mut(filled..)
                .ok_or(BackupError::Internal("buffer"))?;
            match self.file.read(rest) {
                Ok(0) => return Err(BackupError::ShortRead),
                Ok(got) => filled = filled.saturating_add(got),
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                Err(e) => return Err(BackupError::io("backup read", e)),
            }
        }
        self.hasher.update(&data);
        let offset = self.offset;
        self.offset = self
            .offset
            .saturating_add(u64::try_from(want).unwrap_or(u64::MAX));
        let last = self.offset >= self.entry.size;
        if last {
            self.done = true;
            let digest: [u8; 32] = std::mem::take(&mut self.hasher).finalize().into();
            if digest != self.entry.sha256 {
                return Err(BackupError::CopyMismatch);
            }
        }
        let index = self.next_index;
        self.next_index = self.next_index.saturating_add(1);
        Ok(Some(Chunk {
            partition: self.entry.partition.clone(),
            index,
            offset,
            total_size: self.entry.size,
            file_sha256: self.entry.sha256,
            last,
            data,
        }))
    }
}
