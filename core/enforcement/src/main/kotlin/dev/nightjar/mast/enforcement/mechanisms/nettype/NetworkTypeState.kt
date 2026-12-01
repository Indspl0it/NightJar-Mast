package dev.nightjar.mast.enforcement.mechanisms.nettype

/**
 * The stored state of one SIM slot.
 *
 * @property baseline The mask observed before the first change of the controller on this slot, or
 *   null when the controller has no change on this slot.
 * @property contributions The bits that each feature blocks, by feature ID. A feature that blocks
 *   nothing has no entry.
 */
data class SlotState(
    val baseline: Long? = null,
    val contributions: Map<String, Long> = emptyMap(),
) {
    init {
        require(baseline == null || baseline > 0L) { "A baseline mask must allow at least one type." }
        for ((featureId, bits) in contributions) {
            require(NetworkTypeState.isFeatureId(featureId)) { "Not a valid feature ID." }
            require(bits > 0L) { "A stored contribution must block at least one type." }
        }
    }

    /** The bits that [featureId] blocks, or 0. */
    fun contributionOf(featureId: String): Long = contributions[featureId] ?: 0L

    /** This state with the contribution of [featureId] set to [bits]. 0 removes the entry. */
    fun withContribution(featureId: String, bits: Long): SlotState {
        val next = LinkedHashMap(contributions)
        if (bits == 0L) next.remove(featureId) else next[featureId] = bits
        return copy(contributions = next)
    }
}

/**
 * The stored state of the network-type controller: one [SlotState] for each SIM slot that has a
 * baseline or a contribution.
 */
data class NetworkTypeState(val slots: Map<Int, SlotState> = emptyMap()) {
    init {
        for (slot in slots.keys) require(slot in 0..MAX_SLOT) { "Not a valid SIM slot." }
    }

    /** The state of [slot]. A slot without an entry has no baseline and no contribution. */
    fun slot(slot: Int): SlotState = slots[slot] ?: SlotState()

    /** This state with [slot] set to [state]. An empty slot state removes the entry. */
    fun withSlot(slot: Int, state: SlotState): NetworkTypeState {
        val next = LinkedHashMap(slots)
        if (state.baseline == null && state.contributions.isEmpty()) next.remove(slot) else next[slot] = state
        return NetworkTypeState(next)
    }

    companion object {
        /** The highest SIM slot index that the controller accepts. */
        const val MAX_SLOT: Int = 3

        private val FEATURE_ID: Regex = Regex("[a-z][a-z0-9_]{0,63}")

        /** True when [text] is a feature ID that the store can hold. */
        fun isFeatureId(text: String): Boolean = FEATURE_ID.matches(text)
    }
}

/**
 * The text form of [NetworkTypeState] on disk. One record per line, fields split by one space:
 *
 * ```
 * nightjar-network-type 1
 * baseline <slot> <16 hex digits>
 * contribution <slot> <feature ID> <16 hex digits>
 * ```
 *
 * The reader is strict. A wrong header, an unknown record, a bad field, a duplicate record or a
 * contribution without a baseline makes the whole file invalid, because a wrong baseline could
 * restore a wrong mask.
 */
object NetworkTypeStateCodec {
    const val HEADER: String = "nightjar-network-type 1"
    private const val BASELINE: String = "baseline"
    private const val CONTRIBUTION: String = "contribution"
    private const val BASELINE_FIELDS: Int = 3
    private const val CONTRIBUTION_FIELDS: Int = 4

    /** Returns [state] as text. */
    fun encode(state: NetworkTypeState): String {
        val out = StringBuilder(HEADER).append('\n')
        for (slot in state.slots.keys.sorted()) {
            val slotState = state.slot(slot)
            slotState.baseline?.let { out.append("$BASELINE $slot ${NetworkTypeBits.toHex(it)}\n") }
            for (featureId in slotState.contributions.keys.sorted()) {
                val bits = slotState.contributionOf(featureId)
                out.append("$CONTRIBUTION $slot $featureId ${NetworkTypeBits.toHex(bits)}\n")
            }
        }
        return out.toString()
    }

    /** Reads [text]. Returns null when the text is not valid. */
    fun decode(text: String): NetworkTypeState? {
        val lines = text.split('\n').filter { it.isNotEmpty() }
        if (lines.firstOrNull() != HEADER) return null
        val baselines = HashMap<Int, Long>()
        val contributions = HashMap<Int, LinkedHashMap<String, Long>>()
        for (line in lines.drop(1)) {
            val fields = line.split(' ')
            val ok = when (fields.firstOrNull()) {
                BASELINE -> readBaseline(fields, baselines)
                CONTRIBUTION -> readContribution(fields, contributions)
                else -> false
            }
            if (!ok) return null
        }
        // A contribution without a baseline cannot be removed safely, so the file is not valid.
        if (contributions.keys.any { it !in baselines }) return null
        val slots = (baselines.keys + contributions.keys).associateWith { slot ->
            SlotState(baselines[slot], contributions[slot].orEmpty())
        }
        return NetworkTypeState(slots)
    }

    private fun readBaseline(fields: List<String>, into: HashMap<Int, Long>): Boolean {
        if (fields.size != BASELINE_FIELDS) return false
        val slot = slotOf(fields[1]) ?: return false
        val bits = NetworkTypeBits.fromHex(fields[2])?.takeIf { it > 0L } ?: return false
        if (slot in into) return false
        into[slot] = bits
        return true
    }

    private fun readContribution(fields: List<String>, into: HashMap<Int, LinkedHashMap<String, Long>>): Boolean {
        if (fields.size != CONTRIBUTION_FIELDS) return false
        val slot = slotOf(fields[1]) ?: return false
        val featureId = fields[2].takeIf(NetworkTypeState::isFeatureId) ?: return false
        val bits = NetworkTypeBits.fromHex(fields[3])?.takeIf { it > 0L } ?: return false
        val forSlot = into.getOrPut(slot) { LinkedHashMap() }
        if (featureId in forSlot) return false
        forSlot[featureId] = bits
        return true
    }

    private fun slotOf(text: String): Int? {
        if (text.length != 1) return null
        return text.toIntOrNull()?.takeIf { it in 0..NetworkTypeState.MAX_SLOT }
    }
}
