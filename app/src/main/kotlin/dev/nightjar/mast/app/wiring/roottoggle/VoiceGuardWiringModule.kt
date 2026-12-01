package dev.nightjar.mast.app.wiring.roottoggle

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.enforcement.actions.block_2g.LegacyVoiceMemory
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuard
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuardReason
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidFeatures
import dev.nightjar.mast.enforcement.actions.network_hint_policy.NetworkHintPolicyAction
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlocks
import dev.nightjar.mast.enforcement.mechanisms.nettype.VoiceCheck
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHold
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHolds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the voice guard of the block 2G action to the app: the IMS registration events of the bus
 * end its wait, and the Protect sheet of 2G shows why 2G stays on for a SIM.
 */
@Module
@InstallIn(SingletonComponent::class)
object VoiceGuardWiringModule {
    @Provides
    @IntoSet
    fun voiceGuardEventsStart(
        guard: Provider<VoiceGuard>,
        legacy: Provider<LegacyVoiceMemory>,
        bus: EventBus,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "voice_guard_events"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val voiceGuard = guard.get()
            // The first version of the guard kept the old VoLTE value in a file. It goes back once.
            scope.launch { legacy.get().migrate() }
            scope.launch {
                bus.events(EventFilter(types = setOf(EventType.IMS_STATUS))).collect { event ->
                    event.ims_status?.let { voiceGuard.onImsEvent(event.sim, it.registered) }
                }
            }
        }
    }

    @Provides
    @Singleton
    fun shieldVoiceHolds(guard: VoiceGuard): ShieldVoiceHolds = ShieldVoiceHolds { featureId, simIndex ->
        holdsOf(guard.reasons, featureId, simIndex)
    }

    /**
     * The voice check of the network-type controller: every feature that blocks more 2G through the
     * controller (block 2G, cell avoid, the network hint policy) asks the same guard.
     */
    @Provides
    @Singleton
    fun voiceCheck(guard: VoiceGuard): VoiceCheck = object : VoiceCheck {
        override suspend fun check(slot: Int) = guard.check(slot)

        // Cell avoid or the network hint policy allowed 2G again: VoLTE goes back to the old value.
        // While the guard waits for IMS, it has just turned VoLTE on for a 2G block that is coming:
        // putting it back now would turn VoLTE on and off again.
        override suspend fun twoGAllowed(slot: Int) {
            if (!guard.isPending(slot)) guard.restore(slot)
        }
    }

    /** The features whose 2G block the voice guard can hold back, so their sheets show its reason. */
    internal val VOICE_HELD_FEATURES: Set<String> = setOf(
        NetworkTypeBlocks.BLOCK_2G_ID,
        CellAvoidFeatures.AVOID_SUSPECT_CELL_ID,
        NetworkHintPolicyAction.ID,
    )

    internal fun holdsOf(
        reasons: StateFlow<Map<Int, VoiceGuardReason>>,
        featureId: String,
        simIndex: Int?,
    ): Flow<ShieldVoiceHold?> = reasons
        .map { map ->
            if (featureId !in VOICE_HELD_FEATURES) {
                null
            } else {
                val reason = if (simIndex != null) map[simIndex] else map.entries.minByOrNull { it.key }?.value
                reason?.let(::holdOf)
            }
        }
        .distinctUntilChanged()

    internal fun holdOf(reason: VoiceGuardReason): ShieldVoiceHold = when (reason) {
        VoiceGuardReason.WAITING_FOR_IMS -> ShieldVoiceHold.WAITING_FOR_IMS
        VoiceGuardReason.IMS_NOT_REGISTERED -> ShieldVoiceHold.IMS_NOT_REGISTERED
        VoiceGuardReason.VOLTE_NOT_READABLE, VoiceGuardReason.VOLTE_NOT_WRITTEN -> ShieldVoiceHold.VOLTE_NOT_AVAILABLE
        VoiceGuardReason.VOLTE_OFF_BY_USER -> ShieldVoiceHold.VOLTE_OFF_BY_USER
        VoiceGuardReason.CALL_ACTIVE -> ShieldVoiceHold.CALL_ACTIVE
    }
}
