//! Folders, the mask file and QMDL file removal.

use std::ffi::OsStr;
use std::fs::{self, File};
use std::io::{ErrorKind, Write};
use std::os::fd::{AsFd, AsRawFd, BorrowedFd, OwnedFd};
use std::path::{Path, PathBuf};

use rustix::fs::{FileType, Mode, OFlags};
use rustix::io::Errno;
use rustix::mount::{MountFlags, UnmountFlags, mount, unmount};

/// The `op` of the error that a refused RAM folder mount gives. Callers match it by value.
pub const RAM_MOUNT_OP: &str = "mdlog tmpfs mount";

/// The `op` of the error that an unsafe folder gives: a link or a file in the place of a folder,
/// or a folder that belongs to another user. Callers match it by value.
pub const FOLDER_UNSAFE_OP: &str = "mdlog folder unsafe";

/// `MS_NOSYMFOLLOW`: the mount does not follow links. A kernel without it ignores the bit.
const MS_NOSYMFOLLOW: u32 = 256;

/// The file system type number of tmpfs.
const TMPFS_MAGIC: u64 = 0x0102_1994;

/// Flags that open a folder by name below a folder that is already open, never through a link.
const DIR_OPEN: OFlags = OFlags::RDONLY
    .union(OFlags::DIRECTORY)
    .union(OFlags::NOFOLLOW)
    .union(OFlags::CLOEXEC);

use nj_diag::mask::MaskSet;
use nj_exec::command::{MDLOG_MASK_FILE, MDLOG_OUTPUT_DIR};
use nj_hdlc::encode_into;

use crate::error::MdlogError;
use crate::tailer::MAX_DIR_ENTRIES;

/// Mode of the mdlog folders: owner and group can write, so `diag_mdlog` can write there.
pub const MDLOG_DIR_MODE: u32 = 0o770;

/// SELinux label of the mdlog folders. On the reference phone `diag_mdlog` could write into a
/// folder with this label.
pub const SHELL_DATA_FILE_LABEL: &[u8] = b"u:object_r:shell_data_file:s0";

/// File name extension of the logger output files.
pub const QMDL_EXT: &str = "qmdl";

/// Mode of the mask file: `0640`.
const MASK_FILE_MODE: Mode = Mode::RUSR.union(Mode::WUSR).union(Mode::RGRP);

/// Where the mdlog files live.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MdlogPaths {
    /// The folder that exists and is trusted: `/data/local/tmp`. Every folder below it is made
    /// and checked by name from an open folder, never through a link.
    pub base: PathBuf,
    /// The mdlog folder: `/data/local/tmp/nightjar-mast/mdlog` (verified on the OnePlus 13
    /// CPH2649, OxygenOS 16.0.10.501: user `shell` reaches it, `/data/adb` it does not).
    pub root: PathBuf,
    /// The mask file that `diag_mdlog -f` reads.
    pub mask_file: PathBuf,
    /// The folder that `diag_mdlog -o` writes into.
    pub out_dir: PathBuf,
}

impl MdlogPaths {
    /// The paths that the fixed command uses. They must match, because the command line
    /// cannot take other paths.
    pub fn system() -> Self {
        let mask_file = PathBuf::from(MDLOG_MASK_FILE);
        let root = mask_file.parent().map_or_else(
            || PathBuf::from("/data/local/tmp/nightjar-mast/mdlog"),
            Path::to_path_buf,
        );
        Self {
            base: PathBuf::from("/data/local/tmp"),
            root,
            mask_file,
            out_dir: PathBuf::from(MDLOG_OUTPUT_DIR),
        }
    }

    /// The layout of [`MdlogPaths::system`] below the folder `base`, for tests.
    pub fn below(base: &Path) -> Self {
        let root = base.join(STATE_FOLDER_NAME).join("mdlog");
        Self {
            base: base.to_path_buf(),
            mask_file: root.join("mask.cfg"),
            out_dir: root.join("out"),
            root,
        }
    }

    /// Paths under `root` with the same layout, for tests. The base is two folders above `root`,
    /// like the system layout: the folder between them belongs to the caller, and only `root` and
    /// the folders below it go to user `shell`. A caller that is root (a test) would otherwise give
    /// the first folder below the base to `shell`, and the next check would refuse it.
    pub fn under(root: &Path) -> Self {
        Self {
            base: root
                .parent()
                .and_then(Path::parent)
                .map_or_else(|| root.to_path_buf(), Path::to_path_buf),
            root: root.to_path_buf(),
            mask_file: root.join("mask.cfg"),
            out_dir: root.join("out"),
        }
    }
}

/// The user and group that `diag_mdlog` runs as (`shell`).
const SHELL_ID: u32 = 2000;

/// Mode of the folder above the mdlog folder: user `shell` can pass through it, nobody can write.
const PARENT_DIR_MODE: u32 = 0o755;

/// Gives the folder `fd` to user and group `shell`, so `diag_mdlog` (user `shell`) can use it. A
/// caller that is not root (a test) cannot change the owner, and nothing changes then.
fn give_to_shell(fd: BorrowedFd<'_>) -> Result<(), Errno> {
    let result = rustix::fs::fchown(
        fd,
        Some(rustix::fs::Uid::from_raw(SHELL_ID)),
        Some(rustix::fs::Gid::from_raw(SHELL_ID)),
    );
    match result {
        Ok(()) | Err(Errno::PERM) => Ok(()),
        Err(errno) => Err(errno),
    }
}

fn io_err(op: &'static str, errno: Errno) -> MdlogError {
    MdlogError::io(op, std::io::Error::from(errno))
}

/// The error for a folder that must not be used: a link or a file where a folder belongs, or a
/// folder of another user.
fn unsafe_folder(why: &'static str) -> MdlogError {
    MdlogError::io(
        FOLDER_UNSAFE_OP,
        std::io::Error::new(ErrorKind::PermissionDenied, why),
    )
}

/// Opens the folders from `paths.base` down to `target`, one level at a time, each by name from
/// the folder above that is already open. No level is opened through a link: `O_NOFOLLOW`
/// refuses one, and each opened folder is checked with `fstat` (a folder, owned by the bridge
/// user, or by `shell` below the first level). The first level is below `/data/local/tmp`, where
/// user `shell` can plant entries, so only the bridge user may own it.
///
/// With `create`, a missing level is made (`0755`; the last one `0770`). The last folder gets
/// mode `0770` and owner `shell` through its file descriptor, never through a path. Without
/// `create`, a missing level gives `Ok(None)`.
///
/// # Errors
///
/// [`MdlogError::Io`] with [`FOLDER_UNSAFE_OP`] for a link, a file or a foreign owner, and with
/// another `op` when the system refuses a step.
fn open_chain(
    paths: &MdlogPaths,
    target: &Path,
    create: bool,
) -> Result<Option<OwnedFd>, MdlogError> {
    let relative = target
        .strip_prefix(&paths.base)
        .map_err(|_| unsafe_folder("the folder is not below the base folder"))?;
    let mut names: Vec<&OsStr> = Vec::new();
    for part in relative.components() {
        match part {
            std::path::Component::Normal(name) => names.push(name),
            _ => {
                return Err(unsafe_folder(
                    "the folder path has a part that is not a name",
                ));
            }
        }
    }
    if names.is_empty() {
        return Err(unsafe_folder("the folder path is the base folder"));
    }
    let bridge_uid = rustix::process::geteuid().as_raw();
    let mut dir = rustix::fs::open(&paths.base, DIR_OPEN, Mode::empty())
        .map_err(|errno| io_err("mdlog base folder open", errno))?;
    let count = names.len();
    for (index, name) in names.into_iter().enumerate() {
        let last = index.saturating_add(1) == count;
        if create {
            let mode = Mode::from_bits_truncate(if last {
                MDLOG_DIR_MODE
            } else {
                PARENT_DIR_MODE
            });
            match rustix::fs::mkdirat(&dir, name, mode) {
                Ok(()) | Err(Errno::EXIST) => {}
                Err(errno) => return Err(io_err("mdlog folder create", errno)),
            }
        }
        let child = match rustix::fs::openat(&dir, name, DIR_OPEN, Mode::empty()) {
            Ok(child) => child,
            Err(Errno::NOENT) if !create => return Ok(None),
            Err(Errno::LOOP | Errno::NOTDIR) => {
                return Err(unsafe_folder("a link or a file is where a folder belongs"));
            }
            Err(errno) => return Err(io_err("mdlog folder open", errno)),
        };
        let stat = rustix::fs::fstat(&child).map_err(|errno| io_err("mdlog folder stat", errno))?;
        if FileType::from_raw_mode(stat.st_mode) != FileType::Directory {
            return Err(unsafe_folder("the path is not a folder"));
        }
        let owner_ok = stat.st_uid == bridge_uid || (index > 0 && stat.st_uid == SHELL_ID);
        if !owner_ok {
            return Err(unsafe_folder("the folder belongs to another user"));
        }
        // The umask can remove group bits at create time, so the mode is set again, on the open
        // folder. The folder above the mdlog folder lets `shell` pass through.
        if create && index == 0 && !last && stat.st_uid == bridge_uid {
            rustix::fs::fchmod(&child, Mode::from_bits_truncate(PARENT_DIR_MODE))
                .map_err(|errno| io_err("mdlog folder mode", errno))?;
        }
        if create && last {
            rustix::fs::fchmod(&child, Mode::from_bits_truncate(MDLOG_DIR_MODE))
                .map_err(|errno| io_err("mdlog folder mode", errno))?;
            give_to_shell(child.as_fd()).map_err(|errno| io_err("mdlog folder owner", errno))?;
        }
        dir = child;
    }
    Ok(Some(dir))
}

/// The path that names the open folder `fd` for a call that takes only a path (mount and
/// unmount). The kernel resolves it to that folder, so a swap of the real path does not matter.
fn fd_path(fd: BorrowedFd<'_>) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", fd.as_raw_fd()))
}

/// Sets the SELinux label `label` on the open folder `fd`.
fn selinux_label_fd(fd: BorrowedFd<'_>, label: &[u8]) -> std::io::Result<()> {
    rustix::fs::fsetxattr(
        fd,
        "security.selinux",
        label,
        rustix::fs::XattrFlags::empty(),
    )
    .map_err(std::io::Error::from)
}

/// Sets the SELinux label `label` on `path`.
///
/// # Errors
///
/// The system error, for example on a host without SELinux.
pub fn selinux_label(path: &Path, label: &[u8]) -> std::io::Result<()> {
    rustix::fs::setxattr(
        path,
        "security.selinux",
        label,
        rustix::fs::XattrFlags::empty(),
    )
    .map_err(std::io::Error::from)
}

/// Creates the mdlog folder and the output folder with mode `0770` and labels both with
/// `label` (when it is `Some`). A folder that exists keeps its content and gets the mode and
/// label again. A path that exists but is not a folder (for example a planted link) is an
/// error.
///
/// Returns false when the label could not be set. The logger may still work, so this is not
/// an error.
///
/// # Errors
///
/// [`MdlogError::Io`] when a folder cannot be created or its mode cannot be set, and with
/// [`FOLDER_UNSAFE_OP`] when a level is a link, a file, or owned by another user (see
/// [`open_chain`]). Nothing is changed in an unsafe folder.
pub fn prepare_dirs(paths: &MdlogPaths, label: Option<&[u8]>) -> Result<bool, MdlogError> {
    let unsafe_missing = || unsafe_folder("the folder vanished while it was made");
    let root = open_chain(paths, &paths.root, true)?.ok_or_else(unsafe_missing)?;
    let out = open_chain(paths, &paths.out_dir, true)?.ok_or_else(unsafe_missing)?;
    let Some(label) = label else {
        return Ok(true);
    };
    let mut labelled = true;
    for dir in [&root, &out] {
        if let Err(err) = selinux_label_fd(dir.as_fd(), label) {
            log::warn!("mdlog: could not label a log folder: {err}");
            labelled = false;
        }
    }
    Ok(labelled)
}

/// Mounts a RAM filesystem (tmpfs) on the output folder, so the logger never writes to flash.
/// The bridge owns the mount: it reads and deletes each file, and [`unmount_out_dir`] removes the
/// mount at close. `size_mb` caps the memory the files can use: it is the only cap, because the
/// `-s` size of `diag_mdlog` did not split the files on the lab phone (one 15 MB file in 20 s
/// with `-s 4`), so the size of one file is not bounded by it.
///
/// A `context=` mount option is refused (EACCES) for every label on the lab phone, so the mount
/// has none. After the mount the root of the mount gets owner `shell`, mode `0770` and `label`
/// (when it is `Some`): new files inherit the label, and `diag_mdlog` can write them.
///
/// A mount that is left over from an earlier run is removed first, with its files.
///
/// # Errors
///
/// [`MdlogError::Io`] when the mount is refused, or when the owner, mode or label of the mount
/// root cannot be set. There is no fallback to a folder on flash: the caller must not start the
/// logger.
pub fn mount_out_dir(
    paths: &MdlogPaths,
    size_mb: u32,
    label: Option<&[u8]>,
) -> Result<(), MdlogError> {
    unmount_out_dir(paths)?;
    let options = format!("size={size_mb}m,mode={MDLOG_DIR_MODE:o}");
    let data = std::ffi::CString::new(options).map_err(|_| {
        MdlogError::io(
            "mdlog tmpfs options",
            std::io::Error::new(ErrorKind::InvalidInput, "the mount options have a NUL byte"),
        )
    })?;
    // The mount target is the open, checked folder, named through its file descriptor.
    let target = open_chain(paths, &paths.out_dir, true)?
        .ok_or_else(|| unsafe_folder("the folder vanished while it was made"))?;
    let target_path = fd_path(target.as_fd());
    let flags = MountFlags::NOSUID | MountFlags::NODEV | MountFlags::NOEXEC;
    let run = |flags: MountFlags| {
        mount(
            "nightjar-mdlog",
            &target_path,
            "tmpfs",
            flags,
            Some(data.as_c_str()),
        )
    };
    // Where the kernel knows it, the mount does not follow links. A kernel that refuses the flag
    // gets the mount without it: the folder is checked below either way.
    match run(flags | MountFlags::from_bits_retain(MS_NOSYMFOLLOW as _)) {
        Err(Errno::INVAL) => run(flags),
        other => other,
    }
    .map_err(|errno| io_err(RAM_MOUNT_OP, errno))?;
    drop(target);
    // The mount root is a new folder: open it again by name, check it, and change it by its
    // descriptor.
    let root = open_chain(paths, &paths.out_dir, false)?
        .ok_or_else(|| unsafe_folder("the mount root is not there"))?;
    let fs_type = rustix::fs::fstatfs(&root)
        .map_err(|errno| io_err("mdlog ram folder stat", errno))?
        .f_type;
    // The type of this field is signed on some targets and unsigned on others: compare in a type
    // that holds both.
    if i128::from(fs_type) != i128::from(TMPFS_MAGIC) {
        return Err(unsafe_folder("the mount root is not a RAM filesystem"));
    }
    rustix::fs::fchmod(&root, Mode::from_bits_truncate(MDLOG_DIR_MODE))
        .map_err(|errno| io_err("mdlog ram folder mode", errno))?;
    give_to_shell(root.as_fd()).map_err(|errno| io_err("mdlog ram folder owner", errno))?;
    if let Some(label) = label {
        selinux_label_fd(root.as_fd(), label)
            .map_err(|e| MdlogError::io("mdlog ram folder label", e))?;
    }
    Ok(())
}

/// Removes the RAM filesystem of [`mount_out_dir`] and its files. A folder that is no mount point
/// is not an error.
///
/// # Errors
///
/// [`MdlogError::Io`] when the kernel refuses the unmount for another reason, and with
/// [`FOLDER_UNSAFE_OP`] when the folder or one above it is a link, a file or owned by another
/// user. Nothing is unmounted then.
pub fn unmount_out_dir(paths: &MdlogPaths) -> Result<(), MdlogError> {
    let Some(target) = open_chain(paths, &paths.out_dir, false)? else {
        return Ok(());
    };
    // DETACH: the logger can still hold a file open for a moment after it stops. The memory is
    // freed when the last file closes. The folder is named through its open descriptor.
    // A folder on the file system of the folder above it is no mount point. The kernel answers an
    // unmount of such a folder with a permission error to a user that is not root, so it is not asked.
    let own = rustix::fs::fstat(&target).map_err(|errno| io_err("mdlog folder stat", errno))?;
    let above = rustix::fs::statat(&target, "..", rustix::fs::AtFlags::empty())
        .map_err(|errno| io_err("mdlog folder stat", errno))?;
    if own.st_dev == above.st_dev {
        return Ok(());
    }
    match unmount(fd_path(target.as_fd()), UnmountFlags::DETACH) {
        Ok(()) => Ok(()),
        Err(Errno::INVAL | Errno::NOENT) => Ok(()),
        Err(errno) => Err(io_err("mdlog tmpfs unmount", errno)),
    }
}

/// The name of the folder that holds the logger folders, below the base folder.
pub const STATE_FOLDER_NAME: &str = "nightjar-mast";

/// Deepest folder level that [`remove_logger_folder`] goes into.
const REMOVE_DEPTH: u32 = 8;

/// Most entries of one folder that [`remove_logger_folder`] removes.
const REMOVE_ENTRIES: usize = 65_536;

/// Removes the folder `nightjar-mast` below the base folder with everything in it, for the
/// clean-up after an uninstall. The RAM mount goes first. Nothing is followed: each level is
/// opened by name from the open folder above with `O_NOFOLLOW`, a link is removed as a link, a
/// folder on another file system (a mount that stayed) is left, and the first level must be a
/// real folder of the bridge user. A missing folder is not an error.
///
/// Every entry that cannot be removed is skipped and the first failure is returned at the end.
///
/// # Errors
///
/// [`MdlogError::Io`] with [`FOLDER_UNSAFE_OP`] when the folder is a link, a file or owned by
/// another user (nothing is removed then), or with the system error of the first failed removal.
pub fn remove_logger_folder(paths: &MdlogPaths) -> Result<(), MdlogError> {
    let folder = paths
        .root
        .parent()
        .filter(|folder| {
            folder.parent() == Some(paths.base.as_path())
                && folder
                    .file_name()
                    .is_some_and(|name| name == STATE_FOLDER_NAME)
        })
        .ok_or_else(|| unsafe_folder("the logger folder has an unexpected place or name"))?;
    let Some(inside) = open_chain(paths, folder, false)? else {
        return Ok(());
    };
    unmount_out_dir(paths)?;
    let stat = rustix::fs::fstat(&inside).map_err(|errno| io_err("mdlog folder stat", errno))?;
    let result = remove_contents(&inside, stat.st_dev, REMOVE_DEPTH);
    drop(inside);
    let base = rustix::fs::open(&paths.base, DIR_OPEN, Mode::empty())
        .map_err(|errno| io_err("mdlog base folder open", errno))?;
    let removed =
        match rustix::fs::unlinkat(&base, STATE_FOLDER_NAME, rustix::fs::AtFlags::REMOVEDIR) {
            Ok(()) | Err(Errno::NOENT) => Ok(()),
            Err(errno) => Err(io_err("mdlog folder delete", errno)),
        };
    result.and(removed)
}

/// Removes the entries of the open folder `dir`, and the folders below it. `dev` is the file
/// system of `dir`: an entry of another one is left alone.
fn remove_contents(dir: &OwnedFd, dev: u64, depth: u32) -> Result<(), MdlogError> {
    let listing =
        rustix::fs::Dir::read_from(dir).map_err(|errno| io_err("mdlog folder read", errno))?;
    let mut names: Vec<std::ffi::CString> = Vec::new();
    for entry in listing.take(REMOVE_ENTRIES) {
        let entry = entry.map_err(|errno| io_err("mdlog folder read", errno))?;
        let name = entry.file_name();
        if name != c"." && name != c".." {
            names.push(name.to_owned());
        }
    }
    let mut first: Option<MdlogError> = None;
    let mut note = |err: MdlogError| {
        if first.is_none() {
            first = Some(err);
        }
    };
    for name in &names {
        let stat =
            match rustix::fs::statat(dir, name.as_c_str(), rustix::fs::AtFlags::SYMLINK_NOFOLLOW) {
                Ok(stat) => stat,
                Err(Errno::NOENT) => continue,
                Err(errno) => {
                    note(io_err("mdlog folder stat", errno));
                    continue;
                }
            };
        if FileType::from_raw_mode(stat.st_mode) != FileType::Directory {
            // A file, a link (removed as a link), a socket or another entry.
            match rustix::fs::unlinkat(dir, name.as_c_str(), rustix::fs::AtFlags::empty()) {
                Ok(()) | Err(Errno::NOENT) => {}
                Err(errno) => note(io_err("mdlog file delete", errno)),
            }
            continue;
        }
        if stat.st_dev != dev || depth == 0 {
            note(unsafe_folder(
                "a folder on another file system or too deep stays",
            ));
            continue;
        }
        let child = match rustix::fs::openat(dir, name.as_c_str(), DIR_OPEN, Mode::empty()) {
            Ok(child) => child,
            Err(Errno::NOENT) => continue,
            Err(errno) => {
                note(io_err("mdlog folder open", errno));
                continue;
            }
        };
        if let Err(err) = remove_contents(&child, dev, depth.saturating_sub(1)) {
            note(err);
        }
        drop(child);
        match rustix::fs::unlinkat(dir, name.as_c_str(), rustix::fs::AtFlags::REMOVEDIR) {
            Ok(()) | Err(Errno::NOENT) => {}
            Err(errno) => note(io_err("mdlog folder delete", errno)),
        }
    }
    first.map_or(Ok(()), Err)
}

/// The mask file bytes for `set`: each allowed mask command of the set as one HDLC frame, in
/// set order. Commands that the set left out (not allowed, read-only, not a mask command)
/// never reach the file.
///
/// # Errors
///
/// [`MdlogError::EmptyMask`] when the set has no mask command.
pub fn mask_bytes(set: &MaskSet) -> Result<Vec<u8>, MdlogError> {
    if set.entries().is_empty() {
        return Err(MdlogError::EmptyMask);
    }
    let mut out = Vec::new();
    for entry in set.entries() {
        encode_into(entry.raw(), &mut out);
    }
    Ok(out)
}

/// Opens the temporary mask file for writing.
///
/// `O_NOFOLLOW` refuses a planted link, so the write never goes through a link to another
/// file. `O_NONBLOCK` keeps a planted FIFO from blocking the open, and a path that is not a
/// regular file is refused. The mode is set again after the open, because the umask can
/// remove bits at create time.
fn open_temp_mask(temp: &Path) -> std::io::Result<File> {
    let flags = OFlags::WRONLY
        | OFlags::CREATE
        | OFlags::TRUNC
        | OFlags::NOFOLLOW
        | OFlags::NONBLOCK
        | OFlags::CLOEXEC;
    let fd = rustix::fs::open(temp, flags, MASK_FILE_MODE).map_err(std::io::Error::from)?;
    let file = File::from(fd);
    if !file.metadata()?.is_file() {
        return Err(std::io::Error::new(
            ErrorKind::InvalidInput,
            "the temporary mask path is not a regular file",
        ));
    }
    rustix::fs::fchmod(&file, MASK_FILE_MODE).map_err(std::io::Error::from)?;
    // `diag_mdlog` runs as `shell` and reads the file. A caller that is not root cannot change
    // the owner (a test), and nothing changes then.
    match rustix::fs::fchown(
        &file,
        Some(rustix::fs::Uid::from_raw(SHELL_ID)),
        Some(rustix::fs::Gid::from_raw(SHELL_ID)),
    ) {
        Ok(()) | Err(Errno::PERM) => {}
        Err(errno) => return Err(errno.into()),
    }
    Ok(file)
}

/// Writes the mask file for `set` through a temporary file and a rename, so the logger never
/// reads a half-written mask.
///
/// # Errors
///
/// [`MdlogError::EmptyMask`] for a set without mask commands, [`MdlogError::Io`] when the file
/// cannot be written.
pub fn write_mask(paths: &MdlogPaths, set: &MaskSet) -> Result<(), MdlogError> {
    let bytes = mask_bytes(set)?;
    let temp = paths.root.join(".mask.cfg.tmp");
    let result = open_temp_mask(&temp)
        .and_then(|mut file| {
            file.write_all(&bytes)?;
            file.sync_all()
        })
        .and_then(|()| fs::rename(&temp, &paths.mask_file));
    if let Err(err) = result {
        let _ = fs::remove_file(&temp);
        return Err(MdlogError::io("mdlog mask write", err));
    }
    Ok(())
}

/// True when `path` has the QMDL extension.
pub(crate) fn is_qmdl(path: &Path) -> bool {
    path.extension().is_some_and(|ext| ext == QMDL_EXT)
}

/// Deletes every QMDL file in `dir` (at most [`MAX_DIR_ENTRIES`] entries are looked at).
/// Returns how many files it deleted. A missing folder has nothing to delete.
///
/// # Errors
///
/// [`MdlogError::Io`] when the folder cannot be read or a file cannot be deleted.
pub fn purge_qmdl(dir: &Path) -> Result<usize, MdlogError> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == ErrorKind::NotFound => return Ok(0),
        Err(err) => return Err(MdlogError::io("mdlog folder read", err)),
    };
    let mut removed = 0usize;
    for entry in entries.take(MAX_DIR_ENTRIES) {
        let Ok(entry) = entry else { continue };
        let path = entry.path();
        let is_file = entry.file_type().is_ok_and(|t| t.is_file());
        if !is_file || !is_qmdl(&path) {
            continue;
        }
        match fs::remove_file(&path) {
            Ok(()) => removed = removed.saturating_add(1),
            Err(err) if err.kind() == ErrorKind::NotFound => {}
            Err(err) => return Err(MdlogError::io("mdlog file delete", err)),
        }
    }
    Ok(removed)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn system_paths_match_the_fixed_command() {
        let paths = MdlogPaths::system();
        assert_eq!(paths.mask_file, Path::new(MDLOG_MASK_FILE));
        assert_eq!(paths.out_dir, Path::new(MDLOG_OUTPUT_DIR));
        assert_eq!(paths.root, Path::new("/data/local/tmp/nightjar-mast/mdlog"));
    }

    /// A new, empty test folder that is removed at the end of the test.
    struct Sandbox(PathBuf);

    impl Sandbox {
        fn new(name: &str) -> Self {
            let dir = std::env::temp_dir().join(format!("nj-paths-{}-{name}", std::process::id()));
            let _ = fs::remove_dir_all(&dir);
            fs::create_dir_all(&dir).expect("a test folder");
            Self(dir)
        }

        /// A folder outside the logger folders, with one file that must survive.
        fn outside(&self) -> PathBuf {
            let outside = self.0.join("outside");
            fs::create_dir_all(&outside).expect("an outside folder");
            fs::write(outside.join("keep.txt"), b"keep").expect("an outside file");
            outside
        }

        /// The base folder of the logger layout: a folder below the sandbox.
        fn base(&self) -> PathBuf {
            let base = self.0.join("base");
            fs::create_dir_all(&base).expect("a base folder");
            base
        }
    }

    impl Drop for Sandbox {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn is_unsafe(result: Result<bool, MdlogError>) -> bool {
        matches!(result, Err(MdlogError::Io { op, .. }) if op == FOLDER_UNSAFE_OP)
    }

    #[test]
    fn folders_are_made_with_the_wanted_modes() {
        use std::os::unix::fs::PermissionsExt;
        let sandbox = Sandbox::new("modes");
        let paths = MdlogPaths::below(&sandbox.base());
        prepare_dirs(&paths, None).expect("the folders");
        let mode = |path: &Path| fs::metadata(path).expect("metadata").permissions().mode() & 0o777;
        assert_eq!(mode(paths.root.parent().expect("parent")), PARENT_DIR_MODE);
        assert_eq!(mode(&paths.root), MDLOG_DIR_MODE);
        assert_eq!(mode(&paths.out_dir), MDLOG_DIR_MODE);
        // A second run keeps the folders and does not fail.
        prepare_dirs(&paths, None).expect("the folders again");
    }

    #[test]
    fn a_link_in_the_place_of_the_state_folder_is_refused() {
        use std::os::unix::fs::PermissionsExt;
        let sandbox = Sandbox::new("link-state");
        let outside = sandbox.outside();
        let base = sandbox.base();
        std::os::unix::fs::symlink(&outside, base.join(STATE_FOLDER_NAME)).expect("a link");
        let before = fs::metadata(&outside)
            .expect("metadata")
            .permissions()
            .mode();

        assert!(is_unsafe(prepare_dirs(&MdlogPaths::below(&base), None)));

        // The folder behind the link got no new folder and no new mode.
        assert!(!outside.join("mdlog").exists());
        assert_eq!(
            fs::metadata(&outside)
                .expect("metadata")
                .permissions()
                .mode(),
            before
        );
    }

    #[test]
    fn a_link_in_the_place_of_the_log_folders_is_refused() {
        let sandbox = Sandbox::new("link-mdlog");
        let outside = sandbox.outside();
        let base = sandbox.base();
        let paths = MdlogPaths::below(&base);
        let state = base.join(STATE_FOLDER_NAME);
        fs::create_dir_all(&state).expect("the state folder");
        std::os::unix::fs::symlink(&outside, &paths.root).expect("a link");
        assert!(is_unsafe(prepare_dirs(&paths, None)));
        assert!(!outside.join("out").exists());

        fs::remove_file(&paths.root).expect("remove the link");
        fs::create_dir_all(&paths.root).expect("the mdlog folder");
        std::os::unix::fs::symlink(&outside, &paths.out_dir).expect("a link");
        assert!(is_unsafe(prepare_dirs(&paths, None)));
        assert!(
            unmount_out_dir(&paths).is_err(),
            "no unmount through a link in the output folder place"
        );
    }

    #[test]
    fn a_file_in_the_place_of_a_folder_is_refused() {
        let sandbox = Sandbox::new("file-state");
        let base = sandbox.base();
        fs::write(base.join(STATE_FOLDER_NAME), b"x").expect("a file");
        assert!(is_unsafe(prepare_dirs(&MdlogPaths::below(&base), None)));
    }

    #[test]
    fn removing_the_logger_folder_does_not_follow_links() {
        let sandbox = Sandbox::new("remove");
        let outside = sandbox.outside();
        let base = sandbox.base();
        let paths = MdlogPaths::below(&base);
        prepare_dirs(&paths, None).expect("the folders");
        fs::write(paths.out_dir.join("a.qmdl"), b"data").expect("a log file");
        std::os::unix::fs::symlink(&outside, paths.root.join("to-outside")).expect("a folder link");
        std::os::unix::fs::symlink(outside.join("keep.txt"), paths.root.join("to-file"))
            .expect("a file link");

        remove_logger_folder(&paths).expect("the removal");

        assert!(
            !base.join(STATE_FOLDER_NAME).exists(),
            "the logger folder is gone"
        );
        assert!(
            outside.join("keep.txt").exists(),
            "the target of a link stays"
        );
    }

    #[test]
    fn a_link_in_the_place_of_the_logger_folder_is_not_removed() {
        let sandbox = Sandbox::new("remove-link");
        let outside = sandbox.outside();
        let base = sandbox.base();
        std::os::unix::fs::symlink(&outside, base.join(STATE_FOLDER_NAME)).expect("a link");

        let result = remove_logger_folder(&MdlogPaths::below(&base));

        assert!(matches!(result, Err(MdlogError::Io { op, .. }) if op == FOLDER_UNSAFE_OP));
        assert!(
            outside.join("keep.txt").exists(),
            "the folder behind the link stays"
        );
    }

    #[test]
    fn a_missing_logger_folder_is_not_an_error() {
        let sandbox = Sandbox::new("remove-none");
        remove_logger_folder(&MdlogPaths::below(&sandbox.base())).expect("nothing to remove");
    }

    #[test]
    fn qmdl_extension_check() {
        assert!(is_qmdl(Path::new("/x/diag_log_1.qmdl")));
        assert!(!is_qmdl(Path::new("/x/diag_log_1.qmdl.tmp")));
        assert!(!is_qmdl(Path::new("/x/mask.cfg")));
        assert!(!is_qmdl(Path::new("/x/qmdl")));
    }
}
