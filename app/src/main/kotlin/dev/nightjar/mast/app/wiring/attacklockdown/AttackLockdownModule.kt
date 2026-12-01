package dev.nightjar.mast.app.wiring.attacklockdown

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.policy.lockdown.onattack.AttackLockdownSwitch
import dev.nightjar.mast.policy.lockdown.onattack.LockdownOnAttack
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires "Lock down on attack": a Threat starts a 1-hour Lockdown on each SIM whose shield
 * is on (the user's shield override, [AttackLockdownSwitch.fromOverrides]). The Lockdown goes
 * through the app's Lockdown controller. The SIM roster of a device-wide incident is the SIM
 * policy binder. The incident changes of the correlator feed it from app start.
 */
@Module
@InstallIn(SingletonComponent::class)
object AttackLockdownModule {

    @Provides
    @Singleton
    fun lockdownOnAttack(
        controller: LockdownController,
        overrides: ShieldOverrideStore,
        binder: SimPolicyBinder,
    ): LockdownOnAttack = LockdownOnAttack(
        controller = controller,
        switch = AttackLockdownSwitch.fromOverrides(overrides),
        roster = binder,
    )

    /** Built in [AppStartTask.start]. */
    @Provides
    @IntoSet
    fun attackLockdownTask(
        stream: Provider<IncidentStream>,
        attack: Provider<LockdownOnAttack>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "policy_lockdown_on_attack"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val reaction = attack.get()
            AttackLockdownFeed(
                updates = { stream.get().updates() },
                onIncident = reaction::onIncident,
                resume = resume,
            ).start(scope)
        }
    }
}
