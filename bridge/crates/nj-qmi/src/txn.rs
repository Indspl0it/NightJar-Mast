//! The transaction table of one QMI service.
//!
//! The table holds at most [`MAX_OUTSTANDING`] transactions. Each has a deadline. A slot is
//! freed when its caller takes the response, when the deadline passes without a response, or
//! when the service closes. A response that arrived before the deadline stays for its caller
//! for one more time limit after the deadline, then its slot is freed too, so a caller that
//! never waits cannot fill the table.
//!
//! Transaction IDs count up from 1, wrap from `0xFFFF` back to 1, never use 0, and never reuse
//! an ID that is still in the table or in the memory of timed-out IDs. A late response for a
//! timed-out ID can therefore never match a new transaction.

use std::collections::VecDeque;
use std::time::{Duration, Instant};

use crate::error::QmiError;
use crate::response::QmiResponse;

/// The largest number of outstanding transactions per service.
pub const MAX_OUTSTANDING: usize = 64;

/// The number of timed-out transaction IDs the table remembers, so that a late wait gets
/// [`QmiError::Timeout`] and not [`QmiError::UnknownTxn`].
pub const EXPIRED_MEMORY: usize = 64;

/// The outcome of a response that arrives for a transaction.
pub(crate) type Outcome = Result<QmiResponse, QmiError>;

#[derive(Debug)]
struct Slot {
    txn: u16,
    msg_id: u16,
    deadline: Instant,
    /// When a stored outcome that nobody took is dropped: one time limit after the deadline.
    keep_until: Instant,
    outcome: Option<Outcome>,
}

/// What [`TxnTable::complete`] did with a response.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Completion {
    /// The response is stored for its caller.
    Stored,
    /// No outstanding transaction has this ID. For example the transaction timed out.
    Unknown,
    /// The transaction exists, but the message ID is different.
    MsgMismatch,
    /// The transaction already has a response.
    Duplicate,
}

/// What [`TxnTable::take`] found.
#[derive(Debug)]
pub(crate) enum Take {
    /// The response, or the error that came instead. The slot is free.
    Ready(Outcome),
    /// No response yet. The deadline has not passed.
    Pending,
    /// The deadline passed. The slot is free.
    Expired {
        /// The message ID of the request.
        msg_id: u16,
    },
    /// The table has no record of the transaction.
    Unknown,
}

/// The outstanding transactions of one service.
#[derive(Debug)]
pub(crate) struct TxnTable {
    slots: Vec<Slot>,
    next: u16,
    expired: VecDeque<(u16, u16)>,
}

impl Default for TxnTable {
    fn default() -> Self {
        Self::new()
    }
}

impl TxnTable {
    /// Makes an empty table. The first ID is 1.
    pub(crate) fn new() -> Self {
        Self {
            slots: Vec::with_capacity(MAX_OUTSTANDING),
            next: 1,
            expired: VecDeque::with_capacity(EXPIRED_MEMORY),
        }
    }

    /// The earliest deadline of a transaction that still waits for its response, if any.
    pub(crate) fn next_deadline(&self) -> Option<Instant> {
        self.slots
            .iter()
            .filter(|s| s.outcome.is_none())
            .map(|s| s.deadline)
            .min()
    }

    /// The number of outstanding transactions, answered or not.
    pub(crate) fn len(&self) -> usize {
        self.slots.len()
    }

    /// Starts a transaction for `msg_id` and returns its ID.
    ///
    /// The deadline is `now + timeout`. When that time cannot be represented, the deadline is
    /// `now`, so the transaction times out at once and never waits forever.
    ///
    /// Returns `None` when the table is full.
    pub(crate) fn begin(&mut self, msg_id: u16, now: Instant, timeout: Duration) -> Option<u16> {
        if self.slots.len() >= MAX_OUTSTANDING {
            return None;
        }
        let txn = self.allocate()?;
        let deadline = now.checked_add(timeout).unwrap_or(now);
        self.slots.push(Slot {
            txn,
            msg_id,
            deadline,
            keep_until: deadline.checked_add(timeout).unwrap_or(deadline),
            outcome: None,
        });
        Some(txn)
    }

    /// Finds the next free ID: not 0, not in the table, not in the memory of timed-out IDs.
    /// At most 64 IDs are in the table and 64 in the memory, so the loop ends after at most
    /// 129 steps. The bound on the loop is the full ID space.
    fn allocate(&mut self) -> Option<u16> {
        for _ in 0..=u16::MAX {
            let candidate = self.next;
            // After u16::MAX the IDs start again at 1, because 0 is never a valid ID.
            self.next = self.next.checked_add(1).unwrap_or(1);
            let in_use = self.slots.iter().any(|s| s.txn == candidate)
                || self.expired.iter().any(|(t, _)| *t == candidate);
            if candidate != 0 && !in_use {
                return Some(candidate);
            }
        }
        None
    }

    /// Stores the outcome for a transaction.
    pub(crate) fn complete(&mut self, txn: u16, msg_id: u16, outcome: Outcome) -> Completion {
        let Some(slot) = self.slots.iter_mut().find(|s| s.txn == txn) else {
            return Completion::Unknown;
        };
        if slot.msg_id != msg_id {
            return Completion::MsgMismatch;
        }
        if slot.outcome.is_some() {
            return Completion::Duplicate;
        }
        slot.outcome = Some(outcome);
        Completion::Stored
    }

    /// Takes the outcome of a transaction, or tells why there is none.
    ///
    /// A stored outcome is returned even when the deadline has passed since it arrived, until
    /// one time limit after the deadline.
    pub(crate) fn take(&mut self, txn: u16, now: Instant) -> Take {
        let Some(pos) = self.slots.iter().position(|s| s.txn == txn) else {
            if let Some((_, msg_id)) = self.expired.iter().find(|(t, _)| *t == txn) {
                return Take::Expired { msg_id: *msg_id };
            }
            return Take::Unknown;
        };
        let pending = self
            .slots
            .get(pos)
            .is_some_and(|s| s.outcome.is_none() && now < s.deadline);
        if pending {
            return Take::Pending;
        }
        // `pos` comes from `position` on the same vector, so the slot exists.
        let slot = self.slots.remove(pos);
        match slot.outcome {
            Some(outcome) => Take::Ready(outcome),
            None => {
                self.remember_expired(slot.txn, slot.msg_id);
                Take::Expired {
                    msg_id: slot.msg_id,
                }
            }
        }
    }

    /// Frees every slot without an outcome whose deadline is at or before `now`, and every
    /// slot with an outcome that nobody took by its keep time. A slot whose response was
    /// stored before the deadline stays, so its caller gets the response and not a timeout.
    /// Returns the number of freed slots.
    pub(crate) fn expire(&mut self, now: Instant) -> usize {
        let before = self.slots.len();
        let (gone, kept): (Vec<Slot>, Vec<Slot>) =
            self.slots.drain(..).partition(|s| match s.outcome {
                None => now >= s.deadline,
                Some(_) => now >= s.keep_until,
            });
        self.slots = kept;
        for slot in &gone {
            self.remember_expired(slot.txn, slot.msg_id);
        }
        before.saturating_sub(self.slots.len())
    }

    /// Frees one slot without a timeout record, for example when its request could not be
    /// written. Returns false when the slot was not there.
    pub(crate) fn cancel(&mut self, txn: u16) -> bool {
        let before = self.slots.len();
        self.slots.retain(|s| s.txn != txn);
        self.slots.len() != before
    }

    /// Frees every slot, for example when the service closed. Returns the number of freed
    /// slots.
    pub(crate) fn clear(&mut self) -> usize {
        let n = self.slots.len();
        self.slots.clear();
        self.expired.clear();
        n
    }

    fn remember_expired(&mut self, txn: u16, msg_id: u16) {
        self.expired.retain(|(t, _)| *t != txn);
        if self.expired.len() >= EXPIRED_MEMORY {
            self.expired.pop_front();
        }
        self.expired.push_back((txn, msg_id));
    }

    #[cfg(test)]
    fn with_next(next: u16) -> Self {
        Self {
            next,
            ..Self::new()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::response::QmiResult;
    use crate::service::QmiService;
    use crate::tlv::TlvList;

    const T: Duration = Duration::from_secs(3);

    /// The result of a table test.
    type R = Result<(), &'static str>;

    fn at(now: Instant, d: Duration) -> Result<Instant, &'static str> {
        now.checked_add(d).ok_or("instant overflow")
    }

    fn begin(
        t: &mut TxnTable,
        msg_id: u16,
        now: Instant,
        timeout: Duration,
    ) -> Result<u16, &'static str> {
        t.begin(msg_id, now, timeout).ok_or("table full")
    }

    fn response(txn: u16, msg_id: u16) -> Outcome {
        Ok(QmiResponse {
            service: QmiService::Nas,
            txn,
            msg_id,
            result: QmiResult::Ok,
            tlvs: TlvList::default(),
            received_ns: 0,
        })
    }

    #[test]
    fn ids_start_at_one_and_count_up() {
        let mut t = TxnTable::new();
        let now = Instant::now();
        assert_eq!(t.begin(0x24, now, T), Some(1));
        assert_eq!(t.begin(0x24, now, T), Some(2));
        assert_eq!(t.len(), 2);
    }

    #[test]
    fn ids_wrap_past_ffff_and_skip_zero() {
        let mut t = TxnTable::with_next(0xFFFE);
        let now = Instant::now();
        assert_eq!(t.begin(1, now, T), Some(0xFFFE));
        assert_eq!(t.begin(1, now, T), Some(0xFFFF));
        assert_eq!(t.begin(1, now, T), Some(1));
    }

    #[test]
    fn ids_in_use_are_skipped_after_wrap() {
        let mut t = TxnTable::new();
        let now = Instant::now();
        assert_eq!(t.begin(1, now, T), Some(1));
        assert_eq!(t.begin(1, now, T), Some(2));
        t.next = 0xFFFF;
        assert_eq!(t.begin(1, now, T), Some(0xFFFF));
        assert_eq!(t.begin(1, now, T), Some(3));
    }

    #[test]
    fn sixty_four_outstanding_then_full() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        for _ in 0..MAX_OUTSTANDING {
            assert!(t.begin(1, now, T).is_some());
        }
        assert_eq!(t.begin(1, now, T), None);
        assert!(matches!(t.take(1, now), Take::Pending));
        assert!(matches!(
            t.take(1, at(now, T)?),
            Take::Expired { msg_id: 1 }
        ));
        assert!(t.begin(1, now, T).is_some());
        Ok(())
    }

    #[test]
    fn timeout_frees_the_slot_and_is_remembered() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        let txn = begin(&mut t, 0x22, now, T)?;
        assert_eq!(t.expire(at(now, Duration::from_millis(2999))?), 0);
        assert_eq!(t.expire(at(now, T)?), 1);
        assert_eq!(t.len(), 0);
        assert!(matches!(
            t.take(txn, at(now, T)?),
            Take::Expired { msg_id: 0x22 }
        ));
        assert_eq!(
            t.complete(txn, 0x22, response(txn, 0x22)),
            Completion::Unknown
        );
        Ok(())
    }

    #[test]
    fn response_is_taken_once() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        let txn = begin(&mut t, 0x24, now, T)?;
        assert_eq!(
            t.complete(txn, 0x24, response(txn, 0x24)),
            Completion::Stored
        );
        assert_eq!(
            t.complete(txn, 0x24, response(txn, 0x24)),
            Completion::Duplicate
        );
        assert!(matches!(t.take(txn, now), Take::Ready(Ok(_))));
        assert!(matches!(t.take(txn, now), Take::Unknown));
        assert_eq!(t.len(), 0);
        Ok(())
    }

    #[test]
    fn wrong_message_id_is_not_stored() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        let txn = begin(&mut t, 0x24, now, T)?;
        assert_eq!(
            t.complete(txn, 0x34, response(txn, 0x34)),
            Completion::MsgMismatch
        );
        assert!(matches!(t.take(txn, now), Take::Pending));
        Ok(())
    }

    #[test]
    fn response_stored_before_the_deadline_survives_expiry() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        let a = begin(&mut t, 1, now, T)?;
        let b = begin(&mut t, 1, at(now, Duration::from_secs(1))?, T)?;
        // The response for `a` arrives just before its deadline.
        assert_eq!(t.complete(a, 1, response(a, 1)), Completion::Stored);
        assert_eq!(t.expire(at(now, T)?), 0);
        assert!(matches!(t.take(a, at(now, T)?), Take::Ready(Ok(_))));
        assert!(matches!(t.take(b, at(now, T)?), Take::Pending));
        assert_eq!(t.expire(at(now, Duration::from_secs(4))?), 1);
        Ok(())
    }

    #[test]
    fn untaken_response_is_freed_one_time_limit_after_the_deadline() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        let txn = begin(&mut t, 7, now, T)?;
        assert_eq!(t.complete(txn, 7, response(txn, 7)), Completion::Stored);
        assert_eq!(t.expire(at(now, Duration::from_millis(5999))?), 0);
        assert_eq!(t.expire(at(now, Duration::from_secs(6))?), 1);
        assert_eq!(t.len(), 0);
        let later = at(now, Duration::from_secs(6))?;
        assert!(matches!(t.take(txn, later), Take::Expired { msg_id: 7 }));
        Ok(())
    }

    #[test]
    fn timed_out_ids_are_not_reused() -> R {
        let mut t = TxnTable::with_next(5);
        let now = Instant::now();
        let txn = begin(&mut t, 1, now, T)?;
        t.expire(at(now, T)?);
        t.next = txn;
        assert_eq!(t.begin(2, at(now, T)?, T), Some(6));
        assert!(matches!(
            t.take(txn, at(now, T)?),
            Take::Expired { msg_id: 1 }
        ));
        Ok(())
    }

    #[test]
    fn allocation_skips_expired_ids_across_the_wrap() -> R {
        let mut t = TxnTable::with_next(0xFFFF);
        let now = Instant::now();
        let last = begin(&mut t, 1, now, T)?;
        let first = begin(&mut t, 1, now, T)?;
        assert_eq!((last, first), (0xFFFF, 1));
        t.expire(at(now, T)?);
        t.next = 0xFFFF;
        assert_eq!(t.begin(1, at(now, T)?, T), Some(2));
        Ok(())
    }

    #[test]
    fn expired_memory_is_bounded() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        for _ in 0..128 {
            begin(&mut t, 1, now, T)?;
            t.expire(at(now, T)?);
        }
        assert_eq!(t.expired.len(), EXPIRED_MEMORY);
        assert!(matches!(t.take(1, at(now, T)?), Take::Unknown));
        Ok(())
    }

    #[test]
    fn deadline_overflow_times_out_at_once() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        let txn = begin(&mut t, 1, now, Duration::MAX)?;
        assert!(matches!(t.take(txn, now), Take::Expired { .. }));
        Ok(())
    }

    #[test]
    fn cancel_frees_one_slot_without_a_timeout_record() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        let txn = begin(&mut t, 1, now, T)?;
        assert!(t.cancel(txn));
        assert!(!t.cancel(txn));
        assert_eq!(t.len(), 0);
        assert!(matches!(t.take(txn, now), Take::Unknown));
        Ok(())
    }

    #[test]
    fn clear_frees_everything() -> R {
        let mut t = TxnTable::new();
        let now = Instant::now();
        begin(&mut t, 1, now, T)?;
        begin(&mut t, 1, now, T)?;
        assert_eq!(t.clear(), 2);
        assert_eq!(t.len(), 0);
        assert!(matches!(t.take(1, now), Take::Unknown));
        Ok(())
    }
}
