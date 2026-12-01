package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BridgeClientWakeTest {

    /** Opens block on [gate] and then fail, like a connect to a bridge that is just starting. */
    private class SlowFailingTransport : BridgeTransport {
        val opens = AtomicInteger()
        val gate = CountDownLatch(1)

        override fun open(): BridgeConnection {
            opens.incrementAndGet()
            gate.await(5, TimeUnit.SECONDS)
            throw IOException("not listening yet")
        }
    }

    @Test
    fun aReconnectRequestDuringAFailingAttemptEndsTheNextWait() = runBridgeTest {
        val transport = SlowFailingTransport()
        // The wait has no timer: only the wake can start the second attempt.
        val client = newClient(transport)
        client.start()
        try {
            eventually { transport.opens.get() == 1 }
            client.reconnectNow()
            transport.gate.countDown()
            eventually(timeoutMs = 3_000L) { transport.opens.get() >= 2 }
        } finally {
            client.stop()
        }
    }

    @Test
    fun withoutARequestTheClientWaitsForAnEvent() = runBridgeTest {
        val transport = SlowFailingTransport()
        val client = newClient(transport)
        client.start()
        try {
            eventually { transport.opens.get() == 1 }
            transport.gate.countDown()
            client.awaitHealth { it.state == BridgeState.DOWN }
            kotlinx.coroutines.delay(300L)
            assertThat(transport.opens.get()).isEqualTo(1)
        } finally {
            client.stop()
        }
    }
}
