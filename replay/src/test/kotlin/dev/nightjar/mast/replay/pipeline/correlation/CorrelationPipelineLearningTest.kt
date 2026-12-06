package dev.nightjar.mast.replay.pipeline.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.area.AreaLearningConfig
import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.correlation.incident.WallClock
import dev.nightjar.mast.correlation.learning.LearningConfig
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The learning cap through the whole pipeline: a strong rate finding raises a verdict only when the
 * baseline of its metric has finished learning.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CorrelationPipelineLearningTest {
    private val store = FakeIncidentStore()
    private val built = AtomicInteger()

    private fun TestScope.started(baselines: (() -> BaselineQuery)?): CorrelationPipeline {
        val pipeline = CorrelationPipeline(
            store = store,
            load = { CorrelationInputs(TEST_LOOKUP, emptyList()) },
            gateStates = null,
            intentPort = null,
            health = null,
            elapsed = ElapsedClock { 0L },
            wall = WallClock { PIPELINE_BASE_EPOCH_MS },
            config = PipelineConfig(selfTick = false),
            baselines = baselines,
        )
        pipeline.start(backgroundScope)
        runCurrent()
        return pipeline
    }

    private fun baselineOf(days: Int, ready: Boolean): () -> BaselineQuery = {
        built.incrementAndGet()
        OneBaseline(
            BaselineSnapshot(
                sim = TEST_SIM,
                plmn = "001-01",
                metric = TEST_METRIC,
                // An hourly metric: its baseline lives in a weekday and hour bin only.
                bin = HOUR_BIN,
                stats = mapOf("median" to 0.05),
                learningState = if (ready) "ready" else "learning",
                learningDays = days,
                updatedMs = PIPELINE_BASE_EPOCH_MS,
            ),
        )
    }

    @Test
    fun aRateFindingWithAReadyBaselineRaisesTheVerdict() = runTest {
        val pipeline = started(baselineOf(days = 9, ready = true))
        pipeline.submit(listOf(testFinding(1)))
        runCurrent()
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun aRateFindingWhileTheBaselineLearnsStaysInfo() = runTest {
        val pipeline = started(baselineOf(days = 2, ready = false))
        pipeline.submit(listOf(testFinding(1)))
        runCurrent()
        assertThat(store.all.single().verdict).isEqualTo(Verdict.INFO)
    }

    @Test
    fun theLearningCapUsesTheSameDaysAsTheAreaAndBaselineLearning() {
        // One rule: learned after 3 distinct calendar days. The three modules cannot see each other,
        // so this is the one place that holds the three values side by side.
        assertThat(LearningConfig.DEFAULT_DAYS_REQUIRED).isEqualTo(AreaLearningConfig().learnedDays)
        assertThat(LearningConfig.DEFAULT_DAYS_REQUIRED).isEqualTo(BaselineConfig.DEFAULT_LEARNING_DAYS)
        assertThat(LearningConfig.DEFAULT_DAYS_REQUIRED).isEqualTo(3)
    }

    @Test
    fun withNoBaselinesARateFindingStaysInfo() = runTest {
        val pipeline = started(baselines = null)
        pipeline.submit(listOf(testFinding(1)))
        runCurrent()
        assertThat(store.all.single().verdict).isEqualTo(Verdict.INFO)
    }

    @Test
    fun theBaselinesAreMadeOnceAtStartBeforeAnyFinding() = runTest {
        val pipeline = started(baselineOf(days = 9, ready = true))
        assertThat(built.get()).isEqualTo(1)
        pipeline.submit(listOf(testFinding(1), testFinding(2)))
        runCurrent()
        assertThat(built.get()).isEqualTo(1)
    }

    /** Holds one baseline snapshot under its key. */
    private class OneBaseline(private val row: BaselineSnapshot) : BaselineQuery {
        override fun snapshot(key: BaselineKey): BaselineSnapshot? = row.takeIf { BaselineKey.of(it) == key }

        override fun learning(sim: SimSlot): Boolean = row.learningState != "ready"
    }

    private companion object {
        /** Tuesday 13:00 in the weekday and hour bins. */
        const val HOUR_BIN = 37
    }
}
