package dev.nightjar.mast.hook.payload.confirm

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ConfirmLinkTest {
    private class IdleTimer : ConfirmTimer {
        override fun schedule(delayMs: Long, task: () -> Unit): ConfirmCancel = ConfirmCancel {}
    }

    private val link = ConfirmLink()
    private val outcomes = mutableListOf<ConfirmOutcome>()
    private val broker = ConfirmBroker(
        transport = link::transport,
        timer = IdleTimer(),
        log = {},
    )

    private fun appLost() {
        link.close()
        broker.onAppLost()
    }

    private fun request(): ConfirmResult =
        broker.request(1, byteArrayOf(1), TimeoutDefault.DROP) { outcomes += it }

    @Test
    fun noSessionGivesNoTransport() {
        assertThat(link.transport()).isNull()
        assertThat(link.close()).isFalse()
    }

    @Test
    fun anOpenSessionSendsAndAClosedOneRefuses() {
        val sent = mutableListOf<Long>()
        link.open { id, _, _ ->
            sent += id
            true
        }
        val transport = link.transport()!!

        assertThat(transport.send(5, 1, byteArrayOf())).isTrue()
        assertThat(link.close()).isTrue()
        assertThat(transport.send(6, 1, byteArrayOf())).isFalse()
        assertThat(sent).containsExactly(5L)
    }

    @Test
    fun aThrowingSenderCountsAsNotSent() {
        link.open { _, _, _ -> error("dead binder") }

        assertThat(link.transport()!!.send(1, 1, byteArrayOf())).isFalse()
    }

    @Test
    fun aNewSessionEndsTheOldOne() {
        link.open { _, _, _ -> true }
        val old = link.transport()!!
        link.open { _, _, _ -> true }

        assertThat(old.send(1, 1, byteArrayOf())).isFalse()
        assertThat(link.transport()!!.send(2, 1, byteArrayOf())).isTrue()
    }

    @Test
    fun aConnectionLostDuringTheSendResumesOnceBeforeHeld() {
        // The app connection ends while the one-way call is in flight.
        link.open { _, _, _ ->
            appLost()
            true
        }

        val result = request()

        // Resume before Held: the callback already ran when request() returns.
        assertThat(result).isInstanceOf(ConfirmResult.Held::class.java)
        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE)
        assertThat(broker.pendingCount).isEqualTo(0)
    }

    @Test
    fun aSessionClosedBeforeTheSendRefusesAtOnce() {
        link.open { _, _, _ -> true }
        val stale = link.transport()!!
        link.close()

        val result = ConfirmBroker(
            transport = { stale },
            timer = IdleTimer(),
            log = {},
        ).request(1, byteArrayOf(1), TimeoutDefault.DROP) { outcomes += it }

        assertThat(result).isEqualTo(ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE))
        assertThat(outcomes).isEmpty()
    }

    @Test
    fun aConnectionLostAfterTheSendRefusesTheHeldOperation() {
        link.open { _, _, _ -> true }
        assertThat(request()).isInstanceOf(ConfirmResult.Held::class.java)
        assertThat(outcomes).isEmpty()

        appLost()

        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE)
    }
}
