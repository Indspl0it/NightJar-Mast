package dev.nightjar.mast.backend.aosp.sim

import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.cancellation.CancellationException

/**
 * Fills the ICCID of each present SIM that the framework does not give, from the subscription
 * table that [root] reads as root.
 *
 * Android gives the ICCID of a subscription only to apps with the privileged phone-state
 * permission. Other apps get an empty string, so the SIM has no hash, the app keeps no SIM row and
 * nothing that needs a SIM row is recorded. With root, the subscription table holds the same value
 * by subscription ID.
 *
 * - Only a present slot with a subscription ID and no usable ICCID is filled. A usable framework
 *   ICCID always wins.
 * - The table is read once per [read], and only when a slot needs it.
 * - A failed root read, an answer that is not a table, or a subscription that is not in the table
 *   leaves the slot as the framework gave it. Nothing is guessed.
 * - The raw value goes only into the reading, which the provider and the collector hash at once,
 *   the same as a framework value. Nothing here keeps or logs it.
 */
internal class RootIccidSimStateSource(
    private val inner: SimStateSource,
    private val root: SimInfoRootReader,
) : SimStateSource {

    override fun changes(): Flow<SimTrigger> = inner.changes()

    override fun read(): SimRead {
        val read = inner.read()
        if (read !is SimRead.Slots) return read
        if (read.slots.none(::needsIccid)) return read
        val table = tableIccids() ?: return read
        return read.copy(
            slots = read.slots.map { slot ->
                if (!needsIccid(slot)) return@map slot
                val iccid = slot.subscriptionId?.let(table::get) ?: return@map slot
                slot.copy(iccid = iccid)
            },
        )
    }

    private fun tableIccids(): Map<Int, String>? {
        val output = try {
            root.read(PROJECTION)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        } ?: return null
        return parse(output)
    }

    internal companion object {
        /** The columns read from the subscription table. */
        const val PROJECTION: String = "_id:icc_id"

        /** The most rows taken from one read. */
        private const val MAX_ROWS: Int = 64

        private val FIELD = Regex("""(\w+)=([^,]*)""")

        /** True when [slot] is a present SIM with a subscription and without a usable ICCID. */
        fun needsIccid(slot: SimSlotReading): Boolean =
            slot.presence == CardPresence.PRESENT && slot.subscriptionId != null && Iccid.normalize(slot.iccid) == null

        /**
         * The usable ICCIDs in the output of a `content query`, by subscription ID. A row without
         * a valid ID or without a plausible ICCID is skipped. Null when the output has no row.
         */
        fun parse(output: String): Map<Int, String>? {
            val rows = output.lineSequence().map { it.trim() }.filter { it.startsWith("Row:") }.take(MAX_ROWS).toList()
            if (rows.isEmpty()) return null
            val out = LinkedHashMap<Int, String>()
            for (line in rows) {
                val fields = FIELD.findAll(line).associate { it.groupValues[1] to it.groupValues[2].trim() }
                val id = fields["_id"]?.toIntOrNull() ?: continue
                val iccid = Iccid.normalize(fields["icc_id"]) ?: continue
                out[id] = iccid
            }
            return out
        }
    }
}
