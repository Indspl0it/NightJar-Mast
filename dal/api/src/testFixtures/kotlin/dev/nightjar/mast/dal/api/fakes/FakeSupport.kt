package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.awaitCancellation
import java.io.IOException
import java.security.MessageDigest

/**
 * One recorded call on a fake.
 *
 * @property method The name of the called interface method, for example `write`.
 * @property args The arguments in declaration order. Byte arrays are copies taken at call time, so
 *   compare them with [ByteArray.contentEquals].
 */
public data class FakeCall(public val method: String, public val args: List<Any?>)

/**
 * The ordered log of every call on one fake. It is safe to use from more than one coroutine.
 */
public class FakeCallLog {
    private val lock = Any()
    private val entries = mutableListOf<FakeCall>()

    /** All calls in call order. The list is a snapshot. */
    public val calls: List<FakeCall>
        get() = synchronized(lock) { entries.toList() }

    /** The calls of [method] in call order. */
    public fun callsTo(method: String): List<FakeCall> = calls.filter { it.method == method }

    /** The names of the called methods in call order. */
    public fun methods(): List<String> = calls.map { it.method }

    /** The journal transactions of all calls in call order. */
    public fun txns(): List<TxnId> = calls.flatMap { call -> call.args.filterIsInstance<TxnId>() }

    /** Removes all recorded calls. */
    public fun clear() {
        synchronized(lock) { entries.clear() }
    }

    internal fun record(method: String, vararg args: Any?) {
        val copies = args.map { if (it is ByteArray) it.copyOf() else it }
        synchronized(lock) { entries.add(FakeCall(method, copies)) }
    }
}

/**
 * A failure that a test injects into a fake.
 *
 * Each fake maps the fault to the result type of the called method:
 * - A method that returns [ControlResult] returns [toControlResult].
 * - [dev.nightjar.mast.dal.api.provider.ModemCommandChannel.execute] returns [toCommandOutcome].
 * - A read that has a "cannot tell" value (null, `UNKNOWN`, an error result) returns that value.
 * - A read without such a value throws [FakeFaultException].
 * - [Hang] suspends until the caller cancels, so the timeout of the caller fires.
 * - [AppliedButReadBackDiffers] on a change: the fake applies the change and returns
 *   [ControlResult.Failed] with the text "read-back mismatch".
 */
public sealed interface FakeFault {
    /** The backend did not reply in time. */
    public data object Timeout : FakeFault

    /** The call suspends until the caller cancels it. Use it to test the timeout of the caller. */
    public data object Hang : FakeFault

    /** The backend is not available now, for example because the modem restarts. */
    public data object Unavailable : FakeFault

    /** The backend does not support the call. */
    public data object Unsupported : FakeFault

    /**
     * A backend safety check refused the call.
     *
     * @property reason The refuse reason that the fake returns.
     * @property detail The detail text that the fake returns.
     */
    public data class Refused(public val reason: RefuseReason, public val detail: String = "refused by the fake") :
        FakeFault

    /**
     * The backend attempted the call and it did not complete.
     *
     * @property error The error text that the fake returns.
     */
    public data class Failed(public val error: String = "failed by the fake") : FakeFault

    /**
     * The backend applied the change, but the value read back is not the requested value.
     *
     * A fake that keeps byte values stores [readBack] as the new value, or the requested value when
     * [readBack] is null. A fake that keeps typed state applies the requested state. In both cases
     * the call returns [ControlResult.Failed] with the text "read-back mismatch".
     *
     * @property readBack The corrupt value that the read-back finds, or null to keep the requested value.
     */
    public class AppliedButReadBackDiffers(readBack: ByteArray? = null) : FakeFault {
        private val bytes: ByteArray? = readBack?.copyOf()

        /** A copy of the corrupt value, or null. */
        public val readBack: ByteArray?
            get() = bytes?.copyOf()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AppliedButReadBackDiffers) return false
            val theirs = other.bytes
            return if (bytes == null || theirs == null) bytes === theirs else bytes.contentEquals(theirs)
        }

        override fun hashCode(): Int = bytes?.contentHashCode() ?: 0

        override fun toString(): String = "AppliedButReadBackDiffers(readBack=${bytes?.size?.let {
            "$it bytes"
        } ?: "none"})"
    }
}

/** The control result for this fault. [FakeFault.Hang] suspends until the caller cancels. */
public suspend fun FakeFault.toControlResult(): ControlResult = when (this) {
    FakeFault.Timeout -> ControlResult.Failed(TIMEOUT_TEXT)
    FakeFault.Hang -> awaitCancellation()
    FakeFault.Unavailable -> ControlResult.Refused(RefuseReason.NOT_AVAILABLE, UNAVAILABLE_TEXT)
    FakeFault.Unsupported -> ControlResult.Unsupported
    is FakeFault.Refused -> ControlResult.Refused(reason, detail)
    is FakeFault.Failed -> ControlResult.Failed(error)
    is FakeFault.AppliedButReadBackDiffers -> ControlResult.Failed(READ_BACK_MISMATCH_TEXT)
}

/**
 * The command outcome for this fault, except [FakeFault.Hang]. The channel fake handles
 * [FakeFault.Hang] itself, because it waits for the command timeout.
 */
public fun FakeFault.toCommandOutcome(): CommandOutcome = when (this) {
    FakeFault.Timeout, FakeFault.Hang -> CommandOutcome.Timeout
    FakeFault.Unavailable -> CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, UNAVAILABLE_TEXT)
    FakeFault.Unsupported -> CommandOutcome.Unsupported
    is FakeFault.Refused -> CommandOutcome.Refused(reason, detail)
    is FakeFault.Failed -> CommandOutcome.Failed(error)
    is FakeFault.AppliedButReadBackDiffers -> CommandOutcome.Failed(READ_BACK_MISMATCH_TEXT)
}

/** A short text for a fault, for error results that carry only a string. */
public fun FakeFault.describe(): String = when (this) {
    FakeFault.Timeout, FakeFault.Hang -> TIMEOUT_TEXT
    FakeFault.Unavailable -> UNAVAILABLE_TEXT
    FakeFault.Unsupported -> "unsupported"
    is FakeFault.Refused -> "refused: $reason"
    is FakeFault.Failed -> error
    is FakeFault.AppliedButReadBackDiffers -> READ_BACK_MISMATCH_TEXT
}

/**
 * The exception that a fake throws when a read fails and the return type has no "cannot tell"
 * value.
 *
 * @property fault The injected fault.
 * @property method The called method.
 */
public class FakeFaultException(public val fault: FakeFault, public val method: String) :
    IOException("$method: ${fault.describe()}")

/**
 * The injected faults of one fake, per method name.
 *
 * A queued fault from [failNext] applies before a persistent fault from [failAlways].
 *
 * @param methods The method names that accept faults. Other names are refused, so that a typo in a
 *   test fails at once.
 */
public class FakeFaults(methods: Set<String>) {
    private val lock = Any()
    private val known = methods.toSet()
    private val queued = mutableMapOf<String, ArrayDeque<FakeFault>>()
    private val persistent = mutableMapOf<String, FakeFault>()

    /** Makes the next [times] calls of [method] fail with [fault]. */
    public fun failNext(method: String, fault: FakeFault, times: Int = 1) {
        require(times >= 1) { "times must be 1 or more: $times" }
        checkKnown(method)
        synchronized(lock) {
            val queue = queued.getOrPut(method) { ArrayDeque() }
            repeat(times) { queue.addLast(fault) }
        }
    }

    /** Makes every call of [method] fail with [fault] until [clear]. */
    public fun failAlways(method: String, fault: FakeFault) {
        checkKnown(method)
        synchronized(lock) { persistent[method] = fault }
    }

    /** Removes the faults of [method], or of all methods when [method] is null. */
    public fun clear(method: String? = null) {
        if (method != null) checkKnown(method)
        synchronized(lock) {
            if (method == null) {
                queued.clear()
                persistent.clear()
            } else {
                queued.remove(method)
                persistent.remove(method)
            }
        }
    }

    /** Takes the fault for one call of [method], or null when no fault is injected. */
    internal fun take(method: String): FakeFault? = synchronized(lock) {
        val queue = queued[method]
        val next = queue?.removeFirstOrNull()
        if (queue != null && queue.isEmpty()) queued.remove(method)
        next ?: persistent[method]
    }

    private fun checkKnown(method: String) {
        require(method in known) { "Unknown method \"$method\". Known: ${known.sorted()}" }
    }
}

/**
 * The default journal check of the fakes: every transaction ID except 0 is valid.
 *
 * The journal transaction ID is an unsigned 64-bit value that is stored in a [Long]. A negative
 * [Long] is a large unsigned ID and is valid; for example -1 is the largest ID. The value 0 means
 * "no transaction".
 */
public val DEFAULT_TXN_CHECK: (TxnId) -> Boolean = { it.value != 0L }

/** Registration data for a fake plug-in that supports the current core API level only. */
public fun fakeMeta(
    id: String,
    requires: Set<CapabilityId> = emptySet(),
    provides: Set<CapabilityId> = emptySet(),
): PluginMeta = PluginMeta(
    id = id,
    version = 1,
    apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
    requires = requires,
    provides = provides,
)

/** The SHA-256 digest of [bytes]. */
public fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

/**
 * True when [path] is an absolute path without empty, `.` or `..` segments, without a trailing
 * slash (except the root) and without a NUL character. Fakes refuse other paths, so that a path
 * cannot reach a protected file through another spelling.
 */
public fun isCanonicalPath(path: String): Boolean {
    if (path == "/") return true
    if (!path.startsWith("/") || path.endsWith("/") || '\u0000' in path) return false
    return path.substring(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
}

/** True when [path] is [base] or lies below [base]. Both paths must be canonical. */
internal fun isAtOrBelow(path: String, base: String): Boolean =
    path == base || path.startsWith(if (base == "/") "/" else "$base/")

/**
 * The guard result for a change: the first check that refuses it, or null when all pass.
 *
 * A change needs a valid journal transaction.
 */
internal fun guardChange(
    txn: TxnId,
    txnCheck: (TxnId) -> Boolean,
): ControlResult? = when {
    !txnCheck(txn) -> ControlResult.Refused(RefuseReason.NO_TXN, "the journal transaction is not valid")

    else -> null
}

/** [this] plus [other], clamped to the [Long] range instead of an overflow. */
internal fun Long.saturatingPlus(other: Long): Long = try {
    Math.addExact(this, other)
} catch (overflow: ArithmeticException) {
    if (other > 0) Long.MAX_VALUE else Long.MIN_VALUE
}

/** [this] minus [other], clamped to the [Long] range instead of an overflow. */
internal fun Long.saturatingMinus(other: Long): Long = try {
    Math.subtractExact(this, other)
} catch (overflow: ArithmeticException) {
    if (other > 0) Long.MIN_VALUE else Long.MAX_VALUE
}

private const val TIMEOUT_TEXT: String = "timeout"
private const val UNAVAILABLE_TEXT: String = "not available"

/** The error text of a change whose read-back value is not the requested value. */
public const val READ_BACK_MISMATCH_TEXT: String = "read-back mismatch"
