package dev.nightjar.mast.enforcement.actions.block_2g

/**
 * The VoLTE switch of each SIM for the voice guard tests, with the old values of the open changes
 * (the journal of the real switch). A SIM that is not in [volte] has an unreadable switch.
 */
internal class FakeVolteSwitch(initial: Map<Int, Boolean> = emptyMap()) : VolteSwitch {
    val volte: MutableMap<Int, Boolean> = initial.toMutableMap()

    /** Every write of the switch, as SIM slot and value. */
    val writes = mutableListOf<Pair<Int, Boolean>>()

    /** The old value of each open change, by SIM slot. */
    val open = mutableMapOf<Int, Boolean>()

    /** True: the phone refuses every write. */
    var refuseWrite = false

    /** True: the change cannot start because the old value cannot be kept. */
    var cannotKeepOldValue = false

    override suspend fun read(slot: Int): Boolean? = volte[slot]

    override suspend fun turnOn(slot: Int): VolteChange {
        val prior = volte[slot] ?: return VolteChange.UNREADABLE
        if (cannotKeepOldValue) return VolteChange.UNREADABLE
        if (refuseWrite) return VolteChange.NOT_WRITTEN
        writes += slot to true
        open[slot] = prior
        volte[slot] = true
        return VolteChange.CHANGED
    }

    override suspend fun restore(slot: Int): Boolean {
        val prior = open[slot] ?: return true
        if (refuseWrite) return false
        writes += slot to prior
        volte[slot] = prior
        open.remove(slot)
        return true
    }
}
