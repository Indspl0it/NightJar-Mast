package dev.nightjar.mast.backend.bridgeclient.ipc

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Keeps the resume point of the event stream (the first ring sequence number that the client
 * still needs) across app processes, so that a restarted app resumes without duplicates.
 */
interface CursorStore {
    /** The stored resume point, or null when none is stored or the stored value is not valid. */
    fun load(): Long?

    /**
     * Stores the resume point. Returns false when the write failed. The old value then stays.
     */
    fun save(nextSeq: Long): Boolean

    companion object {
        /** Stores nothing. The client then starts each process without a resume point. */
        val NONE: CursorStore = object : CursorStore {
            override fun load(): Long? = null

            override fun save(nextSeq: Long): Boolean = true
        }
    }
}

/**
 * Keeps the resume point in one small text file.
 *
 * The client saves after every event batch, which can be 20 times a second. So the file stays
 * open and each save overwrites the same bytes in place: one small write, no temporary file and no
 * rename. The number has a fixed width (leading zeros), so a new value always covers the old one
 * and the file never needs a cut. One write call is whole for a reader, also when the app process
 * dies. Nothing is forced to storage, so a power loss can keep an older value: the client then gets
 * some events again after the restart.
 */
class FileCursorStore(private val file: File) : CursorStore, Closeable {

    private val lock = Any()
    private var handle: RandomAccessFile? = null

    override fun load(): Long? = try {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) {
            null
        } else {
            file.readText(Charsets.US_ASCII).trim().toLongOrNull()?.takeIf { it >= 0L }
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    override fun save(nextSeq: Long): Boolean {
        if (nextSeq < 0L) return false
        val bytes = nextSeq.toString().padStart(WIDTH, '0').plus('\n').toByteArray(Charsets.US_ASCII)
        return synchronized(lock) {
            try {
                val open = handle ?: RandomAccessFile(file, "rw").also { handle = it }
                open.seek(0L)
                open.write(bytes)
                true
            } catch (_: IOException) {
                // A broken handle is dropped. The next save opens the file again.
                closeHandle()
                false
            } catch (_: SecurityException) {
                closeHandle()
                false
            }
        }
    }

    /** Closes the file. A later save opens it again. */
    override fun close() {
        synchronized(lock) { closeHandle() }
    }

    private fun closeHandle() {
        val open = handle ?: return
        handle = null
        try {
            open.close()
        } catch (_: IOException) {
            // Nothing is left to free.
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 32L

        /** Digits of the largest `Long`. */
        const val WIDTH = 19
    }
}
