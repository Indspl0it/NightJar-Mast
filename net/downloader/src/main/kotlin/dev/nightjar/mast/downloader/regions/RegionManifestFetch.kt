package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.downloader.audit.AuditedRequests
import dev.nightjar.mast.downloader.audit.RequestBlockedException
import dev.nightjar.mast.downloader.http.HeaderPolicy
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.model.ManifestJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.Buffer
import java.io.File
import java.io.IOException
import java.security.PublicKey

/** Why a manifest fetch did not give a new manifest. */
public enum class ManifestFetchFailure {
    /** The allow-list has no manifest host (the owner has not set one), or the auditor blocked the request. */
    NotAllowed,

    /** The network failed. */
    Network,

    /** The host answered with an error status. */
    Server,

    /** The manifest or its signature is larger than the limit. */
    TooLarge,

    /** The manifest did not pass the signature check or a limit. It is ignored whole. */
    Invalid,

    /** The signed manifest is older than the stored one. A replay of an old manifest is refused. */
    Stale,

    /** The manifest could not be stored. */
    Storage,
}

/** The end of one [RegionManifestFetch.fetch]. */
public sealed interface ManifestFetchResult {
    /** A newer manifest passed every check and is stored. */
    public data class Updated(val manifest: RegionManifest) : ManifestFetchResult

    /** The host answered 304: the stored manifest is current. */
    public data object NotModified : ManifestFetchResult

    public data class Failed(val reason: ManifestFetchFailure, val problem: ManifestProblem? = null) : ManifestFetchResult
}

/**
 * Reads the signed manifest from the host, and the stored copy from the phone.
 *
 * A fetch is one conditional GET of the manifest (`If-None-Match` with the tag of the stored copy),
 * and, when the manifest changed, one GET of its signature. Nothing is stored until the signature and
 * every limit pass, so a bad manifest never replaces a good one. A manifest with an older build than
 * the stored one is refused. There is no retry: the next event tries again.
 */
public class RegionManifestFetch(
    private val client: OkHttpClient,
    private val urls: JobUrls,
    private val files: RegionFiles,
    private val key: PublicKey?,
    /** Writes the request log rows of the requests that ended. */
    private val flushLog: suspend () -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = { NjLog.i(TAG, it) },
) {

    /** The stored manifest, checked again against the signature, or null when there is none or it is not valid. */
    public fun loadStored(): RegionManifest? {
        val manifest = files.manifestFile.takeIf { it.isFile && it.length() <= RegionManifest.MAX_MANIFEST_BYTES }
        val signature = files.signatureFile.takeIf { it.isFile && it.length() <= RegionManifest.SIGNATURE_BYTES }
        if (manifest == null || signature == null) return null
        return try {
            (RegionManifest.parse(manifest.readBytes(), signature.readBytes(), key) as? ManifestResult.Valid)?.manifest
        } catch (e: IOException) {
            null
        }
    }

    /** One try to get a newer manifest. [stored] is the manifest that the phone holds now, or null. */
    public suspend fun fetch(stored: RegionManifest?): ManifestFetchResult {
        val manifestTarget = urls.targetsFor(ManifestJob.MANIFEST).firstOrNull()
        val signatureTarget = urls.targetsFor(ManifestJob.SIGNATURE).firstOrNull()
        if (manifestTarget == null || signatureTarget == null) {
            return ManifestFetchResult.Failed(ManifestFetchFailure.NotAllowed)
        }
        return try {
            withContext(io) {
                val etag = if (stored != null) storedEtag() else null
                val manifestBytes = when (val got = get(AuditedRequests.forTarget(manifestTarget, ifNoneMatchEtag = etag), RegionManifest.MAX_MANIFEST_BYTES)) {
                    is Got.NotModified -> return@withContext ManifestFetchResult.NotModified
                    is Got.Failure -> return@withContext ManifestFetchResult.Failed(got.reason)
                    is Got.Body -> got
                }
                val signatureBytes = when (val got = get(AuditedRequests.forTarget(signatureTarget), RegionManifest.SIGNATURE_BYTES)) {
                    is Got.NotModified -> return@withContext ManifestFetchResult.Failed(ManifestFetchFailure.Server)
                    is Got.Failure -> return@withContext ManifestFetchResult.Failed(got.reason)
                    is Got.Body -> got
                }
                accept(manifestBytes, signatureBytes, stored)
            }
        } catch (e: RequestBlockedException) {
            log("Manifest request blocked: ${e.reason}")
            ManifestFetchResult.Failed(ManifestFetchFailure.NotAllowed)
        } catch (e: IOException) {
            log("Manifest request failed: network")
            ManifestFetchResult.Failed(ManifestFetchFailure.Network)
        } finally {
            withContext(NonCancellable) { flushLog() }
        }
    }

    private fun accept(manifest: Got.Body, signature: Got.Body, stored: RegionManifest?): ManifestFetchResult {
        val parsed = RegionManifest.parse(manifest.bytes, signature.bytes, key)
        if (parsed is ManifestResult.Invalid) {
            log("Manifest refused: ${parsed.problem}")
            return ManifestFetchResult.Failed(ManifestFetchFailure.Invalid, parsed.problem)
        }
        val fresh = (parsed as ManifestResult.Valid).manifest
        val storedBuild = stored?.build?.toLongOrNull()
        val freshBuild = fresh.build.toLongOrNull()
        if (storedBuild != null && freshBuild != null && freshBuild < storedBuild) {
            log("Manifest refused: older than the stored one")
            return ManifestFetchResult.Failed(ManifestFetchFailure.Stale)
        }
        return try {
            store(manifest.bytes, signature.bytes, manifest.etag)
            ManifestFetchResult.Updated(fresh)
        } catch (e: IOException) {
            ManifestFetchResult.Failed(ManifestFetchFailure.Storage)
        }
    }

    /** The files change as a pair: each is written to a temporary name and moved, the signature last. */
    private fun store(manifest: ByteArray, signature: ByteArray, etag: String?) {
        replace(files.manifestFile, manifest)
        replace(files.signatureFile, signature)
        if (etag != null) replace(files.manifestEtagFile, etag.toByteArray(Charsets.US_ASCII)) else files.manifestEtagFile.delete()
    }

    private fun replace(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeBytes(bytes)
        files.commit(temp, target)
    }

    private fun storedEtag(): String? = try {
        files.manifestEtagFile.takeIf { it.isFile && it.length() <= HeaderPolicy.MAX_ETAG_LENGTH }
            ?.readText(Charsets.US_ASCII)?.trim()?.takeIf { HeaderPolicy.ETAG.matches(it) }
    } catch (e: IOException) {
        null
    }

    private sealed interface Got {
        data object NotModified : Got
        class Body(val bytes: ByteArray, val etag: String?) : Got
        class Failure(val reason: ManifestFetchFailure) : Got
    }

    /** One GET. The body is read to [limit] bytes at most: a longer body is a failure, never kept. */
    private suspend fun get(request: okhttp3.Request, limit: Int): Got =
        cancellableCall(client, io, request) { response ->
            when {
                response.code == HTTP_NOT_MODIFIED -> Got.NotModified
                response.code != HTTP_OK -> Got.Failure(ManifestFetchFailure.Server)
                else -> {
                    val bytes = readCapped(response.body, limit)
                    if (bytes == null) {
                        Got.Failure(ManifestFetchFailure.TooLarge)
                    } else {
                        Got.Body(bytes, response.header("ETag")?.takeIf { HeaderPolicy.ETAG.matches(it) })
                    }
                }
            }
        }

    private fun readCapped(body: ResponseBody, limit: Int): ByteArray? {
        val buffer = Buffer()
        val source = body.source()
        while (buffer.size <= limit) {
            if (source.read(buffer, READ_BYTES) < 0) return buffer.readByteArray()
        }
        return null
    }

    private companion object {
        const val TAG = "NjManifestFetch"
        const val HTTP_OK = 200
        const val HTTP_NOT_MODIFIED = 304
        const val READ_BYTES = 8192L
    }
}
