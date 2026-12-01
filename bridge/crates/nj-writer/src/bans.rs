//! The compiled-in ban: the IMEI.
//!
//! This is the one write ban of the bridge. It has no research-mode override, and neither a
//! profile nor an IPC message can change it. No write may change the IMEI NV item (item 550), in
//! any spelling of its path.
//!
//! Paths are compared by their parts, after a canonical check. A path that is not canonical (not
//! absolute, an empty part, a `.` or `..` part, a trailing `/`, or a NUL byte) is banned too, so a
//! different spelling of the IMEI path cannot get past the check.
//!
//! A QMI message is checked by its service and message ID ([`check_qmi`]). A carrier configuration
//! image that a research write loads is checked by [`check_image_item`].
//!
//! The DIAG path has its own check of the same item: see `nj_diag::allow`.

use nj_qmi::QmiService;
use nj_qmi::catalog::is_known_mutating;

/// Why a target is banned.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ban {
    /// The path is not canonical, so it cannot be compared safely against the IMEI path.
    NonCanonicalPath,
    /// The IMEI NV item, in any spelling of its number.
    ImeiNv,
    /// A QMI message that can write the IMEI.
    ImeiQmi,
}

impl Ban {
    /// A short, fixed name for logs.
    pub const fn name(self) -> &'static str {
        match self {
            Self::NonCanonicalPath => "non_canonical_path",
            Self::ImeiNv => "imei_nv",
            Self::ImeiQmi => "imei_qmi",
        }
    }
}

/// The QMI messages that write the IMEI, as `(service number, message ID)`. The standard QMI
/// catalogue has no such message, so the list is empty. A vendor message that writes the IMEI
/// goes here when it is known. [`check_qmi`] also refuses every message that this list cannot
/// name (see there).
pub const IMEI_QMI: &[(u32, u32)] = &[];

/// The ban for a QMI message, or `None` when no ban matches.
///
/// A message on [`IMEI_QMI`] is banned. A device management (DMS) message that is not a known
/// mutating message ([`nj_qmi::KNOWN_MUTATING`]) is banned too: DMS is the service that holds the
/// device identity, a vendor can add a message there that the bridge cannot classify, and an
/// unknown DMS message must never read as allowed. Every other message passes this check and
/// meets the allow tables of the gate.
pub fn check_qmi(service: u32, msg_id: u32) -> Option<Ban> {
    if IMEI_QMI
        .iter()
        .any(|(banned_service, banned_id)| *banned_service == service && *banned_id == msg_id)
    {
        return Some(Ban::ImeiQmi);
    }
    if service != QmiService::Dms.id() {
        return None;
    }
    let known = QmiService::from_id(service)
        .zip(u16::try_from(msg_id).ok())
        .is_some_and(|(known_service, id)| is_known_mutating(known_service, id));
    (!known).then_some(Ban::ImeiQmi)
}

/// The ban for one item of a carrier configuration image (MCFG), or `None`.
///
/// An NV item number 550 is the IMEI. A modem file item is checked like an EFS path
/// ([`check_path`]), so the IMEI item in the `/nv/num` or `/nvm` folders is banned in any spelling.
pub fn check_image_item(item: &nj_mcfg::ItemKind) -> Option<Ban> {
    match item {
        nj_mcfg::ItemKind::NvItem(number) => {
            (u32::from(*number) == IMEI_NV_ITEM).then_some(Ban::ImeiNv)
        }
        nj_mcfg::ItemKind::File(path) => check_path(path),
    }
}

/// The folders of numbered NV items: the legacy `/nv/num` folder and the `/nvm` tree with its
/// `num` folder and its per-subscription `context<N>` folders.
pub const NUMBERED_NV_ROOTS: &[&str] = &["/nv/num", "/nvm"];

/// The number of the IMEI NV item (`NV_UE_IMEI_I`).
pub const IMEI_NV_ITEM: u32 = 550;

/// The longest decimal item number that [`check_path`] reads. A longer digit run is not the IMEI
/// item.
const MAX_ITEM_DIGITS: usize = 9;

/// The ban for a file path, or `None` when no ban matches.
pub fn check_path(path: &str) -> Option<Ban> {
    let Some(parts) = canonical_parts(path) else {
        return Some(Ban::NonCanonicalPath);
    };
    check_numbered_nv(&parts)
}

/// The parts of a canonical absolute path, or `None` when the path is not canonical.
pub fn canonical_parts(path: &str) -> Option<Vec<&str>> {
    if path.contains('\0') {
        return None;
    }
    let rest = path.strip_prefix('/')?;
    let parts: Vec<&str> = rest.split('/').collect();
    let canonical = parts
        .iter()
        .all(|part| !part.is_empty() && *part != "." && *part != "..");
    canonical.then_some(parts)
}

/// The IMEI ban for a path in a numbered NV folder ([`NUMBERED_NV_ROOTS`]): a part below the
/// folder that names the IMEI item.
fn check_numbered_nv(parts: &[&str]) -> Option<Ban> {
    let root_len = NUMBERED_NV_ROOTS
        .iter()
        .find(|root| has_prefix(parts, root))
        .map(|root| root.split('/').filter(|p| !p.is_empty()).count())?;
    let below = parts.get(root_len..).unwrap_or_default();
    below
        .iter()
        .any(|part| item_number(part) == Some(IMEI_NV_ITEM))
        .then_some(Ban::ImeiNv)
}

/// The item number of an NV path part: the decimal digits before an optional `_` suffix, for
/// example 550 for `550`, `0550` and `550_1`. `None` when the part does not start with 1 to
/// [`MAX_ITEM_DIGITS`] digits followed by the end or a `_`.
fn item_number(part: &str) -> Option<u32> {
    let stem = part.split_once('_').map_or(part, |(stem, _)| stem);
    if stem.is_empty() || !stem.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    // Leading zeros do not change the number. Strip them so a long run of zeros still reads.
    let digits = stem.trim_start_matches('0');
    if digits.len() > MAX_ITEM_DIGITS {
        return None;
    }
    if digits.is_empty() {
        return Some(0);
    }
    digits.parse().ok()
}

/// True when `parts` start with every part of `prefix`.
fn has_prefix(parts: &[&str], prefix: &str) -> bool {
    let Some(prefix_parts) = prefix.strip_prefix('/').map(|p| p.split('/')) else {
        return false;
    };
    let mut parts = parts.iter();
    for expected in prefix_parts {
        match parts.next() {
            Some(part) if *part == expected => {}
            _ => return false,
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prefix_matches_whole_parts_only() {
        let parts = ["nv", "num", "5500"];
        assert!(!has_prefix(&parts, "/nv/num/550"));
        assert!(has_prefix(&["nv", "num", "550"], "/nv/num/550"));
        assert!(has_prefix(&["nv", "num", "550", "x"], "/nv/num/550"));
        assert!(!has_prefix(&["dd"], "/d"));
    }

    #[test]
    fn item_number_reads_every_spelling_of_a_number() {
        assert_eq!(item_number("550"), Some(550));
        assert_eq!(item_number("0550"), Some(550));
        assert_eq!(item_number("550_1"), Some(550));
        assert_eq!(item_number("550_"), Some(550));
        assert_eq!(item_number("0"), Some(0));
        assert_eq!(item_number("000"), Some(0));
        assert_eq!(item_number("0_2"), Some(0));
        assert_eq!(item_number("00000000000000000001943"), Some(1943));
        assert_eq!(item_number("1234567890"), None);
        assert_eq!(item_number("550a"), None);
        assert_eq!(item_number("_550"), None);
        assert_eq!(item_number("context1"), None);
        assert_eq!(item_number(""), None);
    }

    #[test]
    fn canonical_parts_refuses_every_odd_spelling() {
        for path in ["", "/", "x/y", "/a//b", "/a/./b", "/a/../b", "/a/", "/a\0"] {
            assert_eq!(canonical_parts(path), None, "{path:?}");
        }
        assert_eq!(canonical_parts("/a/b"), Some(vec!["a", "b"]));
    }

    #[test]
    fn only_the_imei_item_is_banned() {
        for path in [
            "/nv/num/550",
            "/nv/num/00550",
            "/nvm/num/550",
            "/nvm/context1/550_1",
        ] {
            assert_eq!(check_path(path), Some(Ban::ImeiNv), "{path:?}");
        }
        for path in [
            "/nv/num/5153",
            "/nv/num/1943",
            "/nv/num/1234",
            "/nv/num/5500",
            "/nv/item_files/rfnv/00020000",
            "/nv/item_files/mcfg/mcfg_sw.mbn",
            "/mcfg/sw/generic",
            "/sys/class/remoteproc/remoteproc0/coredump",
            "/sys/kernel/debug/remoteproc/remoteproc0/crash",
            "/nv/numx/550",
            "/nvmx/550",
        ] {
            assert_eq!(check_path(path), None, "{path:?}");
        }
    }

    #[test]
    fn the_qmi_ban_covers_the_imei_list_and_unknown_device_management_messages() {
        let dms = QmiService::Dms.id();
        // Known mutating DMS messages and every other service pass this check.
        assert_eq!(check_qmi(dms, 0x002E), None);
        assert_eq!(check_qmi(QmiService::Nas.id(), 0x0033), None);
        assert_eq!(check_qmi(QmiService::Nas.id(), 0x7777), None);
        assert_eq!(check_qmi(QmiService::Uim.id(), 0x0022), None);
        // A DMS message that is not a known mutating message is banned, also one that does not
        // fit 16 bits.
        assert_eq!(check_qmi(dms, 0x0001), Some(Ban::ImeiQmi));
        assert_eq!(check_qmi(dms, 0x0020), Some(Ban::ImeiQmi));
        assert_eq!(check_qmi(dms, 0x0001_002E), Some(Ban::ImeiQmi));
    }

    #[test]
    fn an_image_item_is_banned_for_the_imei_nv_number_or_a_banned_path() {
        use nj_mcfg::ItemKind;
        assert_eq!(check_image_item(&ItemKind::NvItem(550)), Some(Ban::ImeiNv));
        assert_eq!(check_image_item(&ItemKind::NvItem(5500)), None);
        assert_eq!(check_image_item(&ItemKind::NvItem(0)), None);
        assert_eq!(
            check_image_item(&ItemKind::File("/nv/num/550".to_owned())),
            Some(Ban::ImeiNv)
        );
        assert_eq!(
            check_image_item(&ItemKind::File("/nv/item_files/x".to_owned())),
            None
        );
        assert_eq!(
            check_image_item(&ItemKind::File("nv/num/550".to_owned())),
            Some(Ban::NonCanonicalPath)
        );
    }

    #[test]
    fn a_path_that_could_hide_the_imei_path_is_banned() {
        for path in [
            "/nv/item_files/../num/550",
            "nv/num/550",
            "/nv//num/550",
            "/nv/num/550/",
        ] {
            assert_eq!(check_path(path), Some(Ban::NonCanonicalPath), "{path:?}");
        }
    }
}
