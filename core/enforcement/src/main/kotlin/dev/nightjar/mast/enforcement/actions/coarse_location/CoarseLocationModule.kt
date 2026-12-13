package dev.nightjar.mast.enforcement.actions.coarse_location

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.support.ActionFiles
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Adds coarse location mode. The policy engine and the member actions are read through providers
 * when the mode runs, so the action set and the policy engine do not depend on each other at start.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class CoarseLocationModule {
    @BindsOptionalOf
    abstract fun policyEngine(): PolicyEngineApi

    /** The policy check of a member override. Without it the mode tries every member and learns from the result. */
    @BindsOptionalOf
    abstract fun memberOverrideCheck(): MemberOverrideCheck

    companion object {
        @Provides
        @IntoSet
        @Singleton
        fun coarseLocation(
            @ApplicationContext context: Context,
            policy: Provider<Optional<PolicyEngineApi>>,
            actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>,
            checks: Provider<Optional<MemberOverrideCheck>>,
        ): ActionPlugin = CoarseLocationAction(
            policy = { policy.get().orElse(null) },
            members = { actions.get() },
            memory = JsonActionMemoryStore(
                file = ActionFiles.file(context, "coarse-location.json"),
                serializer = CoarseLocationMemory.serializer(),
                empty = CoarseLocationMemory(),
                io = Dispatchers.IO,
                tag = "NjCoarseLocationMemory",
            ),
            check = object : MemberOverrideCheck {
                override suspend fun refusal(sim: SimSlot, featureId: String, value: String): String? =
                    checks.get().orElse(null)?.refusal(sim, featureId, value)

                override suspend fun absent(sim: SimSlot, featureId: String): Boolean =
                    checks.get().orElse(null)?.absent(sim, featureId) == true
            },
        )
    }
}
