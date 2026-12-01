package dev.nightjar.mast.recorder.sampler.neighbour

import dev.nightjar.mast.core.api.model.CellKeys
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * One neighbour cell in a measurement report.
 *
 * @property netType the network type key, one of [CellKeys.NET_TYPES], or null when not known.
 * @property arfcn the channel number, or null when not known.
 * @property pci the physical cell identity, or null when not known.
 * @property rsrp the signal power in dBm, or null when not known.
 * @property rsrq the signal quality in dB, or null when not known.
 * @property cellKey the cell key, or null when the cell has no valid key.
 */
data class NeighbourEntry(
    val netType: String?,
    val arfcn: Int?,
    val pci: Int?,
    val rsrp: Int?,
    val rsrq: Int?,
    val cellKey: String?,
)

/**
 * The neighbours that a serving cell advertises in its system information.
 *
 * The decoded system information gives the number of advertised neighbours and their tracking or
 * location area codes, not their channels. The list keeps what the event gives.
 *
 * @property netType the network type key of the serving cell, or null when not known.
 * @property count the number of advertised neighbours. 0 means "no neighbours advertised".
 * @property areaCodes the advertised area codes, in the order of the block.
 */
data class AdvertisedNeighbours(val netType: String?, val count: Int, val areaCodes: List<Long>)

/**
 * The packed forms of the `neighbour_reports.neighbours` and `sib_neighbour_lists.advertised`
 * columns. All numbers are big-endian. Version 1:
 *
 * Report: `u8 version`, `u16 count`, then per neighbour `u8 netType`, `i32 arfcn`, `i32 pci`,
 * `i16 rsrp`, `i16 rsrq`, `u8 keyLength`, `keyLength` bytes of the UTF-8 cell key.
 *
 * Advertised list: `u8 version`, `u8 netType`, `u16 count`, `u16 areaCount`, then `u32` per area
 * code.
 *
 * `netType` is the index in [NET_TYPE_CODES], or 255 when not known. An unknown number is
 * [Int.MIN_VALUE] (32 bit) or [Short.MIN_VALUE] (16 bit). A signal value outside the 16-bit range is
 * stored as not known. A cell key longer than [MAX_KEY_BYTES] bytes is stored as not known.
 */
object NeighbourBlobs {
    /** The version byte of both forms. */
    const val VERSION: Int = 1

    /** The most neighbours that one report holds. */
    const val MAX_NEIGHBOURS: Int = 64

    /** The most area codes that one advertised list holds. */
    const val MAX_AREA_CODES: Int = 64

    /** The longest cell key that a report keeps, in UTF-8 bytes. */
    const val MAX_KEY_BYTES: Int = 64

    /** The network type keys, by their code. */
    val NET_TYPE_CODES: List<String> = listOf("gsm", "umts", "lte", "nr", "ntn_iot", "ntn_nr")

    private const val UNKNOWN_NET = 255
    private const val MAX_U16 = 0xFFFF
    private const val MAX_U32 = 0xFFFF_FFFFL

    /** Packs [entries]. Only the first [MAX_NEIGHBOURS] entries are kept. */
    fun packReport(entries: List<NeighbourEntry>): ByteArray {
        val kept = entries.take(MAX_NEIGHBOURS)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeShort(kept.size)
            kept.forEach { entry ->
                out.writeByte(netCode(entry.netType))
                out.writeInt(entry.arfcn ?: Int.MIN_VALUE)
                out.writeInt(entry.pci ?: Int.MIN_VALUE)
                out.writeShort(short(entry.rsrp))
                out.writeShort(short(entry.rsrq))
                val key = entry.cellKey?.toByteArray(Charsets.UTF_8)?.takeIf { it.size <= MAX_KEY_BYTES }
                out.writeByte(key?.size ?: 0)
                if (key != null) out.write(key)
            }
        }
        return bytes.toByteArray()
    }

    /** The neighbours of a packed report, or null when [blob] is not a valid version 1 report. */
    fun unpackReport(blob: ByteArray): List<NeighbourEntry>? = read(blob) { buffer ->
        if (unsigned(buffer.get()) != VERSION) return@read null
        val count = buffer.short.toInt() and MAX_U16
        if (count > MAX_NEIGHBOURS) return@read null
        val entries = List(count) {
            val net = netName(unsigned(buffer.get()))
            val arfcn = buffer.int.takeIf { it != Int.MIN_VALUE }
            val pci = buffer.int.takeIf { it != Int.MIN_VALUE }
            val rsrp = buffer.short.takeIf { it != Short.MIN_VALUE }?.toInt()
            val rsrq = buffer.short.takeIf { it != Short.MIN_VALUE }?.toInt()
            val keyLength = unsigned(buffer.get())
            if (keyLength > MAX_KEY_BYTES) return@read null
            val key = if (keyLength == 0) null else ByteArray(keyLength).also { buffer.get(it) }.toString(Charsets.UTF_8)
            NeighbourEntry(net, arfcn, pci, rsrp, rsrq, key)
        }
        if (buffer.hasRemaining()) null else entries
    }

    /** Packs [list]. The count is capped at 65 535 and only the first [MAX_AREA_CODES] codes are kept. */
    fun packAdvertised(list: AdvertisedNeighbours): ByteArray {
        val codes = list.areaCodes.filter { it in 0..MAX_U32 }.take(MAX_AREA_CODES)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeByte(netCode(list.netType))
            out.writeShort(list.count.coerceIn(0, MAX_U16))
            out.writeShort(codes.size)
            codes.forEach { out.writeInt(it.toInt()) }
        }
        return bytes.toByteArray()
    }

    /** The advertised list of a packed blob, or null when [blob] is not a valid version 1 list. */
    fun unpackAdvertised(blob: ByteArray): AdvertisedNeighbours? = read(blob) { buffer ->
        if (unsigned(buffer.get()) != VERSION) return@read null
        val net = netName(unsigned(buffer.get()))
        val count = buffer.short.toInt() and MAX_U16
        val areas = buffer.short.toInt() and MAX_U16
        if (areas > MAX_AREA_CODES) return@read null
        val codes = List(areas) { buffer.int.toLong() and MAX_U32 }
        if (buffer.hasRemaining()) null else AdvertisedNeighbours(net, count, codes)
    }

    private inline fun <T> read(blob: ByteArray, block: (ByteBuffer) -> T?): T? = try {
        block(ByteBuffer.wrap(blob))
    } catch (_: BufferUnderflowException) {
        null
    }

    private fun netCode(netType: String?): Int = NET_TYPE_CODES.indexOf(netType).takeIf { it >= 0 } ?: UNKNOWN_NET

    private fun netName(code: Int): String? = NET_TYPE_CODES.getOrNull(code)

    private fun short(value: Int?): Int =
        if (value == null || value <= Short.MIN_VALUE || value > Short.MAX_VALUE) Short.MIN_VALUE.toInt() else value

    private fun unsigned(byte: Byte): Int = byte.toInt() and 0xFF
}
