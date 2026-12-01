package dev.nightjar.mast.backend.samsung

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import nightjar.contract.v1.NormalizedEvent

/**
 * The Samsung Shannon backend stub, a marked extension slot. It is in the dependency graph on every phone and does
 * nothing: it advertises no capability, its probe reports nothing, and its event stream completes
 * at once with no event. [ShannonContract] says what a real implementation needs.
 *
 * The health stays [ProviderHealth.State.STOPPED] with no reason, also after [start], so that the
 * stub never makes the pipeline health look degraded.
 */
public class SamsungStubProvider : ObservationProvider {
    private val mutableHealth = MutableStateFlow(ProviderHealth.STOPPED)

    override val backendId: String = BackendIds.SAMSUNG

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = PLUGIN_VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    override val health: StateFlow<ProviderHealth> = mutableHealth.asStateFlow()

    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> = emptyMap()

    override suspend fun start(config: ObservationConfig) {
        // Not implemented: nothing to open and no log setting to change.
    }

    override suspend fun stop() {
        // Not implemented: start changed nothing, so there is nothing to restore.
    }

    override fun events(): Flow<NormalizedEvent> = emptyFlow()

    public companion object {
        /** The plug-in ID. */
        public const val PLUGIN_ID: String = "backend.samsung.stub"

        /** The plug-in version. */
        public const val PLUGIN_VERSION: Int = 1
    }
}
