package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.stats.AddResult
import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.MetricId
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.SimRow
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import dev.nightjar.mast.baseline.stats.BaselineKey as StatsKey

class BaselineStatsQueryTest {
    private var nowMs = T0 + 10 * HOUR + 30 * MINUTE
    private val slots = mutableMapOf(0 to SIM_A)

    private fun stats(learningDays: Int = 3) = BaselineStats(
        BaselineConfig(learningDays = learningDays),
        nowMs = { nowMs },
        zone = { ZoneOffset.UTC },
    )

    private fun query(stats: BaselineStats) = BaselineStatsQuery(
        stats = stats,
        hashOf = { slot -> if (slot.isDevice) null else slots[slot.index] },
        zone = { ZoneOffset.UTC },
        nowMs = { nowMs },
    )

    /** Monday 10:05 of the three past weeks: 1, 2 and 3 exposures in 10 connections. */
    private fun seedExposure(stats: BaselineStats, hash: String = SIM_A) {
        val key = StatsKey(hash, PLMN, MetricId(BaselineMetric.IDENTITY_EXPOSURE_PER_CONNECTION))
        listOf(1L, 2L, 3L).forEachIndexed { i, exposed ->
            val at = T0 - (3 - i) * WEEK + 10 * HOUR + 5 * MINUTE
            assertEquals(AddResult.ACCEPTED, stats.addTrials(key, at, exposed, 10))
        }
    }

    private fun row(hash: String, slot: Int?, active: Boolean) = SimRow(
        iccidHash = hash,
        slot = slot,
        chipColor = "sim_a",
        firstSeenMs = T0,
        lastSeenMs = T0,
        active = active,
    )

    private fun key(bin: Int, metric: String = EXPOSURE, plmn: String = "001-01", sim: Int = 0) =
        BaselineKey(SimSlot(sim), plmn, metric, bin = bin)

    @Test
    fun `the stat name median exists and an hourly bin gives the engine median`() {
        val stats = stats()
        seedExposure(stats)
        val snapshot = assertNotNull(query(stats).snapshot(key(bin = 10)))
        assertEquals(0.2, assertNotNull(snapshot.stats[BaselineStatsQuery.MEDIAN]), 1e-12)
        assertTrue(BaselineStatsQuery.MAD in snapshot.stats)
        assertEquals(3.0, snapshot.stats[BaselineStatsQuery.SAMPLES])
        assertEquals(BaselineStatsQuery.STATE_READY, snapshot.learningState)
        assertEquals(10, snapshot.bin)
        assertEquals(EXPOSURE, snapshot.metric)
        assertEquals("001-01", snapshot.plmn)
        assertEquals(nowMs, snapshot.updatedMs)
    }

    @Test
    fun `an hourly metric has no all-hours baseline and an empty bin has none`() {
        val stats = stats()
        seedExposure(stats)
        val q = query(stats)
        assertNull(q.snapshot(key(bin = BaselineSnapshot.GLOBAL_BIN)))
        assertNull(q.snapshot(key(bin = 11)))
        assertNull(q.snapshot(key(bin = 168)))
    }

    @Test
    fun `a bin later today is read at its hour last week`() {
        val stats = stats()
        val key = StatsKey(SIM_A, PLMN, MetricId(BaselineMetric.IDENTITY_EXPOSURE_PER_CONNECTION))
        // Monday 11:05 of the past three weeks; now is Monday 10:30.
        listOf(4L, 4L, 4L).forEachIndexed { i, exposed ->
            val at = T0 - (3 - i) * WEEK + 11 * HOUR + 5 * MINUTE
            assertEquals(AddResult.ACCEPTED, stats.addTrials(key, at, exposed, 10))
        }
        val snapshot = assertNotNull(query(stats).snapshot(key(bin = 11)))
        assertEquals(0.4, assertNotNull(snapshot.stats[BaselineStatsQuery.MEDIAN]), 1e-12)
    }

    @Test
    fun `values that do not map give no baseline`() {
        val stats = stats()
        seedExposure(stats)
        val q = query(stats)
        assertNull(q.snapshot(key(bin = 10, sim = 1)), "no SIM in the slot")
        assertNull(q.snapshot(key(bin = 10, plmn = "1-1")), "bad network")
        assertNull(q.snapshot(key(bin = 10, plmn = "001-01-1")), "bad network")
        assertNull(q.snapshot(key(bin = 10, metric = "paging_rate")), "unknown metric")
        assertNull(q.snapshot(key(bin = 10, metric = "$EXPOSURE:x")), "qualifier on a plain metric")
        assertNull(q.snapshot(key(bin = 10, metric = "rejects_per_hour")), "missing qualifier")
        slots[0] = SIM_B
        assertNull(q.snapshot(key(bin = 10)), "another SIM is in the slot now")
    }

    @Test
    fun `a weekly metric answers the all-hours bin and bin 0 only`() {
        val stats = stats()
        val q = query(stats)
        assertNull(q.snapshot(key(bin = BaselineSnapshot.GLOBAL_BIN, metric = CRASHES)), "no data yet")
        val key = StatsKey(SIM_A, PLMN, MetricId(BaselineMetric.CRASHES_PER_WEEK))
        assertEquals(AddResult.ACCEPTED, stats.addExposure(key, T0 - 3 * WEEK, nowMs))
        listOf(1L, 2L, 3L).forEachIndexed { i, crashes ->
            assertEquals(AddResult.ACCEPTED, stats.addCount(key, T0 - (3 - i) * WEEK + DAY, crashes))
        }
        val global = assertNotNull(q.snapshot(key(bin = BaselineSnapshot.GLOBAL_BIN, metric = CRASHES)))
        assertEquals(2.0, global.stats[BaselineStatsQuery.MEDIAN])
        assertEquals(BaselineSnapshot.GLOBAL_BIN, global.bin)
        assertNotNull(q.snapshot(key(bin = 0, metric = CRASHES)))
        assertNull(q.snapshot(key(bin = 1, metric = CRASHES)))
    }

    @Test
    fun `learning is true until one baseline of the SIM has enough days`() {
        val learned = stats(learningDays = 3)
        seedExposure(learned)
        assertFalse(query(learned).learning(SimSlot(0)))

        val young = stats(learningDays = 7)
        seedExposure(young)
        assertTrue(query(young).learning(SimSlot(0)))

        val empty = stats()
        assertTrue(query(empty).learning(SimSlot(0)), "no baseline")
        assertTrue(query(learned).learning(SimSlot(1)), "no SIM in the slot")
        assertTrue(query(learned).learning(SimSlot.DEVICE), "the device slot")
    }

    @Test
    fun `a learned area answers not learning whatever the baselines hold`() {
        val empty = stats()
        val q = BaselineStatsQuery(
            stats = empty,
            hashOf = { slot -> if (slot.isDevice) null else slots[slot.index] },
            zone = { ZoneOffset.UTC },
            nowMs = { nowMs },
            areaLearned = { hash -> if (hash == SIM_A) true else null },
        )

        assertFalse(q.learning(SimSlot(0)), "the area is learned, the baselines are empty")
    }

    @Test
    fun `an area that is not learned answers learning even when the baselines are ready`() {
        val ready = stats(learningDays = 3)
        seedExposure(ready)
        val q = BaselineStatsQuery(
            stats = ready,
            hashOf = { slot -> if (slot.isDevice) null else slots[slot.index] },
            zone = { ZoneOffset.UTC },
            nowMs = { nowMs },
            areaLearned = { false },
        )

        assertTrue(q.learning(SimSlot(0)), "a new area learns first")
    }

    @Test
    fun `an unknown area falls back to the baselines and the area answer is never cached`() {
        var area: Boolean? = null
        val ready = stats(learningDays = 3)
        seedExposure(ready)
        val q = BaselineStatsQuery(
            stats = ready,
            hashOf = { slot -> if (slot.isDevice) null else slots[slot.index] },
            zone = { ZoneOffset.UTC },
            nowMs = { nowMs },
            areaLearned = { area },
        )

        assertFalse(q.learning(SimSlot(0)), "unknown area: the ready baselines answer")
        area = false
        assertTrue(q.learning(SimSlot(0)), "the area answer follows at once")
        area = true
        assertFalse(q.learning(SimSlot(0)))
        area = null
        assertFalse(q.learning(SimSlot(0)))
    }

    @Test
    fun `the area never changes the answer for a slot with no SIM`() {
        val q = BaselineStatsQuery(
            stats = stats(),
            hashOf = { null },
            zone = { ZoneOffset.UTC },
            nowMs = { nowMs },
            areaLearned = { true },
        )

        assertTrue(q.learning(SimSlot(0)))
        assertTrue(q.learning(SimSlot.DEVICE))
    }

    @Test
    fun `the learning answer is kept for a minute`() {
        val stats = stats(learningDays = 3)
        val q = query(stats)
        assertTrue(q.learning(SimSlot(0)))
        seedExposure(stats)
        assertTrue(q.learning(SimSlot(0)), "cached")
        nowMs += BaselineStatsQuery.LEARNING_CHECK_MS
        assertFalse(q.learning(SimSlot(0)))
    }

    @Test
    fun `slot hashes keep only one active SIM per slot`() = runTest {
        val hashes = SimSlotHashes()
        assertNull(hashes.hashFor(SimSlot(0)), "nothing known yet")
        hashes.follow(
            flowOf(
                listOf(
                    row(SIM_A, slot = 0, active = true),
                    row(SIM_B, slot = 1, active = true),
                    row(SIM_C, slot = 1, active = true),
                    row(SIM_D, slot = 2, active = false),
                    row(SIM_D, slot = null, active = true),
                ),
            ),
        )
        assertEquals(SIM_A, hashes.hashFor(SimSlot(0)))
        assertNull(hashes.hashFor(SimSlot(1)), "two SIMs claim the slot")
        assertNull(hashes.hashFor(SimSlot(2)), "inactive row")
        assertNull(hashes.hashFor(SimSlot.DEVICE))
    }

    @Test
    fun `a failing row flow clears the slot hashes`() = runTest {
        val hashes = SimSlotHashes()
        hashes.update(listOf(row(SIM_A, slot = 0, active = true)))
        assertEquals(SIM_A, hashes.hashFor(SimSlot(0)))
        assertFailsWith<IllegalStateException> {
            hashes.follow(flow { throw IllegalStateException("database closed") })
        }
        assertNull(hashes.hashFor(SimSlot(0)))
    }

    private companion object {
        /** Monday 2026-11-23 00:00 UTC. */
        const val T0: Long = 1_795_392_000_000L
        const val MINUTE: Long = 60_000L
        const val HOUR: Long = 60 * MINUTE
        const val DAY: Long = 24 * HOUR
        const val WEEK: Long = 7 * DAY
        const val EXPOSURE = "identity_exposure_per_connection"
        const val CRASHES = "crashes_per_week"

        // Synthetic hex hashes, as the store hasher gives them.
        const val SIM_A = "0123456789abcdef0123456789abcdef"
        const val SIM_B = "fedcba9876543210fedcba9876543210"
        const val SIM_C = "00112233445566778899aabbccddeeff"
        const val SIM_D = "ffeeddccbbaa99887766554433221100"
        val PLMN = Plmn("001", "01")
    }
}
