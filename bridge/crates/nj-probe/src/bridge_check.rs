//! Checks that the bridge is stopped before the OTA sample.
//!
//! The bridge keeps a `diag_mdlog` session, and the DIAG router owns the masks of that session.
//! A second logger would take the masks of the first. So the probe refuses the OTA sample while
//! the bridge process runs or the bridge app socket is open. A check that cannot
//! finish counts as "the bridge can be running", never as "stopped".

use crate::fs::Fs;

/// The installed path of the bridge binary. A process is the bridge only when its first
/// command-line argument is exactly this path. A bare file name never matches, so another
/// program with a similar name is never taken for the bridge.
pub const BRIDGE_PATH: &str = "/data/adb/nightjar-mast/bin/nightjar-mast-bridge";

/// The bridge app socket as `/proc/net/unix` shows it: `@` and the abstract name.
pub const BRIDGE_SOCKET: &str = "@nightjar_mast_bridge";

/// The Unix socket table.
pub const PROC_NET_UNIX: &str = "/proc/net/unix";

/// Largest socket table that the check reads. A larger table makes the state unknown.
pub const MAX_NET_UNIX: usize = 8 * 1024 * 1024;

/// Bytes read from `/proc/<pid>/cmdline`.
const MAX_CMDLINE: usize = 4096;

/// The result of the check.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BridgeState {
    /// No bridge process and no bridge socket.
    Stopped,
    /// The bridge runs. The text says what was found.
    Running(String),
    /// The check could not finish. The text says why.
    Unknown(String),
}

impl BridgeState {
    /// The reason to refuse the OTA sample, or `None` when the bridge is stopped.
    pub fn sample_refusal(&self) -> Option<String> {
        match self {
            Self::Stopped => None,
            Self::Running(found) => Some(format!("{found}; stop the bridge before the probe")),
            Self::Unknown(why) => Some(format!("the bridge state is unknown ({why})")),
        }
    }
}

/// True when the process `pid` is the bridge: its first command-line argument is exactly
/// [`BRIDGE_PATH`]. The `comm` name is not used: the kernel cuts it to 15 bytes, so it cannot
/// tell the bridge from another program that starts with the same letters. A process that
/// exited has no files and is not the bridge.
fn is_bridge_process(fs: &dyn Fs, pid: u32) -> bool {
    let Some(cmdline) = fs.read(&format!("/proc/{pid}/cmdline"), MAX_CMDLINE) else {
        return false;
    };
    let argv0 = cmdline.split(|&b| b == 0).next().unwrap_or_default();
    argv0 == BRIDGE_PATH.as_bytes()
}

/// True when a line of the socket table names [`BRIDGE_SOCKET`] in its path column (the
/// eighth column).
pub fn socket_listed(table: &str) -> bool {
    table
        .lines()
        .skip(1)
        .any(|line| line.split_whitespace().nth(7) == Some(BRIDGE_SOCKET))
}

/// Looks for the bridge process in `/proc` and for the bridge socket in `/proc/net/unix`.
pub fn bridge_state(fs: &dyn Fs) -> BridgeState {
    let Some(pids) = fs.pids() else {
        return BridgeState::Unknown("the process list cannot be read completely".to_owned());
    };
    if let Some(pid) = pids.into_iter().find(|&pid| is_bridge_process(fs, pid)) {
        return BridgeState::Running(format!("the bridge process runs (pid {pid})"));
    }
    let Some(table) = fs.read(PROC_NET_UNIX, MAX_NET_UNIX.saturating_add(1)) else {
        return BridgeState::Unknown(format!("{PROC_NET_UNIX} cannot be read"));
    };
    if table.len() > MAX_NET_UNIX {
        return BridgeState::Unknown(format!("{PROC_NET_UNIX} is too large"));
    }
    if socket_listed(&String::from_utf8_lossy(&table)) {
        return BridgeState::Running("the bridge socket is open".to_owned());
    }
    BridgeState::Stopped
}

#[cfg(test)]
mod tests {
    use super::*;

    const HEADER: &str = "Num       RefCount Protocol Flags    Type St Inode Path\n";

    #[test]
    fn the_socket_is_found_only_in_the_path_column() {
        let open = format!(
            "{HEADER}0000000000000000: 00000002 00000000 00010000 0001 01 4242 @nightjar_mast_bridge\n"
        );
        assert!(socket_listed(&open));
        let other = format!(
            "{HEADER}0000000000000000: 00000002 00000000 00010000 0001 01 4242 @nightjar_mast_bridge_x\n\
             0000000000000000: 00000002 00000000 00000000 0001 03 4243\n"
        );
        assert!(!socket_listed(&other));
        assert!(!socket_listed(""));
        // The header line is never a socket.
        assert!(!socket_listed("a b c d e f g @nightjar_mast_bridge\n"));
    }

    #[test]
    fn every_state_except_stopped_refuses_the_sample() {
        assert_eq!(BridgeState::Stopped.sample_refusal(), None);
        assert!(
            BridgeState::Running("x".to_owned())
                .sample_refusal()
                .is_some()
        );
        assert!(
            BridgeState::Unknown("y".to_owned())
                .sample_refusal()
                .is_some()
        );
    }
}
