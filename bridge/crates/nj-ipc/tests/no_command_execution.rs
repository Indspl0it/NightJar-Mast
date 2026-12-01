//! The IPC library has no code path that runs a string as a command, opens a network socket
//! or takes the radio writer key. This test reads the library source and fails on any such
//! call. Clippy bans the same calls for the whole workspace; this test keeps the rule visible
//! for this crate.

use std::fs;
use std::path::{Path, PathBuf};

type TestResult = Result<(), Box<dyn std::error::Error>>;

/// Text that must not appear in the library source.
const FORBIDDEN: [&str; 17] = [
    "std::process",
    "process::Command",
    "Command::new",
    "libc::exec",
    "libc::system",
    "libc::fork",
    "execv",
    "fork",
    "system(",
    "posix_spawn",
    "\"sh\"",
    "/system/bin/sh",
    "TcpStream",
    "TcpListener",
    "UdpSocket",
    "AF_INET",
    "WriterKey",
];

/// True when `text` uses a path of the nix crate (`nix::...`). The `unix::` paths of the
/// standard library also end in "nix::", so the character before must not be part of a name.
fn uses_nix_crate(text: &str) -> bool {
    text.match_indices("nix::").any(|(at, _)| {
        text.get(..at)
            .and_then(|before| before.chars().next_back())
            .is_none_or(|c| !(c.is_ascii_alphanumeric() || c == '_'))
    })
}

#[test]
fn nix_check_tells_the_crate_from_unix_paths() {
    assert!(uses_nix_crate("use nix::unistd::execv;"));
    assert!(uses_nix_crate("::nix::unistd::fork()"));
    assert!(uses_nix_crate("nix::unistd::fork()"));
    assert!(!uses_nix_crate("use std::os::unix::net::UnixStream;"));
}

fn rust_files(dir: &Path, out: &mut Vec<PathBuf>) -> std::io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let path = entry?.path();
        if path.is_dir() {
            rust_files(&path, out)?;
        } else if path.extension().and_then(|e| e.to_str()) == Some("rs") {
            out.push(path);
        }
    }
    Ok(())
}

#[test]
fn library_source_has_no_command_execution_or_network_socket() -> TestResult {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
    let mut files = Vec::new();
    rust_files(&src, &mut files)?;
    assert!(
        !files.is_empty(),
        "no source files found in {}",
        src.display()
    );
    let mut hits = Vec::new();
    for file in &files {
        let text = fs::read_to_string(file)?;
        for word in FORBIDDEN {
            if text.contains(word) {
                hits.push(format!("{}: {word}", file.display()));
            }
        }
        if uses_nix_crate(&text) {
            hits.push(format!("{}: nix::", file.display()));
        }
    }
    assert!(hits.is_empty(), "forbidden calls found: {hits:?}");
    Ok(())
}

#[test]
fn the_crate_has_no_dependency_that_runs_commands() -> TestResult {
    let manifest = fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("Cargo.toml"))?;
    assert!(
        !manifest.contains("nj-exec"),
        "the IPC library must not depend on the command runner"
    );
    // The nix crate wraps exec and fork. A dependency line starts with the crate name.
    let nix_line = manifest.lines().map(str::trim_start).any(|line| {
        line.strip_prefix("nix")
            .is_some_and(|rest| rest.starts_with([' ', '=', '.']))
    });
    assert!(
        !nix_line,
        "the IPC library must not depend on the nix crate"
    );
    Ok(())
}
