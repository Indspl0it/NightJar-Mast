//! Path rules. A bad path is refused before any request. A valid path has no allow-list.

use nj_efs2::path::{ITEM_FILES_ROOT, MAX_NAME_LEN, MAX_PATH_LEN};
use nj_efs2::{Efs2Client, Efs2Error, Efs2Path, PathError};

use crate::fake::{FakeModem, NAS, UE_USAGE};

type TestResult = Result<(), Box<dyn std::error::Error>>;

#[test]
fn canonical_paths_parse_and_keep_their_text() -> TestResult {
    for text in ["/", "/nv", ITEM_FILES_ROOT, NAS, UE_USAGE] {
        assert_eq!(Efs2Path::parse(text)?.as_str(), text);
    }
    assert!(Efs2Path::parse("/")?.is_root());
    Ok(())
}

#[test]
fn non_canonical_paths_are_refused() {
    let cases: [(&str, PathError); 11] = [
        ("", PathError::Empty),
        ("nv/item_files", PathError::NotAbsolute),
        ("//nv", PathError::EmptyComponent),
        ("/nv//item_files", PathError::EmptyComponent),
        ("/nv/item_files/", PathError::EmptyComponent),
        ("/nv/./item_files", PathError::DotComponent),
        ("/nv/item_files/..", PathError::DotComponent),
        ("/nv/item_files/../../nvm", PathError::DotComponent),
        ("/nv\\item_files", PathError::BadByte { byte: b'\\' }),
        ("/nv/item files", PathError::BadByte { byte: b' ' }),
        ("/nv/item\0files", PathError::BadByte { byte: 0 }),
    ];
    for (text, expected) in cases {
        assert_eq!(Efs2Path::parse(text), Err(expected), "{text:?}");
    }
    assert!(matches!(
        Efs2Path::parse("/nv/caf\u{e9}"),
        Err(PathError::BadByte { .. })
    ));
}

#[test]
fn length_limits_hold_at_the_boundary() -> TestResult {
    let name = "a".repeat(MAX_NAME_LEN);
    assert!(Efs2Path::parse(&format!("/{name}")).is_ok());
    let long_name = "a".repeat(MAX_NAME_LEN.saturating_add(1));
    assert_eq!(
        Efs2Path::parse(&format!("/{long_name}")),
        Err(PathError::NameTooLong {
            len: MAX_NAME_LEN.saturating_add(1)
        })
    );

    // Two components fill the path to exactly the limit.
    let first = "b".repeat(MAX_NAME_LEN);
    let second_len = MAX_PATH_LEN
        .checked_sub(MAX_NAME_LEN)
        .and_then(|n| n.checked_sub(2))
        .ok_or("limits too small")?;
    let exact = format!("/{first}/{}", "c".repeat(second_len));
    assert_eq!(exact.len(), MAX_PATH_LEN);
    assert!(Efs2Path::parse(&exact).is_ok());
    let over = format!("{exact}c");
    assert_eq!(
        Efs2Path::parse(&over),
        Err(PathError::TooLong {
            len: MAX_PATH_LEN.saturating_add(1)
        })
    );
    Ok(())
}

#[test]
fn split_and_join_stay_canonical() -> TestResult {
    let path = Efs2Path::parse(UE_USAGE)?;
    let (parent, name) = path.split_last().ok_or("no parent")?;
    assert_eq!(parent.as_str(), "/nv/item_files/modem/mmode");
    assert_eq!(name, "ue_usage_setting");
    assert_eq!(parent.join(name)?, path);
    let nv = Efs2Path::parse("/nv")?;
    let (root, top) = nv.split_last().ok_or("no parent")?;
    assert!(root.is_root());
    assert_eq!(top, "nv");
    assert!(Efs2Path::root().split_last().is_none());
    assert_eq!(Efs2Path::root().join("nv")?.as_str(), "/nv");
    assert_eq!(parent.join(".."), Err(PathError::DotComponent));
    assert!(parent.join("a/b").is_err());
    Ok(())
}

#[test]
fn client_sends_a_valid_path_outside_the_item_files_to_the_modem() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    let outside = Efs2Path::parse("/nvm/num/550")?;
    let read = client.read_file(&outside, 64);
    assert!(!matches!(read, Err(Efs2Error::Path(_))), "{read:?}");
    let stat = client.stat(&outside);
    assert!(!matches!(stat, Err(Efs2Error::Path(_))), "{stat:?}");
    let list = client.list_dir(&Efs2Path::parse("/nvm")?);
    assert!(!matches!(list, Err(Efs2Error::Path(_))), "{list:?}");
    assert!(!client.port().requests.is_empty());
    Ok(())
}
