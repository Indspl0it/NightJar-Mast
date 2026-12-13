package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.HelloAck
import org.junit.Test

class BridgeClientStallTest {
    @Test
    fun aSessionThatTheBridgeEndedForAStallIsCountedAtTheNextConnection() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            assertThat(client.stats.value.clientStalls).isEqualTo(0L)
        } finally {
            client.stop()
        }

        bridge.previousSessionEnd = HelloAck.SessionEnd.SESSION_END_CLIENT_STALLED
        client.start()
        try {
            eventually { client.stats.value.connections == 2L }
            assertThat(client.stats.value.clientStalls).isEqualTo(1L)
        } finally {
            client.stop()
        }

        // A session that ended for another reason is not a stall.
        bridge.previousSessionEnd = HelloAck.SessionEnd.SESSION_END_CLOSED
        client.start()
        try {
            eventually { client.stats.value.connections == 3L }
            assertThat(client.stats.value.clientStalls).isEqualTo(1L)
        } finally {
            client.stop()
        }
    }
}
