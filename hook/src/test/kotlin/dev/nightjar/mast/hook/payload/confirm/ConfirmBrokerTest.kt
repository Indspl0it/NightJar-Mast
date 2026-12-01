package dev.nightjar.mast.hook.payload.confirm

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ConfirmBrokerTest {
    /** A timer that runs tasks only when the test moves time forward. */
    private class ManualTimer : ConfirmTimer {
        private class Entry(val at: Long, val order: Long, val task: () -> Unit) {
            var cancelled = false
        }

        private val entries = mutableListOf<Entry>()
        private var order = 0L
        var now = 0L
            private set
        var stopped = false

        override fun schedule(delayMs: Long, task: () -> Unit): ConfirmCancel? {
            if (stopped) return null
            val entry = Entry(now + delayMs, order++, task)
            entries += entry
            return ConfirmCancel { entry.cancelled = true }
        }

        fun advance(ms: Long) {
            val target = now + ms
            while (true) {
                val next = entries
                    .filter { !it.cancelled && it.at <= target }
                    .minWithOrNull(compareBy<Entry>({ it.at }, { it.order }))
                    ?: break
                entries.remove(next)
                now = next.at
                next.task()
            }
            now = target
        }

        val pending: Int get() = entries.count { !it.cancelled }
    }

    private class RecordingTransport(var answer: Boolean = true) : ConfirmTransport {
        val sent = mutableListOf<Triple<Long, Int, ByteArray>>()
        var onSend: ((Long) -> Unit)? = null
        var throwOnSend = false

        override fun send(confirmId: Long, kind: Int, details: ByteArray): Boolean {
            if (throwOnSend) throw IllegalStateException("binder failure")
            sent += Triple(confirmId, kind, details)
            onSend?.invoke(confirmId)
            return answer
        }
    }

    private val timer = ManualTimer()
    private val transport = RecordingTransport()
    private var transportPresent = true
    private val logs = mutableListOf<String>()
    private val outcomes = mutableListOf<ConfirmOutcome>()

    private val broker = ConfirmBroker(
        transport = { if (transportPresent) transport else null },
        timer = timer,
        log = { logs += it },
    )

    private fun request(
        default: TimeoutDefault = TimeoutDefault.DROP,
        details: ByteArray = byteArrayOf(1, 2, 3),
    ): ConfirmResult = broker.request(KIND, details, default) { outcomes += it }

    @Test
    fun heldOperationResumesWhenTheUserAllows() {
        val result = request()
        assertThat(result).isInstanceOf(ConfirmResult.Held::class.java)
        val id = (result as ConfirmResult.Held).confirmId
        assertThat(transport.sent.single().first).isEqualTo(id)
        assertThat(transport.sent.single().second).isEqualTo(KIND)
        assertThat(outcomes).isEmpty()

        broker.release(id, allow = true)

        assertThat(outcomes).containsExactly(ConfirmOutcome.ALLOWED)
        assertThat(broker.pendingCount).isEqualTo(0)
    }

    @Test
    fun heldOperationEndsWhenTheUserDenies() {
        val id = (request() as ConfirmResult.Held).confirmId

        broker.release(id, allow = false)

        assertThat(outcomes).containsExactly(ConfirmOutcome.DENIED)
        assertThat(ConfirmOutcome.DENIED.allowsOperation).isFalse()
    }

    @Test
    fun noAnswerInSixtySecondsAppliesTheAllowDefault() {
        request(default = TimeoutDefault.ALLOW)

        timer.advance(ConfirmBroker.DEFAULT_TIMEOUT_MS - 1)
        assertThat(outcomes).isEmpty()
        timer.advance(1)

        assertThat(outcomes).containsExactly(ConfirmOutcome.TIMED_OUT_ALLOWED)
        assertThat(ConfirmOutcome.TIMED_OUT_ALLOWED.allowsOperation).isTrue()
    }

    @Test
    fun noAnswerInSixtySecondsDropsAndLogsOtherOperations() {
        request(default = TimeoutDefault.DROP)

        timer.advance(ConfirmBroker.DEFAULT_TIMEOUT_MS)

        assertThat(outcomes).containsExactly(ConfirmOutcome.TIMED_OUT_DROPPED)
        assertThat(logs.joinToString()).contains("dropped")
    }

    @Test
    fun missingTransportRefusesTheOperation() {
        transportPresent = false

        val result = request()

        assertThat(result).isEqualTo(ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE))
        assertThat(ConfirmOutcome.REFUSED_UNREACHABLE.allowsOperation).isFalse()
        assertThat(broker.pendingCount).isEqualTo(0)
        assertThat(timer.pending).isEqualTo(0)
        assertThat(logs).isNotEmpty()
    }

    @Test
    fun failedSendRefusesTheOperation() {
        transport.answer = false

        val result = request()

        assertThat(result).isEqualTo(ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE))
        assertThat(broker.pendingCount).isEqualTo(0)
        assertThat(timer.pending).isEqualTo(0)
    }

    @Test
    fun throwingSendRefusesTheOperation() {
        transport.throwOnSend = true

        val result = request()

        assertThat(result).isEqualTo(ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE))
        assertThat(broker.pendingCount).isEqualTo(0)
    }

    @Test
    fun anOperationIsAskedAtOnceAndTheAnswerTimeStarts() {
        val id = (request() as ConfirmResult.Held).confirmId

        assertThat(transport.sent.map { it.first }).containsExactly(id)
        assertThat(timer.pending).isEqualTo(1)
        timer.advance(ConfirmBroker.DEFAULT_TIMEOUT_MS)
        assertThat(outcomes).containsExactly(ConfirmOutcome.TIMED_OUT_DROPPED)
    }

    @Test
    fun anAppThatIsLostRefusesTheHeldOperationAndStopsItsTimer() {
        request()

        broker.onAppLost()

        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE)
        assertThat(broker.pendingCount).isEqualTo(0)
        assertThat(timer.pending).isEqualTo(0)
    }

    @Test
    fun releaseThatArrivesDuringSendIsDeliveredOnce() {
        transport.onSend = { id -> broker.release(id, allow = true) }

        val result = request()

        assertThat(result).isInstanceOf(ConfirmResult.Held::class.java)
        assertThat(outcomes).containsExactly(ConfirmOutcome.ALLOWED)
        timer.advance(ConfirmBroker.DEFAULT_TIMEOUT_MS)
        assertThat(outcomes).hasSize(1)
    }

    @Test
    fun secondReleaseAndLateReleaseAreIgnored() {
        val id = (request(default = TimeoutDefault.ALLOW) as ConfirmResult.Held).confirmId
        broker.release(id, allow = false)
        broker.release(id, allow = true)

        val late = (request(default = TimeoutDefault.ALLOW) as ConfirmResult.Held).confirmId
        timer.advance(ConfirmBroker.DEFAULT_TIMEOUT_MS)
        broker.release(late, allow = false)

        assertThat(outcomes).containsExactly(ConfirmOutcome.DENIED, ConfirmOutcome.TIMED_OUT_ALLOWED).inOrder()
        assertThat(broker.ignoredReleaseCount).isEqualTo(2)
    }

    @Test
    fun releaseForAnUnknownIdChangesNothing() {
        request()

        broker.release(999L, allow = true)
        broker.release(-1L, allow = true)

        assertThat(outcomes).isEmpty()
        assertThat(broker.pendingCount).isEqualTo(1)
    }

    @Test
    fun idsArePositiveAndUnique() {
        val ids = (1..5).map { (request() as ConfirmResult.Held).confirmId }

        assertThat(ids.toSet()).hasSize(5)
        assertThat(ids.all { it > 0 }).isTrue()
    }

    @Test
    fun fullTablePassesNewOperationsThrough() {
        repeat(ConfirmBroker.MAX_PENDING) { request() }

        val result = request()

        assertThat(result).isEqualTo(ConfirmResult.Passed(ConfirmOutcome.PASSED_LIMIT))
        assertThat(broker.pendingCount).isEqualTo(ConfirmBroker.MAX_PENDING)
    }

    @Test
    fun oversizeDetailsPassTheOperationThrough() {
        val result = request(details = ByteArray(ConfirmBroker.MAX_DETAILS_BYTES + 1))

        assertThat(result).isEqualTo(ConfirmResult.Passed(ConfirmOutcome.PASSED_LIMIT))
        assertThat(transport.sent).isEmpty()
    }

    @Test
    fun stoppedTimerPassesTheOperationThrough() {
        timer.stopped = true

        val result = request()

        assertThat(result).isEqualTo(ConfirmResult.Passed(ConfirmOutcome.PASSED_LIMIT))
        assertThat(transport.sent).isEmpty()
    }

    @Test
    fun throwingResumeCallbackStaysInsideTheBroker() {
        val result = broker.request(KIND, byteArrayOf(), TimeoutDefault.DROP) { error("plug-in bug") }
        val id = (result as ConfirmResult.Held).confirmId

        broker.release(id, allow = true)

        assertThat(broker.pendingCount).isEqualTo(0)
        assertThat(logs.joinToString()).contains("IllegalStateException")
    }

    @Test
    fun appLostRefusesEveryHeldOperation() {
        request()
        request(default = TimeoutDefault.ALLOW)

        broker.onAppLost()

        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE, ConfirmOutcome.REFUSED_UNREACHABLE)
        assertThat(broker.pendingCount).isEqualTo(0)
        assertThat(timer.pending).isEqualTo(0)
    }

    @Test
    fun detailsAreCopiedBeforeSending() {
        val details = byteArrayOf(7)
        request(details = details)
        details[0] = 9

        assertThat(transport.sent.single().third.toList()).containsExactly(7.toByte())
    }

    private companion object {
        const val KIND = 3
    }
}
