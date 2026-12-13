package dev.nightjar.mast.app.wiring.policyengine

import dev.nightjar.mast.app.wiring.enforcement.PolicyEnforcementPause
import dev.nightjar.mast.policy.reconcile.diff.UserChangeLedger
import dagger.Module
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.policy.PolicySimSlots
import dev.nightjar.mast.app.wiring.policy3.DesiredStateRefresher
import dev.nightjar.mast.app.wiring.policy3.RefreshResult
import dev.nightjar.mast.app.wiring.policy5.SimBindingCoordinator
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.diff.UserPassOutcomes
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.shields.OverrideResult
import dev.nightjar.mast.policy.shields.ShieldService
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/**
 * Binds the production [PolicyEngineApi] for the screens: the level control (Protect and the
 * onboarding level step), the shield switches, the Lockdown sheet and the Status Lockdown chip.
 *
 * The level goes into the policy state repository, the overrides into the shield service and the
 * Lockdown into the Lockdown controller. The SIM binding coordinator, the refresher, the shield
 * service and the Lockdown controller are looked up at the first write, so the engine can be made
 * before the app start tasks run.
 */
@Module
@InstallIn(SingletonComponent::class)
object PolicyEngineApiWiringModule {

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun policyEngineApi(
        @PolicySimSlots slots: List<SimSlot>,
        store: PolicyStateStore,
        repository: PolicyStateRepository,
        refresher: Provider<DesiredStateRefresher>,
        shields: Provider<ShieldService>,
        lockdowns: Provider<LockdownController>,
        coordinator: Provider<SimBindingCoordinator>,
        @AppStartScope scope: CoroutineScope,
        userChanges: UserChangeLedger,
        pause: Provider<PolicyEnforcementPause>,
        invoker: Provider<RootBinderInvoker>,
        outcomes: UserPassOutcomes,
        bus: EventBus,
    ): PolicyEngineApi = AppPolicyEngine(
        slots = slots.sortedBy { it.index },
        states = store.observe(),
        readDesired = { store.desired() },
        // The merge after the level change publishes the desired-state event, not the level write.
        writeLevel = { sim, level -> repository.setLevel(sim, level, announce = false) },
        refresh = {
            when (val result = refresher.get().refresh()) {
                is RefreshResult.Done -> result.changed.toSet()
                RefreshResult.NoPresets -> emptySet()
            }
        },
        announce = { sim -> repository.announce(sim) },
        writeOverride = { sim, featureId, value -> writeOverride(shields.get(), sim, featureId, value) },
        lockdowns = { lockdowns.get() },
        bindingLock = { coordinator.get().bindingLock },
        scope = scope,
        userChanges = userChanges,
        onUserChange = {
            pause.get().endPauseForUserChange()
            // The tap is the event: a failed helper start gets one new try with the next call.
            invoker.get().startPossible()
        },
        outcomes = outcomes,
        // Each commit of desired entries publishes this event, also when the policy state row stays the same.
        desiredChanges = bus.events(DESIRED_FILTER)
            .filter { it.generic_event?.type == PolicyStateRepository.EVENT_TYPE }
            .map { },
    )

    private val DESIRED_FILTER = EventFilter(types = setOf(EventType.GENERIC))

    /** Stores the override. Returns null when it is stored, or the reason key when it is refused. */
    internal suspend fun writeOverride(
        shields: ShieldService,
        sim: SimSlot,
        featureId: String,
        value: String?,
    ): String? {
        val parsed = value?.let { requireNotNull(FeatureValue.parse(it)) { "Not a feature value: \"$it\"" } }
        return when (val result = shields.setShield(sim, featureId, parsed)) {
            is OverrideResult.Stored -> null
            is OverrideResult.Refused -> result.reasonKey
        }
    }
}
