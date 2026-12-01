//! The outbound DIAG check: the IMEI write ban and the length rules. There is no opcode
//! allow-list.

use nj_diag::allow::{
    self, FS_NO_PATH_WRITE, IMEI_NV_ITEM, KNOWN, MTRACE_CLIENT_TABLE, NV_READ_EXT, NV_WRITE,
    NV_WRITE_EXT, QSR4_FILE_OP, Refusal, SUBSYS_DIAG_SERV, SUBSYS_FS, SUBSYS_FS_ALT, SUBSYS_MTRACE,
    SUBSYS_NV, known_entry,
};
use nj_diag::cmd::DiagChannel;

use crate::fake::FakeTransport;

/// Peek, poke, mode change, download mode and crash or coredump commands are not refused: only
/// the IMEI write is banned.
#[test]
fn memory_access_mode_change_and_subsystem_commands_are_not_refused() {
    for opcode in [0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x29, 0x3A] {
        let checked = allow::check(&[opcode, 0x00, 0x00, 0x00, 0x00]);
        assert!(checked.is_ok(), "0x{opcode:02X}");
    }
    // Subsystems that crash or coredump commands live in, behind both dispatch opcodes.
    for subsystem in [0x04_u8, 0x08, 0x09, 0x0F, 0x12, 0x32, 0x44] {
        assert!(allow::check(&[0x4B, subsystem, 0x00, 0x00]).is_ok());
        assert!(allow::check(&[0x80, subsystem, 0x00, 0x00]).is_ok());
    }
}

/// A write of the IMEI item is refused by the check and by the channel, whatever follows the item
/// number, and nothing is written.
#[test]
fn an_imei_write_is_refused_by_the_check_and_the_channel() {
    let item = IMEI_NV_ITEM.to_le_bytes();
    for request in [
        vec![NV_WRITE, item[0], item[1]],
        vec![NV_WRITE, item[0], item[1], 0x00, 0x00, 0x00, 0x00],
        vec![NV_WRITE, item[0], item[1], 0xFF, 0xFF],
    ] {
        assert_eq!(
            allow::check(&request),
            Err(Refusal::ImeiWrite { opcode: NV_WRITE }),
            "{request:02X?}"
        );
    }

    let mut channel = DiagChannel::new(FakeTransport::default());
    let Err(err) = channel.request(&[NV_WRITE, item[0], item[1], 0x00, 0x00]) else {
        panic!("the channel sent an IMEI write");
    };
    assert!(matches!(
        err,
        nj_diag::cmd::DiagError::Refused(Refusal::ImeiWrite { .. })
    ));
    assert!(channel.transport().written.is_empty());
    assert_eq!(channel.transport().opens, 0);
    assert_eq!(channel.stats().refused, 1);
    assert_eq!(channel.stats().sent, 0);
}

#[test]
fn an_nv_write_of_any_other_item_passes_the_check() {
    for item in [0_u16, 1, 549, 551, 0x0225, 0x0227, u16::MAX] {
        let bytes = item.to_le_bytes();
        let request = [NV_WRITE, bytes[0], bytes[1], 0x00, 0x00];
        assert!(allow::check(&request).is_ok(), "item {item}");
    }
}

#[test]
fn an_nv_write_without_an_item_number_is_too_short() {
    assert_eq!(
        allow::check(&[NV_WRITE, 0x01]),
        Err(Refusal::TooShort {
            opcode: NV_WRITE,
            needed: 3,
            len: 2
        })
    );
}

/// An EFS2 request that writes a path of the IMEI item is refused in any spelling of the item
/// number. A read of the same path, and a write of another path, pass.
#[test]
fn an_efs2_write_of_the_imei_item_is_refused() {
    // OPEN: `4B 13 02 00 | oflag | mode | path\0`.
    let open = |oflag: i32, path: &str| {
        let mut request = vec![0x4B, SUBSYS_FS, 0x02, 0x00];
        request.extend_from_slice(&oflag.to_le_bytes());
        request.extend_from_slice(&0o644_i32.to_le_bytes());
        request.extend_from_slice(path.as_bytes());
        request.push(0);
        request
    };
    // UNLINK: `4B 13 08 00 | path\0`.
    let unlink = |path: &str| {
        let mut request = vec![0x4B, SUBSYS_FS, 0x08, 0x00];
        request.extend_from_slice(path.as_bytes());
        request.push(0);
        request
    };
    let write_flags = 0x241;
    for path in [
        "/nv/num/550",
        "/nv/num/0550",
        "/nv/num/550_1",
        "/nvm/num/550",
        "/nvm/context1/550",
        "/nv/num/550/",
        "/nv//num/550",
        "/nv/./num/550",
    ] {
        assert_eq!(
            allow::check(&open(write_flags, path)),
            Err(Refusal::ImeiWrite { opcode: 0x4B }),
            "open {path}"
        );
        assert_eq!(
            allow::check(&unlink(path)),
            Err(Refusal::ImeiWrite { opcode: 0x4B }),
            "unlink {path}"
        );
    }
    // A relative path is read from the root: the IMEI item is refused, another path passes.
    assert_eq!(
        allow::check(&open(write_flags, "nv/num/550")),
        Err(Refusal::ImeiWrite { opcode: 0x4B })
    );
    assert!(allow::check(&open(write_flags, "relative/path")).is_ok());
    // A read-only OPEN of the IMEI path is a read, not a write.
    assert!(allow::check(&open(0, "/nv/num/550")).is_ok());
    // Other items, other folders and the item files are written normally.
    for path in [
        "/nv/num/551",
        "/nv/num/5500",
        "/nv/item_files/modem/nas/lte_rrc_cap",
        "/policyman/carrier_policy.xml",
    ] {
        assert!(allow::check(&open(write_flags, path)).is_ok(), "{path}");
        assert!(allow::check(&unlink(path)).is_ok(), "{path}");
    }
}

/// An EFS2 request of subsystem `subsystem` with command `command` and `payload`.
fn fs_request(subsystem: u8, command: u16, payload: &[u8]) -> Vec<u8> {
    let mut request = vec![0x4B, subsystem];
    request.extend_from_slice(&command.to_le_bytes());
    request.extend_from_slice(payload);
    request
}

/// `text` followed by a NUL.
fn nul(text: &str) -> Vec<u8> {
    let mut bytes = text.as_bytes().to_vec();
    bytes.push(0);
    bytes
}

/// A PUT payload: `data_length u32 | path_length u32 | flags i32 | sequence u16 | data | path`.
fn put_payload(data: &[u8], path: &str, path_length: u32) -> Vec<u8> {
    let mut payload = Vec::new();
    let data_length = u32::try_from(data.len()).unwrap_or(u32::MAX);
    payload.extend_from_slice(&data_length.to_le_bytes());
    payload.extend_from_slice(&path_length.to_le_bytes());
    payload.extend_from_slice(&0x241_i32.to_le_bytes());
    payload.extend_from_slice(&7_u16.to_le_bytes());
    payload.extend_from_slice(data);
    payload.extend_from_slice(&nul(path));
    payload
}

fn path_length_with_nul(path: &str) -> u32 {
    u32::try_from(path.len().saturating_add(1)).unwrap_or(u32::MAX)
}

const IMEI_REFUSAL: Result<(), Refusal> = Err(Refusal::ImeiWrite { opcode: 0x4B });

fn verdict(request: &[u8]) -> Result<(), Refusal> {
    allow::check(request).map(|_| ())
}

/// The verdict on a PUT with `payload`.
fn put(payload: &[u8]) -> Result<(), Refusal> {
    verdict(&fs_request(SUBSYS_FS, 0x26, payload))
}

fn uncheckable(command: u16) -> Result<(), Refusal> {
    Err(Refusal::UncheckableWrite {
        opcode: 0x4B,
        subsystem: SUBSYS_FS,
        command,
    })
}

/// PUT: the path follows `data_length` bytes of data. Data without a NUL runs into the path,
/// and the IMEI path is still found.
#[test]
fn a_put_of_the_imei_item_is_refused_whatever_data_comes_first() {
    for data in [&b"AB"[..], b"", b"A\0", b"\0\0\0\0", b"/x/y"] {
        for path in ["/nvm/num/550", "/nv/num/550", "/nvm/context1/550"] {
            let payload = put_payload(data, path, path_length_with_nul(path));
            assert_eq!(put(&payload), IMEI_REFUSAL, "{data:02X?} {path}");
        }
    }
    // A relative path of the item is read from the root and is refused.
    let payload = put_payload(b"AB", "nvm/num/550", 12);
    assert_eq!(put(&payload), IMEI_REFUSAL);
}

#[test]
fn a_put_of_another_file_passes() {
    for path in ["/nv/item_files/modem/nas/lte_rrc_cap", "/nv/num/551"] {
        // The path length counts the NUL or not; both agree with the path.
        let with_nul = path_length_with_nul(path);
        for path_length in [with_nul, with_nul.saturating_sub(1)] {
            let payload = put_payload(b"AB", path, path_length);
            assert_eq!(put(&payload), Ok(()), "{path} {path_length}");
        }
    }
}

/// A PUT whose fields do not agree cannot be read, so it is refused.
#[test]
fn a_put_with_fields_that_do_not_agree_is_uncheckable() {
    let path = "/nv/item_files/x";
    // The path length does not match the path.
    let payload = put_payload(b"AB", path, 3);
    assert_eq!(put(&payload), uncheckable(0x26));
    // The data length runs past the end of the request.
    let mut payload = put_payload(b"AB", path, path_length_with_nul(path));
    payload.splice(0..4, 4_000_u32.to_le_bytes());
    assert_eq!(put(&payload), uncheckable(0x26));
    // The data length is the largest value.
    payload.splice(0..4, u32::MAX.to_le_bytes());
    assert_eq!(put(&payload), uncheckable(0x26));
    // The path has no NUL.
    let mut payload = put_payload(b"AB", path, path_length_with_nul(path));
    payload.pop();
    assert_eq!(put(&payload), uncheckable(0x26));
    // The fixed fields are cut short.
    assert_eq!(put(&[0; 13]), uncheckable(0x26));
    assert_eq!(put(&[]), uncheckable(0x26));
}

/// File data that spells a path of the IMEI item is not a write target: a PUT of another path
/// passes, with or without a NUL after the spelled path, and however many `nv/` the data holds.
#[test]
fn put_data_that_spells_the_imei_path_passes() {
    let path = "/nv/item_files/x";
    let with_nul = path_length_with_nul(path);
    let many = "nv/".repeat(1_000);
    for data in [
        &b"nv/num/550"[..],
        b"/nv/num/550\0",
        b"/nvm/num/550\0/nv/num/550",
        b"x/../nv/num/550",
        many.as_bytes(),
    ] {
        let payload = put_payload(data, path, with_nul);
        assert_eq!(put(&payload), Ok(()), "{data:02X?}");
    }
}

/// Commands with one path at a fixed offset: UNLINK and RMDIR (0), MKDIR, CHMOD and DELTREE
/// (2), TRUNCATE (6), CHOWN (8). The folder commands (RMDIR, DELTREE) are also refused on any
/// path inside a numbered NV folder and on the root.
#[test]
fn one_path_commands_are_read_at_their_offset() {
    for (command, offset, folder) in [
        (0x08_u16, 0_usize, false),
        (0x0A, 0, true),
        (0x09, 2, false),
        (0x12, 2, false),
        (0x25, 2, true),
        (0x28, 6, false),
        (0x1E, 8, false),
    ] {
        let request = |path: &str| {
            let mut payload = vec![0x11_u8; offset];
            payload.extend_from_slice(&nul(path));
            fs_request(SUBSYS_FS, command, &payload)
        };
        for path in [
            "/nv/num/550",
            "/nvm/num/550",
            "nvm/num/550",
            "nv/num/550",
            "/a/../nv/num/550",
            "x/../nv/num/550",
            "/../../nv/num/550",
            "/nv//num/./550",
        ] {
            assert_eq!(
                verdict(&request(path)),
                IMEI_REFUSAL,
                "0x{command:02X} {path}"
            );
        }
        for path in [
            "/nv/item_files/ims/x",
            "/policyman/carrier_policy.xml",
            "relative",
        ] {
            assert_eq!(verdict(&request(path)), Ok(()), "0x{command:02X} {path}");
        }
        // Inside a numbered NV folder or the root: a file command passes, a folder command
        // does not.
        for path in ["/nv/num/551", "", "/nv/num/550/../551", "/nvm/num"] {
            let expected = if folder { IMEI_REFUSAL } else { Ok(()) };
            assert_eq!(verdict(&request(path)), expected, "0x{command:02X} {path}");
        }
        // No NUL, or a payload shorter than the offset: the path cannot be found.
        let mut no_nul = request("/nv/num/551");
        no_nul.pop();
        assert_eq!(verdict(&no_nul), uncheckable(command), "0x{command:02X}");
        if offset > 0 {
            let short = fs_request(SUBSYS_FS, command, &vec![0x11_u8; offset.saturating_sub(1)]);
            assert_eq!(verdict(&short), uncheckable(command), "0x{command:02X}");
        }
    }
}

/// RENAME and SYMLINK carry two paths. Either one naming the IMEI item is refused: a move of the
/// item changes it, and a link to it lets a later write reach it.
#[test]
fn two_path_commands_check_both_paths() {
    for command in [0x0E_u16, 0x06] {
        let request = |old: &str, new: &str| {
            let mut payload = nul(old);
            payload.extend_from_slice(&nul(new));
            fs_request(SUBSYS_FS, command, &payload)
        };
        for (old, new) in [
            ("x", "nv/num/550"),
            ("/a", "/nv/num/550"),
            ("/nvm/num/550", "/b"),
            ("/a", "nvm/num/550"),
        ] {
            assert_eq!(
                verdict(&request(old, new)),
                IMEI_REFUSAL,
                "0x{command:02X} {old} {new}"
            );
        }
        assert_eq!(verdict(&request("/a", "/b")), Ok(()));
        assert_eq!(verdict(&request("/a", "b")), Ok(()));
        // One path only, or no NUL after the second path.
        assert_eq!(
            verdict(&fs_request(SUBSYS_FS, command, &nul("/a"))),
            uncheckable(command)
        );
        let mut cut = request("/a", "/b");
        cut.pop();
        assert_eq!(verdict(&cut), uncheckable(command));
    }
}

/// The two paths of a RENAME or SYMLINK request, back to back.
fn two_path_request(command: u16, old: &str, new: &str) -> Vec<u8> {
    let mut payload = nul(old);
    payload.extend_from_slice(&nul(new));
    fs_request(SUBSYS_FS, command, &payload)
}

/// Folder-level operations cannot reach the IMEI item: a delete of the whole folder, a move of
/// the folder out and back, and a link to the folder (absolute or relative) are refused.
#[test]
fn folder_operations_cannot_reach_the_imei_item() {
    const RMDIR: u16 = 0x0A;
    const RENAME: u16 = 0x0E;
    const SYMLINK: u16 = 0x06;
    const DELTREE: u16 = 0x25;
    let deltree = |path: &str| {
        let mut payload = 1_u16.to_le_bytes().to_vec();
        payload.extend_from_slice(&nul(path));
        fs_request(SUBSYS_FS, DELTREE, &payload)
    };
    // (a) DELTREE of the folder that holds the item, of its parents and of the root.
    for path in [
        "/nvm/num",
        "/nvm",
        "/nv/num",
        "/nv",
        "/",
        "nvm/./num/",
        "/x/../nvm",
    ] {
        assert_eq!(verdict(&deltree(path)), IMEI_REFUSAL, "deltree {path}");
        let rmdir = fs_request(SUBSYS_FS, RMDIR, &nul(path));
        assert_eq!(verdict(&rmdir), IMEI_REFUSAL, "rmdir {path}");
    }
    // (b) RENAME the folder out, and RENAME it back.
    let rename = |old: &str, new: &str| verdict(&two_path_request(RENAME, old, new));
    assert_eq!(rename("/nvm/num", "/x"), IMEI_REFUSAL);
    assert_eq!(rename("/x", "/nvm/num"), IMEI_REFUSAL);
    assert_eq!(rename("/nv", "/y"), IMEI_REFUSAL);
    assert_eq!(rename("/nvm/num/551", "/nvm/num/552"), IMEI_REFUSAL);
    // (c) A link to the folder, then a write through the link.
    let symlink = |text: &str, link: &str| verdict(&two_path_request(SYMLINK, text, link));
    assert_eq!(symlink("/nvm/num", "/l"), IMEI_REFUSAL);
    assert_eq!(symlink("/nv", "/l"), IMEI_REFUSAL);
    assert_eq!(symlink("/", "/l"), IMEI_REFUSAL);
    // (d) A relative link text is read from the link's folder.
    assert_eq!(symlink("550", "/nvm/num/a"), IMEI_REFUSAL);
    assert_eq!(symlink("../nvm/num", "/x/l"), IMEI_REFUSAL);
    assert_eq!(symlink("num", "/nvm_link_parent/../nvm"), IMEI_REFUSAL);
    // Folders outside the numbered NV tree are moved, deleted and linked normally.
    assert_eq!(verdict(&deltree("/nv/item_files/ims")), Ok(()));
    assert_eq!(rename("/data/a", "/data/b"), Ok(()));
    assert_eq!(rename("/nv/item_files/a", "/nv/item_files/b"), Ok(()));
    assert_eq!(symlink("/policyman", "/l"), Ok(()));
    assert_eq!(symlink("item_files/ims", "/nv/l"), Ok(()));
    assert_eq!(symlink("logs/a", "/data/l"), Ok(()));
}

/// A relative link can be moved after its check, so a relative link text that leaves its
/// folder (`..`) or names a numbered NV folder part or the item is refused at the SYMLINK step,
/// wherever the link is made. Each sequence below would otherwise end in a write of the item.
#[test]
fn a_relative_link_that_could_reach_the_item_after_a_move_is_refused() {
    const SYMLINK: u16 = 0x06;
    let symlink = |text: &str, link: &str| verdict(&two_path_request(SYMLINK, text, link));
    // "../nvm/num" at /a/b/k, then RENAME /a/b/k to /k2, then PUT /k2/550.
    assert_eq!(symlink("../nvm/num", "/a/b/k"), IMEI_REFUSAL);
    // "nvm" at /x/l, then RENAME /x/l to /l: /l points at /nvm.
    assert_eq!(symlink("nvm", "/x/l"), IMEI_REFUSAL);
    // "num" at /x/l, then RENAME /x/l to /nv/l: /nv/l points at /nv/num.
    assert_eq!(symlink("num", "/x/l"), IMEI_REFUSAL);
    // Other spellings: the item, a part with a dot path, a `..` anywhere.
    for text in [
        "550",
        "0550",
        "a/550_1",
        "./nv",
        "a/../b",
        "..",
        "logs/../../x",
    ] {
        assert_eq!(symlink(text, "/data/l"), IMEI_REFUSAL, "{text}");
    }
    // Harmless relative links pass: no `..` and no protected part.
    for text in [
        "logs/a",
        "a",
        "./b/c",
        "nvx",
        "number",
        "5500",
        "item_files/ims",
    ] {
        assert_eq!(symlink(text, "/data/l"), Ok(()), "{text}");
    }
    // An absolute text keeps the resolved check: outside the tree it passes.
    assert_eq!(symlink("/data/../policyman", "/data/l"), Ok(()));
    assert_eq!(symlink("/data/../nvm", "/data/l"), IMEI_REFUSAL);
}

/// An EFS2 command code that the bridge does not know is refused, whatever it carries: it
/// cannot be proven not to write the IMEI. The refusal text says so.
#[test]
fn an_unknown_efs2_command_code_is_refused() {
    // PUT_DEPRECATED, an unused code, HOTPLUG_FORMAT, SHRED, TRUNCATE64, MAKE_GOLDEN_COPY,
    // codes past the table.
    let unknown: [u16; 9] = [0x1A, 0x1C, 0x2C, 0x2D, 0x32, 0x35, 0x39, 0x0100, 0xFFFF];
    for command in unknown {
        for payload in [&[][..], &b"/nv/item_files/x\0"[..], &[0_u8; 32][..]] {
            assert_eq!(
                verdict(&fs_request(SUBSYS_FS, command, payload)),
                uncheckable(command),
                "0x{command:04X}"
            );
        }
    }
    let text = Refusal::UncheckableWrite {
        opcode: 0x4B,
        subsystem: SUBSYS_FS,
        command: 0x1A,
    }
    .to_string();
    assert!(text.contains("0x001A"), "{text}");
    assert!(text.contains("unknown EFS2"), "{text}");
    assert!(
        text.contains("cannot be proven not to write the IMEI"),
        "{text}"
    );
}

/// Every named command that writes nothing by path passes, also when it names the IMEI path,
/// on both file system subsystems and behind both dispatch opcodes. The table has no duplicate
/// code or name, and holds none of the commands that write by path.
#[test]
fn every_named_non_write_efs2_command_passes() {
    let mut codes: Vec<u16> = FS_NO_PATH_WRITE.iter().map(|&(code, _)| code).collect();
    codes.sort_unstable();
    codes.dedup();
    assert_eq!(codes.len(), FS_NO_PATH_WRITE.len(), "duplicate code");
    let mut names: Vec<&str> = FS_NO_PATH_WRITE.iter().map(|&(_, name)| name).collect();
    names.sort_unstable();
    names.dedup();
    assert_eq!(names.len(), FS_NO_PATH_WRITE.len(), "duplicate name");
    for write in [
        0x02_u16, 0x06, 0x08, 0x09, 0x0A, 0x0E, 0x12, 0x1E, 0x25, 0x26, 0x28,
    ] {
        assert!(!codes.contains(&write), "0x{write:02X} writes by path");
    }
    let imei_path = nul("/nv/num/550");
    for &(command, name) in FS_NO_PATH_WRITE {
        for subsystem in [SUBSYS_FS, SUBSYS_FS_ALT] {
            for payload in [&[][..], &imei_path[..], &[0_u8; 16][..]] {
                let request = fs_request(subsystem, command, payload);
                assert_eq!(verdict(&request), Ok(()), "{name}");
                assert_eq!(verdict(&wrap_v2(&request)), Ok(()), "{name} v2");
            }
        }
    }
}

/// Commands that write nothing by path pass, also when they name the IMEI path.
#[test]
fn read_side_efs2_commands_pass() {
    for command in [0x07_u16, 0x0B, 0x0F, 0x10, 0x13, 0x14] {
        let request = fs_request(SUBSYS_FS, command, &nul("/nv/num/550"));
        assert_eq!(verdict(&request), Ok(()), "0x{command:02X}");
    }
    for command in [0x00_u16, 0x01, 0x03, 0x04, 0x05, 0x0C, 0x0D, 0x11] {
        assert_eq!(
            verdict(&fs_request(SUBSYS_FS, command, &[0; 12])),
            Ok(()),
            "0x{command:02X}"
        );
    }
}

/// GET is a read: a GET of the IMEI path passes, plain and version 2 wrapped.
#[test]
fn a_get_of_the_imei_path_passes() {
    let get = |path: &str| {
        let mut payload = Vec::new();
        payload.extend_from_slice(&0_u32.to_le_bytes());
        payload.extend_from_slice(&path_length_with_nul(path).to_le_bytes());
        payload.extend_from_slice(&1_u16.to_le_bytes());
        payload.extend_from_slice(&nul(path));
        fs_request(SUBSYS_FS, 0x27, &payload)
    };
    assert_eq!(verdict(&get("/nv/item_files/x")), Ok(()));
    for path in ["/nv/num/550", "/nvm/num/550", "nv/num/550"] {
        assert_eq!(verdict(&get(path)), Ok(()), "{path}");
        assert_eq!(verdict(&wrap_v2(&get(path))), Ok(()), "{path} v2");
    }
}

/// The alternate file system subsystem takes the same command set and the same check.
#[test]
fn the_alternate_file_system_subsystem_is_checked_the_same_way() {
    let unlink = |path: &str| fs_request(SUBSYS_FS_ALT, 0x08, &nul(path));
    assert_eq!(verdict(&unlink("/nv/num/550")), IMEI_REFUSAL);
    assert_eq!(verdict(&unlink("nvm/num/550")), IMEI_REFUSAL);
    assert_eq!(verdict(&unlink("/nv/num/551")), Ok(()));
    assert_eq!(
        verdict(&fs_request(SUBSYS_FS_ALT, 0x1A, &[])),
        Err(Refusal::UncheckableWrite {
            opcode: 0x4B,
            subsystem: SUBSYS_FS_ALT,
            command: 0x1A,
        })
    );
}

/// `request` (a 4-byte-header subsystem request) moved into the 12-byte header of the version
/// 2 dispatch: same subsystem and command, then status, delayed reply id and reply count.
fn wrap_v2(request: &[u8]) -> Vec<u8> {
    let Some((&[_, subsystem, lo, hi], payload)) = request.split_first_chunk::<4>() else {
        return Vec::new();
    };
    let mut wrapped = vec![0x80, subsystem, lo, hi];
    wrapped.extend_from_slice(&[0; 8]);
    wrapped.extend_from_slice(payload);
    wrapped
}

/// An NV subsystem request: `4B 30 <command> | item u16 | context u16 | data`.
fn nv_request(command: u16, item: u16, context: u16) -> Vec<u8> {
    let mut request = vec![0x4B, SUBSYS_NV];
    request.extend_from_slice(&command.to_le_bytes());
    request.extend_from_slice(&item.to_le_bytes());
    request.extend_from_slice(&context.to_le_bytes());
    request.extend_from_slice(&[0x35; 128]);
    request
}

/// An NV subsystem extended write of the IMEI item is refused in any context, plain and inside
/// the version 2 header.
#[test]
fn an_nv_extended_write_of_the_imei_is_refused_plain_and_v2_wrapped() {
    for context in [0_u16, 1, 2, 0xFFFF] {
        let plain = nv_request(NV_WRITE_EXT, IMEI_NV_ITEM, context);
        assert_eq!(verdict(&plain), IMEI_REFUSAL, "context {context}");
        assert_eq!(
            verdict(&wrap_v2(&plain)),
            Err(Refusal::ImeiWrite { opcode: 0x80 }),
            "context {context}"
        );
    }
}

#[test]
fn nv_extended_reads_and_writes_of_other_items_pass() {
    for item in [0_u16, 549, 551, 0x0225, u16::MAX] {
        let write = nv_request(NV_WRITE_EXT, item, 1);
        assert_eq!(verdict(&write), Ok(()), "item {item}");
        assert_eq!(verdict(&wrap_v2(&write)), Ok(()), "item {item}");
    }
    // A read of the IMEI item is a read.
    let read = nv_request(NV_READ_EXT, IMEI_NV_ITEM, 0);
    assert_eq!(verdict(&read), Ok(()));
    assert_eq!(verdict(&wrap_v2(&read)), Ok(()));
}

/// An NV extended write too short for an item number, and any NV subsystem command other than
/// the extended read and write, cannot be checked and is refused.
#[test]
fn unreadable_nv_subsystem_commands_are_refused() {
    let refused = |opcode: u8, command: u16| -> Result<(), Refusal> {
        Err(Refusal::UncheckableWrite {
            opcode,
            subsystem: SUBSYS_NV,
            command,
        })
    };
    let [lo, hi] = NV_WRITE_EXT.to_le_bytes();
    assert_eq!(
        verdict(&[0x4B, SUBSYS_NV, lo, hi, 0x26]),
        refused(0x4B, NV_WRITE_EXT)
    );
    // A version 2 request shorter than its 12-byte header has no payload.
    assert_eq!(
        verdict(&[0x80, SUBSYS_NV, lo, hi, 0, 0, 0, 0]),
        refused(0x80, NV_WRITE_EXT)
    );
    for command in [0x0000_u16, 0x0003, 0x0004, 0x00FF, 0xFFFF] {
        let request = nv_request(command, 551, 0);
        assert_eq!(verdict(&request), refused(0x4B, command), "0x{command:04X}");
        assert_eq!(
            verdict(&wrap_v2(&request)),
            refused(0x80, command),
            "0x{command:04X}"
        );
    }
}

/// The EFS2 check reads the payload after the 12-byte header of the version 2 dispatch.
#[test]
fn a_v2_wrapped_efs2_write_is_checked_like_a_plain_one() {
    let refused: Result<(), Refusal> = Err(Refusal::ImeiWrite { opcode: 0x80 });
    let unlink = |path: &str| wrap_v2(&fs_request(SUBSYS_FS, 0x08, &nul(path)));
    assert_eq!(verdict(&unlink("/nv/num/550")), refused);
    assert_eq!(verdict(&unlink("nvm/num/550")), refused);
    assert_eq!(verdict(&unlink("/nv/num/551")), Ok(()));
    let payload = put_payload(b"AB", "/nvm/num/550", 13);
    assert_eq!(
        verdict(&wrap_v2(&fs_request(SUBSYS_FS, 0x26, &payload))),
        refused
    );
    // A version 2 write-side EFS2 request shorter than its header cannot be checked.
    assert_eq!(
        verdict(&[0x80, SUBSYS_FS, 0x08, 0x00, 0, 0]),
        Err(Refusal::UncheckableWrite {
            opcode: 0x80,
            subsystem: SUBSYS_FS,
            command: 0x08,
        })
    );
    // A read-side one passes.
    assert_eq!(verdict(&[0x80, SUBSYS_FS, 0x0F, 0x00]), Ok(()));
}

/// The data of a file WRITE is not read as a path.
#[test]
fn file_data_is_not_read_as_a_path() {
    // WRITE: `4B 13 05 00 | fd | offset | data`.
    let mut request = vec![0x4B, SUBSYS_FS, 0x05, 0x00];
    request.extend_from_slice(&3_i32.to_le_bytes());
    request.extend_from_slice(&0_u32.to_le_bytes());
    request.extend_from_slice(b"/a//b\0");
    assert!(allow::check(&request).is_ok());
}

#[test]
fn the_known_table_is_consistent() {
    let mut opcodes: Vec<u8> = KNOWN.iter().map(|k| k.opcode).collect();
    opcodes.sort_unstable();
    assert_eq!(
        opcodes,
        [
            0x00, 0x1C, 0x1D, 0x27, 0x4B, 0x60, 0x73, 0x7C, 0x7D, 0x80, 0x81, 0x82
        ]
    );
    for entry in KNOWN {
        assert!(!entry.name.is_empty());
        assert!(!entry.purpose.is_empty());
        assert!(entry.header_len >= 1);
        assert_eq!(known_entry(entry.opcode), Some(entry));
    }
}

#[test]
fn every_known_opcode_passes_with_its_header() {
    for entry in KNOWN {
        let mut request = vec![0_u8; entry.header_len.max(4)];
        request[0] = entry.opcode;
        let checked = allow::check(&request);
        assert_eq!(
            checked.map(|c| (c.opcode, c.header_len)),
            Ok((entry.opcode, entry.header_len))
        );
    }
}

#[test]
fn an_unknown_opcode_is_sent_with_an_echo_of_its_first_byte() {
    for opcode in [0x01_u8, 0x0C, 0x26, 0x3B, 0x63, 0x7E, 0xFF] {
        let checked = allow::check(&[opcode, 0, 0, 0, 0, 0, 0, 0]);
        assert_eq!(
            checked.map(|c| (c.name, c.header_len)),
            Ok(("other", 1)),
            "0x{opcode:02X}"
        );
    }
}

#[test]
fn empty_request_is_refused() {
    assert_eq!(allow::check(&[]), Err(Refusal::Empty));
}

#[test]
fn subsystem_dispatch_needs_the_full_header() {
    for opcode in [0x4B_u8, 0x80] {
        assert_eq!(
            allow::check(&[opcode, SUBSYS_FS]),
            Err(Refusal::TooShort {
                opcode,
                needed: 4,
                len: 2
            })
        );
    }
    assert_eq!(
        allow::check(&[0x4B, SUBSYS_MTRACE, 0x01]),
        Err(Refusal::TooShort {
            opcode: 0x4B,
            needed: 4,
            len: 3
        })
    );
}

#[test]
fn stock_subsystem_requests_pass() {
    let [lo, hi] = MTRACE_CLIENT_TABLE.to_le_bytes();
    assert!(allow::check(&[0x4B, SUBSYS_MTRACE, lo, hi, 0x1F, 0, 0, 0]).is_ok());
    let [lo, hi] = QSR4_FILE_OP.to_le_bytes();
    assert!(allow::check(&[0x80, SUBSYS_DIAG_SERV, lo, hi, 0, 0, 0, 0]).is_ok());
}

#[test]
fn log_config_needs_its_eight_byte_header() {
    assert!(allow::check(&[0x73, 0, 0, 0, 0, 0, 0, 0]).is_ok());
    assert_eq!(
        allow::check(&[0x73, 0, 0, 0]),
        Err(Refusal::TooShort {
            opcode: 0x73,
            needed: 8,
            len: 4
        })
    );
}

#[test]
fn refusals_have_readable_messages() {
    let text = Refusal::ImeiWrite { opcode: 0x27 }.to_string();
    assert!(text.contains("0x27") && text.contains("IMEI"));
    assert!(Refusal::Empty.to_string().contains("empty"));
}

#[test]
fn oversize_request_is_refused() {
    let mut request = vec![0x4B, SUBSYS_FS, 0x05, 0x00];
    request.resize(nj_core::MAX_FRAME_LEN.saturating_add(1), 0);
    assert_eq!(
        allow::check(&request),
        Err(Refusal::TooLong {
            opcode: 0x4B,
            len: nj_core::MAX_FRAME_LEN.saturating_add(1),
            limit: nj_core::MAX_FRAME_LEN,
        })
    );
    request.truncate(nj_core::MAX_FRAME_LEN);
    assert!(allow::check(&request).is_ok());
}
