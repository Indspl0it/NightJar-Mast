package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.downloader.audit.AuditedRequests
import dev.nightjar.mast.downloader.audit.RequestBlockedException
import dev.nightjar.mast.downloader.http.HeaderPolicy
import dev.nightjar.mast.downloader.leak.RunningRegionJobs
import dev.nightjar.mast.downloader.model.DownloadTarget
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.model.RegionFileJob
import dev.nightjar.mast.store.api.MapRegionDao
import dev.nightjar.mast.store.api.MapRegionRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** Why a region download stopped before the file was complete. */
public enum class RegionDownloadFailure {
    /** The allow-list has no host or path for the file, or the request auditor blocked the request. */
    NotAllowed,

    /** The network failed. The partial file stays, and the next event resumes it. */
    Network,

    /** The host answered with an error status, for example 404 when the file is not on the host. */
    Server,

    /** The host answered with a body that does not fit the manifest: another size or a bad range. */
    BadResponse,

    /** The host sent more bytes than the manifest says. */
    TooLarge,

    /** The file could not be written, and the cause is not a full storage. */
    Storage,

    /** The region was removed while its file downloaded. Nothing was kept. */
    Removed,
}

/** The end of one [RegionFileDownload.download]. */
public sealed interface RegionDownloadResult {
    /** The file is complete, its SHA-256 matched, and the row is complete. [replaced] are the older builds that were deleted. */
    public data class Complete(val replaced: List<MapRegionRow>) : RegionDownloadResult

    /** The phone has too little free storage. [bytes] is what the rest of the file needs, more than 0. */
    public data class NeedsStorage(val bytes: Long) : RegionDownloadResult

    /** The SHA-256 did not match. The partial file is deleted and the row waits for a new build. */
    public data object Corrupt : RegionDownloadResult

    public data class Failed(val reason: RegionDownloadFailure) : RegionDownloadResult
}

/**
 * Downloads one region file to a `.part` file with one GET, and makes it the final file when the
 * SHA-256 of the whole file matches the signed manifest.
 *
 * - Resume: a partial file continues with `Range` and `If-Range` (the entity tag of the earlier
 *   response). When the server ignores the range (status 200) or the tag changed, the file starts
 *   again from byte 0 in the same response. Progress is saved by byte count, not by time, and at every stop.
 * - The hash is computed while the bytes arrive. For a resume, the bytes that are already on the phone
 *   are hashed first.
 * - The final name appears by one atomic move, so a half file never has the final name.
 * - The sum of the bytes is checked against the manifest size while it grows: a host cannot fill the storage.
 * - There is no retry. A failure ends the call with a result, and the next event that can change the
 *   outcome (a new fix, an app start, a connection) starts the next try.
 */
public class RegionFileDownload(
    private val client: OkHttpClient,
    private val urls: JobUrls,
    private val store: MapRegionDao,
    private val files: RegionFiles,
    private val running: RunningRegionJobs,
    /** Writes the request log rows of the requests that ended. Runs after the response is closed. */
    private val flushLog: suspend () -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val saveEveryBytes: Long = SAVE_EVERY_BYTES,
    /** Takes one log line: fixed text, enums and counts only. */
    private val log: (String) -> Unit = { NjLog.i(TAG, it) },
) {

    /**
     * Downloads [row]. [onProgress] gets the bytes on the phone and the size of the file, about once
     * for each percent. A cancel leaves the partial file and its saved progress in place.
     */
    public suspend fun download(row: MapRegionRow, onProgress: (Long, Long) -> Unit = { _, _ -> }): RegionDownloadResult {
        val job = RegionFileJob.of(row.id, row.build) ?: return RegionDownloadResult.Failed(RegionDownloadFailure.NotAllowed)
        val target = urls.targetsFor(job).firstOrNull()
            ?: return RegionDownloadResult.Failed(RegionDownloadFailure.NotAllowed)
        val final = files.file(row.id, row.build)
        val part = files.partFile(row.id, row.build)
        if (final == null || part == null || files.prepare(row.id, row.build) == null) {
            return RegionDownloadResult.Failed(RegionDownloadFailure.Storage)
        }
        val token = running.add(job)
        try {
            return withContext(io) { transfer(row, target, final, part, onProgress) }
        } finally {
            running.remove(token)
            withContext(NonCancellable) { flushLog() }
        }
    }

    private suspend fun transfer(
        row: MapRegionRow,
        target: DownloadTarget,
        final: File,
        part: File,
        onProgress: (Long, Long) -> Unit,
    ): RegionDownloadResult {
        val expected = row.bytes
        var resumeFrom = if (part.isFile) part.length() else 0L
        // A partial file that is too long, or one with no entity tag to continue from, starts again.
        if (resumeFrom > expected || (resumeFrom > 0 && row.etag == null)) {
            part.delete()
            resumeFrom = 0L
        }
        if (resumeFrom == expected) return finish(row, part, final, hashOf(part))

        val needed = expected - resumeFrom + expected / EXTRA_FRACTION
        if (files.freeBytes() < needed) return RegionDownloadResult.NeedsStorage(needed)

        val request = AuditedRequests.forTarget(
            target,
            resumeFromByte = resumeFrom,
            ifRangeEtag = if (resumeFrom > 0) row.etag else null,
        )
        return try {
            call(request) { response -> receive(row, response, part, final, resumeFrom, onProgress) }
        } catch (e: RequestBlockedException) {
            log("Region download blocked: ${e.reason}")
            RegionDownloadResult.Failed(RegionDownloadFailure.NotAllowed)
        } catch (e: IOException) {
            if (isStorageFull(e)) {
                RegionDownloadResult.NeedsStorage(needed)
            } else {
                log("Region download stopped: network")
                RegionDownloadResult.Failed(RegionDownloadFailure.Network)
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private suspend fun receive(
        row: MapRegionRow,
        response: Response,
        part: File,
        final: File,
        resumeFrom: Long,
        onProgress: (Long, Long) -> Unit,
    ): RegionDownloadResult {
        val expected = row.bytes
        val resumed: Boolean
        when (response.code) {
            HTTP_PARTIAL -> {
                val range = parseContentRange(response.header("Content-Range"))
                if (resumeFrom == 0L || range == null || range.first != resumeFrom || range.third != expected) {
                    part.delete()
                    return RegionDownloadResult.Failed(RegionDownloadFailure.BadResponse)
                }
                resumed = true
            }

            HTTP_OK -> {
                // The whole file: the server ignored the range, or the entity tag changed. Start again.
                val length = response.body.contentLength()
                if (length >= 0 && length != expected) return RegionDownloadResult.Failed(RegionDownloadFailure.BadResponse)
                resumed = false
            }

            HTTP_RANGE_NOT_SATISFIABLE -> {
                part.delete()
                store.updateProgress(row.id, row.build, 0L, null)
                return RegionDownloadResult.Failed(RegionDownloadFailure.BadResponse)
            }

            else -> return RegionDownloadResult.Failed(RegionDownloadFailure.Server)
        }

        val etag = response.header("ETag")?.takeIf { HeaderPolicy.STRONG_ETAG.matches(it) }
        val digest = MessageDigest.getInstance(HASH)
        var written = 0L
        if (resumed) {
            written = resumeFrom
            hashInto(part, resumeFrom, digest)
        } else if (part.exists() && !part.delete()) {
            return RegionDownloadResult.Failed(RegionDownloadFailure.Storage)
        }

        val stop = reportProgressEvery(expected)
        var lastReported = written
        var sinceSave = 0L
        val buffer = ByteArray(BUFFER_BYTES)
        val outcome: RegionDownloadResult? = try {
            FileOutputStream(part, resumed).use { out ->
                val input = response.body.byteStream()
                var result: RegionDownloadResult? = null
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (written + read > expected) {
                        result = RegionDownloadResult.Failed(RegionDownloadFailure.TooLarge)
                        break
                    }
                    try {
                        out.write(buffer, 0, read)
                    } catch (e: IOException) {
                        throw StorageWriteException(e)
                    }
                    digest.update(buffer, 0, read)
                    written += read
                    sinceSave += read
                    currentCoroutineContext().ensureActive()
                    if (sinceSave >= saveEveryBytes) {
                        out.flush()
                        if (!store.updateProgress(row.id, row.build, written, etag)) {
                            // The user removed the region: stop and keep nothing.
                            result = RegionDownloadResult.Failed(RegionDownloadFailure.Removed)
                            break
                        }
                        sinceSave = 0
                    }
                    if (written - lastReported >= stop) {
                        lastReported = written
                        onProgress(written, expected)
                    }
                }
                result
            }
        } catch (e: StorageWriteException) {
            saveProgress(row, part, etag)
            return if (isStorageFull(e.cause)) {
                RegionDownloadResult.NeedsStorage(expected - written + expected / EXTRA_FRACTION)
            } else {
                RegionDownloadResult.Failed(RegionDownloadFailure.Storage)
            }
        } catch (e: IOException) {
            // The connection broke while the body was read. The part stays and the next event resumes it.
            saveProgress(row, part, etag)
            throw e
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            saveProgress(row, part, etag)
            throw e
        }
        if (outcome != null) {
            part.delete()
            store.updateProgress(row.id, row.build, 0L, null)
            return outcome
        }
        if (written != expected) {
            // The host closed the connection early. Keep what arrived, so the next event resumes it.
            saveProgress(row, part, etag)
            return RegionDownloadResult.Failed(RegionDownloadFailure.Network)
        }
        onProgress(written, expected)
        return finish(row, part, final, hex(digest.digest()))
    }

    private suspend fun saveProgress(row: MapRegionRow, part: File, etag: String?) {
        withContext(NonCancellable) {
            val size = if (part.isFile) part.length() else 0L
            store.updateProgress(row.id, row.build, size, if (size > 0) etag else null)
        }
    }

    /** Compares the hash with the manifest and, on a match, makes the file final and the row complete. */
    private suspend fun finish(row: MapRegionRow, part: File, final: File, sha256: String): RegionDownloadResult {
        if (!sha256.equals(row.sha256, ignoreCase = true)) {
            part.delete()
            store.updateProgress(row.id, row.build, 0L, null)
            store.setState(row.id, row.build, MapRegionRow.STATE_CORRUPT)
            log("Region file did not match its hash")
            return RegionDownloadResult.Corrupt
        }
        try {
            files.commit(part, final)
        } catch (e: IOException) {
            return RegionDownloadResult.Failed(RegionDownloadFailure.Storage)
        }
        val replaced = store.promote(row.id, row.build, clock())
        if (replaced == null) {
            // The user removed the region while its file downloaded. Keep nothing.
            files.delete(row.id, row.build)
            return RegionDownloadResult.Failed(RegionDownloadFailure.Removed)
        }
        replaced.forEach { files.delete(it.id, it.build) }
        return RegionDownloadResult.Complete(replaced)
    }

    private suspend fun <T> call(request: Request, block: suspend (Response) -> T): T =
        cancellableCall(client, io, request, block)

    private fun hashOf(file: File): String {
        val digest = MessageDigest.getInstance(HASH)
        hashInto(file, Long.MAX_VALUE, digest)
        return hex(digest.digest())
    }

    private fun hashInto(file: File, limit: Long, digest: MessageDigest) {
        val buffer = ByteArray(BUFFER_BYTES)
        var left = limit
        file.inputStream().use { input ->
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (read < 0) break
                digest.update(buffer, 0, read)
                left -= read
            }
        }
    }

    private fun reportProgressEvery(total: Long): Long = maxOf(MIN_REPORT_BYTES, total / PERCENT)

    private class StorageWriteException(cause: IOException) : IOException(cause)

    internal companion object {
        const val TAG = "NjRegionDownload"
        const val HASH = "SHA-256"
        const val SAVE_EVERY_BYTES: Long = 8L * 1024 * 1024
        const val MIN_REPORT_BYTES: Long = 64L * 1024
        const val BUFFER_BYTES = 64 * 1024
        const val PERCENT = 100L

        /** Free storage that the file needs on top of its own size: one tenth. */
        const val EXTRA_FRACTION = 10L
        const val HTTP_OK = 200
        const val HTTP_PARTIAL = 206
        const val HTTP_RANGE_NOT_SATISFIABLE = 416

        private val CONTENT_RANGE = Regex("bytes ([0-9]{1,18})-([0-9]{1,18})/([0-9]{1,18})")

        /** The first byte, the last byte and the total of a `Content-Range` value, or null when it is not valid. */
        fun parseContentRange(value: String?): Triple<Long, Long, Long>? {
            val m = value?.let { CONTENT_RANGE.matchEntire(it.trim()) } ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].toLongOrNull() ?: return null
            val total = m.groupValues[3].toLongOrNull() ?: return null
            return if (start <= end && end < total) Triple(start, end, total) else null
        }

        fun isStorageFull(error: Throwable?): Boolean {
            var e = error
            var depth = 0
            while (e != null && depth < MAX_CAUSE_DEPTH) {
                val text = e.message.orEmpty()
                if (text.contains("ENOSPC") || text.contains("No space left", ignoreCase = true)) return true
                e = e.cause
                depth++
            }
            return false
        }

        private const val MAX_CAUSE_DEPTH = 6

        fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (b in bytes) {
                append(HEX[(b.toInt() shr 4) and 0xF])
                append(HEX[b.toInt() and 0xF])
            }
        }

        private const val HEX = "0123456789abcdef"
    }
}

/**
 * Runs [request] on [client] and gives the response to [block], on [io]. A cancel of the coroutine
 * cancels the call, which ends a blocked connect or read at once.
 */
internal suspend fun <T> cancellableCall(
    client: OkHttpClient,
    io: CoroutineDispatcher,
    request: Request,
    block: suspend (Response) -> T,
): T = coroutineScope {
    val call = client.newCall(request)
    val canceller = launch(Dispatchers.Unconfined) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        withContext(io) { call.execute().use { block(it) } }
    } catch (e: java.io.IOException) {
        // A cancel ends the call with an IOException. Report it as the cancel it is, so callers
        // that turn I/O failures into results do not swallow a stop of the worker.
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        canceller.cancel()
    }
}
