package dev.nightjar.mast.downloader.http

import okhttp3.Dns
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GrantingDnsTest {

    private val calls = mutableListOf<Pair<String, List<InetAddress>>>()
    private val recorder = EgressGrant { host, addresses -> calls += host to addresses }

    private fun address(last: Int): InetAddress =
        InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, last.toByte()))

    @Test
    fun theResolvedAddressesAreGrantedBeforeOkHttpGetsThem() {
        val resolved = listOf(address(1), address(2), address(1))
        val dns = GrantingDns(Dns { resolved }, recorder)

        val result = dns.lookup("tiles.example")

        assertEquals(listOf(address(1), address(2)), result)
        assertEquals(listOf("tiles.example" to listOf(address(1), address(2))), calls)
    }

    @Test
    fun atMostTheGrantLimitOfAddressesIsGrantedAndReturned() {
        val resolved = (1..40).map(::address)
        val dns = GrantingDns(Dns { resolved }, recorder)

        val result = dns.lookup("tiles.example")

        assertEquals(EgressGrant.MAX_ADDRESSES, result.size)
        assertEquals(result, calls.single().second)
    }

    @Test
    fun aLookupWithoutAddressesAsksForNoGrant() {
        val dns = GrantingDns(Dns { emptyList() }, recorder)

        assertTrue(dns.lookup("tiles.example").isEmpty())
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aFailedLookupAsksForNoGrant() {
        val dns = GrantingDns(Dns { throw UnknownHostException("no such host") }, recorder)

        assertFailsWith<UnknownHostException> { dns.lookup("tiles.example") }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun theProductionClientUsesTheGrantingResolver() {
        val client = DownloaderHttpClient.create(recorder)

        assertTrue(client.dns is GrantingDns)
    }
}
