package dev.nightjar.mast.downloader.http

import okhttp3.Authenticator
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Proxy
import java.time.Duration
import javax.net.SocketFactory

/** Makes the one OkHttp client the downloader uses. */
public object DownloaderHttpClient {

    /**
     * The client: HTTPS only with TLS 1.2 or later, no cookie jar, no HTTP cache, no credentials
     * store, no redirects, a constant header set, and every socket tagged. It resolves hosts with
     * the system resolver and makes no call to the boot module.
     */
    public fun create(): OkHttpClient = build(
        socketFactory = TaggingSocketFactory(SocketFactory.getDefault(), TrafficStatsSocketTagger),
        connectionSpecs = listOf(ConnectionSpec.RESTRICTED_TLS),
    )

    /** Test seam. Production code calls [create]. */
    internal fun build(
        socketFactory: SocketFactory,
        connectionSpecs: List<ConnectionSpec>,
        dns: Dns = Dns.SYSTEM,
    ): OkHttpClient = OkHttpClient.Builder()
        .dns(dns)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .proxy(Proxy.NO_PROXY)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .connectionSpecs(connectionSpecs)
        .followRedirects(false)
        .followSslRedirects(false)
        .socketFactory(socketFactory)
        .connectTimeout(Duration.ofSeconds(20))
        .readTimeout(Duration.ofSeconds(30))
        .callTimeout(Duration.ofMinutes(5))
        .addInterceptor(HeaderPolicyInterceptor)
        .addNetworkInterceptor(FinalHeaderInterceptor)
        .build()
}
