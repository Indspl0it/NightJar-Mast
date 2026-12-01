package dev.nightjar.mast.baseline.stats

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * The saved form of one bin of one key, for the store.
 *
 * @property key The key.
 * @property bin The stored bin number: 0 to 167 for a weekday and hour bin, or [GLOBAL_BIN] for
 *   the one bin of a weekly metric. This matches the bin column of the baseline table.
 * @property data The encoded slots and drift average (see [BinCodec]).
 */
class SavedBin(val key: BaselineKey, val bin: Int, data: ByteArray) {
    private val bytes: ByteArray = data.copyOf()

    /** A copy of the encoded data. */
    val data: ByteArray get() = bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        other is SavedBin && other.key == key && other.bin == bin && other.bytes.contentEquals(bytes)

    override fun hashCode(): Int = (key.hashCode() * HASH_PRIME + bin) * HASH_PRIME + bytes.contentHashCode()

    override fun toString(): String = "SavedBin(key=$key, bin=$bin, bytes=${bytes.size})"

    companion object {
        /** The stored bin number of a bin that covers the full week. */
        const val GLOBAL_BIN: Int = -1
        private const val HASH_PRIME = 31
    }
}

/** The decoded content of one saved bin. */
internal class BinRecord(
    val weeks: LongArray,
    val counts: LongArray,
    val exposures: LongArray,
    val ewma: Double,
    val ewmaWeek: Long,
)

/**
 * Encodes and decodes one bin.
 *
 * Layout, big endian, [SIZE] bytes:
 * - 1 byte magic `0x42`, 1 byte version `1`.
 * - 4 slots, each: week (8 bytes), count (8 bytes), exposure (8 bytes). An empty slot has the
 *   week [Long.MIN_VALUE] and zero count and exposure.
 * - Drift average (8-byte IEEE double, NaN when empty), drift week (8 bytes).
 * - CRC-32 of all bytes before it (4 bytes).
 *
 * Decoding checks the length, magic, version, checksum and every value. It never throws: bad
 * input gives null.
 */
internal object BinCodec {
    private const val MAGIC: Byte = 0x42
    private const val VERSION: Byte = 1
    private const val HEADER = 2
    private const val SLOT_BYTES = 24
    private const val TRAILER = 16
    private const val CRC_BYTES = 4
    private const val CRC_MASK = 0xFFFF_FFFFL
    private const val WEEKS = KeyState.WEEKS

    /** The size of one encoded bin in bytes. */
    const val SIZE: Int = HEADER + WEEKS * SLOT_BYTES + TRAILER + CRC_BYTES

    /** Encodes [bin] of [state]. */
    fun encode(state: KeyState, bin: Int): ByteArray {
        val buffer = ByteBuffer.allocate(SIZE).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC).put(VERSION)
        for (j in 0 until WEEKS) {
            val index = bin * WEEKS + j
            buffer.putLong(state.weeks[index]).putLong(state.counts[index]).putLong(state.exposures[index])
        }
        buffer.putDouble(state.ewma[bin]).putLong(state.ewmaWeeks[bin])
        val crc = CRC32().apply { update(buffer.array(), 0, SIZE - CRC_BYTES) }
        buffer.putInt(crc.value.toInt())
        return buffer.array()
    }

    /** Decodes [data], or returns null when it is not a valid encoded bin. */
    fun decode(data: ByteArray): BinRecord? {
        if (data.size != SIZE) return null
        val crc = CRC32().apply { update(data, 0, SIZE - CRC_BYTES) }
        return try {
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            if (buffer.get() != MAGIC || buffer.get() != VERSION) return null
            val weeks = LongArray(WEEKS)
            val counts = LongArray(WEEKS)
            val exposures = LongArray(WEEKS)
            for (j in 0 until WEEKS) {
                weeks[j] = buffer.getLong()
                counts[j] = buffer.getLong()
                exposures[j] = buffer.getLong()
            }
            val ewma = buffer.getDouble()
            val ewmaWeek = buffer.getLong()
            val storedCrc = buffer.getInt().toLong() and CRC_MASK
            if (storedCrc != crc.value) return null
            if (!slotsValid(weeks, counts, exposures)) return null
            val ewmaValid = if (ewma.isNaN()) {
                ewmaWeek == KeyState.EMPTY_WEEK
            } else {
                ewma.isFinite() && ewma >= 0.0 && ewmaWeek != KeyState.EMPTY_WEEK
            }
            if (!ewmaValid) return null
            BinRecord(weeks, counts, exposures, ewma, ewmaWeek)
        } catch (e: BufferUnderflowException) {
            null
        }
    }

    private fun slotsValid(weeks: LongArray, counts: LongArray, exposures: LongArray): Boolean {
        for (j in 0 until WEEKS) {
            val week = weeks[j]
            if (week == KeyState.EMPTY_WEEK) {
                if (counts[j] != 0L || exposures[j] != 0L) return false
            } else {
                // Each week has its fixed position, so a moved slot means the data is damaged.
                if (Math.floorMod(week, WEEKS.toLong()).toInt() != j) return false
                if (counts[j] < 0L || exposures[j] < 0L) return false
            }
        }
        return true
    }
}
