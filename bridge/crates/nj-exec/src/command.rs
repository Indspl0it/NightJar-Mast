//! The closed list of fixed commands and the command lines built from them.
//!
//! No IPC message carries a command string or an argument vector. The bridge
//! can start only the variants of [`FixedCommand`], and each variant builds its
//! arguments from typed, checked fields. Adding a variant is a code change
//! that needs review.

use std::fmt;
use std::sync::{PoisonError, RwLock};
use std::time::Duration;

use crate::argv::{Argv, Program};
use crate::error::ExecError;
use crate::error::FieldError;
use crate::fields::{
    AppUid, ContentUpdate, FirewallRule, MdlogFileSizeMb, NetworkTypeBitmask, NightjarPropKey,
    NightjarPropValue, NjChain, PackageName, ROOTBINDER_APK, ROOTBINDER_MAIN_CLASS,
    RootBinderMessage, RuleAction, RuleProto, SepolicyRulesetId, SettingKey, SettingNamespace,
    SettingValue, SimSlot, StagedZip,
};

/// DIAG log mask file that `diag_mdlog` loads. `diag_mdlog` runs as user `shell`, and `/data/adb`
/// is `0700` root, so the folder is under `/data/local/tmp`. Verified on the reference phone (the
/// device profile holds the build): the folder, the shell owner and the `shell_data_file` label
/// work there.
pub const MDLOG_MASK_FILE: &str = "/data/local/tmp/nightjar-mast/mdlog/mask.cfg";
/// Folder that `diag_mdlog` writes its log files into.
pub const MDLOG_OUTPUT_DIR: &str = "/data/local/tmp/nightjar-mast/mdlog/out";
/// The netd hook chain that NightJar chains attach to. netd owns it, so the
/// runner only adds or removes the one jump rule into a NightJar chain.
pub const NETD_OEM_OUT_CHAIN: &str = "oem_out";
/// The NightJar root module id.
pub const MODULE_ID: &str = "nightjar_mast";
/// The file that tells Magisk to remove the NightJar module at the next boot.
pub const MODULE_REMOVE_MARKER: &str = "/data/adb/modules/nightjar_mast/remove";
/// Folder of the NightJar SELinux ruleset files.
pub const SEPOLICY_RULESET_DIR: &str = "/data/adb/modules/nightjar_mast/sepolicy";
/// The Android user that package commands act on.
pub const PACKAGE_USER: &str = "0";
/// The action of the wake broadcast to NightJar Mast ([`FixedCommand::WakeMast`]).
pub const MAST_WAKE_ACTION: &str = "dev.nightjar.mast.action.MODEM_RESTARTED";
/// The one receiver that the wake broadcast names: a component of the NightJar Mast app, by its
/// full name. No part of it comes from a caller.
pub const MAST_WAKE_COMPONENT: &str =
    "dev.nightjar.mast/dev.nightjar.mast.app.wiring.radioactions.ModemRestartWakeReceiver";

/// Longest time most fixed commands may run before the runner kills them.
pub const COMMAND_TIMEOUT: Duration = Duration::from_secs(10);

/// The binder transaction code of `SYSPROPS_TRANSACTION` ("_SPR" as a number). Sent to the
/// activity service, it makes every process run its system property change callbacks. This is
/// what `service call activity 1599295570` does.
pub const PROPERTY_NOTICE_CODE: &str = "1599295570";

/// The property change notice: `service call activity 1599295570`. It has no caller input.
pub(crate) fn property_notice() -> Argv {
    Argv::new(
        Program::Service,
        vec![
            "call".to_owned(),
            "activity".to_owned(),
            PROPERTY_NOTICE_CODE.to_owned(),
        ],
    )
}
/// Longest time a module install or remove may run before the runner kills
/// it. The root provider unpacks and checks the module zip, which takes longer
/// than the other commands.
pub const MODULE_COMMAND_TIMEOUT: Duration = Duration::from_secs(60);

/// The device facts of the package rules, from the active device profile.
///
/// `log_uploaders` are the log and crash uploader packages that the log-upload shield may
/// disable. Each one is listed in the profile with evidence of what it uploads. While the list is
/// empty (an unknown phone, or a profile with no uploader inventory), the log-upload shield has
/// no package to disable. Every other disable reason takes any valid package name.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PackagePolicy {
    log_uploaders: Vec<String>,
}

impl PackagePolicy {
    /// A policy with the profile's uploader packages.
    pub fn new(log_uploaders: Vec<String>) -> Self {
        Self { log_uploaders }
    }
}

/// The policy of the bridge now. `None` until the bridge publishes the active profile: the
/// default policy then lists no uploader.
static POLICY: RwLock<Option<PackagePolicy>> = RwLock::new(None);

/// Sets the package policy of the bridge. The bridge calls it each time the active profile
/// changes, also for the generic profile.
pub fn set_package_policy(policy: PackagePolicy) {
    // A policy is replaced as a whole value, so a poisoned lock still holds a valid value.
    *POLICY.write().unwrap_or_else(PoisonError::into_inner) = Some(policy);
}

/// Runs `check` with the policy of the bridge now.
fn with_policy<T>(check: impl FnOnce(&PackagePolicy) -> T) -> T {
    let guard = POLICY.read().unwrap_or_else(PoisonError::into_inner);
    match guard.as_ref() {
        Some(policy) => check(policy),
        None => check(&PackagePolicy::default()),
    }
}

/// Why a package is disabled. Each reason has its own rule for which packages
/// it may target.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum DisableReason {
    /// The log-upload shield: only the uploader packages of the device profile
    /// ([`PackagePolicy`]).
    LogUploader,
    /// The user disables an app that holds carrier privileges. The guarded
    /// writer checks the privilege before it calls. Any valid package is accepted
    /// here.
    CarrierPrivileged,
}

/// What a package command does.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum PackageAction {
    /// Enable the package for the user. Always allowed, because it only
    /// restores a package.
    Enable,
    /// Disable the package for the user, for the given reason.
    Disable(DisableReason),
}

/// Checks that `package` may be disabled for `reason`.
pub fn check_disable(package: &PackageName, reason: DisableReason) -> Result<(), ExecError> {
    with_policy(|policy| check_disable_with(policy, package, reason))
}

/// [`check_disable`] with an explicit `policy`.
pub fn check_disable_with(
    policy: &PackagePolicy,
    package: &PackageName,
    reason: DisableReason,
) -> Result<(), ExecError> {
    match reason {
        DisableReason::LogUploader
            if !policy
                .log_uploaders
                .iter()
                .any(|uploader| uploader == package.as_str()) =>
        {
            Err(ExecError::PackageNotAllowed(reason))
        }
        DisableReason::LogUploader | DisableReason::CarrierPrivileged => Ok(()),
    }
}

/// What `diag_mdlog` does.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum MdlogAction {
    /// Start the logger with the NightJar mask. It runs until it is stopped and
    /// clears the log masks it set when it exits (`-c`).
    Start {
        /// Size of one output file.
        file_size_mb: MdlogFileSizeMb,
    },
    /// Ask the running logger to stop (`-k`).
    Stop,
}

/// The IP family of a firewall command.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum IpFamily {
    /// `iptables`.
    V4,
    /// `ip6tables`.
    V6,
}

/// What a firewall command does to one NightJar chain.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum IptablesOp {
    /// Print the rules of the chain (`-S`). Read-only.
    List,
    /// Check that `oem_out` jumps to the chain (`-C`). Read-only.
    CheckAttached,
    /// Create the chain (`-N`).
    Create,
    /// Remove every rule of the chain (`-F`).
    Flush,
    /// Delete the empty chain (`-X`).
    Delete,
    /// Add the jump from `oem_out` to the chain.
    AttachToOemOut,
    /// Remove the jump from `oem_out` to the chain.
    DetachFromOemOut,
    /// Append a rule that copies every packet to an NFLOG group.
    AppendNflog {
        /// NFLOG group number.
        group: u16,
    },
    /// Append a rule that rejects packets from one app uid.
    AppendRejectUid {
        /// The app uid.
        uid: AppUid,
    },
    /// Append one typed rule to the end of the chain (`-A`).
    AppendRule {
        /// The rule.
        rule: FirewallRule,
    },
    /// Insert one typed rule at the top of the chain (`-I`), before the tail rules.
    InsertRule {
        /// The rule.
        rule: FirewallRule,
    },
    /// Delete the first rule of the chain that matches the typed rule (`-D`).
    DeleteRule {
        /// The rule.
        rule: FirewallRule,
    },
    /// Check that the chain has the typed rule (`-C`). Read-only. Exit code 0
    /// means the rule is there.
    CheckRule {
        /// The rule.
        rule: FirewallRule,
    },
}

impl IptablesOp {
    /// True when the operation does not change the firewall.
    pub const fn is_read_only(self) -> bool {
        matches!(
            self,
            Self::List | Self::CheckAttached | Self::CheckRule { .. }
        )
    }
}

/// The root provider whose tools install modules and load SELinux rules.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RootProvider {
    /// Magisk.
    Magisk,
    /// KernelSU.
    KernelSu,
    /// APatch.
    APatch,
}

/// How a command affects the device.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Effect {
    /// Reads state only.
    ReadOnly,
    /// Starts or stops the DIAG logger, or wakes the NightJar Mast app. It changes no radio,
    /// network, framework or firewall setting, and the logger clears its own masks.
    Observe,
    /// Changes device state. Only the guarded writer path may run it, with the
    /// prior state recorded first.
    Mutating,
}

/// The name of each [`FixedCommand`] variant.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum FixedCommandKind {
    /// [`FixedCommand::AllowedNetworkTypes`].
    AllowedNetworkTypes,
    /// [`FixedCommand::GetAllowedNetworkTypes`].
    GetAllowedNetworkTypes,
    /// [`FixedCommand::AirplaneMode`].
    AirplaneMode,
    /// [`FixedCommand::DiagMdlog`].
    DiagMdlog,
    /// [`FixedCommand::Iptables`].
    Iptables,
    /// [`FixedCommand::PackageEnable`].
    PackageEnable,
    /// [`FixedCommand::SetNightjarProp`].
    SetNightjarProp,
    /// [`FixedCommand::SepolicyLive`].
    SepolicyLive,
    /// [`FixedCommand::ModuleInstall`].
    ModuleInstall,
    /// [`FixedCommand::ModuleRemove`].
    ModuleRemove,
    /// [`FixedCommand::RootBinderRevert`].
    RootBinderRevert,
    /// [`FixedCommand::SettingPut`].
    SettingPut,
    /// [`FixedCommand::ContentUpdate`].
    ContentUpdate,
    /// [`FixedCommand::ListProps`].
    ListProps,
    /// [`FixedCommand::GetSetting`].
    GetSetting,
    /// [`FixedCommand::ListPackages`].
    ListPackages,
    /// [`FixedCommand::WakeMast`].
    WakeMast,
}

impl FixedCommandKind {
    /// Every variant of the fixed command list.
    pub const ALL: [Self; 17] = [
        Self::AllowedNetworkTypes,
        Self::GetAllowedNetworkTypes,
        Self::AirplaneMode,
        Self::DiagMdlog,
        Self::Iptables,
        Self::PackageEnable,
        Self::SetNightjarProp,
        Self::SepolicyLive,
        Self::ModuleInstall,
        Self::ModuleRemove,
        Self::RootBinderRevert,
        Self::SettingPut,
        Self::ContentUpdate,
        Self::ListProps,
        Self::GetSetting,
        Self::ListPackages,
        Self::WakeMast,
    ];

    /// The variant name.
    pub const fn name(self) -> &'static str {
        match self {
            Self::AllowedNetworkTypes => "AllowedNetworkTypes",
            Self::GetAllowedNetworkTypes => "GetAllowedNetworkTypes",
            Self::AirplaneMode => "AirplaneMode",
            Self::DiagMdlog => "DiagMdlog",
            Self::Iptables => "Iptables",
            Self::PackageEnable => "PackageEnable",
            Self::SetNightjarProp => "SetNightjarProp",
            Self::SepolicyLive => "SepolicyLive",
            Self::ModuleInstall => "ModuleInstall",
            Self::ModuleRemove => "ModuleRemove",
            Self::RootBinderRevert => "RootBinderRevert",
            Self::SettingPut => "SettingPut",
            Self::ContentUpdate => "ContentUpdate",
            Self::ListProps => "ListProps",
            Self::GetSetting => "GetSetting",
            Self::ListPackages => "ListPackages",
            Self::WakeMast => "WakeMast",
        }
    }
}

impl fmt::Display for FixedCommandKind {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(self.name())
    }
}

/// The only system commands the bridge can run.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum FixedCommand {
    /// Set the allowed network types of the user reason for one SIM slot:
    /// `cmd phone set-allowed-network-types-for-users -s <sub> <bits>`.
    AllowedNetworkTypes {
        /// SIM slot index (`-s` takes a slot index).
        sub: SimSlot,
        /// Allowed network types.
        bitmask: NetworkTypeBitmask,
    },
    /// Read the allowed network types of the user reason for one SIM slot:
    /// `cmd phone get-allowed-network-types-for-users -s <sub>`.
    GetAllowedNetworkTypes {
        /// SIM slot index.
        sub: SimSlot,
    },
    /// `cmd connectivity airplane-mode enable|disable`.
    AirplaneMode {
        /// True sets airplane mode on.
        on: bool,
    },
    /// Start or stop the on-device DIAG logger.
    DiagMdlog {
        /// Start or stop.
        action: MdlogAction,
    },
    /// One operation on one NightJar firewall chain.
    Iptables {
        /// IPv4 or IPv6.
        family: IpFamily,
        /// The NightJar chain.
        chain: NjChain,
        /// The operation.
        op: IptablesOp,
    },
    /// `cmd package disable-user|enable --user 0 <pkg>`. This is what `pm`
    /// runs, without the `pm` shell script.
    PackageEnable {
        /// The package.
        package: PackageName,
        /// Enable, or disable for a reason.
        action: PackageAction,
    },
    /// `setprop <persist.nightjar.mast.*> <value>`, then the fixed property change notice
    /// ([`PROPERTY_NOTICE_CODE`]) so that hooked processes read the new value at once.
    SetNightjarProp {
        /// The property key.
        key: NightjarPropKey,
        /// The property value.
        value: NightjarPropValue,
    },
    /// Load one NightJar SELinux ruleset into the live policy.
    SepolicyLive {
        /// The root provider whose policy tool loads the rules.
        provider: RootProvider,
        /// The ruleset id.
        ruleset: SepolicyRulesetId,
    },
    /// Install the staged NightJar module zip.
    ModuleInstall {
        /// The root provider that installs the module.
        provider: RootProvider,
        /// The staged zip.
        zip: StagedZip,
    },
    /// Remove the NightJar module (the root provider removes it at the next boot).
    ModuleRemove {
        /// The root provider that removes the module.
        provider: RootProvider,
    },
    /// Run one request of the NightJar root binder helper from the copy of the app package that
    /// the bridge keeps ([`ROOTBINDER_APK`]):
    /// `app_process -Djava.class.path=<copy> / <helper class> --once <hex request>`. Only the
    /// uninstall clean-up uses it, to put back a framework setting that the app changed.
    RootBinderRevert {
        /// The request that sets the value from before the app changed it.
        message: RootBinderMessage,
    },
    /// `cmd settings put <namespace> <key> <value>`, or `cmd settings delete <namespace> <key>`
    /// when `value` is `None`. The uninstall clean-up uses it to put back a setting that the app
    /// changed through its root shell, with the value from before the change.
    SettingPut {
        /// The settings table.
        namespace: SettingNamespace,
        /// The setting key.
        key: SettingKey,
        /// The value, or `None` to delete the setting (it did not exist before).
        value: Option<SettingValue>,
    },
    /// `content update --uri <uri> --bind <column>:i:<value> ... --where <key>='<package>'`: puts
    /// back the integer columns of one row of an OEM provider that the app changed. The uninstall
    /// clean-up uses it. The URI and the column names come from the device profile and are
    /// checked by the typed fields; the values are integers.
    ContentUpdate {
        /// The typed update.
        update: ContentUpdate,
    },
    /// `getprop`: lists every system property. Read-only. The kill switch reset reads the
    /// list and keeps only the properties under [`crate::HOOK_KILL_SWITCH_PREFIX`].
    ListProps,
    /// `cmd settings get <namespace> <key>`. Read-only. The guarded system command reads the
    /// value that it replaces (for example the airplane mode setting) before it changes it.
    GetSetting {
        /// The settings table.
        namespace: SettingNamespace,
        /// The setting key.
        key: SettingKey,
    },
    /// `cmd package list packages --user 0`, with `-d` when `disabled_only` is true. Read-only.
    /// The guarded system command reads the enabled state of a package with it.
    ListPackages {
        /// True to list only the packages that are disabled for the user.
        disabled_only: bool,
    },
    /// `cmd activity broadcast --user 0 -a <fixed action> -n <fixed receiver>`: one explicit
    /// broadcast to the modem restart receiver of the NightJar Mast app, so that the app starts
    /// when a modem restart comes while it is not running. It has no field: the action, the
    /// receiver and the user are constants ([`MAST_WAKE_ACTION`], [`MAST_WAKE_COMPONENT`]). It
    /// changes no device state, and it names no package other than NightJar Mast.
    WakeMast,
}

impl FixedCommand {
    /// The variant name.
    pub const fn kind(&self) -> FixedCommandKind {
        match self {
            Self::AllowedNetworkTypes { .. } => FixedCommandKind::AllowedNetworkTypes,
            Self::GetAllowedNetworkTypes { .. } => FixedCommandKind::GetAllowedNetworkTypes,
            Self::AirplaneMode { .. } => FixedCommandKind::AirplaneMode,
            Self::DiagMdlog { .. } => FixedCommandKind::DiagMdlog,
            Self::Iptables { .. } => FixedCommandKind::Iptables,
            Self::PackageEnable { .. } => FixedCommandKind::PackageEnable,
            Self::SetNightjarProp { .. } => FixedCommandKind::SetNightjarProp,
            Self::SepolicyLive { .. } => FixedCommandKind::SepolicyLive,
            Self::ModuleInstall { .. } => FixedCommandKind::ModuleInstall,
            Self::ModuleRemove { .. } => FixedCommandKind::ModuleRemove,
            Self::RootBinderRevert { .. } => FixedCommandKind::RootBinderRevert,
            Self::SettingPut { .. } => FixedCommandKind::SettingPut,
            Self::ContentUpdate { .. } => FixedCommandKind::ContentUpdate,
            Self::ListProps => FixedCommandKind::ListProps,
            Self::GetSetting { .. } => FixedCommandKind::GetSetting,
            Self::ListPackages { .. } => FixedCommandKind::ListPackages,
            Self::WakeMast => FixedCommandKind::WakeMast,
        }
    }

    /// How the command affects the device.
    pub const fn effect(&self) -> Effect {
        match self {
            Self::GetAllowedNetworkTypes { .. }
            | Self::ListProps
            | Self::GetSetting { .. }
            | Self::ListPackages { .. } => Effect::ReadOnly,
            Self::Iptables { op, .. } if op.is_read_only() => Effect::ReadOnly,
            Self::DiagMdlog { .. } | Self::WakeMast => Effect::Observe,
            Self::AllowedNetworkTypes { .. }
            | Self::AirplaneMode { .. }
            | Self::Iptables { .. }
            | Self::PackageEnable { .. }
            | Self::SetNightjarProp { .. }
            | Self::SepolicyLive { .. }
            | Self::ModuleInstall { .. }
            | Self::ModuleRemove { .. }
            | Self::RootBinderRevert { .. }
            | Self::SettingPut { .. }
            | Self::ContentUpdate { .. } => Effect::Mutating,
        }
    }

    /// True when the command changes how the phone uses the radio.
    pub const fn touches_radio(&self) -> bool {
        matches!(
            self,
            Self::AllowedNetworkTypes { .. } | Self::AirplaneMode { .. }
        )
    }

    /// True when the command runs until it is stopped, so the bounded run
    /// cannot start it.
    pub const fn is_long_running(&self) -> bool {
        matches!(
            self,
            Self::DiagMdlog {
                action: MdlogAction::Start { .. }
            }
        )
    }

    /// Longest time a bounded run of this command may take before the runner
    /// kills it: [`MODULE_COMMAND_TIMEOUT`] for module install and remove,
    /// [`COMMAND_TIMEOUT`] for every other command.
    pub const fn timeout(&self) -> Duration {
        match self {
            Self::ModuleInstall { .. } | Self::ModuleRemove { .. } => MODULE_COMMAND_TIMEOUT,
            Self::AllowedNetworkTypes { .. }
            | Self::GetAllowedNetworkTypes { .. }
            | Self::AirplaneMode { .. }
            | Self::DiagMdlog { .. }
            | Self::Iptables { .. }
            | Self::PackageEnable { .. }
            | Self::SetNightjarProp { .. }
            | Self::SepolicyLive { .. }
            | Self::RootBinderRevert { .. }
            | Self::SettingPut { .. }
            | Self::ContentUpdate { .. }
            | Self::ListProps
            | Self::GetSetting { .. }
            | Self::ListPackages { .. }
            | Self::WakeMast => COMMAND_TIMEOUT,
        }
    }

    /// The read-only command that reads the value this command replaces, if a
    /// fixed command can read it. The guarded writer runs it first and logs
    /// the result as the prior state.
    pub fn prior_state_query(&self) -> Option<Self> {
        match self {
            Self::AllowedNetworkTypes { sub, .. } => {
                Some(Self::GetAllowedNetworkTypes { sub: *sub })
            }
            Self::GetAllowedNetworkTypes { .. }
            | Self::AirplaneMode { .. }
            | Self::DiagMdlog { .. }
            | Self::Iptables { .. }
            | Self::PackageEnable { .. }
            | Self::SetNightjarProp { .. }
            | Self::SepolicyLive { .. }
            | Self::ModuleInstall { .. }
            | Self::ModuleRemove { .. }
            | Self::RootBinderRevert { .. }
            | Self::SettingPut { .. }
            | Self::ContentUpdate { .. }
            | Self::ListProps
            | Self::GetSetting { .. }
            | Self::ListPackages { .. }
            | Self::WakeMast => None,
        }
    }

    /// Builds the program and arguments from the typed fields.
    /// The fixed step that follows a successful command, if any. Only a `SetNightjarProp`
    /// has one: the property change notice. Nothing in it comes from the caller.
    pub(crate) fn follow_up(&self) -> Option<Argv> {
        match self {
            Self::SetNightjarProp { .. } => Some(property_notice()),
            _ => None,
        }
    }

    pub(crate) fn argv(&self) -> Result<Argv, ExecError> {
        let argv = match self {
            Self::AllowedNetworkTypes { sub, bitmask } => Argv::new(
                Program::Cmd,
                vec![
                    owned("phone"),
                    owned("set-allowed-network-types-for-users"),
                    owned("-s"),
                    sub.index().to_string(),
                    bitmask.to_binary_string(),
                ],
            ),
            Self::GetAllowedNetworkTypes { sub } => Argv::new(
                Program::Cmd,
                vec![
                    owned("phone"),
                    owned("get-allowed-network-types-for-users"),
                    owned("-s"),
                    sub.index().to_string(),
                ],
            ),
            Self::AirplaneMode { on } => Argv::new(
                Program::Cmd,
                vec![
                    owned("connectivity"),
                    owned("airplane-mode"),
                    owned(if *on { "enable" } else { "disable" }),
                ],
            ),
            Self::DiagMdlog { action } => Argv::new(Program::DiagMdlog, mdlog_args(*action)),
            Self::Iptables { family, chain, op } => {
                let program = match family {
                    IpFamily::V4 => Program::Iptables,
                    IpFamily::V6 => Program::Ip6tables,
                };
                Argv::new(program, iptables_args(*family, chain, *op)?)
            }
            Self::PackageEnable { package, action } => {
                let verb = match action {
                    PackageAction::Enable => "enable",
                    PackageAction::Disable(reason) => {
                        check_disable(package, *reason)?;
                        "disable-user"
                    }
                };
                Argv::new(
                    Program::Cmd,
                    vec![
                        owned("package"),
                        owned(verb),
                        owned("--user"),
                        owned(PACKAGE_USER),
                        package.as_str().to_owned(),
                    ],
                )
            }
            Self::SetNightjarProp { key, value } => Argv::new(
                Program::Setprop,
                vec![key.as_str().to_owned(), value.as_str().to_owned()],
            ),
            Self::ListProps => Argv::new(Program::Getprop, Vec::new()),
            Self::GetSetting { namespace, key } => Argv::new(
                Program::Cmd,
                vec![
                    owned("settings"),
                    owned("get"),
                    owned(namespace.as_str()),
                    key.as_str().to_owned(),
                ],
            ),
            Self::ListPackages { disabled_only } => {
                let mut args = owned_all(&["package", "list", "packages", "--user", PACKAGE_USER]);
                if *disabled_only {
                    args.push(owned("-d"));
                }
                Argv::new(Program::Cmd, args)
            }
            Self::WakeMast => Argv::new(
                Program::Cmd,
                owned_all(&[
                    "activity",
                    "broadcast",
                    "--user",
                    PACKAGE_USER,
                    "-a",
                    MAST_WAKE_ACTION,
                    "-n",
                    MAST_WAKE_COMPONENT,
                ]),
            ),
            Self::ContentUpdate { update } => Argv::new(Program::Content, update.args()),
            Self::SettingPut {
                namespace,
                key,
                value,
            } => {
                let mut args = vec![owned("settings")];
                match value {
                    Some(value) => {
                        args.push(owned("put"));
                        args.push(owned(namespace.as_str()));
                        args.push(key.as_str().to_owned());
                        args.push(value.as_str().to_owned());
                    }
                    None => {
                        args.push(owned("delete"));
                        args.push(owned(namespace.as_str()));
                        args.push(key.as_str().to_owned());
                    }
                }
                Argv::new(Program::Cmd, args)
            }
            Self::SepolicyLive { provider, ruleset } => {
                let file = format!("{SEPOLICY_RULESET_DIR}/{}.rule", ruleset.as_str());
                let (program, mut args) = match provider {
                    RootProvider::Magisk => {
                        (Program::MagiskPolicy, owned_all(&["--live", "--apply"]))
                    }
                    RootProvider::APatch => (
                        Program::APatchMagiskPolicy,
                        owned_all(&["--live", "--apply"]),
                    ),
                    RootProvider::KernelSu => (Program::Ksud, owned_all(&["sepolicy", "apply"])),
                };
                args.push(file);
                Argv::new(program, args)
            }
            Self::ModuleInstall { provider, zip } => {
                let (program, mut args) = match provider {
                    RootProvider::Magisk => (Program::Magisk, owned_all(&["--install-module"])),
                    RootProvider::KernelSu => (Program::Ksud, owned_all(&["module", "install"])),
                    RootProvider::APatch => (Program::Apd, owned_all(&["module", "install"])),
                };
                args.push(zip.path());
                Argv::new(program, args)
            }
            Self::ModuleRemove { provider } => match provider {
                // Magisk has no command that removes one module. Its manager
                // creates this marker file, and Magisk removes the module at boot.
                RootProvider::Magisk => {
                    Argv::new(Program::Touch, owned_all(&[MODULE_REMOVE_MARKER]))
                }
                RootProvider::KernelSu => Argv::new(
                    Program::Ksud,
                    owned_all(&["module", "uninstall", MODULE_ID]),
                ),
                RootProvider::APatch => {
                    Argv::new(Program::Apd, owned_all(&["module", "uninstall", MODULE_ID]))
                }
            },
            Self::RootBinderRevert { message } => Argv::new(
                Program::AppProcess,
                vec![
                    format!("-Djava.class.path={ROOTBINDER_APK}"),
                    owned("/"),
                    owned(ROOTBINDER_MAIN_CLASS),
                    owned("--once"),
                    message.hex(),
                ],
            ),
        };
        Ok(argv)
    }
}

fn owned(text: &str) -> String {
    text.to_owned()
}

fn owned_all(texts: &[&str]) -> Vec<String> {
    texts.iter().map(|text| (*text).to_owned()).collect()
}

fn mdlog_args(action: MdlogAction) -> Vec<String> {
    match action {
        MdlogAction::Start { file_size_mb } => vec![
            owned("-f"),
            owned(MDLOG_MASK_FILE),
            owned("-o"),
            owned(MDLOG_OUTPUT_DIR),
            owned("-c"),
            owned("-s"),
            file_size_mb.megabytes().to_string(),
        ],
        MdlogAction::Stop => vec![owned("-k")],
    }
}

fn iptables_args(
    family: IpFamily,
    chain: &NjChain,
    op: IptablesOp,
) -> Result<Vec<String>, FieldError> {
    // `-w` waits for the xtables lock that netd also takes. The runner timeout
    // bounds the wait.
    let chain = chain.as_str().to_owned();
    let rule_op = match op {
        IptablesOp::AppendRule { rule } => Some(("-A", rule)),
        IptablesOp::InsertRule { rule } => Some(("-I", rule)),
        IptablesOp::DeleteRule { rule } => Some(("-D", rule)),
        IptablesOp::CheckRule { rule } => Some(("-C", rule)),
        IptablesOp::List
        | IptablesOp::CheckAttached
        | IptablesOp::Create
        | IptablesOp::Flush
        | IptablesOp::Delete
        | IptablesOp::AttachToOemOut
        | IptablesOp::DetachFromOemOut
        | IptablesOp::AppendNflog { .. }
        | IptablesOp::AppendRejectUid { .. } => None,
    };
    if let Some((verb, rule)) = rule_op {
        let mut args = vec![owned("-w"), owned(verb), chain];
        args.extend(rule_args(family, rule)?);
        return Ok(args);
    }
    let rest = match op {
        IptablesOp::List => vec![owned("-S"), chain],
        IptablesOp::CheckAttached => {
            vec![owned("-C"), owned(NETD_OEM_OUT_CHAIN), owned("-j"), chain]
        }
        IptablesOp::Create => vec![owned("-N"), chain],
        IptablesOp::Flush => vec![owned("-F"), chain],
        IptablesOp::Delete => vec![owned("-X"), chain],
        IptablesOp::AttachToOemOut => {
            vec![owned("-A"), owned(NETD_OEM_OUT_CHAIN), owned("-j"), chain]
        }
        IptablesOp::DetachFromOemOut => {
            vec![owned("-D"), owned(NETD_OEM_OUT_CHAIN), owned("-j"), chain]
        }
        IptablesOp::AppendNflog { group } => vec![
            owned("-A"),
            chain,
            owned("-j"),
            owned("NFLOG"),
            owned("--nflog-group"),
            group.to_string(),
        ],
        IptablesOp::AppendRejectUid { uid } => vec![
            owned("-A"),
            chain,
            owned("-m"),
            owned("owner"),
            owned("--uid-owner"),
            uid.get().to_string(),
            owned("-j"),
            owned("REJECT"),
        ],
        // Handled above with the typed rule.
        IptablesOp::AppendRule { .. }
        | IptablesOp::InsertRule { .. }
        | IptablesOp::DeleteRule { .. }
        | IptablesOp::CheckRule { .. } => Vec::new(),
    };
    let mut args = vec![owned("-w")];
    args.extend(rest);
    Ok(args)
}

/// The match and target words of one typed rule, in a fixed order:
/// protocol, port, destination, owner, target. `--dport` follows `-p`,
/// because the protocol loads the port match.
fn rule_args(family: IpFamily, rule: FirewallRule) -> Result<Vec<String>, FieldError> {
    if let Some(needed) = rule.family()
        && needed != family
    {
        return Err(FieldError::AddressFamilyMismatch);
    }
    let mut args = Vec::new();
    match rule.proto() {
        RuleProto::Any => {
            if rule.dport().is_some() {
                return Err(FieldError::PortWithoutProtocol);
            }
        }
        RuleProto::Tcp => args.extend([owned("-p"), owned("tcp")]),
        RuleProto::Udp => args.extend([owned("-p"), owned("udp")]),
    }
    if let Some(port) = rule.dport() {
        args.extend([owned("--dport"), port.get().to_string()]);
    }
    if let Some(dest) = rule.dest() {
        args.extend([owned("-d"), dest.to_arg()]);
    }
    if let Some(uid) = rule.uid() {
        args.extend([
            owned("-m"),
            owned("owner"),
            owned("--uid-owner"),
            uid.get().to_string(),
        ]);
    }
    args.push(owned("-j"));
    match rule.action() {
        RuleAction::Accept => args.push(owned("ACCEPT")),
        RuleAction::Reject => args.push(owned("REJECT")),
        RuleAction::Drop => args.push(owned("DROP")),
        RuleAction::Return => args.push(owned("RETURN")),
        RuleAction::Nflog { group } => {
            args.extend([owned("NFLOG"), owned("--nflog-group"), group.to_string()])
        }
    }
    Ok(args)
}

#[cfg(test)]
mod tests {
    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    fn line(command: &FixedCommand) -> Result<Vec<String>, ExecError> {
        let argv = command.argv()?;
        let mut words = vec![argv.path().to_owned()];
        words.extend(argv.args().iter().cloned());
        Ok(words)
    }

    #[test]
    fn root_binder_revert_line() -> Result<(), Box<dyn std::error::Error>> {
        let command = FixedCommand::RootBinderRevert {
            message: RootBinderMessage::new(&[0x08, 0x01, 0xFF])?,
        };
        assert_eq!(
            line(&command)?,
            words(
                "/system/bin/app_process -Djava.class.path=/data/adb/nightjar-mast/rootbinder/base.apk \
                 / dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderMain --once 0801ff"
            )
        );
        assert_eq!(command.effect(), Effect::Mutating);
        Ok(())
    }

    fn words(text: &str) -> Vec<String> {
        text.split(' ').map(str::to_owned).collect()
    }

    fn slot0() -> Result<SimSlot, crate::FieldError> {
        SimSlot::new(0)
    }

    #[test]
    fn allowed_network_types_uses_the_binary_bitmask() -> TestResult {
        let command = FixedCommand::AllowedNetworkTypes {
            sub: slot0()?,
            bitmask: NetworkTypeBitmask::from_binary_str("1000000000000011")?,
        };
        assert_eq!(
            line(&command)?,
            words(
                "/system/bin/cmd phone set-allowed-network-types-for-users -s 0 1000000000000011"
            )
        );
        let restore = FixedCommand::AllowedNetworkTypes {
            sub: SimSlot::new(1)?,
            bitmask: NetworkTypeBitmask::from_binary_str("11011111101111111111")?,
        };
        assert_eq!(
            line(&restore)?,
            words(
                "/system/bin/cmd phone set-allowed-network-types-for-users -s 1 11011111101111111111"
            )
        );
        Ok(())
    }

    #[test]
    fn get_allowed_network_types_line() -> TestResult {
        let command = FixedCommand::GetAllowedNetworkTypes {
            sub: SimSlot::new(1)?,
        };
        assert_eq!(
            line(&command)?,
            words("/system/bin/cmd phone get-allowed-network-types-for-users -s 1")
        );
        Ok(())
    }

    #[test]
    fn airplane_mode_lines() -> TestResult {
        assert_eq!(
            line(&FixedCommand::AirplaneMode { on: true })?,
            words("/system/bin/cmd connectivity airplane-mode enable")
        );
        assert_eq!(
            line(&FixedCommand::AirplaneMode { on: false })?,
            words("/system/bin/cmd connectivity airplane-mode disable")
        );
        Ok(())
    }

    #[test]
    fn diag_mdlog_lines() -> TestResult {
        let start = FixedCommand::DiagMdlog {
            action: MdlogAction::Start {
                file_size_mb: MdlogFileSizeMb::DEFAULT,
            },
        };
        assert_eq!(
            line(&start)?,
            words(
                "/vendor/bin/diag_mdlog -f /data/local/tmp/nightjar-mast/mdlog/mask.cfg -o /data/local/tmp/nightjar-mast/mdlog/out -c -s 50"
            )
        );
        let stop = FixedCommand::DiagMdlog {
            action: MdlogAction::Stop,
        };
        assert_eq!(line(&stop)?, words("/vendor/bin/diag_mdlog -k"));
        Ok(())
    }

    #[test]
    fn iptables_lines_touch_only_the_nightjar_chain() -> TestResult {
        let chain = NjChain::new("njmast_out")?;
        let cases = [
            (
                IpFamily::V4,
                IptablesOp::List,
                "/system/bin/iptables -w -S njmast_out",
            ),
            (
                IpFamily::V4,
                IptablesOp::CheckAttached,
                "/system/bin/iptables -w -C oem_out -j njmast_out",
            ),
            (
                IpFamily::V6,
                IptablesOp::Create,
                "/system/bin/ip6tables -w -N njmast_out",
            ),
            (
                IpFamily::V4,
                IptablesOp::Flush,
                "/system/bin/iptables -w -F njmast_out",
            ),
            (
                IpFamily::V6,
                IptablesOp::Delete,
                "/system/bin/ip6tables -w -X njmast_out",
            ),
            (
                IpFamily::V4,
                IptablesOp::AttachToOemOut,
                "/system/bin/iptables -w -A oem_out -j njmast_out",
            ),
            (
                IpFamily::V4,
                IptablesOp::DetachFromOemOut,
                "/system/bin/iptables -w -D oem_out -j njmast_out",
            ),
            (
                IpFamily::V4,
                IptablesOp::AppendNflog { group: 5 },
                "/system/bin/iptables -w -A njmast_out -j NFLOG --nflog-group 5",
            ),
            (
                IpFamily::V6,
                IptablesOp::AppendRejectUid {
                    uid: AppUid::new(10_123)?,
                },
                "/system/bin/ip6tables -w -A njmast_out -m owner --uid-owner 10123 -j REJECT",
            ),
        ];
        for (family, op, expected) in cases {
            let command = FixedCommand::Iptables {
                family,
                chain: chain.clone(),
                op,
            };
            assert_eq!(line(&command)?, words(expected));
        }
        Ok(())
    }

    #[test]
    fn package_enable_lines() -> TestResult {
        let package = PackageName::new("com.example.carrier")?;
        let disable = FixedCommand::PackageEnable {
            package: package.clone(),
            action: PackageAction::Disable(DisableReason::CarrierPrivileged),
        };
        assert_eq!(
            line(&disable)?,
            words("/system/bin/cmd package disable-user --user 0 com.example.carrier")
        );
        let enable = FixedCommand::PackageEnable {
            package,
            action: PackageAction::Enable,
        };
        assert_eq!(
            line(&enable)?,
            words("/system/bin/cmd package enable --user 0 com.example.carrier")
        );
        Ok(())
    }

    #[test]
    fn the_prior_state_reads_are_read_only_lines() -> TestResult {
        let get = FixedCommand::GetSetting {
            namespace: SettingNamespace::Global,
            key: SettingKey::new("airplane_mode_on")?,
        };
        assert_eq!(get.effect(), Effect::ReadOnly);
        assert_eq!(
            line(&get)?,
            words("/system/bin/cmd settings get global airplane_mode_on")
        );
        let all = FixedCommand::ListPackages {
            disabled_only: false,
        };
        let disabled = FixedCommand::ListPackages {
            disabled_only: true,
        };
        assert_eq!(all.effect(), Effect::ReadOnly);
        assert_eq!(
            line(&all)?,
            words("/system/bin/cmd package list packages --user 0")
        );
        assert_eq!(
            line(&disabled)?,
            words("/system/bin/cmd package list packages --user 0 -d")
        );
        Ok(())
    }

    #[test]
    fn the_wake_is_one_fixed_broadcast_to_the_mast_receiver() -> TestResult {
        let wake = FixedCommand::WakeMast;
        assert_eq!(wake.kind(), FixedCommandKind::WakeMast);
        assert_eq!(wake.effect(), Effect::Observe);
        assert!(!wake.touches_radio());
        assert!(!wake.is_long_running());
        assert_eq!(wake.prior_state_query(), None);
        assert_eq!(
            line(&wake)?,
            words(
                "/system/bin/cmd activity broadcast --user 0 -a dev.nightjar.mast.action.MODEM_RESTARTED -n dev.nightjar.mast/dev.nightjar.mast.app.wiring.radioactions.ModemRestartWakeReceiver"
            )
        );
        // Only the Mast package: never the SMS app (`dev.nightjar.postmark`) or another one.
        assert!(MAST_WAKE_COMPONENT.starts_with("dev.nightjar.mast/dev.nightjar.mast."));
        Ok(())
    }

    #[test]
    fn setting_put_and_delete_lines() -> TestResult {
        let put = FixedCommand::SettingPut {
            namespace: SettingNamespace::Global,
            key: SettingKey::new("assisted_gps_enabled")?,
            value: Some(SettingValue::new("1")?),
        };
        assert_eq!(
            line(&put)?,
            words("/system/bin/cmd settings put global assisted_gps_enabled 1")
        );
        let delete = FixedCommand::SettingPut {
            namespace: SettingNamespace::Secure,
            key: SettingKey::new("upload.flag")?,
            value: None,
        };
        assert_eq!(
            line(&delete)?,
            words("/system/bin/cmd settings delete secure upload.flag")
        );
        assert_eq!(put.effect(), Effect::Mutating);
        assert!(!put.touches_radio());
        Ok(())
    }

    #[test]
    fn a_content_update_builds_typed_arguments_only() -> TestResult {
        use crate::fields::{ContentColumn, ContentUpdate, ContentUri};
        let update = ContentUpdate::new(
            ContentUri::new("content://com.example.provider/app_info")?,
            vec![
                (ContentColumn::new("optimize_value")?, 1),
                (ContentColumn::new("background_value")?, 2),
            ],
            ContentColumn::new("pkg_name")?,
            PackageName::new("com.example.app")?,
        )?;
        let command = FixedCommand::ContentUpdate { update };
        assert_eq!(
            line(&command)?,
            words(
                "/system/bin/content update --uri content://com.example.provider/app_info --bind optimize_value:i:1 --bind background_value:i:2 --where pkg_name='com.example.app'"
            )
        );
        assert_eq!(command.effect(), Effect::Mutating);
        assert!(!command.touches_radio());
        Ok(())
    }

    #[test]
    fn a_content_update_writes_a_negative_value_as_one_argument() -> TestResult {
        use crate::fields::{ContentColumn, ContentUpdate, ContentUri};
        let update = ContentUpdate::new(
            ContentUri::new("content://com.example.provider/app_info")?,
            vec![
                (ContentColumn::new("optimize_value")?, -1),
                (ContentColumn::new("background_value")?, i64::MIN),
            ],
            ContentColumn::new("pkg_name")?,
            PackageName::new("com.example.app")?,
        )?;
        let args = line(&FixedCommand::ContentUpdate { update })?;
        assert!(args.iter().any(|a| a == "optimize_value:i:-1"));
        assert!(
            args.iter()
                .any(|a| a == &format!("background_value:i:{}", i64::MIN))
        );
        Ok(())
    }

    #[test]
    fn content_fields_refuse_text_that_is_not_plain() {
        use crate::fields::{ContentColumn, ContentUpdate, ContentUri};
        for uri in [
            "",
            "content://",
            "file:///data",
            "content://a b",
            "content://a?x=1",
            "content://a/../b",
            "content://a';x",
            "content://-x",
        ] {
            assert_eq!(
                ContentUri::new(uri),
                Err(FieldError::InvalidContentUri),
                "{uri}"
            );
        }
        for column in ["", "Pkg", "1a", "a b", "a'b", "a;b", "a-b"] {
            assert_eq!(
                ContentColumn::new(column),
                Err(FieldError::InvalidContentColumn),
                "{column}"
            );
        }
        let uri = ContentUri::new("content://a.b/c").unwrap();
        let key = ContentColumn::new("pkg_name").unwrap();
        let package = PackageName::new("com.example.app").unwrap();
        assert_eq!(
            ContentUpdate::new(uri.clone(), Vec::new(), key.clone(), package.clone()),
            Err(FieldError::InvalidContentBindCount)
        );
        let many = (0..9)
            .map(|_| (ContentColumn::new("c").unwrap(), 1))
            .collect();
        assert_eq!(
            ContentUpdate::new(uri, many, key, package),
            Err(FieldError::InvalidContentBindCount)
        );
    }

    #[test]
    fn any_valid_package_can_be_disabled_for_a_carrier_privileged_app() -> TestResult {
        let policy = PackagePolicy::default();
        for name in [
            "com.example.carrierhub",
            "com.android.phone",
            "com.android.mms",
            "com.google.android.apps.messaging",
            "com.android.systemui",
            "dev.nightjar.postmark",
        ] {
            let package = PackageName::new(name)?;
            assert_eq!(
                check_disable_with(&policy, &package, DisableReason::CarrierPrivileged),
                Ok(()),
                "{name}"
            );
            let disable = FixedCommand::PackageEnable {
                package: package.clone(),
                action: PackageAction::Disable(DisableReason::CarrierPrivileged),
            };
            assert!(disable.argv().is_ok(), "{name}");
            let enable = FixedCommand::PackageEnable {
                package,
                action: PackageAction::Enable,
            };
            assert!(enable.argv().is_ok(), "{name}");
        }
        Ok(())
    }

    #[test]
    fn a_listed_log_uploader_may_be_disabled_and_an_unlisted_one_never() -> TestResult {
        let policy = PackagePolicy::new(vec!["com.oplus.statistics.rom".to_owned()]);
        let listed = PackageName::new("com.oplus.statistics.rom")?;
        assert_eq!(
            check_disable_with(&policy, &listed, DisableReason::LogUploader),
            Ok(())
        );
        // An unlisted package is refused for this reason, also with a policy.
        let other = PackageName::new("com.oplus.logkit")?;
        assert_eq!(
            check_disable_with(&policy, &other, DisableReason::LogUploader),
            Err(ExecError::PackageNotAllowed(DisableReason::LogUploader))
        );
        Ok(())
    }

    #[test]
    fn log_uploader_disable_is_refused_until_the_profile_lists_the_uploaders() -> TestResult {
        // No policy is set in these tests, so the default policy applies: no listed uploader.
        let uploader = PackageName::new("com.oplus.logkit")?;
        assert_eq!(
            check_disable(&uploader, DisableReason::LogUploader),
            Err(ExecError::PackageNotAllowed(DisableReason::LogUploader))
        );
        let command = FixedCommand::PackageEnable {
            package: uploader.clone(),
            action: PackageAction::Disable(DisableReason::LogUploader),
        };
        assert_eq!(
            command.argv(),
            Err(ExecError::PackageNotAllowed(DisableReason::LogUploader))
        );
        // Enabling is always allowed, so a revert can never be blocked.
        let enable = FixedCommand::PackageEnable {
            package: uploader,
            action: PackageAction::Enable,
        };
        assert!(enable.argv().is_ok());
        Ok(())
    }

    #[test]
    fn nightjar_prop_line_passes_an_empty_value_as_one_argument() -> TestResult {
        let set = FixedCommand::SetNightjarProp {
            key: NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?,
            value: NightjarPropValue::new("1")?,
        };
        assert_eq!(
            line(&set)?,
            words("/system/bin/setprop persist.nightjar.mast.hook.disabled 1")
        );
        let clear = FixedCommand::SetNightjarProp {
            key: NightjarPropKey::new("persist.nightjar.mast.hook.off")?,
            value: NightjarPropValue::new("")?,
        };
        let argv = clear.argv()?;
        assert_eq!(
            argv.args(),
            ["persist.nightjar.mast.hook.off".to_owned(), String::new()]
        );
        Ok(())
    }

    #[test]
    fn sepolicy_lines_per_provider() -> TestResult {
        let ruleset = SepolicyRulesetId::new("diag_guard")?;
        let cases = [
            (
                RootProvider::Magisk,
                "/system/bin/magiskpolicy --live --apply /data/adb/modules/nightjar_mast/sepolicy/diag_guard.rule",
            ),
            (
                RootProvider::APatch,
                "/data/adb/ap/bin/magiskpolicy --live --apply /data/adb/modules/nightjar_mast/sepolicy/diag_guard.rule",
            ),
            (
                RootProvider::KernelSu,
                "/data/adb/ksud sepolicy apply /data/adb/modules/nightjar_mast/sepolicy/diag_guard.rule",
            ),
        ];
        for (provider, expected) in cases {
            let command = FixedCommand::SepolicyLive {
                provider,
                ruleset: ruleset.clone(),
            };
            assert_eq!(line(&command)?, words(expected));
        }
        Ok(())
    }

    #[test]
    fn module_lines_per_provider() -> TestResult {
        let zip = StagedZip::new("nightjar-mast.zip")?;
        let installs = [
            (
                RootProvider::Magisk,
                "/system/bin/magisk --install-module /data/adb/nightjar-mast/staging/nightjar-mast.zip",
            ),
            (
                RootProvider::KernelSu,
                "/data/adb/ksud module install /data/adb/nightjar-mast/staging/nightjar-mast.zip",
            ),
            (
                RootProvider::APatch,
                "/data/adb/apd module install /data/adb/nightjar-mast/staging/nightjar-mast.zip",
            ),
        ];
        for (provider, expected) in installs {
            let command = FixedCommand::ModuleInstall {
                provider,
                zip: zip.clone(),
            };
            assert_eq!(line(&command)?, words(expected));
        }
        let removes = [
            (
                RootProvider::Magisk,
                "/system/bin/touch /data/adb/modules/nightjar_mast/remove",
            ),
            (
                RootProvider::KernelSu,
                "/data/adb/ksud module uninstall nightjar_mast",
            ),
            (
                RootProvider::APatch,
                "/data/adb/apd module uninstall nightjar_mast",
            ),
        ];
        for (provider, expected) in removes {
            assert_eq!(
                line(&FixedCommand::ModuleRemove { provider })?,
                words(expected)
            );
        }
        Ok(())
    }

    #[test]
    fn effects_split_read_only_observe_and_mutating() -> TestResult {
        let chain = NjChain::new("njmast_out")?;
        let iptables = |op| FixedCommand::Iptables {
            family: IpFamily::V4,
            chain: chain.clone(),
            op,
        };
        let get = FixedCommand::GetAllowedNetworkTypes { sub: slot0()? };
        assert_eq!(get.effect(), Effect::ReadOnly);
        assert_eq!(iptables(IptablesOp::List).effect(), Effect::ReadOnly);
        assert_eq!(
            iptables(IptablesOp::CheckAttached).effect(),
            Effect::ReadOnly
        );
        for op in [
            IptablesOp::Create,
            IptablesOp::Flush,
            IptablesOp::Delete,
            IptablesOp::AttachToOemOut,
            IptablesOp::DetachFromOemOut,
            IptablesOp::AppendNflog { group: 1 },
            IptablesOp::AppendRejectUid {
                uid: AppUid::new(10_001)?,
            },
        ] {
            assert_eq!(iptables(op).effect(), Effect::Mutating, "{op:?}");
        }
        let stop = FixedCommand::DiagMdlog {
            action: MdlogAction::Stop,
        };
        assert_eq!(stop.effect(), Effect::Observe);
        assert!(!stop.is_long_running());
        let start = FixedCommand::DiagMdlog {
            action: MdlogAction::Start {
                file_size_mb: MdlogFileSizeMb::DEFAULT,
            },
        };
        assert_eq!(start.effect(), Effect::Observe);
        assert!(start.is_long_running());
        Ok(())
    }

    #[test]
    fn allowed_network_types_is_radio_with_a_prior_state_query() -> TestResult {
        let command = FixedCommand::AllowedNetworkTypes {
            sub: SimSlot::new(1)?,
            bitmask: NetworkTypeBitmask::new(0b1000_0000_0000_0011)?,
        };
        assert_eq!(command.effect(), Effect::Mutating);
        assert!(command.touches_radio());
        assert_eq!(
            command.prior_state_query(),
            Some(FixedCommand::GetAllowedNetworkTypes {
                sub: SimSlot::new(1)?
            })
        );
        let airplane = FixedCommand::AirplaneMode { on: true };
        assert!(airplane.touches_radio());
        assert_eq!(airplane.prior_state_query(), None);
        let prop = FixedCommand::SetNightjarProp {
            key: NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?,
            value: NightjarPropValue::new("1")?,
        };
        assert!(!prop.touches_radio());
        Ok(())
    }

    #[test]
    fn module_commands_get_the_long_timeout_and_all_others_the_short_one() -> TestResult {
        let zip = StagedZip::new("nightjar-mast.zip")?;
        for provider in [
            RootProvider::Magisk,
            RootProvider::KernelSu,
            RootProvider::APatch,
        ] {
            let install = FixedCommand::ModuleInstall {
                provider,
                zip: zip.clone(),
            };
            assert_eq!(install.timeout(), Duration::from_secs(60));
            assert_eq!(
                FixedCommand::ModuleRemove { provider }.timeout(),
                Duration::from_secs(60)
            );
        }
        let short = [
            FixedCommand::GetAllowedNetworkTypes { sub: slot0()? },
            FixedCommand::AirplaneMode { on: true },
            FixedCommand::DiagMdlog {
                action: MdlogAction::Stop,
            },
            FixedCommand::SepolicyLive {
                provider: RootProvider::Magisk,
                ruleset: SepolicyRulesetId::new("diag_guard")?,
            },
        ];
        for command in short {
            assert_eq!(command.timeout(), Duration::from_secs(10), "{command:?}");
        }
        Ok(())
    }

    #[test]
    fn kind_names_are_distinct_and_display_matches() {
        let mut names: Vec<&str> = FixedCommandKind::ALL
            .iter()
            .map(|kind| kind.name())
            .collect();
        for kind in FixedCommandKind::ALL {
            assert_eq!(kind.to_string(), kind.name());
        }
        names.sort_unstable();
        names.dedup();
        assert_eq!(names.len(), FixedCommandKind::ALL.len());
    }

    fn allow_https(addr: crate::fields::IpAddress) -> Result<FirewallRule, FieldError> {
        use crate::fields::{DestNet, DestPort};
        FirewallRule::new(
            Some(AppUid::new(10_123)?),
            RuleProto::Tcp,
            Some(DestNet::host(addr)),
            Some(DestPort::new(443)?),
            RuleAction::Accept,
        )
    }

    fn rule_command(family: IpFamily, op: IptablesOp) -> Result<FixedCommand, FieldError> {
        Ok(FixedCommand::Iptables {
            family,
            chain: NjChain::new("njmast_app_allow")?,
            op,
        })
    }

    #[test]
    fn typed_rules_build_fixed_argv_in_a_fixed_order() -> TestResult {
        use crate::fields::IpAddress;
        let rule = allow_https(IpAddress::V4([192, 0, 2, 7]))?;
        let tail = "-p tcp --dport 443 -d 192.0.2.7/32 -m owner --uid-owner 10123 -j ACCEPT";
        let cases = [
            (IptablesOp::AppendRule { rule }, "-A"),
            (IptablesOp::InsertRule { rule }, "-I"),
            (IptablesOp::DeleteRule { rule }, "-D"),
            (IptablesOp::CheckRule { rule }, "-C"),
        ];
        for (op, verb) in cases {
            let command = rule_command(IpFamily::V4, op)?;
            let expected = format!("/system/bin/iptables -w {verb} njmast_app_allow {tail}");
            assert_eq!(line(&command)?, words(&expected));
        }

        let v6 = allow_https(IpAddress::v6_from_octets([
            0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x09,
        ]))?;
        let command = rule_command(IpFamily::V6, IptablesOp::AppendRule { rule: v6 })?;
        assert_eq!(
            line(&command)?,
            words(concat!(
                "/system/bin/ip6tables -w -A njmast_app_allow -p tcp --dport 443",
                " -d 2001:db8:0:0:0:0:0:9/128 -m owner --uid-owner 10123 -j ACCEPT",
            ))
        );
        Ok(())
    }

    #[test]
    fn rules_without_optional_fields_and_every_action() -> TestResult {
        let actions = [
            (RuleAction::Accept, "ACCEPT"),
            (RuleAction::Reject, "REJECT"),
            (RuleAction::Drop, "DROP"),
            (RuleAction::Return, "RETURN"),
            (RuleAction::Nflog { group: 41 }, "NFLOG --nflog-group 41"),
        ];
        for (action, target) in actions {
            let rule = FirewallRule::new(None, RuleProto::Any, None, None, action)?;
            // A rule with no address fits both families.
            for (family, program) in [
                (IpFamily::V4, "/system/bin/iptables"),
                (IpFamily::V6, "/system/bin/ip6tables"),
            ] {
                let command = rule_command(family, IptablesOp::AppendRule { rule })?;
                let expected = format!("{program} -w -A njmast_app_allow -j {target}");
                assert_eq!(line(&command)?, words(&expected));
            }
        }
        let udp = FirewallRule::new(
            None,
            RuleProto::Udp,
            None,
            Some(crate::fields::DestPort::new(53)?),
            RuleAction::Reject,
        )?;
        let command = rule_command(IpFamily::V4, IptablesOp::DeleteRule { rule: udp })?;
        assert_eq!(
            line(&command)?,
            words("/system/bin/iptables -w -D njmast_app_allow -p udp --dport 53 -j REJECT")
        );
        Ok(())
    }

    #[test]
    fn a_rule_address_of_the_other_family_is_refused() -> TestResult {
        use crate::fields::IpAddress;
        let v4 = allow_https(IpAddress::V4([198, 51, 100, 1]))?;
        let v6 = allow_https(IpAddress::V6([0x2001, 0xdb8, 0, 0, 0, 0, 0, 1]))?;
        for (family, rule) in [(IpFamily::V6, v4), (IpFamily::V4, v6)] {
            for op in [
                IptablesOp::AppendRule { rule },
                IptablesOp::DeleteRule { rule },
                IptablesOp::CheckRule { rule },
            ] {
                assert_eq!(
                    rule_command(family, op)?.argv(),
                    Err(ExecError::Field(FieldError::AddressFamilyMismatch))
                );
            }
        }
        Ok(())
    }

    #[test]
    fn only_the_rule_check_is_read_only() -> TestResult {
        use crate::fields::IpAddress;
        let rule = allow_https(IpAddress::V4([192, 0, 2, 1]))?;
        let check = rule_command(IpFamily::V4, IptablesOp::CheckRule { rule })?;
        assert_eq!(check.effect(), Effect::ReadOnly);
        for op in [
            IptablesOp::AppendRule { rule },
            IptablesOp::DeleteRule { rule },
        ] {
            let command = rule_command(IpFamily::V4, op)?;
            assert_eq!(command.effect(), Effect::Mutating);
            assert_eq!(command.timeout(), COMMAND_TIMEOUT);
        }
        Ok(())
    }
}
