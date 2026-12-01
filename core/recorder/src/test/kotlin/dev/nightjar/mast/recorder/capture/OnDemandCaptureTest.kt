package dev.nightjar.mast.recorder.capture

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnDemandCaptureTest {

    /** The on-demand part of a slice writer, in memory. */
    private class FakeSlices : OnDemandSlices {
        val flow = MutableStateFlow(false)
        val starts = mutableListOf<Pair<Long, Long>>()
        var stops = 0
        var available = true

        override val running: StateFlow<Boolean> = flow

        override fun start(lookBackMs: Long, maxDurationMs: Long): Boolean {
            if (!available || flow.value) return false
            starts += lookBackMs to maxDurationMs
            flow.value = true
            return true
        }

        override fun stop(): Boolean {
            if (!flow.value) return false
            stops++
            return true
        }

        /** The writer finishes the slice. */
        fun finish() {
            flow.value = false
        }
    }

    private class FakeNotice : CaptureNotice {
        val shown = mutableListOf<Long>()
        var hidden = 0
        var fail = false

        override fun show(endsAtMs: Long) {
            if (fail) throw IllegalStateException("no channel")
            shown += endsAtMs
        }

        override fun hide() {
            hidden++
        }
    }

    private val clock = FakeClock(startWallMs = T0)
    private val slices = FakeSlices()
    private val research = MutableStateFlow(true)
    private val notice = FakeNotice()
    private val capture = OnDemandCapture(slices, { research }, notice, clock)

    @Test
    fun withResearchModeOnACaptureStartsFromThirtyMinutesBackForAtMostAnHour() = runTest {
        assertThat(capture.start()).isEqualTo(CaptureStartResult.STARTED)

        assertThat(slices.starts).containsExactly(30L * MIN to 60L * MIN)
        assertThat(capture.state.value).isEqualTo(CaptureState.Running(T0, T0 - 30L * MIN, T0 + 60L * MIN))
        assertThat(notice.shown).containsExactly(T0 + 60L * MIN)
    }

    @Test
    fun withResearchModeOffNothingStarts() = runTest {
        research.value = false

        assertThat(capture.start()).isEqualTo(CaptureStartResult.RESEARCH_MODE_OFF)
        assertThat(slices.starts).isEmpty()
        assertThat(capture.state.value).isEqualTo(CaptureState.Idle)
        assertThat(notice.shown).isEmpty()
    }

    @Test
    fun aSecondStartChangesNothing() = runTest {
        capture.start()

        assertThat(capture.start()).isEqualTo(CaptureStartResult.ALREADY_RUNNING)
        assertThat(slices.starts).hasSize(1)
    }

    @Test
    fun withoutTheRawModemLogNothingStarts() = runTest {
        slices.available = false

        assertThat(capture.start()).isEqualTo(CaptureStartResult.NOT_AVAILABLE)
        assertThat(capture.state.value).isEqualTo(CaptureState.Idle)
        assertThat(notice.shown).isEmpty()
    }

    @Test
    fun stopEndsTheSliceAndTheStateGoesIdleWhenTheWriterFinishes() = runTest {
        backgroundScope.launch { capture.run() }
        runCurrent()
        capture.start()
        runCurrent()

        assertThat(capture.stop()).isTrue()
        assertThat(slices.stops).isEqualTo(1)
        assertThat(capture.state.value).isInstanceOf(CaptureState.Running::class.java)

        slices.finish()
        runCurrent()
        assertThat(capture.state.value).isEqualTo(CaptureState.Idle)
        assertThat(notice.hidden).isEqualTo(1)
    }

    @Test
    fun stopWithoutACaptureReturnsFalse() = runTest {
        assertThat(capture.stop()).isFalse()
    }

    @Test
    fun theTimeLimitEndOfTheWriterEndsTheState() = runTest {
        backgroundScope.launch { capture.run() }
        runCurrent()
        capture.start()
        runCurrent()

        // The writer ends the slice by itself after 60 minutes.
        slices.finish()
        runCurrent()

        assertThat(capture.state.value).isEqualTo(CaptureState.Idle)
        assertThat(notice.hidden).isEqualTo(1)
    }

    @Test
    fun researchModeOffStopsARunningCapture() = runTest {
        backgroundScope.launch { capture.run() }
        runCurrent()
        capture.start()
        runCurrent()

        research.value = false
        runCurrent()

        assertThat(slices.stops).isEqualTo(1)
    }

    @Test
    fun theCaptureRunsAlsoWhenTheNoticeCannotShow() = runTest {
        notice.fail = true

        assertThat(capture.start()).isEqualTo(CaptureStartResult.STARTED)
        assertThat(capture.state.value).isInstanceOf(CaptureState.Running::class.java)
    }

    @Test
    fun aStartJustBeforeTheWatchSeesItIsNotEndedAtOnce() = runTest {
        capture.start()
        backgroundScope.launch { capture.run() }
        runCurrent()

        assertThat(capture.state.value).isInstanceOf(CaptureState.Running::class.java)
        assertThat(notice.hidden).isEqualTo(0)
    }

    @Test
    fun theStateGoesIdleWhenTheWatchIsCancelled() = runTest {
        val watch = launch { capture.run() }
        runCurrent()
        capture.start()
        runCurrent()

        watch.cancel()
        runCurrent()

        assertThat(capture.state.value).isEqualTo(CaptureState.Idle)
        assertThat(notice.hidden).isEqualTo(1)
    }

    private companion object {
        const val T0: Long = 1_800_000_000_000L
        const val MIN: Long = 60_000L
    }
}
