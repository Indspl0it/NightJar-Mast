//! Fuzzes the DIAG reply path: echo location, the identity parsers and the allow-list check.
//!
//! Input layout: byte 0 picks the echo length (1 to 8 bytes), the next bytes are the echo,
//! and the rest is the reply from the modem. No input may panic.
//!
//! Run from `crates/nj-diag` with the dictionary, so the fuzzer builds EFS2 and NV requests:
//! `cargo +nightly fuzz run diag_reply -- -dict=fuzz/diag_reply.dict -max_total_time=60`.
#![no_main]

use libfuzzer_sys::fuzz_target;
use nj_diag::allow;
use nj_diag::cmd::info::{parse_ext_build_id, parse_verno};
use nj_diag::cmd::reply::{ECHO_SEARCH_WINDOW, Located, locate, unwrap_reply};

/// The NV item that holds the IMEI.
const IMEI_ITEM: u16 = 550;
/// The numbered NV folders that hold the IMEI item.
const NV_ROOTS: [&[&[u8]]; 2] = [&[b"nv", b"num"], &[b"nvm"]];
/// The EFS2 commands that change one file, with the offset of the path in the payload:
/// UNLINK at 0; MKDIR and CHMOD at 2; TRUNCATE at 6; CHOWN and a writable OPEN at 8.
const FS_ITEM_WRITES: [(u16, usize); 6] = [
    (0x08, 0),
    (0x09, 2),
    (0x12, 2),
    (0x28, 6),
    (0x1E, 8),
    (0x02, 8),
];
/// The EFS2 commands that change a folder and all below it: RMDIR at 0, DELTREE at 2.
const FS_TREE_WRITES: [(u16, usize); 2] = [(0x0A, 0), (0x25, 2)];
/// EFS2 RENAME: two paths, both folder targets.
const FS_RENAME: u16 = 0x0E;
/// EFS2 SYMLINK: link text, then the link.
const FS_SYMLINK: u16 = 0x06;
/// EFS2 PUT: 14 fixed bytes, `data_length` bytes of data, then the path.
const FS_PUT: u16 = 0x26;

/// The text before the first NUL, or the whole slice when there is none.
fn text(bytes: &[u8]) -> &[u8] {
    let end = bytes.iter().position(|&b| b == 0).unwrap_or(bytes.len());
    bytes.get(..end).unwrap_or_default()
}

/// The bytes after the first NUL, if there is one.
fn after_text(bytes: &[u8]) -> Option<&[u8]> {
    let end = bytes.iter().position(|&b| b == 0)?;
    bytes.get(end.checked_add(1)?..)
}

/// `path` resolved by text from the folder `base` (from the root when `path` starts with `/`).
fn resolve<'a>(mut base: Vec<&'a [u8]>, path: &'a [u8]) -> Vec<&'a [u8]> {
    if path.first() == Some(&b'/') {
        base.clear();
    }
    for part in path.split(|&b| b == b'/') {
        if part == b".." {
            base.pop();
        } else if !part.is_empty() && part != b"." {
            base.push(part);
        }
    }
    base
}

/// True when the path part is the IMEI item number: digits `550` with optional leading zeros and
/// an optional `_` suffix.
fn is_item_part(part: &[u8]) -> bool {
    let stem = part.split(|&b| b == b'_').next().unwrap_or_default();
    let digits = match stem.iter().position(|&b| b != b'0') {
        Some(first) => stem.get(first..).unwrap_or_default(),
        None => return false,
    };
    digits == b"550"
}

/// True when the resolved path names the IMEI item below a numbered NV folder.
fn names_item(parts: &[&[u8]]) -> bool {
    NV_ROOTS.iter().any(|&root| {
        parts.starts_with(root)
            && parts
                .get(root.len()..)
                .unwrap_or_default()
                .iter()
                .any(|part| is_item_part(part))
    })
}

/// True when the resolved path is the root, an ancestor of a numbered NV folder, or inside one.
fn touches_tree(parts: &[&[u8]]) -> bool {
    NV_ROOTS
        .iter()
        .any(|&root| root.starts_with(parts) || parts.starts_with(root))
}

/// The path of a PUT payload, read the way the modem reads it.
fn put_path(payload: &[u8]) -> Option<&[u8]> {
    let data_len = usize::try_from(u32::from_le_bytes(*payload.first_chunk::<4>()?)).ok()?;
    let start = data_len.checked_add(14)?;
    Some(text(payload.get(start..)?))
}

/// The IMEI property: no request whose write target can reach item 550 passes the check. File
/// data that spells the item path is not a target and may pass.
fn assert_no_imei_write_passes(data: &[u8]) {
    if !allow::allows(data) {
        return;
    }
    if let Some((&0x27, rest)) = data.split_first() {
        let item = rest.first_chunk::<2>().map(|b| u16::from_le_bytes(*b));
        assert_ne!(item, Some(IMEI_ITEM), "an NV write of the IMEI passed");
    }
    let Some((&[opcode, subsystem, lo, hi], rest)) = data.split_first_chunk::<4>() else {
        return;
    };
    // The payload follows the 4-byte header (0x4B) or the 12-byte version 2 header (0x80).
    let payload = match opcode {
        0x4B => rest,
        0x80 => data.get(12..).unwrap_or_default(),
        _ => return,
    };
    let command = u16::from_le_bytes([lo, hi]);
    if subsystem == 0x30 && command != 0x0001 {
        let item = payload.first_chunk::<2>().map(|b| u16::from_le_bytes(*b));
        assert_ne!(item, Some(IMEI_ITEM), "an NV write of the IMEI passed");
    }
    if subsystem != 0x13 && subsystem != 0x3E {
        return;
    }
    let read_only_open = command == 0x02 && payload.first_chunk::<4>() == Some(&[0; 4]);
    for &(code, offset) in &FS_ITEM_WRITES {
        if command == code && !read_only_open {
            let target = text(payload.get(offset..).unwrap_or_default());
            let parts = resolve(Vec::new(), target);
            assert!(!names_item(&parts), "an EFS2 write of the IMEI passed");
        }
    }
    if command == FS_PUT {
        let target = put_path(payload).unwrap_or_default();
        let parts = resolve(Vec::new(), target);
        assert!(!names_item(&parts), "an EFS2 PUT of the IMEI passed");
    }
    for &(code, offset) in &FS_TREE_WRITES {
        if command == code {
            let target = text(payload.get(offset..).unwrap_or_default());
            let parts = resolve(Vec::new(), target);
            assert!(
                !touches_tree(&parts),
                "an EFS2 folder delete of the IMEI passed"
            );
        }
    }
    let first = resolve(Vec::new(), text(payload));
    let second_raw = after_text(payload).map(text).unwrap_or_default();
    let second = resolve(Vec::new(), second_raw);
    if command == FS_RENAME {
        assert!(
            !touches_tree(&first) && !touches_tree(&second),
            "an EFS2 move of the IMEI folder passed"
        );
    }
    if command == FS_SYMLINK {
        let folder = second
            .split_last()
            .map(|(_, folder)| folder.to_vec())
            .unwrap_or_default();
        let link_text = text(payload);
        let pointed = resolve(folder, link_text);
        assert!(
            !touches_tree(&second) && !touches_tree(&pointed),
            "an EFS2 link to the IMEI folder passed"
        );
        // A relative link can be moved later, so its text must not leave its folder or name
        // a part of the numbered NV tree.
        if link_text.first() != Some(&b'/') {
            let risky = link_text.split(|&b| b == b'/').any(|part| {
                part == b".."
                    || NV_ROOTS
                        .iter()
                        .any(|root| root.iter().any(|&name| name == part))
                    || is_item_part(part)
            });
            assert!(
                !risky,
                "a movable relative link into the IMEI folder passed"
            );
        }
    }
}

fuzz_target!(|data: &[u8]| {
    // The outbound check sees the whole input as a request, and no IMEI write passes it.
    let _ = allow::check(data);
    assert_no_imei_write_passes(data);
    // The parsers see the whole input as a response.
    let _ = parse_verno(data);
    let _ = parse_ext_build_id(data);

    let Some((&selector, rest)) = data.split_first() else {
        return;
    };
    let echo_len = usize::from(selector % 8) + 1;
    let Some((echo, reply)) = rest.split_at_checked(echo_len) else {
        return;
    };

    if let Ok(body) = unwrap_reply(reply) {
        assert!(body.len() <= reply.len());
    }
    match locate(reply, echo) {
        Ok(Located::Response { bytes, offset }) => {
            assert!(bytes.starts_with(echo));
            assert!(offset <= reply.len());
            assert!(bytes.len() <= reply.len() - offset);
            // A found echo starts at most this far into the body: 8 bytes of wrappers plus
            // the search window.
            assert!(offset < 8 + ECHO_SEARCH_WINDOW);
            let _ = parse_verno(bytes);
            let _ = parse_ext_build_id(bytes);
        }
        Ok(Located::Rejected { code }) => {
            assert!([0x13, 0x14, 0x15, 0x18].contains(&code));
        }
        Ok(Located::Unrelated) | Err(_) => {}
    }
});
