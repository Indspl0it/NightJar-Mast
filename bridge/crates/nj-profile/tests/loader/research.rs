//! The research-mode import rule: no modem setting writes, no backup partitions, writes never
//! enabled.

use nj_profile::Origin;
use nj_profile::research::{ResearchRefusal, check_research_import};
use serde_json::json;

use crate::support::{TestResult, bytes, profile_json, remove, set};

fn import_safe_profile() -> serde_json::Value {
    let mut value = profile_json();
    let _ = set(&mut value, "/nv_allowlist", json!([]));
    let _ = set(&mut value, "/backup_partitions", json!([]));
    value
}

#[test]
fn import_with_empty_lists_is_accepted_with_writes_disabled() -> TestResult {
    let active = check_research_import(&bytes(&import_safe_profile())?, true)
        .map_err(|r| format!("{r:?}"))?;
    assert_eq!(active.origin, Origin::ResearchImport);
    assert!(!active.writes_enabled());
    Ok(())
}

#[test]
fn import_is_refused_when_research_mode_is_off() -> TestResult {
    let result = check_research_import(&bytes(&import_safe_profile())?, false);
    assert_eq!(result, Err(vec![ResearchRefusal::ResearchModeOff]));
    Ok(())
}

#[test]
fn import_with_nv_allowlist_is_refused() -> TestResult {
    let mut value = profile_json();
    assert!(set(&mut value, "/backup_partitions", json!([])));
    let result = check_research_import(&bytes(&value)?, true);
    assert_eq!(result, Err(vec![ResearchRefusal::NvAllowlistNotEmpty]));
    Ok(())
}

#[test]
fn import_with_backup_partitions_is_refused() -> TestResult {
    let mut value = profile_json();
    assert!(set(&mut value, "/nv_allowlist", json!([])));
    let result = check_research_import(&bytes(&value)?, true);
    assert_eq!(result, Err(vec![ResearchRefusal::BackupPartitionsNotEmpty]));
    Ok(())
}

#[test]
fn import_with_both_lists_reports_both_reasons() -> TestResult {
    let result = check_research_import(&bytes(&profile_json())?, true);
    assert_eq!(
        result,
        Err(vec![
            ResearchRefusal::NvAllowlistNotEmpty,
            ResearchRefusal::BackupPartitionsNotEmpty
        ])
    );
    Ok(())
}

#[test]
fn invalid_import_is_refused() -> TestResult {
    let mut value = import_safe_profile();
    assert!(remove(&mut value, "/qdb"));
    let result = check_research_import(&bytes(&value)?, true);
    assert_eq!(result, Err(vec![ResearchRefusal::NotValid]));
    assert_eq!(
        check_research_import(b"not json", true),
        Err(vec![ResearchRefusal::NotValid])
    );
    Ok(())
}
