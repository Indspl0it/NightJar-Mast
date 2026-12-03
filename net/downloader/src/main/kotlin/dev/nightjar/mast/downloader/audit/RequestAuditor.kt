package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.downloader.http.HeaderPolicy
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.store.api.DownloadRow
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The request auditor: an OkHttp application interceptor that checks every request before it is
 * sent and writes one request log row for it.
 *
 * A request is sent only when all of these hold:
 * - it carries an [AuditTag], so a typed job built it;
 * - it is HTTPS on the default port, with no user info and no fragment;
 * - its host is on the allow-list (exact match) and its path matches a template of that host
 *   for the job kind in the tag;
 * - its query holds only the secret keys of the host, each once and with a value;
 * - it has no body and its method is GET;
 * - its headers are only those of [HeaderPolicy.ALLOWED], with the constant user agent, a `Host`
 *   that equals the URL host and at most one open-ended resume `Range`;
 * - no known sensitive value and no identifier shape is in the host, path, query or headers, and
 *   every extra [RequestLeakScanner] passes.
 *
 * Any other request is blocked: it is logged with its reason and fails with
 * [RequestBlockedException], which fails the job. A check that throws blocks the request with
 * reason `audit_failed`. When the path, the query or a leak check is the reason, the logged path
 * is only the mask.
 *
 * A sent request is logged when its response body is read to the end or closed, with the status,
 * the body bytes received and the duration. That database write runs inside the body `read()` or
 * `close()` call and blocks it for up to [RequestLog.DEFAULT_WRITE_TIMEOUT_MS] (5 s). Never read
 * or close a downloader response body on the main thread.
 *
 * Install it with [AuditedHttpClient] so it runs after the header policy.
 */
public class RequestAuditor(
    private val allowList: AllowList,
    private val log: RequestLog,
    private val extraScanners: List<RequestLeakScanner> = emptyList(),
    private val sensitiveValues: SensitiveValues = SensitiveValues.NONE,
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val monoNanos: () -> Long = System::nanoTime,
) : Interceptor {

    /** Test seam: runs before the checks, so a test can make a check throw. Always null in production. */
    internal var checkFault: (() -> Unit)? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val startWallMs = wallMs()
        val startNanos = monoNanos()
        val tag = request.tag(AuditTag::class.java)
        val known: List<String>? = try {
            IdentifierShapes.usable(sensitiveValues.current())
        } catch (e: Exception) {
            null
        }
        val logKnown = known.orEmpty()

        val reason = try {
            checkFault?.invoke()
            blockReason(request, tag, known)
        } catch (e: Exception) {
            BlockReason.AuditFailed.dbValue
        }
        if (reason != null) {
            log.writeBlocked(blockedRow(request, tag, logKnown, startWallMs, elapsedMs(startNanos), reason))
            throw RequestBlockedException(reason)
        }

        val response = try {
            chain.proceed(request)
        } catch (e: Exception) {
            log.writeSent(
                row(
                    request,
                    tag,
                    logKnown,
                    startWallMs,
                    elapsedMs(startNanos),
                    status = null,
                    bytesIn = 0,
                    blockedReason = null,
                ),
            )
            throw e
        }
        val status = response.code
        val body = CountingBody(response.body) { bytesIn ->
            log.writeSent(
                row(request, tag, logKnown, startWallMs, elapsedMs(startNanos), status, bytesIn, blockedReason = null),
            )
        }
        return response.newBuilder().body(body).build()
    }

    /** The first rule [request] breaks, as a `blocked_reason` value, or null when it may be sent. */
    private fun blockReason(request: Request, tag: AuditTag?, known: List<String>?): String? {
        if (tag == null) return BlockReason.MissingAuditTag.dbValue
        val url = request.url
        if (!url.isHttps) return BlockReason.NotHttps.dbValue
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return BlockReason.UserInfo.dbValue
        if (url.port != HTTPS_PORT) return BlockReason.PortNotAllowed.dbValue
        val host = allowList.hosts.firstOrNull { it.host.equals(url.host, ignoreCase = true) }
            ?: return BlockReason.HostNotAllowed.dbValue
        if (host.templatesFor(tag.kind).none { it.matches(url.encodedPath) }) return BlockReason.PathNotAllowed.dbValue
        if (url.fragment != null) return BlockReason.FragmentNotAllowed.dbValue
        if (!queryAllowed(request, host.secretQueryKeys)) return BlockReason.QueryNotAllowed.dbValue
        if (request.body != null) return BlockReason.HasBody.dbValue
        if (request.method != "GET") return BlockReason.MethodNotGet.dbValue
        headerReason(request)?.let { return it }
        return leakReason(request, known)
    }

    private fun queryAllowed(request: Request, secretKeys: Set<String>): Boolean {
        val url = request.url
        if (url.querySize == 0) return true
        val seen = HashSet<String>()
        for (i in 0 until url.querySize) {
            val name = url.queryParameterName(i)
            if (name !in secretKeys || !seen.add(name) || url.queryParameterValue(i) == null) return false
        }
        return true
    }

    private fun headerReason(request: Request): String? {
        val headers = request.headers
        for (i in 0 until headers.size) {
            if (headers.name(i).lowercase(Locale.ROOT) !in
                HeaderPolicy.ALLOWED
            ) {
                return BlockReason.HeaderNotAllowed.dbValue
            }
        }
        val agents = headers.values("User-Agent")
        if (agents.size != 1 || agents.first() != HeaderPolicy.USER_AGENT) return BlockReason.UserAgentChanged.dbValue
        if (headers.values("Host").any { !it.equals(request.url.host, ignoreCase = true) }) {
            return BlockReason.HostHeaderMismatch.dbValue
        }
        val ranges = headers.values("Range")
        if (ranges.size > 1 || ranges.any { !RESUME_RANGE.matches(it) }) return BlockReason.BadRange.dbValue
        val ifRanges = headers.values("If-Range")
        if (ifRanges.size > 1 || ifRanges.any { !HeaderPolicy.STRONG_ETAG.matches(it) } ||
            (ifRanges.isNotEmpty() && ranges.isEmpty())
        ) {
            return BlockReason.BadValidator.dbValue
        }
        val noneMatch = headers.values("If-None-Match")
        if (noneMatch.size > 1 || noneMatch.any { !HeaderPolicy.ETAG.matches(it) }) {
            return BlockReason.BadValidator.dbValue
        }
        return null
    }

    private fun leakReason(request: Request, known: List<String>?): String? {
        if (known == null) return BlockReason.LeakScannerFailed.dbValue
        val view = OutgoingRequestView.of(request)
        IdentifierShapes.find(view, known)?.let { return BlockReason.leak(it.code) }
        for (scanner in extraScanners) {
            val finding = try {
                scanner.findLeak(view)
            } catch (e: Exception) {
                return BlockReason.LeakScannerFailed.dbValue
            }
            if (finding != null) return BlockReason.leak(finding.code)
        }
        return null
    }

    /**
     * The row of a blocked request. When the row itself cannot be made, a row with every request
     * text masked is written, so the block is still logged.
     */
    private fun blockedRow(
        request: Request,
        tag: AuditTag?,
        known: List<String>,
        tsMs: Long,
        durationMs: Long,
        reason: String,
    ): DownloadRow = try {
        row(request, tag, known, tsMs, durationMs, status = null, bytesIn = 0, blockedReason = reason)
    } catch (e: Exception) {
        DownloadRow(
            tsMs = tsMs,
            jobId = UNKNOWN,
            purpose = UNKNOWN,
            host = LogText.MASK,
            path = LogText.MASK,
            method = LogText.MASK,
            bytesIn = 0,
            bytesOut = 0,
            status = null,
            durationMs = durationMs,
            regionBox = null,
            blockedReason = reason,
        )
    }

    private fun row(
        request: Request,
        tag: AuditTag?,
        known: List<String>,
        tsMs: Long,
        durationMs: Long,
        status: Int?,
        bytesIn: Long,
        blockedReason: String?,
    ): DownloadRow = DownloadRow(
        tsMs = tsMs,
        jobId = tag?.kind?.wireName ?: UNKNOWN,
        purpose = if (tag != null) PURPOSE_MAP else UNKNOWN,
        host = LogText.host(request.url, known),
        path = LogText.loggedPathFor(request.url, known, blockedReason),
        method = LogText.method(request.method),
        bytesIn = bytesIn,
        // The auditor blocks every request with a body, so nothing is ever uploaded.
        bytesOut = 0,
        status = status,
        durationMs = durationMs,
        regionBox = LogText.regionId(tag?.regionId, known),
        blockedReason = blockedReason,
    )

    private fun elapsedMs(startNanos: Long): Long = ((monoNanos() - startNanos) / NANOS_PER_MS).coerceAtLeast(0)

    public companion object {
        /** The `purpose` of every job: all downloads are map data (the manifest and the region files). */
        public const val PURPOSE_MAP: String = "map"

        /** The job and purpose of a request without an [AuditTag]. */
        public const val UNKNOWN: String = "unknown"

        private const val HTTPS_PORT = 443
        private const val NANOS_PER_MS = 1_000_000L
        private val RESUME_RANGE = Regex("bytes=[0-9]{1,18}-")
    }
}

/**
 * A response body that counts the bytes the caller reads and reports the total once, when the body
 * is read to the end, fails or is closed, whichever comes first.
 */
private class CountingBody(private val delegate: ResponseBody, private val onDone: (bytesIn: Long) -> Unit) :
    ResponseBody() {
    private val count = AtomicLong(0)
    private val done = AtomicBoolean(false)

    private val counted: BufferedSource by lazy {
        object : ForwardingSource(delegate.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = try {
                    super.read(sink, byteCount)
                } catch (e: IOException) {
                    finish()
                    throw e
                }
                if (read == -1L) finish() else add(read)
                return read
            }

            override fun close() {
                try {
                    super.close()
                } finally {
                    finish()
                }
            }
        }.buffer()
    }

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource = counted

    override fun close() {
        try {
            counted.close()
        } finally {
            finish()
        }
    }

    private fun add(read: Long) {
        count.getAndUpdate { total -> if (Long.MAX_VALUE - total < read) Long.MAX_VALUE else total + read }
    }

    private fun finish() {
        if (done.compareAndSet(false, true)) onDone(count.get())
    }
}
