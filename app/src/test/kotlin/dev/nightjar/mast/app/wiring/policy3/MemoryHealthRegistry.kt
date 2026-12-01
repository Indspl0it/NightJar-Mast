package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A health registry for tests of the policy wiring. It keeps the reports in memory. */
class MemoryHealthRegistry : HealthRegistry {
    private val state = MutableStateFlow<Map<String, PipelineHealth>>(emptyMap())

    override val statuses: StateFlow<Map<String, PipelineHealth>> = state.asStateFlow()

    override val blindSpots: StateFlow<List<BlindSpot>> = MutableStateFlow(emptyList())

    override fun report(component: String, health: PipelineHealth) {
        if (component.isEmpty() || component.length > HealthRegistry.MAX_COMPONENT_ID) return
        state.update { current ->
            val full = component !in current && current.size >= HealthRegistry.MAX_COMPONENTS
            if (full) current else current + (component to health)
        }
    }
}
