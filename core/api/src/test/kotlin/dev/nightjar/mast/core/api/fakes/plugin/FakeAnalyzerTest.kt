package dev.nightjar.mast.core.api.fakes.plugin

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerSamples
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.testFinding
import dev.nightjar.mast.core.api.model.detection.testSimContext
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.test.assertFailsWith

class FakeAnalyzerTest {

    private val descriptor = AnalyzerSamples.identityRequest()
    private val ctx = testSimContext()
    private val cellFinding = testFinding(rawSeverity = RawSeverity.HIGH)
    private val tickFinding = testFinding(rawSeverity = RawSeverity.LOW, tsElapsedNs = 2_000L)

    private val cellEvent =
        NormalizedEvent(seq = 1, sim = 0, confidence = Confidence.CONFIDENCE_HIGH, cell_observed = CellObserved())
    private val netTypeEvent =
        NormalizedEvent(seq = 2, sim = 0, confidence = Confidence.CONFIDENCE_HIGH, net_type_changed = NetTypeChanged())
    private val noBodyEvent = NormalizedEvent(seq = 3, sim = 0, confidence = Confidence.CONFIDENCE_HIGH)

    private fun analyzer() = FakeAnalyzer(
        descriptor = descriptor,
        findingsByType = mapOf(EventType.CELL_OBSERVED to listOf(cellFinding)),
        tickFindings = listOf(tickFinding),
    )

    @Test
    fun aMatchingEventGivesTheConfiguredFindings() {
        val fake = analyzer()

        val step = fake.onEvent(cellEvent, ctx, fake.initialState(), nowNs = 10L)

        assertThat(step.findings).containsExactly(cellFinding)
        assertThat(FakeAnalyzer.stepCount(step.state)).isEqualTo(1L)
    }

    @Test
    fun anotherTypeOrAnEventWithoutBodyGivesNoFindings() {
        val fake = analyzer()
        val start = fake.initialState()

        assertThat(fake.onEvent(netTypeEvent, ctx, start, 10L).findings).isEmpty()
        assertThat(fake.onEvent(noBodyEvent, ctx, start, 10L).findings).isEmpty()
    }

    @Test
    fun aTickGivesTheTickFindings() {
        val fake = analyzer()

        val step = fake.onTick(ctx, fake.initialState(), nowNs = 20L)

        assertThat(step.findings).containsExactly(tickFinding)
    }

    @Test
    fun theStateCountsStepsAndABrokenStateCountsAsZero() {
        val fake = analyzer()
        val start = fake.initialState()

        val first = fake.onEvent(cellEvent, ctx, start, 1L)
        val second = fake.onTick(ctx, first.state, 2L)
        val fromBroken = fake.onEvent(cellEvent, ctx, byteArrayOf(1, 2, 3), 3L)
        val fromEmpty = fake.onTick(ctx, ByteArray(0), 4L)

        assertThat(FakeAnalyzer.stepCount(start)).isEqualTo(0L)
        assertThat(FakeAnalyzer.stepCount(second.state)).isEqualTo(2L)
        assertThat(FakeAnalyzer.stepCount(fromBroken.state)).isEqualTo(1L)
        assertThat(FakeAnalyzer.stepCount(fromEmpty.state)).isEqualTo(1L)
    }

    @Test
    fun theCountStopsAtTheLargestValue() {
        val fake = analyzer()
        val max = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(Long.MAX_VALUE).array()

        val step = fake.onTick(ctx, max, 1L)

        assertThat(FakeAnalyzer.stepCount(step.state)).isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun theSameInputsGiveTheSameStep() {
        val one = analyzer()
        val two = analyzer()

        assertThat(one.onEvent(cellEvent, ctx, one.initialState(), 5L))
            .isEqualTo(two.onEvent(cellEvent, ctx, two.initialState(), 5L))
    }

    @Test
    fun anInjectedFailureThrowsOnceAndTheNextStepWorks() {
        val fake = analyzer()
        val start = fake.initialState()
        fake.failNext(times = 2)

        assertFailsWith<IllegalStateException> { fake.onEvent(cellEvent, ctx, start, 1L) }
        assertFailsWith<IllegalStateException> { fake.onTick(ctx, start, 2L) }
        val step = fake.onEvent(cellEvent, ctx, start, 3L)

        assertThat(FakeAnalyzer.stepCount(step.state)).isEqualTo(1L)
        assertFailsWith<IllegalArgumentException> { fake.failNext(times = 0) }
    }

    @Test
    fun everyCallIsRecordedWithACopyOfTheState() {
        val fake = analyzer()
        val state = fake.initialState()

        fake.onEvent(cellEvent, ctx, state, 7L)
        state[0] = 9
        fake.onTick(ctx, state, 8L)

        assertThat(fake.callLog.methods()).containsExactly("initialState", "onEvent", "onTick").inOrder()
        val recorded = fake.callLog.callsTo("onEvent").single().args
        assertThat(recorded[0]).isEqualTo(cellEvent)
        assertThat(recorded[1]).isEqualTo(ctx)
        assertThat((recorded[2] as ByteArray).contentEquals(ByteArray(Long.SIZE_BYTES))).isTrue()
        assertThat(recorded[3]).isEqualTo(7L)
    }

    @Test
    fun metaUsesTheDescriptorIdAndTheCurrentApiLevel() {
        val fake = analyzer()

        assertThat(fake.descriptor).isEqualTo(descriptor)
        assertThat(fake.meta.id).isEqualTo(descriptor.id)
        assertThat(CORE_API_LEVEL in fake.meta.apiLevels).isTrue()
    }
}
