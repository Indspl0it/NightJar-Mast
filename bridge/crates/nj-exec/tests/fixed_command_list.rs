//! The fixed command list is closed and reviewed. A new variant breaks the
//! exhaustive match below, so adding one is a code change with review.

use nj_exec::{
    ContentColumn, ContentUpdate, ContentUri, DisableReason, Effect, FieldError, FixedCommand,
    FixedCommandKind, IpFamily, IptablesOp, MdlogAction, MdlogFileSizeMb, NetworkTypeBitmask,
    NightjarPropKey, NightjarPropValue, NjChain, PackageAction, PackageName, RootBinderMessage,
    RootProvider, SepolicyRulesetId, SettingKey, SettingNamespace, SettingValue, SimSlot,
    StagedZip,
};

type TestResult = Result<(), Box<dyn std::error::Error>>;

fn sample(kind: FixedCommandKind) -> Result<FixedCommand, FieldError> {
    let command = match kind {
        FixedCommandKind::AllowedNetworkTypes => FixedCommand::AllowedNetworkTypes {
            sub: SimSlot::new(0)?,
            bitmask: NetworkTypeBitmask::from_binary_str("1000000000000011")?,
        },
        FixedCommandKind::GetAllowedNetworkTypes => FixedCommand::GetAllowedNetworkTypes {
            sub: SimSlot::new(0)?,
        },
        FixedCommandKind::AirplaneMode => FixedCommand::AirplaneMode { on: true },
        FixedCommandKind::DiagMdlog => FixedCommand::DiagMdlog {
            action: MdlogAction::Start {
                file_size_mb: MdlogFileSizeMb::DEFAULT,
            },
        },
        FixedCommandKind::Iptables => FixedCommand::Iptables {
            family: IpFamily::V4,
            chain: NjChain::new("njmast_out")?,
            op: IptablesOp::Create,
        },
        FixedCommandKind::PackageEnable => FixedCommand::PackageEnable {
            package: PackageName::new("com.example.carrier")?,
            action: PackageAction::Disable(DisableReason::CarrierPrivileged),
        },
        FixedCommandKind::SetNightjarProp => FixedCommand::SetNightjarProp {
            key: NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?,
            value: NightjarPropValue::new("1")?,
        },
        FixedCommandKind::SepolicyLive => FixedCommand::SepolicyLive {
            provider: RootProvider::Magisk,
            ruleset: SepolicyRulesetId::new("diag_guard")?,
        },
        FixedCommandKind::ModuleInstall => FixedCommand::ModuleInstall {
            provider: RootProvider::KernelSu,
            zip: StagedZip::new("nightjar-mast.zip")?,
        },
        FixedCommandKind::ModuleRemove => FixedCommand::ModuleRemove {
            provider: RootProvider::APatch,
        },
        FixedCommandKind::RootBinderRevert => FixedCommand::RootBinderRevert {
            message: RootBinderMessage::new(&[0x08, 0x01])?,
        },
        FixedCommandKind::SettingPut => FixedCommand::SettingPut {
            namespace: SettingNamespace::Global,
            key: SettingKey::new("assisted_gps_enabled")?,
            value: Some(SettingValue::new("1")?),
        },
        FixedCommandKind::ContentUpdate => FixedCommand::ContentUpdate {
            update: ContentUpdate::new(
                ContentUri::new("content://com.example.provider/app_info")?,
                vec![(ContentColumn::new("optimize_value")?, 1)],
                ContentColumn::new("pkg_name")?,
                PackageName::new("com.example.app")?,
            )?,
        },
        FixedCommandKind::ListProps => FixedCommand::ListProps,
        FixedCommandKind::GetSetting => FixedCommand::GetSetting {
            namespace: SettingNamespace::Global,
            key: SettingKey::new("airplane_mode_on")?,
        },
        FixedCommandKind::ListPackages => FixedCommand::ListPackages {
            disabled_only: true,
        },
        FixedCommandKind::WakeMast => FixedCommand::WakeMast,
    };
    Ok(command)
}

#[test]
fn the_fixed_command_list_is_exactly_the_reviewed_set() {
    let names: Vec<&str> = FixedCommandKind::ALL
        .iter()
        .map(|kind| kind.name())
        .collect();
    assert_eq!(
        names,
        [
            "AllowedNetworkTypes",
            "GetAllowedNetworkTypes",
            "AirplaneMode",
            "DiagMdlog",
            "Iptables",
            "PackageEnable",
            "SetNightjarProp",
            "SepolicyLive",
            "ModuleInstall",
            "ModuleRemove",
            "RootBinderRevert",
            "SettingPut",
            "ContentUpdate",
            "ListProps",
            "GetSetting",
            "ListPackages",
            "WakeMast",
        ]
    );
}

#[test]
fn every_listed_kind_is_a_command_variant() -> TestResult {
    for kind in FixedCommandKind::ALL {
        assert_eq!(sample(kind)?.kind(), kind);
    }
    Ok(())
}

#[test]
fn only_reads_and_the_logger_are_not_state_changes() -> TestResult {
    for kind in FixedCommandKind::ALL {
        let expected = match kind {
            FixedCommandKind::GetAllowedNetworkTypes
            | FixedCommandKind::ListProps
            | FixedCommandKind::GetSetting
            | FixedCommandKind::ListPackages => Effect::ReadOnly,
            FixedCommandKind::DiagMdlog | FixedCommandKind::WakeMast => Effect::Observe,
            FixedCommandKind::AllowedNetworkTypes
            | FixedCommandKind::AirplaneMode
            | FixedCommandKind::Iptables
            | FixedCommandKind::PackageEnable
            | FixedCommandKind::SetNightjarProp
            | FixedCommandKind::SepolicyLive
            | FixedCommandKind::ModuleInstall
            | FixedCommandKind::ModuleRemove
            | FixedCommandKind::RootBinderRevert
            | FixedCommandKind::SettingPut
            | FixedCommandKind::ContentUpdate => Effect::Mutating,
        };
        assert_eq!(sample(kind)?.effect(), expected, "{kind}");
    }
    Ok(())
}

#[test]
fn caller_text_cannot_become_a_command() {
    assert_eq!(
        PackageName::new("com.example; reboot"),
        Err(FieldError::InvalidPackageName)
    );
    assert_eq!(
        PackageName::new("--user"),
        Err(FieldError::InvalidPackageName)
    );
    assert_eq!(
        NightjarPropKey::new("persist.sys.timezone"),
        Err(FieldError::InvalidPropKey)
    );
    assert_eq!(
        NightjarPropKey::new("ro.debuggable"),
        Err(FieldError::InvalidPropKey)
    );
    assert_eq!(
        NightjarPropValue::new("1 && reboot"),
        Err(FieldError::InvalidPropValue)
    );
    assert_eq!(NjChain::new("OUTPUT"), Err(FieldError::InvalidChainName));
    assert_eq!(NjChain::new("oem_out"), Err(FieldError::InvalidChainName));
    assert_eq!(
        StagedZip::new("../../system/x.zip"),
        Err(FieldError::InvalidZipName)
    );
    assert_eq!(
        SepolicyRulesetId::new("../x"),
        Err(FieldError::InvalidRulesetId)
    );
    assert_eq!(SimSlot::new(9), Err(FieldError::SimSlotOutOfRange(9)));
    assert_eq!(
        NetworkTypeBitmask::new(0),
        Err(FieldError::EmptyNetworkTypeBitmask)
    );
}

#[test]
fn a_root_binder_revert_runs_the_fixed_helper_class_with_a_hex_request() -> TestResult {
    assert_eq!(
        RootBinderMessage::new(&[]),
        Err(FieldError::InvalidRootBinderMessage)
    );
    assert_eq!(
        RootBinderMessage::new(&[0u8; 257]),
        Err(FieldError::InvalidRootBinderMessage)
    );
    let message = RootBinderMessage::new(&[0x08, 0xAB, 0x00])?;
    assert_eq!(message.hex(), "08ab00");
    Ok(())
}
