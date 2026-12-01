package dev.nightjar.mast.ui.protect.state.lsposed

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.util.Optional
import javax.inject.Inject

/**
 * The LSPosed plug-in state from the hook channel, when a module binds it. It emits null when no
 * channel is bound or the channel fails. The channel is a state flow, so a change reaches the screen
 * as soon as the hook reports it.
 */
class HookStatusReader internal constructor(channel: HookPolicyChannel?) {
    @Inject
    internal constructor(channel: Optional<HookPolicyChannel>) : this(channel.orElse(null))

    /** The hook state, or null when it is not known. */
    val state: Flow<HookState?> = channel?.state
        ?.map<HookState, HookState?> { it }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(null)
        }
        ?: flowOf(null)
}

/** True when a feature that needs [level] cannot work because the LSPosed plug-in is not active. */
fun needsLsposed(level: InstallLevel, hook: HookState?): Boolean = level == InstallLevel.L3 && hook != HookState.ACTIVE

/**
 * Marks the shield rows whose descriptor needs the LSPosed plug-in (install level 3) while the
 * plug-in is not active. Such a row is inactive with "Needs LSPosed" and its switch is off. A
 * loading or degraded plug-in, or an unknown state, counts as not active.
 */
fun applyLsposed(items: List<ShieldItem>, descriptors: List<FeatureDescriptor>, hook: HookState?): List<ShieldItem> {
    val needs = descriptors.filter { needsLsposed(it.minInstallLevel, hook) }.map { it.id }.toSet()
    if (needs.isEmpty()) return items
    return items.map { item ->
        if (item.featureId in needs) item.copy(availability = ShieldAvailability.NEEDS_LSPOSED, on = false) else item
    }
}

/** Declares the optional hook channel. The LSPosed module binds it when it is present. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class LsposedSourcesModule {
    @BindsOptionalOf
    abstract fun hookPolicyChannel(): HookPolicyChannel
}
