package dev.nightjar.mast.ui.map.ui

import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.design.slot.StateSlotEntry
import dev.nightjar.mast.ui.design.slot.StateSlotHost
import dev.nightjar.mast.ui.design.slot.selectStateSlotEntry
import javax.inject.Inject
import kotlin.math.cos
import kotlin.math.pow

/**
 * True when animations may run. When the user turned animations off (animator duration scale 0),
 * screens use the reduced-motion path: no slides, no chart draw-in.
 */
@Composable
fun rememberAnimate(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
        } catch (_: SecurityException) {
            true
        }
    }
}

/** Metres per dp of a 256 dp tile map at [zoom] and [latitude], as web map tiles use. */
fun metresPerDp(zoom: Int, latitude: Double): Double =
    EQUATOR_METRES_PER_DP_AT_ZOOM_0 * cos(Math.toRadians(latitude)).coerceAtLeast(MIN_COS) / 2.0.pow(zoom)

private const val EQUATOR_METRES_PER_DP_AT_ZOOM_0 = 156_543.033_92
private const val MIN_COS = 0.01

/** The state slot providers that feature modules add. The set may be empty. */
@HiltViewModel
class MapSlotsViewModel @Inject constructor(providers: Set<@JvmSuppressWildcards StateSlotProvider>) : ViewModel() {
    /** The providers, highest first. */
    val providers: List<StateSlotProvider> = providers.sortedWith(StateSlotProvider.HIGHEST_FIRST)
}

/** Declares the state slot provider set, so it is empty when no feature adds one. */
@Module
@InstallIn(SingletonComponent::class)
abstract class MapSlotsModule {
    @Multibinds
    abstract fun slotProviders(): Set<StateSlotProvider>
}

/**
 * Shows the one visible provider of [key], or [fallback] when no provider wants the slot. While the
 * visibility of a provider is not known yet, nothing shows, so a lower view never flashes.
 */
@Composable
fun SlotOrFallback(
    key: StateSlotKey,
    providers: List<StateSlotProvider>,
    modifier: Modifier = Modifier,
    fallback: @Composable () -> Unit,
) {
    val entries = providers.filter { it.slot == key }.map { provider ->
        val visible by provider.visible.collectAsStateWithLifecycle(initialValue = null)
        StateSlotEntry(
            id = provider.id,
            slot = key.id,
            priority = provider.priority,
            visible = visible,
            content = { provider.Content() },
        )
    }
    val ownsSlot = entries.isNotEmpty() && (
        selectStateSlotEntry(key.id, entries) != null || entries.any { it.visible == null }
        )
    if (ownsSlot) StateSlotHost(slot = key.id, entries = entries, modifier = modifier) else fallback()
}
