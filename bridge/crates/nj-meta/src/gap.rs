//! Sequence gaps per subscription.
//!
//! A gap means "the sequence numbers `from` to `to` were not seen for this subscription". It does
//! not mean that the bridge lost frames. On the reference device the modem numbers every
//! encrypted log, also the ones that the log mask filters out, so most steps between two
//! received frames skip numbers. A consumer must not read a gap as frame loss.
//!
//! Only a forward skip gives a gap. A repeat or a backward step gives no gap: it is counted and
//! the next gap is measured from the new number. Nothing is invented: the first frame of a
//! subscription gives no gap, because there is nothing to measure from.

/// The most subscriptions the tracker follows. A frame of a further subscription is decoded but
/// gets no gap check, and is counted.
pub const MAX_TRACKED_SUBS: usize = 8;

/// What one sequence number means for its subscription.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Step {
    /// The first frame of the subscription.
    First,
    /// The next number.
    Next,
    /// A forward skip: `from` to `to` (both inclusive) were not seen.
    Gap {
        /// The first number not seen.
        from: u64,
        /// The last number not seen.
        to: u64,
    },
    /// The same number again.
    Repeat,
    /// A smaller number than the last one. The tracker starts again from it.
    Backward,
    /// The tracker already follows [`MAX_TRACKED_SUBS`] other subscriptions.
    Untracked,
}

/// The last sequence number per subscription. Bounded to [`MAX_TRACKED_SUBS`] entries.
#[derive(Debug, Clone, Default)]
pub struct GapTracker {
    last: Vec<(u32, u64)>,
}

impl GapTracker {
    /// An empty tracker.
    pub fn new() -> Self {
        Self::default()
    }

    /// Records `seq` for `sub_id` and says what the step was.
    pub fn observe(&mut self, sub_id: u32, seq: u64) -> Step {
        let Some(slot) = self.last.iter_mut().find(|(sub, _)| *sub == sub_id) else {
            if self.last.len() >= MAX_TRACKED_SUBS {
                return Step::Untracked;
            }
            self.last.push((sub_id, seq));
            return Step::First;
        };
        let previous = slot.1;
        slot.1 = seq;
        if seq == previous {
            return Step::Repeat;
        }
        if seq < previous {
            return Step::Backward;
        }
        // seq > previous, so previous + 1 cannot overflow and seq - 1 cannot underflow.
        let from = previous.saturating_add(1);
        let to = seq.saturating_sub(1);
        if from > to {
            Step::Next
        } else {
            Step::Gap { from, to }
        }
    }

    /// Forgets every subscription, for example after a transport reconnect.
    pub fn reset(&mut self) {
        self.last.clear();
    }

    /// The number of subscriptions followed now.
    pub fn tracked(&self) -> usize {
        self.last.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn steps_are_classified() {
        let mut tracker = GapTracker::new();
        assert_eq!(tracker.observe(1, 10), Step::First);
        assert_eq!(tracker.observe(1, 11), Step::Next);
        assert_eq!(tracker.observe(1, 15), Step::Gap { from: 12, to: 14 });
        assert_eq!(tracker.observe(1, 15), Step::Repeat);
        assert_eq!(tracker.observe(1, 3), Step::Backward);
        assert_eq!(tracker.observe(1, 4), Step::Next);
        assert_eq!(tracker.observe(2, 4), Step::First);
    }

    #[test]
    fn extreme_numbers_do_not_overflow() {
        let mut tracker = GapTracker::new();
        assert_eq!(tracker.observe(1, 0), Step::First);
        assert_eq!(
            tracker.observe(1, u64::MAX),
            Step::Gap {
                from: 1,
                to: u64::MAX.saturating_sub(1)
            }
        );
        assert_eq!(tracker.observe(1, u64::MAX), Step::Repeat);
        assert_eq!(tracker.observe(1, 0), Step::Backward);
    }

    #[test]
    fn tracker_is_bounded() {
        let mut tracker = GapTracker::new();
        for sub in 0..8u32 {
            assert_eq!(tracker.observe(sub, 1), Step::First);
        }
        assert_eq!(tracker.observe(99, 1), Step::Untracked);
        assert_eq!(tracker.tracked(), MAX_TRACKED_SUBS);
        assert_eq!(tracker.observe(3, 2), Step::Next);
        tracker.reset();
        assert_eq!(tracker.tracked(), 0);
    }
}
