//! `KIND_DECODE_CAPTURE`: decodes a modem log capture (QMDL) that the app put in its own folder.
//!
//! The decode itself is [`nj_hdlc::capture::decode_capture`] with the decoders and normalizers
//! that the live DIAG log path uses (the `mdlog` transport entries of the registry), so there is
//! one decoder for each frame type. This file only checks the path, reads the file, writes the
//! events and answers.
//!
//! What the command may touch:
//!
//! * It reads one input file and writes one output file next to it (`<input>.events`). Nothing
//!   else.
//! * The input path must be a plain file (no `..`; a link is followed and its target checked) in the folder `no_backup/replay_decode`
//!   of an app data folder under `/data/user/` or `/data/data/`, and be owned by the app user
//!   (the user in `NJ_APP_UID` when it is set, else any app user from 10000).
//! * The folder is opened once and every later step (open the input, remove old output, create the
//!   temporary file, rename it) goes through that open folder, never through the path again. The
//!   app owns the folder, so it can swap a path for a link between two steps; an open folder and
//!   `O_NOFOLLOW` leave it nothing to swap.
//! * The output file gets the owner of the input file, so the app can read and delete it.
//!
//! A PCAP or PCAPNG file is refused (`format_not_supported`): it holds packets, not DIAG frames.
//! The output is a list of length-delimited `NormalizedEvent` messages, which the app's replay
//! reads as it reads any event file.

use std::ffi::OsString;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::os::fd::{AsRawFd, OwnedFd};
use std::os::unix::fs::MetadataExt;
use std::path::{Component, Path, PathBuf};

use rustix::fs::{AtFlags, FileType, Mode, OFlags};

use nj_core::{Decoder, Normalize};
use nj_hdlc::capture::{
    CaptureError, CaptureStats, MAX_CAPTURE_BYTES, decode_capture, looks_like_packet_capture,
};
use nj_proto::v1::{DecodeCapturePayload, DecodeCaptureResult, NormalizedEvent};
use prost::Message;

use super::Registry;

/// The transport whose decoders and clock the offline decode uses.
const TRANSPORT: &str = "mdlog";

/// Largest request payload. The message holds one path and one number.
const MAX_PAYLOAD_BYTES: usize = 1024;

/// Longest input path in bytes.
const MAX_PATH_BYTES: usize = 512;

/// The event limit for `max_events` 0.
const DEFAULT_MAX_EVENTS: u32 = 2_000_000;

/// The most bytes of events that one run writes.
const MAX_OUTPUT_BYTES: usize = 128 * 1024 * 1024;

/// The folder parts that the input path must end with, before the file name.
const FOLDER_TAIL: [&str; 2] = ["no_backup", "replay_decode"];

/// The first UID of an app user (`AID_APP_START`).
const FIRST_APP_UID: u32 = 10_000;

/// The suffix of the output file.
const OUTPUT_SUFFIX: &str = ".events";

/// The suffix of the temporary output file.
const TEMP_SUFFIX: &str = ".events.tmp";

/// This file registers no component: the IPC handler calls [`run`].
pub(crate) fn register(_registry: &mut Registry) {}

/// Why a command was not done. `code` goes into the `CommandResult`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Failure {
    /// True when the request was refused, false for an error while it ran.
    pub(crate) refused: bool,
    /// The short error code.
    pub(crate) code: &'static str,
}

const fn refused(code: &'static str) -> Failure {
    Failure {
        refused: true,
        code,
    }
}

const fn failed(code: &'static str) -> Failure {
    Failure {
        refused: false,
        code,
    }
}

/// Runs one decode command. The app owns Research mode and decides when to ask. Returns the
/// encoded `DecodeCaptureResult`.
pub(crate) fn run(payload: &[u8]) -> Result<Vec<u8>, Failure> {
    if payload.len() > MAX_PAYLOAD_BYTES {
        return Err(refused("payload_too_large"));
    }
    let request =
        DecodeCapturePayload::decode(payload).map_err(|_| refused("payload_invalid"))?;
    let input = check_input_path(&request.input_path, app_uid())?;
    let max_events = match request.max_events {
        0 => DEFAULT_MAX_EVENTS,
        value => value.min(DEFAULT_MAX_EVENTS),
    };
    let opened = open_input(&input, app_uid())?;
    let bytes = read_capture(opened.file)?;
    if looks_like_packet_capture(&bytes) {
        return Err(refused("format_not_supported"));
    }
    let (events, stats) = decode(&bytes, u64::from(max_events))?;
    let output = output_path(&input);
    write_output(&opened.dir, &opened.name, &events, opened.uid, opened.gid)?;
    let result = DecodeCaptureResult {
        output_path: output.to_string_lossy().into_owned(),
        frames: stats.frames,
        dropped_frames: stats.dropped_frames,
        records: stats.records,
        events: stats.events,
        truncated: stats.truncated,
    };
    Ok(result.encode_to_vec())
}

/// The UID of the app, from the launcher, when known.
fn app_uid() -> Option<u32> {
    std::env::var(super::wiring_ipc::APP_UID_ENV)
        .ok()
        .and_then(|text| text.trim().parse().ok())
}

/// Checks the input path and returns its canonical form. See the file description for the rules.
///
/// The shape is checked on the canonical path, because `/data/user/0` is a link to `/data/data`
/// on Android. A file that is a link is followed to its target, and the target must pass the same
/// checks, so a link can never lead out of an app replay folder.
fn check_input_path(text: &str, app_uid: Option<u32>) -> Result<PathBuf, Failure> {
    if text.is_empty() || text.len() > MAX_PATH_BYTES || text.contains('\0') {
        return Err(refused("path_refused"));
    }
    let given = PathBuf::from(text);
    if !given.is_absolute() || given.components().any(|part| part == Component::ParentDir) {
        return Err(refused("path_refused"));
    }
    let real = fs::canonicalize(&given).map_err(|_| refused("path_refused"))?;
    if !path_shape_ok(&real) {
        return Err(refused("path_refused"));
    }
    let meta = fs::symlink_metadata(&real).map_err(|_| refused("path_refused"))?;
    if !meta.file_type().is_file() {
        return Err(refused("path_refused"));
    }
    if !owner_allowed(meta.uid(), app_uid) {
        return Err(refused("path_refused"));
    }
    Ok(real)
}

/// True when `path` is absolute, has only plain parts, starts under `/data/user/` or
/// `/data/data/`, and has `no_backup/replay_decode` before its file name.
fn path_shape_ok(path: &Path) -> bool {
    let mut parts: Vec<&str> = Vec::new();
    let mut components = path.components();
    if components.next() != Some(Component::RootDir) {
        return false;
    }
    for component in components {
        match component {
            Component::Normal(part) => match part.to_str() {
                Some(part) => parts.push(part),
                None => return false,
            },
            _ => return false,
        }
    }
    // /data/user/<n>/<package>/... or /data/data/<package>/...
    let prefix_len: usize = match parts.as_slice() {
        ["data", "user", ..] => 4,
        ["data", "data", ..] => 3,
        _ => return false,
    };
    let Some((_file, folders)) = parts.split_last() else {
        return false;
    };
    // The folders are exactly the app data folder, then the replay folder.
    if folders.len() != prefix_len.saturating_add(FOLDER_TAIL.len()) {
        return false;
    }
    folders.get(prefix_len..) == Some(FOLDER_TAIL.as_slice())
}

/// The output path of an input path.
fn output_path(input: &Path) -> PathBuf {
    let mut text = input.as_os_str().to_owned();
    text.push(OUTPUT_SUFFIX);
    PathBuf::from(text)
}

/// The input file, opened through its folder.
struct OpenedInput {
    /// The open replay folder. All later steps go through it.
    dir: OwnedFd,
    /// The file name inside the folder.
    name: OsString,
    /// The open input file.
    file: File,
    /// The owner of the input file.
    uid: u32,
    /// The group of the input file.
    gid: u32,
}

/// Opens the replay folder of the canonical path `real` and the input file inside it, without
/// following a link, and checks the open objects themselves: the folder is a directory with the
/// same path as before and owned like the file must be; the file is a regular file with an
/// allowed owner. A swap after [`check_input_path`] then gives `path_refused`.
fn open_input(real: &Path, app_uid: Option<u32>) -> Result<OpenedInput, Failure> {
    let (Some(parent), Some(name)) = (real.parent(), real.file_name()) else {
        return Err(refused("path_refused"));
    };
    let dir_flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
    let dir = rustix::fs::open(parent, dir_flags, Mode::empty())
        .map_err(|_| refused("path_refused"))?;
    let dir_stat = rustix::fs::fstat(&dir).map_err(|_| failed("input_unreadable"))?;
    if FileType::from_raw_mode(dir_stat.st_mode) != FileType::Directory
        || !owner_allowed(dir_stat.st_uid, app_uid)
    {
        return Err(refused("path_refused"));
    }
    // The open folder must be the folder that the path check saw: a swapped parent folder
    // further up would lead the open call somewhere else.
    let now = fs::read_link(format!("/proc/self/fd/{}", dir.as_raw_fd()))
        .map_err(|_| failed("input_unreadable"))?;
    if now != parent {
        return Err(refused("path_refused"));
    }
    // No link, no wait on a FIFO, close on exec.
    let file_flags = OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK;
    let fd = rustix::fs::openat(&dir, name, file_flags, Mode::empty())
        .map_err(|_| refused("path_refused"))?;
    let stat = rustix::fs::fstat(&fd).map_err(|_| failed("input_unreadable"))?;
    if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile
        || !owner_allowed(stat.st_uid, app_uid)
    {
        return Err(refused("path_refused"));
    }
    Ok(OpenedInput {
        dir,
        name: name.to_owned(),
        file: File::from(fd),
        uid: stat.st_uid,
        gid: stat.st_gid,
    })
}

/// True when `uid` may own the folder and the file: the app user when known, else any app user.
fn owner_allowed(uid: u32, app_uid: Option<u32>) -> bool {
    match app_uid {
        Some(app) => uid == app,
        None => uid >= FIRST_APP_UID,
    }
}

/// Reads the capture. A file over the limit is refused before any read.
fn read_capture(file: File) -> Result<Vec<u8>, Failure> {
    let size = file
        .metadata()
        .map_err(|_| failed("input_unreadable"))?
        .len();
    if size > u64::try_from(MAX_CAPTURE_BYTES).unwrap_or(u64::MAX) {
        return Err(refused("capture_too_large"));
    }
    let mut bytes = Vec::new();
    // One byte more than the limit: a file that grew after the size check is still refused.
    let limit = u64::try_from(MAX_CAPTURE_BYTES)
        .unwrap_or(u64::MAX)
        .saturating_add(1);
    file.take(limit)
        .read_to_end(&mut bytes)
        .map_err(|_| failed("input_unreadable"))?;
    if bytes.len() > MAX_CAPTURE_BYTES {
        return Err(refused("capture_too_large"));
    }
    Ok(bytes)
}

/// Decodes `bytes` with the live `mdlog` decoders. Returns the length-delimited events.
pub(crate) fn decode(bytes: &[u8], max_events: u64) -> Result<(Vec<u8>, CaptureStats), Failure> {
    let registry = super::collect();
    let nominal = registry
        .transports()
        .iter()
        .find(|registered| registered.entry.name == TRANSPORT)
        .map(|registered| registered.entry.nominal_ns_per_tick)
        .ok_or_else(|| failed("decoder_missing"))?;
    let mut decoders: Vec<Box<dyn Decoder>> = Vec::new();
    for entry in registry.decoders() {
        if entry.transports.is_empty() || entry.transports.contains(&TRANSPORT) {
            match (entry.factory)() {
                Ok(decoder) => decoders.push(decoder),
                Err(err) => log::warn!("capture decode: decoder {} did not start: {err}", entry.name),
            }
        }
    }
    let mut normalizers: Vec<Box<dyn Normalize<NormalizedEvent>>> = Vec::new();
    for named in registry.normalizers() {
        match (named.func)() {
            Ok(normalizer) => normalizers.push(normalizer),
            Err(err) => log::warn!("capture decode: normalizer {} did not start: {err}", named.name),
        }
    }
    if decoders.is_empty() {
        return Err(failed("decoder_missing"));
    }
    let mut out: Vec<u8> = Vec::new();
    let mut over_limit = false;
    let stats = decode_capture(
        bytes,
        &mut decoders,
        &mut normalizers,
        nominal,
        max_events,
        |event| {
            if out.len().saturating_add(event.encoded_len()) > MAX_OUTPUT_BYTES {
                over_limit = true;
                return false;
            }
            event.encode_length_delimited(&mut out).is_ok()
        },
    )
    .map_err(|err| match err {
        CaptureError::TooLarge => refused("capture_too_large"),
        CaptureError::BadClock => failed("decoder_missing"),
    })?;
    let stats = CaptureStats {
        truncated: stats.truncated || over_limit,
        ..stats
    };
    Ok((out, stats))
}

/// Writes `events` to the file `<input>.events` in the open folder `dir` through a temporary
/// file, and gives the file to `uid` and `gid`. Every step uses the open folder and a plain file
/// name, so a link cannot lead the write out of the folder.
fn write_output(
    dir: &OwnedFd,
    input_name: &OsString,
    events: &[u8],
    uid: u32,
    gid: u32,
) -> Result<(), Failure> {
    let mut output_name = input_name.clone();
    output_name.push(OUTPUT_SUFFIX);
    let mut temp_name = input_name.clone();
    temp_name.push(TEMP_SUFFIX);
    // A leftover temporary file or an old output is ours to replace; unlinkat never follows a link.
    for stale in [&temp_name, &output_name] {
        match rustix::fs::unlinkat(dir, stale.as_os_str(), AtFlags::empty()) {
            Ok(()) | Err(rustix::io::Errno::NOENT) => {}
            Err(_) => return Err(failed("output_failed")),
        }
    }
    let written = (|| -> std::io::Result<()> {
        let flags = OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC;
        let fd = rustix::fs::openat(dir, temp_name.as_os_str(), flags, Mode::RUSR | Mode::WUSR)?;
        let mut file = File::from(fd);
        file.write_all(events)?;
        file.sync_all()?;
        std::os::unix::fs::fchown(&file, Some(uid), Some(gid))?;
        rustix::fs::renameat(dir, temp_name.as_os_str(), dir, output_name.as_os_str())?;
        Ok(())
    })();
    if written.is_err() {
        let _ = rustix::fs::unlinkat(dir, temp_name.as_os_str(), AtFlags::empty());
        return Err(failed("output_failed"));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    type TestResult = Result<(), Box<dyn std::error::Error>>;

    const GOOD: &str = "/data/user/0/dev.nightjar.mast/no_backup/replay_decode/x.qmdl";

    #[test]
    fn a_path_in_the_replay_folder_has_the_right_shape() {
        assert!(path_shape_ok(Path::new(GOOD)));
        assert!(path_shape_ok(Path::new(
            "/data/data/dev.nightjar.mast/no_backup/replay_decode/a"
        )));
    }

    #[test]
    fn other_paths_are_refused() {
        for bad in [
            "relative/no_backup/replay_decode/x",
            "/sdcard/Download/x.qmdl",
            "/data/local/tmp/no_backup/replay_decode/x",
            "/data/user/0/dev.nightjar.mast/files/x.qmdl",
            "/data/user/0/dev.nightjar.mast/no_backup/replay_decode/../x",
            "/data/user/0/dev.nightjar.mast/no_backup/other/x",
            "/data/user/0/no_backup/replay_decode/x",
            "/data/user/0/dev.nightjar.mast/no_backup/replay_decode",
            "/",
            "",
        ] {
            assert!(!path_shape_ok(Path::new(bad)), "{bad}");
        }
    }

    #[test]
    fn the_output_and_temporary_names_come_from_the_input_name() {
        let output = output_path(Path::new("/d/a.qmdl"));
        assert_eq!(output, PathBuf::from("/d/a.qmdl.events"));
    }

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(tag: &str) -> Result<Self, std::io::Error> {
            let path = std::env::temp_dir().join(format!("nj-capture-{tag}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&path);
            fs::create_dir_all(&path)?;
            Ok(Self(path))
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn me() -> (u32, u32) {
        (
            rustix::process::getuid().as_raw(),
            rustix::process::getgid().as_raw(),
        )
    }

    #[test]
    fn the_input_is_opened_through_its_folder() -> TestResult {
        let dir = TempDir::new("open")?;
        let real = dir.0.canonicalize()?.join("a.qmdl");
        fs::write(&real, b"abc")?;
        let opened = open_input(&real, Some(me().0)).map_err(|f| f.code)?;
        assert_eq!(opened.name, OsString::from("a.qmdl"));
        assert_eq!(read_capture(opened.file).map_err(|f| f.code)?, b"abc");
        // The wrong owner is refused.
        assert_eq!(
            open_input(&real, Some(me().0.wrapping_add(1))).err(),
            Some(refused("path_refused"))
        );
        Ok(())
    }

    #[test]
    fn a_link_in_place_of_the_input_is_refused() -> TestResult {
        let dir = TempDir::new("link")?;
        let base = dir.0.canonicalize()?;
        fs::write(base.join("secret"), b"x")?;
        std::os::unix::fs::symlink(base.join("secret"), base.join("a.qmdl"))?;
        assert_eq!(
            open_input(&base.join("a.qmdl"), Some(me().0)).err(),
            Some(refused("path_refused"))
        );
        Ok(())
    }

    #[test]
    fn a_folder_that_is_a_link_is_refused() -> TestResult {
        let dir = TempDir::new("dirlink")?;
        let base = dir.0.canonicalize()?;
        fs::create_dir(base.join("real"))?;
        fs::write(base.join("real").join("a.qmdl"), b"x")?;
        std::os::unix::fs::symlink(base.join("real"), base.join("folder"))?;
        assert_eq!(
            open_input(&base.join("folder").join("a.qmdl"), Some(me().0)).err(),
            Some(refused("path_refused"))
        );
        Ok(())
    }

    #[test]
    fn the_output_replaces_a_link_and_never_writes_through_it() -> TestResult {
        let dir = TempDir::new("out")?;
        let base = dir.0.canonicalize()?;
        let input = base.join("a.qmdl");
        fs::write(&input, b"x")?;
        let target = base.join("target");
        fs::write(&target, b"keep")?;
        // The old output and a leftover temporary file are links to another file.
        std::os::unix::fs::symlink(&target, base.join("a.qmdl.events"))?;
        std::os::unix::fs::symlink(&target, base.join("a.qmdl.events.tmp"))?;
        let opened = open_input(&input, Some(me().0)).map_err(|f| f.code)?;
        let (uid, gid) = me();
        write_output(&opened.dir, &opened.name, b"events", uid, gid).map_err(|f| f.code)?;
        assert_eq!(fs::read(&target)?, b"keep");
        assert_eq!(fs::read(base.join("a.qmdl.events"))?, b"events");
        assert!(!base.join("a.qmdl.events.tmp").exists());
        assert!(!fs::symlink_metadata(base.join("a.qmdl.events"))?.file_type().is_symlink());
        Ok(())
    }

    #[test]
    fn a_payload_that_is_too_large_or_invalid_is_refused() {
        let big = vec![0_u8; MAX_PAYLOAD_BYTES.saturating_add(1)];
        assert_eq!(run(&big), Err(refused("payload_too_large")));
        assert_eq!(run(&[0xFF, 0xFF]), Err(refused("payload_invalid")));
    }

    #[test]
    fn a_path_that_is_not_in_the_replay_folder_is_refused() {
        let payload = DecodeCapturePayload {
            input_path: "/etc/passwd".to_owned(),
            max_events: 0,
        };
        assert_eq!(
            run(&payload.encode_to_vec()),
            Err(refused("path_refused"))
        );
    }

    #[test]
    fn a_missing_file_in_the_folder_is_refused() {
        let payload = DecodeCapturePayload {
            input_path: GOOD.to_owned(),
            max_events: 0,
        };
        assert_eq!(
            run(&payload.encode_to_vec()),
            Err(refused("path_refused"))
        );
    }

    #[test]
    fn a_capture_decodes_through_the_live_decoders() -> TestResult {
        // One plain log packet (code 0x1544), HDLC framed.
        let packet: [u8; 16] = [0x10, 0, 0x0C, 0, 0x0C, 0, 0x44, 0x15, 1, 0, 0, 0, 0, 0, 0, 0];
        let framed = nj_hdlc::encode(&packet);
        let (_events, stats) = decode(&framed, 100).map_err(|f| f.code)?;
        assert_eq!(stats.frames, 1);
        assert_eq!(stats.records, 1);
        assert!(!stats.truncated);
        Ok(())
    }
}
