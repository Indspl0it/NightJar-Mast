package dev.nightjar.mast.recorder.budget

import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import javax.inject.Inject

/**
 * Tells Health when the pinned data is above 200 MB ([RecorderBudget.PINNED_WARNING_BYTES]).
 *
 * Pinned data (saved incidents and their windows) is never trimmed automatically, so only the user
 * can free it. The component reports [COMPONENT] to the health registry: degraded with
 * [REASON_OVER_LIMIT] above the limit, live at or below it. Until the first size is known it
 * reports nothing, and a size that cannot be read keeps the last report.
 */
class PinnedDataHealth @Inject constructor(
    private val budget: RecorderBudget,
    private val health: HealthRegistry,
) : RecorderComponent {
    override val name: String = "recorder_pinned_health"

    override suspend fun run() {
        budget.state
            .mapNotNull { state -> state.pinnedBytes?.let { state.pinnedOverLimit } }
            .distinctUntilChanged()
            .collect { overLimit -> health.report(COMPONENT, healthOf(overLimit)) }
    }

    companion object {
        /** The health component of the pinned data. The Health screen reads it by this ID. */
        const val COMPONENT: String = "recorder_pinned_data"

        /** The reason key while the pinned data is above the limit. */
        const val REASON_OVER_LIMIT: String = "recorder_pinned_data_over_limit"

        /** The health for [overLimit]. */
        fun healthOf(overLimit: Boolean): PipelineHealth = if (overLimit) {
            PipelineHealth(SourceState.DEGRADED, REASON_OVER_LIMIT)
        } else {
            PipelineHealth(SourceState.LIVE)
        }
    }
}
