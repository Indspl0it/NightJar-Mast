package dev.nightjar.mast.ui.surface.widget

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.surface.tile.SurfaceProtection
import dev.nightjar.mast.ui.surface.tile.SurfaceSubtitle
import dev.nightjar.mast.ui.surface.tile.TileIcon
import dev.nightjar.mast.ui.surface.tile.TileModel
import dev.nightjar.mast.ui.surface.tile.TileWord
import nightjar.contract.v1.NetType

/** The network type of a SIM row, as the widget names it. */
internal enum class WidgetNet {
    FIVE_G,
    FOUR_G,
    THREE_G,
    TWO_G,
    SATELLITE,
    WIFI_CALLING,
    NO_SERVICE,
    NOT_KNOWN,
}

/**
 * The monitoring chip of the widget. The words are Live, Limited, Not watching, Starting. A fault
 * or a blind modem both read "Limited". Not known is neutral and never a fault.
 */
internal enum class WidgetHealth {
    LIVE,
    /** A NightJar part that must run reports a fault. */
    LIMITED,
    BLIND,
    STARTING,
    OFF,
    NOT_KNOWN,
}

/**
 * One SIM row of the widget.
 *
 * @property slot the SIM slot index, 0 or more. The row shows "SIM <slot + 1>" and opens the radio
 *   screen of this slot.
 * @property band the band of the SIM, for example "n78", or null when not known. Blank is null.
 */
internal data class WidgetSim(
    val slot: Int,
    val net: WidgetNet,
    val icon: TileIcon,
    val word: TileWord,
    val band: String? = null,
)

/**
 * What the widget shows. It never holds an identifier or a cell ID: only the verdict, the health
 * and, for each SIM, its slot, its network type and its verdict shape.
 *
 * @property icon the verdict shape. It has the same rules as the tile icon.
 * @property word the verdict word.
 * @property level the protection level shown in the footer, or null when not known.
 * @property checkedMinute when the verdict was last worked out, in whole minutes since the epoch, or
 *   null when not known. A change inside one minute does not change the model, so it does not
 *   redraw the widget.
 */
internal data class WidgetModel(
    val icon: TileIcon,
    val word: TileWord,
    val health: WidgetHealth,
    val sims: List<WidgetSim>,
    val level: Level? = null,
    val checkedMinute: Long? = null,
) {
    /** The part of the model that a verdict change touches. A change here updates the widget at once. */
    val verdictKey: Pair<TileIcon, TileWord>
        get() = icon to word

    companion object {
        private const val MILLIS_PER_MINUTE: Long = 60_000L

        /** The model when the app gives no state. It never reads as safe. */
        val UNKNOWN: WidgetModel = WidgetModel(TileIcon.UNKNOWN, TileWord.NOT_KNOWN, WidgetHealth.NOT_KNOWN, emptyList())

        /** The model of [state], or [UNKNOWN] when [state] is null. */
        fun from(state: SurfaceProtection?): WidgetModel {
            if (state == null) return UNKNOWN
            val tile = TileModel.from(state)
            return WidgetModel(
                icon = tile.icon,
                word = tile.word,
                health = healthOf(state),
                level = if (state.subtitle == SurfaceSubtitle.LOCKDOWN_ON) Level.LOCKDOWN else state.level,
                checkedMinute = state.checkedAtMillis?.let { Math.floorDiv(it, MILLIS_PER_MINUTE) },
                sims = state.simsInOrder.map { sim ->
                    val (icon, word) = simShape(sim.verdict, tile.icon)
                    WidgetSim(
                        slot = sim.sim.index,
                        net = netOf(sim.netType),
                        icon = icon,
                        word = word,
                        band = sim.band?.trim()?.takeIf { it.isNotEmpty() },
                    )
                },
            )
        }

        /**
         * The shape and word of a SIM row. A SIM with no open incident shows a circle only when
         * the whole verdict is a live "Secure". Otherwise the row shows the open ring.
         */
        internal fun simShape(verdict: Verdict?, overall: TileIcon): Pair<TileIcon, TileWord> = when (verdict) {
            Verdict.LIKELY_ATTACK -> TileIcon.BURST to TileWord.LIKELY_ATTACK
            Verdict.WORTH_A_LOOK -> TileIcon.TRIANGLE to TileWord.WORTH_A_LOOK
            Verdict.INFO -> TileIcon.TRIANGLE to TileWord.INFO
            null -> if (overall == TileIcon.CIRCLE) {
                TileIcon.CIRCLE to TileWord.ALL_CLEAR
            } else {
                TileIcon.UNKNOWN to TileWord.NOT_KNOWN
            }
        }

        internal fun netOf(type: NetType?): WidgetNet = when (type) {
            NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA -> WidgetNet.FIVE_G
            NetType.NET_TYPE_LTE -> WidgetNet.FOUR_G
            NetType.NET_TYPE_UMTS -> WidgetNet.THREE_G
            NetType.NET_TYPE_GSM -> WidgetNet.TWO_G
            NetType.NET_TYPE_NTN_NB_IOT, NetType.NET_TYPE_NTN_NR -> WidgetNet.SATELLITE
            NetType.NET_TYPE_IWLAN -> WidgetNet.WIFI_CALLING
            NetType.NET_TYPE_NONE -> WidgetNet.NO_SERVICE
            NetType.NET_TYPE_UNSPECIFIED, null -> WidgetNet.NOT_KNOWN
        }

        private fun healthOf(state: SurfaceProtection): WidgetHealth = when {
            state.monitoring == false -> WidgetHealth.OFF
            state.monitoring == null -> WidgetHealth.NOT_KNOWN
            else -> when (state.health) {
                MonitoringState.LIVE -> WidgetHealth.LIVE
                MonitoringState.DEGRADED -> WidgetHealth.LIMITED
                MonitoringState.BLIND -> WidgetHealth.BLIND
                MonitoringState.STARTING -> WidgetHealth.STARTING
                null -> WidgetHealth.NOT_KNOWN
            }
        }
    }
}
