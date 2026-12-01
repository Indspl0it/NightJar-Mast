package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.DownloadRefuseReason
import dev.nightjar.mast.core.api.service.platform.DownloadRequest
import dev.nightjar.mast.core.api.service.platform.DownloadResult
import dev.nightjar.mast.core.api.service.platform.Downloader
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.Locale

/**
 * What the fake server answers for one address.
 */
public sealed interface FakeResponse {
    /** A 200 response with [body]. */
    public class Body(body: ByteArray) : FakeResponse {
        private val bytes = body.copyOf()

        /** A copy of the body. */
        public val body: ByteArray
            get() = bytes.copyOf()
    }

    /** An HTTP error status. */
    public data class Status(public val code: Int) : FakeResponse

    /** No response: the connection failed. */
    public data class NetworkError(public val error: String = "connection failed") : FakeResponse
}

/**
 * An in-memory [Downloader] that keeps the downloader contract.
 *
 * Checks, in order, before any "connection":
 * 1. The address must parse as `https://host/...`, else [DownloadRefuseReason.NOT_HTTPS].
 * 2. The host, in lower case, must be in [allowList] exactly (no subdomain match), else
 *    [DownloadRefuseReason.HOST_NOT_ALLOWED].
 * 3. [downloadsAllowed] must be true, else [DownloadRefuseReason.NOT_ALLOWED_NOW].
 *
 * Each refused request adds a log entry with its blocked reason and opens no connection
 * ([connections] does not change). A request that passes the checks counts as one connection and
 * adds a log entry with its status, also when it fails. An address without a [respond] entry
 * answers 404.
 *
 * A response larger than [DownloadRequest.maxBytes] or with another SHA-256 than
 * [DownloadRequest.expectedSha256] fails and leaves the destination unchanged. A good response is
 * written to a temporary file next to the destination and then moved into place.
 *
 * The log keeps the newest [MAX_LOG] entries. [log] emits the kept entries and then each new one.
 *
 * @param allowed The allowed host names. They are stored in lower case.
 * @param clock The time of the log entries.
 */
public class FakeDownloader(
    allowed: Set<String>,
    private val clock: Clock = FakeClock(),
) : Downloader {
    private val lock = Any()
    private val hosts: Set<String> = allowed.map { it.lowercase(Locale.ROOT) }.toSet()
    private val responses = HashMap<String, FakeResponse>()
    private val entries = MutableStateFlow<List<Pair<Long, DownloadLogEntry>>>(emptyList())
    private var nextLogId = 1L
    private var connectionCount = 0

    init {
        require(hosts.none { it.isBlank() }) { "An allowed host cannot be blank" }
    }

    /** False to model "downloads off" or "Wi-Fi only while on mobile data". */
    @Volatile public var downloadsAllowed: Boolean = true

    /** The number of requests that opened a connection. */
    public val connections: Int
        get() = synchronized(lock) { connectionCount }

    /** The kept log entries, oldest first, without a store call. */
    public val logEntries: List<DownloadLogEntry>
        get() = entries.value.map { it.second }

    /** Sets the answer for [url]. */
    public fun respond(url: String, response: FakeResponse) {
        synchronized(lock) { responses[url] = response }
    }

    override fun allowList(): Set<String> = hosts

    override fun log(): Flow<DownloadLogEntry> = flow {
        var last = 0L
        entries.collect { list ->
            for ((id, entry) in list) {
                if (id > last) {
                    last = id
                    emit(entry)
                }
            }
        }
    }

    override suspend fun fetch(request: DownloadRequest): DownloadResult {
        val uri = parse(request.url)
        val host = uri?.host?.lowercase(Locale.ROOT)
        val logHost = host?.takeIf { it.isNotBlank() } ?: UNKNOWN_HOST
        val path = uri?.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val refusal = when {
            uri == null || host.isNullOrBlank() || !uri.scheme.equals("https", ignoreCase = true) ->
                DownloadRefuseReason.NOT_HTTPS
            host !in hosts -> DownloadRefuseReason.HOST_NOT_ALLOWED
            !downloadsAllowed -> DownloadRefuseReason.NOT_ALLOWED_NOW
            else -> null
        }
        if (refusal != null) {
            record(request, logHost, path, bytesIn = 0, status = null, blockedReason = refusal.name.lowercase(Locale.ROOT))
            return DownloadResult.Refused(refusal)
        }
        val response = synchronized(lock) {
            connectionCount += 1
            responses[request.url]
        } ?: FakeResponse.Status(HTTP_NOT_FOUND)
        return when (response) {
            is FakeResponse.NetworkError -> {
                record(request, logHost, path, bytesIn = 0, status = null)
                DownloadResult.Failed(response.error)
            }
            is FakeResponse.Status -> {
                record(request, logHost, path, bytesIn = 0, status = response.code)
                DownloadResult.Failed("HTTP ${response.code}", response.code)
            }
            is FakeResponse.Body -> deliver(request, logHost, path, response.body)
        }
    }

    private fun deliver(request: DownloadRequest, host: String, path: String, body: ByteArray): DownloadResult {
        record(request, host, path, bytesIn = body.size.toLong(), status = HTTP_OK)
        if (body.size.toLong() > request.maxBytes) {
            return DownloadResult.Failed("the response is larger than ${request.maxBytes} bytes", HTTP_OK)
        }
        val sha = sha256Hex(body)
        val expected = request.expectedSha256
        if (expected != null && !expected.equals(sha, ignoreCase = true)) {
            return DownloadResult.Failed("the SHA-256 of the response does not match", HTTP_OK)
        }
        val destination = request.destination
        val temp = File(destination.absoluteFile.parentFile, destination.name + ".part")
        return try {
            temp.writeBytes(body)
            if (destination.exists() && !destination.delete()) {
                temp.delete()
                return DownloadResult.Failed("cannot replace the destination file")
            }
            if (!temp.renameTo(destination)) {
                temp.delete()
                return DownloadResult.Failed("cannot move the file into place")
            }
            DownloadResult.Done(destination, body.size.toLong(), sha)
        } catch (e: IOException) {
            temp.delete()
            DownloadResult.Failed("cannot write the file")
        }
    }

    private fun record(
        request: DownloadRequest,
        host: String,
        path: String,
        bytesIn: Long,
        status: Int?,
        blockedReason: String? = null,
    ) {
        synchronized(lock) {
            val id = nextLogId++
            val entry = DownloadLogEntry(
                id = id,
                tsMs = clock.wallMs(),
                jobId = request.jobId,
                purpose = request.purpose,
                host = host,
                path = path,
                bytesIn = bytesIn,
                status = status,
                regionBox = request.regionBox,
                blockedReason = blockedReason,
            )
            entries.value = (entries.value + (id to entry)).takeLast(MAX_LOG)
        }
    }

    private fun parse(url: String): URI? = try {
        URI(url)
    } catch (e: URISyntaxException) {
        null
    }

    public companion object {
        /** The most log entries that the fake keeps. */
        public const val MAX_LOG: Int = 1_000

        /** The log host of an address without a host name. */
        public const val UNKNOWN_HOST: String = "invalid"

        private const val HTTP_OK = 200
        private const val HTTP_NOT_FOUND = 404

        /** The lower-case hex SHA-256 of [bytes]. */
        public fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
