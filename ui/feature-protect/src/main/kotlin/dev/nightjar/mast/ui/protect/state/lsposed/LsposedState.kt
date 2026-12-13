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

/**
 * True when a feature that needs [level] cannot work because the LSPosed plug-in is absent: the hook reports
 * [HookState.ABSENT], or no hook state is known. A loading or degraded plug-in does not count as absent.
 */
fun needsLsposed(level: InstallLevel, hook: HookState?): Boolean =
    level == InstallLevel.L3 && (hook == null || hook == HookState.ABSENT)

/**
 * The availability of a feature that needs [level], given the LSPosed plug-in state [hook] and the
 * availability that the protection state [reported]. A feature below install level 3 keeps [reported].
 * An absent or unknown plug-in gives "Needs LSPosed", also over "Absent on this phone". A plug-in that is
 * present but whose hooks have not linked to the app ([HookState.LOADING]) gives "Hook not linked". An active or
 * degraded plug-in keeps [reported].
 */
fun lsposedAvailability(level: InstallLevel, hook: HookState?, reported: ShieldAvailability): ShieldAvailability = when {
    level != InstallLevel.L3 -> reported
    hook == null || hook == HookState.ABSENT -> ShieldAvailability.NEEDS_LSPOSED
    hook == HookState.LOADING -> ShieldAvailability.HOOK_NOT_LINKED
    else -> reported
}

/**
 * Applies [lsposedAvailability] to the shield rows whose descriptor needs the LSPosed plug-in (install
 * level 3). A row whose availability changes is shown with the new availability and its switch off.
 */
fun applyLsposed(items: List<ShieldItem>, descriptors: List<FeatureDescriptor>, hook: HookState?): List<ShieldItem> {
    val levels = descriptors.associate { it.id to it.minInstallLevel }
    return items.map { item ->
        val level = levels[item.featureId] ?: return@map item
        val availability = lsposedAvailability(level, hook, item.availability)
        if (availability == item.availability) item else item.copy(availability = availability, on = false)
    }
}

/** Declares the optional hook channel. The LSPosed module binds it when it is present. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class LsposedSourcesModule {
    @BindsOptionalOf
    abstract fun hookPolicyChannel(): HookPolicyChannel
}
