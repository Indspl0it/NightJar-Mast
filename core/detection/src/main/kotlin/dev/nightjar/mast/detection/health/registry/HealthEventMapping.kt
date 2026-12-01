package dev.nightjar.mast.detection.health.registry

import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import nightjar.contract.v1.PipelineHealth as HealthEvent

/** Maps the pipeline-health events of the bus to registry reports. */
object HealthEventMapping {
    /** The prefix of a reason key made from an event detail code. */
    const val REASON_PREFIX: String = "health_detail_"

    /**
     * The registry component of [event] on [sim]: the component kind, then the component ID when
     * there is one, then the SIM slot when the event is for one SIM. For example
     * `analyzer:null_cipher@0`. Null when the key is not a valid component ID.
     */
    fun componentKey(event: HealthEvent, sim: Int): String? {
        val kind = event.component.name.removePrefix(COMPONENT_PREFIX).lowercase()
        val id = event.component_id.trim()
        val base = if (id.isEmpty()) kind else "$kind:$id"
        val key = if (sim >= 0) "$base@$sim" else base
        val valid = key.length <= HealthRegistry.MAX_COMPONENT_ID && key.none { it.isWhitespace() || it.isISOControl() }
        return key.takeIf { valid }
    }

    /**
     * The registry health of [event]. A state that is not known reads [SourceState.UNKNOWN],
     * never live. [wallMs] is the event time, kept only when it is set.
     */
    fun toHealth(event: HealthEvent, wallMs: Long): PipelineHealth {
        val state = sourceState(event.state)
        val reason = if (state == SourceState.LIVE) null else reasonKey(event.detail_code)
        return PipelineHealth(state = state, reasonKey = reason, lastDataMs = wallMs.takeIf { it > 0L })
    }

    /** The source state of an event state. */
    fun sourceState(state: HealthEvent.State): SourceState = when (state) {
        HealthEvent.State.STATE_OK -> SourceState.LIVE
        HealthEvent.State.STATE_DEGRADED -> SourceState.DEGRADED
        HealthEvent.State.STATE_DOWN,
        HealthEvent.State.STATE_SILENT,
        HealthEvent.State.STATE_LOST,
        HealthEvent.State.STATE_DISABLED,
        -> SourceState.OFF
        HealthEvent.State.STATE_UNSPECIFIED -> SourceState.UNKNOWN
    }

    /**
     * The reason key of a detail code: [REASON_PREFIX] plus the code in lower case, with every
     * character other than a letter, a digit or `_` replaced by `_`. A blank code gives the
     * generic not-live reason.
     */
    fun reasonKey(detail: String): String {
        val code = detail.trim().lowercase().take(MAX_DETAIL)
            .map { if (it in 'a'..'z' || it in '0'..'9' || it == '_') it else '_' }
            .joinToString("")
        return if (code.isEmpty()) PipelineHealthRegistry.REASON_NOT_LIVE else REASON_PREFIX + code
    }

    private const val COMPONENT_PREFIX = "COMPONENT_"
    private const val MAX_DETAIL = 64
}
