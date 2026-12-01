package dev.nightjar.mast.recorder.rollup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.health.ModemRate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

class RollupWorkTest {
    private val now = 1_700_000_040_000L

    private class Clock0(private val now: Long) : Clock {
        override fun elapsedNs(): Long = 0L
        override fun wallMs(): Long = now
    }

    /** A store whose cursor read fails with [error], or works when [error] is null. */
    private class Store(private val error: Exception?) : RollupStore {
        var cursor: Long? = null

        override suspend fun samples(fromMs: Long, toMs: Long): List<RollupSample> = emptyList()
        override suspend fun rates(fromMs: Long, toMs: Long): List<ModemRate> = emptyList()
        override suspend fun upsertCellRollups(rows: List<CellMinuteRollup>) = Unit
        override suspend fun upsertRateRollups(rows: List<RateMinuteRollup>) = Unit
        override suspend fun cursor(): Long? {
            error?.let { throw it }
            return cursor
        }

        override suspend fun saveCursor(endMs: Long) {
            cursor = endMs
        }
    }

    private fun runner(error: Exception? = null) = RollupRunner(Store(error), Clock0(now))

    @Test
    fun aGoodRunSucceeds() = runTest {
        assertThat(RollupWork.run(runner())).isEqualTo(RollupWork.Outcome.SUCCESS)
    }

    @Test
    fun aFailedRunFailsThePeriodAndIsNotRetried() = runTest {
        val failing = runner(IOException("store closed"))

        assertThat(RollupWork.run(failing)).isEqualTo(RollupWork.Outcome.FAILURE)
    }

    @Test
    fun cancellationIsNeverCaught() = runTest {
        assertFailsWith<CancellationException> {
            RollupWork.run(runner(CancellationException("stopped")))
        }
    }

    @Test
    fun theScheduleComponentQueuesTheWorkOnEachStart() = runTest {
        var calls = 0
        val component = RollupScheduleComponent { calls++ }

        component.run()
        component.run()

        // The real scheduler uses unique periodic work (UPDATE), so two calls still give one queued work.
        assertThat(calls).isEqualTo(2)
        assertThat(component.name).isEqualTo("rollup_schedule")
        assertThat(RollupWorker.PERIOD_MINUTES).isEqualTo(60L)
    }
}
