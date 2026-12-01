package dev.nightjar.mast.ui.surface.tile

import android.content.Context
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/** The icon shape of the Status verdict. */
enum class SurfaceShape {
    /** No open incident of the last 24 hours. */
    CIRCLE,

    /** The worst open incident is "Suspicious" or "Info". */
    TRIANGLE,

    /** The worst open incident is "Threat". */
    BURST,

    /** The incidents are not known yet. Never shown as a circle. */
    UNKNOWN,
}

/** What the tile subtitle says, in order of priority. */
enum class SurfaceSubtitle {
    /** Monitoring is off. */
    MONITORING_OFF,

    /** Lockdown is on. */
    LOCKDOWN_ON,

    /** The level and the verdict, for example "Prevent · Secure". */
    LEVEL_AND_TIER,
}

/**
 * One SIM row of the surface state.
 *
 * @property sim the SIM slot. Never the device-wide slot.
 * @property netType the current network type, or null when not known. Never the unspecified value.
 * @property band the current band of this SIM, for example "n78" or "B3", or null when not known.
 * @property verdict the worst open incident of the last 24 hours on this SIM, or null when there is
 *   none. When [SurfaceProtection.shape] is [SurfaceShape.UNKNOWN], null means not known.
 */
data class SurfaceSim(
    val sim: SimSlot,
    val netType: NetType?,
    val verdict: Verdict?,
    val band: String? = null,
) {
    init {
        require(!sim.isDevice) { "A SIM row belongs to one SIM." }
        require(netType != NetType.NET_TYPE_UNSPECIFIED) { "Use null for a network type that is not known." }
    }
}

/**
 * The protection state that the quick settings tile and the home screen widget show.
 *
 * It is the protection state of the alerts module, in types that a UI module can see. The app
 * shell maps one to the other and gives it through [SurfaceStateHost]. Unknown values stay null.
 *
 * @property shape the icon shape of the Status verdict.
 * @property verdict the worst open incident of the last 24 hours, or null (none, or not known).
 * @property level the protection level, or null when not known.
 * @property tier the data-source tier, or null when not known.
 * @property lockdown true while a lockdown is on.
 * @property monitoring true while monitoring is on, false when off, null when not known.
 * @property health how well the app can see the modem now, or null when not known.
 * @property subtitle what the tile subtitle says.
 * @property sims one row for each SIM, in slot order, each SIM at most once.
 * @property checkedAtMillis when the app last worked the verdict out, in epoch milliseconds, or null
 *   when not known. The widget shows it to the minute.
 */
data class SurfaceProtection(
    val shape: SurfaceShape,
    val verdict: Verdict?,
    val level: Level?,
    val tier: Tier?,
    val lockdown: Boolean,
    val monitoring: Boolean?,
    val health: MonitoringState?,
    val subtitle: SurfaceSubtitle,
    val sims: List<SurfaceSim>,
    val checkedAtMillis: Long? = null,
) {
    init {
        require(sims.map { it.sim }.toSet().size == sims.size) { "Each SIM appears once." }
        require(shape != SurfaceShape.CIRCLE || verdict == null) { "A circle has no verdict: $verdict" }
        require(shape != SurfaceShape.BURST || verdict == Verdict.LIKELY_ATTACK) {
            "A burst needs the threat verdict: $verdict"
        }
        require(shape != SurfaceShape.TRIANGLE || (verdict != null && verdict != Verdict.LIKELY_ATTACK)) {
            "A triangle needs the suspicious or info verdict: $verdict"
        }
    }

    /** The SIM rows in slot order. */
    val simsInOrder: List<SurfaceSim>
        get() = sims.sortedBy { it.sim.index }
}

/**
 * The source of the surface state. The application class of the app implements it.
 *
 * The tile and the widget run in the app process, but the system starts them. They find the state
 * through the application, so the app shell wires them without a registry.
 */
interface SurfaceStateHost {
    /**
     * Emits the current surface state, then a new value after each change. The first value comes
     * without a long delay. The flow never ends while the app process lives.
     */
    fun surfaceProtection(): Flow<SurfaceProtection>

    /**
     * A person can see the surface now: the tile started to listen or the widget updates. The app
     * works the state out again from the clock, so a value that was true hours ago is not shown.
     * It returns at once and does not block the caller.
     */
    fun surfaceSeen() {}
}

/** Tells the app that the tile or the widget is seen now. Nothing happens when the app gives no host. */
internal fun surfaceSeen(context: Context) {
    (context.applicationContext as? SurfaceStateHost)?.surfaceSeen()
}

/** The surface state of the app with [context], or null when the app gives none. */
internal fun surfaceStates(context: Context): Flow<SurfaceProtection>? =
    (context.applicationContext as? SurfaceStateHost)?.surfaceProtection()
