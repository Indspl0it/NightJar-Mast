//! Programs the runner may start, and the argument vector built for them.
//!
//! [`Argv`] has no public constructor. Only this crate builds one, from a
//! [`crate::FixedCommand`], so a backend never receives a caller-made command.

/// A program the runner may start. Each one has a fixed absolute path, so the
/// kernel runs that file and no `PATH` search or shell is involved.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Program {
    /// Android service shell (`cmd phone`, `cmd connectivity`, `cmd package`).
    Cmd,
    /// System property setter.
    Setprop,
    /// IPv4 packet filter.
    Iptables,
    /// IPv6 packet filter.
    Ip6tables,
    /// Qualcomm on-device DIAG logger.
    DiagMdlog,
    /// Magisk command line.
    Magisk,
    /// Magisk SELinux policy tool.
    MagiskPolicy,
    /// SELinux policy tool that APatch ships.
    APatchMagiskPolicy,
    /// KernelSU command line.
    Ksud,
    /// APatch command line.
    Apd,
    /// File timestamp tool, used to create the Magisk module remove marker.
    Touch,
    /// The Android runtime starter, for the NightJar root binder helper.
    AppProcess,
    /// The binder service caller. Only the fixed property change notice uses it.
    Service,
    /// The system property reader. Only the kill switch reset uses it, to list properties.
    Getprop,
    /// The content provider shell tool. Only the uninstall clean-up uses it, to put back a row of
    /// an OEM provider that the app changed.
    Content,
}

impl Program {
    /// Every program, for review and tests.
    pub const ALL: [Self; 15] = [
        Self::Cmd,
        Self::Setprop,
        Self::Iptables,
        Self::Ip6tables,
        Self::DiagMdlog,
        Self::Magisk,
        Self::MagiskPolicy,
        Self::APatchMagiskPolicy,
        Self::Ksud,
        Self::Apd,
        Self::Touch,
        Self::AppProcess,
        // Last, so that the program numbers of the helper protocol do not change.
        Self::Service,
        Self::Getprop,
        Self::Content,
    ];

    /// The absolute path of the program.
    pub const fn path(self) -> &'static str {
        match self {
            Self::Cmd => "/system/bin/cmd",
            Self::Setprop => "/system/bin/setprop",
            Self::Iptables => "/system/bin/iptables",
            Self::Ip6tables => "/system/bin/ip6tables",
            Self::DiagMdlog => "/vendor/bin/diag_mdlog",
            Self::Magisk => "/system/bin/magisk",
            Self::MagiskPolicy => "/system/bin/magiskpolicy",
            Self::APatchMagiskPolicy => "/data/adb/ap/bin/magiskpolicy",
            Self::Ksud => "/data/adb/ksud",
            Self::Apd => "/data/adb/apd",
            Self::Touch => "/system/bin/touch",
            Self::AppProcess => "/system/bin/app_process",
            Self::Service => "/system/bin/service",
            Self::Getprop => "/system/bin/getprop",
            Self::Content => "/system/bin/content",
        }
    }

    /// Every absolute path where the program can be, in order of preference. The first entry
    /// is [`Program::path`].
    ///
    /// Magisk puts `magisk` and `magiskpolicy` into `/system/bin` with its mount overlay. When
    /// that overlay is off (for example with a "no mount" module), the binaries are only in
    /// the Magisk tmpfs (`/debug_ramdisk`, or `/sbin` on older Magisk) and in its data folder.
    /// All these folders can be written only by root.
    pub const fn candidates(self) -> &'static [&'static str] {
        match self {
            Self::Magisk => &[
                "/system/bin/magisk",
                "/debug_ramdisk/magisk",
                "/sbin/magisk",
                "/data/adb/magisk/magisk",
            ],
            Self::MagiskPolicy => &[
                "/system/bin/magiskpolicy",
                "/debug_ramdisk/magiskpolicy",
                "/sbin/magiskpolicy",
                "/data/adb/magisk/magiskpolicy",
            ],
            Self::Cmd => &["/system/bin/cmd"],
            Self::Setprop => &["/system/bin/setprop"],
            Self::Iptables => &["/system/bin/iptables"],
            Self::Ip6tables => &["/system/bin/ip6tables"],
            Self::DiagMdlog => &["/vendor/bin/diag_mdlog"],
            Self::APatchMagiskPolicy => &["/data/adb/ap/bin/magiskpolicy"],
            Self::Ksud => &["/data/adb/ksud"],
            Self::Apd => &["/data/adb/apd"],
            Self::Touch => &["/system/bin/touch"],
            Self::AppProcess => &["/system/bin/app_process"],
            Self::Service => &["/system/bin/service"],
            Self::Getprop => &["/system/bin/getprop"],
            Self::Content => &["/system/bin/content"],
        }
    }

    /// The path to start: the first of [`Program::candidates`] that is a regular file owned by
    /// root and not writable by group or others. When none is, [`Program::path`], so that the
    /// start fails with "not found" as before.
    pub fn resolve(self) -> &'static str {
        self.candidates()
            .iter()
            .copied()
            .find(|path| trusted_file(path))
            .unwrap_or_else(|| self.path())
    }
}

/// True when `path` is a regular file (after links) owned by root, with no group or other
/// write bit.
#[cfg(unix)]
fn trusted_file(path: &str) -> bool {
    use std::os::unix::fs::MetadataExt;
    match std::fs::metadata(path) {
        Ok(meta) => meta.is_file() && meta.uid() == 0 && meta.mode() & 0o022 == 0,
        Err(_) => false,
    }
}

/// No process backend on this host: no path is trusted.
#[cfg(not(unix))]
fn trusted_file(_path: &str) -> bool {
    false
}

/// A fixed program and the arguments built from typed fields.
#[derive(Debug, PartialEq, Eq)]
pub struct Argv {
    program: Program,
    args: Vec<String>,
}

impl Argv {
    pub(crate) fn new(program: Program, args: Vec<String>) -> Self {
        Self { program, args }
    }

    /// The program to start.
    pub fn program(&self) -> Program {
        self.program
    }

    /// The absolute path of the program.
    pub fn path(&self) -> &'static str {
        self.program.path()
    }

    /// The path to start on this device ([`Program::resolve`]).
    pub fn resolved_path(&self) -> &'static str {
        self.program.resolve()
    }

    /// The arguments after the program name.
    pub fn args(&self) -> &[String] {
        &self.args
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_program_path_is_absolute_and_not_a_shell() {
        for program in Program::ALL {
            let path = program.path();
            assert!(path.starts_with('/'), "{path} is not absolute");
            assert!(!path.contains(".."), "{path} has a parent step");
            let name = path.rsplit('/').next().unwrap_or_default();
            assert!(
                !matches!(name, "sh" | "bash" | "su" | "toybox" | "busybox"),
                "{path} is a shell or multi-tool"
            );
        }
    }

    #[test]
    fn every_candidate_is_absolute_and_the_first_is_the_path() {
        for program in Program::ALL {
            let candidates = program.candidates();
            assert_eq!(candidates.first().copied(), Some(program.path()));
            for path in candidates {
                assert!(path.starts_with('/'), "{path} is not absolute");
                assert!(!path.contains(".."), "{path} has a parent step");
                let name = path.rsplit('/').next().unwrap_or_default();
                assert!(
                    !matches!(name, "sh" | "bash" | "su" | "toybox" | "busybox"),
                    "{path} is a shell or multi-tool"
                );
            }
        }
    }

    #[test]
    fn magisk_falls_back_to_its_tmpfs_and_data_folder() {
        assert!(
            Program::Magisk
                .candidates()
                .contains(&"/debug_ramdisk/magisk")
        );
        assert!(
            Program::Magisk
                .candidates()
                .contains(&"/data/adb/magisk/magisk")
        );
        assert!(
            Program::MagiskPolicy
                .candidates()
                .contains(&"/debug_ramdisk/magiskpolicy")
        );
    }

    #[test]
    fn a_missing_program_resolves_to_its_fixed_path() {
        // No candidate of the DIAG logger exists on a build host, so the start fails as before.
        assert_eq!(Program::DiagMdlog.resolve(), "/vendor/bin/diag_mdlog");
    }
}
