package dev.nightjar.mast.recorder.runtime

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The last sign of life of the recorder.
 *
 * @property bootId the boot ID at writing, or null when it could not be read.
 * @property wallMs the wall-clock time of writing.
 * @property elapsedMs the elapsed-realtime time of writing, on the clock of that boot.
 * @property stopped true when monitoring went off normally. A heartbeat that is not stopped and
 *   is found at the next start means the recorder did not stop normally.
 */
data class Heartbeat(val bootId: String?, val wallMs: Long, val elapsedMs: Long, val stopped: Boolean)

/** The result of reading the heartbeat file. */
sealed interface HeartbeatRead {
    /** There is no heartbeat file: the recorder never ran, or the app data was cleared. */
    data object Missing : HeartbeatRead

    /** The file exists but cannot be read or has no valid heartbeat. */
    data object Unreadable : HeartbeatRead

    /** A valid heartbeat. */
    data class Found(val heartbeat: Heartbeat) : HeartbeatRead
}

/** Where the recorder keeps its heartbeat. */
interface HeartbeatStore {
    /** Reads the heartbeat. Never throws. */
    fun read(): HeartbeatRead

    /** Writes [heartbeat] in place of the previous one. Throws [IOException] when it fails. */
    fun write(heartbeat: Heartbeat)
}

/** The text form of a heartbeat. */
object HeartbeatCodec {
    private const val HEADER = "nightjar-recorder-heartbeat 1"
    private const val NO_BOOT_ID = "-"

    /** The maximum size of a valid heartbeat file. */
    const val MAX_BYTES: Int = 512

    fun encode(heartbeat: Heartbeat): String = buildString {
        append(HEADER).append('\n')
        append("boot=").append(heartbeat.bootId?.let(FileBootIdSource::parse) ?: NO_BOOT_ID).append('\n')
        append("wall_ms=").append(heartbeat.wallMs).append('\n')
        append("elapsed_ms=").append(heartbeat.elapsedMs).append('\n')
        append("stopped=").append(if (heartbeat.stopped) 1 else 0).append('\n')
    }

    /** The heartbeat in [text], or null when [text] is not a valid heartbeat. */
    fun decode(text: String): Heartbeat? {
        val lines = text.split('\n')
        if (lines.size != EXPECTED_LINES || lines.last().isNotEmpty() || lines.first() != HEADER) return null
        val boot = value(lines[1], "boot") ?: return null
        val wallMs = value(lines[2], "wall_ms")?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val elapsedMs = value(lines[3], "elapsed_ms")?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val stopped = when (value(lines[4], "stopped")) {
            "0" -> false
            "1" -> true
            else -> return null
        }
        val bootId = if (boot == NO_BOOT_ID) null else FileBootIdSource.parse(boot) ?: return null
        return Heartbeat(bootId, wallMs, elapsedMs, stopped)
    }

    private fun value(line: String, key: String): String? = line.removePrefix("$key=").takeIf { it != line }

    // Header, four values and the empty text after the last line end.
    private const val EXPECTED_LINES = 6
}

/**
 * Keeps the heartbeat in a file in the app's no-backup folder, so it never leaves the phone in a
 * backup. Each write goes to a temporary file first and then replaces the heartbeat file in one
 * step, so a crash during a write never leaves a half-written heartbeat.
 *
 * @param dir the folder, for example `File(context.noBackupFilesDir, "recorder")`.
 */
class FileHeartbeatStore(private val dir: File) : HeartbeatStore {
    private val file = File(dir, FILE_NAME)
    private val temp = File(dir, "$FILE_NAME.tmp")

    override fun read(): HeartbeatRead {
        return try {
            if (!file.exists()) return HeartbeatRead.Missing
            val bytes = file.inputStream().use { it.readNBytes(HeartbeatCodec.MAX_BYTES + 1) }
            if (bytes.size > HeartbeatCodec.MAX_BYTES) return HeartbeatRead.Unreadable
            HeartbeatCodec.decode(String(bytes, Charsets.US_ASCII))?.let { HeartbeatRead.Found(it) }
                ?: HeartbeatRead.Unreadable
        } catch (e: IOException) {
            HeartbeatRead.Unreadable
        } catch (e: SecurityException) {
            HeartbeatRead.Unreadable
        }
    }

    override fun write(heartbeat: Heartbeat) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Cannot make the heartbeat folder.")
        }
        temp.writeText(HeartbeatCodec.encode(heartbeat), Charsets.US_ASCII)
        val from = temp.toPath()
        val to = file.toPath()
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        /** The name of the heartbeat file. */
        const val FILE_NAME: String = "heartbeat"
    }
}
