package dev.nightjar.mast.store.repo

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.store.BaselineStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.BaselineDao
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.db.NightJarDatabase
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The learned baselines over the `baselines` table of the encrypted store.
 *
 * SIM mapping: the table keys each baseline on the `sims` row of the SIM card, not on the slot. A
 * [SimSlot] maps to the SIM card that holds the slot now. When no SIM card is known in the slot,
 * [get] gives null, [forMetric] gives an empty list and [put] throws [IllegalStateException]: the
 * store keeps no baseline that belongs to no SIM card. [SimSlot.DEVICE] is not a SIM card, so it
 * never has a baseline. A baseline stays with its SIM card: when the user moves the card to the
 * other slot, the baseline moves with it.
 *
 * Ordering: [forMetric] gives the baselines by network, then area key, then time bin.
 *
 * A row that cannot be read back as a [BaselineSnapshot] (a corrupt statistics value or values that
 * break the snapshot rules) reads as no baseline, so the analyzer learns again and never uses a
 * value it cannot trust.
 */
@Singleton
class RoomBaselineStore internal constructor(
    private val db: RoomDatabase,
    private val baselines: BaselineDao,
    private val sims: EventDao,
) : BaselineStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.baselineDao(), db.eventDao())

    override suspend fun get(sim: SimSlot, plmn: String, metric: String, areaKey: String, bin: Int): BaselineSnapshot? {
        val simId = simIdOf(sim) ?: return null
        val row = baselines.get(simId, plmn, metric, areaKey, bin) ?: return null
        return row.toSnapshot(sim)
    }

    override suspend fun forMetric(sim: SimSlot, metric: String): List<BaselineSnapshot> = db.withTransaction {
        val simId = simIdOf(sim) ?: return@withTransaction emptyList()
        plmnsWithMetric(simId, metric).flatMap { plmn ->
            baselines.forSim(simId, plmn).filter { it.metric == metric }.mapNotNull { it.toSnapshot(sim) }
        }
    }

    override suspend fun put(snapshot: BaselineSnapshot) {
        require(!snapshot.sim.isDevice) { "A baseline belongs to one SIM card, not to the device." }
        // Encode first: a value that the codec refuses changes nothing.
        val stats = BaselineStatsCodec.encode(snapshot.stats)
        db.withTransaction {
            val simId = simIdOf(snapshot.sim)
                ?: error("No SIM card is known in slot ${snapshot.sim.index}.")
            baselines.upsert(
                BaselineRow(
                    simId = simId,
                    plmn = snapshot.plmn,
                    metric = snapshot.metric,
                    areaKey = snapshot.areaKey,
                    bin = snapshot.bin,
                    stats = Blob.of(stats),
                    learningState = snapshot.learningState,
                    learningDays = snapshot.learningDays,
                    updatedMs = snapshot.updatedMs,
                ),
            )
        }
    }

    override suspend fun resetForIccidHash(iccidHash: String): Int = db.withTransaction {
        val simId = sims.simByIccidHash(iccidHash)?.id ?: return@withTransaction 0
        db.openHelper.writableDatabase.compileStatement(DELETE_FOR_SIM).use { statement ->
            statement.bindLong(1, simId)
            statement.executeUpdateDelete()
        }
    }

    /** The `sims` row of the SIM card in [sim] now, or null. */
    private suspend fun simIdOf(sim: SimSlot): Long? =
        if (sim.isDevice) null else sims.simIdForSlot(sim, Long.MAX_VALUE)

    /** The networks that have at least one baseline of [metric] for the SIM card [simId], in order. */
    private fun plmnsWithMetric(simId: Long, metric: String): List<String> =
        db.openHelper.writableDatabase.query(PLMNS_WITH_METRIC, arrayOf<Any?>(simId, metric)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (!cursor.isNull(0)) add(cursor.getString(0))
                }
            }
        }

    private fun BaselineRow.toSnapshot(sim: SimSlot): BaselineSnapshot? {
        val decoded = BaselineStatsCodec.decode(stats.toByteArray()) ?: return null
        return try {
            BaselineSnapshot(
                sim = sim,
                plmn = plmn,
                metric = metric,
                areaKey = areaKey,
                bin = bin,
                stats = decoded,
                learningState = learningState,
                learningDays = learningDays,
                updatedMs = updatedMs,
            )
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val PLMNS_WITH_METRIC: String =
            "SELECT DISTINCT plmn FROM baselines WHERE sim_id = ? AND metric = ? ORDER BY plmn"
        const val DELETE_FOR_SIM: String = "DELETE FROM baselines WHERE sim_id = ?"
    }
}

/**
 * The binary form of the baseline statistics in the `stats` column.
 *
 * Layout, all numbers big-endian: one format byte ([FORMAT]), the entry count as an unsigned
 * 16-bit number, then per entry the key length in bytes as an unsigned 16-bit number, the key in
 * UTF-8 and the value as an IEEE 754 64-bit number. The keys are sorted, so one map always gives
 * the same bytes.
 */
internal object BaselineStatsCodec {
    const val FORMAT: Int = 1
    const val MAX_ENTRIES: Int = 256
    const val MAX_KEY_BYTES: Int = 256

    private const val HEADER_BYTES = 3
    private const val ENTRY_FIXED_BYTES = 2 + Double.SIZE_BYTES

    /**
     * The bytes of [stats].
     *
     * @throws IllegalArgumentException when [stats] has more than [MAX_ENTRIES] entries, or a key is
     *   empty or longer than [MAX_KEY_BYTES] bytes in UTF-8.
     */
    fun encode(stats: Map<String, Double>): ByteArray {
        require(stats.size <= MAX_ENTRIES) { "A baseline can hold at most $MAX_ENTRIES statistics: ${stats.size}" }
        val entries = stats.entries.sortedBy { it.key }.map { (key, value) ->
            val keyBytes = key.toByteArray(Charsets.UTF_8)
            require(keyBytes.isNotEmpty() && keyBytes.size <= MAX_KEY_BYTES) {
                "A statistic key must have 1 to $MAX_KEY_BYTES bytes: ${keyBytes.size}"
            }
            keyBytes to value
        }
        val size = HEADER_BYTES + entries.sumOf { ENTRY_FIXED_BYTES + it.first.size }
        val buffer = ByteBuffer.allocate(size)
        buffer.put(FORMAT.toByte())
        buffer.putShort(entries.size.toShort())
        for ((keyBytes, value) in entries) {
            buffer.putShort(keyBytes.size.toShort())
            buffer.put(keyBytes)
            buffer.putDouble(value)
        }
        return buffer.array()
    }

    /**
     * The statistics in [bytes], or null when the bytes are not a valid value: an unknown format,
     * a count or length out of range, a key that is not UTF-8, a repeated key, or bytes left over.
     */
    fun decode(bytes: ByteArray): Map<String, Double>? {
        if (bytes.size < HEADER_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes)
        if (buffer.get().toInt() != FORMAT) return null
        val count = buffer.getShort().toInt() and 0xFFFF
        if (count > MAX_ENTRIES) return null
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val result = LinkedHashMap<String, Double>(count)
        repeat(count) {
            if (buffer.remaining() < 2) return null
            val keySize = buffer.getShort().toInt() and 0xFFFF
            if (keySize == 0 || keySize > MAX_KEY_BYTES) return null
            if (buffer.remaining() < keySize + Double.SIZE_BYTES) return null
            val keyBytes = ByteArray(keySize)
            buffer.get(keyBytes)
            val key = try {
                decoder.decode(ByteBuffer.wrap(keyBytes)).toString()
            } catch (e: CharacterCodingException) {
                return null
            }
            val value = buffer.getDouble()
            if (result.put(key, value) != null) return null
        }
        if (buffer.hasRemaining()) return null
        return result
    }
}
