package dev.nightjar.mast.research.home

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class ResearchAutoOffTest {
    private class Mode(on: Boolean, private val failOff: Boolean = false) : ResearchModeStore {
        val flow = MutableStateFlow(on)
        var offCalls = 0
        override val enabled: Flow<Boolean> = flow
        override suspend fun setEnabled(on: Boolean) {
            if (!on) offCalls++
            if (!on && failOff) throw java.io.IOException("not saved")
            flow.value = on
        }
    }

    private fun TestScope.autoOff(mode: Mode): ResearchAutoOff {
        val dispatcher = StandardTestDispatcher(testScheduler)
        // The elapsed clock follows the test scheduler, so the deadline moves with virtual time.
        val clock = object : Clock {
            override fun elapsedNs(): Long = testScheduler.currentTime * 1_000_000L
            override fun wallMs(): Long = testScheduler.currentTime
        }
        return ResearchAutoOff(mode, Optional.of(clock), dispatcher).also {
            it.start()
            runCurrent()
        }
    }

    @Test
    fun researchModeTurnsOffTwentyMinutesAfterItStarts() = runTest {
        val mode = Mode(on = true)
        autoOff(mode)

        advanceTimeBy(ResearchAutoOff.IDLE_MILLIS - 1)
        runCurrent()
        assertThat(mode.flow.value).isTrue()

        advanceTimeBy(1)
        runCurrent()
        assertThat(mode.flow.value).isFalse()
        assertThat(mode.offCalls).isEqualTo(1)
    }

    @Test
    fun theOffTimeOnTheWallClockFollowsTheOneDeadline() = runTest {
        val mode = Mode(on = true)
        val autoOff = autoOff(mode)
        val seen = mutableListOf<Long?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            autoOff.turnsOffAtWallMs().collect { seen += it }
        }
        assertThat(seen.last()).isEqualTo(ResearchAutoOff.IDLE_MILLIS)

        advanceTimeBy(5 * 60 * 1_000L)
        autoOff.touch()
        runCurrent()
        assertThat(seen.last()).isEqualTo(5 * 60 * 1_000L + ResearchAutoOff.IDLE_MILLIS)
    }

    @Test
    fun theOffTimeIsGoneWhileResearchModeIsOff() = runTest {
        val autoOff = autoOff(Mode(on = false))
        val seen = mutableListOf<Long?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            autoOff.turnsOffAtWallMs().collect { seen += it }
        }
        assertThat(seen.last()).isNull()
    }

    @Test
    fun eachInteractionMovesTheOneDeadline() = runTest {
        val mode = Mode(on = true)
        val autoOff = autoOff(mode)

        advanceTimeBy(15 * 60 * 1_000L)
        autoOff.touch()
        runCurrent()
        // 15 + 19 minutes after the start: past the first deadline, before the new one.
        advanceTimeBy(19 * 60 * 1_000L)
        runCurrent()
        assertThat(mode.flow.value).isTrue()

        advanceTimeBy(60 * 1_000L)
        runCurrent()
        assertThat(mode.flow.value).isFalse()
        assertThat(mode.offCalls).isEqualTo(1)
    }

    @Test
    fun anInteractionWhileResearchModeIsOffStartsNothing() = runTest {
        val mode = Mode(on = false)
        val autoOff = autoOff(mode)

        autoOff.touch()
        advanceTimeBy(ResearchAutoOff.IDLE_MILLIS * 2)
        runCurrent()

        assertThat(mode.offCalls).isEqualTo(0)
    }

    @Test
    fun turningResearchModeOffByHandEndsTheWait() = runTest {
        val mode = Mode(on = true)
        autoOff(mode)

        advanceTimeBy(5 * 60 * 1_000L)
        mode.setEnabled(false)
        mode.offCalls = 0
        advanceTimeBy(ResearchAutoOff.IDLE_MILLIS * 2)
        runCurrent()

        assertThat(mode.offCalls).isEqualTo(0)
    }

    @Test
    fun turningResearchModeOnAgainStartsANewDeadline() = runTest {
        val mode = Mode(on = true)
        autoOff(mode)
        advanceTimeBy(ResearchAutoOff.IDLE_MILLIS)
        runCurrent()
        assertThat(mode.flow.value).isFalse()

        mode.setEnabled(true)
        runCurrent()
        advanceTimeBy(ResearchAutoOff.IDLE_MILLIS - 1)
        runCurrent()
        assertThat(mode.flow.value).isTrue()

        advanceTimeBy(1)
        runCurrent()
        assertThat(mode.flow.value).isFalse()
    }

    @Test
    fun aStoreThatCannotSaveIsTriedOnceAndNotAgain() = runTest {
        val mode = Mode(on = true, failOff = true)
        autoOff(mode)

        advanceTimeBy(ResearchAutoOff.IDLE_MILLIS * 3)
        runCurrent()

        assertThat(mode.offCalls).isEqualTo(1)
        assertThat(mode.flow.value).isTrue()
    }

    @Test
    fun startingTwiceKeepsOneDeadline() = runTest {
        val mode = Mode(on = true)
        val autoOff = autoOff(mode)
        autoOff.start()
        runCurrent()

        advanceTimeBy(ResearchAutoOff.IDLE_MILLIS)
        runCurrent()

        assertThat(mode.offCalls).isEqualTo(1)
    }
}
