package dev.nightjar.mast.downloader.http

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Authenticator
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import org.junit.Test
import java.net.Proxy
import java.net.Socket
import java.net.UnknownServiceException
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DownloaderHttpClientTest {

    private val tagged = CopyOnWriteArrayList<Socket>()

    /** Test client: the production settings, with cleartext allowed only so MockWebServer can answer. */
    private fun testClient(): OkHttpClient = DownloaderHttpClient.build(
        socketFactory = TaggingSocketFactory(SocketFactory.getDefault()) { tagged += it },
        connectionSpecs = listOf(ConnectionSpec.CLEARTEXT),
    )

    private inline fun withServer(block: (MockWebServer) -> Unit) {
        val server = MockWebServer()
        server.start()
        try {
            block(server)
        } finally {
            server.close()
        }
    }

    @Test
    fun clientHasNoCookieJarNoCacheNoCredentialsAndNoRedirects() {
        val client = DownloaderHttpClient.create()
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertNull(client.cache)
        assertSame(Authenticator.NONE, client.authenticator)
        assertSame(Authenticator.NONE, client.proxyAuthenticator)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test
    fun productionClientAllowsOnlyTls12OrLaterOverHttps() {
        val specs = DownloaderHttpClient.create().connectionSpecs
        assertEquals(1, specs.size)
        val spec = specs.single()
        assertTrue(spec.isTls)
        assertFalse(ConnectionSpec.CLEARTEXT in specs)
        val versions = assertNotNullList(spec.tlsVersions)
        assertFalse(TlsVersion.TLS_1_0 in versions)
        assertFalse(TlsVersion.TLS_1_1 in versions)
        assertTrue(TlsVersion.TLS_1_2 in versions)
    }

    private fun assertNotNullList(list: List<TlsVersion>?): List<TlsVersion> {
        kotlin.test.assertNotNull(list)
        return list
    }

    @Test
    fun requestCarriesOnlyTheAllowedHeaders() = withServer { server ->
        server.enqueue(MockResponse.Builder().body("ok").build())
        val request = Request.Builder().url(server.url("/tiles/1/2/3.pbf"))
            .header("Cookie", "id=1")
            .header("Authorization", "Bearer x")
            .header("Referer", "https://example.org/")
            .header("If-None-Match", "\"etag\"")
            .header("If-Modified-Since", "Sat, 01 Jan 2000 00:00:00 GMT")
            .header("X-Device", "phone")
            .header("Accept-Language", "hi-IN")
            .header("User-Agent", "Something/9")
            .header("Range", "bytes=10-")
            .build()
        testClient().newCall(request).execute().use { it.body.string() }
        val recorded = server.takeRequest()
        val names = recorded.headers.names().map { it.lowercase() }.toSet()
        assertTrue(HeaderPolicy.ALLOWED.containsAll(names), "unexpected headers: $names")
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
            recorded.headers["User-Agent"],
        )
        assertEquals("bytes=10-", recorded.headers["Range"])
        assertEquals("*/*", recorded.headers["Accept"])
        assertEquals("GET", recorded.method)
        for (banned in listOf("Cookie", "Authorization", "Referer", "If-None-Match", "If-Modified-Since")) {
            assertNull(recorded.headers[banned], banned)
        }
    }

    @Test
    fun serverCookieIsNeverSentBack() = withServer { server ->
        server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "id=abc; Path=/").body("a").build())
        server.enqueue(MockResponse.Builder().body("b").build())
        val client = testClient()
        repeat(2) {
            client.newCall(Request.Builder().url(server.url("/x")).build()).execute().use { it.body.string() }
        }
        server.takeRequest()
        assertNull(server.takeRequest().headers["Cookie"])
    }

    @Test
    fun cacheValidatorsAreNeverSentOnARepeatRequest() = withServer { server ->
        server.enqueue(
            MockResponse.Builder().addHeader(
                "ETag",
                "\"v1\"",
            ).addHeader("Last-Modified", "Sat, 01 Jan 2000 00:00:00 GMT")
                .body("a").build(),
        )
        server.enqueue(MockResponse.Builder().body("b").build())
        val client = testClient()
        repeat(2) {
            client.newCall(Request.Builder().url(server.url("/x")).build()).execute().use { it.body.string() }
        }
        server.takeRequest()
        val second = server.takeRequest()
        assertNull(second.headers["If-None-Match"])
        assertNull(second.headers["If-Modified-Since"])
    }

    @Test
    fun redirectIsNotFollowed() = withServer { server ->
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "http://other.example.org/").build())
        testClient().newCall(Request.Builder().url(server.url("/x")).build()).execute().use {
            assertEquals(302, it.code)
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun everySocketIsTaggedBeforeUse() = withServer { server ->
        server.enqueue(MockResponse.Builder().body("ok").build())
        testClient().newCall(Request.Builder().url(server.url("/x")).build()).execute().use { it.body.string() }
        assertTrue(tagged.isNotEmpty(), "the client opened a socket that was not tagged")
    }

    @Test
    fun productionClientUsesNoProxyAndTheSystemResolver() {
        assertSame(Proxy.NO_PROXY, DownloaderHttpClient.create().proxy)
        assertSame(Dns.SYSTEM, DownloaderHttpClient.create().dns)
    }

    @Test
    fun productionClientRefusesPlainHttp() = withServer { server ->
        server.enqueue(MockResponse.Builder().body("ok").build())
        val call = DownloaderHttpClient.create().newCall(Request.Builder().url(server.url("/x")).build())
        assertFailsWith<UnknownServiceException> { call.execute().close() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun tagValueIsFixed() {
        assertEquals(0x4E4A0001, TrafficStatsSocketTagger.DOWNLOADER_TAG)
    }
}
