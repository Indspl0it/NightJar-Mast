package dev.nightjar.mast.app.wiring.lockdown

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.IntoSet
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.alarm.AndroidDeadlineAlarm
import dev.nightjar.mast.app.wiring.alarm.DeadlineAlarmHandler
import dev.nightjar.mast.app.wiring.policy5.SimBindingCoordinator
import dev.nightjar.mast.app.wiring.policy5.SimLaneRunner
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.PresetSource
import dev.nightjar.mast.policy.lockdown.here.HereEndCondition
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownPolicyPort
import dev.nightjar.mast.policy.lockdown.session.LockdownRunner
import dev.nightjar.mast.policy.lockdown.session.LockdownSessionManager
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.schedule.SimRoster
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import kotlinx.coroutines.CoroutineScope
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires the manual Lockdown: the session manager, its policy port and its runner, and the app's
 * [LockdownController] for the Lockdown sheet, the tile, the notification and incident actions.
 *
 * - The runner is the SIM lane runner, so a Lockdown run and a scheduler pass of one SIM never
 *   overlap, and a slot that is not settled gets no plan.
 * - The SIMs of the session are the bound SIM slots, plus each slot that has a session now. So a
 *   session of a card that left its slot is read again (and so leaves the list), and "Restore
 *   everything" also reaches it.
 * - Each write is held under the SIM binding lock ([SerializedLockdownController]).
 * - At app start a task reads the stored sessions at each change of the bound cards and ends each
 *   "1 hour" session at its end time.
 */
@Module
@InstallIn(SingletonComponent::class)
object LockdownWiringModule {
    /** Stands in while no feature catalogue is bound: the preview then drops every item. */
    private val NO_DESCRIPTORS = object : FeatureDescriptorSource {
        override suspend fun descriptors(): List<FeatureDescriptor> = emptyList()
    }

    @Provides
    @Singleton
    fun lockdownPolicyPort(
        presets: PresetSource,
        inputs: PolicyMergeInputsSource,
        here: Provider<HereEndCondition>,
    ): LockdownPolicyPort = AppLockdownPolicyPort(presets, inputs) { here.get().placeKey() }

    @Provides
    @Singleton
    fun lockdownRunner(lanes: SimLaneRunner): LockdownRunner = lanes

    @Provides
    @Singleton
    fun lockdownSessionManager(
        repository: PolicyStateRepository,
        port: LockdownPolicyPort,
        descriptors: Optional<FeatureDescriptorSource>,
        runner: LockdownRunner,
        binder: SimPolicyBinder,
        clock: PolicyClock,
    ): LockdownSessionManager =
        sessionManager(repository, port, descriptors.orElse(NO_DESCRIPTORS), runner, binder, clock)

    @Provides
    @Singleton
    fun serializedLockdownController(
        manager: LockdownSessionManager,
        coordinator: SimBindingCoordinator,
        clock: PolicyClock,
        @ApplicationContext context: Context,
        resume: ResumeSignal,
    ): SerializedLockdownController = SerializedLockdownController(
        manager,
        coordinator.bindingLock,
        clock::wallMs,
        AndroidDeadlineAlarm(context, END_ALARM_TAG),
        resume,
    )

    /** The tag of the Lockdown end alarm. */
    const val END_ALARM_TAG: String = "NjLockdownEnd"

    /**
     * The work of the end alarm. The alarm broadcast starts the process when Android ended it, so
     * a "1 hour" Lockdown ends on time without a running app: wait until the binder has loaded the
     * bound cards, read the stored sessions, and end the due ones.
     */
    @Provides
    @IntoMap
    @StringKey(END_ALARM_TAG)
    fun endAlarmHandler(
        controller: Provider<SerializedLockdownController>,
        coordinator: Provider<SimBindingCoordinator>,
    ): DeadlineAlarmHandler = DeadlineAlarmHandler {
        coordinator.get().awaitFirstBinding()
        controller.get().endDueAtAlarm()
    }

    @Provides
    @Singleton
    fun lockdownController(controller: SerializedLockdownController): LockdownController = controller

    /** Built in [AppStartTask.start]. */
    @Provides
    @IntoSet
    fun lockdownTask(
        controller: Provider<SerializedLockdownController>,
        binder: Provider<SimPolicyBinder>,
        store: Provider<PolicyStateStore>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "policy_lockdown"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            controller.get().start(scope, binder.get().bound, store.get().observe())
        }
    }

    /**
     * The session manager with the roster "bound SIM slots, then each slot with a session". The
     * roster reads the manager's sessions, so it is joined after the manager is made.
     */
    internal fun sessionManager(
        repository: PolicyStateRepository,
        port: LockdownPolicyPort,
        descriptors: FeatureDescriptorSource,
        runner: LockdownRunner,
        binder: SimRoster,
        clock: PolicyClock,
    ): LockdownSessionManager {
        var manager: LockdownSessionManager? = null
        val roster = SimRoster {
            val withSession = manager?.sessions?.value?.keys.orEmpty()
            (binder.sims() + withSession.sortedBy { it.index }).distinct()
        }
        return LockdownSessionManager(repository, port, descriptors, runner, roster, clock).also { manager = it }
    }
}
