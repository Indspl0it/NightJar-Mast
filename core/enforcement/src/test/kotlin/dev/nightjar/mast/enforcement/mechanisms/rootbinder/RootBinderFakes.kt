package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue

/** A fake phone service with synthetic subscriptions and values. */
internal class FakeTelephonyCalls : TelephonyCalls {
    val subscriptions: MutableMap<Int, Int> = mutableMapOf(0 to 11, 1 to 12)
    val masks: MutableMap<Pair<Int, NetworkTypeReason>, Long> = mutableMapOf()
    val toggles: MutableMap<Pair<RootToggle, Int?>, Boolean> = mutableMapOf()
    val calls: MutableList<String> = mutableListOf()

    /** The system selection channels of each subscription. Missing means no limit. */
    val selections: MutableMap<Int, List<SelectionSpec>> = mutableMapOf()

    /** When false, the phone service refuses a set of the selection channels. */
    var acceptSelection: Boolean = true

    /** When set, every telephony call throws this exception class name. */
    var throwType: String? = null

    /** Names of the calls that throw while every other call works, for example one getter. */
    val throwingCalls: MutableSet<String> = mutableSetOf()

    /** When true, every telephony call finds no method. */
    var missing: Boolean = false

    /** When true, a toggle write is a void method. */
    var voidSetters: Boolean = true

    override fun subscriptionOf(slot: Int): Int? = subscriptions[slot]

    override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long {
        check("getAllowedNetworkTypesForReason")
        return masks[subId to reason] ?: 0b11011111101111111111L
    }

    override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean {
        check("setAllowedNetworkTypesForReason")
        masks[subId to reason] = mask
        if ((subId to reason) in saved) saved[subId to reason] = mask
        return true
    }

    /** The masks of the subscription database. Missing means that the database holds none. */
    val saved: MutableMap<Pair<Int, NetworkTypeReason>, Long> = mutableMapOf()

    /** When true, the subscription database cannot be read. */
    var savedThrows: Boolean = false

    override fun savedAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long? {
        if (savedThrows) throw ApiThrewException("java.lang.SecurityException")
        return saved[subId to reason]
    }

    override fun getToggle(toggle: RootToggle, subId: Int?): Boolean {
        check(toggle.getters.first())
        return toggles[toggle to subId] ?: true
    }

    override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? {
        check(toggle.setters.first())
        toggles[toggle to subId] = enabled
        return if (voidSetters) null else true
    }

    override fun selectionChannels(subId: Int): List<SelectionSpec> {
        check(RootBinderRequest.SELECTION_GETTER)
        return selections[subId].orEmpty()
    }

    override fun setSelectionChannels(subId: Int, specs: List<SelectionSpec>): Boolean {
        check(RootBinderRequest.SELECTION_SETTER)
        if (!acceptSelection) return false
        selections[subId] = specs
        return true
    }

    /** The GNSS lock of each subscription. Missing means that the carrier configuration has none. */
    val gpsLocks: MutableMap<Int, Int> = mutableMapOf()

    override fun gpsLock(subId: Int): Int? {
        check(RootBinderRequest.CARRIER_CONFIG_GETTER)
        return gpsLocks[subId]
    }

    override fun overrideGpsLock(subId: Int, value: Int) {
        check(RootBinderRequest.CARRIER_CONFIG_OVERRIDE)
        gpsLocks[subId] = value
    }

    private fun check(name: String) {
        if (missing) throw ApiMissingException(name)
        throwType?.let { throw ApiThrewException(it) }
        if (name in throwingCalls) throw ApiThrewException("java.lang.IllegalStateException")
        calls += name
    }
}

/**
 * A helper process in memory. Each flushed request frame goes to [server] at once, and its response
 * waits in a queue for the reader. A destroyed process ends the read with the end of the stream.
 */
internal class LoopbackProcess(private val server: RootBinderServer) : RootHelperProcess {
    private val queue = LinkedBlockingQueue<Int>()
    private val pending = ByteArrayOutputStream()

    @Volatile
    var destroyed: Boolean = false

    /** When true, the helper reads requests and never answers. */
    var silent: Boolean = false

    /** When true, the helper answers with a wrong request ID. */
    var wrongId: Boolean = false

    /** When set, the helper answers with these bytes as one frame instead. */
    var rawAnswer: ByteArray? = null

    val requestsSeen: MutableList<WireRequest> = mutableListOf()

    override val requests: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            if (destroyed) throw IOException("closed")
            pending.write(b)
        }

        override fun flush() {
            deliver()
        }
    }

    override val responses: InputStream = object : InputStream() {
        override fun read(): Int {
            val value = queue.take()
            if (value < 0) queue.put(END)
            return value
        }
    }

    override fun isAlive(): Boolean = !destroyed

    override fun destroy() {
        destroyed = true
        queue.put(END)
    }

    private fun deliver() {
        val input = ByteArrayInputStream(pending.toByteArray())
        pending.reset()
        while (true) {
            val frame = RootBinderWire.readFrame(input) ?: break
            val wire = RootBinderWire.decodeRequest(frame) ?: throw IOException("bad request frame")
            requestsSeen += wire
            if (silent) continue
            val answer = server.answer(wire).let { if (wrongId) it.copy(id = it.id + 1) else it }
            val out = ByteArrayOutputStream()
            RootBinderWire.writeFrame(out, rawAnswer ?: RootBinderWire.encodeResponse(answer))
            for (byte in out.toByteArray()) queue.put(byte.toInt() and BYTE_MASK)
        }
    }

    private companion object {
        const val END: Int = -1
        const val BYTE_MASK: Int = 0xFF
    }
}

/** A launcher that hands out loopback processes and counts the starts. */
internal class LoopbackLauncher(
    val calls: FakeTelephonyCalls = FakeTelephonyCalls(),
    var root: Boolean = true,
) : RootHelperLauncher {
    var refuse: Boolean = false
    var starts: Int = 0
    val processes: MutableList<LoopbackProcess> = mutableListOf()

    /** Applied to each new process before it is returned. */
    var configure: (LoopbackProcess) -> Unit = {}

    override suspend fun start(): RootHelperProcess? {
        starts++
        if (refuse) return null
        val process = LoopbackProcess(RootBinderServer(calls, isRoot = { root }))
        configure(process)
        processes += process
        return process
    }
}
