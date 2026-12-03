package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.downloader.audit.AuditHarness
import dev.nightjar.mast.downloader.audit.AuditedHttpClient
import dev.nightjar.mast.downloader.http.DownloaderHttpClient
import dev.nightjar.mast.downloader.audit.testAllowList
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.store.api.MapRegionRow
import okhttp3.ConnectionSpec
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory

/**
 * A stand-in for the region host. It sits last in the client, behind the header policy and the
 * auditor, and answers from [content] like a file server: `Range` and `If-Range` are honoured unless
 * [supportsRange] is false. Nothing opens a socket.
 */
internal class RegionTestHost(
    var content: ByteArray,
    var etag: String? = "\"v1\"",
    var supportsRange: Boolean = true,
) : Interceptor {
    val requests: MutableList<Request> = CopyOnWriteArrayList()
    var status: Int? = null
    var failWith: IOException? = null

    /** The length that the response announces, or null for the real length. */
    var announcedLength: Long? = null

    /** Called with the running total of bytes that the client read of the body. */
    var onRead: (Long) -> Unit = {}

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        requests += request
        failWith?.let { throw it }
        val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("status")
        status?.let { code ->
            return builder.code(code).body(ByteArray(0).toBody(0)).build()
        }
        etag?.let { builder.header("ETag", it) }
        builder.header("Accept-Ranges", "bytes")
        val range = request.header("Range")
        val ifRange = request.header("If-Range")
        val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLongOrNull()
        val ranged = supportsRange && start != null && start < content.size && (ifRange == null || ifRange == etag)
        return if (ranged) {
            val from = start!!.toInt()
            val part = content.copyOfRange(from, content.size)
            builder.code(PARTIAL)
                .header("Content-Range", "bytes $from-${content.size - 1}/${content.size}")
                .body(part.toBody(part.size.toLong()))
                .build()
        } else {
            builder.code(OK).body(content.toBody(announcedLength ?: content.size.toLong())).build()
        }
    }

    private fun ByteArray.toBody(length: Long): ResponseBody {
        var total = 0L
        val stream = object : InputStream() {
            private val inner = ByteArrayInputStream(this@toBody)
            override fun read(): Int = inner.read().also { if (it >= 0) onRead(++total) }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                inner.read(b, off, minOf(len, READ_CHUNK)).also { if (it > 0) { total += it; onRead(total) } }
        }
        return object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = length
            override fun source(): BufferedSource = stream.source().buffer()
        }
    }

    companion object {
        const val OK = 200
        const val PARTIAL = 206
        const val READ_CHUNK = 16 * 1024
    }
}

/** A client the way production builds it (header policy, then auditor), with [host] as the network. */
internal fun regionClient(harness: AuditHarness, host: Interceptor): OkHttpClient =
    AuditedHttpClient.attach(
        DownloaderHttpClient.build(
            socketFactory = SocketFactory.getDefault(),
            connectionSpecs = listOf(ConnectionSpec.RESTRICTED_TLS),
        ),
        harness.auditor,
    ).newBuilder().addInterceptor(host).build()

internal fun regionUrls(allowList: AllowList = testAllowList): JobUrls = JobUrls(allowList)

/** The production shape of the allow-list on a test host: the manifest, its signature and the region files. */
internal val regionAllowList: AllowList = requireNotNull(
    AllowList.parse(
        """
        {
          "schema": 1,
          "hosts": [
            {
              "host": "tiles.nightjar-data.invalid",
              "secretQueryKeys": [],
              "templates": [
                { "job": "region_file", "path": "/v1/regions/{region:slug}/{build:digits}.pmtiles" },
                { "job": "manifest", "path": "/v1/manifest.json" },
                { "job": "manifest", "path": "/v1/manifest.json.sig" }
              ]
            }
          ]
        }
        """.trimIndent(),
    ),
)

/**
 * A stand-in for the whole region host: the manifest, its signature and the region files, by path.
 * A missing path answers 404. [failWith] makes every request fail like a network error.
 */
internal class RegionTestSite : Interceptor {
    val requests: MutableList<Request> = CopyOnWriteArrayList()
    val files: MutableMap<String, ByteArray> = java.util.concurrent.ConcurrentHashMap()
    var manifestEtag: String? = "\"m1\""
    var failWith: IOException? = null

    val paths: List<String> get() = requests.map { it.url.encodedPath }

    fun publish(manifestBytes: ByteArray, signature: ByteArray) {
        files["/v1/manifest.json"] = manifestBytes
        files["/v1/manifest.json.sig"] = signature
    }

    fun publish(region: TestRegion) {
        files["/v1/regions/${region.id}/${region.build}.pmtiles"] = region.content
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        requests += request
        failWith?.let { throw it }
        val path = request.url.encodedPath
        val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("status")
        val body = files[path] ?: return builder.code(NOT_FOUND).body(ByteArray(0).toResponseBody()).build()
        if (path == "/v1/manifest.json") {
            manifestEtag?.let { builder.header("ETag", it) }
            if (manifestEtag != null && request.header("If-None-Match") == manifestEtag) {
                return builder.code(NOT_MODIFIED).body(ByteArray(0).toResponseBody()).build()
            }
        }
        return builder.code(RegionTestHost.OK).body(body.toResponseBody()).build()
    }

    private companion object {
        const val NOT_FOUND = 404
        const val NOT_MODIFIED = 304
    }
}

/** A wanted row for [region]: pending, nothing downloaded. */
internal fun pendingRow(region: TestRegion, etag: String? = null, done: Long = 0L): MapRegionRow = MapRegionRow(
    id = region.id,
    build = region.build,
    name = region.name,
    country = region.country,
    west = region.box[0],
    south = region.box[1],
    east = region.box[2],
    north = region.box[3],
    bytes = region.bytes,
    doneBytes = done,
    sha256 = region.sha256,
    etag = etag,
    state = MapRegionRow.STATE_PENDING,
    createdMs = 1_000L,
    fileName = "${region.build}.pmtiles",
)
