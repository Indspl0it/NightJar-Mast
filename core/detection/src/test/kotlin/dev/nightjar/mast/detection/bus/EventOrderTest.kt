package dev.nightjar.mast.detection.bus

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.Source
import org.junit.Test

class EventOrderTest {
    @Test
    fun elapsedTimeSortsFirst() {
        val earlier = event(tsNs = 10, seq = 99, source = Source.SOURCE_QMI)
        val later = event(tsNs = 11, seq = 1, source = Source.SOURCE_F3)
        assertThat(EventOrder.compare(earlier, later)).isLessThan(0)
        assertThat(EventOrder.compare(later, earlier)).isGreaterThan(0)
    }

    @Test
    fun equalTimesSortBySourceNumberThenBySequence() {
        val f3Second = event(tsNs = 10, seq = 2, source = Source.SOURCE_F3)
        val f3Ninth = event(tsNs = 10, seq = 9, source = Source.SOURCE_F3)
        val qmiFirst = event(tsNs = 10, seq = 1, source = Source.SOURCE_QMI)
        val sorted = listOf(qmiFirst, f3Ninth, f3Second).sortedWith(EventOrder)
        assertThat(sorted).containsExactly(f3Second, f3Ninth, qmiFirst).inOrder()
    }

    @Test
    fun sequenceNumbersCompareUnsigned() {
        // The contract sequence is uint64: -1 is the largest value, not the smallest.
        val small = event(tsNs = 10, seq = 1)
        val largest = event(tsNs = 10, seq = -1L)
        assertThat(EventOrder.compare(small, largest)).isLessThan(0)
    }

    @Test
    fun equalKeysCompareAsEqual() {
        assertThat(EventOrder.compare(event(tsNs = 5, seq = 3), event(tsNs = 5, seq = 3, sim = 1))).isEqualTo(0)
    }

    @Test
    fun saturatingArithmeticHoldsAtTheLimits() {
        assertThat(saturatingAdd(Long.MAX_VALUE, 1)).isEqualTo(Long.MAX_VALUE)
        assertThat(saturatingAdd(Long.MIN_VALUE, -1)).isEqualTo(Long.MIN_VALUE)
        assertThat(saturatingAdd(5, -7)).isEqualTo(-2)
        assertThat(saturatingSub(Long.MIN_VALUE, 1)).isEqualTo(Long.MIN_VALUE)
        assertThat(saturatingSub(Long.MAX_VALUE, -1)).isEqualTo(Long.MAX_VALUE)
        assertThat(saturatingSub(5, 7)).isEqualTo(-2)
        assertThat(Long.MAX_VALUE.saturatingInc()).isEqualTo(Long.MAX_VALUE)
        assertThat(41L.saturatingInc()).isEqualTo(42L)
    }
}
