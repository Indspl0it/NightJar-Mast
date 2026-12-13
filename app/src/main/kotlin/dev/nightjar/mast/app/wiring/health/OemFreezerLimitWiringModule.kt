package dev.nightjar.mast.app.wiring.health

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.hook.HookProfileParams
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.ui.health.vm.OemFreezerLimitSource
import dev.nightjar.mast.ui.health.vm.OemFreezerPauseSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import nightjar.contract.v1.PipelineHealth
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Tells the Health screen whether an OEM app freezer can pause monitoring with the screen off.
 *
 * The device profile says that the phone has such a freezer: it names a hook that keeps NightJar out of it, as an item
 * of the `oem.hooks` group with the parameter [FREEZER_PARAM]. The limit holds while none of those hooks reports itself
 * installed (no LSPosed, a hook that is not linked, a hook whose target is absent on this firmware, or a hook that the
 * kill switch turned off). A profile without such an item, or no matched profile, gives no limit. Shared code reads only
 * the profile data and the hook health: it names no OEM, model or hook.
 */
@Module
@InstallIn(SingletonComponent::class)
object OemFreezerLimitWiringModule {
    /** The parameter of an `oem.hooks` item that marks a hook against the OEM app freezer of the phone. */
    const val FREEZER_PARAM: String = "freezer"

    @Provides
    @Singleton
    fun oemFreezerLimitSource(
        matched: MatchedDeviceProfile,
        hooks: Optional<HookPolicyChannel>,
        @IoDispatcher io: CoroutineDispatcher,
    ): OemFreezerLimitSource = OemFreezerLimitSource {
        // The profile loads from the signed assets at the first use, so it reads off the main thread.
        val freezerHooks = flow { emit(freezerHooksOf(HookProfileParams.of(matched.profile))) }.flowOn(io)
        val statuses = hooks.map<Flow<Map<String, PipelineHealth>>> { it.hookStatuses }.orElse(flowOf(emptyMap()))
        freezerLimit(freezerHooks, statuses)
    }

    /**
     * Counts the pauses by the OEM app freezer since app start: the bridge sessions that ended because the app read
     * nothing. The bridge client is read when the screen first collects.
     */
    @Provides
    @Singleton
    fun oemFreezerPauseSource(client: Provider<BridgeClient>): OemFreezerPauseSource = OemFreezerPauseSource {
        flow { emitAll(client.get().stats.map { it.clientStalls }.distinctUntilChanged()) }
    }

    /** The hooks of [params] (hook id to parameter name to value) that keep NightJar out of an OEM app freezer. */
    internal fun freezerHooksOf(params: Map<String, Map<String, String>>): Set<String> =
        params.filterValues { FREEZER_PARAM in it }.keys.toSortedSet()

    /**
     * True while the phone has an OEM app freezer ([freezerHooks] is not empty) and none of its hooks reports OK in
     * [statuses]. It emits at each change of the hook health, and never on a timer.
     */
    internal fun freezerLimit(
        freezerHooks: Flow<Set<String>>,
        statuses: Flow<Map<String, PipelineHealth>>,
    ): Flow<Boolean> = combine(freezerHooks, statuses) { ids, health ->
        ids.isNotEmpty() && ids.none { health[it]?.state == PipelineHealth.State.STATE_OK }
    }.distinctUntilChanged().onEach { limit -> NjLog.i(TAG, "The OEM app freezer can pause monitoring: $limit.") }

    private const val TAG = "NightJarHealth"
}
