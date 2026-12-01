//! The watcher only reads `name` and `state` and lists the device coredump class. It opens no
//! socket. It never writes the crash dump or recovery controls of a processor, nor any node of
//! the kernel debug file system.

mod common;

use std::path::Path;
use std::sync::Arc;

use common::{FakeClock, FakeTree, MS, NoticeFeed, SEC, TestResult, config, next_event};
use nj_core::{BridgeError, Frame, Transport};
use nj_remoteproc::{ModemWatch, RemoteprocTransport};

/// Text that would mean the crate writes files, changes the processor, opens a socket, or
/// touches the debug file system.
const FORBIDDEN: &[&str] = &[
    "OpenOptions",
    "fs::write",
    "File::create",
    "io::Write",
    "write_all",
    "set_permissions",
    "remove_file",
    "remove_dir",
    "fs::rename",
    "\"coredump\"",
    "\"recovery\"",
    "\"firmware\"",
    "debugfs",
    "/sys/kernel/debug",
    "std::process",
    "rustix::net",
    "socket_with",
    "NETLINK",
    "UnixStream",
    "std::net",
    "net::",
    "OFlags",
    "WRONLY",
    "RDWR",
];

fn source_files(dir: &Path, out: &mut Vec<std::path::PathBuf>) -> std::io::Result<()> {
    for entry in std::fs::read_dir(dir)? {
        let path = entry?.path();
        if path.is_dir() {
            source_files(&path, out)?;
        } else if path.extension().and_then(|e| e.to_str()) == Some("rs") {
            out.push(path);
        }
    }
    Ok(())
}

#[test]
fn crate_source_has_no_write_path() -> TestResult {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
    let mut files = Vec::new();
    source_files(&src, &mut files)?;
    assert!(files.len() >= 5, "source files not found");
    for file in &files {
        let text = std::fs::read_to_string(file)?;
        for token in FORBIDDEN {
            assert!(!text.contains(token), "{} contains {token}", file.display());
        }
    }
    Ok(())
}

#[test]
fn only_the_name_and_state_attributes_are_named() -> TestResult {
    let sysfs = std::fs::read_to_string(
        Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("src")
            .join("sysfs.rs"),
    )?;
    assert!(sysfs.contains("const NAME_ATTR: &str = \"name\";"));
    assert!(sysfs.contains("const STATE_ATTR: &str = \"state\";"));
    // Attribute files are opened only with File::open, which is read-only: once to read an
    // attribute and once to wait on `state` for a change notice.
    assert_eq!(sysfs.matches("File::open(").count(), 2);
    assert_eq!(sysfs.matches("self.dir.join(STATE_ATTR)").count(), 2);
    Ok(())
}

#[test]
fn a_full_cycle_leaves_every_processor_file_unchanged() -> TestResult {
    let tree = FakeTree::new("untouched")?;
    tree.add("remoteproc0", "mss", "running")?;
    tree.write_file("remoteproc0", "recovery", "enabled\n")?;
    tree.write_file("remoteproc0", "coredump", "disabled\n")?;
    tree.write_file("remoteproc0", "firmware", "modem.mdt\n")?;
    let before = tree.list("remoteproc0")?;

    let clock = FakeClock::at(SEC);
    let feed = NoticeFeed::default();
    let mut transport =
        RemoteprocTransport::new(Arc::new(ModemWatch::new()), config(&tree, &clock, &feed));
    transport.open()?;
    for (step, state) in ["crashed", "offline", "running"].iter().enumerate() {
        tree.set_state("remoteproc0", state)?;
        // The kernel raises a change notice for each state change.
        feed.notify();
        let offset = i64::try_from(step)?.saturating_add(2);
        clock.set(offset.saturating_mul(SEC).saturating_add(MS));
        assert!(next_event(&mut transport)?.is_some());
    }
    transport.close()?;

    assert_eq!(tree.list("remoteproc0")?, before);
    assert_eq!(tree.read_file("remoteproc0", "recovery")?, "enabled\n");
    assert_eq!(tree.read_file("remoteproc0", "coredump")?, "disabled\n");
    assert_eq!(tree.read_file("remoteproc0", "firmware")?, "modem.mdt\n");
    assert_eq!(tree.read_file("remoteproc0", "state")?, "running\n");
    assert_eq!(tree.read_file("remoteproc0", "name")?, "mss\n");
    Ok(())
}

#[test]
fn transport_write_is_refused() -> TestResult {
    let tree = FakeTree::new("no-write")?;
    tree.add("remoteproc0", "mss", "running")?;
    let clock = FakeClock::at(SEC);
    let feed = NoticeFeed::default();
    let mut transport =
        RemoteprocTransport::new(Arc::new(ModemWatch::new()), config(&tree, &clock, &feed));
    let frame = Frame::from_bytes(b"stop", 0)?;
    assert!(matches!(
        transport.write(&frame),
        Err(BridgeError::Unsupported { .. })
    ));
    transport.open()?;
    assert!(matches!(
        transport.write(&frame),
        Err(BridgeError::Unsupported { .. })
    ));
    assert_eq!(tree.read_file("remoteproc0", "state")?, "running\n");
    Ok(())
}
