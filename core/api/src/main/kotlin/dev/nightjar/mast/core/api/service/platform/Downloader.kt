package dev.nightjar.mast.core.api.service.platform

import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * One download.
 *
 * The app downloads and never uploads: a request has no body.
 *
 * @property url The HTTPS address of the file.
 * @property jobId The ID of the download job. The request log groups requests by it.
 * @property purpose Why the app downloads the file, for example a map region or a data update.
 * @property destination The file to write. The downloader writes to a temporary file next to it
 *   and moves it into place only after a complete and verified download.
 * @property maxBytes The largest response that the downloader accepts.
 * @property expectedSha256 The lower-case hex SHA-256 that the file must have, or null.
 * @property regionBox The map region of the request, or null when it has no region. The log
 *   records it. It is a bulk region, never a single cell.
 * @since apiLevel 1
 */
public data class DownloadRequest(
    public val url: String,
    public val jobId: String,
    public val purpose: String,
    public val destination: File,
    public val maxBytes: Long,
    public val expectedSha256: String? = null,
    public val regionBox: String? = null,
)

/**
 * Why the downloader refused a request without a network connection.
 *
 * @since apiLevel 1
 */
public enum class DownloadRefuseReason {
    /** The host is not on the allow-list. */
    HOST_NOT_ALLOWED,

    /** The address is not a valid HTTPS address. */
    NOT_HTTPS,

    /** The user turned off downloads, or allows them only on Wi-Fi and the phone is not on Wi-Fi. */
    NOT_ALLOWED_NOW,
}

/**
 * The result of a download.
 *
 * @since apiLevel 1
 */
public sealed interface DownloadResult {
    /**
     * The file is complete and in place.
     *
     * @property file The written file.
     * @property bytes The file size.
     * @property sha256 The lower-case hex SHA-256 of the file.
     */
    public data class Done(public val file: File, public val bytes: Long, public val sha256: String) : DownloadResult

    /**
     * The downloader refused the request and opened no connection. The request log has an entry
     * with the reason.
     *
     * @property reason Why the request was refused.
     */
    public data class Refused(public val reason: DownloadRefuseReason) : DownloadResult

    /**
     * The download did not complete. The destination file is not changed.
     *
     * @property error A short technical description. It never contains an identifier.
     * @property httpStatus The HTTP status, or null when no response came.
     */
    public data class Failed(public val error: String, public val httpStatus: Int? = null) : DownloadResult
}

/**
 * The only path through which the app makes HTTP requests.
 *
 * The contract for every implementation and fake:
 * - A request whose host is not in [allowList] returns [DownloadResult.Refused] with
 *   [DownloadRefuseReason.HOST_NOT_ALLOWED], opens no connection, and adds a request-log entry
 *   with a blocked reason. The host match is exact and ignores case. A subdomain of an allowed
 *   host is not allowed.
 * - A request that is not HTTPS is refused in the same way with [DownloadRefuseReason.NOT_HTTPS].
 * - Every request that opens a connection adds a request-log entry too, also when it fails.
 * - A response larger than [DownloadRequest.maxBytes], or with a SHA-256 other than
 *   [DownloadRequest.expectedSha256], gives [DownloadResult.Failed] and leaves the destination file
 *   unchanged.
 * - No request sends a body, and no request names a single cell. Map data comes in bulk regions.
 *
 * @since apiLevel 1
 */
public interface Downloader {
    /** Downloads [request]. It serves the map, tower data and data updates. */
    public suspend fun fetch(request: DownloadRequest): DownloadResult

    /** The allowed host names, in lower case. */
    public fun allowList(): Set<String>

    /** The request log: one entry for each request, also for each refused request. */
    public fun log(): Flow<DownloadLogEntry>
}
