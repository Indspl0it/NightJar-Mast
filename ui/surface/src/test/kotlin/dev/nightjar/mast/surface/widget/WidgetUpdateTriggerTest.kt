package dev.nightjar.mast.ui.surface.widget

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.surface.tile.SurfaceProtection
import dev.nightjar.mast.ui.surface.tile.SurfaceShape
import dev.nightjar.mast.ui.surface.tile.surfaceState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WidgetUpdateTriggerTest {

    private val clear = surfaceState()
    private val degraded = surfaceState(health = MonitoringState.DEGRADED, sims = emptyList())
    private val clearOtherSims = surfaceState(sims = emptyList())
    private val attack = surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK)

    @Test
    fun theFirstStateAndEachVerdictChangeShowAtOnce() = runTest {
        val shown = ArrayList<WidgetModel>()
        val states = MutableSharedFlow<SurfaceProtection>()
        val job = WidgetUpdateTrigger(update = { shown += it })
            .launchIn(this + UnconfinedTestDispatcher(testScheduler), states)

        states.emit(clear)
        runCurrent()
        assertThat(shown.map { it.icon }).hasSize(1)
        states.emit(attack)
        runCurrent()
        assertThat(shown.last()).isEqualTo(WidgetModel.from(attack))
        assertThat(shown).hasSize(2)
        job.cancel()
    }

    @Test
    fun everyChangeOfWhatTheWidgetShowsIsDrawnAtOnceAndEqualModelsAreNot() = runTest {
        val shown = ArrayList<WidgetModel>()
        val states = MutableSharedFlow<SurfaceProtection>()
        val job = WidgetUpdateTrigger(update = { shown += it })
            .launchIn(this + UnconfinedTestDispatcher(testScheduler), states)

        states.emit(clear)
        states.emit(clear)
        states.emit(clearOtherSims)
        states.emit(degraded)
        runCurrent()

        assertThat(shown).containsExactly(
            WidgetModel.from(clear),
            WidgetModel.from(clearOtherSims),
            WidgetModel.from(degraded),
        ).inOrder()
        assertThat(WidgetModels.latest.value).isEqualTo(WidgetModel.from(degraded))
        job.cancel()
    }

    @Test
    fun aFailingStateShowsTheNotKnownForm() = runTest {
        val shown = ArrayList<WidgetModel>()
        val failing = flow<SurfaceProtection> { error("The state source failed.") }

        WidgetUpdateTrigger(update = { shown += it }).follow(failing)

        assertThat(shown).containsExactly(WidgetModel.UNKNOWN)
        assertThat(WidgetModels.latest.value).isEqualTo(WidgetModel.UNKNOWN)
    }

    @Test
    fun aRefusedRedrawIsCountedAndTheNextChangeTriesAgain() = runTest {
        var calls = 0
        val trigger = WidgetUpdateTrigger(update = {
            calls++
            if (calls == 1) throw IllegalStateException("The launcher restarts.")
        })
        val states = flow {
            emit(clear)
            emit(attack)
        }

        trigger.follow(states)

        assertThat(calls).isEqualTo(2)
        assertThat(trigger.failedUpdates).isEqualTo(1)
    }

    @Test
    fun nothingIsDrawnWhileNoWidgetExistsButTheModelIsStillPublished() = runTest {
        val shown = ArrayList<WidgetModel>()
        val trigger = WidgetUpdateTrigger(update = { shown += it }, hasWidgets = { false })

        trigger.follow(flow { emit(attack) })

        assertThat(shown).isEmpty()
        assertThat(WidgetModels.latest.value).isEqualTo(WidgetModel.from(attack))
    }

    @Test
    fun aChangeOfTheCheckedMinuteIsDrawnAndAChangeInsideTheMinuteIsNot() = runTest {
        val shown = ArrayList<WidgetModel>()
        val states = flow {
            emit(surfaceState(checkedAtMillis = 60_000L))
            emit(surfaceState(checkedAtMillis = 90_000L))
            emit(surfaceState(checkedAtMillis = 120_000L))
        }

        WidgetUpdateTrigger(update = { shown += it }).follow(states)

        assertThat(shown.map { it.checkedMinute }).containsExactly(1L, 2L).inOrder()
    }
}
