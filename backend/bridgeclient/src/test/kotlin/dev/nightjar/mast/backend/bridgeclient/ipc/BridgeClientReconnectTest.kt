package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nightjar.contract.v1.Command
import nightjar.contract.v1.Frame
import nightjar.contract.v1.Goodbye
import nightjar.contract.v1.Heartbeat
import nightjar.contract.v1.WriteRequest
import okio.ByteString
import org.junit.Test

class BridgeClientReconnectTest {

    @Test
    fun socketCloseGivesDownWithinOneSecond() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val killedAt = System.nanoTime()
            bridge.kill()
            val down = client.awaitHealth(timeoutMs = 1_000L) { it.state == BridgeState.DOWN }
            val elapsedMs = (System.nanoTime() - killedAt) / 1_000_000L
            assertThat(elapsedMs).isLessThan(1_000L)
            assertThat(down.reason).isEqualTo(BridgeReasons.SOCKET_CLOSED)
            assertThat(down.sessionId).isNull()
            assertThat(down.status).isNull()
        } finally {
            client.stop()
        }
    }

    @Test
    fun noRetryTimerRunsWhileTheBridgeIsDown() = runBridgeTest {
        val bridge = FakeBridge().apply { refuseConnections = true }
        val client = newClient(bridge)
        client.start()
        try {
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.CONNECT_FAILED)
            // Far longer than any short timer in the test limits: no attempt may follow by time.
            delay(800L)
            assertThat(bridge.connectAttempts).hasSize(1)
        } finally {
            client.stop()
        }
    }

    @Test
    fun noCommandWriteOrRestoreGoesOutWhileTheBridgeIsDown() = runBridgeTest {
        val bridge = FakeBridge().apply { refuseConnections = true }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitHealth { it.state == BridgeState.DOWN }
            val command = client.sendCommand(Command.Kind.KIND_VERNO, ByteString.EMPTY, 0L, readOnly = true)
            val write = client.sendWrite(WriteRequest(txn_id = 9L, action_id = "block_2g"), 0L)
            val restore = client.sendRestoreAll(0L)
            assertThat(command).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED))
            assertThat(write).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED))
            assertThat(restore).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED))
            assertThat(bridge.received).isEmpty()
        } finally {
            client.stop()
        }
    }

    @Test
    fun aQuietBridgeStaysUpAndTheClientSendsNoCheckIn() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            val before = bridge.received.size
            // Far longer than any short timer in the test limits: nothing may go out.
            delay(800L)
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
            assertThat(bridge.connectAttempts).hasSize(1)
            assertThat(bridge.received.size).isEqualTo(before)
            assertThat(bridge.receivedOf { it.heartbeat }).isEmpty()
        } finally {
            client.stop()
        }
    }

    @Test
    fun heartbeatsFromAnOlderBridgeAreAcceptedWithoutAnAnswer() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            val before = bridge.received.size
            repeat(5) { index ->
                bridge.send(Frame(heartbeat = Heartbeat(seq = index + 1L)))
                delay(20L)
            }
            delay(100L)
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
            assertThat(bridge.connectAttempts).hasSize(1)
            assertThat(bridge.received.size).isEqualTo(before)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aWriteThatBlocksPastItsLimitEndsTheConnection() = runBridgeTest {
        // A small pipe and a bridge that stops reading: the client writer blocks.
        val bridge = FakeBridge(pipeCapacity = 4 * 1024)
        val timings = fastTimings.copy(
            writeTimeoutMs = 200L,
            defaultCommandTimeoutMs = 10_000L,
        )
        val client = newClient(bridge, timings = timings)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            bridge.readPaused = true
            val payload = ByteString.of(*ByteArray(16 * 1024))
            // The bridge reader may already wait inside a frame read and take the first frame, so
            // send more than one: the next one fills the pipe and the write blocks.
            repeat(3) {
                launch { client.sendCommand(Command.Kind.KIND_QMI_REQUEST, payload, 10_000L, readOnly = true) }
            }
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.WRITE_TIMEOUT)
        } finally {
            bridge.readPaused = false
            client.stop()
        }
    }

    @Test
    fun unansweredHelloIsAHandshakeTimeout() = runBridgeTest {
        val bridge = FakeBridge().apply { silentOnHello = true }
        val client = newClient(bridge)
        client.start()
        try {
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.HANDSHAKE_TIMEOUT)
        } finally {
            client.stop()
        }
    }

    @Test
    fun oversizedFrameLengthClosesTheConnectionBeforeAllocation() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            // A length prefix of 2 GiB and no body.
            bridge.sendRaw(byteArrayOf(0x7F, 0x00, 0x00, 0x00))
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.FRAME_TOO_LARGE)
        } finally {
            client.stop()
        }
    }

    @Test
    fun malformedFrameClosesTheConnection() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            // Length 2, then a field header that announces 5 bytes that do not follow.
            bridge.sendRaw(byteArrayOf(0x00, 0x00, 0x00, 0x02, 0x0A, 0x05))
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.MALFORMED_FRAME)
        } finally {
            client.stop()
        }
    }

    @Test
    fun goodbyeFromTheBridgeEndsTheSessionWithItsReason() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            bridge.send(Frame(goodbye = Goodbye(reason = "Shutdown now!")))
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            // The bridge text is reduced to a safe code.
            assertThat(down.reason).isEqualTo("goodbye_shutdownnow")
        } finally {
            client.stop()
        }
    }

    @Test
    fun clientReconnectsWhenAnEventSaysTheBridgeIsBack() = runBridgeTest {
        val bridge = FakeBridge().apply { refuseConnections = true }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitHealth { it.state == BridgeState.DOWN }
            bridge.refuseConnections = false
            client.reconnectNow()
            client.awaitUp()
            assertThat(client.stats.value.connections).isEqualTo(1L)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aConnectTriggerEndsTheWaitLikeReconnectNow() = runBridgeTest {
        val bridge = FakeBridge().apply { refuseConnections = true }
        val triggers = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val client = newClient(bridge, connectTriggers = triggers)
        client.start()
        try {
            client.awaitHealth { it.state == BridgeState.DOWN }
            bridge.refuseConnections = false
            eventually { triggers.subscriptionCount.value > 0 }
            triggers.emit(Unit)
            client.awaitUp()
        } finally {
            client.stop()
        }
    }

    @Test
    fun reconnectNowEndsTheWait() = runBridgeTest {
        val bridge = FakeBridge().apply { refuseConnections = true }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(bridge.connectAttempts).hasSize(1)
            client.reconnectNow()
            eventually(timeoutMs = 2_000L) { bridge.connectAttempts.size >= 2 }
            // One call ends one wait only.
            delay(200L)
            assertThat(bridge.connectAttempts).hasSize(2)
        } finally {
            client.stop()
        }
    }

    @Test
    fun reconnectNowWhileUpDoesNotCutTheNextWait() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            client.reconnectNow()
            bridge.refuseConnections = true
            bridge.kill()
            client.awaitHealth { it.state == BridgeState.DOWN }
            delay(200L)
            assertThat(bridge.connectAttempts).hasSize(1)
        } finally {
            client.stop()
        }
    }
}
