package dev.nightjar.mast.app.wiring.nettype

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.IntoSet
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.enforcement.actions.network_hint_policy.NetworkHintPolicyAction
import dev.nightjar.mast.enforcement.actions.network_hint_policy.NetworkHints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Provider

/**
 * Wires the network hint policy: its encoding, and one start task that feeds the hints from the
 * bus (disallowed network type hints and the registered network of each SIM) and asks the
 * reconciler for a run when they change.
 */
@Module
@InstallIn(SingletonComponent::class)
object NetworkHintWiringModule {
    @Provides
    @IntoMap
    @StringKey(NetworkHintPolicyAction.ID)
    fun networkHintEncoding(): MechanismEncoding = MechanismEncoding { NetworkHintPolicyAction.encode(it) }

    @Provides
    @IntoSet
    fun networkHintFeed(
        bus: EventBus,
        hints: Provider<NetworkHints>,
        reconciler: Provider<ReconcilerApi>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "network_hints"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            scope.launch {
                val feed = hints.get()
                feed.load()
                val filter = EventFilter(types = setOf(EventType.CELL_OBSERVED, EventType.DISALLOWED_NET_TYPE_HINT))
                bus.events(filter).collect { event ->
                    try {
                        if (feed.onEvent(event)) reconciler.get().requestRun(ReconcileReason.TRIGGER)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        NjLog.w(TAG, "A network hint event was not taken in.", e)
                    }
                }
            }
        }
    }

    private const val TAG: String = "NjNetworkHints"
}
