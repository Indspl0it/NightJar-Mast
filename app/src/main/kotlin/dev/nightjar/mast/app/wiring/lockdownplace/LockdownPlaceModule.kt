package dev.nightjar.mast.app.wiring.lockdownplace

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.policy.lockdown.here.HereEndCondition
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.triggers.place.AndroidPlaceLocationSource
import dev.nightjar.mast.policy.triggers.place.AndroidPlacePermission
import dev.nightjar.mast.policy.triggers.place.AndroidPlaceProximitySource
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Joins the location to the Lockdown "Here" option through the policy module's end condition:
 * the place key at the start of a Lockdown (the Lockdown policy port reads
 * [HereEndCondition.placeKey]), and the end of the Lockdown when the phone leaves the place
 * ([HereEndCondition.start]). The place key comes from one satellite fix; the exit comes from the
 * system proximity alert, the same source as the place trigger. This is the only exit watcher of
 * "Here" Lockdowns.
 */
@Module
@InstallIn(SingletonComponent::class)
object LockdownPlaceModule {

    /**
     * The controller reaches the end condition only through the port's place key, which reads a
     * [Provider] of this binding. So the graph has no cycle.
     */
    @Provides
    @Singleton
    fun hereEndCondition(
        @ApplicationContext context: Context,
        controller: LockdownController,
        clock: PolicyClock,
    ): HereEndCondition = HereEndCondition(
        location = AndroidPlaceLocationSource(context),
        proximity = AndroidPlaceProximitySource(context),
        permission = AndroidPlacePermission(context),
        controller = controller,
        clock = clock,
    )

    /** Built in [AppStartTask.start]. */
    @Provides
    @IntoSet
    fun lockdownPlaceTask(
        here: Provider<HereEndCondition>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "policy_lockdown_place"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            here.get().start(scope)
        }
    }
}
