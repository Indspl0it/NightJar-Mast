package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.downloader.http.DownloaderHttpClient
import dev.nightjar.mast.downloader.http.EgressGrant
import dev.nightjar.mast.downloader.model.DownloadTarget
import dev.nightjar.mast.downloader.model.JobKind
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * What the request auditor needs to know about the job that made a request. It rides on the
 * request as an OkHttp tag and is never sent. Only [AuditedRequests] creates it.
 */
public class AuditTag internal constructor(
    public val kind: JobKind,
    /** The coarse region id for the request log, or null when the job has none. */
    public val regionId: String?,
)

/** Builds the only requests the downloader sends: one GET per [DownloadTarget]. */
public object AuditedRequests {

    /**
     * An HTTPS GET for [target], tagged for the auditor. It has no query and no body.
     *
     * - When [resumeFromByte] is above 0 it adds the open-ended `Range` header that resumes a download.
     * - [ifRangeEtag] goes in `If-Range`: the server answers the range only when the file still has
     *   this tag, and sends the whole file otherwise. It needs a resume.
     * - [ifNoneMatchEtag] goes in `If-None-Match`: the server answers 304 when the file is unchanged.
     *
     * A tag that the auditor would not accept makes the request fail at the auditor, so pass a tag
     * that the host sent.
     */
    public fun forTarget(
        target: DownloadTarget,
        resumeFromByte: Long = 0,
        ifRangeEtag: String? = null,
        ifNoneMatchEtag: String? = null,
    ): Request {
        require(resumeFromByte >= 0) { "resumeFromByte must not be negative" }
        val url = HttpUrl.Builder()
            .scheme("https")
            .host(target.host)
            .encodedPath(target.path)
            .build()
        val builder = Request.Builder()
            .url(url)
            .get()
            .tag(AuditTag::class.java, AuditTag(target.kind, target.regionId))
        // A region file is stored and hashed byte for byte, and a resume counts bytes of the file. The
        // transfer must not be compressed, or the byte counts and the hash would not match.
        if (target.kind == JobKind.RegionFile) builder.header("Accept-Encoding", "identity")
        if (resumeFromByte > 0) {
            builder.header("Range", "bytes=$resumeFromByte-")
            if (ifRangeEtag != null) builder.header("If-Range", ifRangeEtag)
        }
        if (ifNoneMatchEtag != null) builder.header("If-None-Match", ifNoneMatchEtag)
        return builder.build()
    }
}

/** The downloader HTTP client with the request auditor installed. */
public object AuditedHttpClient {

    /**
     * The production client from [DownloaderHttpClient] with [auditor] as its last application
     * interceptor, and [grant] for the egress firewall.
     */
    public fun create(auditor: RequestAuditor, grant: EgressGrant = EgressGrant.NONE): OkHttpClient =
        attach(DownloaderHttpClient.create(grant), auditor)

    /**
     * Adds [auditor] after every application interceptor of [base], so it checks the request
     * after the header policy has run. A client that already has this auditor is returned as is.
     */
    internal fun attach(base: OkHttpClient, auditor: RequestAuditor): OkHttpClient =
        if (base.interceptors.any { it === auditor }) base else base.newBuilder().addInterceptor(auditor).build()
}
