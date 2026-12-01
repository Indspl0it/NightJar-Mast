package dev.nightjar.mast.app.wiring.downloader

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.downloader.http.EgressGrant
import java.net.InetAddress
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.ModuleRequest

/**
 * Asks the bridge to open the egress firewall of the boot module for one download host.
 *
 * It sends a `ModuleRequest` of the firewall endpoint with the name `download_allow`: the host, the
 * addresses the downloader resolved and a grant time. The bridge checks the host against its copy
 * of the allow-list and opens TCP 443 from the app to those addresses only. Without the boot module
 * or without a bridge connection nothing is sent or the bridge answers that there is no module,
 * and the download goes ahead as before.
 *
 * The downloader calls [open] on an OkHttp thread, so the blocking wait never runs on the main
 * thread. The wait is bounded by [timeoutMs].
 *
 * The bridge can only close every grant of the app at once. So each download batch counts its hosts
 * with [begin] and [close], and the close request goes out only when no batch holds any host. A
 * batch that ends never cuts another batch that is still downloading; a host that no batch needs
 * may stay open until the last batch ends. An [open] that comes while a close request is on its way
 * waits for that close to be answered (at most [timeoutMs]) and then asks for its grant, so the
 * close never removes a grant that a new batch just got.
 *
 * The counts are held under [lock] only for the count decision; no request is sent under it.
 */
class BridgeEgressGrant(
    private val requests: () -> BridgeRequests,
    private val timeoutMs: Long = GRANT_TIMEOUT_MS,
) : EgressGrant {

    /** The outcome of the last grant, for tests and diagnostics. */
    @Volatile
    var lastOutcome: Outcome = Outcome.NONE
        private set

    private val lock = ReentrantLock()

    /** Signalled when the last close request on its way is answered. */
    private val noCloseInFlight = lock.newCondition()

    /** Host to the number of running batches that hold it. Guarded by [lock]. */
    private val held = HashMap<String, Int>()

    /** Close requests sent and not yet answered. Guarded by [lock]. */
    private var closesInFlight = 0

    /** The hosts that running batches hold, with their batch count, for tests and diagnostics. */
    fun heldHosts(): Map<String, Int> = lock.withLock { HashMap(held) }

    /** The close requests on their way now, for tests. */
    internal fun pendingCloses(): Int = lock.withLock { closesInFlight }

    override fun begin(hosts: Set<String>) {
        val names = names(hosts)
        if (names.isEmpty()) return
        lock.withLock {
            for (name in names) held[name] = (held[name] ?: 0) + 1
        }
    }

    override fun close(hosts: Set<String>) {
        val names = names(hosts)
        val sendClose = lock.withLock {
            for (name in names) {
                // A close without its begin finds no count; it never goes below zero.
                val count = held[name] ?: continue
                if (count <= 1) held.remove(name) else held[name] = count - 1
            }
            if (held.isEmpty()) {
                closesInFlight++
                true
            } else {
                false
            }
        }
        if (!sendClose) return
        try {
            sendRevoke()
        } finally {
            lock.withLock {
                closesInFlight--
                if (closesInFlight == 0) noCloseInFlight.signalAll()
            }
        }
    }

    override fun open(host: String, addresses: List<InetAddress>) {
        val request = request(host, addresses) ?: run {
            lastOutcome = Outcome.NOT_SENT
            return
        }
        if (!awaitNoCloseInFlight()) {
            lastOutcome = Outcome.UNKNOWN
            return
        }
        val reply = try {
            runBlocking { requests().sendModule(request, timeoutMs) }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            lastOutcome = Outcome.UNKNOWN
            return
        }
        lastOutcome = when (reply) {
            is BridgeReply.Answered -> when (reply.value.status) {
                ExtStatus.EXT_STATUS_OK -> Outcome.OPEN
                // No boot module: no firewall either, so nothing needs opening.
                ExtStatus.EXT_STATUS_UNSUPPORTED -> Outcome.NO_FIREWALL
                else -> Outcome.REFUSED
            }
            is BridgeReply.NotSent -> Outcome.NOT_SENT
            is BridgeReply.Unknown -> Outcome.UNKNOWN
        }
    }

    /**
     * Waits until no close request is on its way. Each close request ends within [timeoutMs], and its
     * end wakes this wait, so the wait is bounded and needs no timer. Returns false when the thread
     * was interrupted (the connection was cancelled); the interrupt flag is set again.
     */
    private fun awaitNoCloseInFlight(): Boolean = lock.withLock {
        try {
            while (closesInFlight > 0) noCloseInFlight.await()
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun sendRevoke() {
        val reply = try {
            runBlocking { requests().sendModule(revokeRequest(), timeoutMs) }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        // A refused or unsent close leaves the grants to the bridge: it ends them when the app
        // connection ends, and at their time limit.
        if (reply is BridgeReply.Answered && reply.value.status == ExtStatus.EXT_STATUS_OK) {
            lastOutcome = Outcome.CLOSED
        }
    }

    /** What happened to the last grant. */
    enum class Outcome { NONE, OPEN, CLOSED, NO_FIREWALL, REFUSED, NOT_SENT, UNKNOWN }

    companion object {
        /** The request name the bridge serves for a downloader grant. */
        const val DOWNLOAD_ALLOW: String = "download_allow"

        /** The request name that closes every downloader grant. */
        const val DOWNLOAD_REVOKE: String = "download_revoke"

        /** Longest wait for the bridge answer. A connection attempt waits this long at most. */
        const val GRANT_TIMEOUT_MS: Long = 5_000L

        /** The grant time: long enough for one tile job, short enough to close soon after. */
        const val GRANT_TTL_S: Int = 900

        /** The host names in the form the bridge and the counts use; blank names are left out. */
        internal fun names(hosts: Set<String>): Set<String> =
            hosts.mapNotNullTo(HashSet()) { it.trim().trimEnd('.').lowercase().takeIf(String::isNotEmpty) }

        /** The request that closes every grant of this app. */
        internal fun revokeRequest(): ModuleRequest = ModuleRequest(
            version = 1,
            endpoint = ModuleRequest.Endpoint.ENDPOINT_FIREWALL,
            name = DOWNLOAD_REVOKE,
        )

        /**
         * The request for [host] and [addresses], or null when nothing usable is left: no host, or
         * no address with a plain text form. A scope suffix (`%wlan0`) is cut off.
         */
        internal fun request(host: String, addresses: List<InetAddress>): ModuleRequest? {
            val name = host.trim().trimEnd('.').lowercase()
            if (name.isEmpty()) return null
            val texts = addresses
                .mapNotNull { it.hostAddress?.substringBefore('%')?.takeIf(String::isNotEmpty) }
                .distinct()
                .take(EgressGrant.MAX_ADDRESSES)
            if (texts.isEmpty()) return null
            return ModuleRequest(
                version = 1,
                endpoint = ModuleRequest.Endpoint.ENDPOINT_FIREWALL,
                name = DOWNLOAD_ALLOW,
                values = mapOf(
                    "host" to name,
                    "addresses" to texts.joinToString(","),
                    "ttl_s" to GRANT_TTL_S.toString(),
                ),
            )
        }
    }
}
