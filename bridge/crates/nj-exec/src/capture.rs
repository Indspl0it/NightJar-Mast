//! Byte-capped capture of a command's stdout and stderr.
//!
//! A reader keeps draining a pipe after its buffer is full, so the child never
//! blocks on a full pipe. Bytes past the cap are counted, not kept.

/// Most stdout bytes kept from one command.
pub const STDOUT_CAP_BYTES: usize = 65_536;
/// Most stderr bytes kept from one command.
pub const STDERR_CAP_BYTES: usize = 16_384;

/// Byte caps for the two output pipes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct OutputCaps {
    /// Most stdout bytes kept.
    pub stdout: usize,
    /// Most stderr bytes kept.
    pub stderr: usize,
}

impl OutputCaps {
    /// The caps every fixed command uses.
    pub const DEFAULT: Self = Self {
        stdout: STDOUT_CAP_BYTES,
        stderr: STDERR_CAP_BYTES,
    };
}

impl Default for OutputCaps {
    fn default() -> Self {
        Self::DEFAULT
    }
}

/// Bytes read from one pipe, kept up to a cap.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct CappedBuffer {
    data: Vec<u8>,
    cap: usize,
    dropped: u64,
    read_error: bool,
}

impl CappedBuffer {
    /// Makes an empty buffer that keeps at most `cap` bytes.
    pub fn new(cap: usize) -> Self {
        Self {
            data: Vec::new(),
            cap,
            dropped: 0,
            read_error: false,
        }
    }

    /// Keeps as much of `chunk` as the cap allows and counts the rest.
    pub fn push(&mut self, chunk: &[u8]) {
        let room = self.cap.saturating_sub(self.data.len());
        // When the chunk is shorter than the room, all of it fits.
        let (kept, rest) = chunk
            .split_at_checked(room)
            .unwrap_or((chunk, Default::default()));
        self.data.extend_from_slice(kept);
        let lost = u64::try_from(rest.len()).unwrap_or(u64::MAX);
        self.dropped = self.dropped.saturating_add(lost);
    }

    /// Records that the pipe read failed before end of file.
    pub fn mark_read_error(&mut self) {
        self.read_error = true;
    }

    /// The bytes kept.
    pub fn data(&self) -> &[u8] {
        &self.data
    }

    /// The count of bytes read past the cap and not kept.
    pub fn dropped(&self) -> u64 {
        self.dropped
    }

    /// True when the pipe read failed before end of file.
    pub fn had_read_error(&self) -> bool {
        self.read_error
    }
}

/// The captured output of one command.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct CapturedOutput {
    /// Kept stdout bytes, at most the stdout cap.
    pub stdout: Vec<u8>,
    /// Kept stderr bytes, at most the stderr cap.
    pub stderr: Vec<u8>,
    /// Stdout bytes read past the cap.
    pub stdout_dropped: u64,
    /// Stderr bytes read past the cap.
    pub stderr_dropped: u64,
    /// True only when both pipes were read to end of file with no read error.
    /// False means part of the output can be missing.
    pub complete: bool,
}

impl CapturedOutput {
    /// Builds the result from the two pipe buffers. An absent buffer means
    /// that pipe could not be read, so the output is not complete.
    pub fn from_buffers(stdout: Option<CappedBuffer>, stderr: Option<CappedBuffer>) -> Self {
        let complete = matches!(
            (&stdout, &stderr),
            (Some(out), Some(err)) if !out.had_read_error() && !err.had_read_error()
        );
        let stdout = stdout.unwrap_or_default();
        let stderr = stderr.unwrap_or_default();
        Self {
            stdout_dropped: stdout.dropped,
            stderr_dropped: stderr.dropped,
            stdout: stdout.data,
            stderr: stderr.data,
            complete,
        }
    }

    /// True when a pipe produced more bytes than its cap.
    pub fn truncated(&self) -> bool {
        self.stdout_dropped > 0 || self.stderr_dropped > 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn buffer_keeps_bytes_under_the_cap() {
        let mut buffer = CappedBuffer::new(8);
        buffer.push(b"abc");
        buffer.push(b"de");
        assert_eq!(buffer.data(), b"abcde");
        assert_eq!(buffer.dropped(), 0);
    }

    #[test]
    fn buffer_counts_bytes_past_the_cap() {
        let mut buffer = CappedBuffer::new(4);
        buffer.push(b"abc");
        buffer.push(b"defgh");
        buffer.push(b"ij");
        assert_eq!(buffer.data(), b"abcd");
        assert_eq!(buffer.dropped(), 6);
    }

    #[test]
    fn buffer_with_exact_fit_drops_nothing() {
        let mut buffer = CappedBuffer::new(3);
        buffer.push(b"abc");
        assert_eq!(buffer.data(), b"abc");
        assert_eq!(buffer.dropped(), 0);
        buffer.push(b"");
        assert_eq!(buffer.dropped(), 0);
    }

    #[test]
    fn zero_cap_keeps_nothing() {
        let mut buffer = CappedBuffer::new(0);
        buffer.push(b"abc");
        assert!(buffer.data().is_empty());
        assert_eq!(buffer.dropped(), 3);
    }

    #[test]
    fn output_is_complete_only_with_both_pipes_read_cleanly() {
        let clean =
            CapturedOutput::from_buffers(Some(CappedBuffer::new(4)), Some(CappedBuffer::new(4)));
        assert!(clean.complete);

        let missing = CapturedOutput::from_buffers(Some(CappedBuffer::new(4)), None);
        assert!(!missing.complete);

        let mut failed = CappedBuffer::new(4);
        failed.mark_read_error();
        let broken = CapturedOutput::from_buffers(Some(failed), Some(CappedBuffer::new(4)));
        assert!(!broken.complete);
    }

    #[test]
    fn output_reports_truncation() {
        let mut out = CappedBuffer::new(2);
        out.push(b"abcd");
        let output = CapturedOutput::from_buffers(Some(out), Some(CappedBuffer::new(2)));
        assert_eq!(output.stdout, b"ab");
        assert_eq!(output.stdout_dropped, 2);
        assert!(output.truncated());
    }
}
