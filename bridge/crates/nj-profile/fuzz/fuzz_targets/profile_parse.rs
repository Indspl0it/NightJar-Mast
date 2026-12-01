//! Fuzzes the profile parser and the research-import check with arbitrary bytes. Neither may
//! panic, and a profile that is not fully valid must never enable writes.

#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_profile::Origin;
use nj_profile::parse::parse_verified;
use nj_profile::research::check_research_import;

fuzz_target!(|data: &[u8]| {
    let active = parse_verified(data);
    if active.origin != Origin::Signed && active.writes_enabled() {
        panic!("a profile that failed parsing enabled writes");
    }
    if active.problems.len() > nj_profile::model::MAX_PROBLEMS {
        panic!("the problem list grew past its limit");
    }
    if let Ok(imported) = check_research_import(data, true) {
        if imported.writes_enabled()
            || !imported.profile.nv_allowlist.is_empty()
            || !imported.profile.backup_partitions.is_empty()
        {
            panic!("a research import passed with writes or partitions");
        }
    }
});
