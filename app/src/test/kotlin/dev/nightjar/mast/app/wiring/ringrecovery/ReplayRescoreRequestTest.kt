package dev.nightjar.mast.app.wiring.ringrecovery

import dev.nightjar.mast.replay.engine.ReplaySource
import dev.nightjar.mast.replay.rescore.RescoreRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The adapter only hands the range to the runner and lets its failure through. The runner itself
 * (guards, one re-score at a time, a real replay through the engine) is tested in the replay module.
 */
class ReplayRescoreRequestTest {

    private val ranges = mutableListOf<Pair<Long, Long>>()
    private var made = 0

    private fun request(newRescorer: () -> dev.nightjar.mast.replay.rescore.Rescorer) = ReplayRescoreRequest(
        RescoreRunner(
            newRescorer = newRescorer,
            sourceFor = { from, to ->
                ranges += from to to
                ReplaySource { emptyFlow() }
            },
            dispatcher = Dispatchers.Unconfined,
        ),
    )

    @Test
    fun aRangeThatIsNotValidIsIgnoredWithoutBuildingAnything() = runBlocking {
        val request = request { made++; error("must not be built") }
        request.rescore(-1L, 10L)
        request.rescore(20L, 10L)
        assertEquals(0, made)
        assertEquals(emptyList(), ranges)
    }

    @Test
    fun aFailureOfTheReplayIsThrownToTheRecovery() = runBlocking {
        val request = request { made++; throw IllegalStateException("no analyzers") }
        assertFailsWith<IllegalStateException> { request.rescore(0L, 10L) }
        assertEquals(1, made)
    }
}
