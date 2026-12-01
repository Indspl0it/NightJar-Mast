//! The client against the fake modem: reads, listings, stat, and every failure path.

use nj_efs2::wire::{EntryType, Op};
use nj_efs2::{Efs2Client, Efs2Error, Efs2Path, MAX_DIR_ENTRIES, MAX_FILE_LEN, PortError};

use crate::fake::{Action, FakeModem, NAS, Node, UE_USAGE, readdir_reply, reply};

type TestResult = Result<(), Box<dyn std::error::Error>>;

const ITEM: &str = "/nv/item_files/modem/mmode/item";

fn client_with(path: &str, node: Node) -> Efs2Client<FakeModem> {
    let mut fake = FakeModem::reference();
    fake.add(path, node);
    Efs2Client::new(fake)
}

/// Checks that nothing stayed open and every request was read-only.
fn assert_clean(client: &Efs2Client<FakeModem>) {
    assert_eq!(client.port().open_handles(), 0, "handles left open");
    assert_eq!(client.port().not_read_only, 0, "request was not read-only");
    assert_eq!(client.port().without_session, 0, "request before HELLO");
}

/// `n` normal answers, to let a script reach the request it changes.
fn normal(n: usize) -> impl Iterator<Item = Action> {
    std::iter::repeat_with(|| Action::Normal).take(n)
}

// --- Reads ------------------------------------------------------------------------------

#[test]
fn reads_ue_usage_setting_as_a_single_zero_byte() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    let data = client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?;
    assert_eq!(data, vec![0x00]);
    assert_eq!(client.port().ops().first(), Some(&Some(Op::Hello)));
    assert_eq!(client.port().count(Op::Open), 1);
    assert_eq!(client.port().count(Op::Read), 1);
    assert_eq!(client.port().count(Op::Close), 1);
    assert_clean(&client);
    Ok(())
}

#[test]
fn reads_through_reply_wrappers() -> TestResult {
    let mut fake = FakeModem::reference();
    fake.wrap = true;
    let mut client = Efs2Client::new(fake);
    assert_eq!(
        client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?,
        vec![0x00]
    );
    assert_clean(&client);
    Ok(())
}

#[test]
fn reads_loop_until_a_reply_is_shorter_than_requested() -> TestResult {
    let content: Vec<u8> = (0..600u16)
        .map(|i| i.to_le_bytes().first().copied().unwrap_or(0))
        .collect();
    let mut client = client_with(ITEM, Node::File(content.clone()));
    let data = client.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN)?;
    assert_eq!(data, content);
    // 256 + 256 + 88 bytes.
    assert_eq!(client.port().count(Op::Read), 3);
    assert_clean(&client);
    Ok(())
}

#[test]
fn file_of_exact_chunk_multiple_ends_on_an_empty_read() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![7; 512]));
    let data = client.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN)?;
    assert_eq!(data.len(), 512);
    assert_eq!(client.port().count(Op::Read), 3);
    assert_clean(&client);
    Ok(())
}

#[test]
fn empty_file_reads_as_empty() -> TestResult {
    let mut client = client_with(ITEM, Node::File(Vec::new()));
    assert!(client.read_file(&Efs2Path::parse(ITEM)?, 64)?.is_empty());
    assert_eq!(client.port().count(Op::Read), 1);
    assert_clean(&client);
    Ok(())
}

#[test]
fn file_longer_than_the_limit_is_refused_and_closed() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![1; 300]));
    assert!(matches!(
        client.read_file(&Efs2Path::parse(ITEM)?, 299),
        Err(Efs2Error::TooLarge { limit: 299 })
    ));
    assert_clean(&client);
    // At exactly the limit the read succeeds.
    assert_eq!(client.read_file(&Efs2Path::parse(ITEM)?, 300)?.len(), 300);
    Ok(())
}

#[test]
fn limit_is_cut_to_the_file_cap() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![1; MAX_FILE_LEN.saturating_add(1)]));
    assert!(matches!(
        client.read_file(&Efs2Path::parse(ITEM)?, usize::MAX),
        Err(Efs2Error::TooLarge {
            limit: MAX_FILE_LEN
        })
    ));
    assert_clean(&client);
    Ok(())
}

#[test]
fn path_missing_from_its_directory_is_not_found_without_open() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    let missing = Efs2Path::parse("/nv/item_files/modem/geran/grr/fake_bs_detection_enabled")?;
    let error = client
        .read_file(&missing, 64)
        .err()
        .ok_or("read succeeded")?;
    assert!(matches!(error, Efs2Error::NotFound));
    assert!(error.is_not_found());
    assert_eq!(client.port().count(Op::Open), 0);
    assert_clean(&client);
    Ok(())
}

#[test]
fn open_errno_2_is_returned_as_not_found() -> TestResult {
    // The entry is listed, but OPEN answers errno 2 (the item is not provisioned).
    let mut client = client_with(ITEM, Node::File(vec![1]));
    // Run once on a second fake to learn how many requests come before OPEN.
    let mut probe = client_with(ITEM, Node::File(vec![1]));
    probe.read_file(&Efs2Path::parse(ITEM)?, 64)?;
    let before_open = probe
        .port()
        .ops()
        .iter()
        .position(|op| *op == Some(Op::Open))
        .ok_or("no open")?;
    client.port_mut().script.extend(normal(before_open));
    client
        .port_mut()
        .script
        .push_back(Action::Raw(reply(Op::Open, &[-1, 2])));
    let error = client
        .read_file(&Efs2Path::parse(ITEM)?, 64)
        .err()
        .ok_or("read succeeded")?;
    assert!(matches!(
        error,
        Efs2Error::Errno {
            op: Op::Open,
            errno: 2
        }
    ));
    assert!(error.is_not_found());
    assert_eq!(client.port().count(Op::Read), 0);
    assert_clean(&client);
    Ok(())
}

/// The request index of the first `op` in a clean read of `ITEM`.
fn index_of(op: Op, nth: usize) -> Result<usize, Box<dyn std::error::Error>> {
    let mut probe = client_with(ITEM, Node::File(vec![1; 600]));
    probe.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN)?;
    let index = probe
        .port()
        .ops()
        .iter()
        .enumerate()
        .filter(|(_, o)| **o == Some(op))
        .nth(nth)
        .map(|(i, _)| i)
        .ok_or("op not found")?;
    Ok(index)
}

#[test]
fn read_errno_closes_the_file() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![1; 600]));
    let at = index_of(Op::Read, 0)?;
    client.port_mut().script.extend(normal(at));
    client
        .port_mut()
        .script
        .push_back(Action::Raw(reply(Op::Read, &[3, 0, 0, 5])));
    assert!(matches!(
        client.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN),
        Err(Efs2Error::Errno {
            op: Op::Read,
            errno: 5
        })
    ));
    assert_eq!(client.port().count(Op::Close), 1);
    assert_clean(&client);
    Ok(())
}

#[test]
fn read_reply_for_another_fd_or_offset_is_bad_and_closes_the_file() -> TestResult {
    for fields in [[99i64, 0, 0, 0], [3, 512, 0, 0]] {
        let mut client = client_with(ITEM, Node::File(vec![1; 600]));
        let at = index_of(Op::Read, 0)?;
        client.port_mut().script.extend(normal(at));
        client
            .port_mut()
            .script
            .push_back(Action::Raw(reply(Op::Read, &fields)));
        assert!(matches!(
            client.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN),
            Err(Efs2Error::BadReply { op: Op::Read, .. })
        ));
        assert_eq!(client.port().count(Op::Close), 1);
        assert_eq!(client.stats().bad_replies, 1);
        assert_clean(&client);
    }
    Ok(())
}

#[test]
fn garbage_reply_is_bad_not_a_panic() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![1; 600]));
    let at = index_of(Op::Read, 1)?;
    client.port_mut().script.extend(normal(at));
    client
        .port_mut()
        .script
        .push_back(Action::Raw(vec![0xFF; 3]));
    assert!(matches!(
        client.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN),
        Err(Efs2Error::BadReply { op: Op::Read, .. })
    ));
    assert_clean(&client);
    Ok(())
}

#[test]
fn lost_link_during_read_skips_the_close_and_needs_hello() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![1; 600]));
    let at = index_of(Op::Read, 1)?;
    client.port_mut().script.extend(normal(at));
    client
        .port_mut()
        .script
        .push_back(Action::Fail(PortError::Closed));
    assert!(matches!(
        client.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN),
        Err(Efs2Error::Port {
            op: Op::Read,
            source: PortError::Closed
        })
    ));
    assert_eq!(client.port().count(Op::Close), 0);
    assert!(client.hello_needed());
    assert_eq!(client.stats().port_errors, 1);
    Ok(())
}

#[test]
fn timeout_during_read_still_closes_the_file() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![1; 600]));
    let at = index_of(Op::Read, 1)?;
    client.port_mut().script.extend(normal(at));
    client
        .port_mut()
        .script
        .push_back(Action::Fail(PortError::Timeout));
    assert!(matches!(
        client.read_file(&Efs2Path::parse(ITEM)?, MAX_FILE_LEN),
        Err(Efs2Error::Port {
            op: Op::Read,
            source: PortError::Timeout
        })
    ));
    // The close runs HELLO first, because the timeout may have lost the session.
    let ops = client.port().ops();
    let tail: Vec<_> = ops.iter().rev().take(2).collect();
    assert_eq!(tail, vec![&Some(Op::Close), &Some(Op::Hello)]);
    Ok(())
}

#[test]
fn close_failure_does_not_hide_the_data() -> TestResult {
    let mut client = client_with(ITEM, Node::File(vec![4; 10]));
    let at = index_of(Op::Close, 0)?;
    // index_of read 600 bytes (3 READs); this file needs 1 READ, so two fewer requests.
    let at = at.checked_sub(2).ok_or("index")?;
    client.port_mut().script.extend(normal(at));
    client
        .port_mut()
        .script
        .push_back(Action::Raw(reply(Op::Close, &[9])));
    assert_eq!(client.read_file(&Efs2Path::parse(ITEM)?, 64)?, vec![4; 10]);
    assert_eq!(client.stats().close_failures, 1);
    Ok(())
}

// --- Links and types --------------------------------------------------------------------

#[test]
fn link_in_the_middle_of_the_path_is_refused_before_open() -> TestResult {
    let mut fake = FakeModem::new();
    fake.add("/nv/item_files/modem", Node::Link);
    let mut client = Efs2Client::new(fake);
    assert!(matches!(
        client.read_file(&Efs2Path::parse(UE_USAGE)?, 64),
        Err(Efs2Error::WrongType {
            found: EntryType::Link,
            ..
        })
    ));
    assert_eq!(client.port().count(Op::Open), 0);
    assert_clean(&client);
    Ok(())
}

#[test]
fn link_unknown_type_and_directory_are_not_read_as_files() -> TestResult {
    for (node, found) in [
        (Node::Link, EntryType::Link),
        (Node::Odd(7), EntryType::Unknown(7)),
        (Node::Dir, EntryType::Directory),
    ] {
        let mut client = client_with(ITEM, node);
        let result = client.read_file(&Efs2Path::parse(ITEM)?, 64);
        assert!(
            matches!(result, Err(Efs2Error::WrongType { found: f, .. }) if f == found),
            "{found:?}"
        );
        assert_eq!(client.port().count(Op::Open), 0);
        assert_clean(&client);
    }
    Ok(())
}

#[test]
fn immovable_item_files_are_read() -> TestResult {
    let mut client = client_with(ITEM, Node::Immovable(vec![1, 2]));
    assert_eq!(client.read_file(&Efs2Path::parse(ITEM)?, 64)?, vec![1, 2]);
    Ok(())
}

// --- Listings ---------------------------------------------------------------------------

#[test]
fn lists_nas_with_clean_names_and_sizes() -> TestResult {
    let mut fake = FakeModem::reference();
    fake.dots = true;
    let mut client = Efs2Client::new(fake);
    let listing = client.list_dir(&Efs2Path::parse(NAS)?)?;
    let names: Vec<(&str, u32)> = listing
        .entries
        .iter()
        .map(|e| (e.name.as_str(), e.size))
        .collect();
    assert_eq!(
        names,
        vec![("allowed_csg_list", 602), ("cn_oos_low_pwr_ctrl_info", 136)]
    );
    assert_eq!(listing.skipped, 0);
    assert!(!listing.truncated);
    assert_clean(&client);
    Ok(())
}

#[test]
fn lists_parent_directories_without_a_walk() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    let listing = client.list_dir(&Efs2Path::parse("/nv")?)?;
    assert_eq!(
        listing
            .entries
            .first()
            .map(|e| (e.name.as_str(), e.entry_type)),
        Some(("item_files", EntryType::Directory))
    );
    // HELLO, OPENDIR, READDIR x2, CLOSEDIR.
    assert_eq!(client.port().requests.len(), 5);
    assert_clean(&client);
    let root = client.list_dir(&Efs2Path::root())?;
    assert_eq!(root.entries.len(), 1);
    Ok(())
}

#[test]
fn bad_entry_names_are_skipped_and_counted() -> TestResult {
    let mut client = client_with(
        "/nv/item_files/modem/nas/odd",
        Node::RawName(b"bad name\x01".to_vec()),
    );
    let listing = client.list_dir(&Efs2Path::parse(NAS)?)?;
    assert_eq!(listing.entries.len(), 2);
    assert_eq!(listing.skipped, 1);
    assert_eq!(client.stats().skipped_entries, 1);
    assert_clean(&client);
    Ok(())
}

#[test]
fn long_directory_is_cut_and_marked_truncated() -> TestResult {
    let mut fake = FakeModem::new();
    fake.add("/nv/item_files/big", Node::Dir);
    for i in 0..=MAX_DIR_ENTRIES {
        fake.add(&format!("/nv/item_files/big/f{i}"), Node::File(Vec::new()));
    }
    let mut client = Efs2Client::new(fake);
    let listing = client.list_dir(&Efs2Path::parse("/nv/item_files/big")?)?;
    assert_eq!(listing.entries.len(), MAX_DIR_ENTRIES);
    assert!(listing.truncated);
    assert_clean(&client);
    Ok(())
}

#[test]
fn listing_a_file_is_refused() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    assert!(matches!(
        client.list_dir(&Efs2Path::parse(UE_USAGE)?),
        Err(Efs2Error::WrongType { .. })
    ));
    assert_clean(&client);
    Ok(())
}

#[test]
fn readdir_errno_and_stale_replies_close_the_directory() -> TestResult {
    let bad_replies = [
        readdir_reply(7, 1, 5, 0, b""),
        readdir_reply(99, 1, 0, 0, b"x"),
        readdir_reply(7, 2, 0, 0, b"x"),
    ];
    for bad in bad_replies {
        let mut client = Efs2Client::new(FakeModem::reference());
        // HELLO, OPENDIR, then the bad READDIR.
        client.port_mut().script.extend(normal(2));
        client.port_mut().script.push_back(Action::Raw(bad));
        let result = client.list_dir(&Efs2Path::parse("/nv")?);
        assert!(matches!(
            result,
            Err(Efs2Error::Errno {
                op: Op::Readdir,
                ..
            } | Efs2Error::BadReply {
                op: Op::Readdir,
                ..
            })
        ));
        assert_eq!(client.port().count(Op::Closedir), 1);
        assert_clean(&client);
    }
    Ok(())
}

#[test]
fn opendir_errno_is_returned() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    client.port_mut().script.extend(normal(1));
    client
        .port_mut()
        .script
        .push_back(Action::Raw(reply(Op::Opendir, &[0, 13])));
    assert!(matches!(
        client.list_dir(&Efs2Path::parse("/nv")?),
        Err(Efs2Error::Errno {
            op: Op::Opendir,
            errno: 13
        })
    ));
    assert_eq!(client.port().count(Op::Closedir), 0);
    Ok(())
}

// --- STAT -------------------------------------------------------------------------------

#[test]
fn stat_returns_size_and_mode_for_files_and_directories() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    let file = client.stat(&Efs2Path::parse(UE_USAGE)?)?;
    assert_eq!((file.size, file.mode), (1, 0o100644));
    let dir = client.stat(&Efs2Path::parse(NAS)?)?;
    assert_eq!(dir.mode, 0o40755);
    assert_clean(&client);
    Ok(())
}

#[test]
fn stat_of_a_link_is_refused() -> TestResult {
    let mut client = client_with(ITEM, Node::Link);
    assert!(matches!(
        client.stat(&Efs2Path::parse(ITEM)?),
        Err(Efs2Error::WrongType { .. })
    ));
    assert_eq!(client.port().count(Op::Stat), 0);
    Ok(())
}
