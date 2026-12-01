package dev.nightjar.mast.app.wiring.ruleoverrides

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.ui.protect.rules.overrides.RuleOverridesPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import javax.inject.Singleton

/**
 * The overrides for the whole phone, read from the shield override store that the policy merge
 * reads. The store is loaded first, so the screen never shows an empty list while the file loads.
 */
class StoreRuleOverridesPort(private val store: ShieldOverrideStore) : RuleOverridesPort {
    override val overrides: Flow<Map<String, String>> = flow {
        store.load()
        emitAll(
            store.overrides
                .map { all -> all[SimSlot.DEVICE].orEmpty().mapValues { (_, value) -> value.wire } }
                .distinctUntilChanged(),
        )
    }
}

/** Binds the rules screens to the shield override store. */
@Module
@InstallIn(SingletonComponent::class)
object RuleOverridesWiringModule {
    @Provides
    @Singleton
    fun ruleOverridesPort(store: ShieldOverrideStore): RuleOverridesPort = StoreRuleOverridesPort(store)
}
