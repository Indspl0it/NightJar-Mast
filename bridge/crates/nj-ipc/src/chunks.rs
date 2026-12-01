//! Payloads that are too large for one frame, in parts (`PayloadChunk`).
//!
//! * [`Assembler`] joins the parts of a chunked `Command`. The session gives it every `Command`.
//!   A command without parts passes through. Parts are kept in memory until the last part comes,
//!   then checked. No timer drops a part that never gets its last part: the parts of an
//!   unfinished command stay only as long as the connection, which holds at most
//!   [`MAX_PENDING_COMMANDS`] unfinished commands and [`MAX_CHUNKED_PAYLOAD_BYTES`] bytes in
//!   all, and the end of the connection drops them.
//! * [`split_result`] cuts a large `CommandResult` into parts for the app.
//!
//! The rules are in the contract comment of `PayloadChunk`. A part that breaks a rule makes the
//! whole payload invalid: the assembler drops every part of that command, and the bridge answers
//! with `STATUS_ERROR` and the error code [`CHUNK_INVALID`].

use nj_proto::v1::{Command, CommandResult, PayloadChunk, command_result};
use sha2::{Digest, Sha256};

use crate::limits::SHA256_BYTES;

/// The error code of the answer to an invalid chunked command.
pub const CHUNK_INVALID: &str = "chunk_invalid";

/// The largest joined payload of a chunked command or result: 16 MiB.
pub const MAX_CHUNKED_PAYLOAD_BYTES: usize = 16_777_216;

/// A payload of this size or less goes in one frame. A larger result goes out in parts, and the
/// app sends a larger command in parts.
pub const WHOLE_PAYLOAD_MAX_BYTES: usize = 786_432;

/// The bytes of payload in one part of a chunked result.
pub const RESULT_PART_BYTES: usize = 524_288;

/// The most chunked commands that wait for their last part on one connection.
pub const MAX_PENDING_COMMANDS: usize = 2;

/// What [`Assembler::push`] decided.
#[derive(Debug, Clone, PartialEq)]
pub enum Joined {
    /// A complete command: it had no parts, or this was its last valid part. The payload is the
    /// joined payload and `chunk` is not set.
    Whole(Command),
    /// A valid part that is not the last. Nothing to do yet.
    Waiting,
    /// The parts of this command ID are invalid and dropped. The bridge answers
    /// `STATUS_ERROR` with [`CHUNK_INVALID`].
    Invalid(u64),
}

#[derive(Debug)]
struct Pending {
    /// The first part, without its payload: the kind, the time limit and the read-only flag of
    /// the command. Later parts must repeat them.
    head: Command,
    /// The index that the next part must have.
    next_index: u32,
    /// The joined payload so far.
    bytes: Vec<u8>,
}

/// Joins the parts of chunked commands.
#[derive(Debug, Default)]
pub struct Assembler {
    pending: Vec<Pending>,
}

impl Assembler {
    /// Makes an assembler with no waiting command.
    pub fn new() -> Self {
        Self::default()
    }

    /// The number of commands that wait for more parts.
    pub fn waiting(&self) -> usize {
        self.pending.len()
    }

    /// The bytes held for commands that wait for more parts.
    pub fn held_bytes(&self) -> usize {
        self.pending
            .iter()
            .fold(0usize, |sum, part| sum.saturating_add(part.bytes.len()))
    }

    /// Takes one received command.
    pub fn push(&mut self, mut command: Command) -> Joined {
        let id = command.id;
        // Id 0 is refused by the session, with or without parts.
        let Some(chunk) = command.chunk.take() else {
            // A whole command. It ends any unfinished parts of the same ID: the app starts again.
            self.drop_id(id);
            return Joined::Whole(command);
        };
        if id == 0 {
            return Joined::Whole(command);
        }
        let position = self.pending.iter().position(|p| p.head.id == id);
        if chunk.index == 0 {
            if position.is_some() {
                // A repeated first part.
                self.drop_id(id);
                return Joined::Invalid(id);
            }
            if self.pending.len() >= MAX_PENDING_COMMANDS {
                return Joined::Invalid(id);
            }
            return self.start(command, &chunk);
        }
        let Some(position) = position else {
            // A part without a first part.
            return Joined::Invalid(id);
        };
        self.continue_at(position, command, &chunk)
    }

    fn start(&mut self, mut command: Command, chunk: &PayloadChunk) -> Joined {
        let id = command.id;
        let payload = std::mem::take(&mut command.payload);
        if !self.fits(payload.len()) || !part_is_valid(chunk, payload.len()) {
            return Joined::Invalid(id);
        }
        if chunk.last {
            return finish(command, payload, chunk);
        }
        self.pending.push(Pending {
            head: command,
            next_index: 1,
            bytes: payload,
        });
        Joined::Waiting
    }

    fn continue_at(&mut self, position: usize, command: Command, chunk: &PayloadChunk) -> Joined {
        let id = command.id;
        let held_elsewhere = self.held_bytes();
        let Some(pending) = self.pending.get_mut(position) else {
            return Joined::Invalid(id);
        };
        let same_command = pending.head.kind == command.kind
            && pending.head.timeout_ms == command.timeout_ms
            && pending.head.read_only == command.read_only;
        let joined = pending.bytes.len().saturating_add(command.payload.len());
        let fits = joined <= MAX_CHUNKED_PAYLOAD_BYTES
            && held_elsewhere.saturating_add(command.payload.len()) <= MAX_CHUNKED_PAYLOAD_BYTES;
        if chunk.index != pending.next_index
            || !same_command
            || !fits
            || !part_is_valid(chunk, command.payload.len())
        {
            self.drop_id(id);
            return Joined::Invalid(id);
        }
        pending.bytes.extend_from_slice(&command.payload);
        pending.next_index = pending.next_index.saturating_add(1);
        if !chunk.last {
            return Joined::Waiting;
        }
        let done = self.pending.remove(position);
        finish(done.head, done.bytes, chunk)
    }

    /// True when `more` bytes fit with the bytes that wait already.
    fn fits(&self, more: usize) -> bool {
        more <= MAX_CHUNKED_PAYLOAD_BYTES
            && self.held_bytes().saturating_add(more) <= MAX_CHUNKED_PAYLOAD_BYTES
    }

    fn drop_id(&mut self, id: u64) {
        self.pending.retain(|p| p.head.id != id);
    }
}

/// The rules for one part alone: a part that is not the last has data, and only the last part
/// has the total size and the hash.
fn part_is_valid(chunk: &PayloadChunk, payload_len: usize) -> bool {
    if chunk.last {
        chunk.sha256.len() == SHA256_BYTES
    } else {
        payload_len > 0 && chunk.total_bytes == 0 && chunk.sha256.is_empty()
    }
}

/// Checks the joined payload against the last part and makes the whole command.
fn finish(mut head: Command, mut bytes: Vec<u8>, last: &PayloadChunk) -> Joined {
    let id = head.id;
    let size_ok = u64::try_from(bytes.len()).is_ok_and(|len| len == last.total_bytes);
    let hash_ok = Sha256::digest(&bytes).as_slice() == last.sha256.as_slice();
    if !size_ok || !hash_ok || bytes.len() > MAX_CHUNKED_PAYLOAD_BYTES {
        return Joined::Invalid(id);
    }
    head.payload = std::mem::take(&mut bytes);
    head.chunk = None;
    Joined::Whole(head)
}

/// Cuts a `CommandResult` into the frames to send. A result with a payload of
/// [`WHOLE_PAYLOAD_MAX_BYTES`] or less, and a result that already has a `chunk`, goes out as it
/// is. A larger payload goes out in parts of [`RESULT_PART_BYTES`]: every part but the last has
/// `STATUS_OK` and no error code, the last part has the real status and error code, the total
/// size and the SHA-256 hash. A payload over [`MAX_CHUNKED_PAYLOAD_BYTES`] cannot go out: the
/// answer is `STATUS_ERROR` with the error code `result_too_large`.
pub fn split_result(result: CommandResult) -> Vec<CommandResult> {
    if result.payload.len() <= WHOLE_PAYLOAD_MAX_BYTES || result.chunk.is_some() {
        return vec![result];
    }
    if result.payload.len() > MAX_CHUNKED_PAYLOAD_BYTES {
        return vec![CommandResult {
            id: result.id,
            status: command_result::Status::Error as i32,
            error_code: "result_too_large".to_owned(),
            payload: Vec::new(),
            chunk: None,
        }];
    }
    let digest = Sha256::digest(&result.payload).as_slice().to_vec();
    let total = u64::try_from(result.payload.len()).unwrap_or(u64::MAX);
    let count = result.payload.chunks(RESULT_PART_BYTES).count();
    result
        .payload
        .chunks(RESULT_PART_BYTES)
        .enumerate()
        .map(|(index, part)| {
            let last = index.saturating_add(1) == count;
            CommandResult {
                id: result.id,
                status: if last {
                    result.status
                } else {
                    command_result::Status::Ok as i32
                },
                error_code: if last {
                    result.error_code.clone()
                } else {
                    String::new()
                },
                payload: part.to_vec(),
                chunk: Some(PayloadChunk {
                    index: u32::try_from(index).unwrap_or(u32::MAX),
                    last,
                    total_bytes: if last { total } else { 0 },
                    sha256: if last { digest.clone() } else { Vec::new() },
                }),
            }
        })
        .collect()
}

/// Cuts a payload into the parts of a chunked command, as an app does. The first part carries
/// the kind and the other fields of `command`. Used by tests and by the fuzz target.
pub fn split_command(command: &Command, part_bytes: usize) -> Vec<Command> {
    let part_bytes = part_bytes.max(1);
    let digest = Sha256::digest(&command.payload).as_slice().to_vec();
    let total = u64::try_from(command.payload.len()).unwrap_or(u64::MAX);
    let count = command.payload.chunks(part_bytes).count();
    command
        .payload
        .chunks(part_bytes)
        .enumerate()
        .map(|(index, part)| {
            let last = index.saturating_add(1) == count;
            Command {
                payload: part.to_vec(),
                chunk: Some(PayloadChunk {
                    index: u32::try_from(index).unwrap_or(u32::MAX),
                    last,
                    total_bytes: if last { total } else { 0 },
                    sha256: if last { digest.clone() } else { Vec::new() },
                }),
                ..command.clone()
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn command(id: u64, size: usize) -> Command {
        Command {
            id,
            kind: 24,
            payload: (0..size)
                .map(|n| u8::try_from(n % 251).unwrap_or(0))
                .collect(),
            ..Command::default()
        }
    }

    fn join(parts: Vec<Command>) -> Vec<Joined> {
        let mut assembler = Assembler::new();
        parts.into_iter().map(|p| assembler.push(p)).collect()
    }

    fn first(parts: &[Command]) -> Command {
        parts.first().cloned().unwrap_or_default()
    }

    #[test]
    fn a_command_without_parts_passes_through() {
        let whole = command(1, 10);
        assert_eq!(join(vec![whole.clone()]), vec![Joined::Whole(whole)]);
    }

    #[test]
    fn parts_join_and_the_last_part_gives_the_command() {
        let whole = command(2, 2500);
        let joined = join(split_command(&whole, 1000));
        assert_eq!(joined.len(), 3);
        assert_eq!(joined.first(), Some(&Joined::Waiting));
        assert_eq!(joined.get(1), Some(&Joined::Waiting));
        assert_eq!(joined.get(2), Some(&Joined::Whole(whole)));
    }

    #[test]
    fn one_part_with_last_set_is_a_whole_payload() {
        let whole = command(3, 500);
        let joined = join(split_command(&whole, 1000));
        assert_eq!(joined, vec![Joined::Whole(whole)]);
    }

    #[test]
    fn a_gap_repeat_or_late_start_is_invalid() {
        let whole = command(4, 3000);
        let parts = split_command(&whole, 1000);
        let mut gap = parts.clone();
        gap.remove(1);
        assert_eq!(join(gap).last(), Some(&Joined::Invalid(4)));
        let mut repeat = parts.clone();
        repeat.insert(1, first(&parts));
        assert!(join(repeat).contains(&Joined::Invalid(4)));
        let late: Vec<Command> = parts.into_iter().skip(1).collect();
        assert_eq!(join(late).first(), Some(&Joined::Invalid(4)));
    }

    #[test]
    fn a_wrong_size_or_hash_is_invalid() {
        let whole = command(5, 2000);
        let mut parts = split_command(&whole, 1000);
        if let Some(chunk) = parts.last_mut().and_then(|c| c.chunk.as_mut()) {
            chunk.total_bytes = 1999;
        }
        assert_eq!(join(parts).last(), Some(&Joined::Invalid(5)));
        let mut parts = split_command(&whole, 1000);
        if let Some(chunk) = parts.last_mut().and_then(|c| c.chunk.as_mut()) {
            chunk.sha256 = vec![0; SHA256_BYTES];
        }
        assert_eq!(join(parts).last(), Some(&Joined::Invalid(5)));
        let mut parts = split_command(&whole, 1000);
        if let Some(chunk) = parts.last_mut().and_then(|c| c.chunk.as_mut()) {
            chunk.sha256 = vec![0; 5];
        }
        assert_eq!(join(parts).last(), Some(&Joined::Invalid(5)));
    }

    #[test]
    fn a_middle_part_with_a_hash_or_without_data_is_invalid() {
        let whole = command(6, 3000);
        let mut parts = split_command(&whole, 1000);
        if let Some(chunk) = parts.get_mut(1).and_then(|c| c.chunk.as_mut()) {
            chunk.total_bytes = 3000;
        }
        assert!(join(parts).contains(&Joined::Invalid(6)));
        let mut parts = split_command(&whole, 1000);
        if let Some(part) = parts.get_mut(1) {
            part.payload.clear();
        }
        assert!(join(parts).contains(&Joined::Invalid(6)));
    }

    #[test]
    fn a_part_that_changes_the_kind_is_invalid() {
        let whole = command(7, 2000);
        let mut parts = split_command(&whole, 1000);
        if let Some(part) = parts.get_mut(1) {
            part.kind = 23;
        }
        assert_eq!(join(parts).last(), Some(&Joined::Invalid(7)));
    }

    #[test]
    fn the_number_of_waiting_commands_and_the_bytes_held_are_capped() {
        let mut assembler = Assembler::new();
        let one = split_command(&command(1, 3000), 1000);
        assert_eq!(assembler.push(first(&one)), Joined::Waiting);
        let two = split_command(&command(2, 3000), 1000);
        assert_eq!(assembler.push(first(&two)), Joined::Waiting);
        // A third unfinished command does not fit.
        let three = split_command(&command(3, 3000), 1000);
        assert_eq!(assembler.push(first(&three)), Joined::Invalid(3));
        assert_eq!(assembler.waiting(), 2);
        assert_eq!(assembler.held_bytes(), 2000);

        let mut big = Assembler::new();
        let part = |index: u32| Command {
            id: 9,
            kind: 24,
            payload: vec![1; 4_000_000],
            chunk: Some(PayloadChunk {
                index,
                ..PayloadChunk::default()
            }),
            ..Command::default()
        };
        let results: Vec<Joined> = (0..6_u32).map(|index| big.push(part(index))).collect();
        // Four parts of 4,000,000 bytes fit under 16 MiB; the fifth does not.
        assert_eq!(results.get(3), Some(&Joined::Waiting));
        assert_eq!(results.get(4), Some(&Joined::Invalid(9)));
        assert_eq!(big.waiting(), 0);
        assert_eq!(big.held_bytes(), 0);
    }

    #[test]
    fn small_results_go_out_whole() {
        let result = CommandResult {
            id: 1,
            payload: vec![1; WHOLE_PAYLOAD_MAX_BYTES],
            ..CommandResult::default()
        };
        assert_eq!(split_result(result.clone()), vec![result]);
    }

    #[test]
    fn a_large_result_goes_out_in_parts_that_join_to_the_payload() {
        let payload: Vec<u8> = (0..1_300_000_usize)
            .map(|n| u8::try_from(n % 253).unwrap_or(0))
            .collect();
        let result = CommandResult {
            id: 12,
            status: command_result::Status::Timeout as i32,
            error_code: "some_code".to_owned(),
            payload: payload.clone(),
            chunk: None,
        };
        let parts = split_result(result);
        assert_eq!(parts.len(), 3);
        let joined: Vec<u8> = parts
            .iter()
            .flat_map(|p| p.payload.iter().copied())
            .collect();
        assert_eq!(joined, payload);
        for (index, part) in parts.iter().enumerate() {
            assert_eq!(part.id, 12);
            assert!(part.payload.len() <= RESULT_PART_BYTES);
            let chunk = part.chunk.clone().unwrap_or_default();
            assert_eq!(usize::try_from(chunk.index).unwrap_or(usize::MAX), index);
            let last = index.saturating_add(1) == parts.len();
            assert_eq!(chunk.last, last);
            if last {
                assert_eq!(part.status, command_result::Status::Timeout as i32);
                assert_eq!(part.error_code, "some_code");
                assert_eq!(chunk.total_bytes, 1_300_000);
                assert_eq!(chunk.sha256, Sha256::digest(&payload).as_slice());
            } else {
                assert_eq!(part.status, command_result::Status::Ok as i32);
                assert!(part.error_code.is_empty());
                assert_eq!(chunk.total_bytes, 0);
                assert!(chunk.sha256.is_empty());
            }
        }
    }

    #[test]
    fn a_result_over_the_cap_becomes_an_error() {
        let result = CommandResult {
            id: 3,
            payload: vec![0; MAX_CHUNKED_PAYLOAD_BYTES.saturating_add(1)],
            ..CommandResult::default()
        };
        let parts = split_result(result);
        assert_eq!(parts.len(), 1);
        let only = parts.first().cloned().unwrap_or_default();
        assert_eq!(only.status, command_result::Status::Error as i32);
        assert_eq!(only.error_code, "result_too_large");
        assert!(only.payload.is_empty());
    }

    #[test]
    fn every_result_part_fits_the_frame_limit() {
        use prost::Message;
        let result = CommandResult {
            id: 3,
            payload: vec![0xFF; 3_000_000],
            ..CommandResult::default()
        };
        for part in split_result(result) {
            assert!(part.encoded_len() < crate::limits::MAX_FRAME_BYTES);
        }
    }
}
