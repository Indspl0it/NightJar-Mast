//! Selection of the modem processor by name, never by index, and bounded attribute reads.

mod common;

use common::{FakeTree, TestResult};
use nj_core::RemoteprocState;
use nj_remoteproc::sysfs::{MAX_ATTR_LEN, MAX_ENTRIES, list_entries, read_attr, read_open_attr};
use nj_remoteproc::{find_modem, parse_state};

#[test]
fn modem_is_found_by_name_at_index_one() -> TestResult {
    let tree = FakeTree::new("index-one")?;
    tree.add("remoteproc0", "adsp", "running")?;
    tree.add("remoteproc1", "mss", "running")?;
    tree.add("remoteproc2", "cdsp", "running")?;
    let found = find_modem(&tree.root(), None)?;
    let node = found.node.ok_or("no modem")?;
    assert_eq!(node.entry, "remoteproc1");
    assert_eq!(node.name, "mss");
    assert_eq!(node.dir, tree.root().join("remoteproc1"));
    assert_eq!(found.matches, 1);
    Ok(())
}

#[test]
fn modem_is_found_by_name_at_index_two() -> TestResult {
    let tree = FakeTree::new("index-two")?;
    tree.add("remoteproc0", "adsp", "running")?;
    tree.add("remoteproc1", "cdsp", "running")?;
    tree.add("remoteproc2", "mss", "running")?;
    let node = find_modem(&tree.root(), None)?.node.ok_or("no modem")?;
    assert_eq!(node.entry, "remoteproc2");
    Ok(())
}

#[test]
fn name_that_contains_mss_matches() -> TestResult {
    let tree = FakeTree::new("contains")?;
    tree.add("remoteproc0", "adsp", "running")?;
    tree.add("remoteproc5", "4080000.mss-pil", "running")?;
    let node = find_modem(&tree.root(), None)?.node.ok_or("no modem")?;
    assert_eq!(node.entry, "remoteproc5");
    Ok(())
}

#[test]
fn profile_name_wins_over_mss() -> TestResult {
    let tree = FakeTree::new("profile")?;
    tree.add("remoteproc0", "mss", "running")?;
    tree.add("remoteproc1", "MPSS", "running")?;
    let node = find_modem(&tree.root(), Some("mpss"))?
        .node
        .ok_or("no modem")?;
    assert_eq!(node.entry, "remoteproc1");
    // An empty hint is no hint.
    let node = find_modem(&tree.root(), Some("  "))?
        .node
        .ok_or("no modem")?;
    assert_eq!(node.entry, "remoteproc0");
    // A hint that matches nothing falls back to mss.
    let node = find_modem(&tree.root(), Some("gss"))?
        .node
        .ok_or("no modem")?;
    assert_eq!(node.entry, "remoteproc0");
    Ok(())
}

#[test]
fn two_equal_matches_take_the_lowest_entry_and_report_the_count() -> TestResult {
    let tree = FakeTree::new("two")?;
    tree.add("remoteproc3", "mss", "running")?;
    tree.add("remoteproc1", "mss", "running")?;
    let found = find_modem(&tree.root(), None)?;
    assert_eq!(found.matches, 2);
    assert_eq!(found.node.ok_or("no modem")?.entry, "remoteproc1");
    Ok(())
}

#[test]
fn exact_name_wins_over_a_longer_name() -> TestResult {
    let tree = FakeTree::new("exact")?;
    tree.add("remoteproc0", "mss-secondary", "running")?;
    tree.add("remoteproc9", "mss", "running")?;
    let found = find_modem(&tree.root(), None)?;
    assert_eq!(found.matches, 1);
    assert_eq!(found.node.ok_or("no modem")?.entry, "remoteproc9");
    Ok(())
}

#[test]
fn no_modem_name_gives_no_node() -> TestResult {
    let tree = FakeTree::new("none")?;
    tree.add("remoteproc0", "adsp", "running")?;
    tree.add("remoteproc1", "cdsp", "running")?;
    let found = find_modem(&tree.root(), None)?;
    assert!(found.node.is_none());
    assert_eq!(found.matches, 0);
    assert_eq!(found.scanned, 2);
    Ok(())
}

#[test]
fn missing_root_is_an_error() {
    let missing = std::path::Path::new(env!("CARGO_TARGET_TMPDIR")).join("no-such-remoteproc");
    assert!(find_modem(&missing, None).is_err());
}

#[test]
fn entries_without_a_readable_name_are_skipped_and_counted() -> TestResult {
    let tree = FakeTree::new("unreadable")?;
    tree.add("remoteproc0", "adsp", "running")?;
    std::fs::create_dir_all(tree.root().join("remoteproc1"))?;
    tree.add("remoteproc2", &"m".repeat(MAX_ATTR_LEN + 1), "running")?;
    tree.add("remoteproc3", "mss", "running")?;
    std::fs::create_dir_all(tree.root().join(".hidden"))?;
    let found = find_modem(&tree.root(), None)?;
    assert_eq!(found.node.ok_or("no modem")?.entry, "remoteproc3");
    assert_eq!(found.unreadable, 3);
    Ok(())
}

#[test]
fn scan_stops_after_the_entry_limit() -> TestResult {
    let tree = FakeTree::new("many")?;
    for index in 0..MAX_ENTRIES + 3 {
        tree.add(&format!("remoteproc{index:03}"), "adsp", "running")?;
    }
    let found = find_modem(&tree.root(), None)?;
    assert_eq!(found.scanned, MAX_ENTRIES);
    assert!(found.truncated);
    assert!(found.node.is_none());
    Ok(())
}

#[test]
fn coredump_listing_is_sorted_bounded_and_empty_without_the_folder() -> TestResult {
    let tree = FakeTree::new("dumps")?;
    assert!(list_entries(&tree.dumps())?.is_empty());
    tree.add_dump("devcd2")?;
    tree.add_dump("devcd1")?;
    std::fs::create_dir_all(tree.dumps().join(".hidden"))?;
    assert_eq!(list_entries(&tree.dumps())?, vec!["devcd1", "devcd2"]);
    for index in 0..MAX_ENTRIES + 5 {
        tree.add_dump(&format!("devcd{index:03}"))?;
    }
    assert!(list_entries(&tree.dumps())?.len() <= MAX_ENTRIES);
    Ok(())
}

#[test]
fn open_attribute_is_read_again_from_the_start() -> TestResult {
    let tree = FakeTree::new("reread")?;
    tree.add("remoteproc0", "mss", "running")?;
    let node = find_modem(&tree.root(), None)?.node.ok_or("no modem")?;
    let mut file = node.open_state()?;
    assert_eq!(read_open_attr(&mut file)?, "running");
    tree.set_state("remoteproc0", "crashed")?;
    assert_eq!(read_open_attr(&mut file)?, "crashed");
    assert_eq!(node.read_state_text()?, "crashed");
    Ok(())
}

#[test]
fn attribute_reads_are_bounded_and_trimmed() -> TestResult {
    let tree = FakeTree::new("attr")?;
    tree.add("remoteproc0", "mss", "running")?;
    let dir = tree.root().join("remoteproc0");
    assert_eq!(read_attr(&dir.join("name"))?, "mss");

    tree.write_file("remoteproc0", "state", "crashed\0\n")?;
    assert_eq!(read_attr(&dir.join("state"))?, "crashed");
    assert_eq!(
        parse_state(&read_attr(&dir.join("state"))?),
        RemoteprocState::Crashed
    );

    tree.write_file("remoteproc0", "state", &"x".repeat(MAX_ATTR_LEN))?;
    assert_eq!(read_attr(&dir.join("state"))?.len(), MAX_ATTR_LEN);

    tree.write_file("remoteproc0", "state", &"x".repeat(10_000))?;
    let err = read_attr(&dir.join("state"))
        .err()
        .ok_or("long value read")?;
    assert_eq!(err.kind(), std::io::ErrorKind::InvalidData);

    tree.write_file("remoteproc0", "state", "r\u{e9}sum\u{e9}")?;
    let err = read_attr(&dir.join("state"))
        .err()
        .ok_or("non-ASCII read")?;
    assert_eq!(err.kind(), std::io::ErrorKind::InvalidData);

    tree.write_file("remoteproc0", "state", "")?;
    assert_eq!(read_attr(&dir.join("state"))?, "");
    assert_eq!(
        parse_state(&read_attr(&dir.join("state"))?),
        RemoteprocState::Unknown
    );
    Ok(())
}
