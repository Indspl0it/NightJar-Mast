package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith

class BridgePeerCheckTest {

    @Test
    fun onlyARootPeerIsTheBridge() {
        requireBridgePeer(BRIDGE_PEER_UID)
        // A normal app (10000 and up), the shell and system are never the bridge.
        for (uid in listOf(10_123, 2_000, 1_000, -1)) {
            val error = assertFailsWith<UntrustedBridgeException> { requireBridgePeer(uid) }
            assertThat(error.peerUid).isEqualTo(uid)
        }
    }

    @Test
    fun anUntrustedPeerIsReportedAsNotVerified() = runBridgeTest {
        val transport = BridgeTransport { throw UntrustedBridgeException(10_123) }
        val client = newClient(transport)
        client.start()
        try {
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.BRIDGE_NOT_VERIFIED)
            assertThat(down.sessionId).isNull()
        } finally {
            client.stop()
        }
    }
}
