//! `FileRead`: reads part of a file in a folder that the bridge owns.
//!
//! What a read may touch:
//!
//! * Only a regular file whose real path (links resolved) is inside one of the allowed folders.
//!   The folders are fixed by the caller: sub folders of the bridge state folder.
//! * The path must be plain (absolute, no `.` or `..` part, no NUL). The IPC session checks this
//!   first; [`read_allowed`] checks it again, so it holds for any caller.
//! * One read gives at most [`MAX_FILE_READ_BYTES`] bytes. The app reads a large file with more
//!   requests, each with a new `offset`. The answer has `file_size` and `eof`, so the app knows
//!   when it has the whole file. A read at or past the end gives no bytes and `eof`.
//!
//! The file is opened once; the size and the bytes come from that open file, so a swap of the
//! path between two steps does not matter after the check of the real path.

use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

use nj_ipc::session::{EXT_RESULT_VERSION, MAX_FILE_READ_BYTES, file_path_is_plain};
use nj_proto::v1::{ExtStatus, FileRead, FileReadResult};

use super::Registry;

/// This file registers no component: the IPC handler calls [`read_allowed`].
pub(crate) fn register(_registry: &mut Registry) {}

/// The sub folders of the bridge state folder that a read may reach.
pub(crate) const ALLOWED_SUBDIRS: &[&str] = &["backup", "captures", "logs"];

/// The allowed folders under `state_dir`.
pub(crate) fn allowed_roots(state_dir: &Path) -> Vec<PathBuf> {
    ALLOWED_SUBDIRS
        .iter()
        .map(|name| state_dir.join(name))
        .collect()
}

fn answer(request: &FileRead, status: ExtStatus, code: &str) -> FileReadResult {
    FileReadResult {
        request_id: request.request_id,
        version: EXT_RESULT_VERSION,
        status: status as i32,
        error_code: code.to_owned(),
        ..FileReadResult::default()
    }
}

/// Reads the part of the file that `request` asks for, when the file is inside `roots`.
pub(crate) fn read_allowed(roots: &[PathBuf], request: &FileRead) -> FileReadResult {
    if !file_path_is_plain(&request.path) {
        return answer(request, ExtStatus::Refused, "path_refused");
    }
    let Ok(real) = fs::canonicalize(&request.path) else {
        return answer(request, ExtStatus::NotFound, "not_found");
    };
    let inside = roots
        .iter()
        .filter_map(|root| fs::canonicalize(root).ok())
        .any(|root| real.starts_with(&root) && real != root);
    if !inside {
        return answer(request, ExtStatus::Refused, "path_not_allowed");
    }
    let Ok(mut file) = File::open(&real) else {
        return answer(request, ExtStatus::Error, "io_error");
    };
    let Ok(meta) = file.metadata() else {
        return answer(request, ExtStatus::Error, "io_error");
    };
    if !meta.is_file() {
        return answer(request, ExtStatus::Refused, "not_a_file");
    }
    let size = meta.len();
    let wanted = match request.max_bytes {
        0 => MAX_FILE_READ_BYTES,
        bytes => bytes.min(MAX_FILE_READ_BYTES),
    };
    let mut data = Vec::new();
    if request.offset < size {
        if file.seek(SeekFrom::Start(request.offset)).is_err() {
            return answer(request, ExtStatus::Error, "io_error");
        }
        if file
            .take(u64::from(wanted))
            .read_to_end(&mut data)
            .is_err()
        {
            return answer(request, ExtStatus::Error, "io_error");
        }
    }
    let end = request
        .offset
        .saturating_add(u64::try_from(data.len()).unwrap_or(u64::MAX));
    FileReadResult {
        eof: end >= size,
        file_size: size,
        data,
        ..answer(request, ExtStatus::Ok, "")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Dirs {
        base: PathBuf,
    }

    impl Dirs {
        fn new(tag: &str) -> Self {
            let base = std::env::temp_dir().join(format!("nj-file-read-{tag}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&base);
            fs::create_dir_all(base.join("backup")).expect("backup dir");
            fs::create_dir_all(base.join("secret")).expect("secret dir");
            Self { base }
        }
        fn roots(&self) -> Vec<PathBuf> {
            vec![self.base.join("backup")]
        }
    }

    impl Drop for Dirs {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.base);
        }
    }

    fn ask(path: &Path, offset: u64, max_bytes: u32) -> FileRead {
        FileRead {
            request_id: 3,
            version: 1,
            path: path.to_string_lossy().into_owned(),
            offset,
            max_bytes,
        }
    }

    #[test]
    fn a_file_in_an_allowed_folder_is_read_in_parts() {
        let dirs = Dirs::new("parts");
        let file = dirs.base.join("backup").join("a.bin");
        fs::write(&file, b"0123456789").expect("write");
        let first = read_allowed(&dirs.roots(), &ask(&file, 0, 4));
        assert_eq!(first.status(), ExtStatus::Ok);
        assert_eq!(first.request_id, 3);
        assert_eq!(first.data, b"0123".to_vec());
        assert_eq!(first.file_size, 10);
        assert!(!first.eof);
        let rest = read_allowed(&dirs.roots(), &ask(&file, 4, 100));
        assert_eq!(rest.data, b"456789".to_vec());
        assert!(rest.eof);
        let past = read_allowed(&dirs.roots(), &ask(&file, 10, 100));
        assert_eq!(past.status(), ExtStatus::Ok);
        assert!(past.data.is_empty());
        assert!(past.eof);
        let far = read_allowed(&dirs.roots(), &ask(&file, u64::MAX, 100));
        assert!(far.data.is_empty() && far.eof);
    }

    #[test]
    fn max_bytes_zero_and_large_values_are_cut_at_the_cap() {
        let dirs = Dirs::new("cap");
        let file = dirs.base.join("backup").join("big.bin");
        let size = usize::try_from(MAX_FILE_READ_BYTES).expect("fits") + 10;
        fs::write(&file, vec![9u8; size]).expect("write");
        for asked in [0, u32::MAX] {
            let got = read_allowed(&dirs.roots(), &ask(&file, 0, asked));
            assert_eq!(got.data.len(), usize::try_from(MAX_FILE_READ_BYTES).expect("fits"));
            assert!(!got.eof);
        }
    }

    #[test]
    fn a_file_outside_the_allowed_folders_is_refused() {
        let dirs = Dirs::new("outside");
        let file = dirs.base.join("secret").join("s.bin");
        fs::write(&file, b"x").expect("write");
        let got = read_allowed(&dirs.roots(), &ask(&file, 0, 10));
        assert_eq!(got.status(), ExtStatus::Refused);
        assert_eq!(got.error_code, "path_not_allowed");
        assert!(got.data.is_empty());
        // The folder itself is not a file to read.
        let root = dirs.base.join("backup");
        let got = read_allowed(&dirs.roots(), &ask(&root, 0, 10));
        assert_eq!(got.status(), ExtStatus::Refused);
    }

    #[test]
    fn a_path_that_is_not_plain_never_reaches_the_disk() {
        let dirs = Dirs::new("plain");
        let sneaky = format!("{}/backup/../secret/s.bin", dirs.base.display());
        for path in ["relative.bin", "", sneaky.as_str(), "/data/x\0y"] {
            let request = FileRead {
                request_id: 3,
                path: path.to_owned(),
                ..FileRead::default()
            };
            let got = read_allowed(&dirs.roots(), &request);
            assert_eq!(got.status(), ExtStatus::Refused, "{path:?}");
            assert_eq!(got.error_code, "path_refused", "{path:?}");
        }
    }

    #[test]
    fn a_missing_file_is_not_found() {
        let dirs = Dirs::new("missing");
        let file = dirs.base.join("backup").join("none.bin");
        let got = read_allowed(&dirs.roots(), &ask(&file, 0, 10));
        assert_eq!(got.status(), ExtStatus::NotFound);
    }

    #[cfg(unix)]
    #[test]
    fn a_link_that_leads_out_of_the_folder_is_refused() {
        let dirs = Dirs::new("link");
        let target = dirs.base.join("secret").join("s.bin");
        fs::write(&target, b"x").expect("write");
        let link = dirs.base.join("backup").join("l.bin");
        std::os::unix::fs::symlink(&target, &link).expect("link");
        let got = read_allowed(&dirs.roots(), &ask(&link, 0, 10));
        assert_eq!(got.status(), ExtStatus::Refused);
        assert_eq!(got.error_code, "path_not_allowed");
    }

    #[test]
    fn the_allowed_folders_are_sub_folders_of_the_state_folder() {
        let roots = allowed_roots(Path::new("/state"));
        assert_eq!(roots.len(), ALLOWED_SUBDIRS.len());
        assert!(roots.iter().all(|r| r.starts_with("/state")));
    }
}
