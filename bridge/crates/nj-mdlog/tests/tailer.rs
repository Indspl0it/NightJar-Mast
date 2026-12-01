//! The QMDL tailer and the file removal on their own.

#![cfg(unix)]
// Marked as test code so the test lint settings (unwrap allowed) also cover the helper
// functions, which are not #[test] functions themselves.
#![cfg(test)]

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

use nj_mdlog::{QmdlTailer, purge_qmdl};

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("nj-tail-{tag}-{}-{n}", std::process::id()));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).unwrap();
        Self(path)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn drain(tailer: &mut QmdlTailer) -> Vec<u8> {
    let mut out = Vec::new();
    let mut buf = [0u8; 3];
    loop {
        let n = tailer.read_chunk(&mut buf).unwrap();
        if n == 0 {
            return out;
        }
        out.extend_from_slice(&buf[..n]);
    }
}

#[test]
fn missing_or_empty_folder_gives_nothing() {
    let dir = TempDir::new("empty");
    let mut missing = QmdlTailer::new(&dir.0.join("nope"));
    assert_eq!(missing.read_chunk(&mut [0; 8]).unwrap(), 0);
    let mut empty = QmdlTailer::new(&dir.0);
    assert_eq!(empty.read_chunk(&mut [0; 8]).unwrap(), 0);
    assert_eq!(empty.read_chunk(&mut []).unwrap(), 0);
}

#[test]
fn files_are_read_in_name_order_and_only_complete_files_are_deleted() {
    let dir = TempDir::new("order");
    fs::write(dir.0.join("b.qmdl"), b"BBBB").unwrap();
    fs::write(dir.0.join("a.qmdl"), b"AAAA").unwrap();
    fs::write(dir.0.join("c.qmdl"), b"CC").unwrap();
    fs::write(dir.0.join("notes.txt"), b"ignored").unwrap();
    let mut tailer = QmdlTailer::new(&dir.0);
    assert_eq!(drain(&mut tailer), b"AAAABBBBCC");
    assert!(!dir.0.join("a.qmdl").exists());
    assert!(!dir.0.join("b.qmdl").exists());
    // The newest file may still grow, so it stays.
    assert!(dir.0.join("c.qmdl").exists());
    assert!(dir.0.join("notes.txt").exists());
    let stats = tailer.stats();
    assert_eq!(stats.files_consumed, 2);
    assert_eq!(stats.bytes_read, 10);
}

#[test]
fn purge_deletes_only_qmdl_files() {
    let dir = TempDir::new("purge");
    fs::write(dir.0.join("a.qmdl"), b"x").unwrap();
    fs::write(dir.0.join("b.qmdl"), b"y").unwrap();
    fs::write(dir.0.join("mask.cfg"), b"z").unwrap();
    fs::create_dir(dir.0.join("sub.qmdl")).unwrap();
    assert_eq!(purge_qmdl(&dir.0).unwrap(), 2);
    assert!(dir.0.join("mask.cfg").exists());
    assert!(dir.0.join("sub.qmdl").is_dir());
    assert_eq!(purge_qmdl(&dir.0.join("missing")).unwrap(), 0);
}

#[test]
fn with_a_flag_the_folder_is_listed_only_after_a_create_notice() {
    let dir = TempDir::new("flag");
    fs::write(dir.0.join("a.qmdl"), b"AA").unwrap();
    let flag = Arc::new(AtomicBool::new(false));
    let mut tailer = QmdlTailer::with_created_flag(&dir.0, Arc::clone(&flag));
    // The first look lists the folder.
    assert_eq!(drain(&mut tailer), b"AA");

    // A file appears and no notice came: the tailer does not list, so it does not see it.
    fs::write(dir.0.join("b.qmdl"), b"BB").unwrap();
    assert_eq!(drain(&mut tailer), b"");
    assert!(dir.0.join("a.qmdl").exists());

    // The notice comes: the tailer lists, finishes a.qmdl and reads b.qmdl.
    flag.store(true, Ordering::Release);
    assert_eq!(drain(&mut tailer), b"BB");
    assert!(!dir.0.join("a.qmdl").exists());
    assert!(!flag.load(Ordering::Acquire), "the listing clears the flag");
}
