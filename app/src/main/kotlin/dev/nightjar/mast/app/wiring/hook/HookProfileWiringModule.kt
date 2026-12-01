package dev.nightjar.mast.app.wiring.hook

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Provider

/** The start task that gives the hooks the parameters of the device profile ([HookProfileFeeder]). */
@Module
@InstallIn(SingletonComponent::class)
object HookProfileWiringModule {
    @Provides
    @IntoSet
    fun hookProfileFeederTask(
        link: Provider<HookHubLink>,
        profile: Provider<MatchedDeviceProfile>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "hook_profile_feeder"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val hub = link.get()
            val matched = profile.get()
            var txn = 0L
            val feeder = HookProfileFeeder(
                params = { HookProfileParams.of(matched.profile) },
                current = hub::hookParamsOf,
                push = { hookId, params ->
                    txn += 1
                    hub.setHookParams(hookId, params, TxnId(txn))
                },
            )
            scope.launch { feeder.step() }
        }
    }
}
