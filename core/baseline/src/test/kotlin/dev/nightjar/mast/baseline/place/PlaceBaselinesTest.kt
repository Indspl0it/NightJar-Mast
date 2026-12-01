package dev.nightjar.mast.baseline.place

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.AddResult
import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.BaselineStatus
import dev.nightjar.mast.baseline.stats.MetricId
import dev.nightjar.mast.baseline.stats.TestClock
import dev.nightjar.mast.baseline.stats.TestKeys
import dev.nightjar.mast.baseline.stats.TestTimes.DAY
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.baseline.stats.TestTimes.T0_WEEK
import dev.nightjar.mast.baseline.stats.TestTimes.weekStart
import dev.nightjar.mast.dal.api.model.Plmn
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset

class PlaceBaselinesTest {

    // Monday 10:30 UTC of week 2969.
    private val clock = TestClock(T0 + 10 * HOUR + 30 * MINUTE)
    private val zone = LocalZone(ZoneOffset.UTC)
    private val stats = BaselineStats(BaselineConfig(), nowMs = { clock.nowMs }, zone = zone::zone)
    private val history = PlmnHistory(zone::zone)
    // The shipped rule covers the identity baseline. These tests also put the count metric under it,
    // so that the history rule is tested on data with a known mean.
    private val place = PlaceBaselines(
        stats,
        history,
        setOf(BaselineMetric.SI_REREADS_PER_HOUR, BaselineMetric.IDENTITY_EXPOSURE_PER_CONNECTION),
    )
    private val rereads = TestKeys.rereads

    /** Three past weeks of rereads data on the key: the key itself is ready. */
    private fun seedRereads(key: BaselineKey = rereads) {
        assertThat(stats.addExposure(key, weekStart(T0_WEEK - 3), T0)).isEqualTo(AddResult.ACCEPTED)
        listOf(2L, 4L, 6L).forEachIndexed { i, n ->
            assertThat(stats.addCount(key, weekStart(T0_WEEK - 3 + i) + 10 * HOUR + MINUTE, n))
                .isEqualTo(AddResult.ACCEPTED)
        }
    }

    private fun serveOnDays(key: BaselineKey, days: Int) {
        repeat(days) { place.recordServed(key, T0 - (it + 1) * DAY + 12 * HOUR) }
    }

    @Test
    fun `a network with fewer than 3 days of history keeps its rereads baseline learning`() {
        seedRereads()
        serveOnDays(rereads, 2)
        val view = place.baseline(rereads)
        assertThat(view.view.learning).isFalse()
        assertThat(view.networkDays).isEqualTo(2)
        assertThat(view.learning).isTrue()
        val tail = view.tail(10.0)
        assertThat(tail.status).isEqualTo(BaselineStatus.LEARNING)
        assertThat(tail.learning).isTrue()
        assertThat(tail.value).isEqualTo(stats.baseline(rereads).tail(10.0).value)
        assertThat(tail.readyValue).isNull()
    }

    @Test
    fun `from the third day of history the baseline is ready`() {
        seedRereads()
        serveOnDays(rereads, 3)
        val view = place.baseline(rereads)
        assertThat(view.learning).isFalse()
        assertThat(view.tail(10.0).status).isEqualTo(BaselineStatus.READY)
        assertThat(view.ratio(20.0).readyValue).isEqualTo(5.0)
    }

    @Test
    fun `the shipped rule covers only the identity baseline`() {
        assertThat(PlaceBaselines.NETWORK_HISTORY_METRICS)
            .containsExactly(BaselineMetric.IDENTITY_EXPOSURE_PER_CONNECTION)
        val shipped = PlaceBaselines(stats, history)
        assertThat(shipped.baseline(TestKeys.exposure).networkLearning).isTrue()
        assertThat(shipped.baseline(rereads).networkLearning).isFalse()
    }

    @Test
    fun `the identity baseline follows the same rule, other metrics do not`() {
        val identity = TestKeys.exposure
        assertThat(place.baseline(identity).networkLearning).isTrue()
        assertThat(place.baseline(TestKeys.crashes).networkLearning).isFalse()
    }

    @Test
    fun `each network has its own history`() {
        seedRereads()
        serveOnDays(rereads, 5)
        val abroad = BaselineKey(TestKeys.SIM_A, Plmn("001", "02"), MetricId(BaselineMetric.SI_REREADS_PER_HOUR))
        seedRereads(abroad)
        serveOnDays(abroad, 1)
        assertThat(place.isLearning(rereads)).isFalse()
        assertThat(place.isLearning(abroad)).isTrue()
        // The same network on the other SIM has no history yet.
        val otherSim = BaselineKey(TestKeys.SIM_B, TestKeys.TEST_PLMN, MetricId(BaselineMetric.SI_REREADS_PER_HOUR))
        assertThat(place.baseline(otherSim).networkDays).isEqualTo(0)
    }

    @Test
    fun `an unknown answer stays unknown and is marked as learning`() {
        val view = place.baseline(rereads)
        val tail = view.tail(1.0)
        assertThat(tail.status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(tail.learning).isTrue()
        assertThat(view.drift().status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(view.binomialTail(1, 2).learning).isTrue()
    }

    @Test
    fun `after a time-zone change the bins use the new local time`() {
        seedRereads()
        val now = clock.nowMs
        assertThat(stats.baseline(rereads, now).bin).isEqualTo(10)
        assertThat(zone.onZoneChanged("Asia/Dubai")).isTrue()
        // 10:30 UTC is 14:30 in Dubai: Monday hour 14.
        assertThat(stats.baseline(rereads, now).bin).isEqualTo(14)
    }

    @Test
    fun `after a time-zone change days are counted by the new local date`() {
        val key = TestKeys.exposure
        // 19:00 and 21:00 UTC on one UTC day.
        place.recordServed(key, T0 + 19 * HOUR)
        place.recordServed(key, T0 + 21 * HOUR)
        assertThat(history.daysOn(key.iccidHash, key.operatorPlmn)).isEqualTo(1)
        zone.onZoneChanged(ZoneId.of("Asia/Dubai"))
        // In Dubai, 19:00 UTC is 23:00 Monday and 21:00 UTC is 01:00 Tuesday.
        val other = BaselineKey(TestKeys.SIM_B, TestKeys.TEST_PLMN, key.metric)
        place.recordServed(other, T0 + 19 * HOUR)
        place.recordServed(other, T0 + 21 * HOUR)
        assertThat(history.daysOn(other.iccidHash, other.operatorPlmn)).isEqualTo(2)
    }
}
