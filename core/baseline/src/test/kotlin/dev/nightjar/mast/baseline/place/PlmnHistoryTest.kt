package dev.nightjar.mast.baseline.place

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.TestKeys.SIM_A
import dev.nightjar.mast.baseline.stats.TestKeys.SIM_B
import dev.nightjar.mast.baseline.stats.TestKeys.TEST_PLMN
import dev.nightjar.mast.baseline.stats.TestTimes.DAY
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.dal.api.model.Plmn
import org.junit.Test
import java.time.ZoneOffset
import kotlin.test.assertFailsWith

class PlmnHistoryTest {

    private val other = Plmn("001", "02")
    private val history = PlmnHistory({ ZoneOffset.UTC })

    @Test
    fun `days are distinct local days`() {
        history.record(SIM_A, TEST_PLMN, T0 + HOUR)
        history.record(SIM_A, TEST_PLMN, T0 + 20 * HOUR)
        history.record(SIM_A, TEST_PLMN, T0 + DAY)
        assertThat(history.daysOn(SIM_A, TEST_PLMN)).isEqualTo(2)
        assertThat(history.daysOn(SIM_A, other)).isEqualTo(0)
        assertThat(history.daysOn(SIM_B, TEST_PLMN)).isEqualTo(0)
    }

    @Test
    fun `each pair keeps only its newest 28 days`() {
        repeat(40) { history.record(SIM_A, TEST_PLMN, T0 + it * DAY) }
        assertThat(history.daysOn(SIM_A, TEST_PLMN)).isEqualTo(PlmnHistory.MAX_DAYS)
        val kept = history.entries().single().epochDays
        assertThat(kept.min()).isEqualTo(T0 / DAY + 12)
    }

    @Test
    fun `over the pair limit the pair updated longest ago goes`() {
        val small = PlmnHistory({ ZoneOffset.UTC }, maxPairs = 2)
        small.record(SIM_A, TEST_PLMN, T0)
        small.record(SIM_A, other, T0)
        small.record(SIM_A, TEST_PLMN, T0 + DAY)
        small.record(SIM_B, TEST_PLMN, T0)
        assertThat(small.daysOn(SIM_A, other)).isEqualTo(0)
        assertThat(small.daysOn(SIM_A, TEST_PLMN)).isEqualTo(2)
        assertThat(small.daysOn(SIM_B, TEST_PLMN)).isEqualTo(1)
        assertThat(small.evictedPairs).isEqualTo(1L)
    }

    @Test
    fun `a SIM change forgets that SIM only`() {
        history.record(SIM_A, TEST_PLMN, T0)
        history.record(SIM_A, other, T0)
        history.record(SIM_B, TEST_PLMN, T0)
        assertThat(history.removeSim(SIM_A)).isEqualTo(2)
        assertThat(history.daysOn(SIM_A, TEST_PLMN)).isEqualTo(0)
        assertThat(history.daysOn(SIM_B, TEST_PLMN)).isEqualTo(1)
    }

    @Test
    fun `a time from a clock that is not set is ignored`() {
        history.record(SIM_A, TEST_PLMN, 0L)
        history.record(SIM_A, TEST_PLMN, Long.MAX_VALUE)
        assertThat(history.daysOn(SIM_A, TEST_PLMN)).isEqualTo(0)
    }

    @Test
    fun `saved entries come back, and bad entries are skipped`() {
        history.record(SIM_A, TEST_PLMN, T0)
        history.record(SIM_A, TEST_PLMN, T0 + DAY)
        val saved = history.entries()
        val restored = PlmnHistory({ ZoneOffset.UTC })
        val used = restored.restore(
            saved + listOf(
                PlmnHistoryEntry(" ", TEST_PLMN, setOf(T0 / DAY)),
                PlmnHistoryEntry(SIM_B, TEST_PLMN, setOf(1L, PlmnHistory.MAX_EPOCH_DAY + 1)),
            ),
        )
        assertThat(used).isEqualTo(1)
        assertThat(restored.entries()).isEqualTo(saved)
    }

    @Test
    fun `a blank SIM hash and a pair limit below 1 are refused`() {
        assertFailsWith<IllegalArgumentException> { history.record(" ", TEST_PLMN, T0) }
        assertFailsWith<IllegalArgumentException> { PlmnHistory({ ZoneOffset.UTC }, maxPairs = 0) }
    }
}
