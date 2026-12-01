//! The QMI writer key.
//!
//! `nj_qmi::WriterKey::claim` is banned in every crate by a `disallowed-methods` entry in the
//! bridge clippy configuration. The guarded writer is the one crate allowed to call it, and only
//! here. The key stays inside this crate: [`claim_writer_key`] is not public, so no other crate
//! can hold it or make a mutating QMI message.

use nj_qmi::WriterKey;

/// Claims the one QMI writer key of the process. Returns `None` when it is already claimed.
///
/// The executors call it once at bridge start, before any other component starts, and keep the
/// key for the life of the process.
///
/// ALLOWED: the guarded writer is the only component that may hold the QMI writer key. Every
/// mutating QMI message it makes passes the gate first. The ban on this call in other crates
/// keeps that true, and the one-claim rule in nj-qmi stops a second holder at run time. The
/// allow covers this one function, which holds nothing but the call.
#[allow(
    dead_code,
    reason = "called by the write executors, which the executor task adds"
)]
#[allow(
    clippy::disallowed_methods,
    reason = "the guarded writer is the one allowed holder of the QMI writer key"
)]
pub(crate) fn claim_writer_key() -> Option<WriterKey> {
    WriterKey::claim()
}

#[cfg(test)]
mod tests {
    use super::*;

    // The only test in this crate that claims the key: the claim is once per process.
    #[test]
    fn key_can_be_claimed_once_per_process() {
        let first = claim_writer_key();
        assert!(first.is_some());
        assert!(claim_writer_key().is_none());
    }
}
