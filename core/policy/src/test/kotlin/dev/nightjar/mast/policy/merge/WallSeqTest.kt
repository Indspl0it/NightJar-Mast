package dev.nightjar.mast.policy.merge

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Sequence numbers of the app source events: unique, never going back, one range for each publisher. */
class WallSeqTest {
    @Test
    fun numbersGrowWithinOneMillisecondAndNeverGoBack() {
        val seq = WallSeq(WallSeq.POLICY_STATE_OFFSET)
        val first = seq.next(1_000L)
        val second = seq.next(1_000L)
        val earlier = seq.next(500L)
        assertThat(second).isEqualTo(first + 1)
        assertThat(earlier).isEqualTo(second + 1)
    }

    @Test
    fun publishersWithOtherOffsetsNeverShareANumberAtTheSameTime() {
        val state = WallSeq(WallSeq.POLICY_STATE_OFFSET)
        val drift = WallSeq(WallSeq.DRIFT_OFFSET)
        val numbers = (0 until 50).flatMap { ms -> listOf(state.next(2_000L + ms), drift.next(2_000L + ms)) }
        assertThat(numbers.toSet()).hasSize(numbers.size)
    }

    @Test
    fun theFirstNumberIsFarFromTheSmallCountersOfOtherPublishers() {
        assertThat(WallSeq(WallSeq.DRIFT_OFFSET).next(1_796_458_000_000L)).isGreaterThan(1_000_000_000_000_000L)
    }
}
