package dev.nightjar.mast.downloader.http

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * The header rules for every downloader request. The client sends only the headers in
 * [ALLOWED]. Cookies, credentials and referrers are never sent, because each of them can
 * identify the user.
 *
 * The only validators that go out are `If-Range` and `If-None-Match`. Each carries an entity tag
 * that the same allow-listed host sent in an earlier response, so the host learns nothing new. The
 * request auditor accepts only a plain quoted tag of at most [MAX_ETAG_LENGTH] characters, and
 * `If-Range` only together with a resume `Range`. Time validators (`If-Modified-Since`) are never sent.
 */
public object HeaderPolicy {
    /**
     * The constant user agent: the frozen, reduced form of a mobile Chrome user agent. It is the
     * same on every phone, so it holds no real Android version, device model, app build or
     * locale, and a request does not show that the phone runs NightJar.
     */
    public const val USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** The default `Accept` value when the caller sets none. */
    public const val DEFAULT_ACCEPT: String = "*/*"

    /** The only header names a request may carry, in lower case. */
    public val ALLOWED: Set<String> =
        setOf("host", "user-agent", "accept", "accept-encoding", "range", "if-range", "if-none-match")

    /** The longest entity tag that a request may carry, with its quotes. */
    public const val MAX_ETAG_LENGTH: Int = 128

    /** A quoted entity tag with visible ASCII characters only. A weak tag starts with `W/`. */
    internal val ETAG: Regex = Regex("(?:W/)?\"[\\u0021\\u0023-\\u007e]{0,${MAX_ETAG_LENGTH - 2}}\"")

    /** A strong entity tag: the only form `If-Range` accepts. */
    internal val STRONG_ETAG: Regex = Regex("\"[\\u0021\\u0023-\\u007e]{0,${MAX_ETAG_LENGTH - 2}}\"")

    internal fun apply(request: Request): Request {
        val builder = request.newBuilder()
        val names = request.headers.names().toList()
        for (name in names) {
            if (name.lowercase() !in ALLOWED) builder.removeHeader(name)
        }
        builder.header("User-Agent", USER_AGENT)
        if (request.header("Accept") == null) builder.header("Accept", DEFAULT_ACCEPT)
        return builder.build()
    }
}

/** Application interceptor. It sets the constant headers and removes every header not allowed. */
internal object HeaderPolicyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(HeaderPolicy.apply(chain.request()))
}

/**
 * Network interceptor. It runs after OkHttp adds its own headers, so it also removes
 * the ones OkHttp adds on its own, such as `Connection`.
 */
internal object FinalHeaderInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(HeaderPolicy.apply(chain.request()))
}
