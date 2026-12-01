package dev.nightjar.mast.detection.health.registry

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.SourceState
import org.junit.Test
import nightjar.contract.v1.PipelineHealth as HealthEvent

class HealthEventMappingTest {

    @Test
    fun theKeyNamesTheKindTheIdAndTheSim() {
        val analyzer = HealthEvent(component = HealthEvent.Component.COMPONENT_ANALYZER, component_id = "null_cipher")
        val bridge = HealthEvent(component = HealthEvent.Component.COMPONENT_BRIDGE)

        assertThat(HealthEventMapping.componentKey(analyzer, 1)).isEqualTo("analyzer:null_cipher@1")
        assertThat(HealthEventMapping.componentKey(bridge, -1)).isEqualTo("bridge")
    }

    @Test
    fun aKeyWithSpacesOrTooLongIsRefused() {
        val spaced = HealthEvent(component = HealthEvent.Component.COMPONENT_HOOK, component_id = "a b")
        val long = HealthEvent(component = HealthEvent.Component.COMPONENT_HOOK, component_id = "z".repeat(80))

        assertThat(HealthEventMapping.componentKey(spaced, 0)).isNull()
        assertThat(HealthEventMapping.componentKey(long, 0)).isNull()
    }

    @Test
    fun onlyAnOkStateReadsLive() {
        val states = HealthEvent.State.entries.associateWith { HealthEventMapping.sourceState(it) }

        assertThat(states.filterValues { it == SourceState.LIVE }.keys).containsExactly(HealthEvent.State.STATE_OK)
        assertThat(states.getValue(HealthEvent.State.STATE_UNSPECIFIED)).isEqualTo(SourceState.UNKNOWN)
        assertThat(states.getValue(HealthEvent.State.STATE_DEGRADED)).isEqualTo(SourceState.DEGRADED)
        assertThat(states.getValue(HealthEvent.State.STATE_DISABLED)).isEqualTo(SourceState.OFF)
    }

    @Test
    fun aDetailCodeBecomesASafeReasonKey() {
        assertThat(HealthEventMapping.reasonKey("Queue-Full")).isEqualTo("health_detail_queue_full")
        assertThat(HealthEventMapping.reasonKey("  ")).isEqualTo(PipelineHealthRegistry.REASON_NOT_LIVE)
    }

    @Test
    fun aLiveReportHasNoReasonAndNoUnsetTime() {
        val event = HealthEvent(state = HealthEvent.State.STATE_OK, detail_code = "ok")
        val health = HealthEventMapping.toHealth(event, 0L)

        assertThat(health.state).isEqualTo(SourceState.LIVE)
        assertThat(health.reasonKey).isNull()
        assertThat(health.lastDataMs).isNull()
    }
}
