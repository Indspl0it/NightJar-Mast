package dev.nightjar.mast.baseline.store

import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BinCodec
import dev.nightjar.mast.baseline.stats.MetricBinning
import dev.nightjar.mast.baseline.stats.SavedBin
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** Why an import was refused. */
enum class ImportRejectReason {
    /** The data is larger than the import limit. */
    TOO_LARGE,

    /** The data does not start with the baseline export header. */
    BAD_HEADER,

    /** The data has a format version that this app does not read. */
    UNSUPPORTED_VERSION,

    /** The checksum does not match. The data is damaged. */
    BAD_CHECKSUM,

    /** The entry count is above the limit. */
    TOO_MANY_ENTRIES,

    /** An entry is cut off, or a field of an entry is not valid. */
    BAD_ENTRY,

    /** Two entries have the same key and bin. */
    DUPLICATE_ENTRY,

    /** Bytes follow the last entry. */
    TRAILING_BYTES,
}

/**
 * Encodes and decodes the baseline part of a profile export.
 *
 * Layout, big endian:
 * - 4 bytes magic `NJBX`, 1 byte version `1`, 4 bytes entry count.
 * - Each entry: SIM hash length (1 byte) and ASCII hash, network length (1 byte) and ASCII
 *   MCC-MNC text, metric length (1 byte) and ASCII metric key, bin (4 bytes), then one encoded bin
 *   of [BinCodec.SIZE] bytes.
 * - CRC-32 of all bytes before it (4 bytes).
 *
 * An entry holds no cluster key: cluster keys name cells, so they are never exported. Decoding
 * checks every length against the remaining bytes and a limit, and never throws.
 */
internal object BaselineExportCodec {
    private val MAGIC = byteArrayOf(0x4E, 0x4A, 0x42, 0x58)
    private const val VERSION: Byte = 1
    private const val HEADER = 9
    private const val CRC_BYTES = 4
    private const val CRC_MASK = 0xFFFF_FFFFL
    private const val MAX_FIELD = 255
    private const val FIELD_LENGTH_BYTES = 3
    private const val BIN_BYTES = 4

    /** The largest encoded entry in bytes. */
    private const val MAX_ENTRY = FIELD_LENGTH_BYTES + 3 * MAX_FIELD + BIN_BYTES + BinCodec.SIZE

    /** The largest data that [decode] reads for [maxEntries] entries. */
    fun maxBytes(maxEntries: Int): Long = HEADER.toLong() + maxEntries.toLong() * MAX_ENTRY + CRC_BYTES

    /** The result of a decode. */
    sealed interface Decoded {
        class Ok(val bins: List<SavedBin>) : Decoded

        class Rejected(val reason: ImportRejectReason) : Decoded
    }

    /**
     * Encodes [bins]. Every bin must have no cluster key. The caller removes cluster bins first;
     * a cluster bin here is a programming error.
     */
    fun encode(bins: List<SavedBin>): ByteArray {
        val fields = bins.map { saved ->
            require(saved.key.clusterKey == null) { "A cluster baseline is never exported." }
            Triple(
                saved.key.iccidHash.toByteArray(Charsets.US_ASCII),
                saved.key.operatorPlmn.toString().toByteArray(Charsets.US_ASCII),
                saved.key.metric.key.toByteArray(Charsets.US_ASCII),
            )
        }
        val size = HEADER + CRC_BYTES + fields.sumOf { (h, p, m) ->
            FIELD_LENGTH_BYTES + h.size + p.size + m.size + BIN_BYTES + BinCodec.SIZE
        }
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC).put(VERSION).putInt(bins.size)
        bins.forEachIndexed { i, saved ->
            val (hash, plmn, metric) = fields[i]
            putField(buffer, hash)
            putField(buffer, plmn)
            putField(buffer, metric)
            buffer.putInt(saved.bin)
            buffer.put(saved.data)
        }
        val crc = CRC32().apply { update(buffer.array(), 0, size - CRC_BYTES) }
        buffer.putInt(crc.value.toInt())
        return buffer.array()
    }

    private fun putField(buffer: ByteBuffer, bytes: ByteArray) {
        // Keys hold at most 128 hash characters and short metric and network text.
        require(bytes.size in 1..MAX_FIELD) { "An export field has 1 to $MAX_FIELD bytes: ${bytes.size}" }
        buffer.put(bytes.size.toByte()).put(bytes)
    }

    /** Decodes [data], with at most [maxEntries] entries. Never throws. */
    fun decode(data: ByteArray, maxEntries: Int): Decoded {
        if (data.size.toLong() > maxBytes(maxEntries)) return Decoded.Rejected(ImportRejectReason.TOO_LARGE)
        if (data.size < HEADER + CRC_BYTES) return Decoded.Rejected(ImportRejectReason.BAD_HEADER)
        for (i in MAGIC.indices) {
            if (data[i] != MAGIC[i]) return Decoded.Rejected(ImportRejectReason.BAD_HEADER)
        }
        if (data[MAGIC.size] != VERSION) return Decoded.Rejected(ImportRejectReason.UNSUPPORTED_VERSION)
        val crc = CRC32().apply { update(data, 0, data.size - CRC_BYTES) }
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val stored = buffer.getInt(data.size - CRC_BYTES).toLong() and CRC_MASK
        if (stored != crc.value) return Decoded.Rejected(ImportRejectReason.BAD_CHECKSUM)
        buffer.position(MAGIC.size + 1)
        val count = buffer.getInt()
        if (count < 0 || count > maxEntries) return Decoded.Rejected(ImportRejectReason.TOO_MANY_ENTRIES)
        // The body ends before the checksum.
        buffer.limit(data.size - CRC_BYTES)
        val bins = ArrayList<SavedBin>(count)
        val seen = HashSet<Pair<BaselineKey, Int>>()
        try {
            repeat(count) {
                val saved = readEntry(buffer) ?: return Decoded.Rejected(ImportRejectReason.BAD_ENTRY)
                if (!seen.add(saved.key to saved.bin)) return Decoded.Rejected(ImportRejectReason.DUPLICATE_ENTRY)
                bins.add(saved)
            }
        } catch (e: BufferUnderflowException) {
            return Decoded.Rejected(ImportRejectReason.BAD_ENTRY)
        }
        if (buffer.hasRemaining()) return Decoded.Rejected(ImportRejectReason.TRAILING_BYTES)
        return Decoded.Ok(bins)
    }

    // Throws BufferUnderflowException when the entry is cut off; decode catches it.
    private fun readEntry(buffer: ByteBuffer): SavedBin? {
        val hash = readField(buffer) ?: return null
        val plmn = readField(buffer) ?: return null
        val metric = readField(buffer) ?: return null
        val bin = buffer.getInt()
        if (buffer.remaining() < BinCodec.SIZE) return null
        val data = ByteArray(BinCodec.SIZE)
        buffer.get(data)
        val key = BinRows.keyOf(hash, plmn, metric, clusterKey = null) ?: return null
        val binValid = when (key.metric.metric.binning) {
            MetricBinning.WEEKDAY_HOUR -> bin in 0 until key.metric.metric.binning.binCount
            MetricBinning.WEEK -> bin == SavedBin.GLOBAL_BIN
        }
        if (!binValid || BinCodec.decode(data) == null) return null
        return SavedBin(key, bin, data)
    }

    private fun readField(buffer: ByteBuffer): String? {
        val length = buffer.get().toInt() and 0xFF
        if (length == 0 || buffer.remaining() < length) return null
        val bytes = ByteArray(length)
        buffer.get(bytes)
        // Only visible ASCII is valid in any field.
        if (bytes.any { it < 0x21 || it > 0x7E }) return null
        return String(bytes, Charsets.US_ASCII)
    }
}
