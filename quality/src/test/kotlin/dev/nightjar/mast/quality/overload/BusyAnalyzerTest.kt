package dev.nightjar.mast.quality.overload

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import java.io.File
import kotlin.test.assertFailsWith

class BusyAnalyzerTest {

    private var nowMs = 0L
    private val switch = OverloadSwitch { nowMs }

    // Each read moves the clocks on by 1 ms, so a busy step ends after a known number of reads.
    private var cpu = 0L
    private var wall = 0L
    private var cpuReads = 0
    private var cpuMoves = true
    private var cpuSupported = true

    private fun analyzer(text: () -> String = { assetText() }) = BusyAnalyzer(
        switch = switch,
        descriptorText = text,
        cpuNs = {
            cpuReads++
            if (!cpuSupported) {
                -1L
            } else {
                if (cpuMoves) cpu += NS_PER_MS
                cpu
            }
        },
        wallNs = {
            wall += NS_PER_MS
            wall
        },
    )

    private fun event(type: String?) = NormalizedEvent(
        seq = 1L,
        ts_elapsed_ns = 1L,
        sim = 0,
        source = Source.SOURCE_APP,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = OverloadLoad.BACKEND,
        ts_wall_ms = 1L,
        generic_event = type?.let { GenericEvent(type = it) },
        cell_observed = if (type == null) CellObserved() else null,
    )

    private val state = ByteArray(0)

    @Test
    fun theDescriptorAssetMatchesTheAnalyzer() {
        val descriptor = analyzer().descriptor

        assertThat(descriptor.id).isEqualTo(BusyAnalyzer.ID)
        assertThat(descriptor.version).isEqualTo(BusyAnalyzer.VERSION)
        assertThat(descriptor.kotlinClassName).isEqualTo(BusyAnalyzer::class.java.name)
        assertThat(descriptor.consumes).containsExactly("GenericEvent")
        assertThat(descriptor.defaultEnabled).isTrue()
        // A load event must cost more than the budget, or the scheduler never throttles.
        assertThat(descriptor.budgetMs).isLessThan(OverloadSwitch.MAX_CPU_MS_PER_EVENT)
        assertThat(descriptor.problems()).isEmpty()
    }

    @Test
    fun aDescriptorThatCannotBeReadGivesARuntimeException() {
        val broken = analyzer { throw java.io.IOException("gone") }

        assertFailsWith<IllegalStateException> { broken.descriptor }
    }

    @Test
    fun whileOffALoadEventUsesNoCpu() {
        val busy = analyzer()

        val step = busy.step(event(OverloadLoad.TYPE_LOAD), state)

        assertThat(step.findings).isEmpty()
        assertThat(cpuReads).isEqualTo(0)
        assertThat(switch.snapshot().ignoredSteps).isEqualTo(1L)
        assertThat(switch.snapshot().busySteps).isEqualTo(0L)
    }

    @Test
    fun whileOnALoadEventUsesTheSetCpuTime() {
        val busy = analyzer()
        switch.turnOn(cpuMsPerEvent = 20, durationMs = 60_000L)

        val step = busy.step(event(OverloadLoad.TYPE_LOAD), state)

        assertThat(step.findings).isEmpty()
        assertThat(step.state).isSameInstanceAs(state)
        val snapshot = switch.snapshot()
        assertThat(snapshot.busySteps).isEqualTo(1L)
        assertThat(snapshot.busyCpuMs).isAtLeast(20L)
    }

    @Test
    fun otherEventsNeverUseCpu() {
        val busy = analyzer()
        switch.turnOn(cpuMsPerEvent = 20, durationMs = 60_000L)

        busy.step(event(OverloadLoad.TYPE_PROBE), state)
        busy.step(event("rrc.si_value_tag_changed"), state)
        busy.step(event(null), state)

        assertThat(cpuReads).isEqualTo(0)
        assertThat(switch.snapshot().busySteps).isEqualTo(0L)
    }

    @Test
    fun withoutAThreadCpuClockTheMonotonicClockCounts() {
        cpuSupported = false
        val busy = analyzer()

        val used = busy.burn(10)

        assertThat(used).isAtLeast(10L * NS_PER_MS)
        assertThat(wall).isAtMost(12L * NS_PER_MS)
    }

    @Test
    fun aStepThatGetsNoCpuEndsAtTheMonotonicLimit() {
        cpuMoves = false
        val busy = analyzer()

        val used = busy.burn(10)

        // 4 x 10 ms + 50 ms of monotonic time, then the step gives up.
        assertThat(used).isEqualTo(0L)
        assertThat(wall).isAtLeast(90L * NS_PER_MS)
        assertThat(wall).isAtMost(92L * NS_PER_MS)
    }

    @Test
    fun anEndedSwitchOnMakesTheAnalyzerInertAgain() {
        val busy = analyzer()
        switch.turnOn(cpuMsPerEvent = 20, durationMs = 1_000L)
        nowMs += 1_000L

        busy.step(event(OverloadLoad.TYPE_LOAD), state)

        assertThat(cpuReads).isEqualTo(0)
        assertThat(switch.snapshot().ignoredSteps).isEqualTo(1L)
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L

        // Unit tests run in the module folder.
        fun assetText(): String = File("src/main/assets/${BusyAnalyzer.DESCRIPTOR_ASSET}").readText()
    }
}
