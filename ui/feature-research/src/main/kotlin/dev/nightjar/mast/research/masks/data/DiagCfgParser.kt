package dev.nightjar.mast.research.masks.data

/**
 * Reads a DIAG mask `.cfg` file (the `.cfg` templates of OPLUS in `/odm/etc`) into a [DiagMask].
 *
 * The file is a list of HDLC frames: each frame is escaped with 0x7D, ends with 0x7E, and has a
 * CRC-16 before the end. The parser knows three requests and skips the others:
 * - 0x73 log config, operation 3 (set mask): equipment ID, bit count, mask bytes.
 * - 0x7D subcommand 4 (set runtime F3 mask): first SSID, last SSID, then one 32-bit mask per SSID.
 * - 0x82 set event mask: bit count, mask bytes.
 *
 * The file is untrusted. Every length is checked against the frame and against hard limits; a bad
 * frame is skipped and counted, never trusted.
 */
object DiagCfgParser {
    /** The largest file the parser reads. */
    const val MAX_FILE_BYTES: Int = 1 shl 20

    private const val FRAME_END = 0x7E
    private const val ESCAPE = 0x7D
    private const val ESCAPE_XOR = 0x20
    private const val CRC_BYTES = 2
    private const val CMD_LOG_CONFIG = 0x73
    private const val LOG_OP_SET_MASK = 3
    private const val CMD_EXT_MSG = 0x7D
    private const val MSG_SUB_SET_RT = 4
    private const val CMD_EVENT_MASK_SET = 0x82
    private const val MAX_LOG_BITS = 0x1000
    private const val MAX_EVENT_BITS = 0x1000

    /**
     * The result of a parse.
     *
     * @property frames The frames that were read and used.
     * @property skipped The frames that were bad or of an unknown request.
     */
    data class Result(val mask: DiagMask, val frames: Int, val skipped: Int, val tooLarge: Boolean = false)

    fun parse(name: String, bytes: ByteArray): Result {
        if (bytes.size > MAX_FILE_BYTES) return Result(DiagMask(name), 0, 0, tooLarge = true)
        val logs = ArrayList<LogCodeRange>()
        val ssids = ArrayList<SsidRange>()
        val events = ArrayList<EventRange>()
        var used = 0
        var skipped = 0
        frames(bytes).forEach { frame ->
            val body = checked(frame)
            val ok = body != null && when (body.u8(0)) {
                CMD_LOG_CONFIG -> logConfig(body, logs)
                CMD_EXT_MSG -> runtimeMask(body, ssids)
                CMD_EVENT_MASK_SET -> eventMask(body, events)
                else -> false
            }
            if (ok) used++ else skipped++
        }
        return Result(DiagMask(name, logs, ssids, events).normalized(), used, skipped)
    }

    /** Splits [bytes] at frame ends and removes the escapes. An empty frame is dropped. */
    private fun frames(bytes: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var current = java.io.ByteArrayOutputStream()
        var escaped = false
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            when {
                b == FRAME_END -> {
                    if (current.size() > 0) out += current.toByteArray()
                    current = java.io.ByteArrayOutputStream()
                    escaped = false
                }
                escaped -> {
                    current.write(b xor ESCAPE_XOR)
                    escaped = false
                }
                b == ESCAPE -> escaped = true
                else -> current.write(b)
            }
        }
        return out
    }

    /** The frame without its CRC, or null when the CRC is wrong or the frame is too short. */
    private fun checked(frame: ByteArray): ByteArray? {
        if (frame.size <= CRC_BYTES) return null
        val body = frame.copyOfRange(0, frame.size - CRC_BYTES)
        val crc = (frame[frame.size - 2].toInt() and 0xFF) or ((frame[frame.size - 1].toInt() and 0xFF) shl 8)
        return if (crc16(body) == crc) body else null
    }

    private fun logConfig(body: ByteArray, out: MutableList<LogCodeRange>): Boolean {
        // cmd u8, 3 pad bytes, operation u32, equipment u32, bit count u32, mask bytes.
        val op = body.u32(4) ?: return false
        if (op != LOG_OP_SET_MASK.toLong()) return false
        val equipment = body.u32(8) ?: return false
        val bits = body.u32(12) ?: return false
        if (equipment > 0xF || bits > MAX_LOG_BITS) return false
        val maskStart = 16
        val needed = ((bits + 7) / 8).toInt()
        if (body.size - maskStart < needed) return false
        val base = equipment.toInt() shl LogCodeRange.ITEM_BITS
        bitRuns(body, maskStart, bits.toInt()).forEach { (first, last) ->
            out += LogCodeRange(base or first, base or last)
        }
        return true
    }

    private fun runtimeMask(body: ByteArray, out: MutableList<SsidRange>): Boolean {
        // cmd u8, subcommand u8, first u16, last u16, pad u16, then u32 per SSID.
        if (body.u8(1) != MSG_SUB_SET_RT) return false
        val first = body.u16(2) ?: return false
        val last = body.u16(4) ?: return false
        if (first > last || last - first >= SsidRange.MAX_SPAN) return false
        val count = last - first + 1
        val start = 8
        if (body.size - start < count * 4) return false
        for (index in 0 until count) {
            val levels = ((body.u32(start + index * 4) ?: return false) and SsidRange.ALL_LEVELS.toLong()).toInt()
            if (levels != 0) out += SsidRange(first + index, first + index, levels)
        }
        return true
    }

    private fun eventMask(body: ByteArray, out: MutableList<EventRange>): Boolean {
        // cmd u8, pad u8, bit count u16, mask bytes.
        val bits = body.u16(2) ?: return false
        if (bits > MAX_EVENT_BITS) return false
        val start = 4
        if (body.size - start < (bits + 7) / 8) return false
        bitRuns(body, start, bits).forEach { (first, last) -> out += EventRange(first, last) }
        return true
    }

    /** The runs of set bits in [bits] bits from [offset], least significant bit first. */
    private fun bitRuns(body: ByteArray, offset: Int, bits: Int): List<Pair<Int, Int>> {
        val runs = ArrayList<Pair<Int, Int>>()
        var runStart = -1
        for (bit in 0 until bits) {
            val set = (body.u8(offset + bit / 8) ushr (bit % 8)) and 1 == 1
            if (set && runStart < 0) runStart = bit
            if (!set && runStart >= 0) {
                runs += runStart to bit - 1
                runStart = -1
            }
        }
        if (runStart >= 0) runs += runStart to bits - 1
        return runs
    }

    /** The CRC-16 of DIAG HDLC frames (CRC-16/X-25). */
    fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (raw in data) {
            crc = crc xor (raw.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1 }
        }
        return crc.inv() and 0xFFFF
    }

    private fun ByteArray.u8(index: Int): Int = if (index in indices) this[index].toInt() and 0xFF else -1

    private fun ByteArray.u16(index: Int): Int? =
        if (index >= 0 && index + 1 < size) u8(index) or (u8(index + 1) shl 8) else null

    private fun ByteArray.u32(index: Int): Long? =
        if (index >= 0 && index + 3 < size) {
            (u8(index).toLong()) or (u8(index + 1).toLong() shl 8) or
                (u8(index + 2).toLong() shl 16) or (u8(index + 3).toLong() shl 24)
        } else {
            null
        }
}
