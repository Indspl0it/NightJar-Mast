package dev.nightjar.mast.backend.bridgeclient.ipc

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.Frame
import nightjar.contract.v1.MaskSet
import nightjar.contract.v1.RawBatch
import nightjar.contract.v1.StreamKind
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test

class BridgeClientRawStreamTest {

    @Test
    fun everySessionAsksForTheRawResearchStreamsButNotRawFrames() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, config = testConfig(MaskSet.MASK_SET_MINIMAL))
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            val subscribe = bridge.receivedOf { it.subscribe }.single()
            assertThat(subscribe.streams).containsExactly(
                StreamKind.STREAM_KIND_EVENTS,
                StreamKind.STREAM_KIND_HEALTH,
                StreamKind.STREAM_KIND_RAW_F3,
                StreamKind.STREAM_KIND_RAW_META,
                StreamKind.STREAM_KIND_QMI_INDICATIONS,
            )
            assertThat(subscribe.streams).doesNotContain(StreamKind.STREAM_KIND_RAW_FRAMES)
        } finally {
            client.stop()
        }
    }

    @Test
    fun rawBatchesOfAResearchStreamReachTheRawFlow() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, config = testConfig(MaskSet.MASK_SET_RESEARCH))
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            client.rawBatches.test {
                val batch = RawBatch(
                    stream = StreamKind.STREAM_KIND_RAW_F3,
                    records = listOf(
                        RawBatch.Record(seq = 7L, ts_elapsed_ns = 1L, nightjar_contract_v1_bytes = "rrc idle".encodeUtf8()),
                    ),
                )
                bridge.send(Frame(raw_batch = batch))
                val received = awaitItem()
                assertThat(received.stream).isEqualTo(StreamKind.STREAM_KIND_RAW_F3)
                assertThat(received.records.single().seq).isEqualTo(7L)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            client.stop()
        }
    }

    @Test
    fun aRawBatchOfAStreamThatWasNotAskedForIsIgnored() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge, config = testConfig(MaskSet.MASK_SET_RESEARCH))
        client.start()
        try {
            client.awaitUp()
            eventually { bridge.received.any { it.subscribe != null } }
            val before = client.stats.value.ignoredFrames
            bridge.send(Frame(raw_batch = RawBatch(stream = StreamKind.STREAM_KIND_RAW_FRAMES)))
            eventually { client.stats.value.ignoredFrames > before }
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }
}
