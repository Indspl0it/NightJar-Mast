package dev.nightjar.mast.ui.surface.tile

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TileUpdateTriggerTest {

    @Test
    fun theFirstStateAsksForOneUpdate() = runTest {
        var requests = 0
        TileUpdateTrigger { requests++ }.follow(flowOf(surfaceState()))

        assertThat(requests).isEqualTo(1)
    }

    @Test
    fun aStateThatDoesNotChangeTheTileAsksForNoUpdate() = runTest {
        var requests = 0
        val sameTile = surfaceState(sims = emptyList())
        TileUpdateTrigger { requests++ }.follow(flowOf(surfaceState(), sameTile, surfaceState()))

        assertThat(requests).isEqualTo(1)
    }

    @Test
    fun eachChangeOfTheTileAsksForOneUpdateAtOnce() = runTest {
        var requests = 0
        val states = MutableSharedFlow<SurfaceProtection>()
        val job = TileUpdateTrigger { requests++ }
            .launchIn(this + UnconfinedTestDispatcher(testScheduler), states)

        states.emit(surfaceState())
        assertThat(requests).isEqualTo(1)
        states.emit(surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK))
        assertThat(requests).isEqualTo(2)
        states.emit(surfaceState(monitoring = false, subtitle = SurfaceSubtitle.MONITORING_OFF))
        assertThat(requests).isEqualTo(3)
        job.cancel()
    }

    @Test
    fun aFailingStateAsksForAnUpdateToTheNotKnownForm() = runTest {
        var requests = 0
        val failing = flow<SurfaceProtection> { error("The state source failed.") }
        TileUpdateTrigger { requests++ }.follow(failing)

        assertThat(requests).isEqualTo(1)
    }
}
