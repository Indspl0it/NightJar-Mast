//! Errors of the ring buffer.

/// An error from the ring buffer.
#[derive(Debug, thiserror::Error)]
pub enum RingError {
    /// A file system call failed.
    #[error("ring file input or output failed: {0}")]
    Io(#[from] std::io::Error),
    /// The ring capacity is outside the allowed range or not a multiple of 4096.
    #[error("ring capacity of {bytes} bytes is not allowed")]
    InvalidCapacity {
        /// The capacity that was asked for.
        bytes: u64,
    },
    /// The profile asks for a ring size outside 16 to 256 MiB.
    #[error("profile ring size of {mib} MiB is outside 16 to 256 MiB")]
    InvalidProfileSize {
        /// The size that the profile asked for.
        mib: u32,
    },
    /// The payload is longer than the ring accepts.
    #[error("payload of {len} bytes is longer than the limit of {max} bytes")]
    PayloadTooLarge {
        /// Payload length.
        len: usize,
        /// The limit for this ring.
        max: usize,
    },
    /// The entry kind is reserved for wrap markers.
    #[error("entry kind {0} is reserved for wrap markers")]
    ReservedKind(u16),
    /// The next sequence number does not fit in 64 bits.
    #[error("no sequence numbers are left")]
    SeqExhausted,
    /// Another open ring holds the file lock.
    #[error("another process or handle holds the ring file lock")]
    Locked,
    /// The ring path is a symbolic link or not the expected file type.
    #[error("the ring path is not a regular file or directory")]
    NotRegular,
    /// The memory map is not aligned to 8 bytes.
    #[error("the ring memory map is not aligned to 8 bytes")]
    MapMisaligned,
    /// An internal layout check failed. This does not occur unless the code has a defect.
    #[error("internal ring layout check failed")]
    Layout,
}
