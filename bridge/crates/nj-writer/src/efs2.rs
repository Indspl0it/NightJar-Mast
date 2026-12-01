//! The EFS2 write executor: the only code that changes a modem file.
//!
//! [`Efs2Executor::execute`] takes a raw `WriteRequest`, runs the gate itself ([`gate::check`])
//! and only then touches the modem. No public function writes a file without the gate, except
//! [`Efs2Executor::revert`], which only puts back the prior value of an open mutation log entry.
//!
//! The write sequence follows the reference tool (`efs2_set_fakebs.py`):
//!
//! 1. Read the prior value: the bytes, or absent. The read refuses a path with a symbolic link or
//!    a directory in it, so a link cannot lead a write to a banned item. When the read fails, the
//!    write still runs and the answer says that the old value is not saved.
//! 2. Compare it with `expect_prev`. A mismatch gives `REFUSED_PREV_MISMATCH`.
//! 3. Append a `pending` mutation log line (synced to disk). When the line cannot be written,
//!    the write still runs and the answer says that the old value is not saved.
//! 4. OPEN (`O_WRONLY | O_CREAT | O_TRUNC`, mode `0o644`), WRITE in pieces, CLOSE. A remove is
//!    one UNLINK.
//! 5. Read the value back. Equal to the new value: append `verified`, answer `WRITTEN`.
//!    Otherwise answer `IO_ERROR` with the value that was read. A failed change is reported, not
//!    repaired: nothing is written back, and the entry stays `pending`, so restore-all can put
//!    the prior value back.
//!
//! The modem replies are untrusted: every field is checked against the bytes that remain.
//!
//! Message layouts (from `efs2_write_test.py`, proven on the reference phone):
//!
//! * OPEN: `u32 oflag | u32 mode | path\0`, reply `i32 fd | u32 errno`.
//! * WRITE (`0x05`): `i32 fd | u32 offset | data`, reply `i32 fd | u32 offset | u32 count |
//!   u32 errno`.
//! * CLOSE: `i32 fd`, reply `i32 errno`.
//! * UNLINK (`0x08`): `path\0`, reply `u32 errno`.

use nj_efs2::wire::{self, DIAG_ERROR_CODES, ECHO_SEARCH_WINDOW, ENOENT, MAX_REPLY_LEN, Op};
use nj_efs2::{Efs2Client, Efs2Error, Efs2Path, Efs2Port};
use nj_proto::v1::WriteRequest;
use nj_proto::v1::WriteResult;
use nj_proto::v1::write_request::{ExpectPrev, Target};
use nj_proto::v1::write_result::Status;

use crate::bans;
use crate::gate::{self, GateContext, MutationKind};
use crate::log::MutationLog;
use crate::log::entry::{Entry, EntryState, MAX_VALUE_BYTES, Value};

/// The EFS2 WRITE opcode.
pub const OPCODE_WRITE: u16 = 0x05;
/// The EFS2 UNLINK opcode.
pub const OPCODE_UNLINK: u16 = 0x08;
/// Open for writing only.
pub const O_WRONLY: u32 = 0x01;
/// Create the file when it does not exist.
pub const O_CREAT: u32 = 0x40;
/// Cut the file to length 0.
pub const O_TRUNC: u32 = 0x200;
/// The open flags of a write: `O_WRONLY | O_CREAT | O_TRUNC`.
pub const WRITE_OPEN_FLAGS: u32 = O_WRONLY | O_CREAT | O_TRUNC;
/// The mode of a created file.
pub const FILE_MODE: u32 = 0o644;
/// The most data bytes in one WRITE request.
pub const WRITE_CHUNK: usize = 512;
/// The prefix of an EFS2 target in the mutation log.
pub const TARGET_PREFIX: &str = "efs:";

/// The WRITE reply payload: four 4-byte fields.
const WRITE_REPLY_LEN: usize = 16;

/// What an executor needs from the bridge around it.
pub trait ExecEnv {
    /// `CLOCK_BOOTTIME` now, in nanoseconds, for the mutation log.
    fn now_ns(&self) -> u64;
}

/// The result of a revert of one mutation log entry.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RevertOutcome {
    /// The prior value was written back and read back. `recorded` is false when the `restored`
    /// line could not be appended; the entry then stays open and the next restore checks it again.
    Reverted {
        /// True when the `restored` line is in the mutation log.
        recorded: bool,
    },
    /// The target already held the prior value. Nothing was written.
    AlreadyPrior {
        /// True when the `restored` line is in the mutation log.
        recorded: bool,
    },
    /// The mutation log has no open entry for this transaction and target.
    NotOpen,
    /// The revert is not allowed. Nothing was written.
    Refused(&'static str),
    /// The revert ran but the prior value is not in place. The entry stays open.
    Failed(&'static str),
}

/// Why a modem file operation failed. A fixed text without request data.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct OpFailure(&'static str);

/// What a read of the current value found.
#[derive(Clone, Debug, PartialEq, Eq)]
enum Current {
    Value(Value),
    /// The path holds a link or a directory, or is outside the modem file area.
    NotAFile,
    /// The file is longer than the limit of the read.
    TooLarge,
    /// The read failed.
    Failed,
}

/// Writes and reverts modem files over an [`Efs2Port`].
pub struct Efs2Executor<P: Efs2Port> {
    client: Efs2Client<P>,
}

impl<P: Efs2Port> Efs2Executor<P> {
    /// An executor over this client.
    pub fn new(client: Efs2Client<P>) -> Self {
        Self { client }
    }

    /// The client, for session handling (for example after a modem restart).
    pub fn client_mut(&mut self) -> &mut Efs2Client<P> {
        &mut self.client
    }

    /// Runs one write request: the gate, then the sequence in the module comment.
    pub fn execute(
        &mut self,
        request: &WriteRequest,
        ctx: &GateContext<'_>,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> WriteResult {
        let approved = match gate::check(request, ctx) {
            Ok(approved) => approved,
            Err(refusal) => {
                log::info!("efs2 write refused: {}", refusal.reason);
                return result(request, refusal.status, None);
            }
        };
        let (Some(Target::EfsPath(path_text)), MutationKind::Efs2) =
            (&request.target, approved.kind)
        else {
            return result(request, Status::RefusedAllowlist, None);
        };
        let Ok(path) = Efs2Path::parse(path_text) else {
            return result(request, Status::RefusedAllowlist, None);
        };
        let prior = match self.read_current(&path, MAX_VALUE_BYTES) {
            Current::Value(value) => Some(value),
            // A prior value larger than a log entry holds cannot be saved. The write still runs and
            // the answer says that the old value was not saved.
            Current::TooLarge => {
                log::warn!(
                    "efs2 write: the prior value is too large to save, the write runs anyway"
                );
                None
            }
            // The path holds a link or a directory: a file write cannot work there.
            Current::NotAFile => return result(request, Status::IoError, None),
            Current::Failed => {
                log::warn!("efs2 write: the prior value cannot be read, the write runs anyway");
                None
            }
        };
        if let Some(prior) = &prior
            && !matches_expected(prior, request.expect_prev.as_ref())
        {
            return result(request, Status::RefusedPrevMismatch, None);
        }
        let new = if request.unlink {
            Value::Absent
        } else {
            Value::Bytes(request.bytes.clone())
        };
        if prior.as_ref() == Some(&new) {
            // Nothing to change: the target already holds the new value.
            return result(request, Status::Written, Some(&new));
        }
        let mut open = None;
        if let Some(prior) = &prior {
            let entry = Entry {
                txn: request.txn_id,
                ts: env.now_ns(),
                kind: MutationKind::Efs2,
                target: approved.target.clone(),
                prev: prior.clone(),
                new: new.clone(),
                state: EntryState::Pending,
            };
            match log.append(&entry) {
                Ok(()) => open = Some(entry),
                Err(err) => log::warn!(
                    "efs2 write runs without a saved old value, the mutation log refused the \
                     entry: {err}"
                ),
            }
        }
        let saved = open.is_some();
        let applied = self.apply(&path, &new);
        let after = self.read_current(&path, MAX_VALUE_BYTES);
        if applied.is_ok() && after == Current::Value(new.clone()) {
            if let Some(entry) = open.as_mut() {
                close_entry(log, entry, EntryState::Verified, env);
            }
            return unsaved_unless(result(request, Status::Written, Some(&new)), saved);
        }
        if let Err(OpFailure(why)) = applied {
            log::warn!("efs2 write failed: {why}");
        } else {
            log::warn!("efs2 write read back another value");
        }
        // A failed change is reported, not repaired: nothing is written back. The entry stays
        // open, so Restore everything can still put the prior value back.
        let answer = match after {
            Current::Value(value) => result(request, Status::IoError, Some(&value)),
            _ => result(request, Status::IoError, None),
        };
        unsaved_unless(answer, saved)
    }

    /// Puts back the prior value of the open mutation log entry of `txn` and `target`.
    ///
    /// A revert moves back to the stock value. It does not read the active profile either: the profile can change after the write (a
    /// new profile, or no profile after a restart), and the value the modem held before must
    /// still go back to the path that the entry records. Only what no profile can change is
    /// checked: the path is canonical and not in the compiled-in ban table, the prior value fits
    /// the log value limit, and the path holds no link or directory. A prior value that was
    /// absent is restored with UNLINK; other prior values are written back.
    pub fn revert(
        &mut self,
        txn: u64,
        target: &str,
        log: &mut MutationLog,
        env: &dyn ExecEnv,
    ) -> RevertOutcome {
        let mut entry = match open_entry(log, txn, target, MutationKind::Efs2) {
            Ok(entry) => entry,
            Err(outcome) => return outcome,
        };
        let Some(path_text) = entry.target.strip_prefix(TARGET_PREFIX) else {
            return RevertOutcome::Refused("the entry target is not a modem file");
        };
        if bans::check_path(path_text).is_some() {
            return RevertOutcome::Refused("the target is banned");
        }
        if let Value::Bytes(bytes) = &entry.prev
            && bytes.len() > MAX_VALUE_BYTES
        {
            return RevertOutcome::Refused("the prior value is larger than the log allows");
        }
        let Ok(path) = Efs2Path::parse(path_text) else {
            return RevertOutcome::Refused("the entry path is not valid");
        };
        let prior = entry.prev.clone();
        // Read with the largest log value size: the current value may be the new value or a
        // partial write of any length.
        match self.read_current(&path, MAX_VALUE_BYTES) {
            Current::Value(value) if value == prior => {
                let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
                return RevertOutcome::AlreadyPrior { recorded };
            }
            Current::NotAFile => {
                return RevertOutcome::Refused("the path is a link or a directory");
            }
            Current::Value(_) | Current::TooLarge | Current::Failed => {}
        }
        if let Err(OpFailure(why)) = self.apply(&path, &prior) {
            log::warn!("efs2 revert failed: {why}");
        }
        match self.read_current(&path, MAX_VALUE_BYTES) {
            Current::Value(value) if value == prior => {
                let recorded = close_entry(log, &mut entry, EntryState::Restored, env);
                RevertOutcome::Reverted { recorded }
            }
            _ => RevertOutcome::Failed("the prior value is not in place after the revert"),
        }
    }

    /// Reads the current value of `path`, at most `limit` bytes.
    fn read_current(&mut self, path: &Efs2Path, limit: usize) -> Current {
        match self.client.read_file(path, limit) {
            Ok(bytes) => Current::Value(Value::Bytes(bytes)),
            Err(err) if err.is_not_found() => Current::Value(Value::Absent),
            Err(Efs2Error::TooLarge { .. }) => Current::TooLarge,
            Err(Efs2Error::WrongType { .. } | Efs2Error::Path(_)) => Current::NotAFile,
            Err(err) => {
                log::warn!("efs2 read failed: {err}");
                Current::Failed
            }
        }
    }

    /// The current value of the file that `target` names, in the log value form (`Absent` for a
    /// file that does not exist), for the restore plan. `None` when the target is not a modem file
    /// target, the path is not valid, or the read fails or is too large. It never writes.
    pub fn current_target_value(&mut self, target: &str) -> Option<Value> {
        let path_text = target.strip_prefix(TARGET_PREFIX)?;
        let path = Efs2Path::parse(path_text).ok()?;
        match self.read_current(&path, MAX_VALUE_BYTES) {
            Current::Value(value) => Some(value),
            Current::NotAFile | Current::TooLarge | Current::Failed => None,
        }
    }

    /// Makes `path` hold `value`: UNLINK for absent, otherwise OPEN, WRITE, CLOSE.
    fn apply(&mut self, path: &Efs2Path, value: &Value) -> Result<(), OpFailure> {
        match value {
            Value::Absent => self.unlink(path),
            Value::Bytes(bytes) => self.write_file(path, bytes),
        }
    }

    fn unlink(&mut self, path: &Efs2Path) -> Result<(), OpFailure> {
        let reply = self.send(&encode_unlink(path))?;
        let payload = reply_payload(&reply, OPCODE_UNLINK).ok_or(OpFailure("bad UNLINK reply"))?;
        match read_u32(payload, 0) {
            // A file that is already gone is the wanted end state.
            Some(0 | ENOENT) => Ok(()),
            Some(_) => Err(OpFailure("UNLINK failed with an errno")),
            None => Err(OpFailure("short UNLINK reply")),
        }
    }

    fn write_file(&mut self, path: &Efs2Path, bytes: &[u8]) -> Result<(), OpFailure> {
        let reply = self.send(&encode_open_write(path))?;
        let open = wire::decode_open(&reply).map_err(|_| OpFailure("bad OPEN reply"))?;
        if open.errno != 0 {
            return Err(OpFailure("OPEN failed with an errno"));
        }
        let written = self.write_chunks(open.fd, bytes);
        // Close also after a failed WRITE, so the modem keeps no open file.
        let closed = self.close(open.fd);
        written.and(closed)
    }

    fn write_chunks(&mut self, fd: i32, bytes: &[u8]) -> Result<(), OpFailure> {
        let mut offset: usize = 0;
        for chunk in bytes.chunks(WRITE_CHUNK) {
            let offset_u32 = u32::try_from(offset).map_err(|_| OpFailure("offset too large"))?;
            let reply = self.send(&encode_write(fd, offset_u32, chunk))?;
            let payload =
                reply_payload(&reply, OPCODE_WRITE).ok_or(OpFailure("bad WRITE reply"))?;
            if payload.len() < WRITE_REPLY_LEN {
                return Err(OpFailure("short WRITE reply"));
            }
            let count = read_u32(payload, 8).ok_or(OpFailure("short WRITE reply"))?;
            let errno = read_u32(payload, 12).ok_or(OpFailure("short WRITE reply"))?;
            if errno != 0 {
                return Err(OpFailure("WRITE failed with an errno"));
            }
            if usize::try_from(count).ok() != Some(chunk.len()) {
                return Err(OpFailure("WRITE wrote another number of bytes"));
            }
            offset = offset
                .checked_add(chunk.len())
                .ok_or(OpFailure("offset too large"))?;
        }
        Ok(())
    }

    fn close(&mut self, fd: i32) -> Result<(), OpFailure> {
        let reply = self.send(&wire::encode_close(fd))?;
        match wire::decode_close(&reply, Op::Close) {
            Ok(0) => Ok(()),
            Ok(_) => Err(OpFailure("CLOSE failed with an errno")),
            Err(_) => Err(OpFailure("bad CLOSE reply")),
        }
    }

    fn send(&mut self, request: &[u8]) -> Result<Vec<u8>, OpFailure> {
        self.client
            .port_mut()
            .request(request)
            .map_err(|_| OpFailure("the EFS2 request got no reply"))
    }
}

/// True when the prior value is the exact expected value. A request that names no exact value
/// (nothing, "any", or "absent" set to false) applies to whatever the value is now.
fn matches_expected(prior: &Value, expect: Option<&ExpectPrev>) -> bool {
    match (expect, prior) {
        (Some(ExpectPrev::PrevBytes(expected)), Value::Bytes(bytes)) => expected == bytes,
        (Some(ExpectPrev::Absent(true)), Value::Absent) => true,
        (Some(ExpectPrev::PrevBytes(_) | ExpectPrev::Absent(true)), _) => false,
        (None | Some(ExpectPrev::Any(_) | ExpectPrev::Absent(false)), _) => true,
    }
}

/// The latest line of `txn` and `target` when it is open and of `kind`.
pub(crate) fn open_entry(
    log: &MutationLog,
    txn: u64,
    target: &str,
    kind: MutationKind,
) -> Result<Entry, RevertOutcome> {
    let scan = log
        .scan()
        .map_err(|_| RevertOutcome::Failed("the mutation log cannot be read"))?;
    scan.open_entries()
        .into_iter()
        .find(|e| e.txn == txn && e.target == target && e.kind == kind)
        .ok_or(RevertOutcome::NotOpen)
}

/// Appends the final line of `entry` with `state`. Returns false when the append failed; the
/// entry then stays as it was in the log, and restore-all checks it again.
pub(crate) fn close_entry(
    log: &mut MutationLog,
    entry: &mut Entry,
    state: EntryState,
    env: &dyn ExecEnv,
) -> bool {
    entry.state = state;
    entry.ts = env.now_ns();
    match log.append(entry) {
        Ok(()) => true,
        Err(err) => {
            log::warn!("mutation log: the {state:?} line was not written: {err}");
            false
        }
    }
}

/// Marks `answer` as a write that ran without a saved old value, unless `saved` is true.
pub(crate) fn unsaved_unless(mut answer: WriteResult, saved: bool) -> WriteResult {
    answer.old_value_not_saved = !saved;
    answer
}

/// A `WriteResult` for `request`.
pub(crate) fn result(
    request: &WriteRequest,
    status: Status,
    readback: Option<&Value>,
) -> WriteResult {
    let (readback, readback_absent) = match readback {
        Some(Value::Bytes(bytes)) => (bytes.clone(), false),
        Some(Value::Absent) => (Vec::new(), true),
        None => (Vec::new(), false),
    };
    WriteResult {
        txn_id: request.txn_id,
        status: status as i32,
        readback,
        readback_absent,
        request_id: request.request_id,
        old_value_not_saved: false,
    }
}

fn header(opcode: u16) -> [u8; 4] {
    let [lo, hi] = opcode.to_le_bytes();
    [wire::SUBSYS_CMD, wire::SUBSYS_FS, lo, hi]
}

fn push_path(out: &mut Vec<u8>, path: &Efs2Path) {
    out.extend_from_slice(path.as_str().as_bytes());
    out.push(0);
}

/// OPEN for writing: `u32 oflag | u32 mode | path\0`.
pub fn encode_open_write(path: &Efs2Path) -> Vec<u8> {
    let mut out = Vec::with_capacity(path.as_str().len().saturating_add(13));
    out.extend_from_slice(&Op::Open.header());
    out.extend_from_slice(&WRITE_OPEN_FLAGS.to_le_bytes());
    out.extend_from_slice(&FILE_MODE.to_le_bytes());
    push_path(&mut out, path);
    out
}

/// WRITE: `i32 fd | u32 offset | data`.
pub fn encode_write(fd: i32, offset: u32, data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(data.len().saturating_add(12));
    out.extend_from_slice(&header(OPCODE_WRITE));
    out.extend_from_slice(&fd.to_le_bytes());
    out.extend_from_slice(&offset.to_le_bytes());
    out.extend_from_slice(data);
    out
}

/// UNLINK: `path\0`.
pub fn encode_unlink(path: &Efs2Path) -> Vec<u8> {
    let mut out = Vec::with_capacity(path.as_str().len().saturating_add(5));
    out.extend_from_slice(&header(OPCODE_UNLINK));
    push_path(&mut out, path);
    out
}

/// The payload after the echoed header of `opcode`, searched in the first
/// [`ECHO_SEARCH_WINDOW`] bytes like the read-side decoder. `None` for a reply that is too long,
/// has no echo, or is a DIAG error reply that repeats the request.
fn reply_payload(reply: &[u8], opcode: u16) -> Option<&[u8]> {
    if reply.len() > MAX_REPLY_LEN {
        return None;
    }
    let echo = header(opcode);
    let mut rest = reply;
    let mut previous: Option<u8> = None;
    for _ in 0..=ECHO_SEARCH_WINDOW {
        if let Some(after) = rest.strip_prefix(echo.as_slice()) {
            if previous.is_some_and(|b| DIAG_ERROR_CODES.contains(&b)) {
                return None;
            }
            return Some(after);
        }
        let (&first, tail) = rest.split_first()?;
        previous = Some(first);
        rest = tail;
    }
    None
}

/// The little-endian `u32` at `at`, or `None` when the payload is too short.
fn read_u32(payload: &[u8], at: usize) -> Option<u32> {
    let end = at.checked_add(4)?;
    let bytes: [u8; 4] = payload.get(at..end)?.try_into().ok()?;
    Some(u32::from_le_bytes(bytes))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn path(text: &str) -> Result<Efs2Path, nj_efs2::PathError> {
        Efs2Path::parse(text)
    }

    #[test]
    fn request_layouts_follow_the_reference_tool() -> Result<(), nj_efs2::PathError> {
        let p = path("/nv/item_files/nightjar_test")?;
        let open = encode_open_write(&p);
        assert_eq!(open.get(..4), Some(&[0x4B, 0x13, 0x02, 0x00][..]));
        assert_eq!(open.get(4..8), Some(&0x241u32.to_le_bytes()[..]));
        assert_eq!(open.get(8..12), Some(&0o644u32.to_le_bytes()[..]));
        assert_eq!(open.last(), Some(&0));
        let write = encode_write(3, 512, &[1, 2]);
        assert_eq!(
            write,
            vec![0x4B, 0x13, 0x05, 0x00, 3, 0, 0, 0, 0, 2, 0, 0, 1, 2]
        );
        let unlink = encode_unlink(&p);
        assert_eq!(unlink.get(..4), Some(&[0x4B, 0x13, 0x08, 0x00][..]));
        Ok(())
    }

    #[test]
    fn reply_payload_finds_the_echo_and_refuses_error_replies() {
        let ok = [0x4B, 0x13, 0x08, 0x00, 0, 0, 0, 0];
        assert_eq!(reply_payload(&ok, OPCODE_UNLINK), Some(&[0u8, 0, 0, 0][..]));
        let wrapped = [0xAA, 0x4B, 0x13, 0x08, 0x00, 2, 0, 0, 0];
        assert_eq!(
            reply_payload(&wrapped, OPCODE_UNLINK),
            Some(&[2u8, 0, 0, 0][..])
        );
        let error = [0x13, 0x4B, 0x13, 0x08, 0x00];
        assert_eq!(reply_payload(&error, OPCODE_UNLINK), None);
        assert_eq!(reply_payload(&[0x4B, 0x13], OPCODE_UNLINK), None);
        assert_eq!(read_u32(&[1, 0, 0], 0), None);
        assert_eq!(read_u32(&[1, 0, 0, 0], usize::MAX), None);
    }

    #[test]
    fn an_exact_expected_value_must_match_and_no_expectation_always_matches() {
        let bytes = Value::Bytes(vec![1]);
        assert!(matches_expected(
            &bytes,
            Some(&ExpectPrev::PrevBytes(vec![1]))
        ));
        assert!(!matches_expected(
            &bytes,
            Some(&ExpectPrev::PrevBytes(vec![0]))
        ));
        assert!(!matches_expected(&bytes, Some(&ExpectPrev::Absent(true))));
        assert!(matches_expected(
            &Value::Absent,
            Some(&ExpectPrev::Absent(true))
        ));
        assert!(!matches_expected(
            &Value::Absent,
            Some(&ExpectPrev::PrevBytes(vec![1]))
        ));
        for open in [
            None,
            Some(&ExpectPrev::Any(true)),
            Some(&ExpectPrev::Absent(false)),
        ] {
            assert!(matches_expected(&Value::Absent, open));
            assert!(matches_expected(&bytes, open));
        }
    }
}
