package dev.nightjar.mast.app.wiring.ringrecovery

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.replay.rescore.RescoreLog
import dev.nightjar.mast.replay.rescore.RescoreRunner
import dev.nightjar.mast.replay.rescore.RescoredBy
import dev.nightjar.mast.store.recovery.RescoreRequest
import java.io.File
import java.io.IOException

/**
 * The recovery's re-score request over the [RescoreRunner]: it scores the stored events of the
 * range again through the replay assembly and writes the result at once. A failure is thrown, so the
 * recovery can report that the re-check did not run.
 */
class ReplayRescoreRequest(private val runner: RescoreRunner) : RescoreRequest {
    override suspend fun rescore(fromMs: Long, toMs: Long) {
        runner.run(fromMs, toMs)
    }
}

/**
 * Keeps which analyzer versions re-scored which incident, one line each, in a small file of the
 * app. The incident model has no field for it. When the file passes [maxBytes], the oldest half is
 * dropped. A write that fails is reported to the [Rescorer], which counts the incident as not logged.
 */
class FileRescoreLog(private val file: File, private val maxBytes: Long = MAX_BYTES) : RescoreLog {

    private val lock = Any()

    override suspend fun record(incident: IncidentId, by: RescoredBy) {
        val line = "${incident.value},${by.atMs},${by.analyzers.joinToString("+")}\n"
        synchronized(lock) {
            try {
                if (file.length() > maxBytes) trim()
                file.appendText(line)
            } catch (e: IOException) {
                throw IOException("the rescore log is not writable", e)
            }
        }
    }

    private fun trim() {
        val lines = file.readLines()
        file.writeText(lines.drop(lines.size / 2).joinToString("\n", postfix = "\n"))
    }

    companion object {
        const val MAX_BYTES: Long = 256L * 1024L
    }
}
