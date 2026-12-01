package dev.nightjar.mast.enforcement.actions.cell_avoid

import kotlinx.serialization.Serializable

/**
 * One avoidance that the action holds now.
 *
 * @property target The setting: `<feature ID>@<SIM slot>`.
 * @property trigger The ID of the incident reaction that started it.
 * @property cellKey The canonical key of the avoided cell.
 * @property txn The journal transaction that applied it, in its text form.
 * @property bits For an avoidance through the network-type controller: the blocked bits.
 * @property bar For an avoidance through the cell bar: the barred cell.
 * @property restartCount The [ModemRestartCount] when the bar was set. The bar is not in force
 *   after a later modem restart.
 */
@Serializable
data class Avoidance(
    val target: String,
    val trigger: String,
    val cellKey: String,
    val txn: String,
    val bits: Long? = null,
    val bar: StoredBarCell? = null,
    val restartCount: Long = 0L,
)

/** A [BarCell] in the memory file. */
@Serializable
data class StoredBarCell(val netType: String, val arfcn: Int, val pci: Int) {
    /** The cell, or null when the stored values are not valid. */
    fun toCell(): BarCell? = runCatching { BarCell(netType, arfcn, pci) }.getOrNull()

    companion object {
        fun of(cell: BarCell): StoredBarCell = StoredBarCell(cell.netType, cell.arfcn, cell.pci)
    }
}

/**
 * What the cell avoidance remembers: the avoidance of each setting.
 *
 * @property active The avoidance of each setting, oldest first, at most [MAX_ENTRIES].
 */
@Serializable
data class CellAvoidMemory(val active: List<Avoidance> = emptyList()) {
    /** The avoidance of [target], or null. */
    fun of(target: String): Avoidance? = active.lastOrNull { it.target == target }

    /** This memory with [avoidance] as the avoidance of its setting. */
    fun with(avoidance: Avoidance): CellAvoidMemory =
        CellAvoidMemory((active.filter { it.target != avoidance.target } + avoidance).takeLast(MAX_ENTRIES))

    /** This memory without an avoidance of [target]. */
    fun without(target: String): CellAvoidMemory = CellAvoidMemory(active.filter { it.target != target })

    companion object {
        /** The most settings that the memory keeps. A phone has a few. */
        const val MAX_ENTRIES: Int = 16
    }
}
