package dev.nightjar.mast.store.export.qmdl

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Which DIAG packets of a QMDL file can hold SIM card content or another identifier. A filtered
 * export removes them.
 *
 * - A log packet (command 0x10) of a SIM card interface log code ([uimLogCodes]).
 * - An F3 message (extended 0x79, terse 0x92) of a subsystem in [identifierSsids], the subsystems of
 *   the SIM manager that the device profile names.
 * - An extended F3 message or an Mtrace text (0x9D) whose text holds a SIM manager marker
 *   ([textMarkers], any letter case): the file name or format string of the SIM manager.
 * - A packet too short to read its log code or subsystem: nothing proves what it holds.
 *
 * Other packets stay. The filter knows only these cases, so a filtered file can still hold
 * identifiers that it does not know. The export sheet says so.
 */
data class QmdlFramePolicy(
    val uimLogCodes: Set<Int> = DEFAULT_UIM_LOG_CODES,
    val identifierSsids: Set<Int> = emptySet(),
    val textMarkers: List<String> = DEFAULT_TEXT_MARKERS,
) {
    init {
        require(textMarkers.all { it.isNotEmpty() && it.all { c -> c.code < ASCII_LIMIT } }) { "A text marker is ASCII text." }
    }

    private val markers: List<ByteArray> = textMarkers.map { it.lowercase().toByteArray(Charsets.US_ASCII) }

    /** True when [packet] (one unframed DIAG packet) can hold an identifier. */
    fun identifierBearing(packet: ByteArray): Boolean {
        if (packet.isEmpty()) return true
        return when (packet[0].toInt() and BYTE_MASK) {
            CMD_LOG -> u16(packet, LOG_CODE_OFFSET)?.let { it in uimLogCodes } ?: true
            CMD_EXT_MSG -> u16(packet, SSID_OFFSET)?.let { it in identifierSsids || hasMarker(packet) } ?: true
            CMD_EXT_MSG_TERSE -> u16(packet, SSID_OFFSET)?.let { it in identifierSsids } ?: true
            CMD_MTRACE -> hasMarker(packet)
            else -> false
        }
    }

    /** True when [packet] holds one of the markers, ignoring the letter case of ASCII letters. */
    private fun hasMarker(packet: ByteArray): Boolean = markers.any { marker -> indexOf(packet, marker) >= 0 }

    private fun indexOf(bytes: ByteArray, lowerMarker: ByteArray): Int {
        if (lowerMarker.isEmpty() || bytes.size < lowerMarker.size) return -1
        for (start in 0..bytes.size - lowerMarker.size) {
            var match = true
            for (j in lowerMarker.indices) {
                if (lower(bytes[start + j]) != lowerMarker[j]) {
                    match = false
                    break
                }
            }
            if (match) return start
        }
        return -1
    }

    private fun lower(b: Byte): Byte = if (b in UPPER_A..UPPER_Z) (b + CASE_OFFSET).toByte() else b

    companion object {
        /** DIAG log codes of the SIM card interface: the UIM APDU log. */
        val DEFAULT_UIM_LOG_CODES: Set<Int> = setOf(0x1098)

        /** The text of the SIM manager in F3 file names and format strings. */
        val DEFAULT_TEXT_MARKERS: List<String> = listOf("mmgsdi")

        const val CMD_LOG: Int = 0x10
        const val CMD_EXT_MSG: Int = 0x79
        const val CMD_EXT_MSG_TERSE: Int = 0x92
        const val CMD_MTRACE: Int = 0x9D

        private const val LOG_CODE_OFFSET = 6
        private const val SSID_OFFSET = 14
        private const val BYTE_MASK = 0xFF
        private const val BITS_PER_BYTE = 8
        private const val ASCII_LIMIT = 0x80
        private const val UPPER_A: Byte = 0x41
        private const val UPPER_Z: Byte = 0x5A
        private const val CASE_OFFSET = 0x20

        private fun u16(bytes: ByteArray, offset: Int): Int? {
            if (bytes.size < offset + 2) return null
            return (bytes[offset].toInt() and BYTE_MASK) or ((bytes[offset + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE)
        }
    }
}

/**
 * The counters of one filtered QMDL stream. They are complete when the stream reached its end.
 *
 * @property kept frames written out, with a recomputed CRC.
 * @property removed frames removed because they can hold an identifier.
 * @property badCrc frames removed because their CRC does not match.
 * @property malformed frames removed because they are too short, end in an escape or are longer
 *   than the frame limit.
 * @property truncated true when the file ended inside a frame. That last part was removed.
 */
class QmdlFilterStats {
    val kept = AtomicLong()
    val removed = AtomicLong()
    val badCrc = AtomicLong()
    val malformed = AtomicLong()

    @Volatile
    var truncated: Boolean = false
        internal set
}

/**
 * Reads a QMDL file from [source] and gives it again with the identifier-bearing frames of
 * [policy] removed. Each frame that stays is framed again with a new CRC, so the file stays
 * parseable. A frame with a bad CRC, a malformed frame and a part after the last flag are removed
 * too, because nothing proves what they hold.
 *
 * The output depends only on the input, so two reads of one file give the same bytes. The stream
 * holds at most one frame in memory ([maxFrameBytes]). Closing it closes [source].
 */
class QmdlFilterInputStream(
    private val source: InputStream,
    private val policy: QmdlFramePolicy = QmdlFramePolicy(),
    val stats: QmdlFilterStats = QmdlFilterStats(),
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
) : InputStream() {
    init {
        require(maxFrameBytes in MIN_FRAME_BYTES..HARD_MAX_FRAME_BYTES) { "The frame limit is from $MIN_FRAME_BYTES to $HARD_MAX_FRAME_BYTES bytes." }
    }

    private val body = ByteArray(maxFrameBytes)
    private var bodySize = 0
    private var oversize = false
    private val inBuffer = ByteArray(IN_BUFFER_BYTES)
    private var inPos = 0
    private var inSize = 0
    private var out: ByteArray = EMPTY
    private var outPos = 0
    private var ended = false

    override fun read(): Int {
        if (!fill()) return -1
        return out[outPos++].toInt() and BYTE_MASK
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        var written = 0
        while (written < len && fill()) {
            val n = minOf(len - written, out.size - outPos)
            System.arraycopy(out, outPos, b, off + written, n)
            outPos += n
            written += n
        }
        return if (written == 0) -1 else written
    }

    override fun available(): Int = out.size - outPos

    override fun close() {
        source.close()
    }

    /** Makes output ready. Returns false at the end of the stream. */
    @Throws(IOException::class)
    private fun fill(): Boolean {
        while (outPos >= out.size) {
            if (ended) return false
            nextFrame()
        }
        return true
    }

    /** Reads up to the next flag and sets [out] to the frame to write, which can be empty. */
    private fun nextFrame() {
        out = EMPTY
        outPos = 0
        while (true) {
            if (inPos >= inSize) {
                inSize = source.read(inBuffer, 0, inBuffer.size)
                inPos = 0
                if (inSize <= 0) {
                    inSize = 0
                    ended = true
                    if (bodySize > 0 || oversize) stats.truncated = true
                    return
                }
            }
            val b = inBuffer[inPos++].toInt() and BYTE_MASK
            if (b == QmdlHdlc.FLAG) {
                out = closeFrame()
                return
            }
            if (bodySize < body.size) body[bodySize++] = b.toByte() else oversize = true
        }
    }

    /** Checks the frame read so far and returns its new bytes, or nothing when it is removed. */
    private fun closeFrame(): ByteArray {
        val size = bodySize
        val tooLong = oversize
        bodySize = 0
        oversize = false
        // Two flags in a row (or a leading flag) mark no frame.
        if (size == 0 && !tooLong) return EMPTY
        if (tooLong) {
            stats.malformed.incrementAndGet()
            return EMPTY
        }
        return when (val frame = QmdlHdlc.unframe(body, size)) {
            QmdlHdlc.Unframed.Malformed -> EMPTY.also { stats.malformed.incrementAndGet() }
            QmdlHdlc.Unframed.BadCrc -> EMPTY.also { stats.badCrc.incrementAndGet() }
            is QmdlHdlc.Unframed.Packet -> if (policy.identifierBearing(frame.packet)) {
                stats.removed.incrementAndGet()
                EMPTY
            } else {
                stats.kept.incrementAndGet()
                QmdlHdlc.frame(frame.packet)
            }
        }
    }

    companion object {
        /** The longest escaped frame body. DIAG packets are far shorter. */
        const val DEFAULT_MAX_FRAME_BYTES: Int = 64 * 1024
        const val MIN_FRAME_BYTES: Int = 16
        const val HARD_MAX_FRAME_BYTES: Int = 4 * 1024 * 1024
        private const val IN_BUFFER_BYTES = 64 * 1024
        private const val BYTE_MASK = 0xFF
        private val EMPTY = ByteArray(0)
    }
}
