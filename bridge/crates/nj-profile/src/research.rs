//! The radio-safety check for a profile that the user imported in research mode.
//!
//! The bridge has no unsigned entry point: `Configure` always needs a valid data-key signature,
//! so an imported profile cannot reach it today. This pure check is the rule that any future path
//! for an imported profile must pass. An imported profile can never allow modem setting writes
//! or name backup partitions, and it never enables writes.

use crate::model::{ActiveProfile, Origin};
use crate::parse::parse_verified;

/// Why an imported profile is refused.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ResearchRefusal {
    /// Research mode is off.
    ResearchModeOff,
    /// The profile misses a required field or has a bad value.
    NotValid,
    /// The `nv_allowlist` list is not empty. Only signed profiles can allow modem setting
    /// writes.
    NvAllowlistNotEmpty,
    /// The `backup_partitions` list is not empty. Only signed profiles can name backup
    /// partitions.
    BackupPartitionsNotEmpty,
}

/// Checks an imported profile. On success the result has [`Origin::ResearchImport`], so
/// [`ActiveProfile::writes_enabled`] is false. On failure the list holds every reason and is
/// never empty.
pub fn check_research_import(
    bytes: &[u8],
    research_mode: bool,
) -> Result<ActiveProfile, Vec<ResearchRefusal>> {
    if !research_mode {
        return Err(vec![ResearchRefusal::ResearchModeOff]);
    }
    // The parser treats its input as untrusted, so it is safe for unsigned bytes too.
    let parsed = parse_verified(bytes);
    if parsed.origin != Origin::Signed {
        return Err(vec![ResearchRefusal::NotValid]);
    }
    let mut refusals = Vec::new();
    if !parsed.profile.nv_allowlist.is_empty() {
        refusals.push(ResearchRefusal::NvAllowlistNotEmpty);
    }
    if !parsed.profile.backup_partitions.is_empty() {
        refusals.push(ResearchRefusal::BackupPartitionsNotEmpty);
    }
    if !refusals.is_empty() {
        return Err(refusals);
    }
    Ok(ActiveProfile {
        origin: Origin::ResearchImport,
        ..parsed
    })
}
