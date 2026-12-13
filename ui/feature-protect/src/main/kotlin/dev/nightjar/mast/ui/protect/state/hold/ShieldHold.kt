package dev.nightjar.mast.ui.protect.state.hold

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import java.util.Optional
import javax.inject.Inject

/**
 * Why a shield that the user turned on is not applied now. The change waits, nothing was
 * written, and it runs by itself when the cause clears. The screen says so calmly.
 */
enum class ShieldHold {
    /** The LSPosed hook that the shield needs is not linked to the app yet. */
    WAITING_FOR_HOOK,

    /** A part that the change needs is not ready on this phone yet. */
    NOT_READY,

    /** The phone keeps changing the setting back, so NightJar stopped setting it. */
    PAUSED_BY_GUARD,

    /** This phone has no path for the change. */
    UNSUPPORTED,

    /**
     * The change takes effect at a modem start, and the modem put its own value back at its start. NightJar
     * does not write it again; a tap on the shield tries once more.
     */
    MODEM_RESTORES,
}

/**
 * The source of the holds. The app binds it to the reconciler, which remembers each refused change
 * until an event can clear its cause. The flow emits a new map at each change, so the screen needs
 * no timer.
 */
interface ShieldHoldSource {
    /** The holds by feature ID. A feature that is not in the map is not held. */
    val holds: Flow<Map<String, ShieldHold>>
}

/** The holds, or an empty map when no source is bound or the source fails. */
class ShieldHoldReader internal constructor(source: ShieldHoldSource?) {
    @Inject
    internal constructor(source: Optional<ShieldHoldSource>) : this(source.orElse(null))

    val holds: Flow<Map<String, ShieldHold>> = source?.holds
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(emptyMap())
        }
        ?: flowOf(emptyMap())
}

/** Marks the available rows that [holds] names. A row that cannot work at all keeps its own reason. */
fun applyHolds(items: List<ShieldItem>, holds: Map<String, ShieldHold>): List<ShieldItem> {
    if (holds.isEmpty()) return items
    return items.map { item ->
        val hold = holds[item.featureId]
        if (hold != null && item.availability == ShieldAvailability.AVAILABLE) item.copy(hold = hold) else item
    }
}

/** Declares the optional hold source. The app binds it. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ShieldHoldSourcesModule {
    @BindsOptionalOf
    abstract fun shieldHoldSource(): ShieldHoldSource
}
