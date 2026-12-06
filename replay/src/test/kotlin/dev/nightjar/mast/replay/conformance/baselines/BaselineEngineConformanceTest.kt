package dev.nightjar.mast.replay.conformance.baselines

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.BaselineStatus
import dev.nightjar.mast.baseline.stats.BaselineView
import dev.nightjar.mast.baseline.stats.MetricId
import dev.nightjar.mast.baseline.stats.UnknownReason
import dev.nightjar.mast.baseline.store.BaselinePersistence
import dev.nightjar.mast.baseline.store.BaselineStore
import dev.nightjar.mast.baseline.store.CloseResult
import dev.nightjar.mast.baseline.store.ImportResult
import dev.nightjar.mast.baseline.store.LearningInfo
import dev.nightjar.mast.baseline.store.OpenResult
import dev.nightjar.mast.baseline.store.RecordResult
import dev.nightjar.mast.baseline.store.ResetResult
import dev.nightjar.mast.baseline.store.StoredBin
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.replay.conformance.ConfigYaml
import dev.nightjar.mast.replay.conformance.double
import dev.nightjar.mast.replay.conformance.int
import dev.nightjar.mast.replay.conformance.list
import dev.nightjar.mast.replay.conformance.map
import dev.nightjar.mast.replay.conformance.text
import dev.nightjar.mast.replay.conformance.texts
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.ZoneOffset

/**
 * Drives the real baseline engine (statistics and store) with the settings of the shipped
 * `baselines.yaml`, through the design scenarios: learning, the above-baseline rule, the incident
 * exclusion, the resets, a reload of changed settings, the return to normal and the profile export
 * and import.
 *
 * The engine gives the tail probability and the ratio to the baseline. The above-baseline rule of
 * the file needs both (at least min_multiplier times the baseline and a tail below p_threshold), so
 * [above] combines them as a rate detector does.
 *
 * Synthetic data only: test network 001-01, a made-up SIM hash, made-up times.
 */
class BaselineEngineConformanceTest {
    private val config = ConfigYaml.read("baselines")
    private val shipped = engineConfig(config)
    private val minMultiplier = config.double("min_multiplier")
    private val pThreshold = config.double("p_threshold")

    @Test
    fun `the engine takes the learning period, history and drift weight of the shipped file`() {
        assertThat(config.text("test")).isEqualTo("poisson_tail")
        assertThat(config.int("history_days")).isEqualTo(BaselineStats.WEEKS_KEPT * DAYS_PER_WEEK)
        assertThat(shipped.learningDays).isEqualTo(3)
        assertThat(shipped.ewmaAlphaPerDay).isEqualTo(0.1)
        // Every metric of the file is a metric of the engine.
        for (id in config.list("metrics").map { (it as Map<*, *>)["id"] as String }) {
            assertWithMessage(id).that(BaselineMetric.fromId(id)).isNotNull()
        }
    }

    @Test
    fun `a SIM with 2 days of data is learning, and with 3 days it is not`() = runTest {
        val engine = Engine(shipped)
        for (day in 0 until 2) engine.hour(RATE, dayStart(0, day) + 14 * HOUR_MS, pages = 4)
        assertThat(engine.store.learning(RATE)).isEqualTo(LearningInfo(learning = true, days = 2))
        // A learning key marks its answers, so the correlator caps a rate signal at information.
        assertThat(engine.view(RATE).learning).isTrue()

        engine.hour(RATE, dayStart(0, 2) + 14 * HOUR_MS, pages = 4)
        assertThat(engine.store.learning(RATE)).isEqualTo(LearningInfo(learning = false, days = 3))

        for (day in 3 until 7) engine.hour(RATE, dayStart(0, day) + 14 * HOUR_MS, pages = 4)
        assertThat(engine.store.learning(RATE)).isEqualTo(LearningInfo(learning = false, days = 7))
    }

    @Test
    fun `22 pages in an hour over a baseline of 4 are above the baseline, 19 are not`() = runTest {
        val engine = Engine(shipped)
        engine.weeklyHistory(RATE, weeks = 0..2, pages = 4)
        engine.now = tuesday14(3) + 40 * MINUTE_MS
        val view = engine.view(RATE)

        assertThat(view.summary?.median).isEqualTo(4.0)
        assertThat(view.ratio(22.0).value).isEqualTo(5.5)
        assertThat(view.tail(22.0).value!!).isLessThan(pThreshold)
        assertThat(above(view, 22)).isTrue()
        assertThat(above(view, 20)).isTrue()
        // 19 has a tiny tail too, but it is less than five times the baseline.
        assertThat(view.tail(19.0).value!!).isLessThan(pThreshold)
        assertThat(above(view, 19)).isFalse()
    }

    @Test
    fun `a single event is never above a quiet or unknown baseline`() = runTest {
        val engine = Engine(shipped)
        engine.weeklyHistory(RATE, weeks = 0..2, pages = 0)
        engine.now = tuesday14(3) + 40 * MINUTE_MS

        val quiet = engine.view(RATE)
        assertThat(quiet.summary?.median).isEqualTo(0.0)
        assertThat(above(quiet, 1)).isFalse()

        val unknown = engine.view(OTHER_SIM_RATE)
        assertThat(unknown.tail(1.0).status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(unknown.tail(1.0).unknownReason).isEqualTo(UnknownReason.NO_DATA)
        assertThat(above(unknown, 1)).isFalse()
    }

    @Test
    fun `samples during an incident that closes as an attack stay out of the history`() = runTest {
        val attack = Engine(shipped)
        attack.hourDuringIncident(RATE, tuesday14(0), normal = 4, burst = 40, closeAs = Verdict.LIKELY_ATTACK)
            .also { assertThat(it).isEqualTo(CloseResult.Closed(folded = 0, discarded = 1, stillHeld = 0)) }
        attack.now = tuesday14(1) + 40 * MINUTE_MS
        assertThat(attack.view(RATE).summary?.median).isEqualTo(4.0)

        // The same burst in an incident that closes as information only is folded in.
        val info = Engine(shipped)
        info.hourDuringIncident(RATE, tuesday14(0), normal = 4, burst = 40, closeAs = Verdict.INFO)
            .also { assertThat(it).isEqualTo(CloseResult.Closed(folded = 1, discarded = 0, stillHeld = 0)) }
        info.now = tuesday14(1) + 40 * MINUTE_MS
        assertThat(info.view(RATE).summary?.median).isEqualTo(44.0)
    }

    @Test
    fun `a SIM change or an operator change starts learning again`() = runTest {
        val engine = Engine(shipped)
        engine.store.start(setOf(SIM))
        engine.sevenDays(RATE)
        assertThat(engine.store.learning(RATE).learning).isFalse()

        // Another operator is another key: it learns from the start.
        assertThat(engine.store.learning(RATE.copy(operatorPlmn = Plmn("001", "02"))))
            .isEqualTo(LearningInfo(learning = true, days = 0))

        // A SIM change: the old SIM leaves memory and the new SIM learns from the start.
        val change = engine.store.simsChanged(setOf(OTHER_SIM))
        assertThat(change.simsRetired).isEqualTo(1)
        assertThat(engine.store.learning(OTHER_SIM_RATE)).isEqualTo(LearningInfo(learning = true, days = 0))

        // A reset forgets the SIM, also its saved bins.
        engine.store.simsChanged(setOf(SIM))
        assertThat(engine.store.learning(RATE).learning).isFalse()
        assertThat(engine.store.reset(SIM)).isInstanceOf(ResetResult.Done::class.java)
        assertThat(engine.store.learning(RATE)).isEqualTo(LearningInfo(learning = true, days = 0))
        assertThat(engine.persistence.load(SIM)).isEmpty()
    }

    @Test
    fun `after a reset the key learns again and is ready after 3 new days`() = runTest {
        val engine = Engine(shipped)
        engine.store.start(setOf(SIM))
        engine.sevenDays(RATE)
        engine.store.reset(SIM)
        assertThat(engine.store.learning(RATE).learning).isTrue()

        for (day in 0 until 2) engine.hour(RATE, dayStart(1, day) + 9 * HOUR_MS, pages = 2)
        assertThat(engine.store.learning(RATE)).isEqualTo(LearningInfo(learning = true, days = 2))
        engine.hour(RATE, dayStart(1, 2) + 9 * HOUR_MS, pages = 2)
        assertThat(engine.store.learning(RATE)).isEqualTo(LearningInfo(learning = false, days = 3))
    }

    @Test
    fun `one raised week does not move the baseline, so the next normal hour is normal again`() = runTest {
        val engine = Engine(shipped)
        engine.weeklyHistory(RATE, weeks = 0..1, pages = 4)
        engine.weeklyHistory(RATE, weeks = 2..2, pages = 40)
        engine.now = tuesday14(3) + 40 * MINUTE_MS
        val view = engine.view(RATE)

        assertThat(view.summary?.median).isEqualTo(4.0)
        assertThat(above(view, 4)).isFalse()
        assertThat(above(view, 22)).isTrue()
    }

    @Test
    fun `a reload with changed settings changes the learning period and the drift weight`() = runTest {
        val text = ConfigYaml.text("baselines")
        val changedText = text
            .replace(Regex("(?m)^learning_days: 3$"), "learning_days: 2")
            .replace("alpha_per_day: 0.1,", "alpha_per_day: 0.02,")
        assertThat(changedText).isNotEqualTo(text)
        val reloaded = engineConfig(ConfigYaml.parse(changedText))
        assertThat(reloaded.learningDays).isEqualTo(2)
        assertThat(reloaded.ewmaAlphaPerDay).isEqualTo(0.02)

        // Learning: 2 days are enough after the reload.
        val before = Engine(shipped)
        val after = Engine(reloaded)
        for (engine in listOf(before, after)) {
            for (day in 0 until 2) engine.hour(RATE, dayStart(0, day) + 14 * HOUR_MS, pages = 4)
        }
        assertThat(before.store.learning(RATE).learning).isTrue()
        assertThat(after.store.learning(RATE).learning).isFalse()

        // Drift: 4 weeks at 4 pages, then 4 weeks at 12. A day weighs 0.1 in the shipped file, so
        // its drift average follows the new level faster than one with 0.02.
        val fast = Engine(shipped)
        val slow = Engine(reloaded)
        for (engine in listOf(fast, slow)) {
            engine.weeklyHistory(RATE, weeks = 0..3, pages = 4)
            engine.weeklyHistory(RATE, weeks = 4..7, pages = 12)
            engine.now = tuesday14(7) + 40 * MINUTE_MS
        }
        val fastEwma = fast.view(RATE).summary?.ewma!!
        val slowEwma = slow.view(RATE).summary?.ewma!!
        assertThat(fastEwma).isGreaterThan(slowEwma)
        assertThat(fastEwma).isLessThan(12.0)
        assertThat(slowEwma).isGreaterThan(4.0)
        // The drift average starts at 4. It moves when week 6 starts (past median 8) and when week 7
        // starts (past median 12), each a gap of one week of 7 days.
        assertThat(fastEwma).isWithin(TOLERANCE).of(expectedEwma(0.1))
        assertThat(slowEwma).isWithin(TOLERANCE).of(expectedEwma(0.02))
    }

    @Test
    fun `an export imported on a clean install gives the same baselines and keeps learning done`() = runTest {
        val source = Engine(shipped)
        source.store.start(setOf(SIM))
        source.sevenDays(RATE)
        source.weeklyHistory(RATE, weeks = 1..2, pages = 4)
        source.store.save()
        val exported = source.store.export()
        assertThat(exported.entries).isGreaterThan(0)

        val target = Engine(shipped, startMs = source.now)
        target.store.start(setOf(SIM))
        val imported = target.store.import(exported.data)
        assertThat(imported).isInstanceOf(ImportResult.Imported::class.java)
        assertThat((imported as ImportResult.Imported).restore.rejected).isEqualTo(0)

        assertThat(target.store.learning(RATE)).isEqualTo(source.store.learning(RATE))
        assertThat(target.store.learning(RATE).learning).isFalse()
        source.now = tuesday14(3) + 40 * MINUTE_MS
        target.now = source.now
        assertThat(target.view(RATE).summary).isEqualTo(source.view(RATE).summary)
        // Bit for bit: the export of the clean install is the same bytes.
        assertThat(target.store.export().data).isEqualTo(source.store.export().data)
        // The import saved the bins on the clean install.
        assertThat(target.persistence.load(SIM)).isNotEmpty()
    }

    @Test
    fun `a damaged export is refused and changes nothing`() = runTest {
        val source = Engine(shipped)
        source.store.start(setOf(SIM))
        source.sevenDays(RATE)
        val data = source.store.export().data
        val damaged = data.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x5A).toByte() }

        val target = Engine(shipped, startMs = source.now)
        target.store.start(setOf(SIM))
        assertThat(target.store.import(damaged)).isInstanceOf(ImportResult.Rejected::class.java)
        assertThat(target.store.import(ByteArray(0))).isInstanceOf(ImportResult.Rejected::class.java)
        assertThat(target.store.learning(RATE)).isEqualTo(LearningInfo(learning = true, days = 0))
        assertThat(target.persistence.load(SIM)).isEmpty()
    }

    /** At least min_multiplier times the baseline and a tail below p_threshold. Unknown is never above. */
    private fun above(view: BaselineView, count: Int): Boolean {
        val ratio = view.ratio(count.toDouble()).value ?: return false
        val tail = view.tail(count.toDouble()).value ?: return false
        return ratio >= minMultiplier && tail < pThreshold
    }

    /** The drift average after the folds of the drift scenario, for a day weight [alpha]. */
    private fun expectedEwma(alpha: Double): Double {
        val weekWeight = 1.0 - Math.pow(1.0 - alpha, DAYS_PER_WEEK.toDouble())
        val afterMedian8 = 4.0 + weekWeight * (8.0 - 4.0)
        return afterMedian8 + weekWeight * (12.0 - afterMedian8)
    }

    /** The baseline statistics and store with a clock that the test moves. */
    private class Engine(config: BaselineConfig, startMs: Long = WEEK_0) {
        var now: Long = startMs
        val persistence = MemoryPersistence()
        val stats = BaselineStats(config, nowMs = { now }, zone = { ZoneOffset.UTC })
        val store = BaselineStore(stats, persistence, nowMs = { now })

        fun view(key: BaselineKey): BaselineView = stats.baseline(key)

        /** One observed hour from [startMs] with [pages] pages. The clock moves to the end of the hour. */
        fun hour(key: BaselineKey, startMs: Long, pages: Long) {
            now = maxOf(now, startMs + HOUR_MS)
            val exposure = store.addExposure(key, startMs, startMs + HOUR_MS)
            assertThat(exposure).isInstanceOf(RecordResult.Applied::class.java)
            assertThat(store.addCount(key, startMs + MINUTE_MS, pages)).isInstanceOf(RecordResult.Applied::class.java)
        }

        /** Tuesday 14:00 to 15:00 of each week in [weeks], with [pages] pages each. */
        fun weeklyHistory(key: BaselineKey, weeks: IntRange, pages: Long) {
            for (week in weeks) hour(key, tuesday14(week), pages)
        }

        /** One hour on each of the 7 days of week 0. */
        fun sevenDays(key: BaselineKey) {
            for (day in 0 until DAYS_PER_WEEK) hour(key, dayStart(0, day) + 9 * HOUR_MS, pages = 3)
        }

        /** An hour with [normal] pages, then an incident with [burst] pages that closes as [closeAs]. */
        fun hourDuringIncident(
            key: BaselineKey,
            startMs: Long,
            normal: Long,
            burst: Long,
            closeAs: Verdict,
        ): CloseResult {
            hour(key, startMs, normal)
            val id = IncidentId(1)
            assertThat(store.incidentOpened(key.iccidHash, id)).isEqualTo(OpenResult.OPENED)
            assertThat(store.addCount(key, startMs + 30 * MINUTE_MS, burst)).isEqualTo(RecordResult.Held)
            return store.incidentClosed(key.iccidHash, id, closeAs)
        }
    }

    /** An in-memory store of saved bins, keyed as the `baselines` table is. */
    private class MemoryPersistence : BaselinePersistence {
        private val rows = LinkedHashMap<List<Any>, StoredBin>()

        override suspend fun upsert(bins: List<StoredBin>) {
            for (bin in bins) rows[listOf(bin.iccidHash, bin.plmn, bin.metric, bin.areaKey, bin.bin)] = bin
        }

        override suspend fun load(iccidHash: String): List<StoredBin> = rows.values.filter { it.iccidHash == iccidHash }

        override suspend fun deleteSim(iccidHash: String): Int {
            val doomed = rows.filterValues { it.iccidHash == iccidHash }.keys
            doomed.forEach { rows.remove(it) }
            return doomed.size
        }

        override suspend fun lastUpdates(): Map<String, Long> =
            rows.values.groupBy { it.iccidHash }.mapValues { (_, bins) -> bins.maxOf { it.updatedMs } }
    }

    private companion object {
        const val SIM = "sim-hash-0001"
        const val OTHER_SIM = "sim-hash-0002"
        const val DAYS_PER_WEEK = 7
        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 60 * MINUTE_MS
        const val DAY_MS = 24 * HOUR_MS
        const val WEEK_MS = DAYS_PER_WEEK * DAY_MS
        const val TOLERANCE = 1e-9

        /** Monday 2026-10-05 00:00 UTC. Weeks of the engine start on Monday. */
        const val WEEK_0 = 1_791_158_400_000L

        val TEST_PLMN = Plmn("001", "01")
        val RATE = BaselineKey(SIM, TEST_PLMN, MetricId(BaselineMetric.SI_REREADS_PER_HOUR))
        val OTHER_SIM_RATE = BaselineKey(OTHER_SIM, TEST_PLMN, MetricId(BaselineMetric.SI_REREADS_PER_HOUR))

        fun dayStart(week: Int, day: Int): Long = WEEK_0 + week * WEEK_MS + day * DAY_MS

        fun tuesday14(week: Int): Long = dayStart(week, 1) + 14 * HOUR_MS

        /** The engine settings that the file sets. Everything else keeps the engine default. */
        fun engineConfig(config: Map<String, Any>): BaselineConfig {
            val drift = config.map("drift")
            assertThat(drift.text("method")).isEqualTo("ewma")
            assertThat(drift.texts("reset_on")).containsExactly("operator_change", "sim_change")
            return BaselineConfig(
                learningDays = config.int("learning_days"),
                ewmaAlphaPerDay = drift.double("alpha_per_day"),
            )
        }
    }
}
