package dev.nightjar.mast.ui.protect.rules.modem

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** What a provider's visible flow reported. */
enum class SlotVisibility { NOT_YET, SHOWN, HIDDEN, FAILED }

/**
 * Picks the provider to show in one slot: providers in host order (highest priority first, then
 * ID), the first that applies. A provider applies when its flow emitted true. A provider with no
 * value yet, or with a failed flow, does not apply. A repeated ID in the slot is ignored after its first provider, so a wrong contribution never crashes the screen.
 */
fun pickSlotProvider(
    slot: StateSlotKey,
    providers: List<StateSlotProvider>,
    visibility: (StateSlotProvider) -> SlotVisibility,
): StateSlotProvider? = slotProviders(slot, providers).firstOrNull { provider ->
    when (visibility(provider)) {
        SlotVisibility.SHOWN -> true
        SlotVisibility.HIDDEN, SlotVisibility.NOT_YET, SlotVisibility.FAILED -> false
    }
}

/** The providers of [slot] in host order, one per ID. */
fun slotProviders(slot: StateSlotKey, providers: List<StateSlotProvider>): List<StateSlotProvider> = providers
    .filter { it.slot == slot }
    .sortedWith(StateSlotProvider.HIGHEST_FIRST)
    .distinctBy { it.id }

/** Shows the winning provider of [slot], or nothing. */
@Composable
fun ProviderSlotHost(slot: StateSlotKey, providers: List<StateSlotProvider>, modifier: Modifier = Modifier) {
    val inSlot = remember(slot, providers) { slotProviders(slot, providers) }
    if (inSlot.isEmpty()) return
    val states = inSlot.associateWith { provider -> key(provider.id) { rememberVisibility(provider) } }
    val chosen = pickSlotProvider(slot, inSlot) { states[it] ?: SlotVisibility.NOT_YET } ?: return
    Box(modifier = modifier) {
        key(chosen.id) { chosen.Content() }
    }
}

@Composable
private fun rememberVisibility(provider: StateSlotProvider): SlotVisibility {
    val flow = remember(provider) {
        provider.visible
            .map { if (it) SlotVisibility.SHOWN else SlotVisibility.HIDDEN }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(SlotVisibility.FAILED)
            }
    }
    val state by flow.collectAsStateWithLifecycle(initialValue = SlotVisibility.NOT_YET)
    return state
}

/** Gives screens of this module the state slot providers that features contribute. */
@HiltViewModel
class SlotProvidersViewModel @Inject constructor(
    providers: Set<@JvmSuppressWildcards StateSlotProvider>,
) : ViewModel() {
    /** The providers, in a stable order. */
    val providers: List<StateSlotProvider> = providers.sortedWith(StateSlotProvider.HIGHEST_FIRST)
}

/** Declares the provider set, so that hosts work while no feature contributes. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ProtectSlotProvidersModule {
    @Multibinds
    abstract fun providers(): Set<StateSlotProvider>
}
