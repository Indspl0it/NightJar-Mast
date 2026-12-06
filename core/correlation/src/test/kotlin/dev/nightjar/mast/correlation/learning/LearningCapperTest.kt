package dev.nightjar.mast.correlation.learning

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.correlation.signal.ALL_DESCRIPTORS
import dev.nightjar.mast.correlation.signal.PAGING_RATE
import dev.nightjar.mast.correlation.signal.SIM_0
import dev.nightjar.mast.correlation.signal.SIM_1
import dev.nightjar.mast.correlation.signal.SignalClassifier
import dev.nightjar.mast.correlation.signal.byIdLookup
import dev.nightjar.mast.correlation.signal.fakeBs
import dev.nightjar.mast.correlation.signal.netTypeDrop
import dev.nightjar.mast.correlation.signal.pagingRate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class LearningCapperTest {

    /** The paging rate analyzer with its metric, as a rate descriptor names it. */
    private val descriptors = ALL_DESCRIPTORS.map { if (it.id == PAGING_RATE.id) it.copy(metric = RATE) else it }
    private val lookup = byIdLookup(descriptors)
    private val classifier = SignalClassifier(lookup)
    private val tracker = trackerWithRate()
    private val capper = LearningCapper(tracker, lookup)

    private val homeCell = CellKey(mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 1)

    private fun ratePaging(sim: SimSlot = SIM_0, cell: CellKey? = homeCell) =
        classifier.classify(pagingRate(sim = sim).copy(rateBased = true, cellKey = cell))

    @Test
    fun `a rate finding whose baseline is learning is capped at Info and kept out of verdicts`() {
        tracker.update(listOf(snapshot(SIM_0, days = REQUIRED_DAYS - 1)))
        val outcome = capper.apply(ratePaging())
        assertThat(outcome.cap).isEqualTo(CapReason.LEARNING)
        assertThat(outcome.cap?.marker).isEqualTo("capped=learning")
        assertThat(outcome.timelineSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(outcome.countsForVerdict).isFalse()
        assertThat(outcome.forVerdict).isNull()
        assertThat(outcome.learning).isEqualTo(MetricLearning(true, REQUIRED_DAYS - 1, REQUIRED_DAYS))
    }

    @Test
    fun `a rate finding whose baseline is ready counts as before`() {
        tracker.update(listOf(snapshot(SIM_0, days = REQUIRED_DAYS)))
        val classified = ratePaging()
        val outcome = capper.apply(classified)
        assertThat(outcome.capped).isFalse()
        assertThat(outcome.timelineSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(outcome.forVerdict).isSameInstanceAs(classified)
    }

    @Test
    fun `a finding that is not rate based is never capped while baselines learn`() {
        tracker.update(listOf(snapshot(SIM_0, days = 1)))
        for (finding in listOf(fakeBs(), netTypeDrop(), pagingRate())) {
            val outcome = capper.apply(classifier.classify(finding))
            assertThat(outcome.capped).isFalse()
            assertThat(outcome.learning).isNull()
            assertThat(outcome.countsForVerdict).isTrue()
        }
    }

    @Test
    fun `the learning state of the finding's own SIM decides`() {
        tracker.update(listOf(snapshot(SIM_0, days = 10), snapshot(SIM_1, days = 2)))
        assertThat(capper.apply(ratePaging(sim = SIM_0)).capped).isFalse()
        assertThat(capper.apply(ratePaging(sim = SIM_1)).capped).isTrue()
    }

    @Test
    fun `a rate finding on a network with no baseline is capped`() {
        tracker.update(listOf(snapshot(SIM_0, days = 10)))
        val abroad = CellKey(mcc = "001", mnc = "02", tac_or_lac = 1, cell_id = 1)
        assertThat(capper.apply(ratePaging(cell = abroad)).capped).isTrue()
    }

    @Test
    fun `a rate finding with no serving cell or invalid network codes is capped`() {
        tracker.update(listOf(snapshot(SIM_0, days = 10)))
        val badCodes = CellKey(mcc = "", mnc = "1", tac_or_lac = 1, cell_id = 1)
        for (cell in listOf(null, badCodes)) {
            val outcome = capper.apply(ratePaging(cell = cell))
            assertThat(outcome.cap).isEqualTo(CapReason.LEARNING)
            assertThat(outcome.countsForVerdict).isFalse()
            assertThat(outcome.learning).isEqualTo(MetricLearning(true, 10, REQUIRED_DAYS))
        }
    }

    @Test
    fun `a rate finding whose metric is not known is capped`() {
        tracker.update(listOf(snapshot(SIM_0, days = 10)))
        val noMetric = LearningCapper(tracker, byIdLookup(ALL_DESCRIPTORS))
        val outcome = noMetric.apply(ratePaging())
        assertThat(outcome.cap).isEqualTo(CapReason.LEARNING)
        val otherVersion = classifier.classify(pagingRate().copy(rateBased = true, analyzerVersion = 2))
        assertThat(capper.apply(otherVersion).capped).isTrue()
    }

    @Test
    fun `after a SIM change the rate findings of that SIM are capped again`() {
        tracker.onSimIdentity(SIM_0, "hash-a", START_MS)
        tracker.update(listOf(snapshot(SIM_0, days = 10)))
        assertThat(capper.apply(ratePaging()).capped).isFalse()
        tracker.onSimIdentity(SIM_0, "hash-b", START_MS + 30 * DAY_MS)
        assertThat(capper.apply(ratePaging()).capped).isTrue()
    }

    @Test
    fun `applyAll keeps the order`() {
        tracker.update(listOf(snapshot(SIM_0, days = REQUIRED_DAYS - 1)))
        val outcomes = capper.applyAll(listOf(classifier.classify(fakeBs()), ratePaging()))
        assertThat(outcomes.map { it.capped }).containsExactly(false, true).inOrder()
    }

    // The learning state read from the baselines that the analyzers use.

    /** The identity exposure analyzer reads an hourly metric, so its baseline lives in time bins only. */
    private val identityLookup =
        byIdLookup(ALL_DESCRIPTORS.map { if (it.id == PAGING_RATE.id) it.copy(metric = IDENTITY) else it })
    private val identityClassifier = SignalClassifier(identityLookup)

    private fun identityRate(sim: SimSlot = SIM_0) =
        identityClassifier.classify(pagingRate(sim = sim).copy(rateBased = true, cellKey = homeCell))

    private fun hourBin(days: Int, bin: Int = HOUR_BIN, state: String = if (days >= REQUIRED_DAYS) "ready" else "learning") =
        snapshot(SIM_0, metric = IDENTITY, days = days, state = state).copy(bin = bin)

    @Test
    fun `with the baseline ready an identity exposure finding counts toward the verdict`() {
        val fresh = LearningTracker()
        val baselines = MapBaselineQuery().apply { put(hourBin(days = 9)) }
        val classified = identityRate()

        val outcome = LearningCapper(fresh, identityLookup, baselines).apply(classified)

        assertThat(outcome.capped).isFalse()
        assertThat(outcome.countsForVerdict).isTrue()
        assertThat(outcome.forVerdict).isSameInstanceAs(classified)
        assertThat(outcome.learning).isEqualTo(MetricLearning(false, 9, REQUIRED_DAYS))
        // The tracker is fed: its learning state for the metric agrees with the cap.
        assertThat(fresh.stateOf(SIM_0).metrics[IDENTITY]).isEqualTo(MetricLearning(false, 9, REQUIRED_DAYS))
    }

    @Test
    fun `with the baseline still learning the identity exposure finding is capped`() {
        val baselines = MapBaselineQuery().apply { put(hourBin(days = REQUIRED_DAYS - 1)) }
        val outcome = LearningCapper(LearningTracker(), identityLookup, baselines).apply(identityRate())
        assertThat(outcome.cap).isEqualTo(CapReason.LEARNING)
        assertThat(outcome.learning).isEqualTo(MetricLearning(true, REQUIRED_DAYS - 1, REQUIRED_DAYS))
    }

    @Test
    fun `the cap holds while the key learns and lifts when the key is ready`() {
        val fresh = LearningTracker()
        val baselines = MapBaselineQuery().apply { put(hourBin(days = REQUIRED_DAYS - 1)) }
        val capper = LearningCapper(fresh, identityLookup, baselines)
        assertThat(capper.apply(identityRate()).cap).isEqualTo(CapReason.LEARNING)

        // The engine learns one more day; the next finding reads the new state, with no timer.
        baselines.put(hourBin(days = REQUIRED_DAYS))

        val outcome = capper.apply(identityRate())
        assertThat(outcome.capped).isFalse()
        assertThat(outcome.countsForVerdict).isTrue()
        assertThat(fresh.stateOf(SIM_0).metrics[IDENTITY]).isEqualTo(MetricLearning(false, REQUIRED_DAYS, REQUIRED_DAYS))
    }

    @Test
    fun `the all-hours baseline is read first`() {
        val baselines = MapBaselineQuery().apply {
            put(hourBin(days = 2, bin = BaselineSnapshot.GLOBAL_BIN))
            put(hourBin(days = 9))
        }
        val outcome = LearningCapper(LearningTracker(), identityLookup, baselines).apply(identityRate())
        assertThat(outcome.learning).isEqualTo(MetricLearning(true, 2, REQUIRED_DAYS))
    }

    @Test
    fun `a baseline that the engine no longer holds caps the finding again`() {
        val fresh = LearningTracker()
        val baselines = MapBaselineQuery().apply { put(hourBin(days = 9)) }
        val capper = LearningCapper(fresh, identityLookup, baselines)
        assertThat(capper.apply(identityRate()).capped).isFalse()

        baselines.clear()

        assertThat(capper.apply(identityRate()).capped).isTrue()
        assertThat(fresh.stateOf(SIM_0).metrics).doesNotContainKey(IDENTITY)
    }

    @Test
    fun `a failed baseline read caps the finding and is counted`() {
        val fresh = LearningTracker()
        val baselines = MapBaselineQuery().apply { put(hourBin(days = 9)) }
        val capper = LearningCapper(fresh, identityLookup, baselines)
        assertThat(capper.apply(identityRate()).capped).isFalse()

        baselines.failing = true

        val outcome = capper.apply(identityRate())
        assertThat(outcome.cap).isEqualTo(CapReason.LEARNING)
        assertThat(capper.baselineReadFailures).isEqualTo(1L)
    }

    @Test
    fun `with no baselines a rate finding uses only what the tracker holds`() {
        assertThat(LearningCapper(LearningTracker(), identityLookup).apply(identityRate()).capped).isTrue()
    }

    /** An in-memory baseline query that can fail on demand. */
    private class MapBaselineQuery : BaselineQuery {
        private val rows = ConcurrentHashMap<BaselineKey, BaselineSnapshot>()

        @Volatile
        var failing: Boolean = false

        fun put(snapshot: BaselineSnapshot) {
            rows[BaselineKey.of(snapshot)] = snapshot
        }

        fun clear() = rows.clear()

        override fun snapshot(key: BaselineKey): BaselineSnapshot? {
            check(!failing) { "The baseline engine is not readable." }
            return rows[key]
        }

        override fun learning(sim: SimSlot): Boolean = true
    }

    private companion object {
        /** Tuesday 13:00 in the weekday and hour bins. */
        const val HOUR_BIN = 37
    }
}
