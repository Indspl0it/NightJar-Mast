package dev.nightjar.mast.store.export.pcap

import dev.nightjar.mast.store.export.qmdl.QmdlHdlc
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reads the DIAG packets of a QMDL stream: HDLC frames that each end with a 0x7E flag.
 *
 * - An empty frame (two flags in a row) is skipped and not counted.
 * - A frame with a bad CRC, a frame that is too short or ends in an escape, and a frame longer than
 *   [maxFrameBytes] are skipped and counted in [stats]. A frame that is too long is dropped up to
 *   its next flag, so the memory use stays at one frame.
 * - Bytes after the last flag are a cut frame. They are skipped and [PcapStats.truncated] is set.
 *
 * The reader does not close [source].
 */
internal class HdlcPacketReader(
    source: InputStream,
    private val stats: PcapStats,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
) {
    private val input = if (source is BufferedInputStream) source else BufferedInputStream(source, BUFFER_BYTES)
    private val frame = ByteArrayOutputStream()
    private var tooLong = false
    private var ended = false

    init {
        require(maxFrameBytes in MIN_FRAME_BYTES..HARD_MAX_FRAME_BYTES) { "The frame limit is out of range: $maxFrameBytes" }
    }

    /** The next valid packet without its CRC, or null at the end of the stream. */
    fun next(): ByteArray? {
        while (!ended) {
            val b = input.read()
            if (b < 0) {
                ended = true
                if (frame.size() > 0 || tooLong) stats.truncated = true
                frame.reset()
                tooLong = false
                return null
            }
            if (b != QmdlHdlc.FLAG) {
                if (tooLong) continue
                if (frame.size() >= maxFrameBytes) {
                    tooLong = true
                    frame.reset()
                    continue
                }
                frame.write(b)
                continue
            }
            val packet = closeFrame()
            if (packet != null) return packet
        }
        return null
    }

    private fun closeFrame(): ByteArray? {
        if (tooLong) {
            tooLong = false
            stats.malformedFrames++
            return null
        }
        if (frame.size() == 0) return null
        val body = frame.toByteArray()
        frame.reset()
        return when (val result = QmdlHdlc.unframe(body)) {
            is QmdlHdlc.Unframed.Packet -> result.packet
            QmdlHdlc.Unframed.BadCrc -> {
                stats.badCrcFrames++
                null
            }
            QmdlHdlc.Unframed.Malformed -> {
                stats.malformedFrames++
                null
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES: Int = 64 * 1024
        const val MIN_FRAME_BYTES: Int = 16
        const val HARD_MAX_FRAME_BYTES: Int = 4 * 1024 * 1024
        private const val BUFFER_BYTES = 64 * 1024
    }
}
