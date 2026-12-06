package dev.nightjar.mast.replay.pipeline.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.correlation.incident.WallClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The tick loop of the pipeline: an event runs one tick at once, with no settle wait, and the
 * events of a burst share one tick.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CorrelationPipelineTickTest {
    // A status computation reads the store once. A requested tick computes it; a plain one does not.
    private val store = CountingStore(FakeIncidentStore())

    private fun pipeline(selfTick: Boolean) = CorrelationPipeline(
        store = store,
        load = { CorrelationInputs(TEST_LOOKUP, emptyList()) },
        gateStates = null,
        intentPort = null,
        health = null,
        elapsed = ElapsedClock { 0L },
        wall = WallClock { BASE_EPOCH_MS },
        config = PipelineConfig(selfTick = selfTick),
    )

    private fun TestScope.started(selfTick: Boolean): CorrelationPipeline {
        val pipeline = pipeline(selfTick)
        pipeline.start(backgroundScope)
        runCurrent()
        return pipeline
    }

    @Test
    fun oneWakeRunsOneTickAtOnce() = runTest {
        val pipeline = started(selfTick = true)
        val before = store.lists.get()
        val startTime = testScheduler.currentTime

        pipeline.requestTick()
        runCurrent()

        assertThat(store.lists.get() - before).isEqualTo(1)
        // No virtual time passed: the tick did not wait for a settle time.
        assertThat(testScheduler.currentTime).isEqualTo(startTime)
    }

    @Test
    fun aBurstOfWakesSharesOneTick() = runTest {
        val pipeline = started(selfTick = true)
        val before = store.lists.get()

        repeat(BURST) { pipeline.requestTick() }
        runCurrent()

        assertThat(store.lists.get() - before).isEqualTo(1)
    }

    @Test
    fun withoutSelfTickOnlyTheCallerRunsTicks() = runTest {
        val pipeline = started(selfTick = false)
        val before = store.lists.get()

        pipeline.requestTick()
        runCurrent()
        assertThat(store.lists.get() - before).isEqualTo(0)

        // requestTick asked for the status, so the caller's tick computes it once.
        pipeline.tick()
        assertThat(store.lists.get() - before).isEqualTo(1)
    }

    @Test
    fun findingsInARowAddNoStatusReadOnTheTick() = runTest {
        val pipeline = started(selfTick = true)
        val before = store.lists.get()

        // Each finding changes its incident, and that change computes the status once. The ticks
        // that the findings wake read nothing more: before the fix each one read the store again.
        for (seq in 1L..FINDINGS) {
            pipeline.submit(listOf(testFinding(seq, rateBased = false)))
            runCurrent()
        }
        // At most one read per finding (its incident change); the old tick added one more each.
        assertThat(store.lists.get() - before).isAtMost(FINDINGS.toInt())

        // A tick with no change and no due status reads nothing.
        val afterFindings = store.lists.get()
        pipeline.tick()
        assertThat(store.lists.get()).isEqualTo(afterFindings)
    }

    /** Counts the status reads of the store (one page read per status computation). */
    private class CountingStore(private val delegate: IncidentStore) : IncidentStore by delegate {
        val lists = AtomicInteger()

        // The status reads the stored alert incidents (Suspicious or Threat) of the last 24 h.
        override suspend fun listAlertSummaries(fromMs: Long, toMs: Long, limit: Int): List<Incident> {
            lists.incrementAndGet()
            return delegate.listAlertSummaries(fromMs, toMs, limit)
        }
    }

    private companion object {
        const val BASE_EPOCH_MS = 1_700_000_000_000L
        const val BURST = 5
        const val FINDINGS = 20L
    }
}
