//! Golden frames for the request encoders and reply decoders.
//!
//! The request frames are the bytes that the reference EFS2 reader tool packs for the same
//! calls. The reply frames follow the layouts that tool proved on the reference device (the
//! READ header) and the 36-byte READDIR header that fixes its name offset.

use nj_core::BridgeError;
use nj_efs2::Efs2Path;
use nj_efs2::wire::{self, EntryType, Op};

use crate::fake::{NAS, UE_USAGE, hex};

type TestResult = Result<(), Box<dyn std::error::Error>>;

// Recorded on the reference device (SM8750, 2026-11-24): the 40-byte HELLO and its reply.
const HELLO_REQ: &str =
    "4b130000000010000000100000001000000010000000100000001000010000000100000001000000ffffffff";
const HELLO_REP_RECORDED: &str = "070031007e012c004b130000000010000000100000001000000010000000100000001000010000000100000001000000000000007e";
// Recorded: the old 32-byte HELLO is refused with DIAG error 0x15 (bad length).
const HELLO32_REP_RECORDED: &str = "070016007e011100154b1300001e000000000010001e0000007e";
// Recorded: OPENDIR without a session fails with errno 0x40000007; after HELLO it opens.
const OPENDIR_GRR_REQ: &str =
    "4b130b002f6e762f6974656d5f66696c65732f6d6f64656d2f676572616e2f67727200";
const OPENDIR_REP_NO_SESSION: &str = "070011007e010c004b130b0000000000070000407e";
const OPENDIR_REP_RECORDED: &str = "070011007e010c004b130b0001000000000000007e";
// Recorded READDIR replies of /nv/item_files/modem/geran/grr and of /.
const READDIR_REP_REGULAR: &str = "070047007e0142004b130c0001000000010000000000000000000000a481000001000000d1f1ff6ad1f1ff6ad1f1ff6a66616b655f62735f646574656374696f6e5f656e61626c6564007e";
const READDIR_REP_ITEM: &str = "07004b007e0146004b130c000100000002000000000000000f000000ffe100000100000000000000000000000000000066616b655f6274735f63656c6c5f62617272696e675f656e61626c6564007e";
const READDIR_REP_DIR: &str = "070032007e012d004b130c0001000000010000000000000001000000ff41000003000000803dd512803dd512803dd5122e656673007e";
// Recorded STAT replies: an item file of 1 byte, and a missing path (errno 2).
const STAT_REP_ITEM: &str =
    "070025007e0120004b130f0000000000ffe1000001000000000000000000000000000000000000007e";
const STAT_REP_MISSING: &str =
    "070025007e0120004b130f00020000000000000000000000000000000000000000000000000000007e";
// Recorded OPEN, READ and CLOSE of a 1-byte item file holding 01.
const READ_REQ_RECORDED: &str = "4b130400000000004000000000000000";
const OPEN_REP_RECORDED: &str = "070011007e010c004b13020000000000000000007e";
const READ_REP_RECORDED: &str = "07001a007e0115004b13040000000000000000000100000000000000017e";
const CLOSE_REP_RECORDED: &str = "07000d007e0108004b130300000000007e";
const OPEN_REP_MISSING_RECORDED: &str = "070011007e010c004b130200ffffffff020000007e";
const OPEN_REQ: &str = "4b13020000000000000000002f6e762f6974656d5f66696c65732f6d6f64656d2f6d6d6f64652f75655f75736167655f73657474696e6700";
const READ_REQ: &str = "4b130400030000000001000000000000";
const CLOSE_REQ: &str = "4b13030003000000";
const OPENDIR_REQ: &str = "4b130b002f6e762f6974656d5f66696c65732f6d6f64656d2f6e617300";
const READDIR_REQ: &str = "4b130c000700000001000000";
const CLOSEDIR_REQ: &str = "4b130d0007000000";
const STAT_REQ: &str = "4b130f002f6e762f6974656d5f66696c65732f6d6f64656d2f6d6d6f64652f75655f75736167655f73657474696e6700";

const OPEN_REP_WRAPPED: &str = "070011007e010c004b13020003000000000000007e";
const OPEN_REP_ENOENT: &str = "4b130200ffffffff02000000";
const READ_REP: &str = "4b1304000300000000000000010000000000000000";
const CLOSE_REP: &str = "4b13030000000000";
const OPENDIR_REP: &str = "4b130b000700000000000000";
const READDIR_REP1: &str = "4b130c0007000000010000000000000000000000a48100005a020000111111112222222233333333616c6c6f7765645f6373675f6c69737400";
const READDIR_REP2: &str = "4b130c0007000000020000000000000000000000a481000088000000111111112222222233333333636e5f6f6f735f6c6f775f7077725f6374726c5f696e666f00";
const READDIR_END: &str =
    "4b130c0007000000030000000000000000000000a48100000000000011111111222222223333333300";
const CLOSEDIR_REP: &str = "4b130d0000000000";
const STAT_REP: &str = "4b130f0000000000a48100000100000001000000111111112222222233333333";

fn bytes(text: &str) -> Result<Vec<u8>, Box<dyn std::error::Error>> {
    hex(text).ok_or_else(|| "bad hex in a golden frame".into())
}

// --- Requests ---------------------------------------------------------------------------

#[test]
fn every_request_starts_with_dispatch_subsystem_and_le_opcode() -> TestResult {
    let path = Efs2Path::parse(UE_USAGE)?;
    let frames = [
        (Op::Hello, wire::encode_hello()),
        (Op::Open, wire::encode_open_read_only(&path)),
        (Op::Read, wire::encode_read(3, 256, 0)),
        (Op::Close, wire::encode_close(3)),
        (Op::Opendir, wire::encode_opendir(&path)),
        (Op::Readdir, wire::encode_readdir(7, 1)),
        (Op::Closedir, wire::encode_closedir(7)),
        (Op::Stat, wire::encode_stat(&path)),
    ];
    for (op, frame) in frames {
        let [lo, hi] = op.code().to_le_bytes();
        assert!(frame.starts_with(&[0x4B, 0x13, lo, hi]), "{}", op.name());
    }
    Ok(())
}

#[test]
fn opcodes_match_the_efs2_subsystem() {
    let codes: Vec<u16> = Op::ALL.iter().map(|op| op.code()).collect();
    assert_eq!(codes, vec![0x00, 0x02, 0x03, 0x04, 0x0B, 0x0C, 0x0D, 0x0F]);
    for op in Op::ALL {
        assert_eq!(Op::from_code(op.code()), Some(op));
    }
}

#[test]
fn hello_is_the_recorded_40_byte_form_and_its_reply_decodes() -> TestResult {
    let frame = wire::encode_hello();
    assert_eq!(frame, bytes(HELLO_REQ)?);
    assert_eq!(frame.len(), 44);
    assert_eq!(wire::HELLO_PAYLOAD_LEN, 40);
    wire::decode_hello(&bytes(HELLO_REP_RECORDED)?)?;
    Ok(())
}

#[test]
fn the_recorded_short_hello_refusal_is_not_a_reply() -> TestResult {
    // The DIAG error 0x15 repeats the refused request, so its echo must not count.
    assert!(wire::decode_hello(&bytes(HELLO32_REP_RECORDED)?).is_err());
    Ok(())
}

#[test]
fn recorded_opendir_frames_decode() -> TestResult {
    let path = Efs2Path::parse("/nv/item_files/modem/geran/grr")?;
    assert_eq!(wire::encode_opendir(&path), bytes(OPENDIR_GRR_REQ)?);
    let opened_raw = bytes(OPENDIR_REP_RECORDED)?;
    let opened = wire::decode_opendir(&opened_raw)?;
    assert_eq!((opened.dirp, opened.errno), (1, 0));
    let refused_raw = bytes(OPENDIR_REP_NO_SESSION)?;
    let refused = wire::decode_opendir(&refused_raw)?;
    assert_eq!(refused.errno, 0x4000_0007);
    Ok(())
}

#[test]
fn recorded_readdir_replies_give_file_item_and_directory_entries() -> TestResult {
    let regular_raw = bytes(READDIR_REP_REGULAR)?;
    let regular = wire::decode_readdir(&regular_raw)?;
    assert_eq!((regular.dirp, regular.seq, regular.errno), (1, 1, 0));
    assert_eq!(regular.entry_type, EntryType::File);
    assert_eq!((regular.mode, regular.size), (0x81A4, 1));
    assert_eq!(regular.name, b"fake_bs_detection_enabled");

    let item_raw = bytes(READDIR_REP_ITEM)?;

    let item = wire::decode_readdir(&item_raw)?;
    assert_eq!(item.seq, 2);
    assert_eq!(item.entry_type, EntryType::ItemFile);
    assert!(item.entry_type.is_regular_file());
    assert_eq!((item.mode, item.size), (0xE1FF, 1));
    assert_eq!(item.name, b"fake_bts_cell_barring_enabled");

    let dir_raw = bytes(READDIR_REP_DIR)?;

    let dir = wire::decode_readdir(&dir_raw)?;
    assert_eq!(dir.entry_type, EntryType::Directory);
    assert_eq!(dir.mode, 0x41FF);
    assert_eq!(dir.name, b".efs");
    Ok(())
}

#[test]
fn recorded_stat_replies_decode() -> TestResult {
    let item_raw = bytes(STAT_REP_ITEM)?;
    let item = wire::decode_stat(&item_raw)?;
    assert_eq!(
        (item.errno, item.mode, item.size, item.nlink),
        (0, 0xE1FF, 1, 0)
    );
    let missing_raw = bytes(STAT_REP_MISSING)?;
    let missing = wire::decode_stat(&missing_raw)?;
    assert_eq!(missing.errno, wire::ENOENT);
    Ok(())
}

#[test]
fn recorded_open_read_close_of_an_item_file_give_its_byte() -> TestResult {
    assert_eq!(wire::encode_read(0, 64, 0), bytes(READ_REQ_RECORDED)?);
    let open_raw = bytes(OPEN_REP_RECORDED)?;
    let open = wire::decode_open(&open_raw)?;
    assert_eq!((open.fd, open.errno), (0, 0));
    let read_raw = bytes(READ_REP_RECORDED)?;
    let read = wire::decode_read(&read_raw, 64)?;
    assert_eq!((read.fd, read.offset, read.errno), (0, 0, 0));
    assert_eq!(read.data, &[0x01][..]);
    assert_eq!(
        wire::decode_close(&bytes(CLOSE_REP_RECORDED)?, Op::Close)?,
        0
    );
    let missing_raw = bytes(OPEN_REP_MISSING_RECORDED)?;
    let missing = wire::decode_open(&missing_raw)?;
    assert_eq!((missing.fd, missing.errno), (-1, wire::ENOENT));
    Ok(())
}

#[test]
fn open_request_is_read_only_flag_mode_and_nul_terminated_path() -> TestResult {
    let path = Efs2Path::parse(UE_USAGE)?;
    let frame = wire::encode_open_read_only(&path);
    assert_eq!(frame, bytes(OPEN_REQ)?);
    assert_eq!(frame.get(4..8), Some(&[0u8, 0, 0, 0][..]));
    assert_eq!(frame.last(), Some(&0));
    assert_eq!(wire::O_RDONLY, 0);
    Ok(())
}

#[test]
fn read_close_and_directory_requests_match_the_reference_tool() -> TestResult {
    let nas = Efs2Path::parse(NAS)?;
    let item = Efs2Path::parse(UE_USAGE)?;
    assert_eq!(wire::encode_read(3, 256, 0), bytes(READ_REQ)?);
    assert_eq!(wire::encode_close(3), bytes(CLOSE_REQ)?);
    assert_eq!(wire::encode_opendir(&nas), bytes(OPENDIR_REQ)?);
    assert_eq!(wire::encode_readdir(7, 1), bytes(READDIR_REQ)?);
    assert_eq!(wire::encode_closedir(7), bytes(CLOSEDIR_REQ)?);
    assert_eq!(wire::encode_stat(&item), bytes(STAT_REQ)?);
    assert_eq!(wire::READ_CHUNK, 256);
    Ok(())
}

// --- Echo location ----------------------------------------------------------------------

#[test]
fn payload_starts_after_the_echo_behind_reply_wrappers() -> TestResult {
    let reply = bytes(OPEN_REP_WRAPPED)?;
    let payload = wire::payload(&reply, Op::Open)?;
    assert_eq!(payload.get(..8), Some(&[3u8, 0, 0, 0, 0, 0, 0, 0][..]));
    let open = wire::decode_open(&reply)?;
    assert_eq!((open.fd, open.errno), (3, 0));
    Ok(())
}

#[test]
fn payload_starts_after_the_echo_at_offset_zero() -> TestResult {
    let reply = bytes(CLOSE_REP)?;
    assert_eq!(wire::payload(&reply, Op::Close)?, &[0u8, 0, 0, 0][..]);
    Ok(())
}

#[test]
fn echo_of_another_opcode_is_not_taken() -> TestResult {
    let reply = bytes(CLOSE_REP)?;
    assert!(matches!(
        wire::payload(&reply, Op::Closedir),
        Err(BridgeError::Malformed { .. })
    ));
    Ok(())
}

#[test]
fn echo_past_the_search_window_is_not_taken() -> TestResult {
    let mut reply = vec![0u8; wire::ECHO_SEARCH_WINDOW.saturating_add(1)];
    reply.extend_from_slice(&bytes(CLOSE_REP)?);
    assert!(wire::payload(&reply, Op::Close).is_err());
    // At the last position inside the window it is still found.
    let mut reply = vec![0u8; wire::ECHO_SEARCH_WINDOW];
    reply.extend_from_slice(&bytes(CLOSE_REP)?);
    assert!(wire::payload(&reply, Op::Close).is_ok());
    Ok(())
}

#[test]
fn diag_error_response_that_repeats_the_request_is_not_a_reply() -> TestResult {
    for code in wire::DIAG_ERROR_CODES {
        let mut reply = vec![code];
        reply.extend_from_slice(&bytes(OPEN_REQ)?);
        assert!(
            matches!(
                wire::decode_open(&reply),
                Err(BridgeError::Malformed { .. })
            ),
            "code {code:#04x}"
        );
    }
    Ok(())
}

#[test]
fn reply_longer_than_the_frame_limit_is_refused() {
    let mut reply = Op::Close.header().to_vec();
    reply.resize(wire::MAX_REPLY_LEN.saturating_add(1), 0);
    assert!(matches!(
        wire::payload(&reply, Op::Close),
        Err(BridgeError::TooLong { .. })
    ));
}

#[test]
fn empty_reply_is_refused() {
    assert!(wire::payload(&[], Op::Hello).is_err());
    assert!(wire::decode_hello(&[]).is_err());
}

// --- OPEN, READ, CLOSE ------------------------------------------------------------------

#[test]
fn open_of_a_missing_path_returns_errno_2() -> TestResult {
    let open_raw = bytes(OPEN_REP_ENOENT)?;
    let open = wire::decode_open(&open_raw)?;
    assert_eq!((open.fd, open.errno), (-1, wire::ENOENT));
    assert_eq!(wire::ENOENT, 2);
    Ok(())
}

#[test]
fn open_reply_with_negative_fd_and_no_errno_is_malformed() {
    let reply = crate::fake::reply(Op::Open, &[-1, 0]);
    assert!(matches!(
        wire::decode_open(&reply),
        Err(BridgeError::Malformed { .. })
    ));
}

#[test]
fn read_reply_is_16_byte_header_then_data() -> TestResult {
    let raw = bytes(READ_REP)?;
    let read = wire::decode_read(&raw, 256)?;
    assert_eq!((read.fd, read.offset, read.errno), (3, 0, 0));
    assert_eq!(read.data, &[0x00][..]);
    Ok(())
}

#[test]
fn read_reply_with_more_bytes_than_requested_is_malformed() {
    let mut reply = crate::fake::reply(Op::Read, &[3, 0, 5, 0]);
    reply.extend_from_slice(&[1, 2, 3, 4, 5]);
    assert!(matches!(
        wire::decode_read(&reply, 4),
        Err(BridgeError::Malformed { .. })
    ));
}

#[test]
fn read_reply_with_less_data_than_its_count_is_truncated() {
    let mut reply = crate::fake::reply(Op::Read, &[3, 0, 8, 0]);
    reply.extend_from_slice(&[1, 2, 3]);
    assert!(matches!(
        wire::decode_read(&reply, 256),
        Err(BridgeError::Truncated { .. })
    ));
}

#[test]
fn read_reply_bytes_after_the_data_are_ignored() -> TestResult {
    let mut reply = crate::fake::reply(Op::Read, &[3, 0, 2, 0]);
    reply.extend_from_slice(&[0xAA, 0xBB, 0x7E]);
    assert_eq!(wire::decode_read(&reply, 256)?.data, &[0xAA, 0xBB][..]);
    Ok(())
}

#[test]
fn read_reply_with_errno_has_no_data() -> TestResult {
    // A huge count next to an errno must not be trusted.
    let reply = crate::fake::reply(Op::Read, &[3, 0, 0xFFFF_FFFF, 5]);
    let read = wire::decode_read(&reply, 256)?;
    assert_eq!(read.errno, 5);
    assert!(read.data.is_empty());
    Ok(())
}

#[test]
fn close_and_closedir_replies_return_the_errno() -> TestResult {
    assert_eq!(wire::decode_close(&bytes(CLOSE_REP)?, Op::Close)?, 0);
    assert_eq!(wire::decode_close(&bytes(CLOSEDIR_REP)?, Op::Closedir)?, 0);
    let failed = crate::fake::reply(Op::Close, &[9]);
    assert_eq!(wire::decode_close(&failed, Op::Close)?, 9);
    assert!(wire::decode_close(&bytes(CLOSE_REP)?, Op::Read).is_err());
    Ok(())
}

// --- Directories and STAT ---------------------------------------------------------------

#[test]
fn opendir_reply_is_handle_then_errno() -> TestResult {
    let open_raw = bytes(OPENDIR_REP)?;
    let open = wire::decode_opendir(&open_raw)?;
    assert_eq!((open.dirp, open.errno), (7, 0));
    Ok(())
}

#[test]
fn readdir_names_start_after_the_36_byte_header() -> TestResult {
    let first_raw = bytes(READDIR_REP1)?;
    let first = wire::decode_readdir(&first_raw)?;
    assert_eq!(first.name, b"allowed_csg_list");
    assert_eq!((first.dirp, first.seq, first.errno), (7, 1, 0));
    assert_eq!(first.entry_type, EntryType::File);
    assert_eq!(first.size, 602);
    assert_eq!(wire::check_entry_name(first.name)?, "allowed_csg_list");

    let second_raw = bytes(READDIR_REP2)?;
    let second = wire::decode_readdir(&second_raw)?;
    assert_eq!(second.name, b"cn_oos_low_pwr_ctrl_info");
    assert_eq!(second.size, 136);
    Ok(())
}

#[test]
fn reference_tool_name_offset_reads_time_fields_as_leading_garbage() -> TestResult {
    // The tool reads the name 24 bytes after the echo. That lands on the three time fields,
    // which is the leading garbage it printed. The decoder starts at byte 36.
    let reply = bytes(READDIR_REP1)?;
    let after_echo = wire::payload(&reply, Op::Readdir)?;
    let tool_name = after_echo.get(24..).unwrap_or_default();
    assert!(!tool_name.starts_with(b"allowed_csg_list"));
    assert_eq!(tool_name.get(12..28), Some(&b"allowed_csg_list"[..]));
    assert_eq!(wire::READDIR_HEADER_LEN, 36);
    Ok(())
}

#[test]
fn readdir_end_of_directory_has_an_empty_name() -> TestResult {
    let raw = bytes(READDIR_END)?;
    let end = wire::decode_readdir(&raw)?;
    assert!(end.name.is_empty());
    assert_eq!(end.errno, 0);
    Ok(())
}

#[test]
fn readdir_name_without_nul_ends_at_the_reply_end() -> TestResult {
    let mut reply = Op::Readdir.header().to_vec();
    reply.extend_from_slice(&crate::fake::readdir_fields(7, 1, 0, 0, 4));
    reply.extend_from_slice(b"abc");
    assert_eq!(wire::decode_readdir(&reply)?.name, b"abc");
    Ok(())
}

#[test]
fn readdir_name_longer_than_the_limit_is_refused() {
    let long = vec![b'a'; nj_efs2::path::MAX_NAME_LEN.saturating_add(1)];
    let reply = crate::fake::readdir_reply(7, 1, 0, 0, &long);
    assert!(matches!(
        wire::decode_readdir(&reply),
        Err(BridgeError::TooLong { .. })
    ));
}

#[test]
fn entry_types_map_and_unknown_codes_stay_unknown() {
    assert_eq!(EntryType::from_code(0), EntryType::File);
    assert_eq!(EntryType::from_code(1), EntryType::Directory);
    assert_eq!(EntryType::from_code(2), EntryType::Link);
    assert_eq!(EntryType::from_code(3), EntryType::ImmovableFile);
    assert_eq!(EntryType::from_code(0x0F), EntryType::ItemFile);
    assert_eq!(EntryType::from_code(9), EntryType::Unknown(9));
    assert!(!EntryType::Unknown(9).is_regular_file());
    assert!(!EntryType::Link.is_regular_file());
    assert!(EntryType::ImmovableFile.is_regular_file());
}

#[test]
fn entry_names_that_are_not_path_components_are_refused() {
    let names: [&[u8]; 8] = [
        b"",
        b".",
        b"..",
        b"a/b",
        b"a\\b",
        b"a b",
        b"\x01x",
        b"\xff\xfe",
    ];
    for bad in names {
        assert!(wire::check_entry_name(bad).is_err(), "{bad:?}");
    }
}

#[test]
fn stat_reply_fields_decode_in_order() -> TestResult {
    let stat_raw = bytes(STAT_REP)?;
    let stat = wire::decode_stat(&stat_raw)?;
    assert_eq!(stat.errno, 0);
    assert_eq!(stat.mode, 0o100644);
    assert_eq!((stat.size, stat.nlink), (1, 1));
    assert_eq!(
        (stat.atime, stat.mtime, stat.ctime),
        (0x1111_1111, 0x2222_2222, 0x3333_3333)
    );
    Ok(())
}

#[test]
fn every_short_reply_is_truncated_not_a_panic() -> TestResult {
    let full = [
        (Op::Open, bytes(OPEN_REP_ENOENT)?),
        (Op::Read, bytes(READ_REP)?),
        (Op::Close, bytes(CLOSE_REP)?),
        (Op::Opendir, bytes(OPENDIR_REP)?),
        (Op::Readdir, bytes(READDIR_REP1)?),
        (Op::Stat, bytes(STAT_REP)?),
    ];
    for (op, reply) in full {
        let header_end = match op {
            Op::Open | Op::Opendir => 12,
            Op::Read => 20,
            Op::Close => 8,
            Op::Readdir => 40,
            _ => 32,
        };
        for cut in 4..header_end {
            let short = reply.get(..cut).unwrap_or_default();
            let result = match op {
                Op::Open => wire::decode_open(short).map(|_| ()),
                Op::Read => wire::decode_read(short, 256).map(|_| ()),
                Op::Close => wire::decode_close(short, Op::Close).map(|_| ()),
                Op::Opendir => wire::decode_opendir(short).map(|_| ()),
                Op::Readdir => wire::decode_readdir(short).map(|_| ()),
                _ => wire::decode_stat(short).map(|_| ()),
            };
            assert!(
                matches!(result, Err(BridgeError::Truncated { .. })),
                "{} cut at {cut}",
                op.name()
            );
        }
    }
    Ok(())
}
