package dev.nightjar.mast.core.api.model.entity

/**
 * One HTTP request that the downloader made, or blocked.
 *
 * The app downloads and never uploads. The log lets the user check every request.
 *
 * @property id The database ID of the entry, or 0 before the store assigns one.
 * @property tsMs When the request started, in UTC epoch milliseconds.
 * @property jobId The ID of the download job.
 * @property purpose Why the app made the request, for example a map region or a data update.
 * @property host The host name of the request.
 * @property path The path of the request.
 * @property method The HTTP method.
 * @property bytesIn The number of bytes received.
 * @property bytesOut The number of bytes sent.
 * @property status The HTTP status code, or null when no response came.
 * @property durationMs How long the request took in milliseconds, or null.
 * @property regionBox The map region of the request, or null when the request has no region.
 * @property blockedReason Why the downloader blocked the request, or null when it did not block it.
 * @since apiLevel 1
 */
public data class DownloadLogEntry(
    public val id: Long = 0,
    public val tsMs: Long,
    public val jobId: String,
    public val purpose: String,
    public val host: String,
    public val path: String,
    public val method: String = "GET",
    public val bytesIn: Long,
    public val bytesOut: Long = 0,
    public val status: Int? = null,
    public val durationMs: Long? = null,
    public val regionBox: String? = null,
    public val blockedReason: String? = null,
) {
    init {
        require(host.isNotEmpty()) { "A download log entry needs a host." }
        require(bytesIn >= 0 && bytesOut >= 0) { "Byte counts cannot be negative." }
    }

    /**
     * True when the downloader blocked the request.
     *
     * @since apiLevel 1
     */
    public val blocked: Boolean
        get() = blockedReason != null
}
