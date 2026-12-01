package dev.nightjar.mast.backend.bridgeclient.ipc

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.contract.ipc.IpcConstants
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.Frame
import nightjar.contract.v1.Health
import nightjar.contract.v1.HelloReject
import nightjar.contract.v1.MaskSet
import nightjar.contract.v1.StreamKind
import okio.ByteString.Companion.toByteString
import org.junit.Test

class BridgeClientSetupTest {

    @Test
    fun connectSendsHelloConfigureAndSubscribeInOrder() = runBridgeTest {
        val bridge = FakeBridge()
        val config = testConfig(MaskSet.MASK_SET_RESEARCH)
        val client = newClient(bridge, config = config)
        client.start()
        try {
            val up = client.awaitUp()
            assertThat(up.sessionId).isEqualTo(1L)
            assertThat(up.bridgeVersion).isEqualTo("test-bridge")
            assertThat(up.capabilities).containsExactly("bridge.running")
            eventually { bridge.received.any { it.subscribe != null } }

            val setup = bridge.received.take(3)
            val hello = setup[0].hello
            assertThat(hello).isNotNull()
            assertThat(hello!!.api_level).isEqualTo(IpcConstants.IPC_API_LEVEL)
            assertThat(hello.identifier_salt.size).isEqualTo(IpcConstants.IDENTIFIER_SALT_BYTES)
            assertThat(hello.session_nonce.size).isGreaterThan(0)

            val configure = setup[1].configure
            assertThat(configure).isNotNull()
            assertThat(configure!!.profile_bytes).isEqualTo(config.profileBytes.toByteString())
            assertThat(configure.profile_sig).isEqualTo(config.profileSig.toByteString())
            assertThat(configure.qdb_sha256).isEqualTo(config.qdbSha256.toByteString())
            assertThat(configure.app_uid).isEqualTo(config.appUid)
            assertThat(configure.cert_pin).isEqualTo(config.certPin.toByteString())

            val subscribe = setup[2].subscribe
            assertThat(subscribe).isNotNull()
            // The raw research streams are always asked for; the bridge sends them only in research mode.
            assertThat(subscribe!!.streams).containsExactly(
                StreamKind.STREAM_KIND_EVENTS,
                StreamKind.STREAM_KIND_HEALTH,
                StreamKind.STREAM_KIND_RAW_F3,
                StreamKind.STREAM_KIND_RAW_META,
                StreamKind.STREAM_KIND_QMI_INDICATIONS,
            )
            assertThat(subscribe.mask_set).isEqualTo(MaskSet.MASK_SET_RESEARCH)
            // The ring is empty at HelloAck, so the client asks for the oldest event.
            assertThat(subscribe.from_seq).isEqualTo(0L)
        } finally {
            client.stop()
        }
    }

    @Test
    fun eventBatchesReachTheEventFlowInOrder() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            client.events.test {
                bridge.addEvents(6)
                val seqs = (1..6).map { awaitItem().ts_elapsed_ns }
                assertThat(seqs).containsExactly(1L, 2L, 3L, 4L, 5L, 6L).inOrder()
                cancelAndIgnoreRemainingEvents()
            }
            eventually { client.stats.value.batchesReceived == 2L }
        } finally {
            client.stop()
        }
    }

    @Test
    fun firstConnectionWithFilledRingStartsAfterTheNewestEvent() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.addEvents(5)
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            assertThat(bridge.receivedOf { it.subscribe }.single().from_seq).isEqualTo(6L)
        } finally {
            client.stop()
        }
    }

    @Test
    fun bridgeRejectingTheApiLevelIsRefusedAsApiMismatch() = runBridgeTest {
        val bridge = FakeBridge().apply { acceptedApi = 2..3 }
        val client = newClient(bridge)
        client.start()
        try {
            val refused = client.awaitHealth { it.state == BridgeState.REFUSED }
            assertThat(refused.reason).isEqualTo(BridgeReasons.API_MISMATCH)
            // A refusal waits for an event. No timer plans the next attempt.
            assertThat(bridge.received.none { it.configure != null }).isTrue()
        } finally {
            client.stop()
        }
    }

    @Test
    fun helloAckOutsideTheAppApiLevelIsRefusedAsApiMismatch() = runBridgeTest {
        val bridge = FakeBridge().apply {
            minApi = 2
            maxApi = 4
        }
        val client = newClient(bridge)
        client.start()
        try {
            val refused = client.awaitHealth { it.state == BridgeState.REFUSED }
            assertThat(refused.reason).isEqualTo(BridgeReasons.API_MISMATCH)
            eventually { bridge.received.any { it.goodbye != null } }
            assertThat(bridge.receivedOf { it.goodbye }.first().reason).isEqualTo("api_mismatch")
            assertThat(bridge.received.none { it.configure != null || it.subscribe != null }).isTrue()
        } finally {
            client.stop()
        }
    }

    @Test
    fun busyBridgeIsDownAndNotRefused() = runBridgeTest {
        val bridge = FakeBridge().apply { helloReject = HelloReject.Reason.REASON_BUSY }
        val client = newClient(bridge)
        client.start()
        try {
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.BUSY)
        } finally {
            client.stop()
        }
    }

    @Test
    fun refusedConfigureEndsTheSessionWithTheBridgeCode() = runBridgeTest {
        val bridge = FakeBridge().apply {
            configureRefusal = CommandResult(
                id = 0L,
                status = CommandResult.Status.STATUS_REFUSED,
                error_code = "profile_signature_invalid",
            )
        }
        val client = newClient(bridge)
        client.start()
        try {
            val refused = client.awaitHealth { it.state == BridgeState.REFUSED }
            assertThat(refused.reason).isEqualTo("profile_signature_invalid")
            eventually { bridge.received.any { it.goodbye != null } }
            assertThat(bridge.receivedOf { it.goodbye }.first().reason).isEqualTo("configure_refused")
        } finally {
            client.stop()
        }
    }

    @Test
    fun unsupportedNoticeWithIdZeroKeepsTheSession() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            bridge.send(
                Frame(
                    command_result = CommandResult(
                        id = 0L,
                        status = CommandResult.Status.STATUS_UNSUPPORTED,
                        error_code = "unsupported_message",
                    ),
                ),
            )
            eventually { client.stats.value.unsupportedNotices == 1L }
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }

    @Test
    fun missingConfigDoesNotConnect() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, config = null)
        client.start()
        try {
            val down = client.awaitHealth { it.state == BridgeState.DOWN }
            assertThat(down.reason).isEqualTo(BridgeReasons.CONFIG_UNAVAILABLE)
            assertThat(bridge.connectAttempts).isEmpty()
        } finally {
            client.stop()
        }
    }

    @Test
    fun invalidConfigIsRefusedWithoutConnecting() = runBridgeTest {
        val bridge = FakeBridge()
        val bad = BridgeSessionConfig(
            appVersion = "1.0-test",
            identifierSalt = ByteArray(16),
            profileBytes = byteArrayOf(1),
            profileSig = byteArrayOf(2),
            qdbSha256 = ByteArray(32),
            qdbs = emptyList(),
            appUid = 10_123,
            certPin = ByteArray(32),
            maskSet = MaskSet.MASK_SET_MINIMAL,
        )
        val client = newClient(bridge, config = bad)
        client.start()
        try {
            val refused = client.awaitHealth { it.state == BridgeState.REFUSED }
            assertThat(refused.reason).isEqualTo("config_salt_length")
            assertThat(bridge.connectAttempts).isEmpty()
        } finally {
            client.stop()
        }
    }

    @Test
    fun stopSendsGoodbyeAndReportsStopped() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        client.awaitUp()
        client.stop()
        assertThat(client.health.value.state).isEqualTo(BridgeState.STOPPED)
        eventually { bridge.receivedOf { it.goodbye }.any { it.reason == "shutdown" } }
    }

    @Test
    fun healthFramesFillTheStatusAndDecoderStats() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            assertThat(client.health.value.status).isNull()
            assertThat(client.health.value.decoderStats).isNull()
            bridge.send(
                Frame(
                    health = Health(
                        uptime_ms = 1_000L,
                        decoder = DecoderStats(f3_total = 10, f3_unmatched = 2),
                    ),
                ),
            )
            val withStatus = client.awaitHealth { it.status != null }
            assertThat(withStatus.decoderStats?.f3_unmatched).isEqualTo(2)
        } finally {
            client.stop()
        }
    }
}
