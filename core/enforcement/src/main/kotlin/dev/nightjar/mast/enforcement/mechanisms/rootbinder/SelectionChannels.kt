package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import java.io.ByteArrayOutputStream

/**
 * What the framework call `setSystemSelectionChannels` takes for one radio access network (RAN):
 * the allowed bands and channels. A spec with no bands and no channels leaves the whole RAN
 * allowed. The framework keeps a list of specs for one subscription; an empty list means that the
 * phone has no limit.
 *
 * @property ran The Android access network type: 1 GERAN, 2 UTRAN, 3 EUTRAN (LTE), 4 CDMA2000,
 *   5 IWLAN, 6 NGRAN (NR).
 * @property bands The allowed band numbers of the RAN. Empty means every band.
 * @property channels The allowed channel numbers (EARFCN or NR-ARFCN), at most [MAX_CHANNELS].
 */
data class SelectionSpec(
    val ran: Int,
    val bands: Set<Int> = emptySet(),
    val channels: List<Int> = emptyList(),
) {
    init {
        require(ran in MIN_RAN..MAX_RAN) { "Not a radio access network: $ran" }
        require(bands.all { it in 1..MAX_BAND }) { "Not a band number." }
        require(channels.size <= MAX_CHANNELS && channels.all { it >= 0 }) { "Not a channel list." }
    }

    companion object {
        const val GERAN: Int = 1
        const val UTRAN: Int = 2
        const val EUTRAN: Int = 3
        const val NGRAN: Int = 6
        const val MIN_RAN: Int = 1
        const val MAX_RAN: Int = 6

        /** The highest band number that the wire form carries (NR band n261). */
        const val MAX_BAND: Int = 261

        /** The most channels of one spec that the wire form carries. */
        const val MAX_CHANNELS: Int = 4

        /** The most specs of one list. A phone has one per access network. */
        const val MAX_SPECS: Int = 6

        /** The longest wire form of a list. Frames are at most 256 bytes. */
        const val MAX_PAYLOAD: Int = 200

        /** [specs] as a set of (RAN, bands, channels), so that the order does not matter. */
        fun normalized(specs: List<SelectionSpec>): Set<Triple<Int, Set<Int>, List<Int>>> =
            specs.mapTo(HashSet()) { Triple(it.ran, it.bands, it.channels.sorted()) }
    }
}

/**
 * The wire form of a list of [SelectionSpec]: one byte for the number of specs, then for each spec
 * the RAN, the length of the band bitmap (0 to 33 bytes), the bitmap (bit 0 of byte 0 is band 1),
 * the channel count (0 to 4) and each channel as four bytes, big endian.
 *
 * Both directions check every length against the remaining bytes and the limits, so a damaged
 * message gives null and never an exception.
 */
object SelectionCodec {
    private const val BITS_PER_BYTE: Int = 8
    private const val BYTE_MASK: Int = 0xFF
    private const val INT_BYTES: Int = 4
    private const val MAX_BITMAP: Int = (SelectionSpec.MAX_BAND + BITS_PER_BYTE - 1) / BITS_PER_BYTE

    /** The wire form of [specs], or null when the list has more specs or bytes than the limits. */
    fun encode(specs: List<SelectionSpec>): ByteArray? {
        if (specs.size > SelectionSpec.MAX_SPECS) return null
        val out = ByteArrayOutputStream()
        out.write(specs.size)
        for (spec in specs) {
            out.write(spec.ran)
            val top = spec.bands.maxOrNull() ?: 0
            val length = (top + BITS_PER_BYTE - 1) / BITS_PER_BYTE
            val bitmap = ByteArray(length)
            for (band in spec.bands) {
                val index = (band - 1) / BITS_PER_BYTE
                bitmap[index] = (bitmap[index].toInt() or (1 shl ((band - 1) % BITS_PER_BYTE))).toByte()
            }
            out.write(length)
            out.write(bitmap)
            out.write(spec.channels.size)
            for (channel in spec.channels) {
                for (shift in INT_BYTES - 1 downTo 0) out.write((channel ushr (shift * BITS_PER_BYTE)) and BYTE_MASK)
            }
        }
        val bytes = out.toByteArray()
        return bytes.takeIf { it.size <= SelectionSpec.MAX_PAYLOAD }
    }

    /** The specs in [bytes], or null when the bytes are not a valid wire form. */
    @Suppress("ReturnCount")
    fun decode(bytes: ByteArray): List<SelectionSpec>? {
        if (bytes.isEmpty() || bytes.size > SelectionSpec.MAX_PAYLOAD) return null
        var position = 0
        fun next(): Int? = bytes.getOrNull(position++)?.toInt()?.and(BYTE_MASK)
        val count = next() ?: return null
        if (count > SelectionSpec.MAX_SPECS) return null
        val specs = ArrayList<SelectionSpec>(count)
        repeat(count) {
            val ran = next() ?: return null
            val length = next() ?: return null
            if (length > MAX_BITMAP || length > bytes.size - position) return null
            val bands = HashSet<Int>()
            for (index in 0 until length) {
                val value = next() ?: return null
                for (bit in 0 until BITS_PER_BYTE) {
                    if (value and (1 shl bit) != 0) bands += index * BITS_PER_BYTE + bit + 1
                }
            }
            val channelCount = next() ?: return null
            if (channelCount > SelectionSpec.MAX_CHANNELS || channelCount * INT_BYTES > bytes.size - position) return null
            val channels = ArrayList<Int>(channelCount)
            repeat(channelCount) {
                var value = 0L
                repeat(INT_BYTES) { value = (value shl BITS_PER_BYTE) or (next() ?: return null).toLong() }
                if (value > Int.MAX_VALUE) return null
                channels += value.toInt()
            }
            specs += try {
                SelectionSpec(ran, bands, channels)
            } catch (e: IllegalArgumentException) {
                return null
            }
        }
        return specs.takeIf { position == bytes.size }
    }
}
