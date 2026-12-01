package dev.nightjar.mast.downloader.http

import okhttp3.Dns
import java.net.InetAddress

/**
 * Opens the egress firewall of the boot module for one download host.
 *
 * With the boot module installed, the app user may reach only the addresses that the bridge opened
 * for it. Before each connection the downloader resolves the host and asks for a grant of exactly
 * those addresses (TCP 443, for a limited time). The bridge checks the host against the same
 * allow-list. Without the boot module there is no firewall, and the grant does nothing.
 */
public fun interface EgressGrant {

    /**
     * Asks for TCP 443 from the app to [addresses] of [host]. It blocks until the bridge answered
     * or a time limit ended. It is called on an OkHttp thread, never on the main thread. A grant
     * that fails is not an error here: the connection then fails at the firewall and the job
     * tries again later.
     */
    public fun open(host: String, addresses: List<InetAddress>)

    /**
     * A download batch that connects to [hosts] starts. Each batch calls it once before its first
     * connection and calls [close] with the same hosts when it ends. It only counts: it never blocks
     * and never sends anything, so it is safe on any thread.
     */
    public fun begin(hosts: Set<String>) {}

    /**
     * The batch that [begin] started for [hosts] ended. The grants close only when no other batch
     * still holds a host: a batch that ends never cuts a batch that is still downloading. A host
     * that no batch needs may stay open until the last batch ends. When the last batch ends, every
     * grant that [open] made closes, so the firewall exception ends with the downloads and not at
     * its time limit. It blocks like [open]. A close that fails is not an error here: the bridge
     * also closes the grants when the app connection ends and at their time limit.
     */
    public fun close(hosts: Set<String>) {}

    public companion object {
        /** No firewall to open: for a phone without the boot module, and for tests. */
        public val NONE: EgressGrant = EgressGrant { _, _ -> }

        /** The most addresses of one grant. The bridge refuses a grant with more. */
        public const val MAX_ADDRESSES: Int = 16
    }
}

/**
 * A [Dns] that resolves with [base], keeps at most [EgressGrant.MAX_ADDRESSES] addresses, asks
 * [grant] to open them, and gives OkHttp only those addresses. So OkHttp never connects to an
 * address that the grant did not name.
 */
internal class GrantingDns(private val base: Dns, private val grant: EgressGrant) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = base.lookup(hostname).distinct().take(EgressGrant.MAX_ADDRESSES)
        if (addresses.isNotEmpty()) grant.open(hostname, addresses)
        return addresses
    }
}
