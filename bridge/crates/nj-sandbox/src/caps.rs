//! Drops the Linux capabilities that the bridge never needs.
//!
//! The bridge runs as root with every capability of the root provider shell. After start-up it
//! keeps only [`KEEP`] and removes every other capability from the effective, permitted and
//! inheritable sets, from the bounding set (so the fixed commands it runs cannot get them back)
//! and from the ambient set.
//!
//! Capabilities belong to each thread. [`drop_unneeded`] changes the calling thread only, and
//! threads that start after it inherit the reduced sets. Call it on the main thread before the
//! daemon threads start; a thread that started earlier keeps its sets.
//!
//! A failure never stops the bridge: the report lists it, and the bridge runs with the sets it
//! has.

use std::fmt::Write as _;

/// The number of the last capability this table knows (`CAP_CHECKPOINT_RESTORE`).
pub const LAST_CAP: u32 = 40;

/// The kernel names of the capabilities, by number (stable kernel interface).
pub const CAP_NAMES: [&str; 41] = [
    "chown",
    "dac_override",
    "dac_read_search",
    "fowner",
    "fsetid",
    "kill",
    "setgid",
    "setuid",
    "setpcap",
    "linux_immutable",
    "net_bind_service",
    "net_broadcast",
    "net_admin",
    "net_raw",
    "ipc_lock",
    "ipc_owner",
    "sys_module",
    "sys_rawio",
    "sys_chroot",
    "sys_ptrace",
    "sys_pacct",
    "sys_admin",
    "sys_boot",
    "sys_nice",
    "sys_resource",
    "sys_time",
    "sys_tty_config",
    "mknod",
    "lease",
    "audit_write",
    "audit_control",
    "setfcap",
    "mac_override",
    "mac_admin",
    "syslog",
    "wake_alarm",
    "block_suspend",
    "audit_read",
    "perfmon",
    "bpf",
    "checkpoint_restore",
];

/// One capability that the bridge keeps, and why.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeptCap {
    /// The capability number.
    pub number: u32,
    /// Why the bridge needs it.
    pub reason: &'static str,
}

/// The capabilities the bridge keeps after start-up. Every other one is dropped.
pub const KEEP: &[KeptCap] = &[
    KeptCap {
        number: 0,
        reason: "chown: state, backup and module staging files",
    },
    KeptCap {
        number: 1,
        reason: "dac_override: files of other users, for example the module folder",
    },
    KeptCap {
        number: 2,
        reason: "dac_read_search: packages.list (0640 system) for the app signature check",
    },
    KeptCap {
        number: 3,
        reason: "fowner: modes of files that other users own",
    },
    KeptCap {
        number: 4,
        reason: "fsetid: keep modes when files of other users change",
    },
    KeptCap {
        number: 5,
        reason: "kill: phone process restart and the process groups of fixed commands",
    },
    KeptCap {
        number: 6,
        reason: "setgid: root provider tools that the fixed commands run",
    },
    KeptCap {
        number: 7,
        reason: "setuid: root provider tools that the fixed commands run",
    },
    KeptCap {
        number: 12,
        reason: "net_admin: NFLOG netlink and the NightJar firewall chains",
    },
    KeptCap {
        number: 13,
        reason: "net_raw: the firewall tool",
    },
    KeptCap {
        number: 19,
        reason: "sys_ptrace: the modem client audit reads /proc/<pid>/fd of other users",
    },
    KeptCap {
        number: 21,
        reason: "sys_admin: module install and remove through the root provider tool",
    },
];

/// The bit of capability `number`, or 0 when the number is out of range.
pub fn bit(number: u32) -> u64 {
    if number > LAST_CAP {
        return 0;
    }
    1u64.checked_shl(number).unwrap_or(0)
}

/// The bits of [`KEEP`].
pub fn keep_mask() -> u64 {
    KEEP.iter().fold(0u64, |mask, cap| mask | bit(cap.number))
}

/// The names of the capabilities in `mask`, in number order.
pub fn names(mask: u64) -> Vec<&'static str> {
    (0..=LAST_CAP)
        .filter(|n| mask & bit(*n) != 0)
        .filter_map(|n| {
            usize::try_from(n)
                .ok()
                .and_then(|i| CAP_NAMES.get(i).copied())
        })
        .collect()
}

/// What [`drop_unneeded`] changes, computed from the current sets.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DropPlan {
    /// The capabilities to remove from the bounding set, in number order.
    pub drop_from_bounding: Vec<u32>,
    /// The effective and permitted sets after the drop. The inheritable set becomes empty.
    pub permitted_after: u64,
}

/// The plan for a thread with `permitted` capabilities and the `bounding` capability numbers.
pub fn plan(permitted: u64, bounding: &[u32]) -> DropPlan {
    let keep = keep_mask();
    let mut drop_from_bounding: Vec<u32> = bounding
        .iter()
        .copied()
        .filter(|n| *n <= LAST_CAP && keep & bit(*n) == 0)
        .collect();
    drop_from_bounding.sort_unstable();
    drop_from_bounding.dedup();
    DropPlan {
        drop_from_bounding,
        permitted_after: permitted & keep,
    }
}

/// The result of [`drop_unneeded`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CapReport {
    /// True when the sets were changed.
    pub applied: bool,
    /// The effective set after the call, read back from the kernel.
    pub effective: u64,
    /// How many capabilities left the bounding set.
    pub bounding_dropped: u32,
    /// What failed, for the log.
    pub problems: Vec<String>,
}

impl CapReport {
    /// One log line, for example `capabilities kept: chown, kill (12 left the bounding set)`.
    pub fn describe(&self) -> String {
        let mut line = String::new();
        if self.applied {
            let kept = names(self.effective);
            let list = if kept.is_empty() {
                "none".to_owned()
            } else {
                kept.join(", ")
            };
            let _ = write!(
                line,
                "capabilities kept: {list} ({} left the bounding set)",
                self.bounding_dropped
            );
        } else {
            line.push_str("capabilities not changed");
        }
        if !self.problems.is_empty() {
            let _ = write!(line, "; problems: {}", self.problems.join("; "));
        }
        line
    }
}

/// Drops every capability not in [`KEEP`] from the calling thread. See the module comment.
#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn drop_unneeded() -> CapReport {
    use rustix::thread::{
        CapabilitySet, CapabilitySets, capabilities, capability_is_in_bounding_set,
        clear_ambient_capability_set, remove_capability_from_bounding_set, set_capabilities,
    };

    let mut report = CapReport {
        applied: false,
        effective: 0,
        bounding_dropped: 0,
        problems: Vec::new(),
    };
    let current = match capabilities(None) {
        Ok(sets) => sets,
        Err(err) => {
            report
                .problems
                .push(format!("cannot read the capability sets: {err}"));
            return report;
        }
    };
    let bounding: Vec<u32> = (0..=LAST_CAP)
        .filter(|n| {
            CapabilitySet::from_bits(bit(*n))
                .is_some_and(|set| capability_is_in_bounding_set(set).unwrap_or(false))
        })
        .collect();
    let plan = plan(current.permitted.bits(), &bounding);

    // The bounding set first: removing from it needs setpcap in the effective set, which the
    // capset call below removes.
    for number in &plan.drop_from_bounding {
        let Some(set) = CapabilitySet::from_bits(bit(*number)) else {
            continue;
        };
        match remove_capability_from_bounding_set(set) {
            Ok(()) => report.bounding_dropped = report.bounding_dropped.saturating_add(1),
            Err(err) => report
                .problems
                .push(format!("bounding set keeps {}: {err}", cap_name(*number))),
        }
    }
    let after = CapabilitySet::from_bits_truncate(plan.permitted_after);
    match set_capabilities(
        None,
        CapabilitySets {
            effective: after,
            permitted: after,
            inheritable: CapabilitySet::empty(),
        },
    ) {
        Ok(()) => report.applied = true,
        Err(err) => report
            .problems
            .push(format!("cannot set the capability sets: {err}")),
    }
    // Old kernels have no ambient set; nothing to clear there.
    if let Err(err) = clear_ambient_capability_set() {
        report
            .problems
            .push(format!("cannot clear the ambient set: {err}"));
    }
    match capabilities(None) {
        Ok(sets) => report.effective = sets.effective.bits(),
        Err(err) => report
            .problems
            .push(format!("cannot read the capability sets back: {err}")),
    }
    report
}

/// Other hosts have no Linux capabilities: nothing changes.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn drop_unneeded() -> CapReport {
    CapReport {
        applied: false,
        effective: 0,
        bounding_dropped: 0,
        problems: vec!["capabilities exist only on Linux and Android".to_owned()],
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn cap_name(number: u32) -> &'static str {
    usize::try_from(number)
        .ok()
        .and_then(|i| CAP_NAMES.get(i).copied())
        .unwrap_or("unknown")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_name_table_matches_the_last_number() {
        assert_eq!(
            CAP_NAMES.len(),
            usize::try_from(LAST_CAP).unwrap_or(0).saturating_add(1)
        );
        assert_eq!(CAP_NAMES.get(12).copied(), Some("net_admin"));
        assert_eq!(CAP_NAMES.get(21).copied(), Some("sys_admin"));
        assert_eq!(CAP_NAMES.get(40).copied(), Some("checkpoint_restore"));
    }

    #[test]
    fn the_keep_list_is_unique_and_never_keeps_dangerous_capabilities() {
        let mut numbers: Vec<u32> = KEEP.iter().map(|c| c.number).collect();
        numbers.sort_unstable();
        let before = numbers.len();
        numbers.dedup();
        assert_eq!(numbers.len(), before);
        let keep = keep_mask();
        for name in [
            "setpcap",
            "sys_module",
            "sys_rawio",
            "sys_boot",
            "sys_time",
            "mknod",
            "mac_admin",
            "mac_override",
            "setfcap",
            "bpf",
            "perfmon",
            "linux_immutable",
        ] {
            let number = CAP_NAMES
                .iter()
                .position(|n| *n == name)
                .unwrap_or(usize::MAX);
            let mask = u32::try_from(number).map(bit).unwrap_or(0);
            assert_ne!(mask, 0, "{name} is in the table");
            assert_eq!(keep & mask, 0, "{name} must be dropped");
        }
        for cap in KEEP {
            let name = CAP_NAMES.get(usize::try_from(cap.number).unwrap_or(usize::MAX));
            assert!(cap.reason.starts_with(name.copied().unwrap_or("?")));
        }
    }

    #[test]
    fn the_plan_keeps_only_the_keep_list() {
        let all = (0..=LAST_CAP).fold(0u64, |m, n| m | bit(n));
        let bounding: Vec<u32> = (0..=LAST_CAP).collect();
        let plan = plan(all, &bounding);
        assert_eq!(plan.permitted_after, keep_mask());
        assert_eq!(
            plan.drop_from_bounding.len(),
            41usize.saturating_sub(KEEP.len())
        );
        assert!(
            plan.drop_from_bounding.contains(&8),
            "setpcap leaves the bounding set"
        );
        assert!(!plan.drop_from_bounding.contains(&12), "net_admin stays");
    }

    #[test]
    fn the_plan_never_adds_a_capability_and_ignores_unknown_numbers() {
        let permitted = bit(5) | bit(16);
        let plan = plan(permitted, &[16, 16, 99, 5]);
        assert_eq!(plan.permitted_after, bit(5));
        assert_eq!(plan.drop_from_bounding, vec![16]);
        assert_eq!(bit(99), 0);
    }

    #[test]
    fn names_and_describe_are_readable() {
        assert_eq!(names(bit(0) | bit(12)), vec!["chown", "net_admin"]);
        let report = CapReport {
            applied: true,
            effective: bit(5),
            bounding_dropped: 29,
            problems: vec!["x".to_owned()],
        };
        assert_eq!(
            report.describe(),
            "capabilities kept: kill (29 left the bounding set); problems: x"
        );
        let none = CapReport {
            applied: false,
            effective: 0,
            bounding_dropped: 0,
            problems: Vec::new(),
        };
        assert_eq!(none.describe(), "capabilities not changed");
    }
}
