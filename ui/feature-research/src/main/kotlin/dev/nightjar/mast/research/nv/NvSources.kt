package dev.nightjar.mast.research.nv

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.Locale

/** One item in an EFS2 directory. */
data class EfsEntry(val name: String, val path: String, val isDirectory: Boolean, val size: Long?)

/**
 * Reads the modem EFS2 tree through the bridge (OPENDIR, READDIR and file reads). The bridge
 * client binds it. It has no write call.
 */
interface EfsReader {
    /**
     * The items in [path]. Throws when the bridge cannot read the directory: [EfsReadException]
     * when the reason is known.
     */
    suspend fun list(path: String): List<EfsEntry>

    /**
     * At most [maxBytes] bytes of the file at [path]. Throws when the bridge cannot read it:
     * [EfsReadException] when the reason is known.
     */
    suspend fun read(path: String, maxBytes: Int): ByteArray
}

/** Why an EFS2 read failed. The explorer shows one message for each reason. */
enum class EfsFailure {
    /** The bridge allow-list does not let NightJar read the path. Nothing went to the modem. */
    NOT_ALLOWED,

    /** The bridge or the modem did not answer in time, or the bridge is not connected. */
    NO_ANSWER,

    /** This phone or its backend has no modem file reads. */
    NOT_SUPPORTED,

    /** The path does not exist on the modem. */
    NOT_FOUND,

    /** The modem answered with an error code. */
    MODEM_REFUSED,

    /** Any other failure, for example a reply that is not valid. */
    FAILED,
}

/** An EFS2 read failed for a known [failure]. */
class EfsReadException(val failure: EfsFailure, message: String) : java.io.IOException(message)

/** How the profile decodes an NV item. All numbers are little endian. */
enum class NvEncoding { U8, U16, U32, I32, BITMASK, ASCII }

/** What the device profile says about one EFS path. */
data class NvPolicy(val allowListed: Boolean, val encoding: NvEncoding?, val label: String?)

/** The NV rules of the device profile (`nv_allowlist`, encodings). The profile module binds it. */
interface ProfileNvRules {
    fun policy(path: String): NvPolicy
}

/** Records each research read in the research audit table. The store module binds it. */
interface ResearchAuditLog {
    /**
     * Records one action of [tool] on [target]. The research tools in this version only read, so
     * [isWrite] is always false.
     */
    suspend fun record(tool: String, target: String, isWrite: Boolean = false)
}

/** Decodes NV bytes and formats hex. */
object NvFormat {
    /** The longest path the explorer accepts. */
    const val MAX_PATH: Int = 512

    /** True for an absolute path with no `..` part, no empty part and no control character. */
    fun isSafePath(path: String): Boolean =
        path.startsWith("/") &&
            path.length <= MAX_PATH &&
            path.none { it.isISOControl() } &&
            path.split('/').drop(1).let { parts -> parts.all { it != ".." && it != "." } && parts.dropLast(1).none { it.isEmpty() } }

    /** The parent of [path], or null for the root. */
    fun parent(path: String): String? {
        if (path == "/") return null
        val trimmed = path.trimEnd('/')
        val cut = trimmed.lastIndexOf('/')
        return if (cut <= 0) "/" else trimmed.substring(0, cut)
    }

    fun child(dir: String, name: String): String = if (dir.endsWith("/")) "$dir$name" else "$dir/$name"

    /**
     * Rows of [rowBytes] bytes (16 by default): offset, hex and printable ASCII. A row is
     * `4 * rowBytes + 7` characters wide, so a narrow screen asks for a shorter row.
     */
    fun hexDump(bytes: ByteArray, maxBytes: Int = MAX_DUMP_BYTES, rowBytes: Int = ROW): List<String> {
        val row = rowBytes.coerceIn(1, ROW)
        val shown = bytes.copyOf(minOf(bytes.size, maxBytes))
        return shown.toList().chunked(row).mapIndexed { rowIndex, chunk ->
            val hex = chunk.joinToString(" ") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }.padEnd(row * 3 - 1)
            val ascii = chunk.joinToString("") { b -> (b.toInt() and 0xFF).let { if (it in PRINTABLE) it.toChar().toString() else "." } }
            "%04X  %s  %s".format(Locale.ROOT, rowIndex * row, hex, ascii)
        }
    }

    /** The decoded value of [bytes] for [encoding], or null when the bytes are too short. */
    fun decode(bytes: ByteArray, encoding: NvEncoding): String? = when (encoding) {
        NvEncoding.U8 -> bytes.getOrNull(0)?.let { (it.toInt() and 0xFF).toString() }
        NvEncoding.U16 -> le(bytes, 2)?.toString()
        NvEncoding.U32 -> le(bytes, 4)?.toString()
        NvEncoding.I32 -> le(bytes, 4)?.toInt()?.toString()
        NvEncoding.BITMASK -> if (bytes.isEmpty()) null else bits(bytes)
        NvEncoding.ASCII -> bytes.takeWhile { it != 0.toByte() }
            .map { (it.toInt() and 0xFF).let { c -> if (c in PRINTABLE) c.toChar() else '.' } }
            .joinToString("")
    }

    private fun le(bytes: ByteArray, size: Int): Long? {
        if (bytes.size < size) return null
        var value = 0L
        for (i in size - 1 downTo 0) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
        return value
    }

    /** The set bit numbers, least significant bit of the first byte is bit 0. */
    private fun bits(bytes: ByteArray): String {
        val set = ArrayList<Int>()
        bytes.forEachIndexed { index, b ->
            for (bit in 0 until 8) if ((b.toInt() ushr bit) and 1 == 1) set += index * 8 + bit
        }
        return if (set.isEmpty()) "-" else set.joinToString(", ")
    }

    private const val ROW = 16
    private val PRINTABLE = 0x20..0x7E

    /** The most bytes the hex view shows. */
    const val MAX_DUMP_BYTES: Int = 4_096
}

/** The NV explorer sources. Until other modules bind them, the explorer says "Not available yet". */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class NvSourcesModule {
    @BindsOptionalOf
    abstract fun efs(): EfsReader

    @BindsOptionalOf
    abstract fun rules(): ProfileNvRules

    @BindsOptionalOf
    abstract fun audit(): ResearchAuditLog
}
