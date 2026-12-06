package dev.nightjar.mast.downloader.http

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * The header rules for every downloader request. The client sends only the headers in
 * [ALLOWED]. Cookies, credentials, referrers and cache validators are never sent,
 * because each of them can identify the user.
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
    public val ALLOWED: Set<String> = setOf("host", "user-agent", "accept", "accept-encoding", "range")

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
