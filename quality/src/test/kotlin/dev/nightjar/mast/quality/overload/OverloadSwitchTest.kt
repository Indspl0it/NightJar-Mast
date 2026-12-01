package dev.nightjar.mast.quality.overload

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith

class OverloadSwitchTest {

    private var nowMs = 1_000L
    private val switch = OverloadSwitch { nowMs }

    @Test
    fun theSwitchIsOffByDefault() {
        assertThat(switch.cpuMsNow()).isEqualTo(0)
        assertThat(switch.snapshot().on).isFalse()
    }

    @Test
    fun aSwitchOnLastsForItsDurationOnly() {
        switch.turnOn(cpuMsPerEvent = 20, durationMs = 5_000L)
        assertThat(switch.cpuMsNow()).isEqualTo(20)
        assertThat(switch.snapshot().remainingMs).isEqualTo(5_000L)

        nowMs += 4_999L
        assertThat(switch.cpuMsNow()).isEqualTo(20)

        nowMs += 1L
        assertThat(switch.cpuMsNow()).isEqualTo(0)
        assertThat(switch.snapshot().on).isFalse()
        assertThat(switch.snapshot().remainingMs).isEqualTo(0L)
    }

    @Test
    fun turnOffStopsAtOnceAndKeepsTheCounters() {
        switch.turnOn(cpuMsPerEvent = 20, durationMs = 5_000L)
        switch.recordBusy(3_000_000L)
        switch.recordIgnored()

        switch.turnOff()

        assertThat(switch.cpuMsNow()).isEqualTo(0)
        val snapshot = switch.snapshot()
        assertThat(snapshot.busySteps).isEqualTo(1L)
        assertThat(snapshot.busyCpuMs).isEqualTo(3L)
        assertThat(snapshot.ignoredSteps).isEqualTo(1L)
    }

    @Test
    fun aNewSwitchOnReplacesTheOldOneAndClearsTheCounters() {
        switch.turnOn(cpuMsPerEvent = 20, durationMs = 5_000L)
        switch.recordBusy(1_000_000L)

        switch.turnOn(cpuMsPerEvent = 50, durationMs = 1_000L)

        assertThat(switch.cpuMsNow()).isEqualTo(50)
        assertThat(switch.snapshot().busySteps).isEqualTo(0L)
    }

    @Test
    fun aNegativeCpuTimeIsNotCounted() {
        switch.recordBusy(-5L)
        assertThat(switch.snapshot().busyCpuMs).isEqualTo(0L)
        assertThat(switch.snapshot().busySteps).isEqualTo(1L)
    }

    @Test
    fun valuesOutOfRangeAreRefused() {
        assertFailsWith<IllegalArgumentException> { switch.turnOn(0, 1_000L) }
        assertFailsWith<IllegalArgumentException> { switch.turnOn(OverloadSwitch.MAX_CPU_MS_PER_EVENT + 1, 1_000L) }
        assertFailsWith<IllegalArgumentException> { switch.turnOn(10, 0L) }
        assertFailsWith<IllegalArgumentException> { switch.turnOn(10, OverloadSwitch.MAX_DURATION_MS + 1L) }
        assertThat(switch.cpuMsNow()).isEqualTo(0)
    }

    @Test
    fun anEndTimeNearTheClockLimitDoesNotOverflow() {
        nowMs = Long.MAX_VALUE - 10L
        switch.turnOn(cpuMsPerEvent = 5, durationMs = 1_000L)
        assertThat(switch.cpuMsNow()).isEqualTo(5)
    }
}
