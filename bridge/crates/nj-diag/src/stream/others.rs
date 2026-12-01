//! Another DIAG logger on the phone.
//!
//! The DIAG router gives memory-device mode to one session per modem. When another tool runs
//! `diag_mdlog`, a second session is refused and could disturb the first. So before the bridge
//! starts its own logger, it looks for a process with a logger name that is not its own
//! child. When it finds one, the bridge leaves the modem logs to that tool and tries again
//! later. It never stops or signals that process.
//!
//! One case differs: a logger that an earlier run of the bridge started and left behind when the
//! bridge was killed. Its parent is gone, so it looks like another tool. [`find_orphan_loggers`]
//! recognises it by its own output folder in the command line, so the bridge can ask it to stop
//! with the fixed `diag_mdlog -k` command.
//!
//! The scan reads `/proc/<pid>/stat` (the command name and the parent process id) and, for the
//! orphan search, `/proc/<pid>/cmdline`. The text is untrusted. [`parse_stat`] checks every
//! length, and each read is capped at [`MAX_STAT_BYTES`] or [`MAX_CMDLINE_BYTES`].

use std::fs::{self, File};
use std::io::Read;
use std::path::Path;

/// The logger process names that hold a memory-device session.
pub const LOGGER_NAMES: [&str; 1] = ["diag_mdlog"];

/// The largest `/proc/<pid>/stat` read.
pub const MAX_STAT_BYTES: u64 = 1024;

/// The largest `/proc/<pid>/cmdline` read.
pub const MAX_CMDLINE_BYTES: u64 = 4096;

/// Most `/proc` entries the scan looks at.
pub const MAX_ENTRIES: usize = 65_536;

/// Most matches the scan returns.
pub const MAX_MATCHES: usize = 16;

/// The command name and the parent process id of one `stat` line.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StatLine<'a> {
    /// The command name, between the first `(` and the last `)`.
    pub comm: &'a str,
    /// The parent process id.
    pub ppid: u32,
}

/// Parses `pid (comm) state ppid ...`. The name can hold spaces and `)`, so the last `)`
/// ends it. Returns `None` for a line that does not have this form.
pub fn parse_stat(line: &[u8]) -> Option<StatLine<'_>> {
    let text = std::str::from_utf8(line).ok()?;
    let open = text.find('(')?;
    let close = text.rfind(')')?;
    let start = open.checked_add(1)?;
    if close < start {
        return None;
    }
    let comm = text.get(start..close)?;
    let rest = text.get(close.checked_add(1)?..)?;
    let mut fields = rest.split_ascii_whitespace();
    let _state = fields.next()?;
    let ppid = fields.next()?.parse::<u32>().ok()?;
    Some(StatLine { comm, ppid })
}

/// A logger process of another tool.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OtherLogger {
    /// The process id.
    pub pid: u32,
    /// The logger name that matched.
    pub name: &'static str,
}

fn read_stat(path: &Path) -> Option<Vec<u8>> {
    let file = File::open(path).ok()?;
    let mut bytes = Vec::new();
    file.take(MAX_STAT_BYTES).read_to_end(&mut bytes).ok()?;
    Some(bytes)
}

/// True when the NUL separated `cmdline` has `marker` as one whole argument.
pub fn cmdline_has_arg(cmdline: &[u8], marker: &str) -> bool {
    cmdline
        .split(|byte| *byte == 0)
        .any(|arg| arg == marker.as_bytes())
}

/// Finds logger processes that are not `own_pid` and not children of `own_pid`, and that have
/// `marker` (the output folder of the bridge logger) as one argument of their command line: the
/// logger of an earlier bridge run that was killed. A `/proc` that cannot be read gives an empty
/// list.
pub fn find_orphan_loggers(proc_root: &Path, own_pid: u32, marker: &str) -> Vec<OtherLogger> {
    find_other_loggers(proc_root, own_pid)
        .into_iter()
        .filter(|logger| {
            let path = proc_root.join(logger.pid.to_string()).join("cmdline");
            let Ok(file) = File::open(path) else {
                return false;
            };
            let mut bytes = Vec::new();
            file.take(MAX_CMDLINE_BYTES).read_to_end(&mut bytes).is_ok()
                && cmdline_has_arg(&bytes, marker)
        })
        .collect()
}

/// Finds logger processes under `proc_root` (normally `/proc`) that are not `own_pid` and
/// not children of `own_pid`. A `/proc` that cannot be read gives an empty list.
pub fn find_other_loggers(proc_root: &Path, own_pid: u32) -> Vec<OtherLogger> {
    let mut found = Vec::new();
    let Ok(entries) = fs::read_dir(proc_root) else {
        return found;
    };
    for entry in entries.take(MAX_ENTRIES).flatten() {
        let name = entry.file_name();
        let Some(pid) = name.to_str().and_then(|n| n.parse::<u32>().ok()) else {
            continue;
        };
        if pid == own_pid {
            continue;
        }
        let Some(bytes) = read_stat(&entry.path().join("stat")) else {
            continue;
        };
        let Some(stat) = parse_stat(&bytes) else {
            continue;
        };
        if stat.ppid == own_pid {
            continue;
        }
        if let Some(logger) = LOGGER_NAMES.iter().find(|n| **n == stat.comm) {
            found.push(OtherLogger { pid, name: logger });
            if found.len() >= MAX_MATCHES {
                break;
            }
        }
    }
    found.sort_by_key(|l| l.pid);
    found
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;

    use super::*;

    #[test]
    fn stat_lines_parse_with_odd_names() {
        let s = parse_stat(b"1234 (diag_mdlog) S 1 1234 0 0").map(|s| (s.comm.to_owned(), s.ppid));
        assert_eq!(s, Some(("diag_mdlog".to_owned(), 1)));
        let s = parse_stat(b"9 (a) b) c) R 77 9").map(|s| (s.comm.to_owned(), s.ppid));
        assert_eq!(s, Some(("a) b) c".to_owned(), 77)));
        assert_eq!(parse_stat(b"9 )x( R 1"), None);
        assert_eq!(parse_stat(b"9 (x) R"), None);
        assert_eq!(parse_stat(b"9 (x) R -1"), None);
        assert_eq!(parse_stat(b""), None);
        assert_eq!(parse_stat(&[0xFF, b'(', b')']), None);
    }

    fn fake_proc(name: &str, entries: &[(&str, &str)]) -> PathBuf {
        let root = std::env::temp_dir()
            .join("nj-diag-others")
            .join(format!("{name}-{}", std::process::id()));
        if root.exists() {
            let _ = fs::remove_dir_all(&root);
        }
        for (dir, stat) in entries {
            let path = root.join(dir);
            assert!(fs::create_dir_all(&path).is_ok());
            assert!(fs::write(path.join("stat"), stat).is_ok());
        }
        root
    }

    #[test]
    fn another_tools_logger_is_found_and_own_children_are_not() {
        let root = fake_proc(
            "mixed",
            &[
                ("100", "100 (nj-bridge) S 1 100"),
                ("200", "200 (diag_mdlog) S 100 200"),
                ("300", "300 (diag_mdlog) S 1 300"),
                ("400", "400 (logcat) S 1 400"),
                ("self", "100 (nj-bridge) S 1 100"),
                ("500", "garbage"),
            ],
        );
        let found = find_other_loggers(&root, 100);
        assert_eq!(
            found,
            vec![OtherLogger {
                pid: 300,
                name: "diag_mdlog"
            }]
        );
    }

    #[test]
    fn no_logger_and_no_proc_give_nothing() {
        let root = fake_proc("none", &[("10", "10 (init) S 0 10")]);
        assert!(find_other_loggers(&root, 1).is_empty());
        assert!(find_other_loggers(&root.join("missing"), 1).is_empty());
    }

    #[test]
    fn a_whole_argument_matches_the_marker() {
        let cmd = b"/vendor/bin/diag_mdlog\0-o\0/data/local/tmp/nightjar-mast/mdlog/out\0-c\0";
        assert!(cmdline_has_arg(
            cmd,
            "/data/local/tmp/nightjar-mast/mdlog/out"
        ));
        assert!(!cmdline_has_arg(cmd, "/data/local/tmp/nightjar-mast/mdlog"));
        assert!(!cmdline_has_arg(
            cmd,
            "/data/local/tmp/nightjar-mast/mdlog/out2"
        ));
        assert!(!cmdline_has_arg(b"", "x"));
    }

    #[test]
    fn only_a_logger_with_the_bridge_folder_is_an_orphan() -> Result<(), Box<dyn std::error::Error>>
    {
        let root = std::env::temp_dir().join(format!("nj-orphan-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        for (pid, stat, cmdline) in [
            (
                "200",
                "200 (diag_mdlog) S 1 200",
                "diag_mdlog\0-o\0/mdlog/out\0",
            ),
            (
                "300",
                "300 (diag_mdlog) S 1 300",
                "diag_mdlog\0-o\0/sdcard/other\0",
            ),
            (
                "400",
                "400 (diag_mdlog) S 60 400",
                "diag_mdlog\0-o\0/mdlog/out\0",
            ),
        ] {
            let dir = root.join(pid);
            fs::create_dir_all(&dir)?;
            fs::write(dir.join("stat"), stat)?;
            fs::write(dir.join("cmdline"), cmdline)?;
        }
        // The process 400 is a child of the bridge (pid 60): not an orphan. The process 300 is
        // another tool.
        let orphans = find_orphan_loggers(&root, 60, "/mdlog/out");
        assert_eq!(orphans.iter().map(|l| l.pid).collect::<Vec<_>>(), vec![200]);
        let _ = fs::remove_dir_all(&root);
        Ok(())
    }
}
