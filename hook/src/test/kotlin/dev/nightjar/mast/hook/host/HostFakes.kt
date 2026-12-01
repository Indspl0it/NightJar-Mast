package dev.nightjar.mast.hook.host

import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

internal const val SYSTEM_UID = 1000
internal const val PHONE_UID = 1001
internal const val QTI_PHONE_UID = 1010001
internal const val LPA_UID = 10071
internal const val OTHER_APP_UID = 10123
internal const val PLATFORM_DIGEST = "aa11"
internal const val OTHER_DIGEST = "bb22"

/** Package facts set by the test. A null map entry means unknown. */
internal class FakePeerIdentity : PeerIdentity {
    val packages = HashMap<Int, List<String>?>()
    val digests = HashMap<String, Set<String>?>()
    var throwOnRead = false
    var reads = 0

    override fun packagesForUid(uid: Int): List<String>? {
        reads++
        if (throwOnRead) throw IllegalStateException("package manager gone")
        return packages[uid]
    }

    override fun certDigests(packageName: String): Set<String>? {
        if (throwOnRead) throw IllegalStateException("package manager gone")
        return digests[packageName]
    }

    /** System packages. A package that is not in the map is unknown. */
    val system = HashMap<String, Boolean?>()

    override fun isSystemPackage(packageName: String): Boolean? {
        if (throwOnRead) throw IllegalStateException("package manager gone")
        return system[packageName]
    }

    companion object {
        /** The hooked peers of a normal phone, all signed with the platform certificate. */
        fun standard(): FakePeerIdentity = FakePeerIdentity().apply {
            digests["android"] = setOf(PLATFORM_DIGEST)
            packages[SYSTEM_UID] = listOf("com.android.settings", "android")
            packages[PHONE_UID] = listOf("com.android.phone", "com.android.stk")
            packages[QTI_PHONE_UID] = listOf("com.qualcomm.qcrilmsgtunnel", "com.qti.phone")
            packages[LPA_UID] = listOf("com.android.euicc")
            packages[OTHER_APP_UID] = listOf("com.example.other")
            for (pkg in listOf(
                "com.android.settings", "com.android.phone", "com.android.stk",
                "com.qualcomm.qcrilmsgtunnel", "com.qti.phone", "com.android.euicc",
            )) {
                digests[pkg] = setOf(PLATFORM_DIGEST)
            }
            digests["com.example.other"] = setOf(OTHER_DIGEST)
        }
    }
}

/** A control endpoint that records every call. */
internal class FakeControl(var alive: Boolean = true) : ControlEndpoint {
    val calls = ArrayList<String>()
    val snapshots = ArrayList<ByteArray>()
    var deathCallback: (() -> Unit)? = null
    var unlinked = 0

    override fun linkToDeath(onDeath: () -> Unit): Boolean {
        if (!alive) return false
        deathCallback = onDeath
        return true
    }

    override fun unlinkToDeath() {
        unlinked++
    }

    override fun sameAs(other: ControlEndpoint): Boolean = other === this

    override fun setKillSwitches(allOff: Boolean, offHookIds: List<String>): Boolean {
        calls += "kill:$allOff:${offHookIds.joinToString(",")}"
        return alive
    }

    override fun setPolicySnapshot(snapshot: ByteArray): Boolean {
        calls += "policy"
        snapshots += snapshot
        return alive
    }

    override fun release(confirmId: Long, allow: Boolean): Boolean {
        calls += "release:$confirmId:$allow"
        return alive
    }

    /** Each runCommand() call: request id, kind and payload. */
    val commands = ArrayList<Triple<Long, Int, ByteArray>>()

    /** Called after each runCommand() call that reached the process, for a test to answer. */
    var onCommand: ((requestId: Long, kind: Int, payload: ByteArray) -> Unit)? = null

    override fun runCommand(requestId: Long, kind: Int, payload: ByteArray): Boolean {
        calls += "command:$kind"
        commands += Triple(requestId, kind, payload)
        if (alive) onCommand?.invoke(requestId, kind, payload)
        return alive
    }

    fun die() {
        alive = false
        deathCallback?.invoke()
    }
}

/** A clock the test moves by hand. */
internal class FakeNanos(var now: Long = 1_000L) : () -> Long {
    override fun invoke(): Long = now
}

internal fun hookEvent(
    sim: Int = 0,
    source: Source = Source.SOURCE_FW,
    backend: String = "hook",
    seq: Long = 0,
): NormalizedEvent =
    NormalizedEvent(seq = seq, ts_elapsed_ns = 5L, sim = sim, source = source, backend = backend)

internal fun NormalizedEvent.bytes(): ByteArray = NormalizedEvent.ADAPTER.encode(this)
