package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import org.junit.Test

/** The health note that an analyzer gets when the lane first throttles it. */
class SimPipelineThrottleHealthTest {

    @Test
    fun `the first throttle makes one health event that names the analyzer`() {
        val config = SchedulerConfig(overrunLimit = 2)
        val p = pipeline(listOf(Analyzers.nullCipher), config = config, cpu = StepCpuClock(perReadNs = 3 * MS))

        // One overrun is not enough: no note yet.
        val first = p.onEvents(listOf(securityMode(1, SECOND)))
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.INLINE)
        assertThat(first.health).isEmpty()

        val second = p.onEvents(listOf(securityMode(2, 2 * SECOND)))
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.THROTTLED)
        val health = second.health.single()
        assertThat(health.source).isEqualTo(Source.SOURCE_APP)
        assertThat(health.sim).isEqualTo(0)
        assertThat(health.pipeline_health?.component).isEqualTo(PipelineHealth.Component.COMPONENT_ANALYZER)
        assertThat(health.pipeline_health?.component_id).isEqualTo("null_cipher")
        // A throttled analyzer still sees every event, so the note is live, never degraded.
        assertThat(health.pipeline_health?.state).isEqualTo(PipelineHealth.State.STATE_OK)
        assertThat(health.pipeline_health?.detail_code).isEqualTo(SimPipeline.DETAIL_THROTTLED)
    }

    @Test
    fun `a throttled analyzer makes no second throttle note`() {
        val config = SchedulerConfig(overrunLimit = 1, throttledQueueCapacity = 64)
        val p = pipeline(listOf(Analyzers.nullCipher), config = config, cpu = StepCpuClock(perReadNs = 3 * MS))

        val throttled = p.onEvents(listOf(securityMode(1, SECOND)))
        val codes = throttled.health.map { it.pipeline_health?.detail_code }
        assertThat(codes).containsExactly(SimPipeline.DETAIL_THROTTLED)

        val later = (2L..6L).flatMap { p.onEvents(listOf(securityMode(it, it * SECOND))).health }
        assertThat(later.map { it.pipeline_health?.detail_code }).doesNotContain(SimPipeline.DETAIL_THROTTLED)
    }

    @Test
    fun `an analyzer within its budget makes no health event`() {
        val p = pipeline(listOf(Analyzers.nullCipher), cpu = StepCpuClock(perReadNs = 0L))

        val health = (1L..10L).flatMap { p.onEvents(listOf(securityMode(it, it * SECOND))).health }

        assertThat(health).isEmpty()
        assertThat(p.stats().analyzers.single().mode).isEqualTo(AnalyzerMode.INLINE)
    }

    @Test
    fun `the throttle and overflow notes have different detail codes`() {
        assertThat(SimPipeline.DETAIL_THROTTLED).isNotEqualTo(SimPipeline.DETAIL_QUEUE_FULL)
        assertThat(SimPipeline.DETAIL_THROTTLED).isNotEqualTo(SimPipeline.DETAIL_FAILURES)
    }
}
