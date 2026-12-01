package dev.nightjar.mast.enforcement.mechanisms.selection

import dev.nightjar.mast.enforcement.mechanisms.rootbinder.SelectionSpec
import kotlinx.serialization.Serializable

/** A [SelectionSpec] in the memory file. */
@Serializable
data class StoredSpec(val ran: Int, val bands: List<Int>, val channels: List<Int>) {
    /** The spec, or null when the stored values are not valid. */
    fun toSpec(): SelectionSpec? = runCatching { SelectionSpec(ran, bands.toSet(), channels) }.getOrNull()

    companion object {
        fun of(spec: SelectionSpec): StoredSpec = StoredSpec(spec.ran, spec.bands.sorted(), spec.channels)
    }
}

/**
 * One cell that the session keeps away, as its bands.
 *
 * @property key The identity of the cell: `<network type>:<channel>:<physical cell ID>`.
 * @property ran The access network of the cell.
 * @property bands The bands that hold the channel of the cell.
 */
@Serializable
data class SelectionHold(val key: String, val ran: Int, val bands: List<Int>)

/**
 * The channels that the app changed on one SIM.
 *
 * @property slot The SIM slot.
 * @property base The channels from before the first hold. They go back when the last hold ends.
 * @property applied The channels that the app set last. When the phone has other channels, someone
 *   else changed them, and the app does not overwrite them.
 * @property holds The cells that are kept away now.
 */
@Serializable
data class SelectionSession(
    val slot: Int,
    val base: List<StoredSpec>,
    val applied: List<StoredSpec>,
    val holds: List<SelectionHold>,
)

/** What the band selection remembers: one session for each SIM, at most [MAX_SESSIONS]. */
@Serializable
data class SelectionMemory(val sessions: List<SelectionSession> = emptyList()) {
    fun of(slot: Int): SelectionSession? = sessions.firstOrNull { it.slot == slot }

    fun with(session: SelectionSession): SelectionMemory =
        SelectionMemory((sessions.filter { it.slot != session.slot } + session).takeLast(MAX_SESSIONS))

    fun without(slot: Int): SelectionMemory = SelectionMemory(sessions.filter { it.slot != slot })

    companion object {
        const val MAX_SESSIONS: Int = 4
    }
}

/**
 * The pure rules of the band selection.
 *
 * A hold keeps the bands of one cell away: the list of allowed channels leaves them out. Every
 * other access network, and every other band of the held access network, stays as it was. When the
 * phone had no limit before (an empty list), every band of the network type is listed, minus the
 * held ones, and every other access network is listed with no band limit.
 */
object BandSelection {
    private val RANS: List<Int> =
        listOf(SelectionSpec.GERAN, SelectionSpec.UTRAN, SelectionSpec.EUTRAN, SelectionSpec.NGRAN)

    /** The access network of the cell network type [netType], or null when it has no band hold. */
    fun ranOf(netType: String): Int? = when (netType) {
        "lte" -> SelectionSpec.EUTRAN
        "nr" -> SelectionSpec.NGRAN
        else -> null
    }

    /** The network type of the access network [ran], or null when it has no band table. */
    fun netTypeOf(ran: Int): String? = when (ran) {
        SelectionSpec.EUTRAN -> "lte"
        SelectionSpec.NGRAN -> "nr"
        else -> null
    }

    /** The key of a held cell. */
    fun keyOf(netType: String, arfcn: Int, pci: Int): String = "$netType:$arfcn:$pci"

    /**
     * The channels to set for [holds] on top of [base]. Null when a hold would leave its access
     * network with no band and no channel: that would cut the phone off the network.
     *
     * - An empty [base] means no limit. The list then names every access network, so that the
     *   phone keeps all of them, and the held ones leave out the bands of their holds.
     * - A [base] with specs only names the access networks that were allowed. No other one is added.
     *   A hold on an access network that was not allowed changes nothing.
     */
    fun apply(base: List<SelectionSpec>, holds: List<SelectionHold>): List<SelectionSpec>? {
        val excluded = holds.groupBy { it.ran }.mapValues { (_, list) -> list.flatMapTo(HashSet()) { it.bands } }
        val rans = if (base.isEmpty()) RANS else base.map { it.ran }.distinct()
        val out = ArrayList<SelectionSpec>()
        for (ran in rans) {
            val specs = base.filter { it.ran == ran }.ifEmpty { listOf(SelectionSpec(ran)) }
            val away = excluded[ran].orEmpty()
            if (away.isEmpty()) {
                out += specs
                continue
            }
            val netType = netTypeOf(ran) ?: return null
            for (spec in specs) out += exclude(spec, away, netType) ?: return null
        }
        return out
    }

    private fun exclude(spec: SelectionSpec, away: Set<Int>, netType: String): SelectionSpec? {
        if (spec.channels.isNotEmpty()) {
            val keep = spec.channels.filter { channel -> ChannelBands.bandsOf(netType, channel).none { it in away } }
            val bands = spec.bands - away
            return if (keep.isEmpty() && bands.isEmpty()) null else SelectionSpec(spec.ran, bands, keep)
        }
        val allowed = (spec.bands.ifEmpty { ChannelBands.allBands(netType) }) - away
        return if (allowed.isEmpty()) null else SelectionSpec(spec.ran, allowed)
    }
}
