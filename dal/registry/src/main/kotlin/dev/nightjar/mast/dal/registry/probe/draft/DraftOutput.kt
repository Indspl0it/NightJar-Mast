package dev.nightjar.mast.dal.registry.probe.draft

import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.bool
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.num
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.obj
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.str
import dev.nightjar.mast.dal.registry.probe.draft.DraftJson.strings
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes the draft and its status into [dir], for the host CLI to pull.
 *
 * - [STATUS_FILE] holds `{"state": "running" | "done" | "failed", ...}`. The CLI waits for `done`
 *   or `failed`.
 * - [DRAFT_FILE] holds the draft document. It exists only while the status is `done`: a new run
 *   deletes it first, so the CLI never pulls the draft of an older run.
 * - Each file is written to a temporary file, synced to the disk and then renamed, so a reader
 *   sees the old or the new file, never a part. A crash during a run leaves the status `running`
 *   with its start time, which the CLI reports as a stopped run.
 *
 * File names are fixed. The service never takes a path from the caller.
 */
class DraftOutput(private val dir: File) {
    val draftFile: File get() = File(dir, DRAFT_FILE)
    val statusFile: File get() = File(dir, STATUS_FILE)

    /** Marks a new run and removes the draft of the last run. */
    @Throws(IOException::class)
    fun markRunning(startedAtMs: Long) {
        ensureDir()
        val status = obj("state" to str(STATE_RUNNING), "started_at_ms" to num(startedAtMs))
        writeAtomic(statusFile, DraftJson.write(status))
        if (draftFile.exists() && !draftFile.delete()) throw IOException("cannot remove the old draft")
    }

    /** Writes the draft, then the status `done`. */
    @Throws(IOException::class)
    fun writeDone(result: DraftResult) {
        ensureDir()
        writeAtomic(draftFile, result.json)
        val status = obj(
            "state" to str(STATE_DONE),
            "profile" to str(result.profileId),
            "bridge_trusted" to bool(result.bridgeTrusted),
            "warnings" to strings(result.warnings.map { it.key }),
        )
        writeAtomic(statusFile, DraftJson.write(status))
    }

    /** Writes the status `failed` with a short [reason] key. Never throws. */
    fun writeFailed(reason: String): Boolean = try {
        ensureDir()
        if (draftFile.exists()) draftFile.delete()
        val status = obj("state" to str(STATE_FAILED), "reason" to str(cleanReason(reason)))
        writeAtomic(statusFile, DraftJson.write(status))
        true
    } catch (e: IOException) {
        false
    }

    private fun ensureDir() {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create $dir")
    }

    private fun writeAtomic(target: File, text: String) {
        val temp = File(dir, target.name + TEMP_SUFFIX)
        FileOutputStream(temp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        // Replaces the old file in one step. File.renameTo does not replace an existing file on
        // every file system, so a second write could fail.
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: IOException) {
            temp.delete()
            throw IOException("cannot rename ${temp.name} to ${target.name}", e)
        } catch (e: UnsupportedOperationException) {
            temp.delete()
            throw IOException("cannot rename ${temp.name} to ${target.name}", e)
        }
    }

    companion object {
        const val DRAFT_FILE: String = "draft.json"
        const val STATUS_FILE: String = "draft-status.json"
        const val STATE_RUNNING: String = "running"
        const val STATE_DONE: String = "done"
        const val STATE_FAILED: String = "failed"
        private const val TEMP_SUFFIX: String = ".tmp"
        private const val MAX_REASON_CHARS: Int = 64

        /** A reason key: lower case letters, digits and `_`, at most 64 characters. */
        fun cleanReason(reason: String): String {
            val key = reason.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '_' }
                .joinToString("").trim('_').take(MAX_REASON_CHARS)
            return key.ifEmpty { "unknown" }
        }
    }
}
