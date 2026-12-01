//! Fuzzes the typed field parsers and the allowed network types output parser.
//!
//! These parsers take text that comes from the IPC socket or from command
//! output. No input may panic, and every accepted value must keep the field
//! rules: a value that a field accepts never holds a character outside its
//! strict set, so it can never change the meaning of a command line.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_exec::fields::{
    MAX_CHAIN_NAME_LEN, MAX_PACKAGE_NAME_LEN, MAX_PROP_KEY_LEN, MAX_PROP_VALUE_LEN,
    MAX_RULESET_ID_LEN, MAX_ZIP_NAME_LEN, NETWORK_TYPE_BITMASK_MAX, NIGHTJAR_PROP_PREFIX,
    NJ_CHAIN_PREFIX, STAGING_DIR,
};
use nj_exec::{
    CapturedOutput, CommandOutput, ExitState, FixedCommandKind, NetworkTypeBitmask,
    NightjarPropKey, NightjarPropValue, NjChain, PackageName, SepolicyRulesetId, StagedZip,
    parse_allowed_network_types,
};

fn no_space_or_control(text: &str) -> bool {
    text.bytes().all(|byte| byte.is_ascii_graphic())
}

fuzz_target!(|data: &[u8]| {
    // Command output parser: any bytes as the stdout of a clean, successful run.
    let run = CommandOutput {
        kind: FixedCommandKind::GetAllowedNetworkTypes,
        exit: ExitState::Code(0),
        timed_out: false,
        output: CapturedOutput {
            stdout: data.to_vec(),
            stderr: Vec::new(),
            stdout_dropped: 0,
            stderr_dropped: 0,
            complete: true,
        },
        elapsed: std::time::Duration::ZERO,
    };
    if let Some(mask) = parse_allowed_network_types(&run) {
        assert!(mask.bits() != 0);
        assert!(mask.bits() <= NETWORK_TYPE_BITMASK_MAX);
    }

    let Ok(text) = std::str::from_utf8(data) else {
        return;
    };

    if let Ok(mask) = NetworkTypeBitmask::from_binary_str(text) {
        assert!(mask.bits() != 0 && mask.bits() <= NETWORK_TYPE_BITMASK_MAX);
        let again = NetworkTypeBitmask::from_binary_str(&mask.to_binary_string());
        assert_eq!(again, Ok(mask));
    }

    if let Ok(chain) = NjChain::new(text) {
        assert!(chain.as_str().starts_with(NJ_CHAIN_PREFIX));
        assert!(chain.as_str().len() <= MAX_CHAIN_NAME_LEN);
        assert!(no_space_or_control(chain.as_str()));
    }

    if let Ok(package) = PackageName::new(text) {
        assert!(package.as_str().len() <= MAX_PACKAGE_NAME_LEN);
        assert!(!package.as_str().starts_with('-'));
        assert!(no_space_or_control(package.as_str()));
    }

    if let Ok(key) = NightjarPropKey::new(text) {
        assert!(key.as_str().starts_with(NIGHTJAR_PROP_PREFIX));
        assert!(key.as_str().len() <= MAX_PROP_KEY_LEN);
        assert!(no_space_or_control(key.as_str()));
    }

    if let Ok(value) = NightjarPropValue::new(text) {
        assert!(value.as_str().len() <= MAX_PROP_VALUE_LEN);
        assert!(!value.as_str().starts_with('-'));
        assert!(value.as_str().is_empty() || no_space_or_control(value.as_str()));
    }

    if let Ok(id) = SepolicyRulesetId::new(text) {
        assert!(id.as_str().len() <= MAX_RULESET_ID_LEN);
        assert!(!id.as_str().contains('/') && !id.as_str().contains('.'));
    }

    if let Ok(zip) = StagedZip::new(text) {
        assert!(zip.file_name().len() <= MAX_ZIP_NAME_LEN);
        assert!(!zip.file_name().contains('/'));
        assert!(!zip.file_name().contains(".."));
        assert_eq!(zip.path(), format!("{STAGING_DIR}/{}", zip.file_name()));
    }
});
