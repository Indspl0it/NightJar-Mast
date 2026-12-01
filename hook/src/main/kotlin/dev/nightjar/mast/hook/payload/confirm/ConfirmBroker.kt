package dev.nightjar.mast.hook.payload.confirm

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** How a held operation ends. */
enum class ConfirmOutcome(val allowsOperation: Boolean) {
    /** The user allowed the operation. */
    ALLOWED(true),

    /** The user refused the operation. */
    DENIED(false),

    /** No answer in time, and the operation's default is to allow it. */
    TIMED_OUT_ALLOWED(true),

    /** No answer in time, and the operation's default is to drop it. The drop is logged. */
    TIMED_OUT_DROPPED(false),

    /** The app could not be reached, so nobody could be asked. The operation does not run. */
    REFUSED_UNREACHABLE(false),

    /** A limit stopped the hold (table full, details too large, timer stopped). The operation runs. */
    PASSED_LIMIT(true),

    /** The broker failed. The operation runs as stock, so a fault here never breaks telephony. */
    PASSED_ERROR(true),
}

/** What an operation does when the user does not answer in time. */
enum class TimeoutDefault { ALLOW, DROP }

/** The answer of [ConfirmBroker.request]. */
sealed interface ConfirmResult {
    /**
     * The operation is held. The caller skips the original call now. The resume callback runs
     * once with the outcome. It can run before [ConfirmBroker.request] returns this value (resume
     * before Held): the app answered, or the connection ended, while the request was being sent.
     */
    data class Held(val confirmId: Long) : ConfirmResult

    /** The operation is not held. The caller runs it now. The resume callback never runs. */
    data class Passed(val outcome: ConfirmOutcome) : ConfirmResult

    /**
     * The operation is not held and must not run: nobody could be asked. The caller skips the
     * original call and tells the caller of the operation about the error. The resume callback
     * never runs.
     */
    data class Refused(val outcome: ConfirmOutcome) : ConfirmResult
}

/** Sends one confirm request to the app (IHookSink.onConfirmRequest). Returns false when it did not reach the app. */
fun interface ConfirmTransport {
    fun send(confirmId: Long, kind: Int, details: ByteArray): Boolean
}

/** A task that a [ConfirmTimer] can cancel before it runs. */
fun interface ConfirmCancel {
    fun cancel()
}

/** Runs the answer timeouts on one background thread. */
interface ConfirmTimer {
    /** Runs [task] after [delayMs]. Returns null when the timer stopped. */
    fun schedule(delayMs: Long, task: () -> Unit): ConfirmCancel?
}

/**
 * Holds operations that need the user's decision, and resumes each one exactly once.
 *
 * Flow: a hook calls [request] on the hooked thread. The broker never blocks that thread: it
 * either holds the operation and returns [ConfirmResult.Held] (the hook skips the original call
 * and runs it later from the resume callback), or returns [ConfirmResult.Passed] (the hook lets
 * the original call run now) or [ConfirmResult.Refused] (the hook skips the original call and
 * reports an error). A held operation is a delay of the hooked call, never a refusal of a call
 * or an SMS of the user.
 *
 * Unreachable app: with no app connection the operation is refused ([ConfirmOutcome.REFUSED_UNREACHABLE]).
 * When the app connection is lost ([onAppLost]), every held operation is refused. Nobody can
 * approve a change that nobody was asked about.
 *
 * Other rules:
 * - A failed send or a send that throws: the operation is refused, as for an unreachable app.
 * - A limit (details too large, table full, timer stopped): the operation runs as stock and is logged.
 * - No answer within the timeout: the operation's [TimeoutDefault] applies. A drop is logged.
 *
 * Resume before Held: a hook must not keep state that expects the resume callback after [request]
 * returns. When the app answers fast, or the connection ends during the send, the callback runs
 * on that thread before [request] returns [ConfirmResult.Held]. It still runs exactly once.
 *
 * Thread safety: [request], [release], [onAppLost] and the timer tasks may run on any thread. The
 * pending table is concurrent and an entry is removed exactly once, so each resume runs once.
 * The resume callback runs on the thread that ends the hold (binder, timer or caller thread).
 */
class ConfirmBroker(
    private val transport: () -> ConfirmTransport?,
    private val timer: ConfirmTimer,
    private val log: (String) -> Unit,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxPending: Int = MAX_PENDING,
) {
    /** One held operation. The app was asked and the answer time runs. */
    private class Pending(
        val kind: Int,
        val details: ByteArray,
        val timeoutDefault: TimeoutDefault,
        val resume: (ConfirmOutcome) -> Unit,
    ) {
        @Volatile
        var timeout: ConfirmCancel? = null
    }

    private enum class Ask { SENT, UNREACHABLE, LIMIT, DONE }

    private val pending = ConcurrentHashMap<Long, Pending>()
    private val nextId = AtomicLong(0)
    private val ignoredReleases = AtomicLong(0)

    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxPending > 0) { "maxPending must be positive" }
    }

    /** Operations held now. */
    val pendingCount: Int get() = pending.size

    /** Releases for unknown, finished or timed-out ids. */
    val ignoredReleaseCount: Long get() = ignoredReleases.get()

    /**
     * Holds one operation of [kind] until the user decides. [details] is the protobuf description
     * that the app shows. [resume] runs once with the outcome when the result is
     * [ConfirmResult.Held]. The app can answer while the request is still being sent, so [resume]
     * can run before this function returns. Never throws.
     */
    fun request(
        kind: Int,
        details: ByteArray,
        timeoutDefault: TimeoutDefault,
        resume: (ConfirmOutcome) -> Unit,
    ): ConfirmResult {
        try {
            if (details.size > MAX_DETAILS_BYTES) return passedLimit("details too large")
            val sender = try {
                transport()
            } catch (_: Throwable) {
                null
            } ?: return refusedUnreachable(kind, "no app connection")
            if (pending.size >= maxPending) return passedLimit("too many held operations")
            val id = newId()
            val entry = Pending(kind, details.copyOf(), timeoutDefault, resume)
            // Registered before the send: the app may answer before send() returns.
            pending[id] = entry
            return when (ask(id, entry, sender)) {
                Ask.SENT, Ask.DONE -> ConfirmResult.Held(id)
                Ask.UNREACHABLE -> refusedUnreachable(kind, "send failed")
                Ask.LIMIT -> passedLimit("timer stopped")
            }
        } catch (t: Throwable) {
            safeLog("confirm request failed: ${t.javaClass.simpleName}, operation passes through")
            return ConfirmResult.Passed(ConfirmOutcome.PASSED_ERROR)
        }
    }

    /**
     * The user's decision from IHookControl.release(). Unknown or finished ids are ignored. The
     * operation runs or ends at once, whatever the phone does.
     */
    fun release(confirmId: Long, allow: Boolean) {
        val entry = pending.remove(confirmId)
        if (entry == null) {
            ignoredReleases.incrementAndGet()
            return
        }
        cancelQuietly(entry.timeout)
        deliver(entry, if (allow) ConfirmOutcome.ALLOWED else ConfirmOutcome.DENIED)
    }

    /** The app connection is gone. Every held operation is refused: nobody can be asked about it any more. */
    fun onAppLost() {
        for (id in pending.keys.toList()) {
            val entry = pending.remove(id) ?: continue
            cancelQuietly(entry.timeout)
            deliver(entry, ConfirmOutcome.REFUSED_UNREACHABLE)
        }
    }

    private fun onTimeout(confirmId: Long) {
        val entry = pending.remove(confirmId) ?: return
        val outcome = when (entry.timeoutDefault) {
            TimeoutDefault.ALLOW -> ConfirmOutcome.TIMED_OUT_ALLOWED
            TimeoutDefault.DROP -> ConfirmOutcome.TIMED_OUT_DROPPED
        }
        if (outcome == ConfirmOutcome.TIMED_OUT_DROPPED) {
            safeLog("confirm kind ${entry.kind}: no answer in time, operation dropped")
        }
        deliver(entry, outcome)
    }

    /**
     * Starts the answer time of [entry] and sends the question. [Ask.UNREACHABLE] and [Ask.LIMIT]
     * mean that this call removed the entry, so the caller owns its resume. [Ask.DONE] means that
     * another thread ended the entry while the send ran.
     */
    private fun ask(id: Long, entry: Pending, sender: ConfirmTransport): Ask {
        val timeout = timer.schedule(timeoutMs) { onTimeout(id) }
        if (timeout == null) {
            return if (pending.remove(id) != null) Ask.LIMIT else Ask.DONE
        }
        entry.timeout = timeout
        val sent = try {
            sender.send(id, entry.kind, entry.details.copyOf())
        } catch (_: Throwable) {
            false
        }
        if (!sent) {
            // The app may have answered during a send that then failed. Only an entry that is
            // still pending passes through here, so the operation never runs twice.
            if (pending.remove(id) != null) {
                cancelQuietly(timeout)
                return Ask.UNREACHABLE
            }
            return Ask.DONE
        }
        return Ask.SENT
    }

    private fun deliver(entry: Pending, outcome: ConfirmOutcome) {
        try {
            entry.resume(outcome)
        } catch (t: Throwable) {
            safeLog("confirm kind ${entry.kind}: resume failed: ${t.javaClass.simpleName}")
        }
    }

    private fun newId(): Long {
        while (true) {
            val current = nextId.get()
            // Ids stay positive. After Long.MAX_VALUE the count starts again at 1.
            val next = if (current == Long.MAX_VALUE) 1L else current + 1
            if (nextId.compareAndSet(current, next) && !pending.containsKey(next)) return next
        }
    }

    private fun passedLimit(reason: String): ConfirmResult {
        safeLog("confirm not held: $reason, operation passes through")
        return ConfirmResult.Passed(ConfirmOutcome.PASSED_LIMIT)
    }

    private fun refusedUnreachable(kind: Int, reason: String): ConfirmResult {
        safeLog("confirm kind $kind: $reason, operation refused")
        return ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE)
    }

    private fun cancelQuietly(cancel: ConfirmCancel?) {
        try {
            cancel?.cancel()
        } catch (_: Throwable) {
            // A timeout that still runs finds no pending entry and does nothing.
        }
    }

    private fun safeLog(message: String) {
        try {
            log(message)
        } catch (_: Throwable) {
            // Logging is best effort.
        }
    }

    companion object {
        /** Time the user has to answer. */
        const val DEFAULT_TIMEOUT_MS: Long = 60_000

        /** Most operations held at one time in one process. */
        const val MAX_PENDING: Int = 32

        /** Largest details payload. It must stay far below the binder transaction limit. */
        const val MAX_DETAILS_BYTES: Int = 16 * 1024
    }
}
