package dev.nightjar.mast.enforcement.runtime

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Enforcement event numbers must not collide with the small counters of other app source publishers. */
class WallSeqTest {
    @Test
    fun numbersAreUniqueAndNeverGoBack() {
        val seq = WallSeq()
        val numbers = listOf(seq.next(1_000L), seq.next(1_000L), seq.next(900L), seq.next(1_001L))
        assertThat(numbers.toSet()).hasSize(4)
        assertThat(numbers).isInStrictOrder()
    }

    @Test
    fun aNumberNeverFallsInTheSmallRangeOfThePolicyCounters() {
        assertThat(WallSeq().next(1_796_458_000_000L)).isGreaterThan(1_000_000_000_000_000L)
    }

    @Test
    fun theOffsetIsNotOneOfTheOtherPublishers() {
        assertThat(WallSeq.OFFSET).isNotIn(listOf(100L, 300L, 400L, 500L, 600L, 700L, 900L, 950L))
    }
}
