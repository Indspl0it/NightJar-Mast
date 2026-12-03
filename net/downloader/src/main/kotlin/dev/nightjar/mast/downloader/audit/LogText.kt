package dev.nightjar.mast.downloader.audit

import okhttp3.HttpUrl

/**
 * Makes the text columns of a request log row. Every query value is replaced by [MASK]. Identifier
 * shapes and known sensitive values are masked in the host, the path and the query names, so a
 * blocked request that tried to carry user data does not put that data in the log. Every column
 * has a length limit.
 */
internal object LogText {
    const val MASK: String = "•••"
    const val MAX_HOST: Int = 253
    const val MAX_PATH: Int = 512
    const val MAX_QUERY_NAME: Int = 64
    const val MAX_METHOD: Int = 16

    /** Longest input that is masked. Longer input is cut first; the final cut is shorter. */
    private const val MAX_INPUT: Int = 8_192
    private const val ELLIPSIS: String = "…"

    /** [text] with identifier shapes and [known] values masked, then cut to [max] characters. */
    fun redact(text: String, known: List<String>, max: Int): String {
        var out = if (text.length > MAX_INPUT) text.substring(0, MAX_INPUT) else text
        for (value in known) {
            if (value.length >= SensitiveValues.MIN_LENGTH) out = out.replace(value, MASK, ignoreCase = true)
        }
        out = IdentifierShapes.longDigitRun.replace(out, MASK)
        out = IdentifierShapes.coordinate.replace(out, MASK)
        return truncate(out, max)
    }

    /** [text] cut to at most [max] characters, with an ellipsis at the cut. A surrogate pair is never split. */
    fun truncate(text: String, max: Int): String {
        if (text.length <= max) return text
        if (max <= 0) return ""
        var cut = max - ELLIPSIS.length
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) cut--
        return text.substring(0, cut.coerceAtLeast(0)) + ELLIPSIS
    }

    /**
     * The masked path and query of [url]. The path is masked in its percent-decoded form, so an
     * identifier written with percent escapes is found too. Query names are decoded by OkHttp.
     * Every query value is [MASK], so secret values never reach the log. Control characters
     * become `?`.
     */
    fun loggedPath(url: HttpUrl, known: List<String>): String {
        val decodedPath = url.pathSegments.joinToString(separator = "/", prefix = "/")
        val path = redact(noControls(decodedPath), known, MAX_PATH)
        if (url.querySize == 0) return path
        val out = StringBuilder(path)
        for (i in 0 until url.querySize) {
            if (out.length > MAX_PATH) break
            out.append(if (i == 0) '?' else '&')
            out.append(redact(noControls(url.queryParameterName(i)), known, MAX_QUERY_NAME))
            out.append('=').append(MASK)
        }
        return truncate(out.toString(), MAX_PATH)
    }

    /**
     * The logged path for a request blocked with [blockedReason]. When the path, the query or a
     * leak check is the reason, the path itself may be the leak, so only [MASK] is stored.
     */
    fun loggedPathFor(url: HttpUrl, known: List<String>, blockedReason: String?): String =
        if (blockedReason != null && hidesPath(blockedReason)) MASK else loggedPath(url, known)

    private fun hidesPath(reason: String): Boolean = reason.startsWith(BlockReason.LEAK_PREFIX) ||
        reason == BlockReason.PathNotAllowed.dbValue ||
        reason == BlockReason.QueryNotAllowed.dbValue ||
        reason == BlockReason.LeakScannerFailed.dbValue ||
        reason == BlockReason.AuditFailed.dbValue

    private fun noControls(text: String): String =
        if (text.none { it.isISOControl() }) text else text.map { if (it.isISOControl()) '?' else it }.joinToString("")

    /** The host of [url], masked and cut. OkHttp holds hosts decoded, as lower-case ASCII. */
    fun host(url: HttpUrl, known: List<String>): String = redact(url.host, known, MAX_HOST)

    /** The method, masked and cut. OkHttp allows any token, so it is not trusted. */
    fun method(method: String): String = redact(method, emptyList(), MAX_METHOD)

    /** The longest region id in the log. A region id is a slug of at most 48 characters. */
    const val MAX_REGION_ID: Int = 48

    /**
     * The region id of a request for the log, masked and cut. Null when the request names no region.
     * A region id is coarse by design: it names a state or a country, never a place.
     */
    fun regionId(regionId: String?, known: List<String>): String? =
        regionId?.let { redact(noControls(it), known, MAX_REGION_ID) }
}
